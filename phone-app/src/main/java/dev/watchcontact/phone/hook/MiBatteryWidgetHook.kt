package dev.watchcontact.phone.hook

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference

/**
 * 小米手机原生「设备电量」桌面小组件 & 状态栏手表电量桥接 Hook。
 *
 * 已通过反编译小米运动健康 DeviceProvider（com.xiaomi.fitness.device.manager.provider.DeviceProvider）实锤：
 * 1. HyperOS 桌面「设备电量」小组件向小米运动健康查询：
 *      content://com.mi.health.provider.device/status（国行）
 *      content://com.xiaomi.wearable.provider.device/status（国际版）
 *    读取列：["device_name", "device_battery", "device_type", "device_icon"]，
 *    其中 device_type = 2 代表智能手表，device_battery 为 0..100 整数。
 *    → Hook DeviceProvider.queryDeviceStatus()：当三星手表在线时，返回（或追加）三星手表的真实名称与电量，
 *      并在电量更新时调用 notifyChange + 广播 com.xiaomi.deviceStatusChanged 触发桌面小组件实时刷新。
 * 2. 同时在 HyperOS 负一屏（com.miui.personalassistant）、安全中心（com.miui.securitycenter）、
 *    系统界面（com.android.systemui）与设置（com.android.settings）中 Hook BluetoothDevice.getBatteryLevel()，
 *    按手表蓝牙 MAC / 名称返回实时电量，让原生蓝牙设备电量列表、状态栏图标与小组件均可同步显示三星手表电量。
 */
object MiBatteryWidgetHook {

    private const val TAG = "GWContactPhone/BatWidget"
    private val PROJECTION = arrayOf("device_name", "device_battery", "device_type", "device_icon")

    private data class WatchBatteryState(
        val online: Boolean = false,
        val name: String = "Galaxy Watch",
        val mac: String = "",
        val battery: Int = -1,
        val charging: Boolean = false,
        val updatedAt: Long = 0L
    )

