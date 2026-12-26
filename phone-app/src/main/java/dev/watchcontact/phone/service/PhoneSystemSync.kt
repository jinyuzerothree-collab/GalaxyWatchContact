package dev.watchcontact.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import org.json.JSONObject

/**
 * 手机端系统级生态同步器（零后台轮询，纯事件驱动）：
 * 1. 勿扰模式（DND / zen_mode）双向同步：小米 15 <-> Galaxy Watch 7；
 * 2. 小米时钟闹钟响铃联动：手机响闹钟 -> 手表同步震动提醒；手表点停止 -> 远程关闭小米闹钟。
 */
object PhoneSystemSync {

    private const val TAG = "GWContact/PhoneSysSync"
    @Volatile private var started = false
    @Volatile private var lastRemoteDndAt = 0L
    @Volatile private var lastSentDnd: Boolean? = null

    private var dndObserver: ContentObserver? = null
    private var alarmReceiver: BroadcastReceiver? = null

    fun start(context: Context) {
        if (started) return
        started = true
        val appCtx = context.applicationContext

        // 1. 监听小米 15 系统勿扰模式变化（Settings.Global.zen_mode）
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (!PhoneStateProvider.isFeatureEnabled(appCtx, PhoneStateProvider.KEY_DND_SYNC, true)) return
                if (System.currentTimeMillis() - lastRemoteDndAt < 2500L) return
                val enabled = readDndEnabled(appCtx)
                if (enabled == lastSentDnd) return
                lastSentDnd = enabled
                sendSystemSync(JSONObject().apply {
                    put("kind", "dnd")
                    put("enabled", enabled)
                })
                Log.i(TAG, "Phone DND changed -> watch (enabled=$enabled)")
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
            Log.w(TAG, "register DND observer failed: $t")
        }

        // 2. 监听小米时钟闹钟响铃/关闭广播
        val rx = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (!PhoneStateProvider.isFeatureEnabled(appCtx, PhoneStateProvider.KEY_ALARM_SYNC, true)) return
                val act = intent.action.orEmpty()
                when {
                    act.contains("ALARM_ALERT", true) -> {
                        val label = intent.getStringExtra("alarm_label")
                            ?: intent.getStringExtra("label")
                            ?: "小米手机闹钟"
                        sendSystemSync(JSONObject().apply {
                            put("kind", "alarm_ring")
                            put("action", "ring")
                            put("label", label)
                        })
                        Log.i(TAG, "Xiaomi alarm ringing -> watch ($label)")
                    }
                    act.contains("ALARM_DONE", true) || act.contains("ALARM_DISMISS", true) || act.contains("ALARM_SNOOZE", true) -> {
                        sendSystemSync(JSONObject().apply {
                            put("kind", "alarm_ring")
                            put("action", "stop")
                        })
                    }
                }
            }
        }
        alarmReceiver = rx
        val filter = IntentFilter().apply {
            addAction("com.android.deskclock.ALARM_ALERT")
            addAction("com.android.deskclock.ALARM_DONE")
            addAction("com.android.deskclock.ALARM_DISMISS")
            addAction("com.android.deskclock.ALARM_SNOOZE")
            addAction("com.xiaomi.deskclock.ALARM_ALERT")
            addAction("com.xiaomi.deskclock.ALARM_DONE")
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(rx, filter)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "register alarm receiver failed: $t")
        }
    }

    fun stop(context: Context) {
        if (!started) return
        started = false
        dndObserver?.let {
            try { context.applicationContext.contentResolver.unregisterContentObserver(it) } catch (_: Throwable) {}
        }
        alarmReceiver?.let {
            try { context.applicationContext.unregisterReceiver(it) } catch (_: Throwable) {}
        }
        dndObserver = null
        alarmReceiver = null
    }

    fun handleFromWatch(context: Context, rawJson: String) {
        val o = try { JSONObject(rawJson) } catch (_: Throwable) { return }
        when (o.optString("kind")) {
            "dnd" -> {
                val enabled = o.optBoolean("enabled", false)
                lastRemoteDndAt = System.currentTimeMillis()
                lastSentDnd = enabled
                applyPhoneDnd(enabled)
            }
            "alarm_ring" -> {
                val action = o.optString("action", "")
                if (action == "dismiss" || action == "stop") {
                    dismissXiaomiAlarm(context)
                } else if (action == "snooze") {
                    try {
                        context.sendBroadcast(Intent("com.android.deskclock.ALARM_SNOOZE"))
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun readDndEnabled(ctx: Context): Boolean = try {
        Settings.Global.getInt(ctx.contentResolver, "zen_mode", 0) != 0
    } catch (_: Throwable) {
        false
    }

    private fun applyPhoneDnd(enabled: Boolean) {
        Thread {
            try {
                val mode = if (enabled) "on" else "off"
                Runtime.getRuntime().exec(arrayOf("su", "-c", "cmd notification set_dnd $mode")).waitFor()
                Log.i(TAG, "Applied DND from watch: $mode")
            } catch (t: Throwable) {
                Log.w(TAG, "applyPhoneDnd failed: $t")
            }
        }.start()
    }

    private fun dismissXiaomiAlarm(ctx: Context) {
        try {
            ctx.sendBroadcast(Intent("com.android.deskclock.ALARM_DISMISS"))
        } catch (_: Throwable) {}
        Thread {
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "am broadcast -a com.android.deskclock.ALARM_DISMISS; input keyevent 25")).waitFor()
            } catch (_: Throwable) {}
        }.start()
    }

    private fun sendSystemSync(json: JSONObject) {
        PhoneLinkHub.enqueue(
            ContactProtocol.Frame(
                ContactProtocol.FRAME_SYSTEM_SYNC,
                json.toString().toByteArray(Charsets.UTF_8)
            )
        )
    }
}
