package dev.watchcontact.phone.hook

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * 小米系统 App 侧数据源与控制执行 Hook（移植自 WatchSync v0.82.0）：
 * - com.miui.weather2：暴露小米天气原始 JSON 并转为三星手表 WeatherPayload 格式
 * - com.android.deskclock：同步小米时钟闹钟/计时器响铃并响应手表端贪睡/关闭
 * - com.xiaomi.bluetooth：采集小米耳机电量/佩戴/降噪状态并响应手表 BudsController 降噪切换
 * - com.miui.notes：监听小米笔记待办变更并同步给手表插件
 */
object XiaomiAppsBridgeHook {

    private const val TAG = "GWContact/XiaomiAppsBridge"
    const val METHOD_READ_WEATHER = "dev.watchcontact.read_xiaomi_weather"

    val TARGET_PACKAGES = setOf(
        "com.miui.weather2",
        "com.android.deskclock",
        "com.xiaomi.bluetooth",
        "com.miui.notes"
    )

    @Volatile private var headsetBinderRef: WeakReference<Any>? = null
    @Volatile private var btCtxRef: WeakReference<Context>? = null
    @Volatile private var deskCtxRef: WeakReference<Context>? = null
    private val lastBudsState = HashMap<String, JSONObject>()

    fun handle(lpparam: LoadPackageParam) {
        when (lpparam.packageName) {
            "com.miui.weather2" -> hookXiaomiWeather(lpparam.classLoader)
            "com.android.deskclock" -> hookXiaomiClock(lpparam.classLoader)
            "com.xiaomi.bluetooth" -> hookXiaomiBuds(lpparam.classLoader)
            "com.miui.notes" -> hookXiaomiNotes()
        }
    }

