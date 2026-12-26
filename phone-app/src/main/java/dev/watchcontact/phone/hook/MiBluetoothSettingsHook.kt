package dev.watchcontact.phone.hook

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.Uri
import android.os.Bundle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference

/**
 * 小米蓝牙设置（com.android.settings）三星手表原生生态伪装 Hook：
 *
 * 在小米 15「设置 -> 蓝牙」列表及设备详情页中，为已连接的 Galaxy Watch 7 注入标准蓝牙元数据：
 * - METADATA_DEVICE_TYPE (17) -> "Watch"（触发蓝牙详情页显示手表专属图标与卡片结构）
 * - METADATA_MANUFACTURER_NAME (0) -> "Samsung · 生态互联"
 * - METADATA_MODEL_NAME (1) -> 实时手表名称（如 Galaxy Watch7）
 * - METADATA_MAIN_BATTERY (18) / METADATA_MAIN_CHARGING (19) -> 手表实时电量与充电状态
 * - CachedBluetoothDevice.getBatteryLevel() -> 返回手表实时电量（蓝牙列表直接显示电量）
 *
 * 底层通信协议 100% 保持原样，不破坏任何三星原生通道。
 */
object MiBluetoothSettingsHook {

    private const val TAG = "GWContact/MiBtSettings"
    const val TARGET_PACKAGE = "com.android.settings"
    val TARGET_PACKAGES = setOf(
        "com.android.settings",
        "com.xiaomi.bluetooth",
        "com.milink.service",
        "com.android.bluetooth"
    )

    private const val METADATA_MANUFACTURER_NAME = 0
    private const val METADATA_MODEL_NAME = 1
    private const val METADATA_MAIN_ICON = 5
    private const val METADATA_DEVICE_TYPE = 17
    private const val METADATA_MAIN_BATTERY = 18
    private const val METADATA_MAIN_CHARGING = 19
    private const val WATCH_ICON_URI = "content://dev.watchcontact.phone.state/watch_icon.webp"

    @Volatile private var ctxRef: WeakReference<Context>? = null
    @Volatile private var cachedBundle: Bundle? = null
    @Volatile private var cachedAt: Long = 0L

    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(PhoneHookContracts.PHONE_APP_PKG, "gw_phone_watch_state").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return
        val cl = lpparam.classLoader

