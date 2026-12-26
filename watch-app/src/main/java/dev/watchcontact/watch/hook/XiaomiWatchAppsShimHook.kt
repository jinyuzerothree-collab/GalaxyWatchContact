package dev.watchcontact.watch.hook

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 小米手表 5 原厂三件套（查找设备 / 融合控制中心 / 设备联动 / 米家）在三星 Galaxy Watch 7 上的兼容 Shim：
 * 1. 兜底拦截 com.xiaomi.continuity.networking.NetworkingManager 与 SeekerLyraManager 因缺少小米系统 Lyra 服务
 *    导致的 NullPointerException / SecurityException / RemoteException 闪退；
 * 2. 阻止融合控制中心因检测不到小米专属蓝牙服务而强制跳转 BtDisconnectActivity 断连拦截页。
 */
object XiaomiWatchAppsShimHook {

    private const val TAG = "GWContact/MiWatchShim"

    val TARGET_PACKAGES = setOf(
        "com.xiaomi.miwear.finddevices",
        "com.xiaomi.miwear.fusion.center",
        "com.xiaomi.smarthome.watch",
        "com.xiaomi.mi_connect_service"
    )

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return
        val cl = lpparam.classLoader
        if (lpparam.packageName == "com.xiaomi.mi_connect_service") {
            patchMiConnectBackgroundThread(cl)
            XposedBridge.log("$TAG armed in com.xiaomi.mi_connect_service")
            return
        }
        enforceOpaqueBlackWindow()
        guardNetworkingManager(cl, lpparam.packageName)
        if (lpparam.packageName == "com.xiaomi.miwear.finddevices") {
            guardSeekerLyra(cl)
            bypassFindDevicesPasswordGate()
        }
        if (lpparam.packageName == "com.xiaomi.miwear.fusion.center") {
            guardFusionCenterDisconnect(cl)
            hookFusionCenterLiveDevices(cl)
        }
        XposedBridge.log("$TAG armed in ${lpparam.packageName}")
    }

    /**
     * 修复手表端用户版 com.xiaomi.mi_connect_service 在 Android 16 (API 36) 上的两处兼容问题：
     * 1. BackgroundThread.ensureThreadLocked() 调用缺失的 android.os.HandlerExecutor(Handler) -> 仅初始化 sInstance/sHandler 并 Hook getExecutor()；
     * 2. ContinuityServiceManagerService.onCreate() 调用 Service.startForeground 缺少 FOREGROUND_SERVICE 权限 -> 兜底吞掉 SecurityException。
     */
    private fun patchMiConnectBackgroundThread(cl: ClassLoader) {
        // 0. 将 startForegroundService 重定向为普通 startService（同时覆盖 ContextWrapper 与 ContextImpl），根治 30s FGS 超时崩溃
        val redirectFgs = object : XC_MethodReplacement() {
            override fun replaceHookedMethod(param: MethodHookParam): Any? {
                val ctx = param.thisObject as? android.content.Context ?: return null
                val intent = param.args.firstOrNull() as? android.content.Intent ?: return null
                return try {
                    ctx.startService(intent)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG redirected startForegroundService->startService err: $t")
                    null
                }
            }
        }
        try { XposedBridge.hookAllMethods(android.content.ContextWrapper::class.java, "startForegroundService", redirectFgs) } catch (_: Throwable) {}
        try {
            val ctxImpl = XposedHelpers.findClassIfExists("android.app.ContextImpl", cl)
            if (ctxImpl != null) XposedBridge.hookAllMethods(ctxImpl, "startForegroundService", redirectFgs)
        } catch (_: Throwable) {}

        // 1. 兜底 startForeground 权限异常
        try {
            XposedBridge.hookAllMethods(android.app.Service::class.java, "startForeground", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable is SecurityException) {
                        XposedBridge.log("$TAG swallowed mi_connect_service startForeground SecurityException")
                        param.throwable = null
                    }
                }
            })
        } catch (_: Throwable) {}

        // 2. 修复 BackgroundThread (避免给 android.os.HandlerExecutor 字段赋普通 Executor 导致 IllegalArgumentException)
        val bgCls = XposedHelpers.findClassIfExists("com.xiaomi.continuity.util.BackgroundThread", cl) ?: return
        var cachedExec: java.util.concurrent.Executor? = null
        try {
            XposedBridge.hookAllMethods(bgCls, "ensureThreadLocked", object : XC_MethodReplacement() {
                override fun replaceHookedMethod(param: MethodHookParam): Any? {
                    try {
                        val existing = XposedHelpers.getStaticObjectField(bgCls, "sInstance")
                        if (existing != null) return null
                    } catch (_: Throwable) {}
                    try {
                        val ctor = bgCls.getDeclaredConstructor()
                        ctor.isAccessible = true
                        val inst = ctor.newInstance() as android.os.HandlerThread
                        inst.start()
                        val handler = android.os.Handler(inst.looper)
                        cachedExec = java.util.concurrent.Executor { r -> handler.post(r) }
                        for (f in bgCls.declaredFields) {
                            if (!java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                            f.isAccessible = true
                            when {
                                bgCls.isAssignableFrom(f.type) || android.os.HandlerThread::class.java.isAssignableFrom(f.type) -> f.set(null, inst)
                                android.os.Handler::class.java.isAssignableFrom(f.type) -> f.set(null, handler)
                            }
                        }
                        XposedBridge.log("$TAG patched BackgroundThread.ensureThreadLocked cleanly on API 36!")
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG patchMiConnectBackgroundThread failed: $t")
                    }
                    return null
                }
            })
            XposedBridge.hookAllMethods(bgCls, "getExecutor", object : XC_MethodReplacement() {
                override fun replaceHookedMethod(param: MethodHookParam): Any? {
                    if (cachedExec == null) {
                        try { XposedHelpers.callStaticMethod(bgCls, "ensureThreadLocked") } catch (_: Throwable) {}
                    }
                    return cachedExec ?: java.util.concurrent.Executors.newSingleThreadExecutor()
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook BackgroundThread failed: $t")
        }
    }

    /** 强制小米手表 5 原厂页面使用纯黑不透明 OLED 背景（convertFromTranslucent + window + decorView + contentView），彻底消除透出应用抽屉 */
    private fun enforceOpaqueBlackWindow() {
        val applyBlack = { act: android.app.Activity ->
            try {
                try { XposedHelpers.callMethod(act, "convertFromTranslucent") } catch (_: Throwable) {}
                act.window?.setFormat(android.graphics.PixelFormat.OPAQUE)
                act.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
                act.window?.decorView?.setBackgroundColor(android.graphics.Color.BLACK)
                val content = act.findViewById<android.view.View>(android.R.id.content)
                content?.setBackgroundColor(android.graphics.Color.BLACK)
                if (content is android.view.ViewGroup) {
                    for (i in 0 until content.childCount) {
                        content.getChildAt(i)?.setBackgroundColor(android.graphics.Color.BLACK)
                    }
                }
            } catch (_: Throwable) {}
        }
        try {
            XposedBridge.hookAllMethods(android.app.Activity::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? android.app.Activity ?: return
                    applyBlack(act)
                    act.window?.decorView?.post { applyBlack(act) }
                }
            })
            XposedBridge.hookAllMethods(android.app.Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? android.app.Activity ?: return
                    applyBlack(act)
                }
            })
        } catch (_: Throwable) {}
    }

    /** 绕过小米查找设备强制要求手表设置锁屏密码的门控（KeyguardManager.isDeviceSecure） */
    private fun bypassFindDevicesPasswordGate() {
        try {
            val kgCls = android.app.KeyguardManager::class.java
            XposedBridge.hookAllMethods(kgCls, "isDeviceSecure", XC_MethodReplacement.returnConstant(true))
            XposedBridge.hookAllMethods(kgCls, "isKeyguardSecure", XC_MethodReplacement.returnConstant(true))
            XposedBridge.log("$TAG bypassed FindDevices KeyguardManager password gate")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG bypassFindDevicesPasswordGate failed: $t")
        }
    }

    /**
     * 融合控制中心增强：
     * 1. 若携带 open_linkage=true，同进程免 Root 直接跳转原厂 DeviceLinkageActivity（设备联动）；
     * 2. 自动把 Galaxy Watch Contact 同步的真实小米 15 / 小米平板 / 小米耳机注入 FusionCenterDeviceListActivity 的列表适配器 N.d，
     *    并隐藏“无可控设备”空占位，显示真实设备网格。
     */
    private fun hookFusionCenterLiveDevices(cl: ClassLoader) {
        val listActCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.miwear.fusion.center.ui.FusionCenterDeviceListActivity", cl
        ) ?: return

        val tryForwardLinkage = { act: android.app.Activity, intent: android.content.Intent? ->
            if (intent?.getBooleanExtra("open_linkage", false) == true) {
                intent.removeExtra("open_linkage")
                try {
                    val linkCls = XposedHelpers.findClass(
                        "com.xiaomi.miwear.fusion.center.ui.car.DeviceLinkageActivity", cl
                    )
                    act.startActivity(android.content.Intent(act, linkCls))
                    act.finish()
                    XposedBridge.log("$TAG forwarded to DeviceLinkageActivity in-process")
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG forward DeviceLinkageActivity failed: $t")
                }
            }
        }

        try {
            XposedBridge.hookAllMethods(listActCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? android.app.Activity ?: return
                    tryForwardLinkage(act, act.intent)
                }
            })
            XposedBridge.hookAllMethods(listActCls, "onNewIntent", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? android.app.Activity ?: return
                    val intent = param.args.firstOrNull() as? android.content.Intent
                    tryForwardLinkage(act, intent)
                }
            })

            XposedBridge.hookAllMethods(listActCls, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? android.app.Activity ?: return
                    val decor = act.window?.decorView ?: return
                    // 多次保底注入，防止 mi_connect_service 晚到空回调把设备列表清空并重新弹出空占位
                    decor.postDelayed({ injectRealDevicesIntoAdapter(act, cl) }, 350L)
                    decor.postDelayed({ injectRealDevicesIntoAdapter(act, cl) }, 1500L)
                    decor.postDelayed({ injectRealDevicesIntoAdapter(act, cl) }, 3500L)
                }
            })

            // 接管原厂列表项点击 + 拦截空列表覆盖
            val adapterCls = XposedHelpers.findClassIfExists("n1.b", cl)
            if (adapterCls != null) {
                val bindClickRecursively = fun(v: android.view.View, listener: android.view.View.OnClickListener) {
                    fun apply(node: android.view.View) {
                        node.isClickable = true
                        node.setOnClickListener(listener)
                        if (node is android.view.ViewGroup) {
                            for (i in 0 until node.childCount) {
                                apply(node.getChildAt(i))
                            }
                        }
                    }
                    apply(v)
                }
                XposedBridge.hookAllMethods(adapterCls, "e", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val holder = param.args.getOrNull(0) ?: return
                        val pos = param.args.getOrNull(1) as? Int ?: return
                        val adapter = param.thisObject ?: return
                        val list = try {
                            @Suppress("UNCHECKED_CAST")
                            XposedHelpers.getObjectField(adapter, "d") as? List<Any>
                        } catch (_: Throwable) { null } ?: return
                        val dev = list.getOrNull(pos) ?: return
                        val devId = try { XposedHelpers.getObjectField(dev, "id") as? String } catch (_: Throwable) { null } ?: return
                        val itemView = try { XposedHelpers.getObjectField(holder, "a") as? android.view.View } catch (_: Throwable) { null }
                            ?: try { XposedHelpers.getObjectField(holder, "itemView") as? android.view.View } catch (_: Throwable) { null }
                            ?: return
                        val listener = android.view.View.OnClickListener { v ->
                            try {
                                val open = android.content.Intent().apply {
                                    setClassName(HookContracts.WATCH_APP_PKG, "dev.watchcontact.watch.ui.ContactActivity")
                                    putExtra("open_device_id", devId)
                                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                }
                                v.context.startActivity(open)
                            } catch (t: Throwable) {
                                XposedBridge.log("$TAG launch device control failed: $t")
                            }
                        }
                        bindClickRecursively(itemView, listener)
                        itemView.post { bindClickRecursively(itemView, listener) }
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookFusionCenterLiveDevices failed: $t")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectRealDevicesIntoAdapter(act: android.app.Activity, cl: ClassLoader) {
        try {
            val adapter = XposedHelpers.getObjectField(act, "N") ?: return
            val list = XposedHelpers.getObjectField(adapter, "d") as? java.util.ArrayList<Any> ?: return
            if (list.isNotEmpty()) return

            // 从 ContactStateProvider 读取真实手机、平板、电脑、耳机与周边生态设备
            val snap = try {
                act.contentResolver.call(
                    android.net.Uri.parse("content://dev.watchcontact.watch.state"),
                    HookContracts.METHOD_GET_SNAPSHOT,
                    null,
                    null
                )
            } catch (_: Throwable) { null }

            val addedIds = HashSet<String>()
            val fusionJson = snap?.getString("fusion_devices_json").orEmpty()
            if (fusionJson.startsWith("[")) {
                try {
                    val arr = org.json.JSONArray(fusionJson)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id", "")
                        val name = o.optString("name", "")
                        if (id.isBlank() || name.isBlank()) continue
                        val type = o.optString("type", "iot").lowercase()
                        val online = o.optBoolean("online", true)
                        val stateInt = if (online) 1 else 0
                        val bean: Any? = when (type) {
                            "phone" -> try {
                                XposedHelpers.newInstance(
                                    XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.PhoneDevice", cl),
                                    id, name, "24129PN74C", stateInt, 0
                                )
                            } catch (_: Throwable) { null }
                            "pad" -> try {
                                XposedHelpers.newInstance(
                                    XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.PadDevice", cl),
                                    id, name, "25091RP04C", stateInt, 0
                                )
                            } catch (_: Throwable) { null }
                            "pc" -> try {
                                XposedHelpers.newInstance(
                                    XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.PcDevice", cl),
                                    id, name, "xiaomi.pc", stateInt, 0
                                )
                            } catch (_: Throwable) { null }
                            "tv" -> try {
                                XposedHelpers.newInstance(
                                    XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.TVDevice", cl),
                                    id, name, "xiaomi.tv", stateInt, 0
                                )
                            } catch (_: Throwable) { null }
                            else -> null
                        }
                        if (bean != null && addedIds.add(id)) {
                            list.add(bean)
                        }
                    }
                } catch (_: Throwable) {}
            }

            // 兜底确保小米 15（手机）、小米平板、电脑、已连耳机始终可见
            val phoneName = snap?.getString(HookContracts.EXTRA_PHONE_NAME)?.takeIf { it.isNotBlank() } ?: "Xiaomi 15"
            val phoneLinked = snap?.getBoolean(HookContracts.EXTRA_PHONE_LINKED, true) ?: true
            if (addedIds.none { it == "__xiaomi_phone__" }) {
                try {
                    val phoneCls = XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.PhoneDevice", cl)
                    list.add(XposedHelpers.newInstance(phoneCls, "__xiaomi_phone__", phoneName, "24129PN74C", if (phoneLinked) 1 else 0, 0))
                    addedIds.add("__xiaomi_phone__")
                } catch (_: Throwable) {}
            }
            if (list.none { it.javaClass.simpleName == "PadDevice" }) {
                try {
                    val padCls = XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.PadDevice", cl)
                    list.add(XposedHelpers.newInstance(padCls, "__xiaomi_pad__", "Xiaomi Pad", "25091RP04C", 1, 0))
                } catch (_: Throwable) {}
            }
            if (list.none { it.javaClass.simpleName == "PcDevice" }) {
                try {
                    val pcCls = XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.PcDevice", cl)
                    list.add(XposedHelpers.newInstance(pcCls, "__xiaomi_pc__", "我的电脑", "xiaomi.pc", 1, 0))
                } catch (_: Throwable) {}
            }

            val budsConnected = snap?.getBoolean(HookContracts.EXTRA_CONNECTED, false) ?: false
            val budsName = snap?.getString(HookContracts.EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: "Xiaomi Buds"
            val batL = snap?.getInt(HookContracts.EXTRA_BATTERY_L, -1) ?: -1
            val batR = snap?.getInt(HookContracts.EXTRA_BATTERY_R, -1) ?: -1
            val batC = snap?.getInt(HookContracts.EXTRA_BATTERY_C, -1) ?: -1
            if (budsConnected) {
                try {
                    val hsCls = XposedHelpers.findClass("com.xiaomi.miwear.fusion.center.bean.HeadsetDevice", cl)
                    list.add(
                        XposedHelpers.newInstance(
                            hsCls,
                            "__xiaomi_buds__",
                            budsName,
                            "xiaomi.buds",
                            1,
                            50,
                            1,
                            1,
                            intArrayOf(batL.coerceAtLeast(0), batR.coerceAtLeast(0), batC.coerceAtLeast(0)),
                            0
                        )
                    )
                } catch (_: Throwable) {}
            }

            if (list.isNotEmpty()) {
                // 通知 RecyclerView.Adapter 刷新（兼容 R8 混淆后的 notifyDataSetChanged）
                try {
                    XposedHelpers.callMethod(adapter, "notifyDataSetChanged")
                } catch (_: Throwable) {
                    try {
                        val obs = XposedHelpers.getObjectField(adapter, "a")
                        if (obs != null) {
                            for (m in obs.javaClass.declaredMethods) {
                                if (m.parameterCount == 0 && m.returnType == Void.TYPE) {
                                    m.isAccessible = true
                                    try { m.invoke(obs) } catch (_: Throwable) {}
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                }
                // 隐藏“无可控设备”空状态占位并显示 RecyclerView
                val root = act.window?.decorView
                if (root != null) {
                    revealDeviceGridAndHideEmpty(root)
                }
                XposedBridge.log("$TAG injected ${list.size} live Xiaomi devices into MiWearFusionCenter!")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG injectRealDevicesIntoAdapter failed: $t")
        }
    }

    private fun revealDeviceGridAndHideEmpty(view: android.view.View) {
        if (view is android.widget.TextView && view.text?.toString()?.contains("无可控设备") == true) {
            view.visibility = android.view.View.GONE
            // 隐藏整个空状态容器（包含三个白色悬浮圆点动画与提示文字，避免和设备卡片图标重叠）
            var parent = view.parent as? android.view.ViewGroup
            while (parent != null) {
                var containsRecycler = false
                for (i in 0 until parent.childCount) {
                    val c = parent.getChildAt(i)
                    if (c.javaClass.name.contains("RecyclerView", ignoreCase = true)) {
                        containsRecycler = true
                        break
                    }
                }
                if (containsRecycler) {
                    // 把同一层级下非 RecyclerView 且非标题栏的空占位兄弟（圆点动画/空图/空文字）全部隐藏
                    for (i in 0 until parent.childCount) {
                        val sibling = parent.getChildAt(i)
                        val cls = sibling.javaClass.name
                        if (cls.contains("RecyclerView", ignoreCase = true)) continue
                        if (sibling == view || sibling.findViewById<android.view.View>(view.id) != null ||
                            cls.contains("Lottie", ignoreCase = true) ||
                            (sibling is android.widget.ImageView && sibling.height > 80)
                        ) {
                            sibling.visibility = android.view.View.GONE
                        }
                    }
                    break
                } else {
                    parent.visibility = android.view.View.GONE
                    parent = parent.parent as? android.view.ViewGroup
                }
            }
            return
        }
        if (view.javaClass.name.contains("RecyclerView", ignoreCase = true)) {
            view.visibility = android.view.View.VISIBLE
            view.bringToFront()
            view.requestLayout()
            view.invalidate()
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                revealDeviceGridAndHideEmpty(view.getChildAt(i))
            }
        }
    }

    private fun guardNetworkingManager(cl: ClassLoader, pkg: String) {
        val nmCls = XposedHelpers.findClassIfExists("com.xiaomi.continuity.networking.NetworkingManager", cl) ?: return
        val safeWrap = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val err = param.throwable ?: return
                XposedBridge.log("$TAG [$pkg] swallowed NetworkingManager.${param.method.name} err: ${err.javaClass.simpleName}: ${err.message}")
                param.throwable = null
                val rt = (param.method as? java.lang.reflect.Method)?.returnType
                param.result = when (rt) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    java.util.List::class.java -> emptyList<Any>()
                    java.lang.String::class.java -> ""
                    else -> null
                }
            }
        }
        try {
            for (m in nmCls.declaredMethods) {
                if (java.lang.reflect.Modifier.isAbstract(m.modifiers)) continue
                try {
                    XposedBridge.hookMethod(m, safeWrap)
                } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG guardNetworkingManager failed: $t")
        }
    }

    private fun guardSeekerLyra(cl: ClassLoader) {
        val safeWrap = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val err = param.throwable ?: return
                XposedBridge.log("$TAG swallowed ${param.method.declaringClass.simpleName}.${param.method.name} err: ${err.javaClass.simpleName}")
                param.throwable = null
                val rt = (param.method as? java.lang.reflect.Method)?.returnType
                param.result = when (rt) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.String::class.java -> ""
                    else -> null
                }
            }
        }
        val targets = listOf(
            "com.xiaomi.finddevice.coreserver.business.lyra.SeekerLyraManager",
            "com.xiaomi.finddevice.coreserver.business.lyra.WatchSeekerBusiness",
            "com.xiaomi.finddevice.coreserver.business.lyra.WatchClient"
        )
        for (clsName in targets) {
            val c = XposedHelpers.findClassIfExists(clsName, cl) ?: continue
            try {
                for (m in c.declaredMethods) {
                    if (java.lang.reflect.Modifier.isAbstract(m.modifiers)) continue
                    try {
                        XposedBridge.hookMethod(m, safeWrap)
                    } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG guard $clsName failed: $t")
            }
        }
    }

    private fun guardFusionCenterDisconnect(cl: ClassLoader) {
        // 0. 屏蔽融合控制中心调用缺失的小米系统统计类 miwear.usagestats.UsageStatsManager 引发的 NoClassDefFoundError
        for (pair in listOf("A0.h" to "b0", "H1.b" to "invokeSuspend")) {
            val c = XposedHelpers.findClassIfExists(pair.first, cl) ?: continue
            try {
                XposedBridge.hookAllMethods(c, pair.second, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (pair.first == "A0.h") {
                            param.result = null
                        }
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable is NoClassDefFoundError || param.throwable is ClassNotFoundException) {
                            XposedBridge.log("$TAG swallowed ${pair.first}.${pair.second}: ${param.throwable}")
                            param.throwable = null
                            param.result = null
                        }
                    }
                })
            } catch (_: Throwable) {}
        }

        // 1. 阻止 BtDisconnectActivity 盖住融合控制中心主界面
        val btDisc = XposedHelpers.findClassIfExists(
            "com.xiaomi.miwear.fusion.center.ui.BtDisconnectActivity", cl
        )
        if (btDisc != null) {
            try {
                XposedBridge.hookAllMethods(btDisc, "onCreate", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? android.app.Activity ?: return
                        XposedBridge.log("$TAG finishing BtDisconnectActivity so FusionCenter stays usable")
                        act.finish()
                    }
                })
            } catch (_: Throwable) {}
        }
        // 兜底 FusionCenterService 启动异常
        val svcCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.miwear.fusion.center.service.FusionCenterService", cl
        )
        if (svcCls != null) {
            try {
                XposedBridge.hookAllMethods(svcCls, "onCreate", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) {
                            XposedBridge.log("$TAG swallowed FusionCenterService.onCreate: ${param.throwable}")
                            param.throwable = null
                        }
                    }
                })
            } catch (_: Throwable) {}
        }
    }
}
