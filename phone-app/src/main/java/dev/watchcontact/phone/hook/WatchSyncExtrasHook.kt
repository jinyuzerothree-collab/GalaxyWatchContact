package dev.watchcontact.phone.hook

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream

/**
 * 完整移植自 EricFL1998/WatchSync v0.82.0 的其余 6 大三星手表插件（watch7plugin / watchuniteplugin）互联桥接：
 * 1. CalendarBridge：日历同步（防清空提醒、防重复日程写坏 RRULE、主动触发同步）
 * 2. GalleryAlbums：安卓原生相册同步至三星手表相册
 * 3. WeatherBridge：小米天气（com.miui.weather2）-> 三星手表天气（/samsung_weather/data/weather_data）
 * 4. ClockBridge：小米时钟闹钟/计时器 <-> 三星手表闹钟/计时器（/c_alarm、/w_alarm、/c_timer）
 * 5. BudsControllerBridge：小米蓝牙耳机 -> 三星手表原厂 BudsController（/indicator_buds）
 * 6. ReminderBridge：小米笔记待办 -> 三星手表提醒（Injection.provideRemoteRepository 代理）
 */
object WatchSyncExtrasHook {

    private const val TAG = "GWContact/WatchSyncExtras"

    const val ACTION_CLOCK_EVENT = "dev.watchcontact.clock.FROM_DESKCLOCK"
    const val ACTION_CLOCK_CMD = "dev.watchcontact.clock.CMD_TO_DESKCLOCK"
    const val ACTION_BUDS_STATE = "dev.watchcontact.buds.FROM_XIAOMI_BT"
    const val ACTION_BUDS_CMD = "dev.watchcontact.buds.CMD_TO_XIAOMI_BT"
    const val ACTION_TODOS_UPDATE = "dev.watchcontact.todos.FROM_MIUI_NOTES"
    const val ACTION_WEATHER_PUSH = "dev.watchcontact.weather.PUSH_TO_WATCH"
    const val ACTION_WEATHER_SYNC_NOW = "dev.watchcontact.weather.SYNC_NOW"
    const val ACTION_WEATHER_REQUEST = "dev.watchcontact.weather.REQUEST_FROM_PHONE"

    @Volatile private var ctxRef: WeakReference<Context>? = null
    @Volatile private var clRef: ClassLoader? = null
    @Volatile private var budsServiceRef: WeakReference<Any>? = null
    @Volatile private var receiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // 实时缓存的小米耳机与待办快照（由 XiaomiAppsBridgeHook 推送）
    private val xiaomiBudsMap = ConcurrentHashMap<String, JSONObject>()
    @Volatile private var xiaomiTodos: List<JSONObject> = emptyList()

    fun install(cl: ClassLoader) {
        clRef = cl
        hookCalendarBridge(cl)
        hookGalleryAlbums(cl)
        hookWeatherBridge(cl)
        hookClockBridge(cl)
        hookBudsControllerBridge(cl)
        hookReminderBridge(cl)
        XposedBridge.log("$TAG WatchSync extra bridges armed (full mode)")
    }

    @Volatile private var lastWeatherFingerprint: String = ""
    @Volatile private var weatherRemoteSent: Boolean = false
    @Volatile private var weatherLoopStarted: Boolean = false

    fun onPluginContextReady(ctx: Context, cl: ClassLoader) {
        ctxRef = WeakReference(ctx)
        clRef = cl
        registerCrossProcessReceiver(ctx, cl)
        mainHandler.postDelayed({
            triggerCalendarBootstrap(ctx, cl)
            syncXiaomiWeatherToWatch(ctx, cl, force = true)
        }, 5500L)
        if (!weatherLoopStarted) {
            weatherLoopStarted = true
            val ticker = object : Runnable {
                override fun run() {
                    ctxRef?.get()?.let { c ->
                        clRef?.let { loader -> syncXiaomiWeatherToWatch(c, loader, force = false) }
                    }
                    mainHandler.postDelayed(this, 60_000L)
                }
            }
            mainHandler.postDelayed(ticker, 65_000L)
        }
    }

