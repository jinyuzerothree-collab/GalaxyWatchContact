package dev.watchcontact.watch.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.hdz.wearcontrol.HeadsetBridgeAccess
import dev.watchcontact.watch.hook.HookContracts
import dev.watchcontact.watch.state.WatchContactStore

/**
 * 跨进程同步状态桥 ContentProvider（authority = dev.watchcontact.watch.state）：
 * 解决 Android 14–16 隐式广播丢包与三星 BudsController / BatteryTile / CameraController
 * 冷启动时拿不到最新状态的问题。
 *
 * 任意被 Hook 的宿主进程只需调用：
 *   context.contentResolver.call(Uri.parse("content://dev.watchcontact.watch.state"), "get_snapshot", null, null)
 * 即可在冷启动 1ms 内同步拉取当前小米耳机状态与小米手机互联状态，同时按需拉起后台桥接服务。
 */
class ContactStateProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context?.applicationContext ?: return Bundle()
        return when (method) {
            HookContracts.METHOD_GET_SNAPSHOT -> {
                ensureServicesWarm(ctx)
                buildSnapshotBundle(ctx)
            }
            HookContracts.METHOD_BUDS_COMMAND -> {
                val cmdType = extras?.getString(HookContracts.EXTRA_CMD_TYPE).orEmpty()
                val cmdVal = extras?.getString(HookContracts.EXTRA_CMD_VALUE).orEmpty()
                when (cmdType) {
                    "noise" -> HeadsetBridgeAccess.setNoiseControlByName(ctx, cmdVal)
                    "spatial" -> HeadsetBridgeAccess.setSpatial(ctx, cmdVal.equals("true", true))
                    "refresh" -> {
                        try { HeadsetBridgeService.start(ctx, refresh = true) } catch (_: Throwable) {}
                        HeadsetBridgeAccess.reconnect(ctx)
                    }
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            HookContracts.METHOD_CAMERA_COMMAND -> {
                val msgId = extras?.getString(HookContracts.EXTRA_CAMERA_MSG_ID).orEmpty()
                val value = extras?.getString(HookContracts.EXTRA_CAMERA_VALUE).orEmpty()
                val raw = extras?.getString(HookContracts.EXTRA_CAMERA_RAW_JSON).orEmpty()
                val sent = if (msgId.isNotEmpty()) {
                    WatchLinkClient.sendCameraCommand(msgId, value, raw)
                } else false
                Bundle().apply {
                    putBoolean("ok", sent)
                    putBoolean(HookContracts.EXTRA_PHONE_LINKED, WatchContactStore.state.value.phoneLinked)
                }
            }
            else -> Bundle()
        }
    }

    private fun ensureServicesWarm(ctx: Context) {
        if (!HeadsetBridgeService.isRunning) {
            try { HeadsetBridgeService.start(ctx, refresh = true) } catch (_: Throwable) {}
        }
    }

    private fun buildSnapshotBundle(ctx: Context): Bundle {
        val ui = WatchContactStore.state.value
        val memBuds = ui.buds
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val useMem = memBuds.address.isNotBlank() && memBuds.connected
        val address = if (useMem) memBuds.address else prefs.getString(HookContracts.EXTRA_ADDRESS, "").orEmpty()
        val connected = if (useMem) true else {
            val cachedConn = prefs.getBoolean(HookContracts.EXTRA_CONNECTED, false)
            val updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L)
            cachedConn && address.isNotBlank() && (System.currentTimeMillis() - updatedAt) < CACHE_TTL_MS
        }

        return Bundle().apply {
            putBoolean(HookContracts.EXTRA_CONNECTED, connected)
            putString(HookContracts.EXTRA_ADDRESS, address)
            putString(
                HookContracts.EXTRA_NAME,
                if (useMem) memBuds.name.ifBlank { "Xiaomi Buds" }
                else prefs.getString(HookContracts.EXTRA_NAME, "Xiaomi Buds").orEmpty()
            )
            putString(
                HookContracts.EXTRA_BRAND,
                if (useMem) memBuds.brand else prefs.getString(HookContracts.EXTRA_BRAND, "").orEmpty()
            )
            putInt(
                HookContracts.EXTRA_LEVEL,
                if (useMem) memBuds.summaryLevel else prefs.getInt(HookContracts.EXTRA_LEVEL, -1)
            )
            putInt(
                HookContracts.EXTRA_BATTERY_L,
                if (useMem) memBuds.left else prefs.getInt(HookContracts.EXTRA_BATTERY_L, -1)
            )
            putInt(
                HookContracts.EXTRA_BATTERY_R,
                if (useMem) memBuds.right else prefs.getInt(HookContracts.EXTRA_BATTERY_R, -1)
            )
            putInt(
                HookContracts.EXTRA_BATTERY_C,
                if (useMem) memBuds.box else prefs.getInt(HookContracts.EXTRA_BATTERY_C, -1)
            )
            putString(
                HookContracts.EXTRA_NOISE_MODE,
                if (useMem) memBuds.samsungNoiseControlName else prefs.getString(HookContracts.EXTRA_NOISE_MODE, "off").orEmpty()
            )
            putBoolean(
                HookContracts.EXTRA_SUPPORTS_NOISE,
                if (useMem) memBuds.supportsNoise else prefs.getBoolean(HookContracts.EXTRA_SUPPORTS_NOISE, false)
            )
            putBoolean(
                HookContracts.EXTRA_SPATIAL_SUPPORTED,
                if (useMem) memBuds.supportsSpatial else prefs.getBoolean(HookContracts.EXTRA_SPATIAL_SUPPORTED, false)
            )
            putBoolean(
                HookContracts.EXTRA_SPATIAL_ENABLED,
                if (useMem) memBuds.spatial == true else prefs.getBoolean(HookContracts.EXTRA_SPATIAL_ENABLED, false)
            )
            putBoolean(HookContracts.EXTRA_PHONE_LINKED, ui.phoneLinked)
            putString(HookContracts.EXTRA_PHONE_NAME, ui.phoneName)
            putInt(HookContracts.EXTRA_PHONE_BATTERY, ui.phoneBattery)
            val memVoip = latestVoipCallerName
            val memVoipTs = latestVoipCallerTs
            val worldPrefs = openWorldPrefs(ctx)
            val voipName = memVoip.ifBlank {
                prefs.getString("voip_caller_name", "").orEmpty().ifBlank {
                    worldPrefs.getString("voip_caller_name", "").orEmpty()
                }
            }
            val voipTs = if (memVoip.isNotBlank()) memVoipTs else {
                val t1 = prefs.getLong("voip_caller_ts", 0L)
                if (t1 > 0L) t1 else worldPrefs.getLong("voip_caller_ts", 0L)
            }
            putString("voip_caller_name", voipName)
            putLong("voip_caller_ts", voipTs)
            val devArr = org.json.JSONArray()
            for (d in ui.fusionDevices) {
                devArr.put(d.toJson())
            }
            putString("fusion_devices_json", devArr.toString())
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val PREFS_NAME = "gw_contact_state_cache"
        private const val KEY_UPDATED_AT = "updated_at"
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "GWContact-PrefsIO").apply { isDaemon = true }
        }

        @Suppress("DEPRECATION")
        private fun openWorldPrefs(context: Context) = try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }

        @Volatile var latestVoipCallerName: String = ""
        @Volatile var latestVoipCallerTs: Long = 0L

        fun saveVoipCaller(context: Context, name: String, ts: Long) {
            latestVoipCallerName = name
            latestVoipCallerTs = ts
            val appCtx = context.applicationContext
            ioExecutor.execute {
                try {
                    openWorldPrefs(appCtx).edit()
                        .putString("voip_caller_name", name)
                        .putLong("voip_caller_ts", ts)
                        .commit()
                } catch (_: Throwable) {}
                try {
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putString("voip_caller_name", name)
                        .putLong("voip_caller_ts", ts)
                        .commit()
                } catch (_: Throwable) {}
            }
        }

        fun saveBudsCache(
            context: Context,
            address: String,
            name: String,
            brand: String,
            connected: Boolean,
            level: Int,
            left: Int,
            right: Int,
            box: Int,
            noiseMode: String,
            supportsNoise: Boolean,
            spatialSupported: Boolean,
            spatialEnabled: Boolean
        ) {
            val appCtx = context.applicationContext
            ioExecutor.execute {
                try {
                    openWorldPrefs(appCtx).edit()
                        .putString(HookContracts.EXTRA_ADDRESS, address)
                        .putString(HookContracts.EXTRA_NAME, name)
                        .putString(HookContracts.EXTRA_BRAND, brand)
                        .putBoolean(HookContracts.EXTRA_CONNECTED, connected)
                        .putInt(HookContracts.EXTRA_LEVEL, level)
                        .putInt(HookContracts.EXTRA_BATTERY_L, left)
                        .putInt(HookContracts.EXTRA_BATTERY_R, right)
                        .putInt(HookContracts.EXTRA_BATTERY_C, box)
                        .putString(HookContracts.EXTRA_NOISE_MODE, noiseMode)
                        .putBoolean(HookContracts.EXTRA_SUPPORTS_NOISE, supportsNoise)
                        .putBoolean(HookContracts.EXTRA_SPATIAL_SUPPORTED, spatialSupported)
                        .putBoolean(HookContracts.EXTRA_SPATIAL_ENABLED, spatialEnabled)
                        .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                        .commit()
                } catch (_: Throwable) {}
            }
        }

        fun savePhoneState(context: Context, linked: Boolean, phoneName: String, phoneBattery: Int) {
            val appCtx = context.applicationContext
            ioExecutor.execute {
                try {
                    openWorldPrefs(appCtx).edit()
                        .putBoolean(HookContracts.EXTRA_PHONE_LINKED, linked)
                        .putString(HookContracts.EXTRA_PHONE_NAME, phoneName)
                        .putInt(HookContracts.EXTRA_PHONE_BATTERY, if (linked) phoneBattery else -1)
                        .commit()
                } catch (_: Throwable) {}
            }
        }
    }
}
