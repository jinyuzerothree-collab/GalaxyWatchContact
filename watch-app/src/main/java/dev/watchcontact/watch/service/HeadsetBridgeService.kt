package dev.watchcontact.watch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.hdz.wearcontrol.HeadsetBridgeAccess
import com.hdz.wearcontrol.HeadsetSnapshot
import com.hdz.wearcontrol.TwsClient
import dev.watchcontact.watch.hook.HookContracts
import dev.watchcontact.watch.state.WatchContactStore
import java.util.concurrent.ConcurrentHashMap

/**
 * 无头耳机驱动桥接服务：
 * - 不提供独立耳机控制 App 界面；
 * - 优先使用 wearcontrol 多品牌 / 小米 MMA RCSP 协议拿到三段电量与降噪控制；
 * - 若耳机型号暂走标准 A2DP/HFP/LE Audio 或私有 RFCOMM 被手机占用，自动兜底探测系统已连蓝牙音频设备与 HFP 电量，
 *   避免三星原生 BudsController 误报“请连接耳机”；
 * - 同步落盘到 ContactStateProvider（冷启动秒读），并向三星 BudsController / BatteryTile / Wear Settings / SysUI
 *   逐一定向发送显式包名广播（绕开 Android 14–16 隐式广播拦截）。
 */
class HeadsetBridgeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "GWContact-BudsBg").apply { isDaemon = true }
    }
    private val hfpBatteryMap = ConcurrentHashMap<String, Int>()
    @Volatile private var lastDriverSnap: HeadsetSnapshot = HeadsetSnapshot()
    @Volatile private var lastDriverError: String = ""
    @Volatile private var lastPublishedSnap: HeadsetSnapshot = HeadsetSnapshot()
    @Volatile private var lastPublishedNote: String = ""
    @Volatile private var lastTriggerAt: Long = 0L

    private val commandAndBtReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                HookContracts.ACTION_BUDS_COMMAND -> {
                    val cmdType = intent.getStringExtra(HookContracts.EXTRA_CMD_TYPE) ?: return
                    val cmdVal = intent.getStringExtra(HookContracts.EXTRA_CMD_VALUE) ?: ""
                    when (cmdType) {
                        "noise" -> HeadsetBridgeAccess.setNoiseControlByName(applicationContext, cmdVal)
                        "spatial" -> HeadsetBridgeAccess.setSpatial(applicationContext, cmdVal.equals("true", true))
                        "refresh" -> triggerFullRefresh(force = true)
                    }
                }
                ACTION_BATTERY_LEVEL_CHANGED -> {
                    val dev = getParcelableDevice(intent) ?: return
                    val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                    if (level in 0..100) {
                        hfpBatteryMap[dev.address] = level
                        reconcileAndPublish()
                    }
                }
                ACTION_HF_IND_VALUE_CHANGED -> {
                    val dev = getParcelableDevice(intent) ?: return
                    val indId = intent.getIntExtra(EXTRA_HF_IND_ID, -1)
                    val value = intent.getIntExtra(EXTRA_HF_IND_VALUE, -1)
                    if (indId == 2 && value in 0..100) {
                        hfpBatteryMap[dev.address] = value
                        reconcileAndPublish()
                    }
                }
                "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED",
                "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED",
                "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED" -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        mainHandler.postDelayed({ triggerFullRefresh(force = false) }, 1200L)
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        mainHandler.postDelayed({ probeAudioFallback() }, 800L)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        try {
            val notif = buildForegroundNotification("等待蓝牙耳机连接")
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            android.util.Log.w("GWContact/BudsSvc", "startForeground deferred (Android 16 bg restriction): $t")
        }

        val filter = IntentFilter().apply {
            addAction(HookContracts.ACTION_BUDS_COMMAND)
            addAction(ACTION_BATTERY_LEVEL_CHANGED)
            addAction(ACTION_HF_IND_VALUE_CHANGED)
            addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(commandAndBtReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(commandAndBtReceiver, filter)
        }

        HeadsetBridgeAccess.attach(
            context = applicationContext,
            onUpdate = { snap ->
                lastDriverSnap = snap
                if (snap.connected) {
                    lastDriverError = ""
                    publishEffectiveSnapshot(enrichWithHfpBattery(snap), buildDriverNote(snap, fallback = false))
                } else {
                    probeAudioFallback()
                }
            },
            onError = { err ->
                lastDriverError = err
                probeAudioFallback()
            }
        )

        // 被动激活：仅在当前确实已连蓝牙音频设备时运行，未连耳机时立即退出服务（零后台常驻、零射频轮询）
        mainHandler.postDelayed({
            HeadsetBridgeAccess.queryConnectedAudioDevices(applicationContext) { devices ->
                if (devices.isNotEmpty()) {
                    triggerFullRefresh(force = true)
                } else {
                    publishEffectiveSnapshot(HeadsetSnapshot(connected = false), "未连接耳机")
                    stopSelf()
                }
            }
        }, 800L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH) {
            triggerFullRefresh(force = true)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(commandAndBtReceiver) } catch (_: Throwable) {}
        HeadsetBridgeAccess.detach(applicationContext)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun triggerFullRefresh(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastTriggerAt < 60_000L) return
        lastTriggerAt = now
        HeadsetBridgeAccess.queryConnectedAudioDevices(applicationContext) { devices ->
            if (devices.isEmpty()) {
                publishEffectiveSnapshot(HeadsetSnapshot(connected = false), "未连接耳机")
                stopSelf()
                return@queryConnectedAudioDevices
            }
            HeadsetBridgeAccess.reconnect(applicationContext)
            mainHandler.postDelayed({
                if (lastDriverSnap.connected) {
                    publishEffectiveSnapshot(enrichWithHfpBattery(lastDriverSnap), buildDriverNote(lastDriverSnap, fallback = false))
                } else {
                    probeAudioFallback()
                }
            }, 800L)
        }
    }

    private fun reconcileAndPublish() {
        if (lastDriverSnap.connected) {
            publishEffectiveSnapshot(enrichWithHfpBattery(lastDriverSnap), buildDriverNote(lastDriverSnap, fallback = false))
        } else {
            probeAudioFallback()
        }
    }

    private fun enrichWithHfpBattery(snap: HeadsetSnapshot): HeadsetSnapshot {
        if (snap.summaryLevel in 0..100 || snap.address.isBlank()) return snap
        val hfp = hfpBatteryMap[snap.address] ?: -1
        return if (hfp in 0..100) snap.copy(left = hfp, right = hfp) else snap
    }

    /**
     * 兜底探测：即使品牌私有 RFCOMM 通道暂时失败或型号走标准蓝牙，只要耳机已通过 A2DP/HFP/LE Audio 连上手表，
     * 也向三星原生 BudsController 与 BatteryTile 推送真实连接状态与标准电量。
     */
    private fun probeAudioFallback() {
        if (lastDriverSnap.connected) return
        HeadsetBridgeAccess.queryConnectedAudioDevices(applicationContext) { devices ->
            if (lastDriverSnap.connected) return@queryConnectedAudioDevices
            val target = devices.firstOrNull()
            if (target == null) {
                val empty = HeadsetSnapshot(connected = false)
                val note = if (lastDriverError.isNotBlank()) "未连耳机（$lastDriverError）" else "未连接耳机"
                publishEffectiveSnapshot(empty, note)
                mainHandler.postDelayed({
                    if (!lastDriverSnap.connected && !lastPublishedSnap.connected) {
                        stopSelf()
                    }
                }, 2000L)
                return@queryConnectedAudioDevices
            }
            val addr = target.address ?: return@queryConnectedAudioDevices
            val name = try { target.name } catch (_: SecurityException) { null }.orEmpty().ifBlank { "Xiaomi Buds" }
            val hfp = readDeviceBattery(target).takeIf { it in 0..100 } ?: hfpBatteryMap[addr] ?: -1
            if (hfp in 0..100) hfpBatteryMap[addr] = hfp
            val fallbackSnap = HeadsetSnapshot(
                connected = true,
                address = addr,
                name = name,
                brand = HeadsetBridgeAccess.brandLabelForName(name),
                left = hfp,
                right = hfp,
                box = -1,
                noiseMode = TwsClient.MODE_OFF,
                caps = if (hfp in 0..100) TwsClient.CAP_BATTERY_SINGLE else 0,
                spatial = null
            )
            publishEffectiveSnapshot(fallbackSnap, buildDriverNote(fallbackSnap, fallback = true))
        }
    }

    private fun readDeviceBattery(device: BluetoothDevice): Int {
        return try {
            val m = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            val v = m.invoke(device) as? Int ?: -1
            if (v in 0..100) v else -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun buildDriverNote(snap: HeadsetSnapshot, fallback: Boolean): String {
        if (!snap.connected) return "未连接耳机"
        return if (!fallback) {
            val capsDesc = if (snap.supportsNoise) "支持降噪与电量" else "已连接电量协议"
            "直连 ${snap.brand.ifBlank { "耳机" }} 协议 · $capsDesc"
        } else {
            val errPart = if (lastDriverError.isNotBlank()) "（私有协议: $lastDriverError）" else "（标准音频桥接）"
            "系统音频已连$errPart"
        }
    }

    private fun publishEffectiveSnapshot(snap: HeadsetSnapshot, note: String) {
        val changed = snap != lastPublishedSnap || note != lastPublishedNote
        lastPublishedSnap = snap
        lastPublishedNote = note
        if (changed) {
            WatchContactStore.updateBuds(snap, note)
        }
        bgExecutor.execute {
            try {
                ContactStateProvider.saveBudsCache(
                    context = applicationContext,
                    address = snap.address,
                    name = snap.name.ifBlank { "Xiaomi Buds" },
                    brand = snap.brand,
                    connected = snap.connected,
                    level = snap.summaryLevel,
                    left = snap.left,
                    right = snap.right,
                    box = snap.box,
                    noiseMode = snap.samsungNoiseControlName,
                    supportsNoise = snap.supportsNoise,
                    spatialSupported = snap.supportsSpatial,
                    spatialEnabled = snap.spatial == true
                )
                broadcastToSamsungNative(snap)
                if (changed) {
                    updateNotification(snap)
                    WatchLinkClient.pushWatchStatus(applicationContext)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun broadcastToSamsungNative(snap: HeadsetSnapshot) {
        val level = snap.summaryLevel
        val name = snap.name.ifBlank { "Xiaomi Buds" }

        // 1) 向每个目标系统包逐一定向发送显式包名广播（Android 14–16 不丢包）
        for (targetPkg in HookContracts.BUDS_BROADCAST_TARGETS) {
            try {
                val stateIntent = Intent(HookContracts.ACTION_BUDS_STATE).apply {
                    setPackage(targetPkg)
                    putExtra(HookContracts.EXTRA_ADDRESS, snap.address)
                    putExtra(HookContracts.EXTRA_NAME, name)
                    putExtra(HookContracts.EXTRA_BRAND, snap.brand)
                    putExtra(HookContracts.EXTRA_CONNECTED, snap.connected)
                    putExtra(HookContracts.EXTRA_LEVEL, level)
                    putExtra(HookContracts.EXTRA_BATTERY_L, snap.left)
                    putExtra(HookContracts.EXTRA_BATTERY_R, snap.right)
                    putExtra(HookContracts.EXTRA_BATTERY_C, snap.box)
                    putExtra(HookContracts.EXTRA_NOISE_MODE, snap.samsungNoiseControlName)
                    putExtra(HookContracts.EXTRA_SUPPORTS_NOISE, snap.supportsNoise)
                    putExtra(HookContracts.EXTRA_SPATIAL_SUPPORTED, snap.supportsSpatial)
                    putExtra(HookContracts.EXTRA_SPATIAL_ENABLED, snap.spatial == true)
                }
                sendBroadcast(stateIntent)

                if (snap.address.isNotBlank() && level in 1..100) {
                    sendBroadcast(
                        Intent(HookContracts.ACTION_LEGACY_EARBUDS_BATTERY).apply {
                            setPackage(targetPkg)
                            putExtra(HookContracts.EXTRA_ADDRESS, snap.address)
                            putExtra(HookContracts.EXTRA_LEVEL, level)
                        }
                    )
                }
            } catch (_: Throwable) {}
        }

        // 2) 直接按三星 BatteryTile 原生 WPC 协议广播（p027k1.g 实锤字段）
        try {
            val lVal = if (snap.connected) (if (snap.left >= 0) snap.left else level) else -1
            val rVal = if (snap.connected) (if (snap.right >= 0) snap.right else level) else -1
            val cVal = if (snap.connected) snap.box else -1
            val tileIntent = Intent(HookContracts.ACTION_SAMSUNG_TILE_BUDS_DATA).apply {
                setPackage(HookContracts.PKG_BATTERY_TILE)
                putExtra("left_battery", lVal.toString())
                putExtra("right_battery", rVal.toString())
                putExtra("case_battery", cVal.toString())
                putExtra("left_charging", "false")
                putExtra("right_charging", "false")
                putExtra("case_charging", "false")
                putExtra("connection_state", if (snap.connected) "connected" else "disconnected")
                putExtra("address", snap.address)
                putExtra("buds_name", if (snap.connected) name else "")
            }
            sendBroadcast(tileIntent)
        } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    private fun getParcelableDevice(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    private fun updateNotification(snap: HeadsetSnapshot) {
        val text = if (snap.connected) {
            val l = if (snap.left >= 0) "${snap.left}%" else "--"
            val r = if (snap.right >= 0) "${snap.right}%" else "--"
            "${snap.name} · L $l R $r"
        } else {
            "未连接耳机（连接后自动桥接原生控制器）"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildForegroundNotification(text))
    }

    private fun buildForegroundNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "原生耳机桥接", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("耳机原生桥接")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "headset_bridge"
        private const val NOTIF_ID = 102
        const val ACTION_REFRESH = "dev.watchcontact.watch.ACTION_REFRESH_BUDS"
        private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
        private const val ACTION_HF_IND_VALUE_CHANGED = "android.bluetooth.headset.action.HF_INDICATORS_VALUE_CHANGED"
        private const val EXTRA_HF_IND_ID = "android.bluetooth.headset.extra.HF_INDICATORS_IND_ID"
        private const val EXTRA_HF_IND_VALUE = "android.bluetooth.headset.extra.HF_INDICATORS_IND_VALUE"

        @Volatile var isRunning: Boolean = false
            private set

        fun start(context: Context, refresh: Boolean = false) {
            val i = Intent(context, HeadsetBridgeService::class.java).apply {
                if (refresh) action = ACTION_REFRESH
            }
            context.startForegroundService(i)
        }
    }
}
