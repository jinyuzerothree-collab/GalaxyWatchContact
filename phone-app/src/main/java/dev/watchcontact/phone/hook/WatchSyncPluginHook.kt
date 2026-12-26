package dev.watchcontact.phone.hook

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.database.CursorWrapper
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SubscriptionManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * 完整移植自 EricFL1998/WatchSync v0.82.0 的三星手表插件（watch7plugin / watchuniteplugin）原生桥接：
 * 1. 原生相机控制器（StockWatchCamera）：防禁用 + 伪装能力交换 + `/camera_controller_oobe` 50101 蓝牙 H.264 预览协议 + 拉起小米相机；
 * 2. 原生三星手表短信（MessagesBridge + SmsColumnCursor）：作用域内临时开 `sIsSecDevice` + SQLite 列/WHERE 适配 + 7 天历史回填；
 * 3. 原生手表模式同步（ModeSettingsHook + WearBridge）：勿扰 / 睡眠 / 影院 / 自定义模式双向同步。
 */
object WatchSyncPluginHook {

    private const val TAG = "GWContact/WatchSyncPlugin"

    val TARGET_PACKAGES = setOf(
        "com.samsung.wearable.watch7plugin",
        "com.samsung.wearable.watchuniteplugin",
        "com.samsung.wearable.watch6plugin"
    )

    const val ACTION_CAM_START = "dev.watchcontact.camera.START_BT_PREVIEW"
    const val ACTION_CAM_SHUTTER = "dev.watchcontact.camera.SHUTTER"
    const val ACTION_CAM_SWITCH_LENS = "dev.watchcontact.camera.SWITCH_LENS"
    const val ACTION_CAM_ZOOM = "dev.watchcontact.camera.ZOOM"
    const val ACTION_CAM_STOP = "dev.watchcontact.camera.STOP_BT_PREVIEW"
    const val ACTION_CAM_EVENT = "dev.watchcontact.camera.EVENT_FROM_XIAOMI"
    const val EXTRA_WATCH_MAC = "watch_mac"
    const val EXTRA_LENS = "lens"
    const val EXTRA_ZOOM = "zoom"
    const val EXTRA_EVENT = "event"

