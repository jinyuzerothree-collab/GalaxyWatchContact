package dev.watchcontact.phone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.view.KeyEvent
import dev.watchcontact.phone.hook.PhoneHookContracts
import dev.watchcontact.protocol.ContactProtocol
import dev.watchcontact.protocol.FusionDevice
import dev.watchcontact.protocol.FusionSnapshot
import dev.watchcontact.protocol.WatchStatusPayload
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手机端互联中枢前台服务：
 * 1. 启动 RFCOMM 服务端；
 * 2. 收到手表 WATCH_STATUS 后，广播给 MiConnectFusionHook 把三星手表真实注入小米融合设备中心；
 * 3. 收到手表屏幕共享帧后拉起系统级白弹窗（ScreenShareOverlay）；
 * 4. 收到手表响铃/媒体/音量/融合控制指令直接执行或路由；
 * 5. 把 MiConnectFusionHook 采集的周边小米生态设备同步给手表端 Wear M3 融合中心。
 */
class PhoneLinkService : Service() {

    private var serverThread: Thread? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingOfflineRunnable: Runnable? = null
    @Volatile private var lastWatchDid: String = ""
    @Volatile private var lastWatchName: String = "Galaxy Watch"
    @Volatile private var pendingConnectPopup: Boolean = false
    @Volatile private var lastConnectPopupAt: Long = 0L
    @Volatile private var lastDisconnectAt: Long = 0L
    @Volatile private var lastUnlockIslandAt: Long = 0L
    @Volatile private var miConnectHookActive: Boolean = false
    @Volatile private var nearbyDevices: List<FusionDevice> = emptyList()

    private val hookReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PhoneHookContracts.ACTION_FUSION_HOOK_STATUS -> {
                    miConnectHookActive = intent.getBooleanExtra(PhoneHookContracts.EXTRA_ACTIVE, false)
                    pushFusionSnapshotToWatch()
                }
                PhoneHookContracts.ACTION_NEARBY_DEVICES -> {
                    val raw = intent.getStringExtra(PhoneHookContracts.EXTRA_DEVICES_JSON) ?: "[]"
                    nearbyDevices = parseDeviceList(raw)
                    pushFusionSnapshotToWatch()
                }
                PhoneHookContracts.ACTION_FUSION_DOWNLINK_CMD -> {
                    // 小米融合设备中心发往三星手表的下行指令 -> 转推手表
                    val callType = intent.getIntExtra(PhoneHookContracts.EXTRA_CALL_TYPE, 0)
                    PhoneLinkHub.sendFusionEvent("mi_call_$callType")
                }
                "dev.watchcontact.ACTION_WATCH_UNLOCKED" -> {
                    val name = intent.getStringExtra(PhoneHookContracts.EXTRA_NAME) ?: lastWatchName
                    triggerUnlockIslandOnce(name)
                }
                dev.watchcontact.phone.hook.MiLinkWatchHook.ACTION_MILINK_FIND_WATCH -> {
                    val start = intent.getBooleanExtra("start", true)
                    PhoneLinkHub.sendFindWatch(start)
                }
                RoutinesTransportSync.ACTION_WATCH_MODE_EVENT -> {
                    val path = intent.getStringExtra("path").orEmpty()
                    val json = intent.getStringExtra("json").orEmpty()
                    RoutinesTransportSync.handleWatchModeEvent(applicationContext, path, json)
                }
                dev.watchcontact.phone.hook.HyperModesBridgeHook.ACTION_HYPERMODES_CHANGED -> {
                    RoutinesTransportSync.scheduleSync(applicationContext, force = true)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification("等待三星手表连接…"))

