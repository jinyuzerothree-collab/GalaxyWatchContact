package dev.watchcontact.watch.hook

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Message
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * 三星原生耳机控制器（com.samsung.android.watch.budscontroller）
 * + 三星原生电池磁贴（com.samsung.android.watch.batterytile）
 * + Wear OS 系统设置/状态栏（BluetoothDevice.getBatteryLevel）全链路桥接 Hook。
 *
 * 真实 DEX 类/字段名实锤（已纠正 jadx Windows 大小写重命名 p026k1/f3257l -> 真实 k1/l）：
 * - BudsController (v1.0.08.47):
 *     - k1.e (BudsConnectionManager): 静态单例 l, 监听器列表 b, 检查中标志 f, 超时 Handler h, 方法 h()/a()/b()
 *     - l1.a (BudsInfoData 单例): a() 返回单例, 字段 a(addr) b(name) c(alias) d(btName) e(btAlias)
 *       f(connState) g(model=7) h(batL) i(batR) j(batCase) m(coupled) n(placeL) o(placeR) p(noise) z(spatial) B(spatialSup)
 *     - K1.b (BudsPresenter): 字段 a(BudsActivity), 方法 h()/g(int)/d(int, l1.a, BluetoothDevice)
 *     - m1.a (Tile 刷新单例): a().b()
 *     - o1.f (GET_BUDS_DATA 广播接收器)
 *     - d1.e.b(Context, String, String): DataLayer 发包入口
 * - BatteryTile:
 *     - K0.K: d() / e(int) 磁贴渲染入口
 *     - l1.b: a() 清空耳机电量
 *     - l1.c: a().a.a (手机电量)
 *     - u.a: p(...) 写入三段电量, a(Context) 刷新磁贴
 *     - S0.a: 静态 WeakReference h, H0(pref, key, val)
 */
object BudsControllerHook {

    private const val TAG = "GWContact/BudsHook"
    private const val PKG_BUDS = HookContracts.PKG_BUDS
    private const val PKG_BATTERY_TILE = HookContracts.PKG_BATTERY_TILE
    private const val PREFS_NAME = "gw_contact_state_cache"
    private const val STALE_MS = 10 * 60 * 1000L

    val HANDLED_PACKAGES = setOf(
        PKG_BUDS,
        PKG_BATTERY_TILE,
        HookContracts.PKG_WEAR_SETTINGS,
        HookContracts.PKG_SAMSUNG_SYSUI,
        HookContracts.PKG_WEAR_SYSUI,
        HookContracts.PKG_ANDROID_SETTINGS,
        HookContracts.PKG_ANDROID_SYSUI
    )

    private data class CachedBudsState(
        val address: String,
        val name: String,
        val connected: Boolean,
        val level: Int,
        val left: Int,
        val right: Int,
        val box: Int,
        val noiseControls: String,
        val supportsNoise: Boolean,
        val spatialSupported: Boolean,
        val spatialEnabled: Boolean,
        val updatedAt: Long
    )

