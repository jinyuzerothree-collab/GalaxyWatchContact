package dev.watchcontact.phone.service

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

/**
 * 直连 SroutineSpoofer（content://com.samsung.android.app.routines.transport）的原生模式与日常程序同步桥：
 * - 实时读取 HyperModes（Settings.Global["pixel_routines_full_config"] / ["hypermodes_automations_config"]）；
 * - 若 HyperModes 尚未保存过配置，自动生成默认「睡眠 / 勿扰 / 影院 / 工作 / 驾驶」列表兜底，确保手表端立刻解除“请通过蓝牙连接”提示；
 * - 通过 GMS Wearable DataLayer（SroutineSpoofer）写入 /mode/settings/mirror-state、/mode/state/all、/mode/state/current、/updateAppSettings。
 */
object RoutinesTransportSync {

    private const val TAG = "GWContact/RoutinesSync"
    const val ACTION_WATCH_MODE_EVENT = "dev.watchcontact.phone.ACTION_WATCH_MODE_EVENT"
    private val TRANSPORT_URI: Uri = Uri.parse("content://com.samsung.android.app.routines.transport")
    private const val MODES_KEY = "pixel_routines_full_config"
    private const val ROUTINES_KEY = "hypermodes_automations_config"

    private const val PATH_MIRROR_STATE = "/mode/settings/mirror-state"
    private const val PATH_MODE_ALL = "/mode/state/all"
    private const val PATH_MODE_CURRENT = "/mode/state/current"
    private const val PATH_UPDATE_SETTINGS = "/updateAppSettings"
    private const val PATH_UPDATE_ROUTINES = "/updateRoutines"
    private const val PATH_ROUTINE_LIST = "/routine/routine-data-list"

    private const val SLEEP_MODE_ID = 100L
    private const val THEATER_MODE_ID = 105L

    private val started = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastFingerprint: String? = null