    @Volatile private var cachedState: WatchBatteryState = WatchBatteryState()
    @Volatile private var appCtxRef: WeakReference<Context>? = null
    @Volatile private var providerAuthority: String = ""
    @Volatile private var lastPullAt: Long = 0L
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(PhoneHookContracts.PHONE_APP_PKG, "gw_phone_watch_state").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        registerUpdateReceiver(lpparam)
        when (lpparam.packageName) {
            PhoneHookContracts.MI_HEALTH_CN_PKG,
            PhoneHookContracts.MI_FITNESS_GLOBAL_PKG -> {
                hookMiFitnessDeviceProvider(lpparam)
            }
            else -> {
                hookBluetoothBatteryLevel(lpparam)
            }
        }
    }

    private fun pullFromPhoneProvider(context: Context?, force: Boolean = false): WatchBatteryState {
        val now = System.currentTimeMillis()
        if (!force && now - lastPullAt < 2000L && cachedState.updatedAt > 0L) {
            return cachedState
        }
        lastPullAt = now
        val resolvedCtx = context ?: appCtxRef?.get() ?: try {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        } catch (_: Throwable) { null }
        if (resolvedCtx != null) {
            try {
                val res = resolvedCtx.contentResolver.call(
                    Uri.parse(PhoneHookContracts.STATE_PROVIDER_URI),
                    PhoneHookContracts.METHOD_GET_WATCH_STATE,
                    null,
                    null
                )
                if (res != null) {
                    val online = res.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
                    val st = WatchBatteryState(
                        online = online,
                        name = res.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch").orEmpty().ifBlank { "Galaxy Watch" },
                        mac = res.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty(),
                        battery = if (online) res.getInt(PhoneHookContracts.EXTRA_BATTERY, -1) else -1,
                        charging = res.getBoolean(PhoneHookContracts.EXTRA_CHARGING, false),
                        updatedAt = now
                    )
                    cachedState = st
                    return st
                }
            } catch (_: Throwable) {}
        }
        try {
            sharedPrefs.reload()
            val updatedAt = sharedPrefs.getLong("updated_at", 0L)
            val fresh = updatedAt > 0L && (now - updatedAt) < 60 * 60 * 1000L
            val online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false) && fresh
            val st = WatchBatteryState(
                online = online,
                name = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch").orEmpty().ifBlank { "Galaxy Watch" },
                mac = sharedPrefs.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty(),
                battery = if (online) sharedPrefs.getInt(PhoneHookContracts.EXTRA_BATTERY, -1) else -1,
                charging = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_CHARGING, false),
                updatedAt = now
            )
            if (updatedAt > 0L) {
                cachedState = st
                return st
            }
        } catch (_: Throwable) {}
        return cachedState
    }

    private fun registerUpdateReceiver(lpparam: LoadPackageParam) {
        try {
            val appCls = XposedHelpers.findClass("android.app.Application", lpparam.classLoader)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appCtxRef = WeakReference(app)
                    val filter = IntentFilter(PhoneHookContracts.ACTION_WATCH_BATTERY_UPDATE)
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            val st = WatchBatteryState(
                                online = intent.getBooleanExtra(PhoneHookContracts.EXTRA_ONLINE, false),
                                name = intent.getStringExtra(PhoneHookContracts.EXTRA_NAME).orEmpty().ifBlank { "Galaxy Watch" },
                                mac = intent.getStringExtra(PhoneHookContracts.EXTRA_MAC).orEmpty(),
                                battery = intent.getIntExtra(PhoneHookContracts.EXTRA_BATTERY, -1),
                                charging = intent.getBooleanExtra(PhoneHookContracts.EXTRA_CHARGING, false),
                                updatedAt = System.currentTimeMillis()
                            )
                            cachedState = st
                            if (lpparam.packageName == PhoneHookContracts.MI_HEALTH_CN_PKG ||
                                lpparam.packageName == PhoneHookContracts.MI_FITNESS_GLOBAL_PKG
                            ) {
                                notifyMiWidgetChanged(context, lpparam.packageName)
                            }
                        }
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= 33) {
                            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                        } else {
                            @Suppress("DEPRECATION")
                            app.registerReceiver(receiver, filter)
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG registerReceiver failed in ${lpparam.packageName}: $t")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerUpdateReceiver failed: $t")
        }
    }

    // ---------- 1. 小米运动健康 DeviceProvider 注入（直接喂 HyperOS 桌面「设备电量」小组件） ----------

    private fun hookMiFitnessDeviceProvider(lpparam: LoadPackageParam) {
        val provCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.fitness.device.manager.provider.DeviceProvider",
            lpparam.classLoader
        )
        if (provCls == null) {
            XposedBridge.log("$TAG DeviceProvider not found in ${lpparam.packageName}")
            return
        }

        try {
            XposedBridge.hookAllMethods(provCls, "registerAuthority", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val auth = param.args.firstOrNull() as? String ?: return
                    providerAuthority = auth
                }
            })
        } catch (_: Throwable) {}

        try {
            XposedBridge.hookAllMethods(provCls, "queryDeviceStatus", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val prov = param.thisObject as? android.content.ContentProvider ?: return
                    val ctx = prov.context ?: appCtxRef?.get()
                    val st = pullFromPhoneProvider(ctx, force = true)
                    if (!st.online || st.battery !in 0..100) return

                    val orig = param.result as? Cursor
                    val merged = MatrixCursor(PROJECTION)
                    var alreadyHasSame = false

                    if (orig != null) {
                        try {
                            val nameIdx = orig.getColumnIndex("device_name")
                            val batIdx = orig.getColumnIndex("device_battery")
                            val typeIdx = orig.getColumnIndex("device_type")
                            val iconIdx = orig.getColumnIndex("device_icon")
                            while (orig.moveToNext()) {
                                val rName = if (nameIdx >= 0) orig.getString(nameIdx) else ""
                                val rBat = if (batIdx >= 0) orig.getInt(batIdx) else -1
                                val rType = if (typeIdx >= 0) orig.getInt(typeIdx) else 2
                                val rIcon = if (iconIdx >= 0) orig.getString(iconIdx) else ""
                                if (rName.equals(st.name, ignoreCase = true)) alreadyHasSame = true
                                merged.newRow()
                                    .add("device_name", rName)
                                    .add("device_battery", rBat)
                                    .add("device_type", rType)
                                    .add("device_icon", rIcon)
                            }
                        } finally {
                            try { orig.close() } catch (_: Throwable) {}
                        }
                    }

                    if (!alreadyHasSame) {
                        merged.newRow()
                            .add("device_name", st.name)
                            .add("device_battery", st.battery)
                            .add("device_type", 2) // 2 = 智能手表
                            .add("device_icon", "")
                    }
                    param.result = merged
                    XposedBridge.log("$TAG DeviceProvider injected watch battery: ${st.name}=${st.battery}%")
                }
            })
            XposedBridge.log("$TAG DeviceProvider.queryDeviceStatus hooked in ${lpparam.packageName}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookMiFitnessDeviceProvider failed: $t")
        }
    }

    private fun notifyMiWidgetChanged(context: Context, pkg: String) {
        val auth = providerAuthority.ifBlank { "$pkg.provider.device" }
        try {
            context.contentResolver.notifyChange(Uri.parse("content://$auth/status"), null)
        } catch (_: Throwable) {}
        try {
            context.sendBroadcast(
                Intent("com.xiaomi.deviceStatusChanged").apply {
                    setPackage(PhoneHookContracts.MIUI_ASSISTANT_PKG)
                }
            )
            context.sendBroadcast(
                Intent("com.xiaomi.deviceStatusChanged").apply {
                    setPackage(PhoneHookContracts.MIUI_SECURITY_PKG)
                }
            )
        } catch (_: Throwable) {}
    }

    // ---------- 2. 蓝牙电量兜底桥（仅状态栏/设置；电量小组件屏蔽手表蓝牙HFP电量，防止重复显示成“耳机”） ----------

    private fun hookBluetoothBatteryLevel(lpparam: LoadPackageParam) {
        val isBatteryWidgetHost = lpparam.packageName == PhoneHookContracts.MIUI_ASSISTANT_PKG ||
            lpparam.packageName == PhoneHookContracts.MIUI_SECURITY_PKG
        try {
            val deviceCls = XposedHelpers.findClass("android.bluetooth.BluetoothDevice", lpparam.classLoader)
            XposedBridge.hookAllMethods(deviceCls, "getBatteryLevel", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val dev = param.thisObject as? BluetoothDevice ?: return
                    val devName = try { dev.name.orEmpty() } catch (_: Throwable) { "" }
                    val lower = devName.lowercase()
                    // 绝不干扰真实蓝牙耳机/音箱的电量
                    if (lower.contains("buds") || lower.contains("airdots") || lower.contains("earphone") ||
                        lower.contains("headset") || lower.contains("耳机") || lower.contains("airpods")
                    ) return
                    val st = pullFromPhoneProvider(appCtxRef?.get(), force = false)
                    val matchesMac = st.mac.isNotBlank() && st.mac.equals(dev.address, ignoreCase = true)
                    val matchesName = devName.isNotBlank() && (
                        devName.equals(st.name, ignoreCase = true) ||
                            devName.contains("Galaxy Watch", ignoreCase = true) ||
                            devName.contains("SM-L300", ignoreCase = true)
                        )
                    if (matchesMac || matchesName) {
                        if (isBatteryWidgetHost) {
                            // 桌面电量小组件已由 DeviceProvider (device_type=2) 以「手表图标」展示，
                            // 此处对蓝牙 HFP 通道返回 -1，彻底杜绝把同一块手表重复渲染成一个「耳机图标」！
                            param.result = -1
                        } else if (st.online && st.battery in 0..100) {
                            param.result = st.battery
                        }
                    }
                }
            })
            XposedBridge.log("$TAG BluetoothDevice.getBatteryLevel hooked in ${lpparam.packageName} (suppressWidgetDup=$isBatteryWidgetHost)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBluetoothBatteryLevel failed: $t")
        }
    }
}
