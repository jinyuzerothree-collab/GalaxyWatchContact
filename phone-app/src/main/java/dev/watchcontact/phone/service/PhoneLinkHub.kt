package dev.watchcontact.phone.service

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import dev.watchcontact.protocol.FusionSnapshot
import dev.watchcontact.protocol.IslandCard
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 手机端蓝牙 RFCOMM 服务端中枢（兼容原 LinkHub 协议 + 0x12..0x18 生态互联扩展帧）。
 */
object PhoneLinkHub {

    private const val TAG = "GWContact/PhoneLink"

    private val queue = ConcurrentLinkedQueue<ContactProtocol.Frame>()
    private val listeners = CopyOnWriteArrayList<(ContactProtocol.Frame) -> Unit>()
    private val connectionListeners = CopyOnWriteArrayList<(Boolean, String) -> Unit>()
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GWContact-PhoneWriter").apply { isDaemon = true }
    }

    @Volatile private var out: DataOutputStream? = null
    @Volatile private var activeSocket: BluetoothSocket? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var lanOut: DataOutputStream? = null
    @Volatile private var lanSocket: java.net.Socket? = null
    @Volatile private var lanServer: java.net.ServerSocket? = null
    val lanConnected: Boolean get() = lanOut != null
    const val LAN_PORT = 19876
    @Volatile var connectedWatchName: String = ""; private set
    @Volatile var connectedWatchMac: String = ""; private set
    @Volatile var lastWatchBattery: Int = -1
    @Volatile var watchConnected: Boolean = false; private set
    @Volatile var running: Boolean = false; private set

    fun onFrame(listener: (ContactProtocol.Frame) -> Unit) {
        listeners.add(listener)
    }

    fun onConnectionChanged(listener: (Boolean, String) -> Unit) {
        connectionListeners.add(listener)
    }

    fun sendCard(card: IslandCard): Boolean =
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_CARD, card.toJson().toString().toByteArray(Charsets.UTF_8)))

    fun sendFusionSnapshot(snapshot: FusionSnapshot): Boolean =
        enqueue(
            ContactProtocol.Frame(
                ContactProtocol.FRAME_FUSION_DEVICES,
                snapshot.toJson().toString().toByteArray(Charsets.UTF_8)
            )
        )

    fun sendScreenShareStart(): Boolean {
        val json = JSONObject().apply { put("active", true) }
        return enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_SCREEN_FRAME, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendScreenShareStop(): Boolean {
        val json = JSONObject().apply { put("active", false) }
        return enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_SCREEN_FRAME, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendFindWatch(start: Boolean): Boolean {
        val json = JSONObject().apply {
            put("target", "watch")
            put("action", if (start) "start" else "stop")
        }
        return enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_FIND_DEVICE, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendFindPhoneStopped(): Boolean {
        val json = JSONObject().apply {
            put("target", "phone")
            put("action", "stopped")
        }
        return enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_FIND_DEVICE, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendCameraState(msgId: String, value: String = "") {
        val json = JSONObject().apply {
            put("msgId", msgId)
            put("value", value)
        }
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_CAMERA_STATE, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendCameraPreview(base64Jpeg: String, type: Int = 0) {
        val json = JSONObject().apply {
            put("img", base64Jpeg)
            put("type", type)
            put("time", System.currentTimeMillis())
        }
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_CAMERA_PREVIEW, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendFusionEvent(event: String) {
        val json = JSONObject().apply { put("event", event) }
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_FUSION_EVENT, json.toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendSmsResult(result: dev.watchcontact.protocol.SmsSendResult) {
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_SMS_SEND_RESULT, result.toJson().toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendSmsSync(items: List<dev.watchcontact.protocol.SmsRecord>) {
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_SMS_SYNC, dev.watchcontact.protocol.SmsRecord.listToJson(items).toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendSmsIncoming(record: dev.watchcontact.protocol.SmsRecord) {
        enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_SMS_INCOMING, record.toJson().toString().toByteArray(Charsets.UTF_8)))
    }

    fun sendSystemSync(action: String, extra: JSONObject = JSONObject()): Boolean {
        val obj = JSONObject(extra.toString()).apply { put("action", action) }
        return enqueue(ContactProtocol.Frame(ContactProtocol.FRAME_SYSTEM_SYNC, obj.toString().toByteArray(Charsets.UTF_8)))
    }

    fun enqueue(frame: ContactProtocol.Frame): Boolean {
        // 高带宽视频帧（相机取景）优先走同局域网 Wi-Fi TCP 通道，延迟从 ~500ms 降至 ~30ms
        val fast = lanOut
        if (fast != null && frame.type == ContactProtocol.FRAME_CAMERA_PREVIEW) {
            writer.execute {
                try {
                    writeSync(fast, frame)
                } catch (_: Throwable) {
                    lanOut = null
                    try { lanSocket?.close() } catch (_: Throwable) {}
                }
            }
            return true
        }
        val linkedNow = watchConnected && out != null
        // 丢弃离线时的预览/截屏大帧，避免塞满队列挤掉验证码与控制指令
        if (!linkedNow && frame.type == ContactProtocol.FRAME_CAMERA_PREVIEW) {
            return false
        }
        if (linkedNow) {
            writer.execute {
                val o = out
                if (o != null) {
                    try {
                        writeSync(o, frame)
                        return@execute
                    } catch (t: Throwable) {
                        Log.w(TAG, "write failed, closing dead socket: $t")
                        out = null
                        try { activeSocket?.close() } catch (_: Throwable) {}
                    }
                }
                if (frame.type != ContactProtocol.FRAME_CAMERA_PREVIEW) {
                    queue.add(frame)
                    while (queue.size > 80) queue.poll()
                }
            }
            return true
        }
        queue.add(frame)
        while (queue.size > 80) queue.poll()
        return false
    }

    @Synchronized
    private fun writeSync(o: DataOutputStream, f: ContactProtocol.Frame) {
        ContactProtocol.writeFrame(o, f.type, f.payload)
    }

    fun serve(context: Context) {
        if (running) return
        running = true
        // 纯被动监听局域网 19876 伴侣端口（内核阻塞等待，零后台耗电，用于平板响铃与音乐跨端控制）
        startLanServer()
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            Log.e(TAG, "no bluetooth adapter")
            running = false
            return
        }

        while (running) {
            var server: BluetoothServerSocket? = null
            try {
                server = adapter.listenUsingRfcommWithServiceRecord(
                    ContactProtocol.SERVICE_NAME,
                    ContactProtocol.SPP_UUID
                )
                serverSocket = server
                Log.i(TAG, "RFCOMM server listening")
                while (running) {
                    val socket = server.accept()
                    // 新连接优先：手表重连时立即踢掉旧（可能半开的）通道，
                    // 避免旧连接阻塞读导致新连接在内核队列里无人服务（“显示已连但没反应”）
                    val old = activeSocket
                    if (old != null && old !== socket) {
                        Log.i(TAG, "new watch connection arrived, closing stale socket")
                        try { old.close() } catch (_: Throwable) {}
                    }
                    activeSocket = socket
                    Thread({ handleConnection(context, socket) }, "GWContact-PhoneConn").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (se: SecurityException) {
                Log.e(TAG, "missing BLUETOOTH_CONNECT", se)
                Thread.sleep(8_000)
            } catch (ioe: IOException) {
                Log.w(TAG, "server restart: $ioe")
                Thread.sleep(3_000)
            } finally {
                try { server?.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun handleConnection(context: Context, socket: BluetoothSocket) {
        val name = try { socket.remoteDevice.name ?: "Galaxy Watch" } catch (_: SecurityException) { "Galaxy Watch" }
        val mac = try { socket.remoteDevice.address ?: "" } catch (_: Throwable) { "" }
        val input = try { DataInputStream(socket.inputStream) } catch (_: Throwable) { return }
        val output = try { DataOutputStream(socket.outputStream) } catch (_: Throwable) { return }
        connectedWatchName = name
        connectedWatchMac = mac
        watchConnected = true
        out = output
        val lastRxAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        Log.i(TAG, "watch connected: $name ($mac)")
        connectionListeners.forEach { it(true, name) }

        // 灌队列（放到写线程串行发出）
        writer.execute {
            while (out === output) {
                val queued = queue.poll() ?: break
                try {
                    writeSync(output, queued)
                } catch (t: Throwable) {
                    Log.w(TAG, "flush queued failed: $t")
                    queue.add(queued)
                    try { socket.close() } catch (_: Throwable) {}
                    break
                }
            }
        }

        // Doze 友好看门狗：每 120s 检查一次，空闲 300s 轻探一次 PING（仅当 write 真正抛 IOException 或空闲超 30 分钟才关连接，绝不误杀 Wear OS Doze 休眠链路）
        val watchdog = Thread({
            try {
                while (running && activeSocket === socket) {
                    Thread.sleep(120_000)
                    val idle = System.currentTimeMillis() - lastRxAt.get()
                    if (idle > 1_800_000L) {
                        Log.w(TAG, "no frame from watch for 30m, closing dead socket")
                        try { socket.close() } catch (_: Throwable) {}
                        break
                    } else if (idle > 300_000L) {
                        writer.execute {
                            try {
                                writeSync(output, ContactProtocol.Frame(ContactProtocol.FRAME_PING, ByteArray(0)))
                            } catch (_: Throwable) {
                                try { socket.close() } catch (_: Throwable) {}
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {}
        }, "GWContact-PhoneWatchdog").apply { isDaemon = true; start() }

        try {
            while (running) {
                val frame = ContactProtocol.readFrame(input)
                lastRxAt.set(System.currentTimeMillis())
                if (frame.type == ContactProtocol.FRAME_PING) {
                    PhoneStateProvider.touchHeartbeat(context)
                    writer.execute {
                        try { writeSync(output, ContactProtocol.Frame(ContactProtocol.FRAME_PONG, frame.payload)) }
                        catch (_: Throwable) { try { socket.close() } catch (_: Throwable) {} }
                    }
                } else {
                    listeners.forEach { it(frame) }
                }
            }
        } catch (t: Throwable) {
            Log.i(TAG, "watch disconnected: $t")
        } finally {
            watchdog.interrupt()
            try { socket.close() } catch (_: Throwable) {}
            // 仅当自己仍是当前连接时才宣告断开，避免旧连接收尾时误伤刚建立的新连接
            if (activeSocket === socket) {
                activeSocket = null
                if (out === output) out = null
                watchConnected = false
                connectionListeners.forEach { it(false, name) }
            }
        }
    }

    private fun startLanServer() {
        Thread({
            while (running) {
                try {
                    val srv = java.net.ServerSocket(LAN_PORT)
                    lanServer = srv
                    Log.i(TAG, "LAN fast stream listening on :$LAN_PORT")
                    while (running) {
                        val s = srv.accept()
                        s.tcpNoDelay = true
                        val oldLan = lanSocket
                        if (oldLan != null && oldLan !== s) {
                            try { oldLan.close() } catch (_: Throwable) {}
                        }
                        lanSocket = s
                        Thread({
                            val inp = try { DataInputStream(s.getInputStream()) } catch (_: Throwable) { return@Thread }
                            val outp = try { DataOutputStream(s.getOutputStream()) } catch (_: Throwable) { return@Thread }
                            lanOut = outp
                            Log.i(TAG, "Watch LAN fast stream connected: ${s.inetAddress?.hostAddress}")
                            try {
                                while (running && lanSocket === s) {
                                    val f = ContactProtocol.readFrame(inp)
                                    listeners.forEach { it(f) }
                                }
                            } catch (_: Throwable) {
                            } finally {
                                if (lanOut === outp) lanOut = null
                                if (lanSocket === s) lanSocket = null
                                try { s.close() } catch (_: Throwable) {}
                            }
                        }, "GWContact-LanConn").apply { isDaemon = true; start() }
                    }
                } catch (_: Throwable) {
                    try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
                } finally {
                    try { lanServer?.close() } catch (_: Throwable) {}
                }
            }
        }, "GWContact-LanServer").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { lanSocket?.close() } catch (_: Throwable) {}
        try { lanServer?.close() } catch (_: Throwable) {}
        try { activeSocket?.close() } catch (_: Throwable) {}
        try { serverSocket?.close() } catch (_: Throwable) {}
        try { out?.close() } catch (_: Throwable) {}
        lanSocket = null
        lanServer = null
        lanOut = null
        activeSocket = null
        serverSocket = null
        out = null
    }
}
