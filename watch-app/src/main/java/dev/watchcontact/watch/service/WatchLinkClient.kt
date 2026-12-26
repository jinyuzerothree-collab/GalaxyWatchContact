package dev.watchcontact.watch.service

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import dev.watchcontact.protocol.WatchStatusPayload
import dev.watchcontact.watch.state.WatchContactStore
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手表端蓝牙 RFCOMM 链路单例（客户端，自动断线重连）。
 * 与手机端 PhoneLinkHub 共享 ContactProtocol 帧格式。
 */
object WatchLinkClient {

    private const val TAG = "GWContact/WatchLink"

    @Volatile var linked: Boolean = false; private set
    @Volatile private var dout: DataOutputStream? = null
    @Volatile private var sockRef: android.bluetooth.BluetoothSocket? = null
    @Volatile private var lanOut: DataOutputStream? = null
    @Volatile private var lanSock: java.net.Socket? = null
    @Volatile private var targetPhoneIp: String = ""
    @Volatile private var loopRunning = false
    @Volatile private var screenOn = true
    @Volatile private var ultraPowerSave = false
    val lanFastActive: Boolean get() = lanOut != null

    fun setScreenOn(on: Boolean) {
        screenOn = on
    }

    fun setUltraPowerSave(active: Boolean) {
        ultraPowerSave = active
        if (active) disconnectLan()
    }
    private val connecting = AtomicBoolean(false)
    private val wakeLockObj = Object()
    @Volatile private var manualWakeRequested = false
    private val listeners = CopyOnWriteArrayList<(ContactProtocol.Frame) -> Unit>()
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "GWContact-WatchWriter").apply { isDaemon = true }
    }

    fun onFrame(listener: (ContactProtocol.Frame) -> Unit) {
        listeners.add(listener)
    }

    fun send(type: Int, payload: ByteArray): Boolean {
        if (!linked && lanOut == null) return false
        if (type == ContactProtocol.FRAME_SCREEN_FRAME && lanOut == null && targetPhoneIp.isNotBlank()) {
            connectLanOnDemand(targetPhoneIp)
        }
        writer.execute {
            try {
                val fast = lanOut
                if (fast != null && type == ContactProtocol.FRAME_SCREEN_FRAME) {
                    try {
                        writeLan(fast, type, payload)
                        return@execute
                    } catch (_: Throwable) {
                        lanOut = null
                        try { lanSock?.close() } catch (_: Throwable) {}
                    }
                }
                write(type, payload)
            } catch (t: Throwable) {
                Log.w(TAG, "send(0x${type.toString(16)}) failed: $t")
                try { sockRef?.close() } catch (_: Throwable) {}
            }
        }
        return true
    }

    @Synchronized
    private fun writeLan(o: DataOutputStream, type: Int, payload: ByteArray) {
        ContactProtocol.writeFrame(o, type, payload)
    }

    /** 仅记录手机局域网 IP，平时不常驻 Wi-Fi TCP 连接（省电）；仅投屏/相机取景按需拉起 */
    fun updatePhoneLanIp(ip: String) {
        if (ip.isBlank()) return
        targetPhoneIp = ip
    }

    fun disconnectLan() {
        lanOut = null
        try { lanSock?.close() } catch (_: Throwable) {}
        lanSock = null
    }

    private val lanConnecting = AtomicBoolean(false)

    private fun connectLanOnDemand(ip: String) {
        if (ip.isBlank() || lanOut != null || !lanConnecting.compareAndSet(false, true)) return
        Thread({
            try {
                try { lanSock?.close() } catch (_: Throwable) {}
                val s = java.net.Socket()
                s.tcpNoDelay = true
                s.connect(java.net.InetSocketAddress(ip, 19876), 2500)
                lanSock = s
                val inp = DataInputStream(s.getInputStream())
                val outp = DataOutputStream(s.getOutputStream())
                lanOut = outp
                Log.i(TAG, "Connected LAN fast stream (on-demand) -> $ip:19876")
                try {
                    while (loopRunning && lanSock === s) {
                        val f = ContactProtocol.readFrame(inp)
                        listeners.forEach { it(f) }
                    }
                } finally {
                    if (lanOut === outp) lanOut = null
                    if (lanSock === s) lanSock = null
                    try { s.close() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
            } finally {
                lanConnecting.set(false)
            }
        }, "GWContact-WatchLan").apply { isDaemon = true; start() }
    }

    fun sendJson(type: Int, json: JSONObject): Boolean =
        send(type, json.toString().toByteArray(Charsets.UTF_8))

    fun sendFindPhone(start: Boolean): Boolean = sendJson(
        ContactProtocol.FRAME_FIND_DEVICE,
        JSONObject().apply {
            put("target", "phone")
            put("action", if (start) "start" else "stop")
        }
    )

    fun sendFusionControl(deviceId: String, action: String, value: String = ""): Boolean = sendJson(
        ContactProtocol.FRAME_FUSION_CONTROL,
        JSONObject().apply {
            put("deviceId", deviceId)
            put("action", action)
            put("value", value)
        }
    )

    fun sendCameraCommand(msgId: String, value: String, rawJson: String): Boolean = sendJson(
        ContactProtocol.FRAME_CAMERA_CMD,
        JSONObject().apply {
            put("msgId", msgId)
            put("value", value)
            put("raw", rawJson)
            put("cmd", mapSamsungMsgToSimpleCmd(msgId, value))
        }
    )

    fun sendSmsToPhone(req: dev.watchcontact.protocol.SmsSendRequest): Boolean =
        sendJson(ContactProtocol.FRAME_SMS_SEND, req.toJson())

    fun pushWatchStatus(context: Context): Boolean {
        if (!linked) return false
        val payload = collectWatchStatus(context)
        return sendJson(ContactProtocol.FRAME_WATCH_STATUS, payload.toJson())
    }

    fun requestReconnect() {
        try { sockRef?.close() } catch (_: Throwable) {}
        try { dout?.close() } catch (_: Throwable) {}
        dout = null
        linked = false
        notifyPhoneConnected(manual = true)
    }

    /** 收到系统蓝牙 ACL_CONNECTED 或用户手动点重连时唤醒被动等待线程 */
    fun notifyPhoneConnected(manual: Boolean = false) {
        if (manual) manualWakeRequested = true
        synchronized(wakeLockObj) {
            wakeLockObj.notifyAll()
        }
    }

    /** 收到手机蓝牙 ACL_DISCONNECTED 时立即断开僵尸链路，回归纯被动等待 */
    fun notifyPhoneDisconnected() {
        try { sockRef?.close() } catch (_: Throwable) {}
        try { dout?.close() } catch (_: Throwable) {}
        dout = null
        linked = false
        disconnectLan()
    }

    private fun waitForPhoneTrigger(timeoutMs: Long = 0L) {
        synchronized(wakeLockObj) {
            try {
                if (timeoutMs > 0L) wakeLockObj.wait(timeoutMs) else wakeLockObj.wait()
            } catch (_: InterruptedException) {}
        }
    }

    private fun isDeviceAclConnected(device: BluetoothDevice): Boolean {
        return try {
            val m = BluetoothDevice::class.java.getMethod("isConnected")
            (m.invoke(device) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    /** 前台恢复时主动探活 + 刷新手机电量与生态设备列表 */
    fun probeAliveAndSync(context: Context) {
        if (!linked) return
        send(ContactProtocol.FRAME_PING, ByteArray(0))
        pushWatchStatus(context)
        sendFusionControl("self", "sync_devices")
    }

    fun startLoopIfNeeded(context: Context, onStateChange: (Boolean, String) -> Unit) {
        if (loopRunning) return
        loopRunning = true
        val appCtx = context.applicationContext
        Thread({
            runLoop(appCtx, onStateChange)
        }, "GWContact-RFCOMM").start()
    }

    private fun runLoop(context: Context, onStateChange: (Boolean, String) -> Unit) {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        var consecutiveFails = 0
        while (loopRunning) {
            if (!connecting.compareAndSet(false, true)) {
                Thread.sleep(300)
                continue
            }
            try {
                val btOn = try { adapter?.isEnabled == true } catch (_: Throwable) { false }
                val phone = if (btOn) pickBondedPhone(adapter) else null
                if (phone == null) {
                    linked = false
                    consecutiveFails = 0
                    onStateChange(false, if (btOn) "等待配对手机连接" else "蓝牙未开启，等待连接")
                    waitForPhoneTrigger()
                    continue
                }
                val aclUp = isDeviceAclConnected(phone)
                val manual = manualWakeRequested
                manualWakeRequested = false
                if (!aclUp && !manual) {
                    // 纯被动等待：手机蓝牙 ACL 未连上手表时绝不主动 SDP/Page 寻呼（零射频耗电）
                    linked = false
                    consecutiveFails = 0
                    onStateChange(false, "等待手机连接…")
                    waitForPhoneTrigger()
                    continue
                }
                val phoneName = try { phone.name ?: "小米手机" } catch (_: SecurityException) { "小米手机" }
                onStateChange(false, "正在接入 $phoneName…")

                val socket = phone.createRfcommSocketToServiceRecord(ContactProtocol.SPP_UUID)
                socket.connect()
                consecutiveFails = 0
                sockRef = socket
                linked = true
                val input = DataInputStream(socket.inputStream)
                val output = DataOutputStream(socket.outputStream)
                dout = output
                val connectedAt = System.currentTimeMillis()
                val lastRxAt = java.util.concurrent.atomic.AtomicLong(0L)
                onStateChange(true, "已连接 $phoneName")

                // 极低功耗心跳：亮屏 90s / 熄屏 180s / 极致省电 300s，断连主要靠 socket EOF + ACL_DISCONNECTED 实时触发
                send(ContactProtocol.FRAME_PING, ByteArray(0))
                pushWatchStatus(context)
                sendFusionControl("self", "sync_devices")

                val heartbeat = Thread({
                    var ticks = 0
                    try {
                        while (loopRunning && dout === output) {
                            val stepMs = when {
                                ticks == 0 -> 10_000L
                                ultraPowerSave -> 300_000L
                                !screenOn -> 180_000L
                                else -> 90_000L
                            }
                            Thread.sleep(stepMs)
                            if (dout !== output) break
                            ticks++
                            val now = System.currentTimeMillis()
                            val rx = lastRxAt.get()
                            if (rx == 0L && now - connectedAt > 9_000L) {
                                Log.w(TAG, "no handshake reply from phone within 9s, closing zombie socket")
                                try { socket.close() } catch (_: Throwable) {}
                                break
                            }
                            val maxSilentMs = 1_800_000L
                            if (rx > 0L && now - rx > maxSilentMs) {
                                Log.w(TAG, "no PONG/frame from phone for 30m, closing stale socket")
                                try { socket.close() } catch (_: Throwable) {}
                                break
                            }
                            send(ContactProtocol.FRAME_PING, ByteArray(0))
                            if (ticks % 2 == 0) {
                                pushWatchStatus(context)
                            }
                        }
                    } catch (_: InterruptedException) {
                    } catch (_: Throwable) {
                        try { socket.close() } catch (_: Throwable) {}
                    }
                }, "GWContact-Heartbeat").apply { isDaemon = true; start() }

                try {
                    while (loopRunning) {
                        val frame = ContactProtocol.readFrame(input)
                        lastRxAt.set(System.currentTimeMillis())
                        if (frame.type == ContactProtocol.FRAME_PING) {
                            send(ContactProtocol.FRAME_PONG, frame.payload)
                            pushWatchStatus(context)
                        } else if (frame.type != ContactProtocol.FRAME_PONG) {
                            listeners.forEach { it(frame) }
                        }
                    }
                } finally {
                    heartbeat.interrupt()
                    linked = false
                    dout = null
                    sockRef = null
                    disconnectLan()
                    try { socket.close() } catch (_: Throwable) {}
                    onStateChange(false, "等待手机连接…")
                }
            } catch (se: SecurityException) {
                linked = false
                onStateChange(false, "缺少蓝牙连接权限")
                waitForPhoneTrigger(60_000L)
            } catch (t: Throwable) {
                consecutiveFails++
                Log.w(TAG, "RFCOMM connect attempt #$consecutiveFails failed: $t")
                linked = false
                // 仅当手机 ACL 在线时快速退避重试 4 次（1.5s -> 3s -> 6s -> 12s，秒跟手机冷启动），之后挂起不再主动寻呼
                if (consecutiveFails <= 4) {
                    val delayMs = when (consecutiveFails) {
                        1 -> 1_500L
                        2 -> 3_000L
                        3 -> 6_000L
                        else -> 12_000L
                    }
                    onStateChange(false, "等待手机伴侣就绪…")
                    waitForPhoneTrigger(delayMs)
                } else {
                    consecutiveFails = 0
                    onStateChange(false, "等待手机连接…")
                    waitForPhoneTrigger()
                }
            } finally {
                connecting.set(false)
            }
        }
    }

    @Synchronized
    private fun write(type: Int, payload: ByteArray) {
        val out = dout ?: throw IOException("not linked")
        ContactProtocol.writeFrame(out, type, payload)
    }

    private fun pickBondedPhone(adapter: BluetoothAdapter?): BluetoothDevice? {
        val bonded = try { adapter?.bondedDevices } catch (_: SecurityException) { null } ?: return null
        fun isEarbuds(dev: BluetoothDevice): Boolean {
            val cls = try { dev.bluetoothClass?.majorDeviceClass } catch (_: SecurityException) { null }
            if (cls == BluetoothClass.Device.Major.AUDIO_VIDEO) return true
            val n = try { dev.name ?: "" } catch (_: SecurityException) { "" }.lowercase()
            return n.contains("buds") || n.contains("airdots") || n.contains("earphone") ||
                n.contains("headset") || n.contains("耳机")
        }
        fun isPhoneClass(dev: BluetoothDevice): Boolean = try {
            dev.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE
        } catch (_: SecurityException) { false }
        fun isXiaomiName(dev: BluetoothDevice): Boolean {
            val n = try { dev.name ?: "" } catch (_: SecurityException) { "" }
            return n.contains("Xiaomi", true) || n.contains("Redmi", true) ||
                n.contains("MI ", true) || n.contains("POCO", true) || n.contains("手机", false)
        }
        val nonAudio = bonded.filterNot { isEarbuds(it) }
        return nonAudio.firstOrNull { isPhoneClass(it) && isXiaomiName(it) }
            ?: nonAudio.firstOrNull { isPhoneClass(it) }
            ?: nonAudio.firstOrNull { isXiaomiName(it) }
            ?: nonAudio.firstOrNull()
    }

    private fun collectWatchStatus(context: Context): WatchStatusPayload {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val btName = try { bm?.adapter?.name } catch (_: SecurityException) { null } ?: Build.MODEL
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val aid = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "gw7"
        val buds = WatchContactStore.state.value.buds
        return WatchStatusPayload(
            did = "gw_contact_$aid",
            name = btName,
            model = Build.MODEL,
            mac = "", // 绝不填耳机 MAC，避免手机端电量 Hook 把手表电量误串到蓝牙耳机上
            battery = pct,
            charging = charging,
            budsName = if (buds.connected) buds.name else "",
            budsBatteryL = buds.left,
            budsBatteryR = buds.right,
            budsBatteryC = buds.box
        )
    }

    private fun mapSamsungMsgToSimpleCmd(msgId: String, value: String): String = when (msgId) {
        "request-camera-start", "notify-camera-controller-app-launched" -> "open"
        "request-take-picture" -> "shot"
        "request-start-recording" -> "record_start"
        "request-stop-recording" -> "record_stop"
        "set-lens-state" -> "switch"
        "request-switch-to-photo" -> "mode_photo"
        "request-switch-to-video" -> "mode_video"
        "set-shooting-mode" -> "mode_toggle"
        "increase-zoom-value" -> "zoom_in"
        "decrease-zoom-value" -> "zoom_out"
        "request-camera-terminate" -> "close"
        else -> value.ifBlank { msgId }
    }
}
