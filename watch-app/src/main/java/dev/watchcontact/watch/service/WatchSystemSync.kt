package dev.watchcontact.watch.service

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import org.json.JSONObject

/**
 * 手表端系统级生态同步器（零后台轮询，纯事件驱动）：
 * 1. 勿扰模式（DND / zen_mode）双向同步：Galaxy Watch 7 <-> 小米 15；
 * 2. 接收小米手机闹钟响铃联动，触发手表响铃/震动，并在手表点击停止时远程关闭小米闹钟。
 */
object WatchSystemSync {

    private const val TAG = "GWContact/WatchSysSync"
    private const val PREF_FEATURES = "gw_watch_features"
    const val KEY_DND_SYNC = "dnd_sync"
    const val KEY_ALARM_SYNC = "alarm_sync"
    const val KEY_REGION_SPLIT = "region_split"
    const val KEY_DAILY_ECO = "daily_eco"

    @Volatile private var started = false
    @Volatile private var lastRemoteDndAt = 0L
    @Volatile private var lastSentDnd: Boolean? = null
    @Volatile var alarmMirrorActive = false

    @Suppress("DEPRECATION")
    private fun prefs(ctx: Context) = try {
        ctx.applicationContext.getSharedPreferences(PREF_FEATURES, Context.MODE_WORLD_READABLE)
    } catch (_: Throwable) {
        ctx.applicationContext.getSharedPreferences(PREF_FEATURES, Context.MODE_PRIVATE)
    }

    fun isFeatureEnabled(ctx: Context, key: String, default: Boolean = true): Boolean =
        prefs(ctx).getBoolean(key, default)

    fun setFeatureEnabled(ctx: Context, key: String, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(key, enabled).commit()
    }

    private var dndObserver: ContentObserver? = null
    private var audioModeListener: android.media.AudioManager.OnModeChangedListener? = null

