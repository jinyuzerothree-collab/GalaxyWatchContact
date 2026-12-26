package dev.watchcontact.phone.hook

import android.app.AndroidAppHelper
import android.net.Uri
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * HyperOS 4 控制中心第一屏「个人设备小横条」（miui.systemui.plugin）手表注入 + 置顶 Hook：
 * - 第一屏小横条由 DeviceCenterController + DeviceSortsProxy.doSort/sortDevice(ArrayList<DeviceInfo>) 排序并展示前 3 台设备；
 * - 实测 com.milink.service:provider 默认只下发 nearby(Windows/Pad) 与 mijia(体重秤)，不会把 :ui 的 SPORTS_HEALTH 手表下发给第一屏；
 * - 本 Hook 在 com.android.systemui 加载 miui.systemui.plugin 插件后挂钩 DeviceSortsProxy.doSort & sortDevice：
 *   1) 若列表中已有 Galaxy Watch 7，直接置顶到第 0 位；
 *   2) 若列表中没有手表且 PhoneStateProvider/XSharedPreferences 显示手表在线，直接合成原生
 *      com.miui.circulate.device.api.DeviceInfo(deviceType="watch", category="health") 注入第 0 位，
 *      让第一屏个人设备小横条稳定露出 Galaxy Watch 7！
 */
object DeviceCenterBarHook {