    private fun registerCrossProcessReceiver(ctx: Context, cl: ClassLoader) {
        if (receiverRegistered) return
        receiverRegistered = true
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_CLOCK_EVENT -> handleClockFromDeskClock(ctx, cl, intent)
                    ACTION_BUDS_STATE -> handleBudsFromXiaomiBt(intent)
                    ACTION_TODOS_UPDATE -> {
                        val raw = intent.getStringExtra("todos_json") ?: "[]"
                        try {
                            val arr = JSONArray(raw)
                            val list = ArrayList<JSONObject>(arr.length())
                            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
                            xiaomiTodos = list
                        } catch (_: Throwable) {}
                    }
                    ACTION_WEATHER_PUSH -> {
                        val raw = intent.getStringExtra("weather_json")
                        val count = intent.getIntExtra("city_count", 0)
                        if (!raw.isNullOrBlank()) {
                            publishWeatherJsonToWatch(ctx, cl, raw, count, force = true)
                        }
                    }
                    ACTION_WEATHER_SYNC_NOW -> {
                        syncXiaomiWeatherToWatch(ctx, cl, force = true)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_CLOCK_EVENT)
            addAction(ACTION_BUDS_STATE)
            addAction(ACTION_TODOS_UPDATE)
            addAction(ACTION_WEATHER_PUSH)
            addAction(ACTION_WEATHER_SYNC_NOW)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            else @Suppress("DEPRECATION") ctx.registerReceiver(rx, filter)
        } catch (_: Throwable) {}
    }

    // ==================== 1. CalendarBridge ====================
    private fun hookCalendarBridge(cl: ClassLoader) {
        val base = "com.samsung.android.companionapps.calendar."
        try {
            val v2Cls = XposedHelpers.findClassIfExists(base + "common.CalendarProviderOperationHelperV2", cl)
            if (v2Cls != null) {
                XposedBridge.hookAllMethods(v2Cls, "saveReminderOperations", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val event = param.args.getOrNull(1) ?: return
                        val rem = try { XposedHelpers.callMethod(event, "getReminder") } catch (_: Throwable) { null }
                        if (rem == null) param.result = null
                    }
                })
            }
            val v1Cls = XposedHelpers.findClassIfExists(base + "common.CalendarProviderOperationHelper", cl)
            if (v1Cls != null) {
                XposedBridge.hookAllMethods(v1Cls, "saveReminderOperations", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val event = param.args.getOrNull(1) ?: return
                        val rem = try { XposedHelpers.callMethod(event, "getReminder") } catch (_: Throwable) { null }
                        if (rem is List<*> && rem.isEmpty() && v2Cls != null) {
                            try {
                                val v2 = XposedHelpers.newInstance(v2Cls)
                                param.result = XposedHelpers.callMethod(v2, "saveReminderOperations", param.args[0], event)
                            } catch (_: Throwable) {}
                        }
                    }
                })
                XposedBridge.hookAllMethods(v1Cls, "insertEventOperation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val event = param.args.getOrNull(3) ?: return
                        val repeat = try { (XposedHelpers.callMethod(event, "getIsRepeat") as? Int) ?: 0 } catch (_: Throwable) { 0 }
                        if (repeat != 0) param.result = null
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookCalendarBridge failed: $t")
        }
    }

    private fun triggerCalendarBootstrap(ctx: Context, cl: ClassLoader) {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return
        Thread({
            try {
                val base = "com.samsung.android.companionapps.calendar."
                val pkgMgrCls = XposedHelpers.findClassIfExists(base + "CalendarPackageManager", cl)
                if (pkgMgrCls != null) {
                    val pm = XposedHelpers.newInstance(pkgMgrCls, ctx)
                    XposedHelpers.callMethod(pm, "sendCalendarPackageInfo")
                }
                val syncCls = XposedHelpers.findClassIfExists(base + "EventSynchronizer", cl)
                if (syncCls != null) {
                    val comp = XposedHelpers.getStaticObjectField(syncCls, "Companion")
                    val inst = XposedHelpers.callMethod(comp, "getInstance", ctx)
                    XposedHelpers.callMethod(inst, "sendRequestSync")
                    XposedBridge.log("$TAG Calendar sync triggered")
                }
            } catch (_: Throwable) {}
        }, "GWContact-CalBoot").start()
    }

    // ==================== 2. GalleryAlbums ====================
    private fun hookGalleryAlbums(cl: ClassLoader) {
        try {
            val albumCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.gallery.data.GalleryLocalAlbum", cl
            )
            val dataCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.gallery.data.GalleryLocalAlbum\$AlbumData", cl
            )
            if (albumCls != null && dataCls != null) {
                XposedBridge.hookAllMethods(albumCls, "addNormalAlbums", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val uri = param.args.getOrNull(0) as? Uri ?: return
                        if (uri != MediaStore.Images.Media.EXTERNAL_CONTENT_URI) return
                        @Suppress("UNCHECKED_CAST")
                        val outMap = param.args.getOrNull(1) as? LinkedHashMap<Any, Any> ?: return
                        val ctx = ctxRef?.get() ?: return
                        val cols = arrayOf("bucket_id", "bucket_display_name", "_data", "_id", "datetaken", "date_modified", "date_added")
                        val grouped = HashMap<String, MutableList<Array<Any?>>>()
                        ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                            while (c.moveToNext()) {
                                val bid = c.getString(0) ?: continue
                                val title = c.getString(1) ?: "Photos"
                                val path = c.getString(2) ?: continue
                                val id = c.getLong(3)
                                val taken = c.getLong(4)
                                val mod = c.getLong(5)
                                val added = c.getLong(6)
                                val ts = if (taken > 0) taken else (if (mod > 0) mod else added) * 1000L
                                grouped.getOrPut(bid) { ArrayList() }.add(arrayOf(title, path, id, ts))
                            }
                        }
                        if (grouped.isEmpty()) return
                        val entries = grouped.entries.map { (bid, items) ->
                            val latest = items.maxByOrNull { it[3] as Long }!!
                            val albumId = "SAGalleryLocalAlbum:$bid"
                            val title = latest[0] as String
                            albumId to XposedHelpers.newInstance(
                                dataCls,
                                albumId, title, latest[1] as String, latest[2] as Long, latest[3] as Long, items.size,
                                false, false, false
                            )
                        }.sortedBy { (it.second.let { d -> try { XposedHelpers.getObjectField(d, "title") as? String } catch (_: Throwable) { "" } } ?: "").lowercase(Locale.ROOT) }
                        for ((k, v) in entries) outMap[k] = v
                        param.result = null
                    }
                })
            }
            val actCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.gallery.view.GalleryAlbumListActivity", cl
            )
            if (actCls != null) {
                XposedBridge.hookAllMethods(actCls, "onCreate", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? Activity ?: return
                        if (Build.VERSION.SDK_INT >= 33 &&
                            act.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED
                        ) {
                            act.window?.decorView?.post {
                                try {
                                    act.requestPermissions(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES), 0x51CA)
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                })
                XposedBridge.hookAllMethods(actCls, "onRequestPermissionsResult", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? Activity ?: return
                        if ((param.args.getOrNull(0) as? Int) == 0x51CA &&
                            Build.VERSION.SDK_INT >= 33 &&
                            act.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                        ) {
                            act.recreate()
                        }
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookGalleryAlbums failed: $t")
        }
    }

    // ==================== 3. WeatherBridge (小米天气 -> 三星手表天气) ====================
    private fun findKotlinUnit(cl: ClassLoader): Any? {
        for (name in listOf("kotlin.z", "kotlin.x", "kotlin.Unit")) {
            val cls = XposedHelpers.findClassIfExists(name, cl) ?: continue
            for (f in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == cls) {
                    try {
                        f.isAccessible = true
                        val v = f.get(null)
                        if (v != null) return v
                    } catch (_: Throwable) {}
                }
            }
        }
        return null
    }

    private fun hookWeatherBridge(cl: ClassLoader) {
        try {
            val unitObj = findKotlinUnit(cl) ?: run {
                XposedBridge.log("$TAG hookWeatherBridge: kotlin Unit unavailable")
                return
            }

            val standaloneCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.weather.usecase.SendStandalone", cl
            )
            if (standaloneCls != null) {
                XposedBridge.hookAllMethods(standaloneCls, "invoke", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val m = param.method as? java.lang.reflect.Method ?: return
                        if (m.returnType == Any::class.java || m.returnType.isInstance(unitObj)) {
                            param.result = unitObj
                        }
                    }
                })
            }
            val vmCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.weather.WeatherDataViewModel", cl
            )
            if (vmCls != null) {
                XposedBridge.hookAllMethods(vmCls, "handleWearRequestMessage", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dto = param.args.getOrNull(0) ?: return
                        val dataType = try { XposedHelpers.callMethod(dto, "getDataType") as? String } catch (_: Throwable) { null } ?: return
                        if (dataType == "weather_message_add_current_location" ||
                            dataType == "weather_message_refresh" ||
                            dataType == "weather_message_fetch"
                        ) {
                            ctxRef?.get()?.let { syncXiaomiWeatherToWatch(it, cl, force = true) }
                            val m = param.method as? java.lang.reflect.Method ?: return
                            if (m.returnType == Any::class.java || m.returnType.isInstance(unitObj)) {
                                param.result = unitObj
                            }
                        }
                    }
                })
            }
            XposedBridge.log("$TAG hookWeatherBridge armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookWeatherBridge failed: $t")
        }
    }

    private fun syncXiaomiWeatherToWatch(ctx: Context, cl: ClassLoader, force: Boolean = false) {
        Thread({
            try {
                var res = try {
                    ctx.contentResolver.call(
                        Uri.parse("content://weather"),
                        XiaomiAppsBridgeHook.METHOD_READ_WEATHER,
                        null,
                        null
                    )
                } catch (_: Throwable) { null }
                if (res == null || res.getString("weather_json").isNullOrBlank()) {
                    res = try {
                        ctx.contentResolver.call(
                            Uri.parse("content://dev.watchcontact.phone.state"),
                            "read_xiaomi_weather",
                            null,
                            null
                        )
                    } catch (_: Throwable) { null }
                }
                val payloadJson = res?.getString("weather_json")
                if (payloadJson.isNullOrBlank()) {
                    // watch7plugin 受 Android 11+ 包可见性限制无法直接 call PhoneStateProvider，改为广播请求手机端主进程直推多城市天气
                    try {
                        ctx.sendBroadcast(Intent(ACTION_WEATHER_REQUEST).apply {
                            setPackage("dev.watchcontact.phone")
                        })
                    } catch (_: Throwable) {}
                    return@Thread
                }
                val fp = res.getString("fingerprint") ?: payloadJson.hashCode().toString()
                if (!force && fp == lastWeatherFingerprint && weatherRemoteSent) return@Thread
                publishWeatherJsonToWatch(ctx, cl, payloadJson, res.getInt("city_count", 0), force = force, fpOverride = fp)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG syncXiaomiWeatherToWatch skipped: $t")
            }
        }, "GWContact-WeatherSync").start()
    }

    private fun publishWeatherJsonToWatch(
        ctx: Context,
        cl: ClassLoader,
        payloadJson: String,
        cityCount: Int,
        force: Boolean,
        fpOverride: String? = null
    ) {
        Thread({
            try {
                val fp = fpOverride ?: "${cityCount}_${payloadJson.hashCode()}"
                val gz = gzipBytes(payloadJson.toByteArray(Charsets.UTF_8))
                if (gz.size > 90_000) return@Thread

                val nodes = WatchSyncPluginHook.queryConnectedNodeIdsPublic(ctx, cl)
                if (nodes.isEmpty()) {
                    XposedBridge.log("$TAG publishWeatherJsonToWatch: no connected watch node")
                    return@Thread
                }
                val firstSwitch = !weatherRemoteSent
                if (firstSwitch || force) {
                    val remoteMsg = JSONObject().apply {
                        put("msgType", "REQUEST")
                        put("dataType", "weather_message_remote")
                        put("value", "")
                    }.toString().toByteArray(Charsets.UTF_8)
                    for (n in nodes) {
                        WatchSyncPluginHook.sendMessagePublic(ctx, cl, n, "/samsung_weather/message/weather_message", remoteMsg)
                    }
                    weatherRemoteSent = true
                }
                putGmsDataMap(ctx, cl, "/samsung_weather/data/weather_data") { dm ->
                    XposedHelpers.callMethod(dm, "r", "weather_dto", gz)
                }
                lastWeatherFingerprint = fp
                XposedBridge.log("$TAG published Xiaomi Weather (${gz.size}B gz, cities=$cityCount) to Samsung Watch Weather")
                if (firstSwitch) {
                    mainHandler.postDelayed({
                        publishWeatherJsonToWatch(ctx, cl, payloadJson, cityCount, force = true, fpOverride = fp)
                    }, 3000L)
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG publishWeatherJsonToWatch failed: $t")
            }
        }, "GWContact-WeatherPub").start()
    }

    // ==================== 4. ClockBridge (小米时钟 <-> 三星手表闹钟/计时器) ====================
    private fun hookClockBridge(cl: ClassLoader) {
        try {
            val infoCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.alarm.model.ClockPackageInfo", cl
            )
            if (infoCls != null) {
                XposedBridge.hookAllMethods(infoCls, "createDataItem", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val item = param.result ?: return
                        try {
                            val dm = XposedHelpers.getObjectField(item, "b")
                            XposedHelpers.callMethod(dm, "q", "install", true)
                            XposedHelpers.callMethod(dm, "u", "v", 1_211_504_000)
                            XposedHelpers.callMethod(dm, "v", "long_v", 1_211_504_000L)
                            XposedHelpers.callMethod(dm, "v", "last_sync_t", System.currentTimeMillis())
                            XposedHelpers.callMethod(dm, "v", "water_p_cap", 2L)
                        } catch (_: Throwable) {}
                    }
                })
            }

            val alarmSyncCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.alarm.sync.AlarmSyncService", cl
            )
            if (alarmSyncCls != null) {
                XposedBridge.hookAllMethods(alarmSyncCls, "onMessageReceived", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ev = param.args.firstOrNull() ?: return
                        val path = try { XposedHelpers.callMethod(ev, "getPath") as? String } catch (_: Throwable) { null } ?: return
                        if (!path.startsWith("/w_alarm/")) return
                        val data = try { String((XposedHelpers.callMethod(ev, "getData") as? ByteArray) ?: ByteArray(0), Charsets.UTF_8) } catch (_: Throwable) { "" }
                        ctxRef?.get()?.sendBroadcast(
                            Intent(ACTION_CLOCK_CMD).apply {
                                setPackage("com.android.deskclock")
                                putExtra("path", path)
                                putExtra("data", data)
                            }
                        )
                        param.result = null
                    }
                })
            }

            val timerSyncCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionapps.timer.sync.TimerSyncService", cl
            )
            if (timerSyncCls != null) {
                XposedBridge.hookAllMethods(timerSyncCls, "onMessageReceived", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ev = param.args.firstOrNull() ?: return
                        val path = try { XposedHelpers.callMethod(ev, "getPath") as? String } catch (_: Throwable) { null } ?: return
                        if (!path.startsWith("/w_timer/")) return
                        val data = try { String((XposedHelpers.callMethod(ev, "getData") as? ByteArray) ?: ByteArray(0), Charsets.UTF_8) } catch (_: Throwable) { "" }
                        ctxRef?.get()?.sendBroadcast(
                            Intent(ACTION_CLOCK_CMD).apply {
                                setPackage("com.android.deskclock")
                                putExtra("path", path)
                                putExtra("data", data)
                            }
                        )
                        param.result = null
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookClockBridge failed: $t")
        }
    }

    private fun handleClockFromDeskClock(ctx: Context, cl: ClassLoader, intent: Intent) {
        val kind = intent.getStringExtra("kind") ?: return
        val payload = intent.getStringExtra("payload") ?: ""
        Thread({
            try {
                val nodes = WatchSyncPluginHook.queryConnectedNodeIdsPublic(ctx, cl)
                when (kind) {
                    "alarm_started" -> for (n in nodes) WatchSyncPluginHook.sendMessagePublic(ctx, cl, n, "/c_alarm/started", payload.toByteArray(Charsets.UTF_8))
                    "alarm_stopped" -> for (n in nodes) WatchSyncPluginHook.sendMessagePublic(ctx, cl, n, "/c_alarm/stopped", payload.toByteArray(Charsets.UTF_8))
                    "timer_started" -> for (n in nodes) WatchSyncPluginHook.sendMessagePublic(ctx, cl, n, "/c_timer/started", payload.toByteArray(Charsets.UTF_8))
                    "timer_stopped" -> for (n in nodes) WatchSyncPluginHook.sendMessagePublic(ctx, cl, n, "/c_timer/stopped", "Timer Stopped case".toByteArray(Charsets.UTF_8))
                    "alarm_item" -> {
                        val watchId = intent.getIntExtra("watch_id", 0)
                        if (watchId > 0) {
                            publishClockPackageInfo(ctx, cl)
                            putGmsDataMap(ctx, cl, "/c_alarm/item/$watchId") { dm ->
                                XposedHelpers.callMethod(dm, "w", "alarmItem", payload)
                            }
                        }
                    }
                    "alarm_batch" -> {
                        val arr = JSONArray(payload.ifBlank { "[]" })
                        publishClockPackageInfo(ctx, cl)
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val watchId = item.optInt("id", 0)
                            if (watchId > 0) {
                                putGmsDataMap(ctx, cl, "/c_alarm/item/$watchId") { dm ->
                                    XposedHelpers.callMethod(dm, "w", "alarmItem", item.toString())
                                }
                            }
                        }
                        XposedBridge.log("$TAG published ${arr.length()} Xiaomi phone alarms to Watch Clock (/c_alarm/item/*)")
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG handleClockFromDeskClock($kind) failed: $t")
            }
        }, "GWContact-ClockTx").start()
    }

    private fun publishClockPackageInfo(ctx: Context, cl: ClassLoader) {
        try {
            putGmsDataMap(ctx, cl, "/c_alarm/clockpackage_info") { dm ->
                XposedHelpers.callMethod(dm, "q", "install", true)
                XposedHelpers.callMethod(dm, "u", "v", 1_211_504_000)
                XposedHelpers.callMethod(dm, "v", "long_v", 1_211_504_000L)
                XposedHelpers.callMethod(dm, "v", "last_sync_t", System.currentTimeMillis())
                XposedHelpers.callMethod(dm, "v", "water_p_cap", 2L)
            }
        } catch (_: Throwable) {}
    }

    // ==================== 5. BudsControllerBridge (小米耳机 -> 三星手表 BudsController) ====================
    private fun hookBudsControllerBridge(cl: ClassLoader) {
        try {
            val svcCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.budscontroller.BudsControllerService", cl
            ) ?: return
            XposedBridge.hookAllMethods(svcCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    budsServiceRef = WeakReference(param.thisObject)
                }
            })
            XposedBridge.hookAllMethods(svcCls, "onDestroy", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (budsServiceRef?.get() === param.thisObject) budsServiceRef = null
                }
            })
            XposedBridge.hookAllMethods(svcCls, "onDataLayerMsgReceived", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val ev = param.args.firstOrNull() ?: return
                    val path = try { XposedHelpers.callMethod(ev, "getPath") as? String } catch (_: Throwable) { null } ?: return
                    if (path != "/indicator_buds" || xiaomiBudsMap.isEmpty()) return
                    val nodeId = try { XposedHelpers.callMethod(ev, "getSourceNodeId") as? String } catch (_: Throwable) { null } ?: return
                    val raw = try { String((XposedHelpers.callMethod(ev, "getData") as? ByteArray) ?: ByteArray(0), Charsets.UTF_8) } catch (_: Throwable) { return }
                    val req = try { JSONObject(raw) } catch (_: Throwable) { return }
                    val msgId = req.optString("msg_id")
                    val reqId = req.optString("req_id", "")

                    when (msgId) {
                        "get_provider" -> {
                            val stock = try { XposedHelpers.getObjectField(param.thisObject, "mProviderObject") as? JSONObject } catch (_: Throwable) { null }
                            val merged = mergeBudsProvider(stock)
                            val rsp = JSONObject().apply {
                                put("msg_id", "get_provider_rsp")
                                if (reqId.isNotBlank()) put("req_id", reqId)
                                put("extra", merged)
                            }
                            sendBudsMessage(cl, nodeId, rsp)
                            param.result = null
                        }
                        "get_device" -> {
                            val addr = req.optString("extra")
                            val dev = xiaomiBudsMap[addr] ?: return
                            val rsp = JSONObject().apply {
                                put("msg_id", "get_device_rsp")
                                if (reqId.isNotBlank()) put("req_id", reqId)
                                put("extra", dev)
                            }
                            sendBudsMessage(cl, nodeId, rsp)
                            param.result = null
                        }
                        "set_device" -> {
                            val extra = req.optJSONObject("extra") ?: return
                            val addr = extra.optString("address")
                            if (!xiaomiBudsMap.containsKey(addr)) return
                            val anc = extra.optInt("noise_controls", -1)
                            if (anc >= 0) {
                                val mapped = if (anc == 3) 1 else anc
                                ctxRef?.get()?.sendBroadcast(
                                    Intent(ACTION_BUDS_CMD).apply {
                                        setPackage("com.xiaomi.bluetooth")
                                        putExtra("address", addr)
                                        putExtra("anc_mode", mapped)
                                    }
                                )
                                xiaomiBudsMap[addr]?.put("noise_controls", mapped)
                            }
                            val rsp = JSONObject().apply {
                                put("msg_id", "set_device_rsp")
                                if (reqId.isNotBlank()) put("req_id", reqId)
                                put("extra", xiaomiBudsMap[addr])
                            }
                            sendBudsMessage(cl, nodeId, rsp)
                            param.result = null
                        }
                        "launch_manager" -> {
                            ctxRef?.get()?.let { ctx ->
                                try {
                                    ctx.startActivity(Intent("miui.bluetooth.action.HEADSET_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (_: Throwable) {
                                    try { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
                                }
                            }
                            param.result = null
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookBudsControllerBridge failed: $t")
        }
    }

    private fun handleBudsFromXiaomiBt(intent: Intent) {
        val raw = intent.getStringExtra("device_json") ?: return
        try {
            val dev = JSONObject(raw)
            val addr = dev.optString("address")
            if (addr.isNotBlank()) xiaomiBudsMap[addr] = dev
        } catch (_: Throwable) {}
    }

    private fun mergeBudsProvider(stock: JSONObject?): JSONObject {
        val base = if (stock != null) JSONObject(stock.toString()) else JSONObject()
        val list = base.optJSONArray("provider_list") ?: JSONArray().also { base.put("provider_list", it) }
        val connList = JSONArray()
        for ((addr, dev) in xiaomiBudsMap) {
            connList.put(JSONObject().apply {
                put("address", addr)
                put("name", dev.optString("name", "Xiaomi Buds"))
                put("connected", true)
            })
        }
        list.put(JSONObject().apply {
            put("package_name", "com.samsung.accessory.berrymgr")
            put("name", "Galaxy Buds2")
            put("version", 21112300)
            put("last_activated", System.currentTimeMillis())
            put("connection_list", connList)
        })
        return base
    }

    private fun sendBudsMessage(cl: ClassLoader, nodeId: String, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        try {
            val util = XposedHelpers.findClassIfExists(
                "com.samsung.android.companionservice.budscontroller.util.DataLayerUtil", cl
            )
            if (util != null) {
                XposedHelpers.callStaticMethod(util, "sendMessage", nodeId, "/indicator_buds", bytes, null)
                return
            }
        } catch (_: Throwable) {}
        ctxRef?.get()?.let { WatchSyncPluginHook.sendMessagePublic(it, cl, nodeId, "/indicator_buds", bytes) }
    }

    // ==================== 6. ReminderBridge (小米笔记待办 -> 三星手表提醒) ====================
    private fun hookReminderBridge(cl: ClassLoader) {
        val base = "com.samsung.android.companionapps.reminder."
        try {
            val injCls = XposedHelpers.findClassIfExists(base + "data.injection.Injection", cl) ?: return
            val repoCls = XposedHelpers.findClassIfExists(base + "data.repository.ReminderRepository", cl)
                ?: XposedHelpers.findClassIfExists(base + "data.repository.remote.ReminderRepository", cl)
            val dsCls = XposedHelpers.findClassIfExists(base + "data.repository.remote.source.IDataSource", cl)
            val settingCls = XposedHelpers.findClassIfExists(base + "data.model.SettingInfo", cl)
            if (repoCls == null || dsCls == null) return

            XposedBridge.hookAllMethods(injCls, "provideRemoteRepository", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result != null) return
                    val ctx = param.args.firstOrNull() as? Context ?: return
                    try {
                        val defaultSetting = try {
                            settingCls?.let { XposedHelpers.newInstance(it, 0, 0, 0, emptyList<Any>()) }
                        } catch (_: Throwable) { null }
                        val proxy = Proxy.newProxyInstance(cl, arrayOf(dsCls)) { _, method, _ ->
                            when (method.name) {
                                "getCurrentVersion" -> 1
                                "getSpecVersion" -> 0
                                "getCompleteItemCount" -> xiaomiTodos.count { it.optInt("is_finish", 0) != 0 }
                                "getImageBase64" -> ""
                                "getSettingInfo" -> defaultSetting
                                "insert", "update", "delete" -> false
                                "getAllSpace", "getAllConditionPreset", "getSyncItem", "get" -> emptyList<Any>()
                                else -> when (method.returnType) {
                                    Boolean::class.javaPrimitiveType, Boolean::class.java -> false
                                    Int::class.javaPrimitiveType, Int::class.java -> 0
                                    Long::class.javaPrimitiveType, Long::class.java -> 0L
                                    String::class.java -> ""
                                    List::class.java -> emptyList<Any>()
                                    else -> null
                                }
                            }
                        }
                        param.result = XposedHelpers.newInstance(repoCls, ctx, proxy)
                    } catch (_: Throwable) {}
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookReminderBridge failed: $t")
        }
    }

    // ==================== GMS R8 DataItem 工具 ====================
    private fun putGmsDataMap(ctx: Context, cl: ClassLoader, path: String, fill: (Any) -> Unit) {
        val fCls = XposedHelpers.findClassIfExists("com.google.android.gms.wearable.F", cl) ?: return
        val jCls = XposedHelpers.findClassIfExists("com.google.android.gms.wearable.J", cl) ?: return
        val reqMap = XposedHelpers.callStaticMethod(fCls, "b", path)
        val dm = XposedHelpers.getObjectField(reqMap, "b")
        fill(dm)
        XposedHelpers.callMethod(reqMap, "d")
        val putReq = XposedHelpers.callMethod(reqMap, "a")
        try { XposedHelpers.setLongField(putReq, "d", 0L) } catch (_: Throwable) {}
        val dataClient = XposedHelpers.callStaticMethod(jCls, "c", ctx)
        XposedHelpers.callMethod(dataClient, "l", putReq)
    }

    private fun gzipBytes(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }
}