    fun start(context: Context) {
        if (started) return
        started = true
        val appCtx = context.applicationContext

        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (!isFeatureEnabled(appCtx, KEY_DND_SYNC, true)) return
                if (System.currentTimeMillis() - lastRemoteDndAt < 2500L) return
                val enabled = readDndEnabled(appCtx)
                if (enabled == lastSentDnd) return
                lastSentDnd = enabled
                WatchLinkClient.sendJson(
                    ContactProtocol.FRAME_SYSTEM_SYNC,
                    JSONObject().apply {
                        put("kind", "dnd")
                        put("enabled", enabled)
                    }
                )
                Log.i(TAG, "Watch DND changed -> phone (enabled=$enabled)")
            }
        }
        dndObserver = obs
        try {
            appCtx.contentResolver.registerContentObserver(
                Settings.Global.getUriFor("zen_mode"),
                false,
                obs
            )
        } catch (t: Throwable) {
            Log.w(TAG, "register watch DND observer failed: $t")
        }

        // 手表手势接听蓝牙电话自动路由至已连接的蓝牙耳机（避免默认走手表外放）
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try {
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                if (am != null) {
                    val listener = android.media.AudioManager.OnModeChangedListener { mode ->
                        if (mode == android.media.AudioManager.MODE_IN_CALL ||
                            mode == android.media.AudioManager.MODE_IN_COMMUNICATION
                        ) {
                            routeCallAudioToEarbudsIfConnected(am)
                            Handler(Looper.getMainLooper()).postDelayed({
                                routeCallAudioToEarbudsIfConnected(am)
                            }, 600L)
                        }
                    }
                    audioModeListener = listener
                    am.addOnModeChangedListener(appCtx.mainExecutor, listener)
                    Log.i(TAG, "Registered call audio earbuds auto-router")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "register audio mode listener failed: $t")
            }
        }
    }

    private fun routeCallAudioToEarbudsIfConnected(am: android.media.AudioManager) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        try {
            val btDev = am.availableCommunicationDevices.firstOrNull { d ->
                d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    d.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            } ?: return
            val ok = am.setCommunicationDevice(btDev)
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            Log.i(TAG, "Routed call audio to BT earbuds (${btDev.productName}, type=${btDev.type}): ok=$ok")
        } catch (t: Throwable) {
            Log.w(TAG, "routeCallAudioToEarbuds failed: $t")
        }
    }

    fun stop(context: Context) {
        if (!started) return
        started = false
        dndObserver?.let {
            try { context.applicationContext.contentResolver.unregisterContentObserver(it) } catch (_: Throwable) {}
        }
        dndObserver = null
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            audioModeListener?.let { l ->
                try {
                    val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    am?.removeOnModeChangedListener(l)
                } catch (_: Throwable) {}
            }
            audioModeListener = null
        }
    }

    fun handleFromPhone(
        context: Context,
        rawJson: String,
        onAlarmRing: () -> Unit,
        onAlarmStop: () -> Unit
    ) {
        val o = try { JSONObject(rawJson) } catch (_: Throwable) { return }
        when (o.optString("kind").ifBlank { o.optString("action") }) {
            "dnd" -> {
                if (!isFeatureEnabled(context, KEY_DND_SYNC, true)) return
                val enabled = o.optBoolean("enabled", false)
                lastRemoteDndAt = System.currentTimeMillis()
                lastSentDnd = enabled
                applyWatchDnd(enabled)
            }
            "alarm_ring" -> {
                if (!isFeatureEnabled(context, KEY_ALARM_SYNC, true)) return
                val action = o.optString("action", "")
                if (action == "ring") {
                    alarmMirrorActive = true
                    onAlarmRing()
                } else {
                    alarmMirrorActive = false
                    onAlarmStop()
                }
            }
            "voip_caller" -> {
                val name = o.optString("name", "").trim()
                val ts = o.optLong("ts", System.currentTimeMillis())
                if (name.isNotBlank()) {
                    ContactStateProvider.saveVoipCaller(context, name, ts)
                    Log.i(TAG, "Saved VoIP caller for native 10000 replacement: $name")
                }
            }
        }
    }

    fun notifyDismissPhoneAlarmIfActive() {
        if (!alarmMirrorActive) return
        alarmMirrorActive = false
        WatchLinkClient.sendJson(
            ContactProtocol.FRAME_SYSTEM_SYNC,
            JSONObject().apply {
                put("kind", "alarm_ring")
                put("action", "dismiss")
            }
        )
    }

    private fun showVoipTestNotification(context: Context, callerName: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val chId = "contact_voip_test"
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    chId,
                    "语音通话来电测试",
                    android.app.NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0L, 220L, 120L, 220L)
                }
            )
            val notif = androidx.core.app.NotificationCompat.Builder(context, chId)
                .setSmallIcon(dev.watchcontact.watch.R.drawable.ic_notif_bell)
                .setContentTitle(callerName)
                .setContentText("已写入 10000 虚拟号码替换缓存 · 蓝牙语音通话生效")
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_CALL)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setDefaults(androidx.core.app.NotificationCompat.DEFAULT_ALL)
                .build()
            nm.notify(3998, notif)
        } catch (t: Throwable) {
            Log.w(TAG, "showVoipTestNotification failed: $t")
        }
    }

    private fun readDndEnabled(ctx: Context): Boolean = try {
        Settings.Global.getInt(ctx.contentResolver, "zen_mode", 0) != 0
    } catch (_: Throwable) {
        false
    }

    private fun applyWatchDnd(enabled: Boolean) {
        Thread {
            try {
                val mode = if (enabled) "on" else "off"
                Runtime.getRuntime().exec(arrayOf("su", "-c", "cmd notification set_dnd $mode")).waitFor()
                Log.i(TAG, "Applied DND from phone: $mode")
            } catch (t: Throwable) {
                Log.w(TAG, "applyWatchDnd failed: $t")
            }
        }.start()
    }
}