    private const val TAG = "GWContact/DeviceBarHook"
    private const val SORTS_PROXY_CLS = "miui.systemui.devicecenter.devices.DeviceSortsProxy"
    private const val WRAPPER_CLS = "miui.systemui.devicecenter.devices.DeviceInfoWrapper"
    private const val DEVICE_INFO_CLS = "com.miui.circulate.device.api.DeviceInfo"
    private const val ICON_CLS = "com.miui.circulate.device.api.Icon"
    private const val BATTERY_INFO_CLS = "com.miui.circulate.device.api.BatteryInfo"
    private const val WATCH_DID = "gw7_galaxy_watch"
    private const val ICON_TYPE_RES = 1
    private const val ICON_TYPE_URI = 3
    @Volatile private var hooked = false
    @Volatile private var lastLoggedSummary = ""
    @Volatile private var cachedOnline = false
    @Volatile private var cachedName = "Galaxy Watch7"
    @Volatile private var cachedMac = "3C:31:8A:2C:A7:EB"
    @Volatile private var cachedBattery = -1
    @Volatile private var lastStateFetchAt = 0L
    @Volatile private var pluginWatchResId = 0

    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(PhoneHookContracts.PHONE_APP_PKG, "gw_phone_watch_state").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        tryHookInLoader(lpparam.classLoader)
        // miui.systemui.plugin 由 SystemUI 动态加载到独立 PluginClassLoader，拦截 LoadedApk.getClassLoader 捕获之
        try {
            val loadedApkCls = XposedHelpers.findClass("android.app.LoadedApk", lpparam.classLoader)
            XposedBridge.hookAllMethods(loadedApkCls, "getClassLoader", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (hooked) return
                    val cl = param.result as? ClassLoader ?: return
                    tryHookInLoader(cl)
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook LoadedApk.getClassLoader err: $t")
        }
        try {
            XposedBridge.hookAllConstructors(dalvik.system.PathClassLoader::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (hooked) return
                    val path = param.args.firstOrNull() as? String ?: return
                    if (!path.contains("miui.systemui.plugin")) return
                    val cl = param.thisObject as? ClassLoader ?: return
                    tryHookInLoader(cl)
                }
            })
        } catch (_: Throwable) {}
    }

    @Synchronized
    private fun tryHookInLoader(cl: ClassLoader) {
        if (hooked) return
        val sortsCls = XposedHelpers.findClassIfExists(SORTS_PROXY_CLS, cl) ?: return
        hooked = true
        try {
            val sortHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    @Suppress("UNCHECKED_CAST")
                    val list = param.args.firstOrNull() as? java.util.ArrayList<Any> ?: return

                    val summary = StringBuilder()
                    var watchIdx = -1
                    for (i in 0 until list.size) {
                        val item = list[i]
                        // DeviceSortsProxy.doSort/sortDevice 的元素直接就是 com.miui.circulate.device.api.DeviceInfo
                        val info = if (item.javaClass.name.endsWith("DeviceInfoWrapper")) {
                            try { XposedHelpers.getObjectField(item, "deviceInfo") } catch (_: Throwable) { item }
                        } else {
                            item
                        }
                        val id = getStr(info, "id", "getId")
                        val type = getStr(info, "deviceType", "getDeviceType", "type")
                        val title = getStr(info, "title", "getTitle", "name")
                        val cat = getStr(info, "category", "getCategory")
                        if (i > 0) summary.append(", ")
                        summary.append("$i:$type/$title($id,cat=$cat)")
                        if (watchIdx < 0 && (
                            id.equals(WATCH_DID, true) ||
                                type.equals("watch", true) ||
                                type.equals("third_watch", true) ||
                                title.contains("Galaxy Watch", true)
                            )
                        ) {
                            watchIdx = i
                        }
                    }

                    refreshWatchState()
                    if (watchIdx < 0 && cachedOnline) {
                        val synthetic = buildSyntheticBarDeviceInfo(cl)
                        if (synthetic != null) {
                            list.add(0, synthetic)
                            watchIdx = 0
                            XposedBridge.log("$TAG injected synthetic Galaxy Watch into first-screen bar #0: $cachedName ($cachedBattery%)")
                        }
                    } else if (watchIdx > 0) {
                        val w = list.removeAt(watchIdx)
                        list.add(0, w)
                        XposedBridge.log("$TAG promoted Galaxy Watch from #$watchIdx -> #0 in Control Center bar!")
                    }

                    val s = summary.toString()
                    if (s != lastLoggedSummary) {
                        lastLoggedSummary = s
                        XposedBridge.log("$TAG first-screen bar list (size=${list.size}, watchIdx=$watchIdx, online=$cachedOnline): [$s]")
                    }
                }
            }
            XposedBridge.hookAllMethods(sortsCls, "doSort", sortHook)

            // 挂钩 DeviceInfoWrapper 构造器：为 gw7_galaxy_watch 填入裁剪放大后的小米原生 3D 圆形手表图标（circulate_device_watch）；
            // 不再拦截 performClicked，让系统原生点击直接弹出手表控制卡片子页面（配合 MiLinkWatchHook.fromDeviceInfo 显示在线手表+查找按钮）！
            val wrapperCls = XposedHelpers.findClassIfExists(WRAPPER_CLS, cl)
            if (wrapperCls != null) {
                XposedBridge.hookAllConstructors(wrapperCls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val wrapper = param.thisObject ?: return
                        val info = try { XposedHelpers.getObjectField(wrapper, "deviceInfo") } catch (_: Throwable) { null } ?: return
                        val id = getStr(info, "id", "getId")
                        if (!id.equals(WATCH_DID, true)) return
                        applyWatchIconToWrapper(wrapper)
                    }
                })
            }
            XposedBridge.log("$TAG DeviceSortsProxy.doSort & DeviceInfoWrapper hooked in miui.systemui.plugin!")
        } catch (t: Throwable) {
            hooked = false
            XposedBridge.log("$TAG hook DeviceSortsProxy.doSort err: $t")
        }
    }

    private fun resolvePluginWatchResId(): Int {
        if (pluginWatchResId != 0) return pluginWatchResId
        try {
            val app = AndroidAppHelper.currentApplication() ?: return 0
            val pluginCtx = app.createPackageContext("miui.systemui.plugin", 0)
            val id = pluginCtx.resources.getIdentifier("ic_miplay_watch", "drawable", "miui.systemui.plugin")
            if (id != 0) pluginWatchResId = id
        } catch (_: Throwable) {}
        return pluginWatchResId
    }

    private fun openFusionCenterForWatch(): Boolean {
        return try {
            val app = AndroidAppHelper.currentApplication() ?: return false
            // 先收起控制中心面板，否则 CirculateWorldActivity 会开在控制中心背后看不到！
            try {
                val sbm = app.getSystemService("statusbar")
                if (sbm != null) {
                    XposedHelpers.callMethod(sbm, "collapsePanels")
                }
            } catch (_: Throwable) {}
            val intent = android.content.Intent().apply {
                setClassName("com.milink.service", "com.miui.circulate.world.CirculateWorldActivity")
                addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
            }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    app.startActivity(intent)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG startActivity CirculateWorldActivity err: $t")
                }
            }, 120L)
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG openFusionCenterForWatch err: $t")
            false
        }
    }

    @Volatile private var milinkWatchResId = 0
    @Volatile private var milinkWatchScanned = false

    private fun resolveMilinkRoundWatchResId(app: android.app.Application): Int {
        if (milinkWatchScanned) return milinkWatchResId
        milinkWatchScanned = true
        try {
            val mlCtx = app.createPackageContext(
                "com.milink.service",
                android.content.Context.CONTEXT_INCLUDE_CODE or android.content.Context.CONTEXT_IGNORE_SECURITY
            )
            val rCls = Class.forName("com.miui.circulate.world.R\$drawable", false, mlCtx.classLoader)
            val watchFields = mutableListOf<Pair<String, Int>>()
            for (f in rCls.declaredFields) {
                val name = f.name
                val lower = name.lowercase()
                if (lower.contains("watch")) {
                    val id = try { f.getInt(null) } catch (_: Throwable) { 0 }
                    if (id != 0) watchFields.add(name to id)
                }
            }
            XposedBridge.log("$TAG com.milink.service R\$drawable watch candidates (${watchFields.size}): ${watchFields.take(25).joinToString { it.first }}")
            // 优先匹配圆形手表图标（排除 square/band/find/ring/vibrate/bg/anim）
            val preferred = watchFields.firstOrNull { (n, _) ->
                val l = n.lowercase()
                (l.contains("circle") || l.contains("round")) &&
                    !l.contains("find") && !l.contains("ring") && !l.contains("bg")
            } ?: watchFields.firstOrNull { (n, _) ->
                val l = n.lowercase()
                !l.contains("square") && !l.contains("band") && !l.contains("find") &&
                    !l.contains("ring") && !l.contains("vibrate") && !l.contains("bg") &&
                    !l.contains("more") && !l.contains("btn") && !l.contains("apple")
            } ?: watchFields.firstOrNull()
            if (preferred != null) {
                milinkWatchResId = preferred.second
                XposedBridge.log("$TAG selected com.milink.service round watch drawable: ${preferred.first} (0x${Integer.toHexString(preferred.second)})")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG resolveMilinkRoundWatchResId err: $t")
        }
        return milinkWatchResId
    }

    @Volatile private var cachedCroppedWatchBmp: android.graphics.Bitmap? = null

    private fun cropAndScaleWatchDrawable(drawable: android.graphics.drawable.Drawable): android.graphics.Bitmap? {
        cachedCroppedWatchBmp?.let { if (!it.isRecycled) return it }
        return try {
            val w = drawable.intrinsicWidth.coerceAtLeast(128)
            val h = drawable.intrinsicHeight.coerceAtLeast(128)
            val src = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(src)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(c)
            // 扫描非透明像素边界，裁掉小米原图四周过大的透明留白，让第一屏圆形手表视觉大小与平板/电脑一致
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val alpha = (pixels[row + x] ushr 24) and 0xFF
                    if (alpha > 16) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (maxX <= minX || maxY <= minY) return src
            val cw = maxX - minX + 1
            val ch = maxY - minY + 1
            val side = maxOf(cw, ch)
            val pad = (side * 0.06f).toInt()
            val outSize = side + pad * 2
            val out = android.graphics.Bitmap.createBitmap(outSize, outSize, android.graphics.Bitmap.Config.ARGB_8888)
            val oc = android.graphics.Canvas(out)
            val dstLeft = (outSize - cw) / 2
            val dstTop = (outSize - ch) / 2
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                // 轻微提升饱和度与对比度，避免半透明控制中心小横条上圆形手表颜色偏淡
                val cm = android.graphics.ColorMatrix().apply { setSaturation(1.35f) }
                val contrast = android.graphics.ColorMatrix(
                    floatArrayOf(
                        1.12f, 0f, 0f, 0f, -12f,
                        0f, 1.12f, 0f, 0f, -12f,
                        0f, 0f, 1.12f, 0f, -12f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                cm.postConcat(contrast)
                colorFilter = android.graphics.ColorMatrixColorFilter(cm)
            }
            oc.drawBitmap(
                src,
                android.graphics.Rect(minX, minY, maxX + 1, maxY + 1),
                android.graphics.Rect(dstLeft, dstTop, dstLeft + cw, dstTop + ch),
                paint
            )
            src.recycle()
            cachedCroppedWatchBmp = out
            out
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyWatchIconToWrapper(wrapper: Any) {
        try {
            val app = AndroidAppHelper.currentApplication() ?: return
            // 优先直接加载 com.milink.service 融合中心同款 3D 圆形手表图标，并裁掉多余透明留白放大
            val mlResId = resolveMilinkRoundWatchResId(app)
            if (mlResId != 0) {
                try {
                    val mlCtx = app.createPackageContext("com.milink.service", 0)
                    val d = mlCtx.getDrawable(mlResId)
                    if (d != null) {
                        val bmp = cropAndScaleWatchDrawable(d)
                        if (bmp != null) {
                            setFieldSafe(wrapper, "drawable", android.graphics.drawable.BitmapDrawable(app.resources, bmp))
                            setFieldSafe(wrapper, "icon", android.graphics.drawable.Icon.createWithBitmap(bmp))
                            return
                        }
                        setFieldSafe(wrapper, "drawable", d)
                        setFieldSafe(wrapper, "icon", android.graphics.drawable.Icon.createWithResource("com.milink.service", mlResId))
                        return
                    }
                } catch (_: Throwable) {}
            }

            val pluginCtx = app.createPackageContext("miui.systemui.plugin", 0)
            val resId = resolvePluginWatchResId()
            if (resId != 0) {
                val drawable = pluginCtx.getDrawable(resId)
                if (drawable != null) setFieldSafe(wrapper, "drawable", drawable)
                setFieldSafe(wrapper, "icon", android.graphics.drawable.Icon.createWithResource("miui.systemui.plugin", resId))
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG applyWatchIconToWrapper err: $t")
        }
    }

    private fun refreshWatchState() {
        val now = System.currentTimeMillis()
        if (now - lastStateFetchAt < 2500L) return
        lastStateFetchAt = now
        try {
            val app = AndroidAppHelper.currentApplication()
            if (app != null) {
                val res = app.contentResolver.call(
                    Uri.parse(PhoneHookContracts.STATE_PROVIDER_URI),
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
            }
        } catch (_: Throwable) {}
        try {
            sharedPrefs.reload()
            val online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
            val ts = sharedPrefs.getLong("updated_at", 0L)
            cachedOnline = online && (ts == 0L || (now - ts) < 60L * 60_000L)
            val n = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "").orEmpty()
            if (n.isNotBlank()) cachedName = n
            val m = sharedPrefs.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty()
            if (m.isNotBlank()) cachedMac = m
            val b = sharedPrefs.getInt(PhoneHookContracts.EXTRA_BATTERY, -1)
            if (b in 0..100) cachedBattery = b
        } catch (_: Throwable) {}
    }

    private fun buildSyntheticBarDeviceInfo(cl: ClassLoader): Any? {
        return try {
            val devCls = XposedHelpers.findClassIfExists(DEVICE_INFO_CLS, cl) ?: return null
            val subtitle = if (cachedBattery in 0..100) "${cachedBattery}%" else "已连接"
            val batRatio = if (cachedBattery in 0..100) cachedBattery / 100.0 else -1.0
            val macStr = cachedMac.ifBlank { "3C:31:8A:2C:A7:EB" }

            // 注意：Icon(TYPE_RES, Integer) 在 writeToParcel -> Icon.flat() 会强转 Icon$Res 导致 SystemUI 崩溃黑屏！
            // 第一屏图标已由 DeviceInfoWrapper 构造器直接注入圆形手表 Drawable/Icon，DeviceInfo 本身保持 icon=null 零崩溃。
            val apiIcon: Any? = null

            // 构造 BatteryInfo(Double[])
            val batteryInfo = try {
                val batCls = XposedHelpers.findClassIfExists(BATTERY_INFO_CLS, cl)
                if (batCls != null && cachedBattery in 0..100) {
                    XposedHelpers.newInstance(batCls, arrayOf(java.lang.Double.valueOf(batRatio)))
                } else null
            } catch (_: Throwable) { null }

            // 填入与 SportsHealthClient 完全一致的 privateData JSON，确保点开卡片显示「已连接 + 圆形手表 + 查找按钮」
            val privateJson = org.json.JSONObject().apply {
                put("sport_health_state", 2)
                put("sport_health_width", 480)
                put("sport_health_height", 480)
                put("sport_health_radius", 240)
                put("sport_health_battery", batRatio)
                put("isSupportStopFind", true)
                put("mac", macStr)
                put("device_model", "SM-L300")
                put("room_name", "")
            }.toString()

            // 使用 7 参公开构造 (String, String, String, String, String, Icon, int)，再按确切字段名覆写避免参数顺序误差
            val dev = try {
                XposedHelpers.newInstance(
                    devCls,
                    WATCH_DID,
                    cachedName,
                    subtitle,
                    "watch",
                    "health",
                    apiIcon,
                    0
                )
            } catch (_: Throwable) {
                val unsafeCls = Class.forName("sun.misc.Unsafe")
                val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
                val unsafe = f.get(null)
                unsafeCls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, devCls)
            }
            val now = System.currentTimeMillis()
            setFieldSafe(dev, "id", WATCH_DID)
            setFieldSafe(dev, "title", cachedName.ifBlank { "Galaxy Watch7" })
            setFieldSafe(dev, "subtitle", subtitle)
            setFieldSafe(dev, "deviceType", "watch")
            setFieldSafe(dev, "category", "health")
            setFieldSafe(dev, "mac", macStr)
            setFieldSafe(dev, "icon", apiIcon)
            setFieldSafe(dev, "pinIcon", apiIcon)
            if (batteryInfo != null) setFieldSafe(dev, "battery", batteryInfo)
            setFieldSafe(dev, "accountId", "")
            setFieldSafe(dev, "localAccountId", "")
            setFieldSafe(dev, "ssid", "")
            setFieldSafe(dev, "privateData", privateJson)
            // state=0 表示普通待机连接态（state=2 会显示“互联屏幕”角标！）
            // pinTime 必须为 0L：MLCardViewHostService 看到 isPin()==true (pinTime>0) 且未走原生 pin 注册时会直接跳去
            // window_card_pin_device_offline_subtitle_watch（小爱音箱+设备未连接）！第一屏置顶已由 doSort 插入 #0 保证。
            try { XposedHelpers.setIntField(dev, "state", 0) } catch (_: Throwable) {}
            try { XposedHelpers.setIntField(dev, "priority", 0) } catch (_: Throwable) {}
            try { XposedHelpers.setLongField(dev, "pinTime", 0L) } catch (_: Throwable) {}
            try { XposedHelpers.setLongField(dev, "updateTime", now) } catch (_: Throwable) {}
            dev
        } catch (t: Throwable) {
            XposedBridge.log("$TAG buildSyntheticBarDeviceInfo err: $t")
            null
        }
    }

    private fun setFieldSafe(obj: Any, name: String, value: Any?) {
        try { XposedHelpers.setObjectField(obj, name, value) } catch (_: Throwable) {}
    }

    private fun getStr(obj: Any?, vararg names: String): String {
        if (obj == null) return ""
        for (n in names) {
            if (n.startsWith("get")) {
                try {
                    val v = XposedHelpers.callMethod(obj, n) as? String
                    if (!v.isNullOrBlank()) return v
                } catch (_: Throwable) {}
            } else {
                try {
                    val v = XposedHelpers.getObjectField(obj, n) as? String
                    if (!v.isNullOrBlank()) return v
                } catch (_: Throwable) {}
            }
        }
        return ""
    }
}