    @Volatile private var pluginCtxRef: WeakReference<Context>? = null
    @Volatile private var lastWatchMac: String = ""
    @Volatile private var lastWatchNodeId: String = ""
    @Volatile private var lastWearConnRef: WeakReference<Any>? = null
    @Volatile private var camReceiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return
        val cl = lpparam.classLoader
        val isMainProcess = lpparam.processName == lpparam.packageName
        hookAppContext(cl, isMainProcess)
        hookCapabilityExchange(cl)
        hookCameraController(cl)
        hookMessagesBridge(cl)
        hookModesSync(cl)
        hookRecordingBridge(cl)
        WatchSyncExtrasHook.install(cl)
        XposedBridge.log("$TAG armed in ${lpparam.processName} (main=$isMainProcess)")
    }

    private fun hookAppContext(cl: ClassLoader, isMainProcess: Boolean) {
        try {
            XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    pluginCtxRef = WeakReference(app)
                    registerCameraEventReceiver(app)
                    WatchSyncExtrasHook.onPluginContextReady(app, cl)
                    if (isMainProcess) {
                        mainHandler.postDelayed({ bootstrapConnectedNodes(app, cl) }, 3500L)
                        mainHandler.postDelayed({ bootstrapConnectedNodes(app, cl) }, 12000L)
                    }
                }
            })
        } catch (_: Throwable) {}
    }

    /**
     * 主动扫描已连接的 Wear OS 手表节点（同时兼容 watch7plugin R8 混淆后的 GMS Wearable 类 J.e/J.d/wrappers.a.i）：
     * 1. `/camera_controller_oobe` = "50101"（通知三星手表相机控制器开启 One UI 5.1.1+ 蓝牙 H.264 预览）
     * 2. `MessageDefaultChecker.sendDefaultSmsApplication` + `TelephonySyncHandler.post(ATTACHED)`（触发 7 天短信首次回填）
     */
    private fun bootstrapConnectedNodes(ctx: Context, cl: ClassLoader) {
        Thread({
            try {
                val nodes = queryConnectedNodeIds(ctx, cl)
                if (nodes.isEmpty()) {
                    XposedBridge.log("$TAG bootstrap: 0 connected watch nodes")
                    return@Thread
                }

                val checkerCls = XposedHelpers.findClassIfExists(
                    "com.samsung.android.companionapps.message.common.util.MessageDefaultChecker", cl
                )
                val checker = checkerCls?.let {
                    try { XposedHelpers.callStaticMethod(it, "getInstance", ctx) } catch (_: Throwable) { null }
                }
                val syncCls = XposedHelpers.findClassIfExists(
                    "com.samsung.android.companionapps.message.sync.TelephonySyncHandler", cl
                )

                for (nodeId in nodes) {
                    lastWatchNodeId = nodeId
                    XposedBridge.log("$TAG bootstrap connected watch node=$nodeId")

                    // 1. 声明支持蓝牙 H.264 相机预览（50101）
                    sendMessageViaGms(ctx, cl, nodeId, "/camera_controller_oobe", "50101".toByteArray(Charsets.UTF_8))

                    // 2. 刷新三星手表短信默认应用状态并触发 7 天短信立即回填
                    if (checker != null) {
                        try { XposedHelpers.callMethod(checker, "deleteJsonCache", nodeId) } catch (_: Throwable) {}
                        try { XposedHelpers.callMethod(checker, "sendDefaultSmsApplication", nodeId, true) } catch (_: Throwable) {}
                    }
                    if (syncCls != null) {
                        try {
                            val syncIntent = Intent("com.samsung.wearos.message.ATTACHED")
                                .putExtra("deviceId", nodeId)
                                .putExtra("noDelay", true)
                            XposedHelpers.callStaticMethod(syncCls, "post", syncIntent)
                            XposedBridge.log("$TAG triggered ATTACHED 7-day SMS backfill for node=$nodeId")
                        } catch (t: Throwable) {
                            XposedBridge.log("$TAG trigger ATTACHED failed: $t")
                        }
                    }
                }
                if (checker != null) {
                    try { XposedHelpers.callMethod(checker, "sendDefaultSmsApplicationToAll") } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG bootstrapConnectedNodes failed: $t")
            }
        }, "GWContact-WatchSyncBoot").start()
    }

    fun queryConnectedNodeIdsPublic(ctx: Context, cl: ClassLoader): List<String> = queryConnectedNodeIds(ctx, cl)
    fun sendMessagePublic(ctx: Context, cl: ClassLoader, nodeId: String, path: String, payload: ByteArray): Boolean =
        sendMessageViaGms(ctx, cl, nodeId, path, payload)

    @Suppress("UNCHECKED_CAST")
    private fun queryConnectedNodeIds(ctx: Context, cl: ClassLoader): List<String> {
        // 1. 自适应反射兼容新版 watch7plugin (2.2.15.26120151+ 的 p0/l8) 与旧版 (J)
        for (factoryName in listOf(
            "com.google.android.gms.wearable.p0",
            "com.google.android.gms.wearable.J",
            "com.google.android.gms.wearable.Wearable"
        )) {
            val fCls = XposedHelpers.findClassIfExists(factoryName, cl) ?: continue
            try {
                for (m in fCls.declaredMethods) {
                    if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                    val pt = m.parameterTypes
                    if (pt.size != 1 || !Context::class.java.isAssignableFrom(pt[0])) continue
                    val rt = m.returnType
                    // NodeClient 拥有 0 参方法返回 Task<List<Node>>，且没有 (String,String,byte[]) 方法
                    val hasSendMsg = rt.methods.any { rm ->
                        val rpt = rm.parameterTypes
                        rpt.size == 3 && rpt[0] == String::class.java && rpt[1] == String::class.java && rpt[2] == ByteArray::class.java
                    }
                    if (hasSendMsg) continue
                    val taskGetters = rt.declaredMethods.filter { rm ->
                        rm.parameterCount == 0 &&
                            !java.lang.reflect.Modifier.isStatic(rm.modifiers) &&
                            rm.returnType.name.startsWith("com.google.android.gms.tasks.")
                    }
                    if (taskGetters.isEmpty()) continue
                    m.isAccessible = true
                    val client = m.invoke(null, ctx) ?: continue
                    for (tg in taskGetters) {
                        try {
                            tg.isAccessible = true
                            val task = tg.invoke(client) ?: continue
                            val res = awaitTaskResult(task, 3500L)
                            if (res is List<*> && res.isNotEmpty()) {
                                val ids = res.mapNotNull { extractNodeId(it) }.filter { it.isNotBlank() }
                                if (ids.isNotEmpty()) {
                                    XposedBridge.log("$TAG queryConnectedNodeIds($factoryName.${m.name}->${tg.name}) found ${ids.size} node(s): $ids")
                                    return ids
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG queryConnectedNodeIds($factoryName) err: $t")
            }
        }
        if (lastWatchNodeId.isNotBlank()) return listOf(lastWatchNodeId)
        return emptyList()
    }

    private fun awaitTaskResult(task: Any, timeoutMs: Long): Any? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val cls = task.javaClass
        val isCompleteMethod = cls.methods.firstOrNull { it.name == "isComplete" && it.parameterCount == 0 }
            ?: cls.methods.firstOrNull { it.parameterCount == 0 && it.returnType == java.lang.Boolean.TYPE && it.name.length <= 2 }
        val getResultMethod = cls.methods.firstOrNull { it.name == "getResult" && it.parameterCount == 0 }
            ?: cls.methods.firstOrNull {
                it.parameterCount == 0 &&
                    it.returnType == Any::class.java &&
                    !it.name.startsWith("to") &&
                    !it.name.startsWith("getClass")
            }
        while (System.currentTimeMillis() < deadline) {
            try {
                if (isCompleteMethod != null && (isCompleteMethod.invoke(task) as? Boolean) == true) {
                    return getResultMethod?.invoke(task)
                }
            } catch (_: Throwable) {}
            try {
                val res = getResultMethod?.invoke(task)
                if (res != null) return res
            } catch (_: Throwable) {}
            try { Thread.sleep(80L) } catch (_: InterruptedException) { break }
        }
        return null
    }

    private fun extractNodeId(node: Any?): String? {
        if (node == null) return null
        try {
            val id = XposedHelpers.callMethod(node, "getId") as? String
            if (!id.isNullOrBlank()) return id
        } catch (_: Throwable) {}
        try {
            val a = XposedHelpers.getObjectField(node, "a") as? String
            if (!a.isNullOrBlank()) return a
        } catch (_: Throwable) {}
        for (f in node.javaClass.declaredFields) {
            if (f.type == String::class.java) {
                f.isAccessible = true
                val v = try { f.get(node) as? String } catch (_: Throwable) { null }
                if (!v.isNullOrBlank() && v.length in 6..32 && !v.contains(" ")) return v
            }
        }
        return null
    }

    private fun sendMessageViaGms(ctx: Context, cl: ClassLoader, nodeId: String, path: String, payload: ByteArray): Boolean {
        // 自适应反射兼容新版 watch7plugin (p0->x7) / 旧版 (J.d) / 未混淆 Wearable
        for (factoryName in listOf(
            "com.google.android.gms.wearable.p0",
            "com.google.android.gms.wearable.J",
            "com.google.android.gms.wearable.Wearable"
        )) {
            val fCls = XposedHelpers.findClassIfExists(factoryName, cl) ?: continue
            try {
                for (m in fCls.declaredMethods) {
                    if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                    val pt = m.parameterTypes
                    if (pt.size != 1 || !Context::class.java.isAssignableFrom(pt[0])) continue
                    val sendMethod = m.returnType.methods.firstOrNull { rm ->
                        val rpt = rm.parameterTypes
                        rpt.size == 3 &&
                            rpt[0] == String::class.java &&
                            rpt[1] == String::class.java &&
                            rpt[2] == ByteArray::class.java
                    } ?: continue
                    m.isAccessible = true
                    val msgClient = m.invoke(null, ctx) ?: continue
                    sendMethod.isAccessible = true
                    sendMethod.invoke(msgClient, nodeId, path, payload)
                    XposedBridge.log("$TAG sendMessage($factoryName.${m.name}->${sendMethod.name}) path=$path node=$nodeId len=${payload.size}")
                    return true
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG sendMessage($factoryName) failed: $t")
            }
        }
        return false
    }

    // ==================== 1. 能力交换伪装（ShmCompat） ====================
    private fun hookCapabilityExchange(cl: ClassLoader) {
        try {
            val msgCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.capability.CapabilityExchangeMessage", cl
            )
            if (msgCls != null) {
                XposedBridge.hookAllConstructors(msgCls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        patchCapabilityMap(param.thisObject)
                    }
                })
            }
            val senderCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.capability.CapabilityExchangeSender", cl
            )
            if (senderCls != null) {
                XposedBridge.hookAllMethods(senderCls, "setCapabilityMessage", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.args.firstOrNull()?.let { patchCapabilityMap(it) }
                    }
                })
            }
            val capComp = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.service.CapabilityCompanion", cl
            )
            if (capComp != null) {
                XposedBridge.hookAllMethods(capComp, "onConnectionStateChanged", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val mac = XposedHelpers.getObjectField(param.thisObject, "mLastestConnectedBtAddr") as? String
                            if (!mac.isNullOrBlank()) lastWatchMac = mac
                        } catch (_: Throwable) {}
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookCapabilityExchange failed: $t")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun patchCapabilityMap(msgObj: Any) {
        try {
            val map = XposedHelpers.callMethod(msgObj, "getData") as? MutableMap<String, Any?> ?: return
            map["vender"] = "samsung"
            val csc = map["csc"] as? String
            if (csc.isNullOrBlank()) map["csc"] = "CHC"
            map["modelNumber"] = "SM-S928B"
            map["defaultAppMessage"] = "com.samsung.android.messaging"
        } catch (_: Throwable) {}
    }

    // ==================== 2. 原生三星手表相机控制器（StockWatchCamera） ====================
    private fun hookCameraController(cl: ClassLoader) {
        // 2a. 阻止插件向手表发送 app_disable 禁用三星相机控制器
        try {
            val senderCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.cameracontroller.interfaceconnection.CamCtrlEnableSender", cl
            )
            if (senderCls != null) {
                XposedBridge.hookAllMethods(senderCls, "validateDevice", XC_MethodReplacement.returnConstant(true))
                XposedBridge.hookAllMethods(senderCls, "sendMessage", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = null
                    }
                })
                XposedBridge.hookAllMethods(senderCls, "sendMessage\$lambda\$3", XC_MethodReplacement.returnConstant(null))
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG CamCtrlEnableSender hook failed: $t")
        }

        // 2a2. 屏蔽 WifiDisplayCtrl 调用三星私有 DisplayManager.semStopScanWifiDisplays() 等 API 导致的 NoSuchMethodError
        try {
            val wfdCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.cameracontroller.connections.wifip2p.WifiDisplayCtrl", cl
            )
            if (wfdCls != null) {
                for (m in listOf(
                    "stopSearchWifiDisplayDevice",
                    "startSearchWifiDisplayDevice",
                    "connectWifiDisplay",
                    "disconnectWifiDisplay",
                    "disconnectWifiDisplayDevice",
                    "stopWifiDisplay"
                )) {
                    try {
                        XposedBridge.hookAllMethods(wfdCls, m, XC_MethodReplacement.returnConstant(null))
                    } catch (_: Throwable) {}
                }
                XposedBridge.log("$TAG WifiDisplayCtrl sem* guards armed")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG WifiDisplayCtrl hook failed: $t")
        }

        // 2b. Patch SupportApi 标志位（声明支持 One UI 5.1.1+ 蓝牙预览）
        try {
            val supCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.cameracontroller.event.SupportApi", cl
            )
            if (supCls != null) {
                val applyFlags = {
                    try { XposedHelpers.setStaticBooleanField(supCls, "isSamsungDevice", true) } catch (_: Throwable) {}
                    try { XposedHelpers.setStaticBooleanField(supCls, "support", true) } catch (_: Throwable) {}
                    try { XposedHelpers.setStaticBooleanField(supCls, "CAMERA_SUPPORT_WATCH_CONTROL", true) } catch (_: Throwable) {}
                    try { XposedHelpers.setStaticIntField(supCls, "oneUiVersion", 50101) } catch (_: Throwable) {}
                }
                applyFlags()
                XposedBridge.hookAllMethods(supCls, "initialize", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        applyFlags()
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG SupportApi hook failed: $t")
        }

        // 2c. 拦截 WearConnection.onMessageReceived（/camera_controller 协议）
        try {
            val wearConnCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.cameracontroller.datalayer.WearConnection", cl
            )
            if (wearConnCls != null) {
                XposedBridge.hookAllMethods(wearConnCls, "onMessageReceived", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val event = param.args.firstOrNull() ?: return
                        val path = try { XposedHelpers.callMethod(event, "getPath") as? String } catch (_: Throwable) { null } ?: return
                        if (path != "/camera_controller") return
                        val data = try { XposedHelpers.callMethod(event, "getData") as? ByteArray } catch (_: Throwable) { null } ?: return
                        val nodeId = try { XposedHelpers.callMethod(event, "getSourceNodeId") as? String } catch (_: Throwable) { null }.orEmpty()
                        if (nodeId.isNotBlank()) lastWatchNodeId = nodeId
                        lastWearConnRef = WeakReference(param.thisObject)

                        val raw = String(data, Charsets.UTF_8)
                        val json = try { JSONObject(raw) } catch (_: Throwable) { return }
                        val msgId = json.optString("msgId", "")
                        XposedBridge.log("$TAG /camera_controller rx: msgId=$msgId node=$nodeId")

                        when (msgId) {
                            "notify-camera-controller-app-launched",
                            "request-camera-start",
                            "notify-camera-controller-app-resumed" -> {
                                val mac = resolveWatchMac(cl, nodeId)
                                launchXiaomiCameraAndStartPreview(mac)
                                sendOobeVersion(param.thisObject, nodeId)
                                sendWatchCameraStates(param.thisObject, nodeId, lens = "back")
                                param.result = null
                            }
                            "request-current-states",
                            "notify-app-version",
                            "notify-camera-controller-mirroring-type" -> {
                                sendOobeVersion(param.thisObject, nodeId)
                                sendWatchCameraStates(param.thisObject, nodeId, lens = "back")
                                param.result = null
                            }
                            "request-take-picture" -> {
                                dispatchCameraIpc("shutter")
                                param.result = null
                            }
                            "request-change-lens", "request-switch-camera" -> {
                                dispatchCameraIpc("switch_lens")
                                param.result = null
                            }
                            "request-zoom", "request-zoom-in", "request-zoom-out" -> {
                                val zVal = json.optString("value", "")
                                dispatchCameraIpc("zoom", "$msgId:$zVal")
                                param.result = null
                            }
                            "request-camera-terminate",
                            "notify-camera-controller-app-terminated",
                            "request-wfd-disconnect" -> {
                                dispatchCameraIpc("stop")
                                param.result = null
                            }
                            "request-wfd-on" -> {
                                sendWatchCamMessage(param.thisObject, nodeId, "on-camera-terminated", "{}")
                                param.result = null
                            }
                        }
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG WearConnection hook failed: $t")
        }
    }

    /** 直连小米相机指令通道：显式广播 + onNewIntent 双保险，彻底绕过 Android 11+ 包可见性与 HyperOS 广播防火墙 */
    private fun dispatchCameraIpc(action: String, arg: String = "") {
        val ctx = pluginCtxRef?.get() ?: return
        // 1. 显式包名广播直达 com.android.camera（系统级相机动态注册接收器，零延迟）
        try {
            ctx.sendBroadcast(Intent("dev.watchcontact.camera.DIRECT_CMD").apply {
                setPackage("com.android.camera")
                putExtra("action", action)
                putExtra("arg", arg)
                putExtra("ts", System.currentTimeMillis())
            })
        } catch (_: Throwable) {}
        // 2. 活跃控制指令（快门/切镜头/变焦）追加 onNewIntent 保底，100% 穿透
        if (action in setOf("shutter", "switch_lens", "zoom")) {
            try {
                ctx.startActivity(Intent().apply {
                    setClassName("com.android.camera", "com.android.camera.Camera")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    putExtra("gw_cam_action", action)
                    putExtra("gw_cam_arg", arg)
                    putExtra("gw_cam_ts", System.currentTimeMillis())
                })
            } catch (_: Throwable) {}
        }
        // 3. 兼容旧版 PhoneStateProvider（若有包可见性则同步写入）
        try {
            ctx.contentResolver.call(
                Uri.parse("content://dev.watchcontact.phone.state"),
                "camera_cmd_put",
                action,
                Bundle().apply { putString("arg", arg) }
            )
        } catch (_: Throwable) {}
        XposedBridge.log("$TAG dispatchCameraIpc(direct) action=$action arg=$arg")
    }

    private fun resolveWatchMac(cl: ClassLoader, nodeId: String): String {
        if (nodeId.isNotBlank()) {
            try {
                val linkerCls = XposedHelpers.findClassIfExists(
                    "com.samsung.android.companionservice.linker.ConnectionCompanionLinker", cl
                )
                val inst = linkerCls?.let { XposedHelpers.getStaticObjectField(it, "INSTANCE") }
                val mac = inst?.let { XposedHelpers.callMethod(it, "getBTAddressFromNodeId", nodeId) as? String }
                if (!mac.isNullOrBlank()) {
                    lastWatchMac = mac
                    return mac
                }
            } catch (_: Throwable) {}
        }
        return lastWatchMac
    }

    private fun launchXiaomiCameraAndStartPreview(mac: String) {
        val ctx = pluginCtxRef?.get() ?: return
        val launch = {
            try {
                val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                    setClassName("com.android.camera", "com.android.camera.Camera")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    putExtra(EXTRA_WATCH_MAC, mac)
                }
                ctx.startActivity(intent)
            } catch (_: Throwable) {
                try {
                    val fallback = ctx.packageManager.getLaunchIntentForPackage("com.android.camera")?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra(EXTRA_WATCH_MAC, mac)
                    }
                    if (fallback != null) ctx.startActivity(fallback)
                } catch (_: Throwable) {}
            }
            ctx.sendBroadcast(
                Intent(ACTION_CAM_START).apply {
                    setPackage("com.android.camera")
                    putExtra(EXTRA_WATCH_MAC, mac)
                }
            )
        }
        mainHandler.postDelayed(launch, 150L)
        mainHandler.postDelayed({
            ctx.sendBroadcast(
                Intent(ACTION_CAM_START).apply {
                    setPackage("com.android.camera")
                    putExtra(EXTRA_WATCH_MAC, mac)
                }
            )
        }, 1100L)
    }

    private fun sendOobeVersion(wearConn: Any, nodeId: String) {
        sendRawWearableMessage(wearConn, nodeId, "/camera_controller_oobe", "50101".toByteArray(Charsets.UTF_8))
    }

    private fun sendWatchCameraStates(wearConn: Any, nodeId: String, lens: String) {
        sendWatchCamMessage(wearConn, nodeId, "on-camera-started", "")
        val special = JSONObject().apply {
            put("supportZoom", true)
            put("isZoomAvailable", true)
            put("supportAngleChange", true)
            put("supportTouchFocus", false)
            put("zoomCategory", "NORMAL")
        }
        sendWatchCamMessage(wearConn, nodeId, "on-set-special-states", special.toString())
        val current = JSONObject().apply {
            put("modeName", "Photo")
            put("isRecordingMode", false)
            put("isSupported", 1)
            put("lensState", lens)
            put("flashState", "off")
            put("timerState", "disabled")
            put("orientation", 0)
            put("previewWidth", 640)
            put("previewHeight", 640)
            put("supportNewTimerConcept", false)
            put("zoomLevel", 100)
            put("zoomMin", 100)
            put("zoomMax", 1000)
        }
        sendWatchCamMessage(wearConn, nodeId, "on-set-current-states", current.toString())
    }

    private fun sendWatchCamMessage(wearConn: Any, nodeId: String, msgId: String, value: String) {
        val payload = JSONObject().apply {
            put("msgId", msgId)
            put("value", value)
        }.toString().toByteArray(Charsets.UTF_8)
        sendRawWearableMessage(wearConn, nodeId, "/camera_controller", payload)
    }

    private fun sendRawWearableMessage(wearConn: Any, nodeId: String, path: String, payload: ByteArray) {
        if (nodeId.isBlank()) return
        val ctx = pluginCtxRef?.get()
        if (ctx != null && sendMessageViaGms(ctx, wearConn.javaClass.classLoader, nodeId, path, payload)) {
            return
        }
        try {
            for (f in wearConn.javaClass.declaredFields) {
                f.isAccessible = true
                val v = f.get(wearConn) ?: continue
                if (v.javaClass.name.contains("MessageClient", true)) {
                    XposedHelpers.callMethod(v, "sendMessage", nodeId, path, payload)
                    return
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG sendRawWearableMessage($path) failed: $t")
        }
    }

    private fun registerCameraEventReceiver(app: Application) {
        if (camReceiverRegistered) return
        camReceiverRegistered = true
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_CAM_EVENT) return
                val wc = lastWearConnRef?.get() ?: return
                val nodeId = lastWatchNodeId
                if (nodeId.isBlank()) return
                when (intent.getStringExtra(EXTRA_EVENT)) {
                    "picture_taken" -> sendWatchCamMessage(wc, nodeId, "on-picture-taken", "")
                    "cancel_capture" -> sendWatchCamMessage(wc, nodeId, "on-cancel-capture", "")
                    "terminated" -> sendWatchCamMessage(wc, nodeId, "on-camera-terminated", "{}")
                    "lens" -> sendWatchCameraStates(wc, nodeId, intent.getStringExtra(EXTRA_LENS) ?: "back")
                }
            }
        }
        val filter = IntentFilter(ACTION_CAM_EVENT)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(rx, filter)
            }
        } catch (_: Throwable) {}
    }

    // ==================== 3. 原生三星手表短信桥接（MessagesBridge + SmsColumnCursor） ====================
    private fun hookMessagesBridge(cl: ClassLoader) {
        // 3a0. 防止新版 watch7plugin (2.2.15.26120151+) 注册不存在的三星短信 MessageContentProvider 触发 SecurityException 启动崩溃
        try {
            val msgCompCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.MessageCompanion", cl
            )
            if (msgCompCls != null) {
                XposedBridge.hookAllMethods(
                    msgCompCls,
                    "registerSamsungMessageLocalDbPartsObserver",
                    XC_MethodReplacement.returnConstant(null)
                )
                XposedBridge.log("$TAG MessageCompanion.registerSamsungMessageLocalDbPartsObserver guarded")
            }
            XposedBridge.hookAllMethods(
                android.content.ContentResolver::class.java,
                "registerContentObserver",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val uri = param.args.firstOrNull() as? Uri ?: return
                        val auth = uri.authority.orEmpty()
                        if (auth.startsWith("com.samsung.android.messaging") ||
                            auth.startsWith("com.samsung.mms")
                        ) {
                            XposedBridge.log("$TAG skipped missing Samsung provider observer: $uri")
                            param.result = null
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG MessageCompanion provider guard failed: $t")
        }

        // 3a. 防止 OOBE 隐藏三星手表短信
        try {
            val checker = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.common.util.MessageDefaultChecker", cl
            )
            if (checker != null) {
                XposedBridge.hookAllMethods(checker, "isDefaultSmsApp", XC_MethodReplacement.returnConstant(true))
                XposedBridge.hookAllMethods(checker, "isSamsungMessageDefault", XC_MethodReplacement.returnConstant(true))
            }
            val pkgInfo = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.common.util.PackageInfo", cl
            )
            if (pkgInfo != null) {
                XposedBridge.hookAllMethods(pkgInfo, "isSamsungMessagePreloaded", XC_MethodReplacement.returnConstant(true))
                XposedBridge.hookAllMethods(pkgInfo, "isSamsungMessageEnabled", XC_MethodReplacement.returnConstant(true))
            }
            val defReq = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.communication.datamodel.DefaultSmsApplicationRequest", cl
            )
            if (defReq != null) {
                XposedBridge.hookAllConstructors(defReq, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val obj = param.thisObject ?: return
                        try { XposedHelpers.setBooleanField(obj, "mIsDefaultSmsApplication", true) } catch (_: Throwable) {}
                        try { XposedHelpers.setBooleanField(obj, "mIsSamsungMessagePreload", true) } catch (_: Throwable) {}
                        try { XposedHelpers.setBooleanField(obj, "mEnable", true) } catch (_: Throwable) {}
                        try { XposedHelpers.setObjectField(obj, "mDefaultSmsApplicationPackageName", "com.samsung.android.messaging") } catch (_: Throwable) {}
                        try { XposedHelpers.setBooleanField(obj, "mIsNeedToChangeAppTray", true) } catch (_: Throwable) {}
                    }
                })
                XposedBridge.hookAllMethods(defReq, "toJSON", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val res = param.result as? JSONObject ?: return
                        try {
                            res.put("status", true)
                            res.put("preloaded", true)
                            res.put("enable", true)
                            res.put("packageName", "com.samsung.android.messaging")
                            res.put("isNeedToChangeAppTray", true)
                        } catch (_: Throwable) {}
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookMessagesBridge gates failed: $t")
        }

        // 3b. 作用域内临时打开 PhoneDeviceConfig.sIsSecDevice = true（仅 TelephonySyncHandler.post 内）
        try {
            val syncHandler = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.sync.TelephonySyncHandler", cl
            )
            val devCfg = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.common.util.PhoneDeviceConfig", cl
            )
            if (syncHandler != null && devCfg != null) {
                XposedBridge.hookAllMethods(syncHandler, "post", object : XC_MethodHook() {
                    private val prev = ThreadLocal<Boolean>()
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            prev.set(XposedHelpers.getStaticBooleanField(devCfg, "sIsSecDevice"))
                            XposedHelpers.setStaticBooleanField(devCfg, "sIsSecDevice", true)
                        } catch (_: Throwable) {}
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val p = prev.get()
                            if (p != null) XposedHelpers.setStaticBooleanField(devCfg, "sIsSecDevice", p)
                            prev.remove()
                        } catch (_: Throwable) {}
                    }
                })
            }
        } catch (_: Throwable) {}

        // 3c. 同步开关与 7 天历史回填
        try {
            val notifWrap = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.common.notification.NotificationSettingWrapper", cl
            )
            if (notifWrap != null) {
                XposedBridge.hookAllMethods(notifWrap, "isWatchMessageInstalled", XC_MethodReplacement.returnConstant(true))
                XposedBridge.hookAllMethods(notifWrap, "isNeedSendDefaultSmsInd", XC_MethodReplacement.returnConstant(true))
                XposedBridge.hookAllMethods(notifWrap, "getMessageAppEnable", XC_MethodReplacement.returnConstant(true))
            }
            val prefCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.sync.WatchSyncPreference", cl
            )
            if (prefCls != null) {
                XposedBridge.hookAllMethods(prefCls, "isMessageWatchInstalled", XC_MethodReplacement.returnConstant(true))
                XposedBridge.hookAllMethods(prefCls, "isMessageAppEnabled", XC_MethodReplacement.returnConstant(true))
            }
            val condCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.sync.WatchSyncCondition", cl
            )
            if (condCls != null) {
                XposedBridge.hookAllMethods(condCls, "create", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cond = param.result ?: return
                        try {
                            val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
                            val cur = XposedHelpers.getLongField(cond, "mDate")
                            XposedHelpers.setLongField(cond, "mDate", if (cur <= 0L) sevenDaysAgo else minOf(cur, sevenDaysAgo))
                        } catch (_: Throwable) {}
                    }
                })
            }
        } catch (_: Throwable) {}

        // 3d. SqliteWrapper.query 清洗三星独有列与 WHERE 条件，兼容小米 com.android.mms 数据库，同时兜底 null Context 防止子进程 NPE 崩环
        try {
            val sqlWrap = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.common.SqliteWrapper", cl
            )
            if (sqlWrap != null) {
                val fillNullContext = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        if (args.isNotEmpty() && args[0] == null) {
                            val fallback = pluginCtxRef?.get()
                            if (fallback != null) {
                                args[0] = fallback
                            } else {
                                param.result = 0
                            }
                        }
                    }
                }
                for (op in listOf("delete", "insert", "update")) {
                    try { XposedBridge.hookAllMethods(sqlWrap, op, fillNullContext) } catch (_: Throwable) {}
                }
                XposedBridge.hookAllMethods(sqlWrap, "query", object : XC_MethodHook() {
                    private val origProj = ThreadLocal<Array<String>?>()
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        if (args.isNotEmpty() && args[0] == null) {
                            args[0] = pluginCtxRef?.get() ?: return
                        }
                        val uriIdx = args.indexOfFirst { it is Uri }
                        if (uriIdx < 0) return
                        val uri = args[uriIdx] as Uri
                        val auth = uri.authority.orEmpty()
                        if (auth != "sms" && auth != "mms" && auth != "mms-sms") return

                        val projIdx = uriIdx + 1
                        val selIdx = uriIdx + 2
                        if (projIdx < args.size && args[projIdx] is Array<*>) {
                            @Suppress("UNCHECKED_CAST")
                            val proj = args[projIdx] as Array<String>
                            origProj.set(proj)
                            val filtered = proj.mapNotNull { col ->
                                when (col) {
                                    in SAMSUNG_ONLY_COLS -> null
                                    "sim_slot" -> "sim_id"
                                    else -> col
                                }
                            }.distinct().toTypedArray()
                            args[projIdx] = filtered
                        }
                        if (selIdx < args.size && args[selIdx] is String) {
                            args[selIdx] = sanitizeSmsSelection(args[selIdx] as String)
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val requested = origProj.get()
                        origProj.remove()
                        val cursor = param.result as? Cursor ?: return
                        if (requested != null) {
                            param.result = SmsColumnCursor(cursor, requested)
                        }
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG SqliteWrapper hook failed: $t")
        }

        // 3e. 手机端点击“在手机上打开”跳转小米原生短信会话（注意：makePendingIntent 返回值是 Intent 而非 PendingIntent）
        try {
            val storeCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.message.common.StoreMessageToPhone", cl
            )
            if (storeCls != null) {
                XposedBridge.hookAllMethods(storeCls, "makePendingIntent", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val original = param.result as? Intent ?: return
                        val ctx = pluginCtxRef?.get() ?: return
                        val comp = original.component
                        if (comp != null && comp.packageName == "com.android.mms") return
                        val threadId = (param.args.firstOrNull { it is Long } as? Long) ?: -1L
                        val pm = ctx.packageManager
                        if (threadId <= 0L) {
                            val inbox = pm.getLaunchIntentForPackage("com.android.mms")
                            if (inbox != null) {
                                inbox.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                param.result = inbox
                            }
                            return
                        }
                        val view = Intent(Intent.ACTION_VIEW).apply {
                            setClassName("com.android.mms", "com.android.mms.ui.ConversationEntryActivity")
                            data = Uri.parse("content://mms-sms/conversations/$threadId")
                            putExtra("thread_id", threadId)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                        val target = pm.resolveActivity(view, 0)
                        if (target != null && target.activityInfo?.exported == true) {
                            param.result = view
                        } else {
                            pm.getLaunchIntentForPackage("com.android.mms")?.let {
                                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                param.result = it
                            }
                        }
                    }
                })
            }
        } catch (_: Throwable) {}
    }

    private val SAMSUNG_ONLY_COLS = setOf(
        "sim_imsi", "callback_number", "correlation_tag", "group_id", "group_type",
        "hidden", "reserved", "bin_info", "using_mode", "app_id", "secret_mode",
        "deletable", "pri", "teleservice_id", "roam_pending", "spam_report", "safe_message"
    )

    private fun sanitizeSmsSelection(sel: String): String {
        var s = sel
        s = s.replace(Regex("\\(\\(group_type\\s+is\\s+null\\s+and\\s+type\\s*=\\s*2\\)\\s+or\\s+group_type\\s*=\\s*2\\)", RegexOption.IGNORE_CASE), "(type = 2)")
        s = s.replace(Regex("delivery_date\\s+IS\\s+NOT\\s+NULL", RegexOption.IGNORE_CASE), "0=1")
        for (col in listOf("using_mode", "group_id", "app_id", "hidden", "reserved", "bin_info", "secret_mode", "group_type")) {
            s = s.replace(Regex("\\b$col\\s*(=|!=|<>|<=|>=|<|>)\\s*[^\\s\\)]+", RegexOption.IGNORE_CASE), "1=1")
            s = s.replace(Regex("\\b$col\\s+IS\\s+(NOT\\s+)?NULL", RegexOption.IGNORE_CASE), "1=1")
        }
        return s
    }

    private class SmsColumnCursor(
        cursor: Cursor,
        private val requestedColumns: Array<String>
    ) : CursorWrapper(cursor) {
        override fun getColumnIndex(columnName: String?): Int {
            if (columnName == null) return -1
            val real = super.getColumnIndex(columnName)
            if (real >= 0) return real
            if (columnName == "sim_slot") {
                val simIdIdx = super.getColumnIndex("sim_id")
                if (simIdIdx >= 0) return simIdIdx
            }
            val virtIdx = requestedColumns.indexOf(columnName)
            return if (virtIdx >= 0) 10000 + virtIdx else -1
        }

        override fun getColumnIndexOrThrow(columnName: String?): Int {
            val idx = getColumnIndex(columnName)
            return if (idx >= 0) idx else 10000
        }

        override fun getString(columnIndex: Int): String? =
            if (columnIndex >= 10000) "" else super.getString(columnIndex)

        override fun getInt(columnIndex: Int): Int {
            if (columnIndex >= 10000) return 0
            val name = try { super.getColumnName(columnIndex) } catch (_: Throwable) { "" }
            val v = super.getInt(columnIndex)
            if (name == "sim_id") {
                return try { SubscriptionManager.getSlotIndex(v).coerceAtLeast(0) } catch (_: Throwable) { 0 }
            }
            return v
        }

        override fun getLong(columnIndex: Int): Long =
            if (columnIndex >= 10000) 0L else super.getLong(columnIndex)

        override fun isNull(columnIndex: Int): Boolean =
            if (columnIndex >= 10000) false else super.isNull(columnIndex)
    }

    // ==================== 4. 原生模式双向同步（ModeSettingsHook + DND/Bedtime） ====================
    private fun hookModesSync(cl: ClassLoader) {
        // 4a. 监听手表端勿扰切换 -> 同步小米手机 DND
        try {
            val dndMgr = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.settings.dnd.DndTurnOnNowDataItemManager", cl
            )
            if (dndMgr != null) {
                XposedBridge.hookAllMethods(dndMgr, "onDataChanged", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val item = param.args.firstOrNull() ?: return
                        syncWatchDndToPhone(item)
                    }
                })
            }
        } catch (_: Throwable) {}

        // 4b. Hook SettingsCompanion.callBedtimeMethod 暴露原生模式列表（勿扰 / 睡眠 / 影院）
        try {
            val settingsComp = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.service.SettingsCompanion", cl
            )
            if (settingsComp != null) {
                XposedBridge.hookAllMethods(settingsComp, "putSyncBedtimeMode", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.args.size >= 2 && param.args[1] == false) {
                            param.args[1] = true
                        }
                    }
                })
                XposedBridge.hookAllMethods(settingsComp, "callBedtimeMethod", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        val name = args.firstOrNull { it is String } as? String ?: return
                        val reqBundle = args.lastOrNull { it is Bundle } as? Bundle
                        val ctx = pluginCtxRef?.get() ?: return
                        when (name) {
                            "get_mode_list" -> {
                                val modes = buildModeListFromHyperModes(ctx)
                                param.result = Bundle().apply {
                                    putString("mode_list", JSONObject().put("modes", modes).toString())
                                }
                            }
                            "set_mode" -> {
                                val modeId = reqBundle?.getLong("mode_id", -1L) ?: -1L
                                val running = reqBundle?.getBoolean("mode_is_running", false) ?: false
                                applyModeFromWatch(ctx, modeId, running)
                                param.result = Bundle().apply { putString("result", "success") }
                            }
                        }
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookModesSync failed: $t")
        }
    }

    private fun syncWatchDndToPhone(dataItem: Any) {
        try {
            val dmItemCls = XposedHelpers.findClassIfExists(
                "com.google.android.gms.wearable.DataMapItem", dataItem.javaClass.classLoader
            ) ?: return
            val dmi = XposedHelpers.callStaticMethod(dmItemCls, "fromDataItem", dataItem)
            val dm = XposedHelpers.callMethod(dmi, "getDataMap")
            val from = XposedHelpers.callMethod(dm, "getString", "from", "") as? String ?: ""
            if (from.lowercase(Locale.ROOT) == "phone") return
            val checked = XposedHelpers.callMethod(dm, "getBoolean", "booleanIsChecked", false) as? Boolean ?: return
            applyPhoneDnd(checked)
        } catch (_: Throwable) {}
    }

    private val hyperModeIdMap = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /**
     * 优先读取手机端已安装的 HyperModes（Settings.Global["pixel_routines_full_config"]）全部模式，
     * 动态映射为三星手表原生模式列表；若 HyperModes 尚未初始化则回退默认睡眠/勿扰/影院三项。
     */
    private fun buildModeListFromHyperModes(ctx: Context): JSONArray {
        val dndOn = try { Settings.Global.getInt(ctx.contentResolver, "zen_mode", 0) != 0 } catch (_: Throwable) { false }
        val result = JSONArray()
        try {
            val raw = Settings.Global.getString(ctx.contentResolver, "pixel_routines_full_config")
            if (!raw.isNullOrBlank()) {
                val cfg = JSONObject(raw)
                val activeId = if (cfg.isNull("activeModeId")) null else cfg.optString("activeModeId", null)
                val arr = cfg.optJSONArray("modes")
                if (arr != null && arr.length() > 0) {
                    var nextCustomId = 200L
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val id = m.optString("id", "")
                        if (id.isBlank()) continue
                        val type = m.optString("type", "").uppercase(Locale.ROOT)
                        val title = m.optString("name", "").ifBlank {
                            when (id) {
                                "bedtime" -> "睡眠"
                                "cinema" -> "影院"
                                "driving" -> "驾驶"
                                "work" -> "工作"
                                "exercise" -> "运动"
                                else -> id
                            }
                        }
                        val (samsungId, iconId) = when {
                            id == "bedtime" || type == "BEDTIME" -> 100L to 24
                            id == "cinema" || type == "THEATER" -> 105L to 226
                            id == "driving" || type == "DRIVING" -> 102L to 26
                            id == "exercise" || type == "EXERCISE" -> 103L to 27
                            id == "work" || type == "WORK" -> 104L to 28
                            else -> (nextCustomId++) to 25
                        }
                        hyperModeIdMap[samsungId] = id
                        result.put(JSONObject().apply {
                            put("modeId", samsungId)
                            put("displayName", title)
                            put("displayNameResId", JSONObject.NULL)
                            put("iconId", iconId)
                            put("iconLayoutColor", 0)
                            put("isRunning", id == activeId)
                            put("order", i)
                        })
                    }
                    // 确保始终包含系统勿扰入口
                    if (!hyperModeIdMap.containsKey(101L)) {
                        result.put(JSONObject().apply {
                            put("modeId", 101L)
                            put("displayName", "勿扰")
                            put("displayNameResId", JSONObject.NULL)
                            put("iconId", 25)
                            put("iconLayoutColor", 0)
                            put("isRunning", dndOn)
                            put("order", result.length())
                        })
                    }
                    XposedBridge.log("$TAG loaded ${result.length()} modes from HyperModes (active=$activeId)")
                    return result
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG buildModeListFromHyperModes fallback: $t")
        }

        // 回退默认三模式
        return JSONArray().apply {
            put(JSONObject().apply {
                put("modeId", 100L); put("displayName", "睡眠"); put("displayNameResId", JSONObject.NULL)
                put("iconId", 24); put("iconLayoutColor", 0); put("isRunning", false); put("order", 0)
            })
            put(JSONObject().apply {
                put("modeId", 101L); put("displayName", "勿扰"); put("displayNameResId", JSONObject.NULL)
                put("iconId", 25); put("iconLayoutColor", 0); put("isRunning", dndOn); put("order", 1)
            })
            put(JSONObject().apply {
                put("modeId", 105L); put("displayName", "影院"); put("displayNameResId", JSONObject.NULL)
                put("iconId", 226); put("iconLayoutColor", 0); put("isRunning", false); put("order", 2)
            })
        }
    }

    private fun applyModeFromWatch(ctx: Context, modeId: Long, running: Boolean) {
        if (modeId == 101L || modeId == 100L) {
            applyPhoneDnd(running)
        }
        val hyperId = hyperModeIdMap[modeId] ?: when (modeId) {
            100L -> "bedtime"
            105L -> "cinema"
            else -> null
        } ?: return
        Thread({
            try {
                val extras = Bundle().apply {
                    putString("mode_id", hyperId)
                    putBoolean("active", running)
                    putLong("issued_at", System.currentTimeMillis())
                }
                // 优先调用 HyperModes 4.x 原生 Watch 模式后台控制 Provider
                val uri = Uri.parse("content://io.github.ericfl1998.hypermodes.provider.watch-modes")
                val res = try {
                    ctx.contentResolver.call(uri, "set_mode", hyperId, extras)
                } catch (_: Throwable) { null }
                if (res == null) {
                    // 兜底调用 Settings Provider 钩子
                    try {
                        ctx.contentResolver.call(
                            Uri.parse("content://settings"),
                            "io.github.ericfl1998.hypermodes.WATCH_SET_MODE",
                            hyperId,
                            extras
                        )
                    } catch (_: Throwable) {}
                }
                XposedBridge.log("$TAG forwarded watch mode $modeId ($hyperId) active=$running to HyperModes")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG applyModeFromWatch failed: $t")
            }
        }, "GWContact-HyperMode").start()
    }

    private fun applyPhoneDnd(enabled: Boolean) {
        Thread {
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "cmd notification set_dnd ${if (enabled) "on" else "off"}")).waitFor()
            } catch (_: Throwable) {}
        }.start()
    }

    // ==================== 5. 录音互联（移植自 WatchSync RecordingBridge） ====================
    private fun hookRecordingBridge(cl: ClassLoader) {
        try {
            val scannerCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.voicerecorder.helper.VoiceRecorderScanner", cl
            ) ?: return
            XposedBridge.hookAllMethods(scannerCls, "onScanCompleted", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val path = param.args.firstOrNull() as? String ?: return
                    val ctx = pluginCtxRef?.get() ?: return
                    Thread({
                        try {
                            val src = java.io.File(path)
                            if (!src.isFile || src.length() <= 0) return@Thread
                            val miuiDir = java.io.File(
                                android.os.Environment.getExternalStorageDirectory(),
                                "MIUI/sound_recorder"
                            )
                            if (!miuiDir.exists()) miuiDir.mkdirs()
                            val dst = java.io.File(miuiDir, src.name)
                            if (!dst.exists() || dst.length() != src.length()) {
                                src.copyTo(dst, overwrite = true)
                                android.media.MediaScannerConnection.scanFile(
                                    ctx, arrayOf(dst.absolutePath), null, null
                                )
                                XposedBridge.log("$TAG synced watch recording -> ${dst.absolutePath}")
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log("$TAG recording sync failed: $t")
                        }
                    }, "GWContact-RecSync").start()
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookRecordingBridge failed: $t")
        }
    }
}