        val filter = IntentFilter().apply {
            addAction(PhoneHookContracts.ACTION_FUSION_HOOK_STATUS)
            addAction(PhoneHookContracts.ACTION_NEARBY_DEVICES)
            addAction(PhoneHookContracts.ACTION_FUSION_DOWNLINK_CMD)
            addAction("dev.watchcontact.ACTION_WATCH_UNLOCKED")
            addAction(dev.watchcontact.phone.hook.MiLinkWatchHook.ACTION_MILINK_FIND_WATCH)
            addAction(RoutinesTransportSync.ACTION_WATCH_MODE_EVENT)
            addAction(dev.watchcontact.phone.hook.HyperModesBridgeHook.ACTION_HYPERMODES_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(hookReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(hookReceiver, filter)
        }

        PhoneLinkHub.onConnectionChanged { linked, watchName ->
            lastWatchName = watchName
            updateNotification(if (linked) "已连接 $watchName" else "等待三星手表连接…")
            if (linked) {
                pendingOfflineRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingOfflineRunnable = null
                val now = System.currentTimeMillis()
                // 持久化 2 小时连接弹窗冷却（重启服务也不重置）+ 短暂断连（<5分钟）不弹，彻底杜绝时不时乱弹弹窗
                val persistedLastPopup = maxOf(lastConnectPopupAt, PhoneStateProvider.getLastConnectPopupAt(applicationContext))
                val briefReconnect = lastDisconnectAt > 0L && (now - lastDisconnectAt) < 5L * 60_000L
                val inCooldown = persistedLastPopup > 0L && (now - persistedLastPopup) < 2L * 60L * 60_000L
                if (!briefReconnect && !inCooldown &&
                    PhoneStateProvider.isFeatureEnabled(applicationContext, PhoneStateProvider.KEY_CONNECT_POPUP, true)
                ) {
                    if (PhoneLinkHub.lastWatchBattery in 0..100) {
                        pendingConnectPopup = false
                        lastConnectPopupAt = now
                        PhoneStateProvider.setLastConnectPopupAt(applicationContext, now)
                        WatchConnectPopup.show(applicationContext, watchName, PhoneLinkHub.lastWatchBattery)
                    } else {
                        pendingConnectPopup = true
                        mainHandler.postDelayed({
                            val t = System.currentTimeMillis()
                            val lastP = maxOf(lastConnectPopupAt, PhoneStateProvider.getLastConnectPopupAt(applicationContext))
                            if (pendingConnectPopup && PhoneLinkHub.watchConnected &&
                                (lastP == 0L || t - lastP >= 2L * 60L * 60_000L)
                            ) {
                                pendingConnectPopup = false
                                lastConnectPopupAt = t
                                PhoneStateProvider.setLastConnectPopupAt(applicationContext, t)
                                WatchConnectPopup.show(applicationContext, lastWatchName, PhoneLinkHub.lastWatchBattery)
                            }
                        }, 1500L)
                    }
                } else {
                    pendingConnectPopup = false
                }
                // 仅在手表真正连入时才按需激活生态同步各子模块（模式与日常程序直连 HyperModes 双向同步）
                RoutinesTransportSync.start(applicationContext)
                PhoneSystemSync.start(applicationContext)
                PhoneMediaMonitor.start(applicationContext) { pushFusionSnapshotToWatch() }
                PhoneLanDiscovery.start(applicationContext) { pushFusionSnapshotToWatch() }
                queryMiConnectNearby()
                pushFusionSnapshotToWatch()
                pushXiaomiWeatherToWatchPlugin()
            } else {
                lastDisconnectAt = System.currentTimeMillis()
                pendingConnectPopup = false
                ScreenShareOverlay.dismiss(applicationContext)
                // 手表断开后停止主动监听，但对手机端电量显示保留 45 秒重连宽限期，避免短暂 RFCOMM 抖动导致电量小组件闪烁消失
                PhoneLanDiscovery.stop()
                PhoneSystemSync.stop(applicationContext)
                pendingOfflineRunnable?.let { mainHandler.removeCallbacks(it) }
                val offlineTask = Runnable {
                    if (PhoneLinkHub.watchConnected) return@Runnable
                    PhoneLinkHub.lastWatchBattery = -1
                    if (lastWatchDid.isNotBlank()) {
                        broadcastWatchToMiConnect(lastWatchDid, lastWatchName, online = false, battery = -1)
                    }
                    publishWatchBatteryToHyperOS(
                        online = false,
                        did = lastWatchDid,
                        name = lastWatchName,
                        mac = PhoneLinkHub.connectedWatchMac,
                        battery = -1,
                        charging = false
                    )
                }
                pendingOfflineRunnable = offlineTask
                mainHandler.postDelayed(offlineTask, 45_000L)
            }
        }

        PhoneLinkHub.onFrame { frame -> handleWatchFrame(frame) }

        // 仅开启被动阻塞 RFCOMM server.accept()，手表未连接前不启动任何轮询/扫描/监听器
        serverThread = Thread({ PhoneLinkHub.serve(applicationContext) }, "GWContact-PhoneServer").apply {
            start()
        }
        // 响应 watch7plugin 发起的多城市小米天气拉取请求（绕开 Android 11+ 包可见性限制）
        try {
            val wRx = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    pushXiaomiWeatherToWatchPlugin()
                }
            }
            val wFilter = IntentFilter(dev.watchcontact.phone.hook.WatchSyncExtrasHook.ACTION_WEATHER_REQUEST)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(wRx, wFilter, Context.RECEIVER_EXPORTED)
            else @Suppress("DEPRECATION") registerReceiver(wRx, wFilter)
        } catch (_: Throwable) {}
        mainHandler.postDelayed({ pushXiaomiWeatherToWatchPlugin() }, 3000L)
    }

    private fun pushXiaomiWeatherToWatchPlugin() {
        Thread({
            try {
                val b = PhoneStateProvider.readXiaomiWeatherBundle(applicationContext)
                val json = b.getString("weather_json")
                val count = b.getInt("city_count", 0)
                if (!json.isNullOrBlank() && count > 0) {
                    for (pkg in dev.watchcontact.phone.hook.WatchSyncPluginHook.TARGET_PACKAGES) {
                        sendBroadcast(
                            Intent(dev.watchcontact.phone.hook.WatchSyncExtrasHook.ACTION_WEATHER_PUSH).apply {
                                setPackage(pkg)
                                putExtra("weather_json", json)
                                putExtra("city_count", count)
                            }
                        )
                    }
                }
            } catch (_: Throwable) {}
            try {
                val alarmsJson = PhoneStateProvider.readXiaomiAlarmsJson(applicationContext)
                if (alarmsJson.length > 4) {
                    for (pkg in dev.watchcontact.phone.hook.WatchSyncPluginHook.TARGET_PACKAGES) {
                        sendBroadcast(
                            Intent(dev.watchcontact.phone.hook.WatchSyncExtrasHook.ACTION_CLOCK_EVENT).apply {
                                setPackage(pkg)
                                putExtra("kind", "alarm_batch")
                                putExtra("payload", alarmsJson)
                            }
                        )
                    }
                }
            } catch (_: Throwable) {}
        }, "GWContact-WeatherPush").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_RING) {
            RingPhoneController.stop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        PhoneLanDiscovery.stop()
        PhoneSystemSync.stop(applicationContext)
        PhoneLinkHub.stop()
        PhoneSmsBridge.stopObserving(applicationContext)
        RingPhoneController.stop()
        ScreenShareOverlay.dismiss(applicationContext)
        try { unregisterReceiver(hookReceiver) } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleWatchFrame(frame: ContactProtocol.Frame) {
        val text = frame.text()
        when (frame.type) {
            ContactProtocol.FRAME_WATCH_STATUS -> {
                val status = WatchStatusPayload.fromJson(text) ?: return
                lastWatchDid = status.did
                lastWatchName = status.name
                PhoneLinkHub.lastWatchBattery = status.battery
                if (pendingConnectPopup && PhoneStateProvider.isFeatureEnabled(applicationContext, PhoneStateProvider.KEY_CONNECT_POPUP, true)) {
                    pendingConnectPopup = false
                    val now = System.currentTimeMillis()
                    val lastP = maxOf(lastConnectPopupAt, PhoneStateProvider.getLastConnectPopupAt(applicationContext))
                    if (now - lastP > 2L * 60L * 60_000L) {
                        lastConnectPopupAt = now
                        PhoneStateProvider.setLastConnectPopupAt(applicationContext, now)
                        WatchConnectPopup.show(applicationContext, status.name, status.battery)
                    }
                }
                broadcastWatchToMiConnect(status.did, status.name, online = true, battery = status.battery)
                publishWatchBatteryToHyperOS(
                    online = true,
                    did = status.did,
                    name = status.name,
                    mac = PhoneLinkHub.connectedWatchMac.ifBlank { status.mac },
                    battery = status.battery,
                    charging = status.charging
                )
                pushFusionSnapshotToWatch()
            }
            ContactProtocol.FRAME_SCREEN_FRAME -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                val active = o.optBoolean("active", true)
                if (!active) {
                    ScreenShareOverlay.dismiss(applicationContext)
                } else {
                    val img = o.optString("img", "")
                    val name = o.optString("name", lastWatchName)
                    if (img.isNotBlank()) {
                        ScreenShareOverlay.showOrUpdate(applicationContext, name, img)
                    }
                }
            }
            ContactProtocol.FRAME_FIND_DEVICE -> {
                val o = try { JSONObject(text) } catch (_: Throwable) { return }
                if (o.optString("target", "phone") == "phone") {
                    if (o.optString("action") == "start") {
                        RingPhoneController.start(applicationContext)
                    } else {
                        RingPhoneController.stop()
                    }
                }
            }
            ContactProtocol.FRAME_CAMERA_CMD -> {
                if (!CameraControlService.dispatchFromWatch(text)) {
                    try {
                        val intent = packageManager.getLaunchIntentForPackage("com.android.camera")
                            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent != null) startActivity(intent)
                    } catch (_: Throwable) {}
                }
            }
            ContactProtocol.FRAME_FUSION_CONTROL -> {
                handleFusionControl(text)
            }
            ContactProtocol.FRAME_SMS_SEND -> {
                dev.watchcontact.protocol.SmsSendRequest.fromJson(text)?.let { req ->
                    Thread { PhoneSmsBridge.sendFromWatch(applicationContext, req) }.start()
                }
            }
            ContactProtocol.FRAME_SYSTEM_SYNC -> {
                PhoneSystemSync.handleFromWatch(applicationContext, text)
            }
            ContactProtocol.FRAME_AUDIO_SYNC -> {
                Thread { PhoneRecorderSync.handleFrame(applicationContext, text) }.start()
            }
        }
    }

    private fun handleFusionControl(raw: String) {
        val o = try { JSONObject(raw) } catch (_: Throwable) { return }
        val deviceId = o.optString("deviceId", "")
        val isSelfPhone = deviceId.isBlank() || deviceId == "__xiaomi_phone__"
        val action = o.optString("action", "")
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        when (action) {
            "sync_devices" -> {
                PhoneLanDiscovery.refresh(applicationContext)
                queryMiConnectNearby()
                pushFusionSnapshotToWatch()
            }
            "ring" -> {
                val wantStop = o.optString("value") == "stop"
                if (isSelfPhone) {
                    if (wantStop) RingPhoneController.stop(notifyWatch = true)
                    else RingPhoneController.start(applicationContext)
                } else {
                    // 非手机小米生态设备（如小米平板）：先走手机端 com.milink.service 真实请求平板响铃，再试局域网伴侣端口
                    val targetName = o.optString("value", "")
                    sendBroadcast(
                        Intent(dev.watchcontact.phone.hook.MiLinkWatchHook.ACTION_MILINK_RING_REMOTE).apply {
                            setPackage("com.milink.service")
                            putExtra("device_id", deviceId)
                            putExtra("device_name", targetName)
                            putExtra("start", !wantStop)
                        }
                    )
                    Thread {
                        ringRemoteLanDevice(deviceId, !wantStop)
                        if (wantStop) PhoneLinkHub.sendFindPhoneStopped()
                    }.start()
                }
            }
            "media_toggle" -> {
                if (!isSelfPhone) {
                    Thread { forwardFusionControlToLanDevice(deviceId, "media_toggle", o.optString("value", "")) }.start()
                    return
                }
                if (!PhoneMediaMonitor.toggle()) {
                    sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                }
                pushSnapshotSoon()
            }
            "media_next" -> {
                if (!isSelfPhone) {
                    Thread { forwardFusionControlToLanDevice(deviceId, "media_next", o.optString("value", "")) }.start()
                    return
                }
                if (!PhoneMediaMonitor.next()) sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
                pushSnapshotSoon()
            }
            "media_prev" -> {
                if (!isSelfPhone) {
                    Thread { forwardFusionControlToLanDevice(deviceId, "media_prev", o.optString("value", "")) }.start()
                    return
                }
                if (!PhoneMediaMonitor.previous()) sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                pushSnapshotSoon()
            }
            "vol_up" -> {
                if (!isSelfPhone) {
                    Thread { forwardFusionControlToLanDevice(deviceId, "vol_up", o.optString("value", "")) }.start()
                    return
                }
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                pushSnapshotSoon()
            }
            "vol_down" -> {
                if (!isSelfPhone) {
                    Thread { forwardFusionControlToLanDevice(deviceId, "vol_down", o.optString("value", "")) }.start()
                    return
                }
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                pushSnapshotSoon()
            }
            "audio_handoff" -> {
                val targetName = o.optString("value", "")
                if (!isSelfPhone && targetName.isNotBlank()) {
                    // 1. 优先通过 HyperOS 4 原生 MiPlay 流转到平板 / 电脑 / 音箱 / 电视
                    try {
                        sendBroadcast(Intent(dev.watchcontact.phone.hook.MiLinkWatchHook.ACTION_MILINK_CIRCULATE_AUDIO).apply {
                            setPackage("com.milink.service")
                            putExtra("device_id", deviceId)
                            putExtra("device_name", targetName)
                            putExtra("cancel", false)
                        })
                    } catch (_: Throwable) {}
                    // 2. 蓝牙耳机同步尝试系统蓝牙 A2DP 路由切换
                    switchAudioToBluetoothDevice(targetName)
                } else {
                    routeAudioToWatch()
                }
            }
            "audio_handoff_cancel" -> {
                val targetName = o.optString("value", "")
                try {
                    sendBroadcast(Intent(dev.watchcontact.phone.hook.MiLinkWatchHook.ACTION_MILINK_CIRCULATE_AUDIO).apply {
                        setPackage("com.milink.service")
                        putExtra("device_id", deviceId)
                        putExtra("device_name", targetName)
                        putExtra("cancel", true)
                    })
                } catch (_: Throwable) {}
            }
            "open_mi_find" -> {
                Thread {
                    try {
                        Runtime.getRuntime().exec(
                            arrayOf("su", "-c", "monkey -p com.xiaomi.finddevice -c android.intent.category.LAUNCHER 1")
                        ).waitFor()
                    } catch (_: Throwable) {}
                }.start()
            }
        }
    }

    private fun triggerUnlockIslandOnce(watchName: String) {
        val now = System.currentTimeMillis()
        if (now - lastUnlockIslandAt < 4000L) return
        lastUnlockIslandAt = now
        WatchConnectPopup.showUnlockIsland(applicationContext, watchName)
    }

    private fun sendMediaKey(am: AudioManager?, code: Int) {
        try {
            am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        } catch (_: Throwable) {}
        // Android 15+ 后台服务 dispatchMediaKeyEvent 可能被忽略，Root 注入 input keyevent 100% 可靠
        Thread {
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "input keyevent $code")).waitFor()
            } catch (_: Throwable) {}
        }.start()
    }

    @Volatile private var cachedLanPeerIp: String? = null
    @Volatile private var cachedLanPeerAt: Long = 0L

    private fun resolveLanPeerIp(deviceId: String, hintName: String = ""): String? {
        val ipRegex = Regex("(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})")
        ipRegex.find(deviceId)?.value?.let { return it }
        // 1. 从局域网发现列表按名称或平板类型匹配 IP
        val lanDevs = PhoneLanDiscovery.snapshot()
        val matched = lanDevs.firstOrNull { d ->
            d.id.equals(deviceId, ignoreCase = true) ||
                (hintName.isNotBlank() && (d.name.contains(hintName, true) || hintName.contains(d.name, true))) ||
                d.type == "pad" || d.type == "tablet"
        } ?: lanDevs.firstOrNull { ipRegex.containsMatchIn(it.id) }
        matched?.let { ipRegex.find(it.id)?.value }?.let { return it }

        // 2. 按需探测局域网邻居中监听 19876 伴侣端口的平板（零后台扫描，命中后缓存 60s）
        val now = System.currentTimeMillis()
        val prev = cachedLanPeerIp
        if (!prev.isNullOrBlank() && now - cachedLanPeerAt < 60_000L) return prev

        val candidates = LinkedHashSet<String>()
        try {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "ip neigh show 2>/dev/null; cat /proc/net/arp 2>/dev/null"))
            val text = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            for (m in ipRegex.findAll(text)) {
                val ip = m.value
                if (!ip.startsWith("127.") && !ip.endsWith(".1") && !ip.endsWith(".255")) {
                    candidates.add(ip)
                }
            }
        } catch (_: Throwable) {}
        for (ip in candidates) {
            try {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress(ip, PhoneLinkHub.LAN_PORT), 350)
                }
                cachedLanPeerIp = ip
                cachedLanPeerAt = now
                return ip
            } catch (_: Throwable) {}
        }
        return null
    }

    /** 尝试通过局域网直连目标设备（如小米平板）的伴侣端口 19876 触发响铃 */
    private fun ringRemoteLanDevice(deviceId: String, start: Boolean): Boolean {
        val ip = resolveLanPeerIp(deviceId) ?: return false
        return try {
            java.net.Socket().use { sock ->
                sock.connect(java.net.InetSocketAddress(ip, PhoneLinkHub.LAN_PORT), 2000)
                val out = java.io.DataOutputStream(sock.getOutputStream())
                val payload = JSONObject().apply {
                    put("target", "phone")
                    put("action", if (start) "start" else "stop")
                }.toString().toByteArray(Charsets.UTF_8)
                ContactProtocol.writeFrame(out, ContactProtocol.FRAME_FIND_DEVICE, payload)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 通过局域网伴侣端口 19876 远程控制平板音乐播放 / 切歌 / 音量 */
    private fun forwardFusionControlToLanDevice(deviceId: String, action: String, value: String): Boolean {
        val ip = resolveLanPeerIp(deviceId, value) ?: return false
        return try {
            java.net.Socket().use { sock ->
                sock.connect(java.net.InetSocketAddress(ip, PhoneLinkHub.LAN_PORT), 2000)
                val out = java.io.DataOutputStream(sock.getOutputStream())
                val payload = JSONObject().apply {
                    put("deviceId", "__xiaomi_phone__")
                    put("action", action)
                    put("value", value)
                }.toString().toByteArray(Charsets.UTF_8)
                ContactProtocol.writeFrame(out, ContactProtocol.FRAME_FUSION_CONTROL, payload)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun pushSnapshotSoon() {
        android.os.Handler(mainLooper).postDelayed({ pushFusionSnapshotToWatch() }, 500)
    }

    /** 将手机音频直接流转到三星手表播放（优先切换蓝牙活跃音频设备到已连接的 Galaxy Watch） */
    private fun routeAudioToWatch() {
        val watchTarget = PhoneLinkHub.connectedWatchMac.ifBlank { lastWatchName.ifBlank { "Galaxy Watch" } }
        switchAudioToBluetoothDevice(watchTarget)
        // 同时若手表仅支持 HFP/Communication 音频通路，尝试启用蓝牙通信音频路由
        Thread {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return@Thread
                if (Build.VERSION.SDK_INT >= 31) {
                    val btDev = am.availableCommunicationDevices.firstOrNull { d ->
                        val name = d.productName?.toString().orEmpty()
                        name.contains("Galaxy Watch", ignoreCase = true) || name.contains("SM-L300", ignoreCase = true)
                    }
                    if (btDev != null) {
                        am.setCommunicationDevice(btDev)
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    /** 将手机媒体音频输出真实切换到指定的已配对蓝牙耳机 */
    private fun switchAudioToBluetoothDevice(targetNameOrMac: String) {
        Thread {
            try {
                val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager ?: return@Thread
                val adapter = bm.adapter ?: return@Thread
                val dev = try {
                    adapter.bondedDevices?.firstOrNull { d ->
                        val n = try { d.name.orEmpty() } catch (_: Throwable) { "" }
                        d.address.equals(targetNameOrMac, ignoreCase = true) ||
                            n.equals(targetNameOrMac, ignoreCase = true) ||
                            (targetNameOrMac.length >= 3 && n.contains(targetNameOrMac, ignoreCase = true))
                    }
                } catch (_: SecurityException) { null } ?: return@Thread

                // 通过反射调用 BluetoothAdapter.setActiveDevice(dev, ACTIVE_DEVICE_ALL=2) 切换系统音频路由
                try {
                    val m = adapter.javaClass.getMethod("setActiveDevice", android.bluetooth.BluetoothDevice::class.java, Int::class.javaPrimitiveType)
                    m.invoke(adapter, dev, 2)
                } catch (_: Throwable) {}

                // 同时触发 A2DP 连接确保耳机立即激活
                adapter.getProfileProxy(applicationContext, object : android.bluetooth.BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: android.bluetooth.BluetoothProfile) {
                        try {
                            val connectMethod = proxy.javaClass.getMethod("connect", android.bluetooth.BluetoothDevice::class.java)
                            connectMethod.invoke(proxy, dev)
                        } catch (_: Throwable) {}
                        try {
                            val activeMethod = proxy.javaClass.getMethod("setActiveDevice", android.bluetooth.BluetoothDevice::class.java)
                            activeMethod.invoke(proxy, dev)
                        } catch (_: Throwable) {}
                        adapter.closeProfileProxy(profile, proxy)
                    }
                    override fun onServiceDisconnected(profile: Int) {}
                }, android.bluetooth.BluetoothProfile.A2DP)
            } catch (_: Throwable) {}
        }.start()
    }

    private fun broadcastWatchToMiConnect(did: String, name: String, online: Boolean, battery: Int) {
        sendBroadcast(
            Intent(PhoneHookContracts.ACTION_INJECT_WATCH).apply {
                setPackage(PhoneHookContracts.MI_CONNECT_PKG)
                putExtra(PhoneHookContracts.EXTRA_DID, did)
                putExtra(PhoneHookContracts.EXTRA_NAME, name)
                putExtra(PhoneHookContracts.EXTRA_ONLINE, online)
                putExtra(PhoneHookContracts.EXTRA_BATTERY, battery)
            }
        )
    }

    private fun publishWatchBatteryToHyperOS(
        online: Boolean,
        did: String,
        name: String,
        mac: String,
        battery: Int,
        charging: Boolean
    ) {
        PhoneStateProvider.saveWatchState(
            context = applicationContext,
            online = online,
            did = did,
            name = name,
            mac = mac,
            battery = battery,
            charging = charging
        )
        val targets = PhoneHookContracts.BATTERY_WIDGET_TARGETS + "com.milink.service"
        for (targetPkg in targets) {
            try {
                sendBroadcast(
                    Intent(PhoneHookContracts.ACTION_WATCH_BATTERY_UPDATE).apply {
                        setPackage(targetPkg)
                        putExtra(PhoneHookContracts.EXTRA_ONLINE, online)
                        putExtra(PhoneHookContracts.EXTRA_DID, did)
                        putExtra(PhoneHookContracts.EXTRA_NAME, name)
                        putExtra(PhoneHookContracts.EXTRA_MAC, mac)
                        putExtra(PhoneHookContracts.EXTRA_BATTERY, battery)
                        putExtra(PhoneHookContracts.EXTRA_CHARGING, charging)
                    }
                )
            } catch (_: Throwable) {}
        }
    }

    private fun queryMiConnectNearby() {
        sendBroadcast(
            Intent(PhoneHookContracts.ACTION_QUERY_NEARBY).apply {
                setPackage(PhoneHookContracts.MI_CONNECT_PKG)
            }
        )
    }

    private fun pushFusionSnapshotToWatch() {
        val bmIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bmIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bmIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val selfNames = buildSet {
            add(normalizeDeviceKey(Build.MODEL))
            add(normalizeDeviceKey(Build.DEVICE))
            try {
                val devName = android.provider.Settings.Global.getString(contentResolver, "device_name")
                if (!devName.isNullOrBlank()) add(normalizeDeviceKey(devName))
            } catch (_: Throwable) {}
        }.filter { it.isNotBlank() }.toSet()

        PhoneMediaMonitor.refreshActive(applicationContext)
        val mergedByKey = LinkedHashMap<String, FusionDevice>()
        val seenTypes = HashSet<String>()
        fun addDedup(d: FusionDevice, fromFallback: Boolean) {
            val key = normalizeDeviceKey(d.name).ifBlank { d.id.lowercase() }
            if (d.type == "phone" || key in selfNames) return
            // 若 MiConnect 已上报平板，不再把蓝牙配对兜底扫描出的同名/别名平板重复列成两个
            if (fromFallback && d.type == "pad" && "pad" in seenTypes) return
            seenTypes.add(d.type)
            val existing = mergedByKey[key]
            if (existing == null) {
                mergedByKey[key] = d
            } else {
                // 优先保留在线、有电量、非纯 LAN 扫描的条目
                val betterOnline = d.online && !existing.online
                val betterBat = d.battery in 0..100 && existing.battery !in 0..100
                if (betterOnline || betterBat) {
                    mergedByKey[key] = existing.copy(
                        online = existing.online || d.online,
                        battery = if (d.battery in 0..100) d.battery else existing.battery,
                        activeAudio = existing.activeAudio || d.activeAudio
                    )
                }
            }
        }
        for (d in nearbyDevices) addDedup(d, fromFallback = false)
        for (d in PhoneLanDiscovery.snapshot()) addDedup(d, fromFallback = true)

        val amVol = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val volPct = if (amVol != null) {
            val cur = amVol.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = amVol.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            (cur * 100 / max).coerceIn(0, 100)
        } else -1

        val snap = FusionSnapshot(
            phoneName = Build.MODEL,
            phoneBattery = pct,
            fusionHookActive = miConnectHookActive,
            devices = mergedByKey.values.toList(),
            mediaPlaying = PhoneMediaMonitor.playing,
            mediaTitle = PhoneMediaMonitor.title,
            mediaArtist = PhoneMediaMonitor.artist,
            mediaApp = PhoneMediaMonitor.app,
            phoneIp = resolveLocalIpv4(),
            mediaArtB64 = PhoneMediaMonitor.artB64,
            mediaPositionMs = PhoneMediaMonitor.positionMs,
            mediaDurationMs = PhoneMediaMonitor.durationMs,
            mediaUpdatedAt = PhoneMediaMonitor.updatedAt,
            phoneVolumePct = volPct
        )
        PhoneLinkHub.sendFusionSnapshot(snap)
    }

    private fun normalizeDeviceKey(raw: String): String =
        raw.lowercase().replace(Regex("[\\s\\-_()（）]+"), "")

    private fun resolveLocalIpv4(): String {
        return try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces()
            var best = ""
            while (ifs != null && ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) {
                        best = a.hostAddress.orEmpty()
                        if (nif.name.startsWith("wlan")) return best
                    }
                }
            }
            best
        } catch (_: Throwable) {
            ""
        }
    }

    private fun parseDeviceList(raw: String): List<FusionDevice> = try {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { add(FusionDevice.fromJson(it)) }
            }
        }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "手表生态互联链路", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Galaxy Watch Contact")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "phone_contact_link"
        private const val NOTIF_ID = 201
        const val ACTION_STOP_RING = "dev.watchcontact.phone.STOP_RING"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, PhoneLinkService::class.java))
        }
    }
}