    private val batteryMap = ConcurrentHashMap<String, Pair<Int, Long>>()
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(HookContracts.WATCH_APP_PKG, PREFS_NAME).apply {
            makeWorldReadable()
        }
    }
    @Volatile private var latestState: CachedBudsState? = null
    @Volatile private var latestPhoneBattery: Int = -1
    @Volatile private var latestPhoneLinked: Boolean = false
    @Volatile private var ambientLevel: Int = 2
    @Volatile private var ancLevel: Int = 2
    @Volatile private var lastPrefsPullAt: Long = 0L
    @Volatile private var syncServiceRef: WeakReference<Any>? = null
    @Volatile private var appContextRef: WeakReference<Context>? = null

    fun handle(lpparam: LoadPackageParam) {
        hookBatteryLevel(lpparam)
        registerReceiverOnAppCreate(lpparam)

        when (lpparam.packageName) {
            PKG_BUDS -> {
                hookBudsSyncService(lpparam)
                hookBudsPresenterAndActivity(lpparam)
                hookBudsConnectionManager(lpparam)
                hookBudsBatteryTileResponder(lpparam)
                hookBudsDataLayerSend(lpparam)
            }
            PKG_BATTERY_TILE -> {
                hookSamsungBatteryTile(lpparam)
            }
        }
    }

    // ---------- 辅助：兼容真实 DEX 符号与 jadx 重命名 ----------

    private fun findClassAny(cl: ClassLoader, vararg names: String): Class<*>? {
        for (n in names) {
            val c = XposedHelpers.findClassIfExists(n, cl)
            if (c != null) return c
        }
        return null
    }

    private fun setFieldAny(obj: Any, value: Any?, vararg names: String) {
        for (n in names) {
            try {
                XposedHelpers.setObjectField(obj, n, value)
                return
            } catch (_: Throwable) {}
        }
    }

    private fun setIntFieldAny(obj: Any, value: Int, vararg names: String) {
        for (n in names) {
            try {
                XposedHelpers.setIntField(obj, n, value)
                return
            } catch (_: Throwable) {}
        }
    }

    private fun setBoolFieldAny(obj: Any, value: Boolean, vararg names: String) {
        for (n in names) {
            try {
                XposedHelpers.setBooleanField(obj, n, value)
                return
            } catch (_: Throwable) {}
        }
    }

    private fun getFieldAny(obj: Any, vararg names: String): Any? {
        for (n in names) {
            try {
                return XposedHelpers.getObjectField(obj, n)
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun getStaticFieldAny(cls: Class<*>, vararg names: String): Any? {
        for (n in names) {
            try {
                return XposedHelpers.getStaticObjectField(cls, n)
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun setStaticFieldAny(cls: Class<*>, value: Any?, vararg names: String) {
        for (n in names) {
            try {
                XposedHelpers.setStaticObjectField(cls, n, value)
                return
            } catch (_: Throwable) {}
        }
    }

    // ---------- 0. 通过 LSPosed XSharedPreferences 无阻碍同步拉取状态 ----------

    private fun pullSnapshot(force: Boolean = false): CachedBudsState? {
        val now = System.currentTimeMillis()
        if (!force && now - lastPrefsPullAt < 1200L && latestState != null) {
            return latestState
        }
        lastPrefsPullAt = now
        try {
            sharedPrefs.reload()
            val phoneLinked = sharedPrefs.getBoolean(HookContracts.EXTRA_PHONE_LINKED, false)
            val phoneBat = sharedPrefs.getInt(HookContracts.EXTRA_PHONE_BATTERY, -1)
            latestPhoneLinked = phoneLinked
            latestPhoneBattery = if (phoneLinked && phoneBat in 0..100) phoneBat else -1

            val updatedAt = sharedPrefs.getLong("updated_at", 0L)
            val connected = sharedPrefs.getBoolean(HookContracts.EXTRA_CONNECTED, false)
            val address = sharedPrefs.getString(HookContracts.EXTRA_ADDRESS, "").orEmpty()
            val level = sharedPrefs.getInt(HookContracts.EXTRA_LEVEL, -1)
            val fresh = updatedAt > 0L && (now - updatedAt) < STALE_MS

            if (address.isNotBlank() && level in 1..100 && fresh) {
                batteryMap[address] = level to now
            }
            if (connected && address.isNotBlank() && fresh) {
                val st = CachedBudsState(
                    address = address,
                    name = sharedPrefs.getString(HookContracts.EXTRA_NAME, "Xiaomi Buds").orEmpty().ifBlank { "Xiaomi Buds" },
                    connected = true,
                    level = level,
                    left = sharedPrefs.getInt(HookContracts.EXTRA_BATTERY_L, level),
                    right = sharedPrefs.getInt(HookContracts.EXTRA_BATTERY_R, level),
                    box = sharedPrefs.getInt(HookContracts.EXTRA_BATTERY_C, -1),
                    noiseControls = sharedPrefs.getString(HookContracts.EXTRA_NOISE_MODE, "off").orEmpty().ifBlank { "off" },
                    supportsNoise = sharedPrefs.getBoolean(HookContracts.EXTRA_SUPPORTS_NOISE, false),
                    spatialSupported = sharedPrefs.getBoolean(HookContracts.EXTRA_SPATIAL_SUPPORTED, false),
                    spatialEnabled = sharedPrefs.getBoolean(HookContracts.EXTRA_SPATIAL_ENABLED, false),
                    updatedAt = updatedAt
                )
                latestState = st
                return st
            } else if (!connected && fresh) {
                latestState = null
                return null
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG XSharedPreferences pull error: $t")
        }
        return latestState
    }

    // ---------- 1. 蓝牙框架电池桥（Wear Settings / SysUI / 通用 Wear OS） ----------

    private fun hookBatteryLevel(lpparam: LoadPackageParam) {
        try {
            val deviceCls = XposedHelpers.findClass("android.bluetooth.BluetoothDevice", lpparam.classLoader)
            XposedBridge.hookAllMethods(deviceCls, "getBatteryLevel", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val device = param.thisObject as? BluetoothDevice ?: return
                    val addr = device.address ?: return
                    var entry = batteryMap[addr]
                    if (entry == null || System.currentTimeMillis() - entry.second > 5000L) {
                        pullSnapshot(force = false)
                        entry = batteryMap[addr]
                    }
                    if (entry == null) return
                    val (level, at) = entry
                    if (System.currentTimeMillis() - at > STALE_MS) return
                    val cur = param.result as? Int ?: -1
                    if (level in 1..100 && (cur < 0 || cur > 100 || cur != level)) {
                        param.result = level
                    }
                }
            })
            XposedBridge.log("$TAG getBatteryLevel hooked in ${lpparam.packageName}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBatteryLevel failed: $t")
        }
    }

    private fun registerReceiverOnAppCreate(lpparam: LoadPackageParam) {
        try {
            val appCls = XposedHelpers.findClass("android.app.Application", lpparam.classLoader)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appContextRef = WeakReference(app)
                    val filter = IntentFilter().apply {
                        addAction(HookContracts.ACTION_BUDS_STATE)
                        addAction(HookContracts.ACTION_LEGACY_EARBUDS_BATTERY)
                        addAction(HookContracts.ACTION_PHONE_BATTERY)
                    }
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            onBridgeBroadcast(context, intent, lpparam)
                        }
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= 33) {
                            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                        } else {
                            @Suppress("DEPRECATION")
                            app.registerReceiver(receiver, filter)
                        }
                        XposedBridge.log("$TAG receiver registered in ${lpparam.packageName}")
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG registerReceiver failed: $t")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerReceiverOnAppCreate failed: $t")
        }
    }

    private fun onBridgeBroadcast(context: Context, intent: Intent, lpparam: LoadPackageParam) {
        if (intent.action == HookContracts.ACTION_PHONE_BATTERY) {
            latestPhoneLinked = intent.getBooleanExtra(HookContracts.EXTRA_PHONE_LINKED, false)
            latestPhoneBattery = intent.getIntExtra(HookContracts.EXTRA_PHONE_BATTERY, -1)
            if (lpparam.packageName == PKG_BATTERY_TILE) {
                injectIntoSamsungBatteryTile(context, lpparam.classLoader, triggerTileRefresh = true)
            }
            return
        }

        val address = intent.getStringExtra(HookContracts.EXTRA_ADDRESS).orEmpty()
        val level = intent.getIntExtra(HookContracts.EXTRA_LEVEL, -1)
        if (address.isNotBlank() && level in 1..100) {
            batteryMap[address] = level to System.currentTimeMillis()
        }
        if (intent.action != HookContracts.ACTION_BUDS_STATE) return

        val connected = intent.getBooleanExtra(HookContracts.EXTRA_CONNECTED, false)
        val state = if (connected && address.isNotBlank()) {
            CachedBudsState(
                address = address,
                name = intent.getStringExtra(HookContracts.EXTRA_NAME).orEmpty().ifBlank { "Xiaomi Buds" },
                connected = true,
                level = level,
                left = intent.getIntExtra(HookContracts.EXTRA_BATTERY_L, level),
                right = intent.getIntExtra(HookContracts.EXTRA_BATTERY_R, level),
                box = intent.getIntExtra(HookContracts.EXTRA_BATTERY_C, -1),
                noiseControls = intent.getStringExtra(HookContracts.EXTRA_NOISE_MODE).orEmpty().ifBlank { "off" },
                supportsNoise = intent.getBooleanExtra(HookContracts.EXTRA_SUPPORTS_NOISE, false),
                spatialSupported = intent.getBooleanExtra(HookContracts.EXTRA_SPATIAL_SUPPORTED, false),
                spatialEnabled = intent.getBooleanExtra(HookContracts.EXTRA_SPATIAL_ENABLED, false),
                updatedAt = System.currentTimeMillis()
            )
        } else {
            null
        }
        latestState = state

        when (lpparam.packageName) {
            PKG_BUDS -> if (state != null) injectIntoBudsController(context, state, lpparam.classLoader)
            PKG_BATTERY_TILE -> injectIntoSamsungBatteryTile(context, lpparam.classLoader, triggerTileRefresh = true)
        }
    }

    // ---------- 2. 原生 BudsController SyncService 捕获与状态注入 ----------

    private fun hookBudsSyncService(lpparam: LoadPackageParam) {
        try {
            val syncCls = XposedHelpers.findClass(
                "com.samsung.android.watch.budscontroller.companion.sync.SyncService",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(syncCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val svc = param.thisObject ?: return
                    syncServiceRef = WeakReference(svc)
                    XposedBridge.log("$TAG SyncService captured")
                    val ctx = appContextRef?.get() ?: (svc as? Context) ?: return
                    val st = pullSnapshot(force = true)
                    if (st != null && st.connected) {
                        injectIntoBudsController(ctx, st, lpparam.classLoader)
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBudsSyncService failed: $t")
        }
    }

    // ---------- 2.5 原生 BudsActivity / BudsPresenter 防掉回"请连接耳机" ----------

    private fun hookBudsPresenterAndActivity(lpparam: LoadPackageParam) {
        try {
            val actCls = XposedHelpers.findClassIfExists(
                "$PKG_BUDS.ui.main.BudsActivity",
                lpparam.classLoader
            )
            if (actCls != null) {
                XposedBridge.hookAllMethods(actCls, "onCreate", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? Context ?: return
                        appContextRef = WeakReference(act.applicationContext ?: act)
                        val st = pullSnapshot(force = true)
                        if (st != null && st.connected) {
                            persistBudsPrefs(act, st)
                            populateBudsSingleton(st, lpparam.classLoader)
                            XposedBridge.log("$TAG BudsActivity.onCreate pre-seeded for ${st.name}")
                        }
                    }
                })
                XposedBridge.hookAllMethods(actCls, "onResume", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? Context ?: return
                        val st = pullSnapshot(force = true)
                        if (st != null && st.connected) {
                            persistBudsPrefs(act, st)
                            populateBudsSingleton(st, lpparam.classLoader)
                            injectIntoBudsController(act, st, lpparam.classLoader)
                        } else {
                            sendCmdToBridge(act, "refresh", "", "")
                        }
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBudsActivity failed: $t")
        }

        try {
            val presenterCls = XposedHelpers.findClassIfExists("K1.b", lpparam.classLoader)
            if (presenterCls != null) {
                XposedBridge.hookAllMethods(presenterCls, "h", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val act = (getFieldAny(param.thisObject, "a", "f592a") as? Context) ?: appContextRef?.get()
                        val st = pullSnapshot(force = false)
                        if (st != null && st.connected && act != null) {
                            persistBudsPrefs(act, st)
                            populateBudsSingleton(st, lpparam.classLoader)
                        }
                    }
                })
                XposedBridge.hookAllMethods(presenterCls, "g", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val st = latestState ?: pullSnapshot(force = false) ?: return
                        if (!st.connected) return
                        val connType = param.args.firstOrNull() as? Int ?: return
                        if (connType == 0 || connType == 3) {
                            param.args[0] = 2
                            XposedBridge.log("$TAG BudsPresenter.g($connType -> 2) forced for ${st.name}")
                        }
                    }
                })
                XposedBridge.hookAllMethods(presenterCls, "d", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val st = latestState ?: return
                        if (!st.connected) return
                        val connType = param.args.firstOrNull() as? Int ?: return
                        if (connType == 0 || connType == 3) {
                            param.args[0] = 2
                        }
                    }
                })
                XposedBridge.log("$TAG BudsPresenter(K1.b) connectionType guard armed")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBudsPresenter failed: $t")
        }
    }

    // ---------- 2.6 拦截 BudsConnectionManager (真实 DEX 类名 k1.e) ----------

    private fun hookBudsConnectionManager(lpparam: LoadPackageParam) {
        try {
            val connMgrCls = findClassAny(lpparam.classLoader, "k1.e", "p026k1.e")
            if (connMgrCls == null) {
                XposedBridge.log("$TAG BudsConnectionManager class not found")
                return
            }
            val interceptor = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val mgr = param.thisObject ?: return
                    val ctx = appContextRef?.get()
                    val st = pullSnapshot(force = false) ?: return
                    if (!st.connected) return

                    if (ctx != null) persistBudsPrefs(ctx, st)
                    val singleton = populateBudsSingleton(st, lpparam.classLoader)

                    setBoolFieldAny(mgr, false, "f", "f3262f")
                    (getFieldAny(mgr, "h") as? Handler)?.removeCallbacksAndMessages(null)

                    val listeners = getFieldAny(mgr, "b", "f3259b") as? List<*>
                    if (listeners != null && singleton != null) {
                        for (listener in ArrayList(listeners)) {
                            if (listener == null) continue
                            try {
                                XposedHelpers.callMethod(listener, "d", 2, singleton, null)
                            } catch (_: Throwable) {}
                        }
                    }

                    XposedBridge.log("$TAG BudsConnectionManager(${connMgrCls.name}).${param.method.name}() bridged -> connected (${st.name})")
                    param.result = null
                }
            }
            XposedBridge.hookAllMethods(connMgrCls, "h", interceptor)
            XposedBridge.hookAllMethods(connMgrCls, "a", interceptor)
            XposedBridge.hookAllMethods(connMgrCls, "b", interceptor)
            XposedBridge.log("$TAG BudsConnectionManager(${connMgrCls.name}) hooked")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBudsConnectionManager failed: $t")
        }
    }

    // ---------- 2.7 BudsController 响应 BatteryTile 的 GET_BUDS_DATA 查询 ----------

    private fun hookBudsBatteryTileResponder(lpparam: LoadPackageParam) {
        val responder = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val ctx = param.args.getOrNull(0) as? Context ?: appContextRef?.get() ?: return
                val intent = param.args.getOrNull(1) as? Intent ?: return
                if (intent.action != "com.samsung.android.watch.budscontroller.GET_BUDS_DATA") return
                if (!intent.getBooleanExtra("get_battery", false)) return
                val st = pullSnapshot(force = true) ?: return
                if (!st.connected) return

                val lVal = if (st.left >= 0) st.left else st.level
                val rVal = if (st.right >= 0) st.right else st.level
                val reply = Intent(HookContracts.ACTION_SAMSUNG_TILE_BUDS_DATA).apply {
                    setPackage(PKG_BATTERY_TILE)
                    putExtra("left_battery", lVal.toString())
                    putExtra("right_battery", rVal.toString())
                    putExtra("case_battery", st.box.toString())
                    putExtra("left_charging", "false")
                    putExtra("right_charging", "false")
                    putExtra("case_charging", "false")
                    putExtra("connection_state", "connected")
                    putExtra("address", st.address)
                    putExtra("buds_name", st.name)
                }
                ctx.sendBroadcast(reply)
                XposedBridge.log("$TAG replied GET_BUDS_DATA -> BatteryTile (${st.name} L=$lVal R=$rVal C=${st.box})")
                param.result = null
            }
        }
        try {
            val rxCls = XposedHelpers.findClassIfExists(
                "$PKG_BUDS.receiver.BatteryTileBroadcastReceiver",
                lpparam.classLoader
            )
            if (rxCls != null) XposedBridge.hookAllMethods(rxCls, "onReceive", responder)
        } catch (_: Throwable) {}
        try {
            val fCls = findClassAny(lpparam.classLoader, "o1.f", "p036o1.f")
            if (fCls != null) XposedBridge.hookAllMethods(fCls, "onReceive", responder)
        } catch (_: Throwable) {}
    }

    // ---------- 2.8 三星原生 BatteryTile (com.samsung.android.watch.batterytile) 直接注入 ----------

    private fun hookSamsungBatteryTile(lpparam: LoadPackageParam) {
        try {
            val kCls = XposedHelpers.findClassIfExists("K0.K", lpparam.classLoader)
            if (kCls != null) {
                val preRenderHook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ctx = appContextRef?.get() ?: return
                        pullSnapshot(force = false)
                        injectIntoSamsungBatteryTile(ctx, lpparam.classLoader, triggerTileRefresh = false)
                    }
                }
                XposedBridge.hookAllMethods(kCls, "e", preRenderHook)
                XposedBridge.hookAllMethods(kCls, "d", preRenderHook)
                XposedBridge.log("$TAG BatteryTile K0.K.d/e hooked")
            }

            val budsModelCls = findClassAny(lpparam.classLoader, "l1.b", "p029l1.b")
            if (budsModelCls != null) {
                XposedBridge.hookAllMethods(budsModelCls, "a", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val st = latestState ?: pullSnapshot(force = false)
                        if (st != null && st.connected) {
                            XposedBridge.log("$TAG blocked BatteryTile ${budsModelCls.name}.a() clear while ${st.name} connected")
                            param.result = null
                        }
                    }
                })
                XposedBridge.log("$TAG BatteryTile ${budsModelCls.name}.a guard armed")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookSamsungBatteryTile failed: $t")
        }
    }

    private fun injectIntoSamsungBatteryTile(context: Context, cl: ClassLoader, triggerTileRefresh: Boolean) {
        try {
            val s0Cls = XposedHelpers.findClassIfExists("S0.a", cl)
            if (s0Cls != null) {
                val curRef = getStaticFieldAny(s0Cls, "h", "f1148h") as? WeakReference<*>
                if (curRef?.get() == null) {
                    setStaticFieldAny(s0Cls, WeakReference(context.applicationContext ?: context), "h", "f1148h")
                }
            }

            val uCls = findClassAny(cl, "u.a", "p041u.a")
            val st = latestState
            if (uCls != null && st != null && st.connected) {
                val l = if (st.left >= 0) st.left else st.level
                val r = if (st.right >= 0) st.right else st.level
                val c = st.box
                val combined = when {
                    l >= 0 && r >= 0 -> minOf(l, r)
                    l >= 0 -> l
                    r >= 0 -> r
                    else -> st.level
                }
                if (combined >= 0 || l >= 0 || r >= 0 || c >= 0) {
                    XposedHelpers.callStaticMethod(
                        uCls,
                        "p",
                        combined, 0,
                        l, 0,
                        r, 0,
                        c, 0,
                        0,
                        st.address,
                        st.name
                    )
                }
            }

            if (s0Cls != null && latestPhoneLinked && latestPhoneBattery in 0..100) {
                try {
                    XposedHelpers.callStaticMethod(s0Cls, "H0", "mobile_battery_info", ".battery_level", latestPhoneBattery)
                    XposedHelpers.callStaticMethod(s0Cls, "H0", "mobile_battery_info", ".battery_charging_state", 0)
                    val mobileCls = findClassAny(cl, "l1.c", "p029l1.c")
                    if (mobileCls != null) {
                        val mc = XposedHelpers.callStaticMethod(mobileCls, "a")
                        val info = getFieldAny(mc, "a", "f3792a")
                        if (info != null) setIntFieldAny(info, latestPhoneBattery, "a", "f3781a")
                    }
                } catch (_: Throwable) {}
            }

            if (triggerTileRefresh && uCls != null) {
                XposedHelpers.callStaticMethod(uCls, "a", context)
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG injectIntoSamsungBatteryTile failed: $t")
        }
    }

    private fun persistBudsPrefs(context: Context, st: CachedBudsState) {
        try {
            context.getSharedPreferences("preference_buds_info", Context.MODE_PRIVATE).edit()
                .putString("preference_buds_info.buds_address", st.address)
                .putString("preference_buds_info.buds_name", st.name)
                .putString("preference_buds_info.buds_alias", st.name)
                .putString("preference_buds_info.buds_bt_name", st.name)
                .putString("preference_buds_info.buds_bt_alias", st.name)
                .putInt("preference_buds_info.buds_model", 11)
                .putString("preference_buds_info.buds_noise_control", st.noiseControls)
                .putBoolean("preference_buds_info.buds_is_spatial_audio_support", st.spatialSupported)
                .putBoolean("preference_buds_info.buds_spatial_audio", st.spatialEnabled)
                .apply()

            context.getSharedPreferences("preference_connection_info", Context.MODE_PRIVATE).edit()
                .putInt("preference_connection_info.connection_type", if (st.connected) 2 else 0)
                .putInt("preference_connection_info.last_connection_type", 2)
                .apply()
        } catch (t: Throwable) {
            XposedBridge.log("$TAG persistBudsPrefs failed: $t")
        }
    }

    /** 写入三星 BudsController 内存单例 l1.a 并计算合成电量 */
    private fun populateBudsSingleton(st: CachedBudsState, cl: ClassLoader): Any? {
        return try {
            val stateCls = findClassAny(cl, "l1.a", "p028l1.a") ?: return null
            val singleton = XposedHelpers.callStaticMethod(stateCls, "a") ?: return null
            val lVal = if (st.left >= 0) st.left else st.level.coerceAtLeast(0)
            val rVal = if (st.right >= 0) st.right else st.level.coerceAtLeast(0)
            val cVal = st.box.coerceAtLeast(0)
            setFieldAny(singleton, st.address, "a", "f3336a")
            setFieldAny(singleton, st.name, "b", "f3337b")
            setFieldAny(singleton, st.name, "c", "f3338c")
            setFieldAny(singleton, st.name, "d")
            setFieldAny(singleton, st.name, "e", "f3339e")
            setFieldAny(singleton, if (st.connected) "connected" else "disconnected", "f", "f3340f")
            setIntFieldAny(singleton, 11, "g", "f3341g")
            setIntFieldAny(singleton, lVal, "h")
            setIntFieldAny(singleton, rVal, "i")
            setIntFieldAny(singleton, cVal, "j", "f3342j")
            setBoolFieldAny(singleton, true, "m", "f3345m")
            setFieldAny(singleton, "in_ear", "n", "f3346n")
            setFieldAny(singleton, "in_ear", "o", "f3347o")
            setFieldAny(singleton, st.noiseControls, "p", "f3348p")
            setIntFieldAny(singleton, ambientLevel, "C", "f3329C")
            setIntFieldAny(singleton, ancLevel, "D", "f3330D")
            setIntFieldAny(singleton, 4, "F", "f3332F")
            setIntFieldAny(singleton, 4, "G", "f3333G")
            setBoolFieldAny(singleton, st.spatialSupported, "B")
            setBoolFieldAny(singleton, st.spatialEnabled, "z", "f3358z")
            try { XposedHelpers.callMethod(singleton, "c") } catch (_: Throwable) {}
            singleton
        } catch (t: Throwable) {
            XposedBridge.log("$TAG populateBudsSingleton failed: $t")
            null
        }
    }

    private fun injectIntoBudsController(context: Context, st: CachedBudsState, cl: ClassLoader) {
        persistBudsPrefs(context, st)
        val singleton = populateBudsSingleton(st, cl)

        val syncSvc = syncServiceRef?.get()
        if (syncSvc != null) {
            try {
                if (dispatchToSyncServiceWorker(syncSvc, buildProviderJson(st)) &&
                    dispatchToSyncServiceWorker(syncSvc, buildDeviceJson(st))
                ) {
                    XposedBridge.log("$TAG injected via SyncService worker: ${st.name} L=${st.left} R=${st.right} C=${st.box} mode=${st.noiseControls}")
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG SyncService dispatch fallback: $t")
            }
        }

        try {
            val connMgrCls = findClassAny(cl, "k1.e", "p026k1.e")
            if (connMgrCls != null && singleton != null) {
                val mgr = getStaticFieldAny(connMgrCls, "l", "f3257l")
                val listeners = if (mgr != null) getFieldAny(mgr, "b", "f3259b") as? List<*> else null
                if (listeners != null) {
                    for (listener in ArrayList(listeners)) {
                        if (listener == null) continue
                        try {
                            XposedHelpers.callMethod(listener, "d", 2, singleton, null)
                        } catch (_: Throwable) {}
                    }
                }
            }
            context.sendBroadcast(Intent("com.samsung.android.watch.budscontroller.ACTION_MSG_ID_GET_DEVICE_RSP").setPackage(PKG_BUDS))
            val tileRefreshCls = findClassAny(cl, "m1.a", "p030m1.a")
            if (tileRefreshCls != null) {
                val mgr = XposedHelpers.callStaticMethod(tileRefreshCls, "a")
                XposedHelpers.callMethod(mgr, "b")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG direct presenter refresh failed: $t")
        }
    }

    private fun dispatchToSyncServiceWorker(syncSvc: Any, jsonStr: String): Boolean {
        for (f in syncSvc.javaClass.declaredFields) {
            f.isAccessible = true
            val worker = f.get(syncSvc) ?: continue
            for (wf in worker.javaClass.declaredFields) {
                wf.isAccessible = true
                val cb = wf.get(worker)
                if (cb is android.os.Handler.Callback) {
                    val msg = Message.obtain().apply {
                        what = 1
                        obj = jsonStr
                    }
                    cb.handleMessage(msg)
                    return true
                }
            }
        }
        return false
    }

    private fun buildProviderJson(st: CachedBudsState): String = JSONObject().apply {
        put("msg_id", "changed_provider")
        put("req_id", (System.currentTimeMillis() % 100000).toInt())
        put("extra", JSONObject().apply {
            put("address", st.address)
            put("device_name", st.name)
            put("alias", st.name)
            put("bt_name", st.name)
            put("bt_alias", st.name)
            put("model", 11)
            put("connection_state", if (st.connected) "connected" else "disconnected")
        })
    }.toString()

    private fun buildDeviceJson(st: CachedBudsState): String = JSONObject().apply {
        put("msg_id", "changed_device")
        put("req_id", (System.currentTimeMillis() % 100000).toInt() + 1)
        put("extra", JSONObject().apply {
            put("address", st.address)
            put("battery_l", (if (st.left >= 0) st.left else st.level).coerceAtLeast(0))
            put("battery_r", (if (st.right >= 0) st.right else st.level).coerceAtLeast(0))
            put("battery_c", st.box.coerceAtLeast(0))
            put("battery_i", -1)
            put("color", "black")
            put("placement_l", "in_ear")
            put("placement_r", "in_ear")
            put("coupled", true)
            put("noise_controls", st.noiseControls)
            put("block_touch", false)
            put("touch_controls", true)
            put("one_earbud_anc", true)
            put("one_earbud_noise_controls", true)
            put("ambient_sound_volume", ambientLevel)
            put("max_ambient_sound_volume", 4)
            put("noise_canceling_level", ancLevel)
            put("max_noise_canceling_level", 4)
            if (st.spatialSupported) {
                put("360_audio", st.spatialEnabled)
                put("head_tracking", false)
            }
        })
    }.toString()

    // ---------- 3. 原生 BudsController 控制指令反接 ----------

    private fun hookBudsDataLayerSend(lpparam: LoadPackageParam) {
        val candidates = listOf("d1.e")
        for (clsName in candidates) {
            val cls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader) ?: continue
            for (m in cls.declaredMethods) {
                val p = m.parameterTypes
                if (p.size == 3 &&
                    Context::class.java.isAssignableFrom(p[0]) &&
                    p[1] == String::class.java &&
                    p[2] == String::class.java
                ) {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val ctx = param.args[0] as? Context ?: return
                            val jsonStr = param.args[2] as? String ?: return
                            if (interceptOutboundJson(ctx, jsonStr, lpparam.classLoader)) {
                                param.result = null
                            }
                        }
                    })
                    XposedBridge.log("$TAG DataLayer sendMessage hooked on $clsName.${m.name}")
                }
            }
        }
    }

    private fun interceptOutboundJson(context: Context, jsonStr: String, cl: ClassLoader): Boolean {
        val state = latestState ?: pullSnapshot(force = false) ?: return false
        return try {
            val root = JSONObject(jsonStr)
            val msgId = root.optString("msg_id")
            val extra = root.optJSONObject("extra")
            val addr = extra?.optString("address", "") ?: ""
            if (addr.isNotEmpty() && !addr.equals(state.address, ignoreCase = true)) {
                return false
            }
            when (msgId) {
                "set_device" -> {
                    if (extra != null && extra.has("noise_controls")) {
                        val mode = extra.optString("noise_controls")
                        sendCmdToBridge(context, "noise", mode, state.address)
                        val updated = state.copy(noiseControls = mode)
                        latestState = updated
                        injectIntoBudsController(context, updated, cl)
                        return true
                    }
                    if (extra != null && extra.has("ambient_sound_level")) {
                        val lvl = extra.optInt("ambient_sound_level", ambientLevel).coerceIn(0, 4)
                        ambientLevel = lvl
                        try {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                            if (am != null) {
                                val maxVol = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                                val target = ((lvl + 1) * maxVol / 5).coerceIn(1, maxVol)
                                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
                            }
                        } catch (_: Throwable) {}
                        injectIntoBudsController(context, state, cl)
                        return true
                    }
                    if (extra != null && extra.has("anc_level")) {
                        ancLevel = extra.optInt("anc_level", ancLevel).coerceIn(0, 4)
                        injectIntoBudsController(context, state, cl)
                        return true
                    }
                    if (extra != null && extra.has("360_audio")) {
                        val enabled = extra.optBoolean("360_audio")
                        sendCmdToBridge(context, "spatial", enabled.toString(), state.address)
                        val updated = state.copy(spatialEnabled = enabled)
                        latestState = updated
                        injectIntoBudsController(context, updated, cl)
                        return true
                    }
                    false
                }
                "get_provider", "get_device" -> {
                    sendCmdToBridge(context, "refresh", "", state.address)
                    true
                }
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun sendCmdToBridge(context: Context, type: String, value: String, address: String) {
        XposedBridge.log("$TAG intercept set_device -> $type=$value ($address)")
        val intent = Intent(HookContracts.ACTION_BUDS_COMMAND).apply {
            setPackage(HookContracts.WATCH_APP_PKG)
            putExtra(HookContracts.EXTRA_CMD_TYPE, type)
            putExtra(HookContracts.EXTRA_CMD_VALUE, value)
            putExtra(HookContracts.EXTRA_ADDRESS, address)
        }
        try { context.sendBroadcast(intent) } catch (_: Throwable) {}
    }
}
