package dev.watchcontact.phone.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import dev.watchcontact.phone.R
import dev.watchcontact.phone.hook.PhoneHookContracts
import java.io.File
import java.io.FileOutputStream

/**
 * 手机端跨进程同步状态桥 ContentProvider（authority = dev.watchcontact.phone.state）：
 * 供小米互联服务（MiConnectFusionHook）、小米运动健康（DeviceProvider）与 HyperOS 桌面电量小组件
 * 在冷启动时同步拉取三星手表的在线状态、MAC、名称与实时电量。
 */
class PhoneStateProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context?.applicationContext ?: return Bundle()
        if (method == METHOD_CAM_CMD_PUT) {
            val seq = camCmdSeq.incrementAndGet()
            lastCamAction = arg.orEmpty()
            lastCamArg = extras?.getString("arg").orEmpty()
            lastCamAt = System.currentTimeMillis()
            try {
                ctx.contentResolver.notifyChange(URI_CAMERA_CMD, null)
            } catch (_: Throwable) {}
            return Bundle().apply { putLong("seq", seq) }
        }
        if (method == METHOD_CAM_CMD_GET) {
            return Bundle().apply {
                putLong("seq", camCmdSeq.get())
                putString("action", lastCamAction)
                putString("arg", lastCamArg)
                putLong("time", lastCamAt)
            }
        }
        if (method == METHOD_FIND_WATCH) {
            val start = arg != "stop"
            try { PhoneLinkService.start(ctx) } catch (_: Throwable) {}
            val sent = PhoneLinkHub.sendFindWatch(start)
            return Bundle().apply {
                putBoolean("sent", sent)
                putBoolean("connected", PhoneLinkHub.watchConnected)
            }
        }
        if (method == METHOD_READ_XIAOMI_WEATHER) {
            return readXiaomiWeatherBundle(ctx)
        }
        if (method != PhoneHookContracts.METHOD_GET_WATCH_STATE) return Bundle()
        val p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val updatedAt = p.getLong(KEY_UPDATED_AT, 0L)
        val fresh = (System.currentTimeMillis() - updatedAt) < CACHE_TTL_MS
        val liveConnected = PhoneLinkHub.watchConnected
        val liveBattery = PhoneLinkHub.lastWatchBattery
        val online = liveConnected || (p.getBoolean(PhoneHookContracts.EXTRA_ONLINE, false) && fresh)
        val battery = when {
            liveConnected && liveBattery in 0..100 -> liveBattery
            online -> p.getInt(PhoneHookContracts.EXTRA_BATTERY, -1)
            else -> -1
        }
        return Bundle().apply {
            putBoolean(PhoneHookContracts.EXTRA_ONLINE, online)
            putString(PhoneHookContracts.EXTRA_DID, p.getString(PhoneHookContracts.EXTRA_DID, "").orEmpty())
            putString(PhoneHookContracts.EXTRA_NAME, p.getString(PhoneHookContracts.EXTRA_NAME, "Galaxy Watch").orEmpty())
            putString(PhoneHookContracts.EXTRA_MAC, p.getString(PhoneHookContracts.EXTRA_MAC, "").orEmpty())
            putInt(PhoneHookContracts.EXTRA_BATTERY, battery)
            putBoolean(PhoneHookContracts.EXTRA_CHARGING, p.getBoolean(PhoneHookContracts.EXTRA_CHARGING, false))
            putBoolean("watch_unlock_enabled", p.getBoolean("watch_unlock_enabled", true))
            putLong(KEY_UPDATED_AT, updatedAt)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? =
        if (uri.path?.endsWith("watch_icon.webp") == true) "image/webp" else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (uri.path?.endsWith("watch_icon.webp") != true) return null
        val ctx = context?.applicationContext ?: return null
        return try {
            val out = File(ctx.cacheDir, "watch_icon.webp")
            if (!out.exists() || out.length() == 0L) {
                ctx.resources.openRawResource(R.drawable.ic_galaxy_watch7_hero).use { input ->
                    FileOutputStream(out).use { fos -> input.copyTo(fos) }
                }
            }
            ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Throwable) {
            null
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val PREFS_NAME = "gw_phone_watch_state"
        const val METHOD_CAM_CMD_PUT = "camera_cmd_put"
        const val METHOD_CAM_CMD_GET = "camera_cmd_get"
        val URI_STATE: Uri = Uri.parse("content://dev.watchcontact.phone.state")
        val URI_CAMERA_CMD: Uri = Uri.parse("content://dev.watchcontact.phone.state/camera_cmd")
        private val camCmdSeq = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile private var lastCamAction: String = ""
        @Volatile private var lastCamArg: String = ""
        @Volatile private var lastCamAt: Long = 0L
        private const val KEY_UPDATED_AT = "updated_at"
        private const val CACHE_TTL_MS = 60 * 60 * 1000L

        @Suppress("DEPRECATION")
        private fun openWorldPrefs(context: Context) = try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }

        fun saveWatchState(
            context: Context,
            online: Boolean,
            did: String,
            name: String,
            mac: String,
            battery: Int,
            charging: Boolean
        ) {
            openWorldPrefs(context).edit()
                .putBoolean(PhoneHookContracts.EXTRA_ONLINE, online)
                .putString(PhoneHookContracts.EXTRA_DID, did)
                .putString(PhoneHookContracts.EXTRA_NAME, name)
                .putString(PhoneHookContracts.EXTRA_MAC, mac)
                .putInt(PhoneHookContracts.EXTRA_BATTERY, battery)
                .putBoolean(PhoneHookContracts.EXTRA_CHARGING, charging)
                .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                .commit()
        }

        fun touchHeartbeat(context: Context) {
            openWorldPrefs(context).edit()
                .putBoolean(PhoneHookContracts.EXTRA_ONLINE, true)
                .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                .commit()
        }

        fun isWatchUnlockEnabled(context: Context): Boolean =
            openWorldPrefs(context).getBoolean("watch_unlock_enabled", true)

        fun setWatchUnlockEnabled(context: Context, enabled: Boolean) {
            openWorldPrefs(context).edit()
                .putBoolean("watch_unlock_enabled", enabled)
                .commit()
        }

        const val KEY_SUPER_ISLAND = "feat_super_island"
        const val METHOD_FIND_WATCH = "find_watch"
        const val METHOD_READ_XIAOMI_WEATHER = "read_xiaomi_weather"
        const val KEY_DND_SYNC = "feat_dnd_sync"
        const val KEY_ALARM_SYNC = "feat_alarm_sync"
        const val KEY_CONNECT_POPUP = "feat_connect_popup"

        fun readXiaomiWeatherBundle(ctx: Context): Bundle {
            val out = Bundle()
            try {
                val tmpDb = File(ctx.cacheDir, "xiaomi_weather_copy.db")
                val uid = android.os.Process.myUid()
                val cmd = "cp /data/user_de/0/com.miui.weather2/databases/weather.db ${tmpDb.absolutePath} 2>/dev/null; " +
                    "cp /data/user_de/0/com.miui.weather2/databases/weather.db-wal ${tmpDb.absolutePath}-wal 2>/dev/null; " +
                    "cp /data/user_de/0/com.miui.weather2/databases/weather.db-shm ${tmpDb.absolutePath}-shm 2>/dev/null; " +
                    "chown $uid:$uid ${tmpDb.absolutePath} ${tmpDb.absolutePath}-wal ${tmpDb.absolutePath}-shm 2>/dev/null; " +
                    "chmod 644 ${tmpDb.absolutePath} ${tmpDb.absolutePath}-wal ${tmpDb.absolutePath}-shm 2>/dev/null"
                val suBin = if (File("/system/bin/su").exists()) "/system/bin/su" else "su"
                Runtime.getRuntime().exec(arrayOf(suBin, "-c", cmd)).waitFor()
                if (!tmpDb.exists() || tmpDb.length() <= 0L) return out

                val cities = ArrayList<Triple<String, String, Int>>()
                val rawByCity = HashMap<String, String>()
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    tmpDb.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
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
                if (cities.isEmpty()) return out
                val now = System.currentTimeMillis()
                val weathers = org.json.JSONArray()
                val fpBuilder = StringBuilder()
                val isDay = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) in 6..18
                for ((posId, cityName, prio) in cities) {
                    val rawStr = rawByCity[posId] ?: continue
                    val root = try { org.json.JSONObject(rawStr) } catch (_: Throwable) { continue }
                    val cur = root.optJSONObject("current") ?: continue
                    val temp = cur.optJSONObject("temperature")?.optString("value")?.toDoubleOrNull() ?: continue
                    val feels = cur.optJSONObject("feelsLike")?.optString("value")?.toDoubleOrNull() ?: temp
                    val code = cur.optString("weather", "0").toIntOrNull() ?: 0
                    val (internalCode, dayIcon, nightIcon) = mapXiaomiWeatherCode(code)
                    val weatherText = mapXiaomiWeatherText(code)
                    val dailyTemps = root.optJSONObject("forecastDaily")?.optJSONObject("temperature")?.optJSONArray("value")
                    val dailyWeathers = root.optJSONObject("forecastDaily")?.optJSONObject("weather")?.optJSONArray("value")
                    val todayObj = dailyTemps?.optJSONObject(0)
                    val hi = todayObj?.optString("from")?.toDoubleOrNull() ?: (temp + 3.0)
                    val lo = todayObj?.optString("to")?.toDoubleOrNull() ?: (temp - 3.0)
                    fpBuilder.append(posId).append(':').append(cityName).append(':').append(temp).append(':').append(code).append('|')
                    val loc = org.json.JSONObject().apply {
                        put("key", if (prio == 0) "cityId:current" else "xiaomi:$posId")
                        put("id", posId)
                        put("cityName", cityName)
                        put("priority", prio)
                        put("updateTime", now)
                    }
                    val obs = org.json.JSONObject().apply {
                        put("time", org.json.JSONObject().apply {
                            put("epochTime", now)
                            put("publishTime", now)
                            put("updateTime", now)
                            put("timeZone", java.util.TimeZone.getDefault().id)
                            put("isDayOrNight", if (isDay) 1 else 2)
                        })
                        put("condition", org.json.JSONObject().apply {
                            put("externalCode", code)
                            put("internalCode", internalCode)
                            put("iconNum", if (isDay) dayIcon else nightIcon)
                            put("weatherText", weatherText)
                            put("temp", temp)
                            put("maxTemp", maxOf(hi, lo))
                            put("minTemp", minOf(hi, lo))
                            put("feelsLikeTemp", feels)
                        })
                    }
                    val dailyArr = org.json.JSONArray()
                    val dayCount = minOf(dailyTemps?.length() ?: 0, 7)
                    val dayStartCal = java.util.Calendar.getInstance().apply {
                        set(java.util.Calendar.HOUR_OF_DAY, 0)
                        set(java.util.Calendar.MINUTE, 0)
                        set(java.util.Calendar.SECOND, 0)
                        set(java.util.Calendar.MILLISECOND, 0)
                    }
                    for (dIdx in 0 until dayCount) {
                        val tObj = dailyTemps?.optJSONObject(dIdx) ?: continue
                        val dHi = tObj.optString("from").toDoubleOrNull() ?: continue
                        val dLo = tObj.optString("to").toDoubleOrNull() ?: continue
                        val wObj = dailyWeathers?.optJSONObject(dIdx)
                        val dCode = wObj?.optString("from")?.toIntOrNull() ?: code
                        val nCode = wObj?.optString("to")?.toIntOrNull() ?: dCode
                        val (dInt, dDayIcon, _) = mapXiaomiWeatherCode(dCode)
                        val (nInt, _, nNightIcon) = mapXiaomiWeatherCode(nCode)
                        val dayEpoch = dayStartCal.timeInMillis + dIdx * 86_400_000L
                        dailyArr.put(org.json.JSONObject().apply {
                            put("time", org.json.JSONObject().apply {
                                put("epochTime", dayEpoch)
                                put("timeZone", java.util.TimeZone.getDefault().id)
                                put("isDayOrNight", 1)
                            })
                            put("dayCondition", org.json.JSONObject().apply {
                                put("externalCode", dCode)
                                put("internalCode", dInt)
                                put("iconNum", dDayIcon)
                                put("weatherText", mapXiaomiWeatherText(dCode))
                                put("maxTemp", maxOf(dHi, dLo))
                                put("minTemp", minOf(dHi, dLo))
                            })
                            put("nightCondition", org.json.JSONObject().apply {
                                put("externalCode", nCode)
                                put("internalCode", nInt)
                                put("iconNum", nNightIcon)
                                put("weatherText", mapXiaomiWeatherText(nCode))
                                put("maxTemp", maxOf(dHi, dLo))
                                put("minTemp", minOf(dHi, dLo))
                            })
                        })
                    }
                    weathers.put(org.json.JSONObject().apply {
                        put("location", loc)
                        put("providerName", "Xiaomi Weather")
                        put("currentObservation", obs)
                        put("hourlyObservations", org.json.JSONArray())
                        put("dailyObservations", dailyArr)
                    })
                }
                if (weathers.length() > 0) {
                    val payload = org.json.JSONObject().apply {
                        put("weathers", weathers)
                        put("timeStamp", now)
                    }.toString()
                    out.putString("weather_json", payload)
                    out.putString("fingerprint", fpBuilder.toString())
                    out.putInt("city_count", weathers.length())
                }
            } catch (_: Throwable) {}
            return out
        }

        private fun mapXiaomiWeatherCode(code: Int): Triple<Int, Int, Int> = when (code) {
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

        private fun mapXiaomiWeatherText(code: Int): String = when (code) {
            0 -> "晴"
            1 -> "多云"
            2 -> "阴"
            3, 24 -> "阵雨"
            4, 5, 6, 9 -> "雷阵雨"
            7 -> "雨夹雪"
            8 -> "雨"
            10, 11 -> "强降雨"
            12 -> "小雪"
            13, 15 -> "雪"
            14, 17 -> "大雪"
            16 -> "冻雨"
            18, 19, 20, 21, 23 -> "雾"
            22, 25 -> "霾"
            else -> "多云"
        }

        /** 直接通过 Root 读取小米时钟 alarms.db 并转为三星手表 WearBridge.alarmJson 精确格式 */
        fun readXiaomiAlarmsJson(ctx: Context): String {
            val outArr = org.json.JSONArray()
            try {
                val tmpDb = File(ctx.cacheDir, "xiaomi_alarms_copy.db")
                val uid = android.os.Process.myUid()
                val suBin = if (File("/system/bin/su").exists()) "/system/bin/su" else "su"
                val cmd = "for p in /data/user_de/0/com.android.deskclock/databases/alarms.db /data/data/com.android.deskclock/databases/alarms.db; do " +
                    "if [ -f \"\$p\" ]; then cp \"\$p\" ${tmpDb.absolutePath}; cp \"\${p}-wal\" ${tmpDb.absolutePath}-wal 2>/dev/null; cp \"\${p}-shm\" ${tmpDb.absolutePath}-shm 2>/dev/null; break; fi; done; " +
                    "chown $uid:$uid ${tmpDb.absolutePath}* 2>/dev/null; chmod 644 ${tmpDb.absolutePath}* 2>/dev/null"
                Runtime.getRuntime().exec(arrayOf(suBin, "-c", cmd)).waitFor()
                if (!tmpDb.exists() || tmpDb.length() <= 0L) return "[]"
                val now = System.currentTimeMillis()
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    tmpDb.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                )
                db.use { d ->
                    d.rawQuery("SELECT _id, hour, minutes, daysofweek, alarmtime, enabled, message FROM alarms WHERE type=0 ORDER BY _id ASC", null).use { c ->
                        var orderIdx = 0
                        while (c.moveToNext()) {
                            val id = c.getInt(0)
                            val hour = c.getInt(1)
                            val minute = c.getInt(2)
                            val daysMask = c.getInt(3)
                            val alarmTimeMs = c.getLong(4)
                            val enabled = c.getInt(5)
                            val label = c.getString(6).orEmpty()
                            val watchId = 1_650_000_000 + (id and 0xFFFF)
                            var samDays = 0
                            if ((daysMask and (1 shl 6)) != 0) samDays = samDays or (1 shl 28) // Sun
                            if ((daysMask and (1 shl 0)) != 0) samDays = samDays or (1 shl 24) // Mon
                            if ((daysMask and (1 shl 1)) != 0) samDays = samDays or (1 shl 20) // Tue
                            if ((daysMask and (1 shl 2)) != 0) samDays = samDays or (1 shl 16) // Wed
                            if ((daysMask and (1 shl 3)) != 0) samDays = samDays or (1 shl 12) // Thu
                            if ((daysMask and (1 shl 4)) != 0) samDays = samDays or (1 shl 8)  // Fri
                            if ((daysMask and (1 shl 5)) != 0) samDays = samDays or (1 shl 4)  // Sat
                            val rep = if (samDays != 0) (samDays or 5) else 0
                            outArr.put(org.json.JSONObject().apply {
                                put("id", watchId)
                                put("alarmName", label)
                                put("alarmTime", hour * 100 + minute)
                                put("bedAlarmTime", 0)
                                put("active", if (enabled != 0) 1 else 0)
                                put("snz", true)
                                put("alertTime", if (alarmTimeMs > 0L) alarmTimeMs else now)
                                put("snzDuration", 1)
                                put("snzRepeat", 2)
                                put("snzCount", 0)
                                put("alarmSoundType", 2)
                                put("dailyBr", 0)
                                put("rep", rep)
                                put("order", orderIdx++)
                                put("currentTime", now)
                                put("group_id", 0)
                            })
                        }
                    }
                }
            } catch (_: Throwable) {}
            return outArr.toString()
        }

        fun isFeatureEnabled(context: Context, key: String, default: Boolean = true): Boolean =
            openWorldPrefs(context).getBoolean(key, default)

        fun setFeatureEnabled(context: Context, key: String, enabled: Boolean) {
            openWorldPrefs(context).edit().putBoolean(key, enabled).commit()
        }

        private const val KEY_LAST_CONNECT_POPUP_AT = "last_connect_popup_at"

        fun getLastConnectPopupAt(context: Context): Long =
            openWorldPrefs(context).getLong(KEY_LAST_CONNECT_POPUP_AT, 0L)

        fun setLastConnectPopupAt(context: Context, ts: Long) {
            openWorldPrefs(context).edit().putLong(KEY_LAST_CONNECT_POPUP_AT, ts).commit()
        }
    }
}
