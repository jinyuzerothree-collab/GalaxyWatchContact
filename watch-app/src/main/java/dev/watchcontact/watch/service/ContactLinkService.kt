package dev.watchcontact.watch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import dev.watchcontact.protocol.FusionSnapshot
import dev.watchcontact.protocol.IslandCard
import dev.watchcontact.watch.hook.HookContracts
import dev.watchcontact.watch.hook.SamsungCameraHook
import dev.watchcontact.watch.state.WatchContactStore
import dev.watchcontact.watch.ui.ContactActivity
import org.json.JSONObject

/**
 * 手表端互联中枢前台服务：
 * - 托管 WatchLinkClient（RFCOMM 双向帧分发）；
 * - 接收 SamsungCameraHook 转发的相机指令并回灌手机相机状态/预览图；
 * - 接收灵动岛/验证码卡片并推送支持直达详情页的手表通知；
 * - 接收手机端响铃查找指令，驱动手表响铃与震动；
 * - 接收融合设备中心设备列表更新。
 */
class ContactLinkService : Service() {

    private var ringThread: Thread? = null
    @Volatile private var ringing = false

    private val bridgeCmdReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                HookContracts.ACTION_CAMERA_CMD -> {
                    val msgId = intent.getStringExtra(HookContracts.EXTRA_CAMERA_MSG_ID) ?: return
                    val value = intent.getStringExtra(HookContracts.EXTRA_CAMERA_VALUE) ?: ""
                    val raw = intent.getStringExtra(HookContracts.EXTRA_CAMERA_RAW_JSON) ?: ""
                    WatchLinkClient.sendCameraCommand(msgId, value, raw)
                }
                HookContracts.ACTION_WATCH_SMS_SEND -> {
                    val reqId = intent.getStringExtra(HookContracts.EXTRA_SMS_REQ_ID) ?: return
                    val addr = intent.getStringExtra(HookContracts.EXTRA_SMS_ADDRESS) ?: return
                    val body = intent.getStringExtra(HookContracts.EXTRA_SMS_BODY) ?: return
                    val req = dev.watchcontact.protocol.SmsSendRequest(reqId, addr, body)
                    val sent = WatchLinkClient.sendSmsToPhone(req)
                    if (!sent) {
                        sendBroadcast(
                            Intent(HookContracts.ACTION_WATCH_SMS_RESULT).apply {
                                setPackage(HookContracts.GOOGLE_MESSAGES_PKG)
                                putExtra(HookContracts.EXTRA_SMS_REQ_ID, reqId)
                                putExtra(HookContracts.EXTRA_SMS_OK, false)
                                putExtra(HookContracts.EXTRA_SMS_ERROR, "未连接小米手机")
                            }
                        )
                    }
                }
                android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    PowerSaveController.syncWithSystemPowerSave(applicationContext)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    WatchLinkClient.setScreenOn(false)
                }
                Intent.ACTION_SCREEN_ON -> {
                    WatchLinkClient.setScreenOn(true)
                    // 抬腕亮屏时若尚未建立 RFCOMM，唤醒检查一次（仅在手机蓝牙 ACL 已在线时秒连，未连手机时仍 0 寻呼）
                    if (!WatchLinkClient.linked) {
                        WatchLinkClient.notifyPhoneConnected(manual = false)
                    }
                }
                dev.watchcontact.watch.hook.PowerSaveHook.ACTION_USER_SWITCHED_FACE -> {
                    PowerSaveController.markUserChangedWatchFace(applicationContext)
                }
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val dev = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    }
                    val major = try { dev?.bluetoothClass?.majorDeviceClass } catch (_: SecurityException) { null }
                    if (major != android.bluetooth.BluetoothClass.Device.Major.AUDIO_VIDEO) {
                        WatchLinkClient.notifyPhoneConnected(manual = false)
                    }
                }
                android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val dev = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                    }
                    val major = try { dev?.bluetoothClass?.majorDeviceClass } catch (_: SecurityException) { null }
                    if (major != android.bluetooth.BluetoothClass.Device.Major.AUDIO_VIDEO) {
                        WatchLinkClient.notifyPhoneDisconnected()
                    }
                }
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
                    if (state == android.bluetooth.BluetoothAdapter.STATE_ON) {
                        WatchLinkClient.notifyPhoneConnected(manual = false)
                    } else if (state == android.bluetooth.BluetoothAdapter.STATE_OFF) {
                        WatchLinkClient.notifyPhoneDisconnected()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            val notif = buildForegroundNotification("等待手机连接…")
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            android.util.Log.w("GWContact/LinkSvc", "startForeground deferred (Android 16 bg restriction): $t")
        }
        WatchCardNotifier.clearStaleOngoingIslands(applicationContext)

        val filter = IntentFilter().apply {
            addAction(HookContracts.ACTION_CAMERA_CMD)
            addAction(HookContracts.ACTION_WATCH_SMS_SEND)
            addAction(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(dev.watchcontact.watch.hook.PowerSaveHook.ACTION_USER_SWITCHED_FACE)
            addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(bridgeCmdReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(bridgeCmdReceiver, filter)
        }

        WatchLinkClient.onFrame { frame -> handleInboundFrame(frame) }
        WatchSystemSync.start(applicationContext)
        WatchLinkClient.startLoopIfNeeded(applicationContext) { linked, note ->
            WatchContactStore.setLinked(linked, note)
            updateForegroundNotification(note)
            broadcastPhoneBatteryToTile(linked, WatchContactStore.state.value.phoneBattery)
            WatchRecorderSync.onLinkedChanged(applicationContext, linked)
        }

        // 启动时自动恢复三星原生相机控制器与基础权限（已移除旧版 Google 短信配置）
        Thread({
            grantRuntimeBits()
            if (CameraControllerLauncher.inspectStatus(applicationContext) != CameraControllerStatus.READY) {
                CameraControllerLauncher.restoreInBackground(applicationContext)
            }
        }, "GWContact-AutoSetup").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_RING -> {
                stopWatchRing()
                WatchSystemSync.notifyDismissPhoneAlarmIfActive()
            }
            ACTION_RECONNECT -> WatchLinkClient.requestReconnect()
            ACTION_PHONE_ACL_CONNECTED -> WatchLinkClient.notifyPhoneConnected(manual = false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopWatchRing()
        WatchSystemSync.stop(applicationContext)
        try { unregisterReceiver(bridgeCmdReceiver) } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleInboundFrame(frame: ContactProtocol.Frame) {
        val text = frame.text()
        when (frame.type) {
            ContactProtocol.FRAME_CARD -> {
                val card = IslandCard.fromJson(text) ?: return
                if (card.removed) {
                    WatchContactStore.removeCard(card.id)
                    WatchCardNotifier.dismissCard(applicationContext, card.id)
                } else if (card.fromFocus || card.type == "smscode") {
                    WatchContactStore.upsertCard(card)
                    WatchCardNotifier.notifyCard(applicationContext, card)
                }
            }
            ContactProtocol.FRAME_FUSION_DEVICES -> {
                val snap = FusionSnapshot.fromJson(text) ?: return
                WatchContactStore.applyFusionSnapshot(snap)
                broadcastPhoneBatteryToTile(true, snap.phoneBattery)
                if (snap.phoneIp.isNotBlank()) {
                    WatchLinkClient.updatePhoneLanIp(snap.phoneIp)
                }
            }
            ContactProtocol.FRAME_SCREEN_FRAME -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                if (o.optBoolean("active", false)) {
                    ScreenShareController.start(applicationContext)
                } else {
                    ScreenShareController.stop(notifyPhone = false)
                    WatchLinkClient.disconnectLan()
                }
            }
            ContactProtocol.FRAME_FIND_DEVICE -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                val target = o.optString("target", "watch")
                val action = o.optString("action", "start")
                if (target == "watch") {
                    if (action == "start") startWatchRing() else stopWatchRing()
                } else if (target == "phone" && (action == "stopped" || action == "stop")) {
                    WatchContactStore.setRingingPhone(false)
                }
            }
            ContactProtocol.FRAME_CAMERA_STATE -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                val msgId = o.optString("msgId", "")
                val value = o.optString("value", "")
                if (msgId.isNotEmpty()) {
                    for (camPkg in listOf(SamsungCameraHook.TARGET_PACKAGE, HookContracts.PKG_MI_CAMERA)) {
                        sendBroadcast(
                            Intent(HookContracts.ACTION_CAMERA_STATE).apply {
                                setPackage(camPkg)
                                putExtra(HookContracts.EXTRA_CAMERA_MSG_ID, msgId)
                                putExtra(HookContracts.EXTRA_CAMERA_VALUE, value)
                            }
                        )
                    }
                }
            }
            ContactProtocol.FRAME_CAMERA_PREVIEW -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                val b64 = o.optString("img", "")
                val type = o.optInt("type", 0)
                if (b64.isNotEmpty()) {
                    try {
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        for (camPkg in listOf(SamsungCameraHook.TARGET_PACKAGE, HookContracts.PKG_MI_CAMERA)) {
                            sendBroadcast(
                                Intent(HookContracts.ACTION_CAMERA_PREVIEW).apply {
                                    setPackage(camPkg)
                                    putExtra(HookContracts.EXTRA_PREVIEW_BYTES, bytes)
                                    putExtra(HookContracts.EXTRA_PREVIEW_TYPE, type)
                                }
                            )
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "decode camera preview failed: $t")
                    }
                }
            }
            ContactProtocol.FRAME_FUSION_EVENT -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                val evt = o.optString("event", "")
                if (evt == "ring_watch") startWatchRing()
                else if (evt == "stop_ring") stopWatchRing()
                else if (evt == "status_req") WatchLinkClient.pushWatchStatus(applicationContext)
            }
            ContactProtocol.FRAME_SYSTEM_SYNC -> {
                WatchSystemSync.handleFromPhone(
                    context = applicationContext,
                    rawJson = text,
                    onAlarmRing = { startWatchRing() },
                    onAlarmStop = { stopWatchRing() }
                )
            }
            ContactProtocol.FRAME_SMS_SEND_RESULT -> {
                val res = dev.watchcontact.protocol.SmsSendResult.fromJson(text) ?: return
                sendBroadcast(
                    Intent(HookContracts.ACTION_WATCH_SMS_RESULT).apply {
                        setPackage(HookContracts.GOOGLE_MESSAGES_PKG)
                        putExtra(HookContracts.EXTRA_SMS_REQ_ID, res.reqId)
                        putExtra(HookContracts.EXTRA_SMS_OK, res.ok)
                        putExtra(HookContracts.EXTRA_SMS_ERROR, res.error)
                    }
                )
            }
            ContactProtocol.FRAME_SMS_SYNC -> {
                val items = dev.watchcontact.protocol.SmsRecord.listFromJson(text)
                if (items.isNotEmpty()) {
                    Thread { WatchSmsSyncManager.syncBatch(applicationContext, items) }.start()
                }
            }
            ContactProtocol.FRAME_SMS_INCOMING -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                val rec = dev.watchcontact.protocol.SmsRecord.fromJson(o) ?: return
                Thread { WatchSmsSyncManager.syncIncoming(applicationContext, rec) }.start()
            }
        }
    }

    /** root 补齐通知权限（实时窗/验证码通知不弹的主因）与小米手表相机的安全设置权限 */
    private fun grantRuntimeBits() {
        val self = packageName
        val cmd = "pm grant $self android.permission.POST_NOTIFICATIONS >/dev/null 2>&1; " +
            "appops set $self POST_NOTIFICATION allow >/dev/null 2>&1; " +
            "pm grant ${HookContracts.PKG_MI_CAMERA} android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1"
        try { Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor() } catch (_: Throwable) {}
    }

    private fun startWatchRing() {
        // 先停止旧响铃线程（允许重复触发查找，防止卡在 ringing=true 状态）
        ringThread?.interrupt()
        ringThread = null
        ringing = true
        WatchContactStore.setRingingWatch(true)

        // 唤醒屏幕，绕过息屏/Doze 状态
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            @Suppress("DEPRECATION")
            val wl = pm?.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "gwcontact:findwatch"
            )
            wl?.acquire(10_000L)
        } catch (_: Throwable) {}

        // 在后台线程用 root am start 直拉三星原生 Find My Watch 响铃页（精确 Action: ACTION_MSG_ID_FMW_START_ALERT）
        // 同时检查是否真正拉起；若原生页拉起失败，自动补足响铃与震动
        ringThread = Thread({
            var nativeForeground = false
            try {
                val proc = Runtime.getRuntime().exec(
                    arrayOf(
                        "su", "-c",
                        "am start -W -a com.samsung.android.watch.findmywatch.ACTION_MSG_ID_FMW_START_ALERT -n com.samsung.android.watch.findmywatch/.ui.alert.AlertActivity -f 335544320"
                    )
                )
                val out = proc.inputStream.bufferedReader().readText()
                val exit = proc.waitFor()
                nativeForeground = (exit == 0 && !out.contains("Error", ignoreCase = true))
            } catch (_: Throwable) {}

            if (!nativeForeground) {
                try {
                    startActivity(
                        Intent(this, ContactActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                    )
                } catch (_: Throwable) {}
            }

            // 若原生页未拉起则播放高音警报与震动；若原生页已拉起则由三星原生 AlertActivity 负责全屏动效与响铃
            val tone = if (!nativeForeground) {
                try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (_: Throwable) { null }
            } else null
            val vib = getVibrator()
            val deadline = System.currentTimeMillis() + 30_000L
            try {
                while (ringing && System.currentTimeMillis() < deadline) {
                    tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
                    if (!nativeForeground) {
                        vib?.vibrate(VibrationEffect.createOneShot(450, VibrationEffect.DEFAULT_AMPLITUDE))
                    }
                    Thread.sleep(900)
                }
            } catch (_: InterruptedException) {
            } finally {
                try { tone?.release() } catch (_: Throwable) {}
                ringing = false
                WatchContactStore.setRingingWatch(false)
            }
        }, "GWContact-WatchRing").apply { start() }
    }

    private fun stopWatchRing() {
        ringing = false
        ringThread?.interrupt()
        ringThread = null
        WatchContactStore.setRingingWatch(false)
        Thread {
            try {
                Runtime.getRuntime().exec(
                    arrayOf(
                        "su", "-c",
                        "am start -a com.samsung.android.watch.findmywatch.ACTION_MSG_ID_FMW_STOP_ALERT -n com.samsung.android.watch.findmywatch/.ui.alert.AlertActivity -f 335544320"
                    )
                ).waitFor()
            } catch (_: Throwable) {}
        }.start()
    }

    private fun getVibrator(): Vibrator? = try {
        if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Throwable) {
        null
    }

    private fun broadcastPhoneBatteryToTile(linked: Boolean, battery: Int) {
        try {
            ContactStateProvider.savePhoneState(
                applicationContext,
                linked = linked,
                phoneName = WatchContactStore.state.value.phoneName,
                phoneBattery = battery
            )
        } catch (_: Throwable) {}
        try {
            sendBroadcast(
                Intent(HookContracts.ACTION_PHONE_BATTERY).apply {
                    setPackage(HookContracts.PKG_BATTERY_TILE)
                    putExtra(HookContracts.EXTRA_PHONE_LINKED, linked)
                    putExtra(HookContracts.EXTRA_PHONE_BATTERY, if (linked) battery else -1)
                }
            )
        } catch (_: Throwable) {}
    }

    private fun updateForegroundNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildForegroundNotification(text))
    }

    private fun buildForegroundNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "生态互联链路", NotificationManager.IMPORTANCE_LOW)
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ContactActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("生态互联")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "GWContact/LinkSvc"
        private const val CHANNEL_ID = "contact_link"
        private const val NOTIF_ID = 101
        const val ACTION_STOP_RING = "dev.watchcontact.watch.STOP_RING"
        const val ACTION_RECONNECT = "dev.watchcontact.watch.RECONNECT"
        const val ACTION_PHONE_ACL_CONNECTED = "dev.watchcontact.watch.PHONE_ACL_CONNECTED"

        fun start(context: Context, action: String? = null) {
            val i = Intent(context, ContactLinkService::class.java).apply {
                if (action != null) this.action = action
            }
            context.startForegroundService(i)
        }
    }
}
