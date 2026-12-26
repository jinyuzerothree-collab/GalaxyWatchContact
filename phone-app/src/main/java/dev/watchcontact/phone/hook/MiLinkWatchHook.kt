package dev.watchcontact.phone.hook

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONObject

/**
 * 参考 1812z/OppoPods 实锤机制实现的 HyperOS 3 原生融合中心 + 超级岛桥接 Hook：
 *
 * 1. com.xiaomi.bluetooth（小米蓝牙系统白名单宿主）：
 *    - 接收 dev.watchcontact.phone 发来的 ACTION_POST_HYPEROS_ISLAND 广播；
 *    - 直接在 com.xiaomi.bluetooth 进程内以白名单身份发送 HyperOS 3 原生超级岛（miui.focus.param + miui.focus.pics），
 *      彻底解决第三方包发超级岛被 SystemUI 静默吞掉的问题（手表连接 & 手表靠近解锁均原生上岛！）。
 * 2. com.milink.service（小米融合设备中心 / MiLink 宿主）：
 *    - 参照 OppoPods MiLinkServiceHook，Hook MxBluetoothManager / MxBluetoothService 的
 *      checkIsMiTWS / getDeviceId / getBatteryLevel / getDeviceRunInfo，
 *      将已连接的 Galaxy Watch 识别为小米原生融合蓝牙设备，使其直接显示在控制中心融合设备中心内。
 */
object MiLinkWatchHook {

    private const val TAG = "GWContact/MiLinkWatch"
    const val ACTION_POST_HYPEROS_ISLAND = "dev.watchcontact.phone.ACTION_POST_HYPEROS_ISLAND"
    const val ACTION_MILINK_FIND_WATCH = "dev.watchcontact.phone.ACTION_MILINK_FIND_WATCH"
    const val ACTION_MILINK_RING_REMOTE = "dev.watchcontact.phone.ACTION_MILINK_RING_REMOTE"
    private const val ISLAND_CHANNEL_ID = "gw_watch_focus_island"
    private const val ISLAND_NOTIF_ID = 10098
    private const val SYNTHETIC_WATCH_DID = "gw7_galaxy_watch"
    private const val SPORTS_HEALTH_PROTOCOL = 786432 // 0xC0000