    // ==================== 1. 小米天气（com.miui.weather2） ====================
    private fun hookXiaomiWeather(cl: ClassLoader) {
        // WeatherProvider 未覆写 ContentProvider.call，必须直接 Hook 父类 ContentProvider.call 才能拦到！
        XposedBridge.hookAllMethods(ContentProvider::class.java, "call", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val method = param.args.firstOrNull { it is String && it == METHOD_READ_WEATHER } as? String ?: return
                if (method != METHOD_READ_WEATHER) return
                val cp = param.thisObject as? ContentProvider ?: return
                val ctx = cp.context ?: return
                try {
                    val json = buildSamsungWeatherPayload(ctx)
                    if (json != null) {
                        val cityCount = try { JSONObject(json).optJSONArray("weathers")?.length() ?: 0 } catch (_: Throwable) { 0 }
                        param.result = Bundle().apply {
                            putString("weather_json", json)
                            putInt("city_count", cityCount)
                            putString("fingerprint", "${cityCount}_${json.hashCode()}")
                        }
                    }
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG read Xiaomi weather failed: $t")
                }
            }
        })
        XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val app = param.thisObject as? Application ?: return
                Handler(Looper.getMainLooper()).postDelayed({
                    Thread({
                        try {
                            val json = buildSamsungWeatherPayload(app) ?: return@Thread
                            val cityCount = try { JSONObject(json).optJSONArray("weathers")?.length() ?: 0 } catch (_: Throwable) { 0 }
                            for (pkg in WatchSyncPluginHook.TARGET_PACKAGES) {
                                app.sendBroadcast(Intent(WatchSyncExtrasHook.ACTION_WEATHER_PUSH).apply {
                                    setPackage(pkg)
                                    putExtra("weather_json", json)
                                    putExtra("city_count", cityCount)
                                })
                            }
                            XposedBridge.log("$TAG XiaomiWeather pushed $cityCount cities to watch7plugin")
                        } catch (_: Throwable) {}
                    }, "GWContact-WeatherPush").start()
                }, 3000L)
            }
        })
        XposedBridge.log("$TAG XiaomiWeather hook armed")
    }

    private fun buildSamsungWeatherPayload(ctx: Context): String? {
        val cities = ArrayList<Triple<String, String, Int>>() // posID, name, position
        val rawByCity = HashMap<String, String>()
        try {
            ctx.contentResolver.query(
                Uri.parse("content://weather/selected_city"),
                arrayOf("posID", "name", "position", "flag"),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: ""
                    val pos = c.getInt(2)
                    cities.add(Triple(id, name, pos))
                }
            }
            ctx.contentResolver.query(
                Uri.parse("content://weather/raw"),
                arrayOf("city_id", "data1"),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val cid = c.getString(0) ?: continue
                    val data = c.getString(1) ?: continue
                    rawByCity[cid] = data
                }
            }
        } catch (_: Throwable) {}

        // HyperOS 4 兜底：直接只读打开 com.miui.weather2 自有 user_de weather.db (selectedcity + raw)
        if (cities.isEmpty()) {
            try {
                val dbFile = java.io.File("/data/user_de/0/com.miui.weather2/databases/weather.db")
                if (dbFile.exists() && dbFile.canRead()) {
                    val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                        dbFile.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                    )
                    db.use { d ->
                        d.rawQuery("SELECT posID, name, position FROM selectedcity ORDER BY position ASC", null).use { c ->
                            while (c.moveToNext()) {
                                val id = c.getString(0) ?: continue
                                val name = c.getString(1) ?: ""
                                val pos = c.getInt(2)
                                cities.add(Triple(id, name, pos))
                            }
                        }
                        d.rawQuery("SELECT city_id, data1 FROM raw", null).use { c ->
                            while (c.moveToNext()) {
                                val cid = c.getString(0) ?: continue
                                val data = c.getString(1) ?: continue
                                rawByCity[cid] = data
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG direct weather.db fallback failed: $t")
            }
        }
        if (cities.isEmpty()) return null
        val now = System.currentTimeMillis()
        val weathers = JSONArray()
        for ((posId, cityName, prio) in cities) {
            val rawStr = rawByCity[posId] ?: continue
            val root = try { JSONObject(rawStr) } catch (_: Throwable) { continue }
            val cur = root.optJSONObject("current") ?: continue
            val temp = cur.optJSONObject("temperature")?.optString("value")?.toDoubleOrNull() ?: continue
            val feels = cur.optJSONObject("feelsLike")?.optString("value")?.toDoubleOrNull() ?: temp
            val code = cur.optString("weather", "0").toIntOrNull() ?: 0
            val (internalCode, dayIcon, nightIcon) = mapWeatherCode(code)
            val isDay = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) in 6..18
            val dailyTemps = root.optJSONObject("forecastDaily")?.optJSONObject("temperature")?.optJSONArray("value")
            val todayObj = dailyTemps?.optJSONObject(0)
            val maxTemp = todayObj?.optString("from")?.toDoubleOrNull() ?: (temp + 3.0)
            val minTemp = todayObj?.optString("to")?.toDoubleOrNull() ?: (temp - 3.0)
            val loc = JSONObject().apply {
                put("key", if (prio == 0) "cityId:current" else "xiaomi:$posId")
                put("id", posId)
                put("cityName", cityName)
                put("priority", prio)
                put("updateTime", now)
            }
            val obs = JSONObject().apply {
                put("time", JSONObject().apply {
                    put("epochTime", now)
                    put("publishTime", now)
                    put("updateTime", now)
                    put("timeZone", java.util.TimeZone.getDefault().id)
                    put("isDayOrNight", if (isDay) 1 else 2)
                })
                put("condition", JSONObject().apply {
                    put("externalCode", code)
                    put("internalCode", internalCode)
                    put("iconNum", if (isDay) dayIcon else nightIcon)
                    put("weatherText", "")
                    put("temp", temp)
                    put("maxTemp", maxOf(maxTemp, minTemp))
                    put("minTemp", minOf(maxTemp, minTemp))
                    put("feelsLikeTemp", feels)
                })
            }
            weathers.put(JSONObject().apply {
                put("location", loc)
                put("providerName", "Xiaomi Weather")
                put("currentObservation", obs)
                put("hourlyObservations", JSONArray())
                put("dailyObservations", JSONArray())
            })
        }
        if (weathers.length() == 0) return null
        return JSONObject().apply {
            put("weathers", weathers)
            put("timeStamp", now)
        }.toString()
    }

    private fun mapWeatherCode(code: Int): Triple<Int, Int, Int> = when (code) {
        0 -> Triple(0, 0, 1)
        1 -> Triple(1, 2, 3)
        2 -> Triple(2, 4, 4)
        3, 24 -> Triple(3, 5, 5)
        4, 5, 6, 9 -> Triple(21, 20, 20)
        7 -> Triple(8, 9, 9)
        8 -> Triple(5, 7, 7)
        10, 11 -> Triple(4, 6, 6)
        12 -> Triple(15, 14, 14)
        13, 15 -> Triple(28, 27, 27)
        14, 17 -> Triple(11, 11, 11)
        16 -> Triple(13, 13, 13)
        18, 19, 20, 21, 23 -> Triple(22, 21, 21)
        22, 25 -> Triple(16, 15, 15)
        else -> Triple(1, 2, 3)
    }

    // ==================== 2. 小米时钟（com.android.deskclock） ====================
    private fun hookXiaomiClock(cl: ClassLoader) {
        XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val app = param.thisObject as? Application ?: return
                deskCtxRef = WeakReference(app)
                val rx = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val path = intent.getStringExtra("path") ?: return
                        handleWatchClockCmd(app, cl, path)
                    }
                }
                val f = IntentFilter(WatchSyncExtrasHook.ACTION_CLOCK_CMD)
                try {
                    if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(rx, f, Context.RECEIVER_EXPORTED)
                    else @Suppress("DEPRECATION") app.registerReceiver(rx, f)
                } catch (_: Throwable) {}

                // 监听小米时钟闹钟数据库变更，实时同步“手机闹钟”列表到三星手表时钟
                val h = Handler(Looper.getMainLooper())
                val alarmUri = Uri.parse("content://com.android.deskclock/alarm")
                val syncAlarms = {
                    Thread({ syncXiaomiAlarmListToPlugin(app) }, "GWContact-AlarmList").start()
                }
                try {
                    app.contentResolver.registerContentObserver(
                        alarmUri,
                        true,
                        object : ContentObserver(h) {
                            override fun onChange(selfChange: Boolean) {
                                syncAlarms()
                            }
                        }
                    )
                } catch (_: Throwable) {}
                h.postDelayed({ syncAlarms() }, 3500L)
            }
        })

        val svcCls = XposedHelpers.findClassIfExists("com.android.deskclock.alarm.alert.AlarmService", cl)
        if (svcCls != null) {
            XposedBridge.hookAllMethods(svcCls, "play", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val alarm = param.args.firstOrNull() ?: return
                    val id = try { XposedHelpers.getIntField(alarm, "id") } catch (_: Throwable) { 0 }
                    val label = try { XposedHelpers.getObjectField(alarm, "label") as? String } catch (_: Throwable) { "" }.orEmpty()
                    if (id == -2) {
                        val payload = JSONObject().apply {
                            put("inputTimerMillis", 60_000L)
                            put("onGoingTimerName", label.ifBlank { "计时器" })
                            put("currentTime", System.currentTimeMillis())
                            put("completedTimers", 1)
                            put("wearingState", true)
                        }.toString()
                        broadcastToPlugin(deskCtxRef?.get(), WatchSyncExtrasHook.ACTION_CLOCK_EVENT, "timer_started", payload)
                    } else {
                        val watchId = 1_650_000_000 + (id and 0xFFFF)
                        val item = JSONObject().apply {
                            put("id", watchId)
                            put("alarmName", label.ifBlank { "小米闹钟" })
                            put("active", 1)
                            put("currentTime", System.currentTimeMillis())
                        }
                        val payload = JSONObject().apply {
                            put("alarmItem", item)
                            put("wearingState", true)
                        }.toString()
                        broadcastToPlugin(deskCtxRef?.get(), WatchSyncExtrasHook.ACTION_CLOCK_EVENT, "alarm_started", payload)
                    }
                }
            })
            XposedBridge.hookAllMethods(svcCls, "onDestroy", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val stopJson = JSONObject().apply {
                        put("msgId", "alarm-alert-ind")
                        put("id", 1_650_000_000)
                    }.toString()
                    broadcastToPlugin(deskCtxRef?.get(), WatchSyncExtrasHook.ACTION_CLOCK_EVENT, "alarm_stopped", stopJson)
                    broadcastToPlugin(deskCtxRef?.get(), WatchSyncExtrasHook.ACTION_CLOCK_EVENT, "timer_stopped", "")
                }
            })
        }
        XposedBridge.log("$TAG XiaomiClock hook armed")
    }

    private fun syncXiaomiAlarmListToPlugin(ctx: Context) {
        try {
            val uri = Uri.parse("content://com.android.deskclock/alarm")
            val cols = arrayOf("_id", "hour", "minutes", "daysofweek", "alarmtime", "enabled", "message")
            var count = 0
            ctx.contentResolver.query(uri, cols, "type=0", null, "_id ASC")?.use { c ->
                val now = System.currentTimeMillis()
                while (c.moveToNext()) {
                    val id = c.getInt(0)
                    val hour = c.getInt(1)
                    val minute = c.getInt(2)
                    val daysMask = c.getInt(3)
                    val alarmTime = c.getLong(4)
                    val enabled = c.getInt(5)
                    val label = c.getString(6).orEmpty()
                    val watchId = 1_650_000_000 + (id and 0xFFFF)
                    val alarmTimeInt = hour * 100 + minute
                    // 转换小米 daysofweek (bit0=Mon..bit6=Sun) -> 三星 repeatType (Sun=1..Sat=7 的 16 进制位掩码)
                    var samDays = 0
                    if ((daysMask and (1 shl 6)) != 0) samDays = samDays or (1 shl 28) // Sun
                    if ((daysMask and (1 shl 0)) != 0) samDays = samDays or (1 shl 24) // Mon
                    if ((daysMask and (1 shl 1)) != 0) samDays = samDays or (1 shl 20) // Tue
                    if ((daysMask and (1 shl 2)) != 0) samDays = samDays or (1 shl 16) // Wed
                    if ((daysMask and (1 shl 3)) != 0) samDays = samDays or (1 shl 12) // Thu
                    if ((daysMask and (1 shl 4)) != 0) samDays = samDays or (1 shl 8)  // Fri
                    if ((daysMask and (1 shl 5)) != 0) samDays = samDays or (1 shl 4)  // Sat
                    val item = JSONObject().apply {
                        put("id", watchId)
                        put("alarmTime", alarmTime)
                        put("alarmTimeInt", alarmTimeInt)
                        put("repeatType", if (samDays != 0) (samDays or 5) else 0)
                        put("active", if (enabled != 0) 1 else 0)
                        put("alarmName", label)
                        put("snoozeActivate", true)
                        put("snoozeDuration", 1)
                        put("snoozeRepeat", 2)
                        put("currentTime", now)
                    }
                    for (pkg in WatchSyncPluginHook.TARGET_PACKAGES) {
                        try {
                            ctx.sendBroadcast(Intent(WatchSyncExtrasHook.ACTION_CLOCK_EVENT).apply {
                                setPackage(pkg)
                                putExtra("kind", "alarm_item")
                                putExtra("watch_id", watchId)
                                putExtra("payload", item.toString())
                            })
                        } catch (_: Throwable) {}
                    }
                    count++
                }
            }
            if (count > 0) {
                XposedBridge.log("$TAG synced $count Xiaomi phone alarms -> Watch Clock")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG syncXiaomiAlarmListToPlugin failed: $t")
        }
    }

    private fun handleWatchClockCmd(ctx: Context, cl: ClassLoader, path: String) {
        try {
            val helperCls = XposedHelpers.findClassIfExists("com.android.deskclock.util.AlarmHelper", cl) ?: return
            val svcCls = XposedHelpers.findClassIfExists("com.android.deskclock.alarm.alert.AlarmService", cl)
            val curAlarm = svcCls?.let { try { XposedHelpers.callStaticMethod(it, "getCurrentAlarm") } catch (_: Throwable) { null } }
            when (path) {
                "/w_alarm/dismiss" -> {
                    if (curAlarm != null) XposedHelpers.callStaticMethod(helperCls, "dismissAlarm", ctx, curAlarm)
                    XposedHelpers.callStaticMethod(helperCls, "notifyToFinishAlertUI", ctx)
                }
                "/w_alarm/snooze" -> {
                    if (curAlarm != null) XposedHelpers.callStaticMethod(helperCls, "snoozeAlarm", ctx, curAlarm)
                    XposedHelpers.callStaticMethod(helperCls, "notifyToFinishAlertUI", ctx)
                }
                "/w_timer/dismiss" -> {
                    XposedHelpers.callStaticMethod(helperCls, "dismissTimer", ctx)
                    XposedHelpers.callStaticMethod(helperCls, "notifyToFinishAlertUI", ctx)
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG handleWatchClockCmd($path) failed: $t")
        }
    }

    // ==================== 3. 小米蓝牙耳机（com.xiaomi.bluetooth） ====================
    private fun hookXiaomiBuds(cl: ClassLoader) {
        val svcCls = XposedHelpers.findClassIfExists("com.android.bluetooth.ble.app.headset.BluetoothHeadsetService", cl)
        if (svcCls != null) {
            XposedBridge.hookAllMethods(svcCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ctx = (param.thisObject as? Context)?.applicationContext ?: return
                    btCtxRef = WeakReference(ctx)
                    val rx = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            val addr = intent.getStringExtra("address") ?: return
                            val anc = intent.getIntExtra("anc_mode", -1)
                            if (anc < 0) return
                            try {
                                val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
                                val dev = adapter?.getRemoteDevice(addr) ?: return
                                headsetBinderRef?.get()?.let { XposedHelpers.callMethod(it, "changeAncMode", anc, dev) }
                            } catch (_: Throwable) {}
                        }
                    }
                    val f = IntentFilter(WatchSyncExtrasHook.ACTION_BUDS_CMD)
                    try {
                        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_EXPORTED)
                        else @Suppress("DEPRECATION") ctx.registerReceiver(rx, f)
                    } catch (_: Throwable) {}
                }
            })
            XposedBridge.hookAllMethods(svcCls, "onBind", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    param.result?.let { headsetBinderRef = WeakReference(it) }
                }
            })
        }
        val fragCls = XposedHelpers.findClassIfExists("com.android.bluetooth.ble.app.headset.FragmentHandler", cl)
        if (fragCls != null) {
            XposedBridge.hookAllMethods(fragCls, "saveLastBattery", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val raw = param.args.getOrNull(0) as? String ?: return
                    val dev = param.args.getOrNull(1) as? BluetoothDevice ?: return
                    val addr = dev.address ?: return
                    val parts = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
                    val state = lastBudsState.getOrPut(addr) { JSONObject().put("address", addr).put("coupled", true).put("color", 0) }
                    if (parts.size >= 3) {
                        val l = parts[0] and 0x7F
                        val r = parts[1] and 0x7F
                        val c = parts[2] and 0x7F
                        state.put("battery_l", if (parts[0] == 255) -1 else l)
                        state.put("battery_r", if (parts[1] == 255) -1 else r)
                        state.put("battery_c", if (parts[2] == 255) -1 else c)
                    }
                    try { state.put("name", dev.name ?: "Xiaomi Buds") } catch (_: Throwable) {}
                    pushBudsToPlugin(state)
                }
            })
            XposedBridge.hookAllMethods(fragCls, "saveLastAnc", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val raw = param.args.getOrNull(0) as? String ?: return
                    val addr = param.args.getOrNull(1) as? String ?: return
                    val mode = when {
                        raw.startsWith("1") || raw.startsWith("01") -> 1
                        raw.startsWith("2") || raw.startsWith("02") -> 2
                        else -> 0
                    }
                    val state = lastBudsState.getOrPut(addr) { JSONObject().put("address", addr).put("coupled", true).put("color", 0) }
                    state.put("noise_controls", mode)
                    pushBudsToPlugin(state)
                }
            })
        }
        XposedBridge.log("$TAG XiaomiBuds hook armed")
    }

    private fun pushBudsToPlugin(dev: JSONObject) {
        val ctx = btCtxRef?.get() ?: return
        for (pkg in WatchSyncPluginHook.TARGET_PACKAGES) {
            try {
                ctx.sendBroadcast(Intent(WatchSyncExtrasHook.ACTION_BUDS_STATE).apply {
                    setPackage(pkg)
                    putExtra("device_json", dev.toString())
                })
            } catch (_: Throwable) {}
        }
    }

    // ==================== 4. 小米笔记待办（com.miui.notes） ====================
    private fun hookXiaomiNotes() {
        XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val app = param.thisObject as? Application ?: return
                val pushTodos = {
                    Thread({
                        try {
                            val arr = JSONArray()
                            app.contentResolver.query(
                                Uri.parse("content://com.miui.todo.provider/todo/private"),
                                arrayOf("id", "plain_text", "remind_time", "last_modified_time", "is_finish", "local_status"),
                                "hide_type = 0 AND list_type = 0 AND input_type = 0",
                                null, null
                            )?.use { c ->
                                while (c.moveToNext()) {
                                    arr.put(JSONObject().apply {
                                        put("id", c.getLong(0))
                                        put("text", c.getString(1) ?: "")
                                        put("remind_time", c.getLong(2))
                                        put("modified", c.getLong(3))
                                        put("is_finish", c.getInt(4))
                                        put("local_status", c.getInt(5))
                                    })
                                }
                            }
                            for (pkg in WatchSyncPluginHook.TARGET_PACKAGES) {
                                app.sendBroadcast(Intent(WatchSyncExtrasHook.ACTION_TODOS_UPDATE).apply {
                                    setPackage(pkg)
                                    putExtra("todos_json", arr.toString())
                                })
                            }
                        } catch (_: Throwable) {}
                    }, "GWContact-NotesTodos").start()
                }
                try {
                    app.contentResolver.registerContentObserver(
                        Uri.parse("content://com.miui.todo.provider/todo/private"),
                        true,
                        object : ContentObserver(Handler(Looper.getMainLooper())) {
                            override fun onChange(selfChange: Boolean) { pushTodos() }
                        }
                    )
                    pushTodos()
                } catch (_: Throwable) {}
            }
        })
        XposedBridge.log("$TAG XiaomiNotes hook armed")
    }

    private fun broadcastToPlugin(ctx: Context?, action: String, kind: String, payload: String) {
        if (ctx == null) return
        for (pkg in WatchSyncPluginHook.TARGET_PACKAGES) {
            try {
                ctx.sendBroadcast(Intent(action).apply {
                    setPackage(pkg)
                    putExtra("kind", kind)
                    putExtra("payload", payload)
                })
            } catch (_: Throwable) {}
        }
    }
}