        try {
            val appCls = XposedHelpers.findClass("android.app.Application", cl)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    (param.thisObject as? Context)?.let { ctxRef = WeakReference(it.applicationContext) }
                }
            })
        } catch (_: Throwable) {}

        // 1. 注入 BluetoothDevice.getMetadata(int) -> 手表类型、型号名与实时电量
        try {
            XposedBridge.hookAllMethods(BluetoothDevice::class.java, "getMetadata", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val dev = param.thisObject as? BluetoothDevice ?: return
                    val key = param.args.firstOrNull() as? Int ?: return
                    val state = readWatchState()
                    if (!isTargetWatch(dev, state)) return
                    val watchName = state.name.ifBlank { "Galaxy Watch 7" }
                    when (key) {
                        METADATA_MAIN_ICON -> param.result = WATCH_ICON_URI.toByteArray(Charsets.UTF_8)
                        METADATA_DEVICE_TYPE -> param.result = "Watch".toByteArray(Charsets.UTF_8)
                        METADATA_MANUFACTURER_NAME -> param.result = "Samsung · 生态互联".toByteArray(Charsets.UTF_8)
                        METADATA_MODEL_NAME -> param.result = watchName.toByteArray(Charsets.UTF_8)
                        METADATA_MAIN_BATTERY -> if (state.online && state.battery in 0..100) {
                            param.result = state.battery.toString().toByteArray(Charsets.UTF_8)
                        }
                        METADATA_MAIN_CHARGING -> if (state.online) {
                            param.result = state.charging.toString().toByteArray(Charsets.UTF_8)
                        }
                    }
                }
            })
            XposedBridge.log("$TAG BluetoothDevice.getMetadata hook armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG getMetadata hook failed: $t")
        }

        // 2. 注入 CachedBluetoothDevice.getBatteryLevel() -> 蓝牙列表直接显示手表电量
        try {
            val cachedCls = XposedHelpers.findClassIfExists(
                "com.android.settingslib.bluetooth.CachedBluetoothDevice",
                cl
            )
            if (cachedCls != null) {
                XposedBridge.hookAllMethods(cachedCls, "getBatteryLevel", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cur = param.result as? Int ?: -1
                        if (cur in 0..100) return
                        val dev = try {
                            XposedHelpers.callMethod(param.thisObject, "getDevice") as? BluetoothDevice
                        } catch (_: Throwable) { null } ?: return
                        val state = readWatchState()
                        if (state.online && state.battery in 0..100 && isTargetWatch(dev, state)) {
                            param.result = state.battery
                        }
                    }
                })
                XposedBridge.log("$TAG CachedBluetoothDevice.getBatteryLevel hook armed")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG CachedBluetoothDevice hook failed: $t")
        }

        // 3. 在 com.xiaomi.bluetooth 进程中接入小米手表原生 BluetoothUnlockService 通道
        if (lpparam.packageName == "com.xiaomi.bluetooth") {
            try {
                val unlockCls = XposedHelpers.findClassIfExists(
                    "com.android.bluetooth.ble.BluetoothUnlockService",
                    cl
                )
                if (unlockCls != null) {
                    for (m in listOf("isUnlockDeviceConnected", "isDeviceSupported", "isBleUnlockEnabled")) {
                        try {
                            XposedBridge.hookAllMethods(unlockCls, m, object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    if (param.result == true) return
                                    val st = readWatchState()
                                    if (st.online) param.result = true
                                }
                            })
                        } catch (_: Throwable) {}
                    }
                    XposedBridge.log("$TAG com.xiaomi.bluetooth BluetoothUnlockService hook armed")
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG BluetoothUnlockService hook failed: $t")
            }
        }
    }

    private data class WatchState(
        val online: Boolean,
        val mac: String,
        val name: String,
        val battery: Int,
        val charging: Boolean
    )

    private fun isTargetWatch(dev: BluetoothDevice, state: WatchState): Boolean {
        val addr = try { dev.address.orEmpty() } catch (_: Throwable) { "" }
        if (state.mac.isNotBlank() && addr.equals(state.mac, ignoreCase = true)) return true
        val n = try { dev.name.orEmpty() } catch (_: Throwable) { "" }
        return n.contains("Galaxy Watch", ignoreCase = true) ||
            n.contains("SM-L300", ignoreCase = true) ||
            (state.name.isNotBlank() && n.equals(state.name, ignoreCase = true))
    }

    private fun readWatchState(): WatchState {
        val now = System.currentTimeMillis()
        val cached = cachedBundle
        if (cached != null && now - cachedAt < 3_000L) {
            return bundleToState(cached)
        }
        val ctx = ctxRef?.get()
        if (ctx != null) {
            try {
                val res = ctx.contentResolver.call(
                    Uri.parse("content://dev.watchcontact.phone.state"),
                    PhoneHookContracts.METHOD_GET_WATCH_STATE,
                    null,
                    null
                )
                if (res != null) {
                    cachedBundle = res
                    cachedAt = now
                    return bundleToState(res)
                }
            } catch (_: Throwable) {}
        }
        return try {
            sharedPrefs.reload()
            WatchState(
                online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false),
                mac = sharedPrefs.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty(),
                name = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch 7").orEmpty(),
                battery = sharedPrefs.getInt(PhoneHookContracts.EXTRA_BATTERY, -1),
                charging = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_CHARGING, false)
            )
        } catch (_: Throwable) {
            WatchState(false, "", "Galaxy Watch 7", -1, false)
        }
    }

    private fun bundleToState(b: Bundle) = WatchState(
        online = b.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false),
        mac = b.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty(),
        name = b.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch 7").orEmpty(),
        battery = b.getInt(PhoneHookContracts.EXTRA_BATTERY, -1),
        charging = b.getBoolean(PhoneHookContracts.EXTRA_CHARGING, false)
    )
}