    fun start(context: Context) {
        val appCtx = context.applicationContext
        if (!started.compareAndSet(false, true)) {
            scheduleSync(appCtx, force = true)
            return
        }
        val obs = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                scheduleSync(appCtx, force = false)
            }
        }
        try {
            val cr = appCtx.contentResolver
            cr.registerContentObserver(Settings.Global.getUriFor(MODES_KEY), false, obs)
            cr.registerContentObserver(Settings.Global.getUriFor(ROUTINES_KEY), false, obs)
            cr.registerContentObserver(Settings.Global.getUriFor("zen_mode"), false, obs)
        } catch (t: Throwable) {
            Log.w(TAG, "registerContentObserver failed", t)
        }
        scheduleSync(appCtx, force = true)
        // 启动后 8 秒再补推一次，确保手表 GMS Wearable 通道就绪后立即收到
        mainHandler.postDelayed({ scheduleSync(appCtx, force = true) }, 8000L)
    }

    fun scheduleSync(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        worker.execute {
            try {
                syncNow(appCtx, force)
            } catch (t: Throwable) {
                Log.w(TAG, "syncNow failed: ${t.message}")
            }
        }
    }

    /**
     * 处理手表通过 SroutineSpoofer 发回的全部模式请求/状态切换：
     * - /mode/request/refresh-state-all & refresh-state-current：立即全量回推模式列表与当前状态；
     * - /mode/request/current & /mode/state/current & /mode/request/set-on-phone：
     *   解析目标模式 ID 与开关状态 -> 通知 HyperModes 同步开启/关闭 -> 立即回推 /mode/state/current 确认帧，
     *   确保手表端模式秒开/秒关不转圈，且手机端同步生效。
     */
    fun handleWatchModeEvent(context: Context, path: String, jsonText: String) {
        val appCtx = context.applicationContext
        worker.execute {
            try {
                if (path == "/mode/request/refresh-state-all" || path == "/mode/request/refresh-state-current") {
                    Log.i(TAG, "Watch requested mode refresh ($path) -> pushing full state")
                    syncNow(appCtx, force = true)
                    return@execute
                }
                if (jsonText.isBlank()) {
                    syncNow(appCtx, force = true)
                    return@execute
                }
                val obj = try { JSONObject(jsonText) } catch (_: Throwable) {
                    syncNow(appCtx, force = true)
                    return@execute
                }
                val watchId = obj.optString("id", obj.optString("mode_id", "")).trim()
                if (watchId.isBlank()) {
                    syncNow(appCtx, force = true)
                    return@execute
                }
                val active = when {
                    obj.has("is_running") -> obj.optBoolean("is_running", false)
                    obj.has("enable") -> obj.optBoolean("enable", false)
                    obj.has("active") -> obj.optBoolean("active", false)
                    path == "/mode/request/set-on-phone" -> true
                    else -> true
                }
                val cr = appCtx.contentResolver
                val rawModes = try { Settings.Global.getString(cr, MODES_KEY) } catch (_: Throwable) { null }
                val hyperModeId = resolveHyperModeId(rawModes, watchId)
                Log.i(TAG, "Watch->Phone mode event path=$path watchId=$watchId -> hyperModeId=$hyperModeId active=$active")

                if (hyperModeId != null) {
                    // 1. 优先通过 HyperModesBridgeHook 直接在 HyperModes 进程内调用 ModeControlBridge.activateMode / deactivateMode
                    try {
                        appCtx.sendBroadcast(
                            android.content.Intent(dev.watchcontact.phone.hook.HyperModesBridgeHook.ACTION_APPLY_HYPERMODE).apply {
                                setPackage(dev.watchcontact.phone.hook.HyperModesBridgeHook.PKG_HYPERMODES)
                                putExtra("mode_id", hyperModeId)
                                putExtra("active", active)
                            }
                        )
                    } catch (_: Throwable) {}
                    val extras = Bundle().apply {
                        putString("mode_id", hyperModeId)
                        putBoolean("active", active)
                        putLong("issued_at", System.currentTimeMillis())
                    }
                    val okProvider = try {
                        cr.call(
                            Uri.parse("content://io.github.ericfl1998.hypermodes.provider.watch-modes"),
                            "set_mode",
                            hyperModeId,
                            extras
                        ) != null
                    } catch (t: Throwable) {
                        Log.w(TAG, "HyperModes provider call failed: ${t.message}")
                        false
                    }
                    if (!okProvider) {
                        try {
                            cr.call(
                                Uri.parse("content://settings"),
                                "io.github.ericfl1998.hypermodes.WATCH_SET_MODE",
                                hyperModeId,
                                extras
                            )
                        } catch (t: Throwable) {
                            Log.w(TAG, "HyperModes settings WATCH_SET_MODE failed: ${t.message}")
                        }
                    }
                    if (hyperModeId == "dnd") {
                        try {
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "cmd notification set_dnd ${if (active) "on" else "off"}")).waitFor()
                        } catch (_: Throwable) {}
                    }
                    // Root 终极兜底：直接更新 Settings.Global[pixel_routines_full_config] 的 activeModeId，
                    // 直接触发 HyperModes 自身的 ContentObserver 激活/关闭对应模式！
                    updateHyperModesGlobalConfigViaRoot(rawModes, hyperModeId, active)
                }

                // 立即向手表回推 /mode/state/current 确认帧，消除手表端等待手机确认导致的转圈/打不开
                val now = System.currentTimeMillis()
                val ackObj = JSONObject()
                    .put("id", watchId)
                    .put("is_running", active)
                    .put("description", "")
                    .put("timestamp", now)
                    .put("toggle_time", now)
                val okAck = putData(appCtx, PATH_MODE_CURRENT, gzipJson(ackObj))
                Log.i(TAG, "Echoed /mode/state/current ACK to watch: id=$watchId is_running=$active ok=$okAck")
            } catch (t: Throwable) {
                Log.w(TAG, "handleWatchModeEvent failed: ${t.message}")
            }
        }
    }

    private fun updateHyperModesGlobalConfigViaRoot(rawModes: String?, hyperModeId: String, active: Boolean) {
        try {
            val baseJson = if (!rawModes.isNullOrBlank()) rawModes else buildFallbackHyperModesJson(false)
            val cfg = JSONObject(baseJson)
            val now = System.currentTimeMillis()
            if (active) {
                cfg.put("activeModeId", hyperModeId)
                cfg.put("lastModeId", hyperModeId)
            } else {
                cfg.put("activeModeId", JSONObject.NULL)
                cfg.put("lastModeId", hyperModeId)
            }
            cfg.put("activeModeChangedAt", now)
            val encoded = android.util.Base64.encodeToString(cfg.toString().toByteArray(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP)
            val cmd = "VAL=\$(echo '$encoded' | base64 -d); settings put global $MODES_KEY \"\$VAL\""
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val rc = p.waitFor()
            Log.i(TAG, "Updated $MODES_KEY via root: activeModeId=${if (active) hyperModeId else "null"} rc=$rc")
        } catch (t: Throwable) {
            Log.w(TAG, "updateHyperModesGlobalConfigViaRoot failed: ${t.message}")
        }
    }

    private fun resolveHyperModeId(rawModes: String?, watchId: String): String? {
        if (watchId == SLEEP_MODE_ID.toString()) return "bedtime"
        if (watchId == THEATER_MODE_ID.toString()) return "cinema"
        val effective = if (!rawModes.isNullOrBlank()) rawModes else buildFallbackHyperModesJson(false)
        try {
            val arr = JSONObject(effective).optJSONArray("modes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val id = m.optString("id", "")
                    if (id.isBlank()) continue
                    if (stableId("mode", id).toString() == watchId) return id
                }
            }
        } catch (_: Throwable) {}
        for (builtin in listOf("bedtime", "cinema", "dnd", "work", "driving", "exercise")) {
            if (stableId("mode", builtin).toString() == watchId) return builtin
        }
        return null
    }

    private fun syncNow(ctx: Context, force: Boolean) {
        val ping = callTransport(ctx, "ping", null, null)
        if (ping == null || !ping.getBoolean("ok", false)) {
            Log.d(TAG, "SroutineSpoofer transport not ready")
            return
        }

        val cr = ctx.contentResolver
        val rawModes = try { Settings.Global.getString(cr, MODES_KEY) } catch (_: Throwable) { null }
        val rawRoutines = try { Settings.Global.getString(cr, ROUTINES_KEY) } catch (_: Throwable) { null }
        val dndOn = try { Settings.Global.getInt(cr, "zen_mode", 0) != 0 } catch (_: Throwable) { false }

        val effectiveModesJson = if (!rawModes.isNullOrBlank()) {
            rawModes
        } else {
            buildFallbackHyperModesJson(dndOn)
        }

        val now = System.currentTimeMillis()
        val cfg = JSONObject(effectiveModesJson)
        val modesArr = cfg.optJSONArray("modes") ?: JSONArray()
        val activeId = if (cfg.isNull("activeModeId")) null else cfg.optString("activeModeId", null)
        val selectedId = if (activeId == null && !cfg.isNull("lastModeId")) cfg.optString("lastModeId", null) else activeId
        val changedAt = cfg.optLong("activeModeChangedAt", 0L)
        val toggleTime = if (changedAt > 0L) changedAt else now

        val entries = JSONArray()
        val seenIds = HashSet<Long>()
        var firstWatchId: String? = null
        var currentObj: JSONObject? = null

        for (i in 0 until modesArr.length()) {
            val m = modesArr.optJSONObject(i) ?: continue
            val sourceId = m.optString("id", "")
            if (sourceId.isBlank()) continue
            val type = m.optString("type", "").uppercase(Locale.ROOT)
            val isSleep = sourceId == "bedtime" || type == "BEDTIME"
            val isTheater = sourceId == "cinema" || type == "THEATER"
            val watchNumId = when {
                isSleep -> SLEEP_MODE_ID
                isTheater -> THEATER_MODE_ID
                else -> stableId("mode", sourceId)
            }
            if (!seenIds.add(watchNumId)) continue
            val watchId = watchNumId.toString()
            if (firstWatchId == null) firstWatchId = watchId

            val displayName = m.optString("name", "").ifBlank {
                when (sourceId) {
                    "bedtime" -> "睡眠"
                    "cinema" -> "影院"
                    "dnd" -> "勿扰"
                    "driving" -> "驾驶"
                    "work" -> "工作"
                    "exercise" -> "运动"
                    else -> sourceId
                }
            }
            val iconId = when {
                isSleep -> 23
                isTheater -> 226
                sourceId == "dnd" -> 25
                sourceId == "driving" -> 9
                else -> 229
            }
            entries.put(
                JSONObject()
                    .put("id", watchId)
                    .put("display_name", displayName)
                    .put("is_not_set", false)
                    .put("icon_id", iconId)
                    .put("icon_layout_color", 0)
                    .put("watch_action_groups", JSONArray())
                    .put("watch_actions", JSONArray())
                    .put("phone_conditions", JSONArray())
            )
            if (sourceId == selectedId) {
                currentObj = JSONObject()
                    .put("id", watchId)
                    .put("is_running", activeId != null)
                    .put("description", "")
                    .put("timestamp", now)
                    .put("toggle_time", toggleTime)
            }
        }

        if (currentObj == null && firstWatchId != null) {
            currentObj = JSONObject()
                .put("id", firstWatchId)
                .put("is_running", false)
                .put("description", "")
                .put("timestamp", now)
                .put("toggle_time", if (changedAt > 0L) changedAt else 0L)
        }

        val modeListObj = JSONObject().put("modes", entries)
        val fp = "$modeListObj|$activeId|$dndOn|${rawRoutines?.hashCode() ?: 0}"
        if (!force && fp == lastFingerprint) return

        val mirrorObj = JSONObject()
            .put("value_boolean", true)
            .put("hash_id", now.toString())

        val okMirror = putData(ctx, PATH_MIRROR_STATE, gzipJson(mirrorObj))
        val okAll = putData(ctx, PATH_MODE_ALL, gzipJson(modeListObj))
        val okCur = currentObj == null || putData(ctx, PATH_MODE_CURRENT, gzipJson(currentObj))

        // 同步开启日常程序总开关，彻底消除手表日常程序页未连接提示
        val stamp = now.toString()
        val settingsBundle = Bundle().apply {
            putBoolean("master_switch_enabled", true)
            putString("timestamp", stamp)
        }
        putDataMap(ctx, PATH_UPDATE_SETTINGS, settingsBundle)

        val (legacyEntries, dataListEntries) = encodeRoutines(rawRoutines)
        val legacyBundle = Bundle().apply {
            putStringArrayList("routines_data_string_array", legacyEntries)
            putString("timestamp", stamp)
        }
        putDataMap(ctx, PATH_UPDATE_ROUTINES, legacyBundle)
        val listBundle = Bundle().apply {
            putStringArray("DATA_KEY_ROUTINE_DATA_LIST", dataListEntries)
        }
        putDataMap(ctx, PATH_ROUTINE_LIST, listBundle)

        if (okMirror && okAll && okCur) {
            lastFingerprint = fp
            Log.i(TAG, "Pushed ${entries.length()} modes + ${legacyEntries.size} routines to SroutineSpoofer!")
        } else {
            Log.w(TAG, "Push partial failure: mirror=$okMirror all=$okAll cur=$okCur")
        }
    }

    private fun buildFallbackHyperModesJson(dndOn: Boolean): String {
        val modes = JSONArray().apply {
            put(JSONObject().put("id", "bedtime").put("type", "BEDTIME").put("name", "睡眠"))
            put(JSONObject().put("id", "cinema").put("type", "THEATER").put("name", "影院"))
            put(JSONObject().put("id", "dnd").put("type", "CUSTOM").put("name", "勿扰"))
            put(JSONObject().put("id", "work").put("type", "CUSTOM").put("name", "工作"))
            put(JSONObject().put("id", "driving").put("type", "CUSTOM").put("name", "驾驶"))
        }
        return JSONObject().apply {
            put("version", 1)
            put("activeModeId", if (dndOn) "dnd" else JSONObject.NULL)
            put("modes", modes)
        }.toString()
    }

    private fun encodeRoutines(rawRoutines: String?): Pair<ArrayList<String>, Array<String>> {
        val legacy = ArrayList<String>()
        val dataList = ArrayList<String>()
        if (rawRoutines.isNullOrBlank()) return legacy to emptyArray()
        try {
            val arr = JSONObject(rawRoutines).optJSONArray("automations") ?: return legacy to emptyArray()
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                if (!r.optBoolean("enabled", false)) continue
                val blocks = r.optJSONArray("blocks")
                var manual = true
                if (blocks != null) {
                    for (j in 0 until blocks.length()) {
                        if (blocks.optJSONObject(j)?.optString("typeId", "")?.startsWith("trigger_") == true) {
                            manual = false
                            break
                        }
                    }
                }
                if (!manual) continue
                val sourceId = r.optString("id", "")
                if (sourceId.isBlank()) continue
                val name = r.optString("name", sourceId)
                val uuid = stableId("routine", sourceId)
                val localId = (uuid and Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                legacy.add(
                    JSONObject()
                        .put("uuid", uuid)
                        .put("name", name)
                        .put("status", false)
                        .put("icon_layout_color", 0)
                        .put("hashcode", name.hashCode())
                        .put("icon_hash_code", 0)
                        .put("is_enabled", true)
                        .put("routine_actions", "")
                        .toString()
                )
                val info = JSONObject()
                    .put("id", localId)
                    .put("uuid", uuid)
                    .put("name", name)
                    .put("is_enabled", true)
                    .put("tag", "")
                    .put("image_hash_code", 0)
                    .put("order", dataList.size)
                    .put("toggle_time", 0L)
                    .put("transmission_data_version", 0)
                dataList.add(
                    JSONObject()
                        .put("routine_info", info)
                        .put("conditions", JSONArray())
                        .put("actions", JSONArray())
                        .put("is_deleted", false)
                        .put("transmission_data_version", 0)
                        .toString()
                )
            }
        } catch (_: Throwable) {}
        return legacy to dataList.toTypedArray()
    }

    private fun stableId(kind: String, sourceId: String): Long {
        val u = UUID.nameUUIDFromBytes("$kind:$sourceId".toByteArray(StandardCharsets.UTF_8))
        val v = (u.mostSignificantBits xor u.leastSignificantBits) and Long.MAX_VALUE
        return if (v < 1000L) v + 1000L else v
    }

    private fun gzipJson(obj: JSONObject): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { gz ->
            gz.write(obj.toString().toByteArray(StandardCharsets.UTF_8))
        }
        return bos.toByteArray()
    }

    private fun putData(ctx: Context, path: String, data: ByteArray): Boolean {
        val extras = Bundle().apply {
            putByteArray("data", data)
            putBoolean("urgent", true)
        }
        val res = callTransport(ctx, "put_data", path, extras)
        return res != null && res.getBoolean("ok", false)
    }

    private fun putDataMap(ctx: Context, path: String, entries: Bundle): Boolean {
        entries.putBoolean("_urgent", true)
        val res = callTransport(ctx, "put_data_map", path, entries)
        return res != null && res.getBoolean("ok", false)
    }

    private fun callTransport(ctx: Context, method: String, arg: String?, extras: Bundle?): Bundle? {
        return try {
            ctx.contentResolver.call(TRANSPORT_URI, method, arg, extras)
        } catch (t: Throwable) {
            Log.d(TAG, "callTransport($method) unavailable: ${t.message}")
            null
        }
    }
}
