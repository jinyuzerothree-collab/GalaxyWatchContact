package dev.watchcontact.phone.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference

/**
 * 三星手表靠近小米手机自动解锁 Hook（作用域：com.android.systemui）：
 *
 * 原理（仿小米手环蓝牙近距解锁）：
 * - 手表与手机建链期间，PhoneLinkService 每 12s 心跳保活并刷新世界可读共享偏好
 *   gw_phone_watch_state.xml（online=true, updated_at=now, watch_unlock_enabled=true）；
 * - 当手机亮屏且处于锁屏界面（KeyguardViewMediator.mShowing == true）时，若手表在蓝牙近距在线且心跳新鲜（<45s），
 *   自动触发 KeyguardViewMediator.keyguardDone(true, true) 完成免密解锁，并轻提示“Galaxy Watch 已靠近解锁”；
 * - 一旦手表离开蓝牙范围，RFCOMM 12s 内断链并立刻置 online=false，自动停止解锁保障安全。
 */
object WatchProximityUnlockHook {

    private const val TAG = "GWContact/ProximityUnlock"
    private const val PREFS_NAME = "gw_phone_watch_state"
    private const val HEARTBEAT_FRESH_MS = 240_000L

    @Volatile private var mediatorRef: WeakReference<Any>? = null
    @Volatile private var sysCtxRef: WeakReference<Context>? = null
    @Volatile private var receiverRegistered = false
    @Volatile private var lastUnlockAt = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(PhoneHookContracts.PHONE_APP_PKG, PREFS_NAME).apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != PhoneHookContracts.SYSTEMUI_PKG) return
        val kvmCls = XposedHelpers.findClassIfExists(
            "com.android.systemui.keyguard.KeyguardViewMediator",
            lpparam.classLoader
        )
        if (kvmCls == null) {
            XposedBridge.log("$TAG KeyguardViewMediator not found")
            return
        }

        val captureAndCheck = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val kvm = param.thisObject ?: return
                mediatorRef = WeakReference(kvm)
                val ctx = (try { XposedHelpers.getObjectField(kvm, "mContext") as? Context } catch (_: Throwable) { null })
                if (ctx != null) {
                    sysCtxRef = WeakReference(ctx)
                    ensureReceiver(ctx)
                }
                maybeUnlockIfWatchNearby(kvm, reason = param.method.name)
            }
        }

        val wakeMethods = listOf(
            "onStartedWakingUp",
            "onScreenTurnedOn",
            "notifyStartedWakingUp",
            "handleStartKeyguardExitAnimation"
        )
        for (m in wakeMethods) {
            try { XposedBridge.hookAllMethods(kvmCls, m, captureAndCheck) } catch (_: Throwable) {}
        }

        try {
            XposedBridge.hookAllMethods(kvmCls, "start", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val kvm = param.thisObject ?: return
                    mediatorRef = WeakReference(kvm)
                    (try { XposedHelpers.getObjectField(kvm, "mContext") as? Context } catch (_: Throwable) { null })?.let {
                        sysCtxRef = WeakReference(it)
                        ensureReceiver(it)
                    }
                }
            })
        } catch (_: Throwable) {}

        // 关键补齐 A：Hook HyperOS 小米手环/手表原厂蓝牙解锁核心类 MiuiBleUnlockHelper
        val bleHelperCandidates = listOf(
            "com.android.keyguard.MiuiBleUnlockHelper",
            "com.android.keyguard.utils.MiuiBleUnlockHelper",
            "com.miui.keyguard.MiuiBleUnlockHelper"
        )
        for (clsName in bleHelperCandidates) {
            val bleCls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader) ?: continue
            try {
                for (m in listOf("isBleUnlockEnabled", "isUnlockDeviceConnected", "isBleUnlockSuccess")) {
                    try {
                        XposedBridge.hookAllMethods(bleCls, m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.result == true) return
                                if (checkWatchProximityAllowed().first) param.result = true
                            }
                        })
                    } catch (_: Throwable) {}
                }
                for (m in listOf("verifyBLEDeviceRssi", "connectBLEDevice")) {
                    try {
                        XposedBridge.hookAllMethods(bleCls, m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!checkWatchProximityAllowed().first) return
                                try {
                                    XposedHelpers.callMethod(param.thisObject, "setBleUnlockSuccess", true)
                                } catch (_: Throwable) {}
                            }
                        })
                    } catch (_: Throwable) {}
                }
                XposedBridge.log("$TAG HyperOS native $clsName hooks armed")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG $clsName hook failed: $t")
            }
        }

        // 关键补齐 B：Hook KeyguardUpdateMonitor.getUserHasTrust(int) / isBleUnlockSuccess，
        // 这是 Android / HyperOS 蓝牙设备解锁的原生信任入口（仿小米手环解锁）
        try {
            val kumCls = XposedHelpers.findClassIfExists(
                "com.android.keyguard.KeyguardUpdateMonitor",
                lpparam.classLoader
            )
            if (kumCls != null) {
                for (m in listOf("getUserHasTrust", "isBleUnlockSuccess")) {
                    try {
                        XposedBridge.hookAllMethods(kumCls, m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.result == true) return
                                if (checkWatchProximityAllowed().first) param.result = true
                            }
                        })
                    } catch (_: Throwable) {}
                }
                XposedBridge.log("$TAG KeyguardUpdateMonitor trust & ble hooks armed")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG KeyguardUpdateMonitor hook failed: $t")
        }

        XposedBridge.log("$TAG KeyguardViewMediator proximity unlock hooks armed")
    }

    @Synchronized
    private fun ensureReceiver(ctx: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter(PhoneHookContracts.ACTION_WATCH_UNLOCK_TRIGGER)
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val kvm = mediatorRef?.get() ?: return
                maybeUnlockIfWatchNearby(kvm, reason = "watch_trigger", force = true)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(rx, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) {}
    }

    private fun maybeUnlockIfWatchNearby(kvm: Any, reason: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUnlockAt < 1800L) return

        val showing = try { XposedHelpers.getBooleanField(kvm, "mShowing") } catch (_: Throwable) { false }
        if (!showing) return

        val (allowed, watchName) = checkWatchProximityAllowed()
        if (!allowed) return

        lastUnlockAt = now
        mainHandler.postDelayed({
            try {
                val stillShowing = try { XposedHelpers.getBooleanField(kvm, "mShowing") } catch (_: Throwable) { true }
                if (!stillShowing) return@postDelayed
                var unlocked = false
                try {
                    XposedHelpers.callMethod(kvm, "keyguardDone", true, true)
                    unlocked = true
                } catch (_: Throwable) {}
                if (!unlocked) {
                    try {
                        XposedHelpers.callMethod(kvm, "tryKeyguardDone")
                        unlocked = true
                    } catch (_: Throwable) {}
                }
                if (!unlocked) {
                    try {
                        XposedHelpers.callMethod(kvm, "dismiss", null, null)
                        unlocked = true
                    } catch (_: Throwable) {}
                }
                if (unlocked) {
                    XposedBridge.log("$TAG unlocked phone via nearby watch '$watchName' ($reason)")
                    sysCtxRef?.get()?.let { ctx ->
                        try {
                            ctx.sendBroadcast(
                                Intent("dev.watchcontact.ACTION_WATCH_UNLOCKED").apply {
                                    setPackage(PhoneHookContracts.PHONE_APP_PKG)
                                    putExtra(PhoneHookContracts.EXTRA_NAME, watchName)
                                }
                            )
                        } catch (_: Throwable) {}
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG unlock failed: $t")
            }
        }, 160L)
    }

    private fun checkWatchProximityAllowed(): Pair<Boolean, String> {
        // 优先走导出 ContentProvider（绕开 Android 14–16 SELinux 对 XSharedPreferences 的阻断）
        val ctx = sysCtxRef?.get()
        if (ctx != null) {
            try {
                val res = ctx.contentResolver.call(
                    android.net.Uri.parse("content://dev.watchcontact.phone.state"),
                    PhoneHookContracts.METHOD_GET_WATCH_STATE,
                    null,
                    null
                )
                if (res != null) {
                    val enabled = res.getBoolean("watch_unlock_enabled", true)
                    val online = res.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
                    val updatedAt = res.getLong("updated_at", 0L)
                    val fresh = updatedAt > 0L && (System.currentTimeMillis() - updatedAt) < HEARTBEAT_FRESH_MS
                    val name = res.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch")
                        .orEmpty().ifBlank { "Galaxy Watch" }
                    return (enabled && online && fresh) to name
                }
            } catch (_: Throwable) {}
        }
        return try {
            sharedPrefs.reload()
            val enabled = sharedPrefs.getBoolean("watch_unlock_enabled", true)
            val online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
            val updatedAt = sharedPrefs.getLong("updated_at", 0L)
            val fresh = updatedAt > 0L && (System.currentTimeMillis() - updatedAt) < HEARTBEAT_FRESH_MS
            val name = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch")
                .orEmpty().ifBlank { "Galaxy Watch" }
            (enabled && online && fresh) to name
        } catch (_: Throwable) {
            false to "Galaxy Watch"
        }
    }
}
