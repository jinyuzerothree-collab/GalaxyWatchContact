package dev.watchcontact.phone.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * 真·小米融合设备中心 Hook（作用域：com.xiaomi.mi_connect_service）。
 *
 * 已基于 D:\build\miconnect_src 反编译实锤的核心类与字段：
 *   - com.xiaomi.continuity.miwear.core.MiwearCore
 *     - mDeviceInfoMap: Map<String, com.xiaomi.continuity.netbus.DeviceInfo>
 *     - mLyraDeviceStateListener: IDeviceStateListener (onDeviceFound / onConnectSuccess / onDisconnect / onDeviceLost)
 *     - call(taskId, did, callType, bytes, flag, callback, timeout)
 *   - com.xiaomi.continuity.netbus.DeviceInfo.Builder
 *   - com.xiaomi.continuity.netbus.DeviceGroupType.addDeviceGroupType(1, DeviceTypeV2.WATCH)
 *
 * 能力：
 * 1. 当三星手表与手机伴侣建链后，将其作为真实手表设备注入 MiwearCore -> Lyra 总线，
 *    在小米原生融合设备中心中直接显示该三星手表；
 * 2. 拦截小米融合中心发往该三星手表的 MiwearCore.call(...) 下行指令并转发给 PhoneLinkService；
 * 3. 监听 Mi Connect 中的其他在线设备列表并同步给手表端 Wear M3 融合中心页面。
 */
object MiConnectFusionHook {

    private const val TAG = "GWContact/MiFusionHook"
    private const val DEVICE_TYPE_WATCH = 19 // DeviceTypeV2.WATCH
    private const val DEFAULT_CAP_V1 = 0x3F
    private const val DEFAULT_CAP_V2 = 0x0F

