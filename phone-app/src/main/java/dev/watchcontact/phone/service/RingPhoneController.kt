package dev.watchcontact.phone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * 手表触发“响铃找手机/平板”时的强制响铃与震动控制器：
 * 1. 使用 MediaPlayer + USAGE_ALARM，并在响铃期间临时将闹钟音量提升至 85%（停止时自动还原原音量），
 *    彻底解决 HyperOS 3 后台静音或闹钟音量为 0 听不到声音的问题；
 * 2. 停止时主动向手表回发 FRAME_FIND_DEVICE (target=phone, action=stopped)，保证手表与手机按钮状态 100% 同步。
 */
object RingPhoneController {

    private const val TAG = "GWContact/RingPhone"
    private const val CHANNEL_ID = "find_phone_ring"
    private const val NOTIF_ID = 209

    @Volatile private var player: MediaPlayer? = null
    @Volatile private var vibrator: Vibrator? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var active = false
    @Volatile private var savedAlarmVolume = -1
    @Volatile private var ringOverlayView: android.view.View? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var lastCtx: Context? = null

    fun start(context: Context) {
        if (active) return
        active = true
        val appCtx = context.applicationContext
        lastCtx = appCtx

        try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GWContact:FindRing")?.apply {
                setReferenceCounted(false)
                acquire(90_000L)
            }
        } catch (_: Throwable) {}

        // 临时拉高闹钟音量，确保一定能听见
        try {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                val target = (max * 0.85f).toInt().coerceAtLeast(1)
                if (cur < target) {
                    savedAlarmVolume = cur
                    am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "boost alarm volume failed: $t")
        }

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(appCtx, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "MediaPlayer start failed: $t")
        }

        try {
            vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 350), 0))
        } catch (_: Throwable) {}

        postStopNotification(appCtx)
        showForegroundRingOverlay(appCtx)
    }

    private fun showForegroundRingOverlay(ctx: Context) {
        if (!android.provider.Settings.canDrawOverlays(ctx)) return
        mainHandler.post {
            dismissForegroundRingOverlay(ctx)
            try {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager ?: return@post
                val dp = ctx.resources.displayMetrics.density
                val root = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    setBackgroundColor(android.graphics.Color.parseColor("#E60B0F17"))
                    setPadding((28 * dp).toInt(), (48 * dp).toInt(), (28 * dp).toInt(), (48 * dp).toInt())
                }
                val titleTv = android.widget.TextView(ctx).apply {
                    text = "Galaxy Watch 正在查找本机"
                    setTextColor(android.graphics.Color.WHITE)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22f)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = android.view.Gravity.CENTER
                }
                val subTv = android.widget.TextView(ctx).apply {
                    text = "点击下方 × 停止响铃并同步至手表"
                    setTextColor(android.graphics.Color.parseColor("#B0BAC9"))
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = android.view.Gravity.CENTER
                }
                val closeBtn = android.widget.TextView(ctx).apply {
                    text = "×"
                    setTextColor(android.graphics.Color.WHITE)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 38f)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(android.graphics.Color.parseColor("#EF4444"))
                    }
                    setOnClickListener { stop(notifyWatch = true) }
                }
                root.addView(titleTv, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (12 * dp).toInt() })
                root.addView(subTv, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (44 * dp).toInt() })
                root.addView(closeBtn, android.widget.LinearLayout.LayoutParams((76 * dp).toInt(), (76 * dp).toInt()))

                val lp = android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                wm.addView(root, lp)
                ringOverlayView = root
            } catch (_: Throwable) {}
        }
    }

    private fun dismissForegroundRingOverlay(ctx: Context?) {
        val c = ctx ?: return
        mainHandler.post {
            val v = ringOverlayView ?: return@post
            ringOverlayView = null
            try {
                (c.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)?.removeView(v)
            } catch (_: Throwable) {}
        }
    }

    fun stop(notifyWatch: Boolean = true) {
        val wasActive = active
        active = false
        dismissForegroundRingOverlay(lastCtx)
        try { player?.stop() } catch (_: Throwable) {}
        try { player?.release() } catch (_: Throwable) {}
        player = null
        try { vibrator?.cancel() } catch (_: Throwable) {}
        vibrator = null
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null

        val prevVol = savedAlarmVolume
        savedAlarmVolume = -1
        if (prevVol >= 0) {
            try {
                val am = lastCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.setStreamVolume(AudioManager.STREAM_ALARM, prevVol, 0)
            } catch (_: Throwable) {}
        }

        try {
            val nm = lastCtx?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID)
        } catch (_: Throwable) {}

        if (notifyWatch && wasActive) {
            PhoneLinkHub.sendFindPhoneStopped()
        }
    }

    private fun postStopNotification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "查找设备响铃", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "三星手表查找小米手机/平板时的高优响铃通知"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setBypassDnd(true)
        }
        nm.createNotificationChannel(ch)
        val stopPi = PendingIntent.getService(
            ctx,
            1,
            Intent(ctx, PhoneLinkService::class.java).setAction(PhoneLinkService.ACTION_STOP_RING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CHANNEL_ID)
            .setContentTitle("Galaxy Watch 正在查找本机")
            .setContentText("点击此通知或下方按钮停止响铃")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(stopPi)
            .setFullScreenIntent(stopPi, true)
            .addAction(
                Notification.Action.Builder(null, "停止响铃", stopPi).build()
            )
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID, n)
    }
}