    @Volatile private var btReceiverRegistered = false
    @Volatile private var milinkReceiverRegistered = false
    @Volatile private var sportsHealthClientRef: Any? = null
    @Volatile private var sportsHealthClassLoader: ClassLoader? = null
    @Volatile private var findStateListenerRef: Any? = null
    @Volatile private var cachedOnline: Boolean = false
    @Volatile private var cachedName: String = "Galaxy Watch7"
    @Volatile private var cachedMac: String = "AA:BB:CC:DD:EE:FF"
    @Volatile private var cachedBattery: Int = -1
    @Volatile private var injectedIntoMiLink: Boolean = false
    @Volatile private var allowingSelfRemoval: Boolean = false
    @Volatile private var callbackHookedClass: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(PhoneHookContracts.PHONE_APP_PKG, "gw_phone_watch_state").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        when (lpparam.packageName) {
            "com.xiaomi.bluetooth" -> hookXiaomiBluetoothIslandHost()
            "com.milink.service" -> hookMiLinkFusionCenter(lpparam.classLoader)
        }
    }

    // ==================== 1. com.xiaomi.bluetooth 白名单超级岛宿主 ====================

    private fun hookXiaomiBluetoothIslandHost() {
        try {
            XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    registerIslandReceiver(app)
                }
            })
            XposedBridge.log("$TAG com.xiaomi.bluetooth FocusIsland host armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookXiaomiBluetoothIslandHost failed: $t")
        }
    }

    @Synchronized
    private fun registerIslandReceiver(ctx: Context) {
        if (btReceiverRegistered) return
        val filter = IntentFilter(ACTION_POST_HYPEROS_ISLAND)
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    postSuperIslandFromSystemBluetooth(context.applicationContext, intent)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG postSuperIsland failed: $t")
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(rx, filter)
            }
            btReceiverRegistered = true
            XposedBridge.log("$TAG FocusIsland receiver registered inside com.xiaomi.bluetooth")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerIslandReceiver failed: $t")
        }
    }

    private fun postSuperIslandFromSystemBluetooth(ctx: Context, intent: Intent) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val kind = intent.getStringExtra("kind") ?: "connect"
        val watchName = intent.getStringExtra("watch_name").orEmpty().ifBlank { "Galaxy Watch 7" }
        val rightText = intent.getStringExtra("right_text").orEmpty().ifBlank { "已连接" }
        val smallTitle = intent.getStringExtra("small_title").orEmpty().ifBlank { rightText }
        val contentText = intent.getStringExtra("content_text").orEmpty().ifBlank { "$watchName · $rightText" }
        val timeoutSec = intent.getIntExtra("timeout_sec", 4).coerceIn(2, 8)
        val iconB64 = intent.getStringExtra("icon_b64").orEmpty()

        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(ISLAND_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(ISLAND_CHANNEL_ID, "Watch Focus Island", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }

        val watchIcon: Icon = if (iconB64.isNotBlank()) {
            try {
                val bytes = Base64.decode(iconB64, Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) Icon.createWithBitmap(bmp)
                else Icon.createWithResource(ctx, android.R.drawable.stat_sys_data_bluetooth)
            } catch (_: Throwable) {
                Icon.createWithResource(ctx, android.R.drawable.stat_sys_data_bluetooth)
            }
        } else {
            Icon.createWithResource(ctx, android.R.drawable.stat_sys_data_bluetooth)
        }

        val focusParam = JSONObject().apply {
            put("param_v2", JSONObject().apply {
                put("protocol", 1)
                put("business", "btheadsetnotification")
                put("updatable", true)
                put("enableFloat", true)
                put("timeout", timeoutSec)
                put("ticker", smallTitle)
                put("tickerPic", "miui.focus.pic_watch")
                put("param_island", JSONObject().apply {
                    put("islandProperty", 1)
                    put("islandTimeout", timeoutSec)
                    put("bigIslandArea", JSONObject().apply {
                        put("imageTextInfoLeft", JSONObject().apply {
                            put("type", 1)
                            put("picInfo", JSONObject().apply {
                                put("type", 1)
                                put("pic", "miui.focus.pic_watch")
                            })
                            put("textInfo", JSONObject().apply {
                                put("title", watchName)
                            })
                        })
                        put("textInfo", JSONObject().apply {
                            put("title", rightText)
                        })
                    })
                    put("smallIslandArea", JSONObject().apply {
                        put("combinePicInfo", JSONObject().apply {
                            put("picInfo", JSONObject().apply {
                                put("type", 1)
                                put("pic", "miui.focus.pic_watch")
                            })
                            put("title", smallTitle)
                        })
                    })
                })
                put("iconTextInfo", JSONObject().apply {
                    put("type", 1)
                    put("title", watchName)
                    put("content", contentText)
                    put("animIconInfo", JSONObject().apply {
                        put("type", 0)
                        put("src", "miui.focus.pic_watch")
                    })
                })
            })
        }

        val picsBundle = Bundle().apply { putParcelable("miui.focus.pic_watch", watchIcon) }
        val extras = Bundle().apply {
            putBoolean("miui.focus.isFocus", true)
            putString("miui.focus.ticker", smallTitle)
            putString("miui.focus.param", focusParam.toString())
            putBundle("miui.focus.pics", picsBundle)
        }

        val notifId = if (kind == "unlock") ISLAND_NOTIF_ID + 1 else ISLAND_NOTIF_ID
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, ISLAND_CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(ctx)
        val notif = builder
            .setSmallIcon(watchIcon)
            .setContentTitle(watchName)
            .setContentText(contentText)
            .setTicker(smallTitle)
            .setAutoCancel(true)
            .addExtras(extras)
            .build()

        nm.notify(notifId, notif)
        mainHandler.postDelayed({
            try { nm.cancel(notifId) } catch (_: Throwable) {}
        }, (timeoutSec + 1) * 1000L)
        XposedBridge.log("$TAG posted native HyperOS 3 SuperIsland via com.xiaomi.bluetooth kind=$kind title='$smallTitle'")
    }

    // ==================== 2. com.milink.service 融合设备中心原生手表注入 ====================

    private fun hookMiLinkFusionCenter(cl: ClassLoader) {
        sportsHealthClassLoader = cl
        hookSportsHealthWatchCard(cl)
        hookWatchControlViewActions(cl)
        // 已移除旧版 MxBluetoothManager.checkIsMiTWS=1 伪装，避免系统将手表误判为 TWS 耳机导致电量重复显示
        XposedBridge.log("$TAG MiLink Fusion Center hooks armed (SportsHealth mode)")
    }

    /**
     * HyperOS 4 融合设备中心原生手表卡片注入：
     * Hook com.miui.circulate.api.protocol.sportshealth.SportsHealthClient，
     * 将已连接的 Galaxy Watch 7 直接以 SPORTS_HEALTH (0xC0000) 原生圆形手表设备注册进融合控制中心，
     * 展示手表图标、名称、实时电量，并把「响铃查找 / 结束响铃」直连三星原生通道！
     */
    private fun hookSportsHealthWatchCard(cl: ClassLoader) {
        val clientCls = XposedHelpers.findClassIfExists(
            "com.miui.circulate.api.protocol.sportshealth.SportsHealthClient",
            cl
        ) ?: run {
            XposedBridge.log("$TAG SportsHealthClient not found in com.milink.service")
            return
        }

        // 1. clientInstall / init / startDiscovery: 捕获实例、注册手表状态广播接收器，挂钩防驱逐回调，并立即注入在线手表
        hookMiPlayAudioDevices(cl)
        for (lifeMethod in listOf("clientInstall", "init", "startDiscovery")) {
            XposedBridge.hookAllMethods(clientCls, lifeMethod, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val client = param.thisObject ?: return
                    sportsHealthClientRef = client
                    val ctx = try {
                        XposedHelpers.getObjectField(client, "mContext") as? Context
                    } catch (_: Throwable) { null }
                    if (ctx != null) {
                        registerMiLinkWatchStateReceiver(ctx.applicationContext)
                    }
                    hookCallbackAntiEvict(client)
                    refreshStateFromPrefs(ctx)
                    XposedBridge.log("$TAG SportsHealthClient.$lifeMethod fired: online=$cachedOnline bat=$cachedBattery name=$cachedName")
                    if (lifeMethod == "startDiscovery") {
                        injectedIntoMiLink = false
                    }
                    pushWatchToSportsHealthClient(client, cl)
                }
            })
        }

        // 1a. 兜底挂钩 CirculateClientProxy (com.miui.circulate.api.service.g).startDiscovery，
        // 即使系统因为未安装国内版 com.mi.health 跳过了 SportsHealthClient.startDiscovery，也能把手表注入融合中心！
        val proxyCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.g", cl)
        if (proxyCls != null) {
            XposedBridge.hookAllMethods(proxyCls, "startDiscovery", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val client = sportsHealthClientRef ?: run {
                        try {
                            val map = XposedHelpers.getObjectField(param.thisObject, "c") as? Map<*, *>
                            map?.values?.firstOrNull { it != null && it.javaClass.name.endsWith("SportsHealthClient") }
                        } catch (_: Throwable) { null }
                    } ?: return
                    sportsHealthClientRef = client
                    val ctx = try { XposedHelpers.getObjectField(client, "mContext") as? Context } catch (_: Throwable) { null }
                    if (ctx != null) registerMiLinkWatchStateReceiver(ctx.applicationContext)
                    hookCallbackAntiEvict(client)
                    refreshStateFromPrefs(ctx)
                    XposedBridge.log("$TAG CirculateClientProxy.startDiscovery fallback: online=$cachedOnline bat=$cachedBattery")
                    if (cachedOnline) {
                        injectedIntoMiLink = false
                        pushWatchToSportsHealthClient(client, cl)
                    }
                }
            })
        }

        // 1b. 挂钩 CirculateDeviceInfo.fromDeviceInfo：当从第一屏控制中心小横条直接点击手表弹出单设备卡片时，
        // SystemUI 传来的 DeviceInfo 经 fromDeviceInfo 转换会丢失 SPORTS_HEALTH (0xC0000) 服务与表盘属性导致弹出“设备未连接+音箱”，
        // 此处直接替换为完整在线的合成 CirculateDeviceInfo，使第一屏点开即刻弹出在线圆形手表控制卡片（带电量+查找手表）！
        val circDevCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.CirculateDeviceInfo", cl)
        if (circDevCls != null) {
            try {
                XposedBridge.hookAllMethods(circDevCls, "fromDeviceInfo", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val res = param.result ?: return
                        val did = getDeviceIdField(res)
                        val name = try { XposedHelpers.getObjectField(res, "devicesName") as? String ?: "" } catch (_: Throwable) { "" }
                        if (did != SYNTHETIC_WATCH_DID && !name.contains("Galaxy Watch", ignoreCase = true)) return
                        val appCtx = try {
                            android.app.AndroidAppHelper.currentApplication()
                        } catch (_: Throwable) { null }
                        refreshStateFromPrefs(appCtx)
                        val synthetic = buildSyntheticWatchDeviceInfo(cl)?.first ?: return
                        param.result = synthetic
                        XposedBridge.log("$TAG fromDeviceInfo upgraded 1st-screen Watch popup to full online CirculateDeviceInfo (online=$cachedOnline bat=$cachedBattery%)")
                    }
                })
                XposedBridge.log("$TAG CirculateDeviceInfo.fromDeviceInfo hook armed!")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG hook fromDeviceInfo err: $t")
            }
            // 1b-2. 挂钩 CirculateDeviceManager (com.miui.circulate.api.service.o) 的所有 (String) -> CirculateDeviceInfo 查询方法：
            // 第一屏冷启动点击手表弹出单设备卡片时，会按 id="gw7_galaxy_watch" 查设备池；
            // 若此时 startDiscovery 尚未完成导致返回 null，系统就会弹出图 2「设备未连接 + 小爱音箱」！
            // 此处直接在查不到时返回完整在线合成手表，确保第一屏点开即刻弹出图 1 在线圆形手表卡片！
            val mgrCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.o", cl)
            if (mgrCls != null) {
                var hookedLookups = 0
                for (m in mgrCls.declaredMethods) {
                    if (m.parameterCount == 1 && m.parameterTypes[0] == String::class.java && m.returnType == circDevCls) {
                        try {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    val id = param.args?.firstOrNull() as? String ?: return
                                    if (id != SYNTHETIC_WATCH_DID) return
                                    val appCtx = try { android.app.AndroidAppHelper.currentApplication() } catch (_: Throwable) { null }
                                    refreshStateFromPrefs(appCtx)
                                    if (cachedOnline) {
                                        val existing = param.result
                                        val isAlreadyOurs = existing != null && try {
                                            val bat = XposedHelpers.callMethod(existing, "getBatteryLevel") as? Int ?: -1
                                            bat == cachedBattery
                                        } catch (_: Throwable) { false }
                                        if (!isAlreadyOurs) {
                                            param.result = buildSyntheticWatchDeviceInfo(cl)?.first
                                            XposedBridge.log("$TAG CirculateDeviceManager.${m.name}($id) injected live online Watch (existing=${existing != null})!")
                                        }
                                    }
                                }
                            })
                            hookedLookups++
                        } catch (_: Throwable) {}
                    }
                }
                XposedBridge.log("$TAG CirculateDeviceManager String->CirculateDeviceInfo hooks armed (count=$hookedLookups)")
            }
            // 1b-3. 挂钩 MLCardViewHostService.A (onCreateViewByDeviceInfo)：
            // 在第一屏点击弹出卡片前强制清除 pinTime（防止走 window_card_pin_device_offline_subtitle_watch 离线小爱音箱分支）
            // 并立刻把在线手表推入 SportsHealthClient，确保弹出图 1 的在线圆形手表控制卡片！
            val cardHostCls = XposedHelpers.findClassIfExists("com.miui.circulate.world.MLCardViewHostService", cl)
            if (cardHostCls != null) {
                try {
                    XposedBridge.hookAllMethods(cardHostCls, "A", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val devInfo = param.args?.firstOrNull { a ->
                                a != null && a.javaClass.name == "com.miui.circulate.device.api.DeviceInfo"
                            } ?: return
                            val id = try { XposedHelpers.getObjectField(devInfo, "id") as? String ?: "" } catch (_: Throwable) { "" }
                            if (id != SYNTHETIC_WATCH_DID) return
                            try { XposedHelpers.setLongField(devInfo, "pinTime", 0L) } catch (_: Throwable) {}
                            val appCtx = try { android.app.AndroidAppHelper.currentApplication() } catch (_: Throwable) { null }
                            refreshStateFromPrefs(appCtx)
                            val client = sportsHealthClientRef
                            if (client != null && cachedOnline) {
                                injectedIntoMiLink = false
                                pushWatchToSportsHealthClient(client, cl)
                            }
                            XposedBridge.log("$TAG MLCardViewHostService.A pre-warmed online Watch (online=$cachedOnline bat=$cachedBattery%)")
                        }
                    })
                    XposedBridge.log("$TAG MLCardViewHostService.A hook armed!")
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG hook MLCardViewHostService.A err: $t")
                }
            }
        }

        // 1c. stopDiscovery: 复位注入标记，确保下次下拉控制中心/重新发现时一定会重新注册
        XposedBridge.hookAllMethods(clientCls, "stopDiscovery", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                injectedIntoMiLink = false
            }
        })

        // 1c. SportsHealthClient$b.M(List, boolean): 防止小米运动健康返回空列表把刚注入的三星手表刷掉
        val listenerCls = XposedHelpers.findClassIfExists(
            "com.miui.circulate.api.protocol.sportshealth.SportsHealthClient\$b",
            cl
        )
        if (listenerCls != null) {
            XposedBridge.hookAllMethods(listenerCls, "M", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val client = sportsHealthClientRef ?: return
                    val ctx = try { XposedHelpers.getObjectField(client, "mContext") as? Context } catch (_: Throwable) { null }
                    refreshStateFromPrefs(ctx)
                    if (cachedOnline) {
                        injectedIntoMiLink = false
                        pushWatchToSportsHealthClient(client, cl)
                    }
                }
            })
        }

        // 2. isDeviceConnected / checkDeviceConnectStatus: 对合成手表 DID 放行（跨进程直读 PhoneStateProvider）
        for (methodName in listOf("isDeviceConnected", "checkDeviceConnectStatus")) {
            XposedBridge.hookAllMethods(clientCls, methodName, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val did = param.args?.firstOrNull() as? String ?: return
                    if (did == SYNTHETIC_WATCH_DID) {
                        val ctx = try { XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context } catch (_: Throwable) { null }
                        refreshStateFromPrefs(ctx)
                        param.result = cachedOnline
                    }
                }
            })
        }

        // 3. getDeviceBattery: 跨进程实时从 PhoneStateProvider 读取最新电量
        XposedBridge.hookAllMethods(clientCls, "getDeviceBattery", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val did = param.args?.firstOrNull() as? String ?: return
                if (did == SYNTHETIC_WATCH_DID) {
                    val ctx = try { XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context } catch (_: Throwable) { null }
                    refreshStateFromPrefs(ctx)
                    val bat = if (cachedBattery in 0..100) cachedBattery else -1
                    param.result = if (bat > 0) bat.toString() else null
                }
            }
        })

        // 4. startFindDevice: 通过 ContentProvider 自动唤醒 PhoneLinkService 并走三星原生通道响铃查找
        XposedBridge.hookAllMethods(clientCls, "startFindDevice", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val did = param.args?.getOrNull(0) as? String ?: return
                if (did != SYNTHETIC_WATCH_DID) return
                val cb = param.args?.getOrNull(1)
                val ctx = try {
                    XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                } catch (_: Throwable) { null }
                val sent = sendFindWatchCommand(ctx, start = true)
                mainHandler.post {
                    try {
                        if (cb != null) XposedHelpers.callMethod(cb, "onResult", if (sent) 1 else 0)
                        if (sent) findStateListenerRef?.let { XposedHelpers.callMethod(it, "onResult", did, 0) }
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG startFindDevice callback err: $t")
                    }
                }
                XposedBridge.log("$TAG Fusion Control Center triggered Find Watch (start=true, sent=$sent)")
                param.result = null
            }
        })

        // 5. stopFindDevice: 停止手表响铃 + 回调 onResult(1) 复位按钮
        XposedBridge.hookAllMethods(clientCls, "stopFindDevice", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val did = param.args?.getOrNull(0) as? String ?: return
                if (did != SYNTHETIC_WATCH_DID) return
                val cb = param.args?.getOrNull(1)
                val ctx = try {
                    XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                } catch (_: Throwable) { null }
                sendFindWatchCommand(ctx, start = false)
                mainHandler.post {
                    try {
                        if (cb != null) XposedHelpers.callMethod(cb, "onResult", 1)
                        findStateListenerRef?.let { XposedHelpers.callMethod(it, "onResult", did, 1) }
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG stopFindDevice callback err: $t")
                    }
                }
                XposedBridge.log("$TAG Fusion Control Center triggered Stop Find Watch")
                param.result = null
            }
        })

        // 6. subscribeFindDevice / unsubscribeFindDevice: 缓存状态回调，绕过未安装的 com.mi.health 绑定
        XposedBridge.hookAllMethods(clientCls, "subscribeFindDevice", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val did = param.args?.getOrNull(0) as? String ?: return
                if (did != SYNTHETIC_WATCH_DID) return
                findStateListenerRef = param.args?.getOrNull(1)
                param.result = null
            }
        })
        XposedBridge.hookAllMethods(clientCls, "unsubscribeFindDevice", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val did = param.args?.getOrNull(0) as? String ?: return
                if (did != SYNTHETIC_WATCH_DID) return
                findStateListenerRef = null
                param.result = null
            }
        })

        XposedBridge.log("$TAG HyperOS 4 SportsHealthClient Watch hooks armed!")
    }

    /**
     * Hook SportsHealthServiceController (com.miui.circulate.api.protocol.sportshealth.p) 与 WatchControlView：
     * - 拦截「更多操作」(p.b(Context) 与 WatchControlView.d0)，直接跳转三星穿戴（Galaxy Wearable），绝不跳国际版小米运动健康；
     * - 同时在 :ui 进程的 p.a / p.c / p.d 兜底拦截电量读取与查找手表，保证跨进程 100% 实时生效。
     */
    private fun hookWatchControlViewActions(cl: ClassLoader) {
        val controllerCls = XposedHelpers.findClassIfExists(
            "com.miui.circulate.api.protocol.sportshealth.p",
            cl
        )
        if (controllerCls != null) {
            try {
                // p.b(Context): 「更多设置」直跳三星穿戴 Galaxy Wearable
                XposedBridge.hookAllMethods(controllerCls, "b", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ctx = param.args?.firstOrNull() as? Context ?: return
                        refreshStateFromPrefs(ctx)
                        if (!cachedOnline && !injectedIntoMiLink) return
                        launchGalaxyWearableOrContact(ctx)
                        XposedBridge.log("$TAG p.b() redirected More Settings to Galaxy Wearable")
                        param.result = null
                    }
                })
                // p.a(CirculateDeviceInfo): 实时电量直读 PhoneStateProvider
                XposedBridge.hookAllMethods(controllerCls, "a", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val devInfo = param.args?.firstOrNull() ?: return
                        if (getDeviceIdField(devInfo) != SYNTHETIC_WATCH_DID) return
                        val client = getControllerClient(param.thisObject)
                        val ctx = try { client?.let { XposedHelpers.getObjectField(it, "mContext") as? Context } } catch (_: Throwable) { null }
                        refreshStateFromPrefs(ctx)
                        param.result = if (cachedBattery in 1..100) cachedBattery.toString() else null
                    }
                })
                // p.c(CirculateDeviceInfo, c): 开始查找手表
                XposedBridge.hookAllMethods(controllerCls, "c", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val devInfo = param.args?.getOrNull(0) ?: return
                        if (getDeviceIdField(devInfo) != SYNTHETIC_WATCH_DID) return
                        val cb = param.args?.getOrNull(1)
                        val client = getControllerClient(param.thisObject)
                        val ctx = try { client?.let { XposedHelpers.getObjectField(it, "mContext") as? Context } } catch (_: Throwable) { null }
                        val sent = sendFindWatchCommand(ctx, start = true)
                        mainHandler.post {
                            try {
                                if (cb != null) XposedHelpers.callMethod(cb, "onResult", if (sent) 1 else 0)
                                if (sent) findStateListenerRef?.let { XposedHelpers.callMethod(it, "onResult", SYNTHETIC_WATCH_DID, 0) }
                            } catch (_: Throwable) {}
                        }
                        XposedBridge.log("$TAG p.c() triggered Find Watch (sent=$sent)")
                        param.result = null
                    }
                })
                // p.d(CirculateDeviceInfo, c): 结束响铃
                XposedBridge.hookAllMethods(controllerCls, "d", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val devInfo = param.args?.getOrNull(0) ?: return
                        if (getDeviceIdField(devInfo) != SYNTHETIC_WATCH_DID) return
                        val cb = param.args?.getOrNull(1)
                        val client = getControllerClient(param.thisObject)
                        val ctx = try { client?.let { XposedHelpers.getObjectField(it, "mContext") as? Context } } catch (_: Throwable) { null }
                        sendFindWatchCommand(ctx, start = false)
                        mainHandler.post {
                            try {
                                if (cb != null) XposedHelpers.callMethod(cb, "onResult", 1)
                                findStateListenerRef?.let { XposedHelpers.callMethod(it, "onResult", SYNTHETIC_WATCH_DID, 1) }
                            } catch (_: Throwable) {}
                        }
                        XposedBridge.log("$TAG p.d() triggered Stop Find Watch")
                        param.result = null
                    }
                })
                XposedBridge.log("$TAG SportsHealthServiceController (p) hooks armed")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG hook SportsHealthServiceController err: $t")
            }
        }

        val viewCls = XposedHelpers.findClassIfExists(
            "com.miui.circulate.world.watch.WatchControlView",
            cl
        ) ?: return
        try {
            // WatchControlView.n(CirculateDeviceInfo, ...): 若从第一屏卡片入口传入的 mDeviceInfo 缺属性，直接升级为完整在线手表信息
            XposedBridge.hookAllMethods(viewCls, "n", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val devInfo = param.args?.firstOrNull() ?: return
                    val did = getDeviceIdField(devInfo)
                    if (did != SYNTHETIC_WATCH_DID) return
                    val ctx = try { XposedHelpers.callMethod(param.thisObject, "getContext") as? Context } catch (_: Throwable) { null }
                    refreshStateFromPrefs(ctx)
                    if (cachedOnline) {
                        buildSyntheticWatchDeviceInfo(cl)?.first?.let { param.args[0] = it }
                    }
                }
            })
            XposedBridge.hookAllMethods(viewCls, "d0", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val watchView = param.args?.firstOrNull() ?: return
                    val devInfo = try {
                        XposedHelpers.getObjectField(watchView, "mDeviceInfo")
                    } catch (_: Throwable) { null } ?: return
                    val did = getDeviceIdField(devInfo)
                    if (did != SYNTHETIC_WATCH_DID) return

                    val ctx = try {
                        XposedHelpers.callMethod(watchView, "getContext") as? Context
                    } catch (_: Throwable) { null }
                    if (ctx != null) launchGalaxyWearableOrContact(ctx)
                    try {
                        val mainCard = XposedHelpers.getObjectField(watchView, "mMainCardView")
                        if (mainCard != null) XposedHelpers.callMethod(mainCard, "p", true)
                    } catch (_: Throwable) {}
                    param.result = null
                }
            })
            XposedBridge.log("$TAG WatchControlView MoreBtn hook armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookWatchControlViewActions err: $t")
        }
    }

    private fun launchGalaxyWearableOrContact(ctx: Context) {
        val pkgs = listOf(
            "com.samsung.android.app.watchmanager",
            "com.samsung.wearable.watch7plugin",
            PhoneHookContracts.PHONE_APP_PKG
        )
        for (pkg in pkgs) {
            try {
                val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launch)
                    return
                }
            } catch (_: Throwable) {}
        }
    }

    @Synchronized
    private fun registerMiLinkWatchStateReceiver(ctx: Context) {
        if (milinkReceiverRegistered) return
        val filter = IntentFilter(PhoneHookContracts.ACTION_WATCH_BATTERY_UPDATE).apply {
            addAction(ACTION_MILINK_RING_REMOTE)
            addAction(ACTION_MILINK_CIRCULATE_AUDIO)
        }
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == ACTION_MILINK_RING_REMOTE) {
                    val did = intent.getStringExtra("device_id").orEmpty()
                    val name = intent.getStringExtra("device_name").orEmpty()
                    val start = intent.getBooleanExtra("start", true)
                    triggerMiLinkRingRemoteDevice(did, name, start)
                    return
                }
                if (intent.action == ACTION_MILINK_CIRCULATE_AUDIO) {
                    val did = intent.getStringExtra("device_id").orEmpty()
                    val name = intent.getStringExtra("device_name").orEmpty()
                    val cancel = intent.getBooleanExtra("cancel", false)
                    triggerMiPlayCirculateAudio(did, name, cancel)
                    return
                }
                cachedOnline = intent.getBooleanExtra(PhoneHookContracts.EXTRA_ONLINE, false)
                val n = intent.getStringExtra(PhoneHookContracts.EXTRA_NAME).orEmpty()
                if (n.isNotBlank()) cachedName = n
                val m = intent.getStringExtra(PhoneHookContracts.EXTRA_MAC).orEmpty()
                if (m.isNotBlank()) cachedMac = m
                cachedBattery = intent.getIntExtra(PhoneHookContracts.EXTRA_BATTERY, -1)
                val client = sportsHealthClientRef ?: return
                val cl = sportsHealthClassLoader ?: return
                pushWatchToSportsHealthClient(client, cl)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(rx, filter)
            }
            milinkReceiverRegistered = true
            XposedBridge.log("$TAG Watch state receiver registered inside com.milink.service")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerMiLinkWatchStateReceiver err: $t")
        }
    }

    private fun refreshStateFromPrefs(ctx: Context? = null) {
        if (ctx != null) {
            try {
                val res = ctx.contentResolver.call(
                    android.net.Uri.parse(PhoneHookContracts.STATE_PROVIDER_URI),
                    PhoneHookContracts.METHOD_GET_WATCH_STATE,
                    null,
                    null
                )
                if (res != null) {
                    cachedOnline = res.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
                    val n = res.getString(PhoneHookContracts.EXTRA_NAME, "").orEmpty()
                    if (n.isNotBlank()) cachedName = n
                    val m = res.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty()
                    if (m.isNotBlank()) cachedMac = m
                    val b = res.getInt(PhoneHookContracts.EXTRA_BATTERY, -1)
                    if (b in 0..100) cachedBattery = b
                    return
                }
            } catch (_: Throwable) {}
        }
        try {
            sharedPrefs.reload()
            val online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
            val ts = sharedPrefs.getLong("updated_at", 0L)
            val fresh = ts == 0L || (System.currentTimeMillis() - ts) < 60L * 60_000L
            cachedOnline = online && fresh
            val n = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "").orEmpty()
            if (n.isNotBlank()) cachedName = n
            val m = sharedPrefs.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty()
            if (m.isNotBlank()) cachedMac = m
            val b = sharedPrefs.getInt(PhoneHookContracts.EXTRA_BATTERY, -1)
            if (b in 0..100) cachedBattery = b
        } catch (_: Throwable) {}
    }

    private fun pushWatchToSportsHealthClient(client: Any, cl: ClassLoader) {
        try {
            val callback = XposedHelpers.getObjectField(client, "mCallback") ?: return
            val pair = buildSyntheticWatchDeviceInfo(cl) ?: return
            val (devInfo, svcInfo) = pair
            if (cachedOnline) {
                if (!injectedIntoMiLink) {
                    XposedHelpers.callMethod(callback, "e", SPORTS_HEALTH_PROTOCOL, devInfo, svcInfo)
                    injectedIntoMiLink = true
                    XposedBridge.log("$TAG injected Galaxy Watch into HyperOS 4 Fusion Center: name=$cachedName bat=$cachedBattery%")
                } else {
                    XposedHelpers.callMethod(callback, "b", SPORTS_HEALTH_PROTOCOL, devInfo, svcInfo)
                }
            } else if (injectedIntoMiLink) {
                allowingSelfRemoval = true
                try {
                    XposedHelpers.callMethod(callback, "f", SPORTS_HEALTH_PROTOCOL, devInfo, svcInfo)
                } finally {
                    allowingSelfRemoval = false
                }
                injectedIntoMiLink = false
                XposedBridge.log("$TAG removed offline Galaxy Watch from HyperOS 4 Fusion Center")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG pushWatchToSportsHealthClient err: $t")
        }
    }

    /**
     * 防止 SportsHealthClient.b.M() 在收到空设备列表时通过 mCallback.f() 把我们在线的三星手表驱逐掉。
     */
    private fun hookCallbackAntiEvict(client: Any) {
        val cb = try { XposedHelpers.getObjectField(client, "mCallback") } catch (_: Throwable) { null } ?: return
        val cbCls = cb.javaClass
        if (callbackHookedClass == cbCls.name) return
        callbackHookedClass = cbCls.name
        try {
            XposedBridge.hookAllMethods(cbCls, "f", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (allowingSelfRemoval) return
                    val devInfo = param.args?.getOrNull(1) ?: return
                    if (getDeviceIdField(devInfo) != SYNTHETIC_WATCH_DID) return
                    if (cachedOnline) {
                        XposedBridge.log("$TAG blocked SportsHealthClient eviction of online Galaxy Watch")
                        param.result = null
                    }
                }
            })
            XposedBridge.log("$TAG callback anti-evict armed on ${cbCls.name}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookCallbackAntiEvict err: $t")
        }
    }

    private fun buildSyntheticWatchDeviceInfo(cl: ClassLoader): Pair<Any, Any>? {
        val devCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.CirculateDeviceInfo", cl) ?: return null
        val svcCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.CirculateServiceInfo", cl) ?: return null
        val extraBuilderCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.bean.ExtraBundle\$b", cl) ?: return null

        val devInfo = XposedHelpers.newInstance(devCls)
        setDeviceIdField(devInfo, SYNTHETIC_WATCH_DID)
        XposedHelpers.setObjectField(devInfo, "idHash", SYNTHETIC_WATCH_DID)
        XposedHelpers.setObjectField(devInfo, "devicesName", cachedName.ifBlank { "Galaxy Watch7" })
        XposedHelpers.setObjectField(devInfo, "devicesType", "watch")
        val healthCategory = try {
            val catCls = XposedHelpers.findClass("com.miui.circulate.api.service.CirculateConstants\$DeviceCategory", cl)
            XposedHelpers.getStaticObjectField(catCls, "HEALTH") as? String ?: "health"
        } catch (_: Throwable) { "health" }
        XposedHelpers.setObjectField(devInfo, "deviceCategory", healthCategory)
        try { XposedHelpers.setBooleanField(devInfo, "isHideInCirculateWorld", false) } catch (_: Throwable) {}

        val batRatio: Double = if (cachedBattery in 0..100) cachedBattery / 100.0 else -1.0
        val builder = XposedHelpers.newInstance(extraBuilderCls)
        XposedHelpers.callMethod(builder, "g", "room_name", "")
        XposedHelpers.callMethod(builder, "g", "mac", cachedMac.ifBlank { "AA:BB:CC:DD:EE:FF" })
        XposedHelpers.callMethod(builder, "g", "device_model", "SM-L300")
        XposedHelpers.callMethod(builder, "d", "sport_health_battery", java.lang.Double.valueOf(batRatio))
        XposedHelpers.callMethod(builder, "c", "isSupportStopFind", true)
        // 圆形表盘参数：width == height && width == radius * 2 -> WatchControlView 显示原生圆形手表图标
        XposedHelpers.callMethod(builder, "e", "sport_health_height", 480)
        XposedHelpers.callMethod(builder, "e", "sport_health_width", 480)
        XposedHelpers.callMethod(builder, "e", "sport_health_radius", 240)
        XposedHelpers.callMethod(builder, "e", "sport_health_state", if (cachedOnline) 2 else 1)
        val props = XposedHelpers.callMethod(builder, "a")
        XposedHelpers.setObjectField(devInfo, "deviceProperties", props)

        val svcInfo = XposedHelpers.callStaticMethod(svcCls, "build", SPORTS_HEALTH_PROTOCOL)
        XposedHelpers.setObjectField(svcInfo, "deviceId", SYNTHETIC_WATCH_DID)
        @Suppress("UNCHECKED_CAST")
        val services = XposedHelpers.getObjectField(devInfo, "circulateServices") as? MutableSet<Any>
        services?.add(svcInfo)

        return devInfo to svcInfo
    }

    private fun getControllerClient(controller: Any?): Any? {
        if (controller == null) return null
        return try {
            XposedHelpers.getObjectField(controller, "a")
        } catch (_: Throwable) {
            try { XposedHelpers.getObjectField(controller, "f18201a") } catch (_: Throwable) { null }
        }
    }

    private fun setDeviceIdField(devInfo: Any, id: String) {
        try {
            XposedHelpers.setObjectField(devInfo, "id", id)
        } catch (_: Throwable) {
            try { XposedHelpers.setObjectField(devInfo, "f18272id", id) } catch (_: Throwable) {}
        }
    }

    private fun getDeviceIdField(devInfo: Any): String {
        return try {
            XposedHelpers.getObjectField(devInfo, "id") as? String ?: ""
        } catch (_: Throwable) {
            try { XposedHelpers.getObjectField(devInfo, "f18272id") as? String ?: "" } catch (_: Throwable) { "" }
        }
    }

    /**
     * 通过小米融合设备中心（com.milink.service）原生设备池尝试对周边小米设备（如平板）发起响铃查找。
     */
    private fun triggerMiLinkRingRemoteDevice(targetDid: String, targetName: String, start: Boolean) {
        val cl = sportsHealthClassLoader ?: return
        try {
            val mgrCls = XposedHelpers.findClassIfExists("com.miui.circulate.api.service.o", cl) ?: return
            val mgr = XposedHelpers.callStaticMethod(mgrCls, "h") ?: return
            // 查找匹配目标名称或 ID 的 CirculateDeviceInfo
            val allList = try {
                XposedHelpers.callMethod(mgr, "k") as? Collection<*>
            } catch (_: Throwable) { null }
                ?: try { XposedHelpers.callMethod(mgr, "i") as? Collection<*> } catch (_: Throwable) { null }
                ?: emptyList<Any>()
            val matched = allList.firstOrNull { d ->
                if (d == null) return@firstOrNull false
                val id = getDeviceIdField(d)
                val name = try { XposedHelpers.getObjectField(d, "devicesName") as? String ?: "" } catch (_: Throwable) { "" }
                (targetDid.isNotBlank() && id.equals(targetDid, ignoreCase = true)) ||
                    (targetName.isNotBlank() && name.contains(targetName, ignoreCase = true))
            }
            XposedBridge.log("$TAG triggerMiLinkRingRemoteDevice(name=$targetName start=$start) matched=${matched != null} poolSize=${allList.size}")
            if (matched != null) {
                // 反射调用 RingFindDeviceManager / 融合中心响铃控制方法
                val ringCls = XposedHelpers.findClassIfExists("hf.g", cl)
                if (ringCls != null) {
                    val inst = try { XposedHelpers.callStaticMethod(ringCls, "a") } catch (_: Throwable) { null }
                    if (inst != null) {
                        for (m in ringCls.declaredMethods) {
                            if (m.parameterCount == 1 && m.parameterTypes[0].isInstance(matched)) {
                                try {
                                    m.isAccessible = true
                                    m.invoke(inst, matched)
                                    XposedBridge.log("$TAG invoked MiLink ring manager ${m.name} on $targetName")
                                    return
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG triggerMiLinkRingRemoteDevice err: $t")
        }
    }

    const val ACTION_MILINK_CIRCULATE_AUDIO = "dev.watchcontact.phone.ACTION_MILINK_CIRCULATE_AUDIO"
    private data class MiPlayEntry(val id: String, val name: String, val controller: Any)
    private val miplayControllers = java.util.concurrent.ConcurrentHashMap<String, MiPlayEntry>()
    @Volatile private var miplayHooked = false

    private fun hookMiPlayAudioDevices(cl: ClassLoader) {
        if (miplayHooked) return
        miplayHooked = true
        try {
            val tokenCls = XposedHelpers.findClassIfExists("com.miui.miplay.audio.AudioDeviceToken", cl)
            if (tokenCls != null) {
                XposedBridge.hookAllConstructors(tokenCls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        captureMiPlayController(param.thisObject, "mDeviceId", "mDeviceInfo", "mDeviceController")
                    }
                })
            }
            val devCls = XposedHelpers.findClassIfExists("com.miui.miplay.audio.api.AudioDevice", cl)
            if (devCls != null) {
                XposedBridge.hookAllConstructors(devCls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        captureMiPlayController(param.thisObject, "a", "b", "e")
                    }
                })
            }
            XposedBridge.log("$TAG MiPlay AudioDevice/Token hooks armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookMiPlayAudioDevices err: $t")
        }
    }

    private fun captureMiPlayController(obj: Any?, idField: String, infoField: String, ctrlField: String) {
        if (obj == null) return
        try {
            val id = try { XposedHelpers.getObjectField(obj, idField) as? String } catch (_: Throwable) { null }.orEmpty()
            val info = try { XposedHelpers.getObjectField(obj, infoField) } catch (_: Throwable) { null }
            val ctrl = try { XposedHelpers.getObjectField(obj, ctrlField) } catch (_: Throwable) { null }
                ?: obj.javaClass.declaredFields.firstOrNull { it.type.name.contains("IAudioDeviceController") }?.let {
                    it.isAccessible = true; it.get(obj)
                }
                ?: return
            val name = try {
                info?.let {
                    (try { XposedHelpers.callMethod(it, "getName") as? String } catch (_: Throwable) { null })
                        ?: (try { XposedHelpers.getObjectField(it, "mName") as? String } catch (_: Throwable) { null })
                        ?: (try { XposedHelpers.getObjectField(it, "name") as? String } catch (_: Throwable) { null })
                }
            } catch (_: Throwable) { null }.orEmpty()
            val key = id.ifBlank { name }.ifBlank { return }
            miplayControllers[key] = MiPlayEntry(id, name, ctrl)
        } catch (_: Throwable) {}
    }

    /** 通过 HyperOS 4 原生 MiPlay IAudioDeviceController 将手机音频流转至平板 / 电脑 / 音箱，或取消流转切回手机 */
    private fun triggerMiPlayCirculateAudio(targetDid: String, targetName: String, cancel: Boolean) {
        try {
            val entries = miplayControllers.values.toList()
            val matched = entries.firstOrNull { e ->
                (targetDid.isNotBlank() && (e.id.equals(targetDid, true) || targetDid.contains(e.id, true))) ||
                    (targetName.isNotBlank() && e.name.isNotBlank() &&
                        (e.name.contains(targetName, true) || targetName.contains(e.name, true)))
            }
            XposedBridge.log("$TAG triggerMiPlayCirculateAudio(did=$targetDid name=$targetName cancel=$cancel) matched=${matched?.name} pool=${entries.size}")
            if (matched != null) {
                val ret = if (cancel) {
                    XposedHelpers.callMethod(matched.controller, "cancelSelectDevice")
                } else {
                    XposedHelpers.callMethod(matched.controller, "selectDevice")
                }
                XposedBridge.log("$TAG MiPlay ${if (cancel) "cancelSelectDevice" else "selectDevice"}(${matched.name}) -> $ret")
            } else if (cancel) {
                // 取消流转时若未精确命中，尝试对池中所有设备执行 cancelSelectDevice 切回本机
                for (e in entries) {
                    try { XposedHelpers.callMethod(e.controller, "cancelSelectDevice") } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG triggerMiPlayCirculateAudio err: $t")
        }
    }

    private fun sendFindWatchCommand(ctx: Context?, start: Boolean): Boolean {
        val resolvedCtx = ctx ?: try {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        } catch (_: Throwable) { null } ?: return false
        try {
            val res = resolvedCtx.contentResolver.call(
                android.net.Uri.parse(PhoneHookContracts.STATE_PROVIDER_URI),
                "find_watch",
                if (start) "start" else "stop",
                null
            )
            if (res != null) {
                val sent = res.getBoolean("sent", false)
                XposedBridge.log("$TAG PhoneStateProvider.find_watch(start=$start) -> sent=$sent connected=${res.getBoolean("connected", false)}")
                return sent
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG PhoneStateProvider.find_watch err: $t")
        }
        try {
            resolvedCtx.sendBroadcast(
                Intent(ACTION_MILINK_FIND_WATCH).apply {
                    setPackage(PhoneHookContracts.PHONE_APP_PKG)
                    putExtra("start", start)
                }
            )
            return true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG sendFindWatchCommand broadcast err: $t")
            return false
        }
    }

    private fun hookDeviceMethod(cls: Class<*>, methodName: String, resultProvider: (BluetoothDevice) -> Any) {
        try {
            XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val dev = param.args?.firstOrNull { it is BluetoothDevice } as? BluetoothDevice ?: return
                    if (!isOurGalaxyWatch(dev)) return
                    param.result = resultProvider(dev)
                }
            })
        } catch (_: Throwable) {}
    }

    private fun isOurGalaxyWatch(dev: BluetoothDevice): Boolean {
        val name = try { dev.name.orEmpty() } catch (_: Throwable) { "" }
        if (name.contains("Galaxy Watch", ignoreCase = true) || name.contains("SM-L300", ignoreCase = true)) {
            return true
        }
        return try {
            sharedPrefs.reload()
            val savedMac = sharedPrefs.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty()
            val online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
            online && savedMac.isNotBlank() && savedMac.equals(dev.address, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }
}