    @Volatile private var miwearCoreRef: WeakReference<Any>? = null
    @Volatile private var appCtxRef: WeakReference<Context>? = null
    @Volatile private var injectedDid: String? = null
    @Volatile private var injectedName: String = "Galaxy Watch"
    @Volatile private var injectedOnline: Boolean = false
    @Volatile private var receiverRegistered = false
    private val discoveredDevices = ConcurrentHashMap<String, JSONObject>()
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(PhoneHookContracts.PHONE_APP_PKG, "gw_phone_watch_state").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        hookAppCreate(lpparam)
        hookMiwearCore(lpparam)
        hookDeviceManagerNative(lpparam)
        hookNetBusDiscovery(lpparam)
    }

    private fun hookAppCreate(lpparam: LoadPackageParam) {
        try {
            val appCls = XposedHelpers.findClass("android.app.Application", lpparam.classLoader)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appCtxRef = WeakReference(app)
                    ensureReceiver(app, lpparam.classLoader)
                    notifyHookReady(app)
                    Thread {
                        rehydrateFromProvider(app, lpparam.classLoader)
                        activeQueryAllSources(app, lpparam.classLoader)
                    }.start()
                    XposedBridge.log("$TAG Application.onCreate hooked in ${lpparam.processName}")
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookAppCreate failed: $t")
        }
    }

    /**
     * 拦截 DeviceManagerNative.nativeGetAllDeviceList / nativeGetDeviceList：
     * 1. 实时采集 Lyra NetBus 已发现的局域网/蓝牙/UWB 小米设备回传给手表；
     * 2. 当三星手表在线时，直接把三星手表对应的 DeviceInfoV2 注入返回列表，供 HyperOS 融合中心读取。
     */
    private fun hookDeviceManagerNative(lpparam: LoadPackageParam) {
        val dmCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.continuity.netbus.DeviceManagerNative",
            lpparam.classLoader
        ) ?: return

        val listHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val res = param.result ?: return
                try {
                    @Suppress("UNCHECKED_CAST")
                    val data = XposedHelpers.callMethod(res, "getData") as? MutableList<Any> ?: return
                    var changed = false
                    for (item in ArrayList(data)) {
                        if (recordDeviceInfoV2(item)) changed = true
                    }
                    if (changed) {
                        appCtxRef?.get()?.let { pushNearbyDevices(it) }
                    }
                    syncOnlineWatchFromPrefs()
                    val did = injectedDid
                    if (injectedOnline && !did.isNullOrBlank()) {
                        val exists = data.any {
                            try { (XposedHelpers.callMethod(it, "getDeviceId") as? String) == did } catch (_: Throwable) { false }
                        }
                        if (!exists) {
                            buildWatchDeviceInfoV2(did, injectedName, lpparam.classLoader)?.let {
                                data.add(it)
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }
        }
        try { XposedBridge.hookAllMethods(dmCls, "nativeGetAllDeviceList", listHook) } catch (_: Throwable) {}
        try { XposedBridge.hookAllMethods(dmCls, "nativeGetDeviceList", listHook) } catch (_: Throwable) {}
        XposedBridge.log("$TAG DeviceManagerNative hooks armed")
    }

    private fun hookMiwearCore(lpparam: LoadPackageParam) {
        val coreCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.continuity.miwear.core.MiwearCore",
            lpparam.classLoader
        )
        if (coreCls == null) {
            XposedBridge.log("$TAG MiwearCore not found in ${lpparam.packageName}")
            return
        }

        // 捕获 MiwearCore 实例与 Context
        XposedBridge.hookAllMethods(coreCls, "init", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val core = param.thisObject ?: return
                val ctx = (param.args.firstOrNull() as? Context)?.applicationContext ?: return
                miwearCoreRef = WeakReference(core)
                appCtxRef = WeakReference(ctx)
                ensureReceiver(ctx, lpparam.classLoader)
                notifyHookReady(ctx)
                XposedBridge.log("$TAG MiwearCore.init hooked")
            }
        })

        // 捕获 Lyra 监听器注册时机（若已有注入手表，立即重播）
        XposedBridge.hookAllMethods(coreCls, "addDeviceStateListener", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val core = param.thisObject ?: return
                miwearCoreRef = WeakReference(core)
                val ctx = appCtxRef?.get()
                    ?: (XposedHelpers.getObjectField(core, "mContext") as? Context)
                if (ctx != null) {
                    appCtxRef = WeakReference(ctx)
                    ensureReceiver(ctx, lpparam.classLoader)
                    notifyHookReady(ctx)
                    rehydrateFromProvider(ctx, lpparam.classLoader)
                }
                XposedBridge.log("$TAG MiwearCore.addDeviceStateListener captured")
            }
        })

        // 拦截融合中心发往三星手表的下行控制指令
        XposedBridge.hookAllMethods(coreCls, "call", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                if (args.size < 6) return
                val did = args[1] as? String ?: return
                if (did != injectedDid) return

                val taskId = args[0] as? Int ?: 0
                val callType = args[2] as? Int ?: 0
                val bytes = args[3] as? ByteArray ?: ByteArray(0)
                val callback = args[5]

                XposedBridge.log("$TAG intercepted MiwearCore.call did=$did type=$callType len=${bytes.size}")
                appCtxRef?.get()?.let { ctx ->
                    ctx.sendBroadcast(
                        Intent(PhoneHookContracts.ACTION_FUSION_DOWNLINK_CMD).apply {
                            setPackage(PhoneHookContracts.PHONE_APP_PKG)
                            putExtra(PhoneHookContracts.EXTRA_DID, did)
                            putExtra(PhoneHookContracts.EXTRA_CALL_TYPE, callType)
                            putExtra(PhoneHookContracts.EXTRA_PAYLOAD, bytes)
                        }
                    )
                }
                // 立即向 Lyra 回报成功，避免原生 UI 转圈超时
                try {
                    if (callback != null) {
                        XposedHelpers.callMethod(callback, "onResult", taskId, 0)
                    }
                } catch (_: Throwable) {}
                param.result = 0
            }
        })

        XposedBridge.log("$TAG MiwearCore hooks armed")
    }

    /**
     * 旁路采集 Mi Connect 发现的周边小米生态设备（音箱/电视/平板/电脑），
     * 供手表端 Wear M3 融合中心展示与操控。
     */
    private fun hookNetBusDiscovery(lpparam: LoadPackageParam) {
        val devInfoCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.continuity.netbus.DeviceInfo",
            lpparam.classLoader
        ) ?: return
        val builderCls = XposedHelpers.findClassIfExists(
            "com.xiaomi.continuity.netbus.DeviceInfo\$Builder",
            lpparam.classLoader
        ) ?: return

        XposedBridge.hookAllMethods(builderCls, "build", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val info = param.result ?: return
                if (!devInfoCls.isInstance(info)) return
                try {
                    val did = XposedHelpers.callMethod(info, "getDeviceId") as? String ?: return
                    if (did.isBlank() || did == injectedDid) return
                    val name = (XposedHelpers.callMethod(info, "getDeviceName") as? String) ?: return
                    if (name.isBlank()) return
                    val rawType = (XposedHelpers.callMethod(info, "getDeviceType") as? Int) ?: 0
                    val mapped = mapMiDeviceType(rawType)
                    if (mapped != null) {
                        val obj = JSONObject().apply {
                            put("id", did)
                            put("name", name)
                            put("type", mapped)
                            put("online", true)
                            put("battery", -1)
                            put("activeAudio", false)
                            put("capabilities", JSONArray(defaultCapsFor(mapped)))
                        }
                        val prev = discoveredDevices.put(did, obj)
                        if (prev?.toString() != obj.toString()) {
                            appCtxRef?.get()?.let { pushNearbyDevices(it) }
                        }
                    }
                } catch (_: Throwable) {}
            }
        })
    }

    @Synchronized
    private fun ensureReceiver(ctx: Context, cl: ClassLoader) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(PhoneHookContracts.ACTION_INJECT_WATCH)
            addAction(PhoneHookContracts.ACTION_QUERY_NEARBY)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    PhoneHookContracts.ACTION_INJECT_WATCH -> {
                        val did = intent.getStringExtra(PhoneHookContracts.EXTRA_DID) ?: return
                        val name = intent.getStringExtra(PhoneHookContracts.EXTRA_NAME) ?: "Galaxy Watch"
                        val online = intent.getBooleanExtra(PhoneHookContracts.EXTRA_ONLINE, true)
                        injectWatchIntoMiwearCore(did, name, online, cl)
                        notifyHookReady(context)
                        pushNearbyDevices(context)
                    }
                    PhoneHookContracts.ACTION_QUERY_NEARBY -> {
                        notifyHookReady(context)
                        Thread { activeQueryAllSources(context, cl) }.start()
                    }
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            XposedBridge.log("$TAG MiConnect receiver registered")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerReceiver failed: $t")
        }
    }

    private fun injectWatchIntoMiwearCore(did: String, name: String, online: Boolean, cl: ClassLoader) {
        val core = miwearCoreRef?.get() ?: run {
            try {
                val cls = XposedHelpers.findClass("com.xiaomi.continuity.miwear.core.MiwearCore", cl)
                XposedHelpers.callStaticMethod(cls, "getInstance")
            } catch (_: Throwable) {
                null
            }
        } ?: return

        try {
            @Suppress("UNCHECKED_CAST")
            val devMap = XposedHelpers.getObjectField(core, "mDeviceInfoMap") as? MutableMap<String, Any>
            val lyraListener = XposedHelpers.getObjectField(core, "mLyraDeviceStateListener")

            if (!online) {
                injectedOnline = false
                devMap?.remove(did)
                if (lyraListener != null) {
                    XposedHelpers.callMethod(lyraListener, "onDisconnect", did)
                    XposedHelpers.callMethod(lyraListener, "onDeviceLost", did)
                }
                XposedBridge.log("$TAG watch removed from Fusion Center: $did")
                return
            }

            injectedDid = did
            injectedName = name
            injectedOnline = true
            val builderCls = XposedHelpers.findClass("com.xiaomi.continuity.netbus.DeviceInfo\$Builder", cl)
            val groupCls = XposedHelpers.findClass("com.xiaomi.continuity.netbus.DeviceGroupType", cl)
            val builder = XposedHelpers.newInstance(builderCls)
            val groupedType = XposedHelpers.callStaticMethod(groupCls, "addDeviceGroupType", 1, DEVICE_TYPE_WATCH) as Int

            XposedHelpers.callMethod(builder, "setDeviceType", groupedType)
            XposedHelpers.callMethod(builder, "setDeviceId", did)
            XposedHelpers.callMethod(builder, "setDeviceName", name)
            XposedHelpers.callMethod(builder, "setDiscoveryMediumTypes", 2)
            try { XposedHelpers.callMethod(builder, "setConnectMediumTypes", 2) } catch (_: Throwable) {}
            XposedHelpers.callMethod(builder, "setCapability", DEFAULT_CAP_V1)
            XposedHelpers.callMethod(builder, "setCapabilityV2", DEFAULT_CAP_V2)
            try { XposedHelpers.callMethod(builder, "setBleSwitch", 1) } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(builder, "setLyraSwitch", 1) } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(builder, "setScreenState", 1) } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(builder, "setMarketName", "Galaxy Watch7") } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(builder, "setOsVersion", "OS3.0") } catch (_: Throwable) {}
            resolveLocalAccountId(cl)?.let { accId ->
                try { XposedHelpers.callMethod(builder, "setAccountId", accId) } catch (_: Throwable) {}
                try { XposedHelpers.callMethod(builder, "setOriginAccountId", accId) } catch (_: Throwable) {}
            }
            val deviceInfo = XposedHelpers.callMethod(builder, "build") ?: return

            devMap?.put(did, deviceInfo)
            if (lyraListener != null) {
                XposedHelpers.callMethod(lyraListener, "onDeviceFound", deviceInfo)
                XposedHelpers.callMethod(lyraListener, "onConnectSuccess", did)
            }
            XposedBridge.log("$TAG injected Samsung Watch into real Mi Connect Fusion Center: $name ($did)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG injectWatchIntoMiwearCore failed: $t")
        }
    }

    private fun rehydrateFromProvider(ctx: Context, cl: ClassLoader) {
        try {
            sharedPrefs.reload()
            val updatedAt = sharedPrefs.getLong("updated_at", 0L)
            if (updatedAt <= 0L || (System.currentTimeMillis() - updatedAt) >= 15 * 60 * 1000L) return
            if (!sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)) return
            val did = sharedPrefs.getString(PhoneHookContracts.EXTRA_DID, "").orEmpty()
            val name = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch").orEmpty().ifBlank { "Galaxy Watch" }
            if (did.isNotBlank()) {
                injectWatchIntoMiwearCore(did, name, online = true, cl = cl)
            }
        } catch (_: Throwable) {}
    }

    private fun notifyHookReady(ctx: Context) {
        ctx.sendBroadcast(
            Intent(PhoneHookContracts.ACTION_FUSION_HOOK_STATUS).apply {
                setPackage(PhoneHookContracts.PHONE_APP_PKG)
                putExtra(PhoneHookContracts.EXTRA_ACTIVE, true)
            }
        )
    }

    private fun pushNearbyDevices(ctx: Context) {
        val arr = JSONArray()
        discoveredDevices.values.forEach { arr.put(it) }
        ctx.sendBroadcast(
            Intent(PhoneHookContracts.ACTION_NEARBY_DEVICES).apply {
                setPackage(PhoneHookContracts.PHONE_APP_PKG)
                putExtra(PhoneHookContracts.EXTRA_DEVICES_JSON, arr.toString())
            }
        )
    }

    private fun syncOnlineWatchFromPrefs() {
        try {
            sharedPrefs.reload()
            val updatedAt = sharedPrefs.getLong("updated_at", 0L)
            if (updatedAt <= 0L || (System.currentTimeMillis() - updatedAt) >= 15 * 60 * 1000L) return
            val online = sharedPrefs.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false)
            val did = sharedPrefs.getString(PhoneHookContracts.EXTRA_DID, "").orEmpty()
            val name = sharedPrefs.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch").orEmpty().ifBlank { "Galaxy Watch" }
            if (online && did.isNotBlank()) {
                injectedDid = did
                injectedName = name
                injectedOnline = true
            } else if (!online) {
                injectedOnline = false
            }
        } catch (_: Throwable) {}
    }

    private fun buildWatchDeviceInfoV2(did: String, name: String, cl: ClassLoader): Any? = try {
        val builderCls = XposedHelpers.findClass("com.xiaomi.continuity.netbus.DeviceInfoV2\$Builder", cl)
        val groupCls = XposedHelpers.findClass("com.xiaomi.continuity.netbus.DeviceGroupType", cl)
        val builder = XposedHelpers.newInstance(builderCls)
        val groupedType = XposedHelpers.callStaticMethod(groupCls, "addDeviceGroupType", 1, DEVICE_TYPE_WATCH) as Int
        XposedHelpers.callMethod(builder, "setDeviceType", groupedType)
        XposedHelpers.callMethod(builder, "setDeviceId", did)
        XposedHelpers.callMethod(builder, "setDeviceName", name)
        XposedHelpers.callMethod(builder, "setDiscoveryMediumTypes", 2)
        XposedHelpers.callMethod(builder, "setConnectMediumTypes", 2)
        XposedHelpers.callMethod(builder, "setCapability", DEFAULT_CAP_V1)
        XposedHelpers.callMethod(builder, "setCapabilityV2", DEFAULT_CAP_V2)
        XposedHelpers.callMethod(builder, "setBleSwitch", 1)
        XposedHelpers.callMethod(builder, "setLyraSwitch", 1)
        XposedHelpers.callMethod(builder, "setScreenState", 1)
        try { XposedHelpers.callMethod(builder, "setMarketName", "Galaxy Watch7") } catch (_: Throwable) {}
        resolveLocalAccountId(cl)?.let { accId ->
            try { XposedHelpers.callMethod(builder, "setAccountId", accId) } catch (_: Throwable) {}
        }
        XposedHelpers.callMethod(builder, "build")
    } catch (_: Throwable) {
        null
    }

    private fun resolveLocalAccountId(cl: ClassLoader): String? {
        try {
            val dmCls = XposedHelpers.findClassIfExists("com.xiaomi.continuity.netbus.DeviceManagerNative", cl) ?: return null
            val res = try { XposedHelpers.callStaticMethod(dmCls, "nativeGetLocalDeviceInfo") } catch (_: Throwable) { null }
            val local = if (res != null) (try { XposedHelpers.callMethod(res, "getData") } catch (_: Throwable) { res }) else null
            if (local != null) {
                val id = try { XposedHelpers.callMethod(local, "getAccountId") as? String } catch (_: Throwable) { null }
                    ?: try { XposedHelpers.getObjectField(local, "mAccountId") as? String } catch (_: Throwable) { null }
                if (!id.isNullOrBlank()) return id
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun recordDeviceInfoV2(info: Any): Boolean {
        return try {
            val did = XposedHelpers.callMethod(info, "getDeviceId") as? String ?: return false
            if (did.isBlank() || did == injectedDid || did.startsWith("gw_contact_")) return false
            val name = (XposedHelpers.callMethod(info, "getDeviceName") as? String) ?: return false
            if (name.isBlank() || name.contains("Galaxy Watch", true) || name.contains("SM-L300", true)) return false
            val rawType = (XposedHelpers.callMethod(info, "getDeviceType") as? Int) ?: 0
            val mapped = mapMiDeviceType(rawType) ?: "iot"
            val obj = JSONObject().apply {
                put("id", did)
                put("name", name)
                put("type", mapped)
                put("online", true)
                put("battery", -1)
                put("activeAudio", false)
                put("capabilities", JSONArray(defaultCapsFor(mapped)))
            }
            discoveredDevices.put(did, obj)?.toString() != obj.toString()
        } catch (_: Throwable) {
            false
        }
    }

    private fun activeQueryAllSources(ctx: Context, cl: ClassLoader) {
        // 1. 主动拉取 Lyra NetBus 原生已发现设备表
        try {
            val dmCls = XposedHelpers.findClassIfExists("com.xiaomi.continuity.netbus.DeviceManagerNative", cl)
            if (dmCls != null) {
                for (flag in listOf(0, 1)) {
                    val res = try { XposedHelpers.callStaticMethod(dmCls, "nativeGetAllDeviceList", flag) } catch (_: Throwable) { null }
                    val list = if (res != null) (try { XposedHelpers.callMethod(res, "getData") as? List<*> } catch (_: Throwable) { null }) else null
                    list?.forEach { item -> if (item != null) recordDeviceInfoV2(item) }
                }
            }
        } catch (_: Throwable) {}

        // 2. 主动拉取小米账号云端/在线设备列表（DMClient）
        try {
            val dmClientCls = XposedHelpers.findClassIfExists("com.xiaomi.dm.DMClient", cl)
            if (dmClientCls != null) {
                val rawOnline = try { XposedHelpers.callStaticMethod(dmClientCls, "getOnlineDeviceList") as? String } catch (_: Throwable) { null }
                val rawAll = try { XposedHelpers.callStaticMethod(dmClientCls, "getDeviceList") as? String } catch (_: Throwable) { null }
                parseDmJson(rawOnline, defaultOnline = true)
                parseDmJson(rawAll, defaultOnline = false)
            }
        } catch (_: Throwable) {}

        pushNearbyDevices(ctx)
    }

    private fun parseDmJson(raw: String?, defaultOnline: Boolean) {
        if (raw.isNullOrBlank()) return
        try {
            val trimmed = raw.trim()
            val arr = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val o = JSONObject(trimmed)
                    o.optJSONArray("devices") ?: o.optJSONArray("list") ?: o.optJSONArray("data") ?: return
                }
                else -> return
            }
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val did = item.optString("did").ifBlank { item.optString("deviceId") }
                if (did.isBlank() || did == injectedDid || did.startsWith("gw_contact_")) continue
                val infoRaw = item.optString("deviceInfo", "")
                val infoObj = if (infoRaw.startsWith("{")) try { JSONObject(infoRaw) } catch (_: Throwable) { null } else null
                val name = item.optString("name")
                    .ifBlank { item.optString("deviceName") }
                    .ifBlank { infoObj?.optString("deviceName").orEmpty() }
                    .ifBlank { infoObj?.optString("name").orEmpty() }
                if (name.isBlank() || name.contains("Galaxy Watch", true) || name.contains("SM-L300", true)) continue
                val rawType = infoObj?.optInt("deviceType", 0) ?: item.optInt("deviceType", 0)
                val mapped = mapMiDeviceType(rawType) ?: "iot"
                val online = defaultOnline || item.optString("state", "").equals("online", true) || item.optInt("online", 0) == 1
                val obj = JSONObject().apply {
                    put("id", did)
                    put("name", name)
                    put("type", mapped)
                    put("online", online)
                    put("battery", -1)
                    put("activeAudio", false)
                    put("capabilities", JSONArray(defaultCapsFor(mapped)))
                }
                discoveredDevices[did] = obj
            }
        } catch (_: Throwable) {}
    }

    private fun mapMiDeviceType(raw: Int): String? = when (raw and 0xFF) {
        1 -> "phone"
        2, 12 -> "pad"
        3 -> "tv"
        4, 13, 14, 15, 16, 17, 21 -> "pc"
        5, 7 -> "sound"
        8, 9, 10 -> "iot"
        else -> null
    }

    private fun defaultCapsFor(type: String): List<String> = when (type) {
        "sound" -> listOf("media", "audio_handoff")
        "tv" -> listOf("media", "toggle")
        "pad" -> listOf("ring", "media")
        "pc" -> listOf("media")
        else -> listOf("toggle")
    }
}
