package dev.watchcontact.phone.hook

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

/**
 * 完整移植自 EricFL1998/WatchSync v0.82.0 的小米相机（com.android.camera）Hook：
 * 1. 兼容 HyperOS 3 / 小米 15 / 15 Ultra 相机 6.7 & 6.8（Camera2Module.onCameraOpened）与旧版（g2 / ms）；
 * 2. 直连三星手表原厂相机控制器的蓝牙 RFCOMM 双通道：
 *    - Control UUID: 79910020-a8ec-11ed-afa1-0242ac120002 (KPA_ -> KPAR, PAUS, RESU, IDR_, EOS_ -> EOSR)
 *    - Media   UUID: bbe255c0-200a-11e0-ac64-0800200c9a66 (28B VIDD 帧头 + 640x640 PixelCopy -> H.264 10fps)
 * 3. 收到手表快门广播后直接调用 Camera2Module.onKeyDown(KEYCODE_ENTER) 触发原生拍照，拍完回发 on-picture-taken。
 */
object XiaomiCameraHook {

    private const val TAG = "GWContact/XiaomiCamHook"
    const val TARGET_PACKAGE = "com.android.camera"

    private val CTRL_UUID: UUID = UUID.fromString("79910020-a8ec-11ed-afa1-0242ac120002")
    private val MEDIA_UUID: UUID = UUID.fromString("bbe255c0-200a-11e0-ac64-0800200c9a66")
    private const val VIDD_MAGIC = 0x56494444
    private const val PREVIEW_SIZE = 640
    private const val FPS = 10
    private const val BITRATE = 280_000

    @Volatile private var cameraActRef: WeakReference<Activity>? = null
    @Volatile private var currentModuleRef: WeakReference<Any>? = null
    @Volatile private var receiverRegistered = false
    @Volatile private var observerRegistered = false
    @Volatile private var lastHandledCamSeq = 0L
    @Volatile private var activeWatchMac: String = ""
    @Volatile private var lastShutterAt = 0L

    private val streaming = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val requestIdr = AtomicBoolean(true)
    private val seqCounter = AtomicInteger(0)
    private var ctrlSocket: BluetoothSocket? = null
    private var mediaSocket: BluetoothSocket? = null
    private var streamThread: Thread? = null

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        val cl = lpparam.classLoader

        // 1. Hook com.android.camera.Camera 生命周期
        val camCls = XposedHelpers.findClassIfExists("com.android.camera.Camera", cl)
        if (camCls != null) {
            XposedBridge.hookAllMethods(camCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    cameraActRef = WeakReference(act)
                    registerReceiverOnce(act)
                    act.intent?.getStringExtra(WatchSyncPluginHook.EXTRA_WATCH_MAC)?.takeIf { it.isNotBlank() }?.let {
                        startPreviewAsync(act, it)
                    }
                }
            })
            XposedBridge.hookAllMethods(camCls, "onNewIntent", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    cameraActRef = WeakReference(act)
                    val intent = param.args.firstOrNull() as? Intent ?: return
                    intent.getStringExtra(WatchSyncPluginHook.EXTRA_WATCH_MAC)?.takeIf { it.isNotBlank() }?.let {
                        startPreviewAsync(act, it)
                    }
                    val camAction = intent.getStringExtra("gw_cam_action")
                    if (!camAction.isNullOrBlank()) {
                        val camArg = intent.getStringExtra("gw_cam_arg").orEmpty()
                        val ts = intent.getLongExtra("gw_cam_ts", 0L)
                        handleDirectCameraCmd(camAction, camArg, ts)
                    }
                }
            })
            XposedBridge.hookAllMethods(camCls, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    cameraActRef = WeakReference(act)
                    registerReceiverOnce(act)
                }
            })
            XposedBridge.hookAllMethods(camCls, "onDestroy", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    stopPreview()
                }
            })
        }

        // 2. Hook Camera2Module（适配 HyperOS 3 / 小米 15 / 15 Ultra 相机 6.7/6.8）
        val modCls = XposedHelpers.findClassIfExists("com.android.camera.module.Camera2Module", cl)
        if (modCls != null) {
            XposedBridge.hookAllMethods(modCls, "onCameraOpened", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    currentModuleRef = WeakReference(param.thisObject)
                    // 切前后摄/切模式重新开摄像头时，强制编码器立刻发 I 帧同步画面
                    requestIdr.set(true)
                }
            })
            XposedBridge.hookAllMethods(modCls, "onActionStop", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (currentModuleRef?.get() === param.thisObject) currentModuleRef = null
                }
            })
            XposedBridge.hookAllMethods(modCls, "onPictureTakenFinished", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ok = (param.args.firstOrNull() as? Boolean) ?: true
                    notifyWatchPlugin(if (ok) "picture_taken" else "cancel_capture")
                }
            })
        }
        XposedBridge.log("$TAG armed in com.android.camera")
    }

    @Volatile private var lastDirectCmdTs = 0L

    private fun handleDirectCameraCmd(action: String, arg: String, ts: Long) {
        if (ts > 0L && ts == lastDirectCmdTs) return
        if (ts > 0L) lastDirectCmdTs = ts
        XposedBridge.log("$TAG direct cmd action=$action arg=$arg")
        when (action) {
            "shutter" -> triggerShutter()
            "switch_lens" -> triggerSwitchLens()
            "zoom" -> triggerZoom(arg)
            "stop" -> stopPreview()
        }
    }

    private fun registerReceiverOnce(act: Activity) {
        if (!receiverRegistered) {
            receiverRegistered = true
            try {
                val filter = IntentFilter("dev.watchcontact.camera.DIRECT_CMD")
                val r = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        val a = intent?.getStringExtra("action") ?: return
                        val arg = intent.getStringExtra("arg").orEmpty()
                        val ts = intent.getLongExtra("ts", 0L)
                        handleDirectCameraCmd(a, arg, ts)
                    }
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    act.applicationContext.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    act.applicationContext.registerReceiver(r, filter)
                }
            } catch (_: Throwable) {}
        }
        if (!observerRegistered) {
            observerRegistered = true
            val appCtx = act.applicationContext
            try {
                // 先记录当前 seq，避免刚打开相机就重放旧快门
                val init = appCtx.contentResolver.call(
                    android.net.Uri.parse("content://dev.watchcontact.phone.state"),
                    "camera_cmd_get",
                    null,
                    null
                )
                lastHandledCamSeq = init?.getLong("seq", 0L) ?: 0L
                val obs = object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        val b = try {
                            appCtx.contentResolver.call(
                                android.net.Uri.parse("content://dev.watchcontact.phone.state"),
                                "camera_cmd_get",
                                null,
                                null
                            )
                        } catch (_: Throwable) { null } ?: return
                        val seq = b.getLong("seq", 0L)
                        if (seq <= lastHandledCamSeq) return
                        lastHandledCamSeq = seq
                        val action = b.getString("action").orEmpty()
                        val arg = b.getString("arg").orEmpty()
                        XposedBridge.log("$TAG ContentObserver rx seq=$seq action=$action arg=$arg")
                        when (action) {
                            "shutter" -> triggerShutter()
                            "switch_lens" -> triggerSwitchLens()
                            "zoom" -> triggerZoom(arg)
                            "stop" -> stopPreview()
                        }
                    }
                }
                appCtx.contentResolver.registerContentObserver(
                    android.net.Uri.parse("content://dev.watchcontact.phone.state/camera_cmd"),
                    false,
                    obs
                )
                XposedBridge.log("$TAG camera_cmd ContentObserver registered (initSeq=$lastHandledCamSeq)")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG register camera_cmd observer failed: $t")
            }
        }
        if (receiverRegistered) return
        receiverRegistered = true
        val appCtx = act.applicationContext
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WatchSyncPluginHook.ACTION_CAM_START -> {
                        val mac = intent.getStringExtra(WatchSyncPluginHook.EXTRA_WATCH_MAC).orEmpty()
                        val a = cameraActRef?.get()
                        if (a != null && mac.isNotBlank()) {
                            startPreviewAsync(a, mac)
                        }
                    }
                    WatchSyncPluginHook.ACTION_CAM_SHUTTER -> triggerShutter()
                    WatchSyncPluginHook.ACTION_CAM_SWITCH_LENS -> triggerSwitchLens()
                    WatchSyncPluginHook.ACTION_CAM_ZOOM -> triggerZoom(intent.getStringExtra(WatchSyncPluginHook.EXTRA_ZOOM).orEmpty())
                    WatchSyncPluginHook.ACTION_CAM_STOP -> stopPreview()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WatchSyncPluginHook.ACTION_CAM_START)
            addAction(WatchSyncPluginHook.ACTION_CAM_SHUTTER)
            addAction(WatchSyncPluginHook.ACTION_CAM_SWITCH_LENS)
            addAction(WatchSyncPluginHook.ACTION_CAM_ZOOM)
            addAction(WatchSyncPluginHook.ACTION_CAM_STOP)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(rx, filter)
            }
        } catch (_: Throwable) {}
    }

    private fun triggerShutter() {
        val now = System.currentTimeMillis()
        if (now - lastShutterAt < 750L) return
        lastShutterAt = now
        val act = cameraActRef?.get() ?: run {
            notifyWatchPlugin("cancel_capture")
            return
        }
        Handler(Looper.getMainLooper()).post {
            val mod = resolveActivePhotoModule(act)
            if (mod != null) {
                try {
                    XposedHelpers.callMethod(
                        mod,
                        "onKeyDown",
                        KeyEvent.KEYCODE_ENTER,
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
                    )
                    return@post
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG Camera2Module.onKeyDown failed: $t")
                }
            }
            // 兜底 1：直接点击小米相机快门按钮 View
            if (clickViewByName(act, listOf("v9_shutter_button_internal", "shutter_button", "camera_shutter"))) {
                return@post
            }
            // 兜底 2：派发音量下/回车键给 Camera Activity
            try {
                act.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN))
                act.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN))
            } catch (_: Throwable) {
                notifyWatchPlugin("cancel_capture")
            }
        }
    }

    private fun triggerSwitchLens() {
        val act = cameraActRef?.get() ?: return
        Handler(Looper.getMainLooper()).post {
            clickViewByName(act, listOf("v9_camera_picker", "camera_picker", "switch_camera", "v9_camera_picker_res"))
        }
    }

    private fun triggerZoom(cmd: String) {
        val act = cameraActRef?.get() ?: return
        Handler(Looper.getMainLooper()).post {
            val key = if (cmd.contains("out", true)) KeyEvent.KEYCODE_ZOOM_OUT else KeyEvent.KEYCODE_ZOOM_IN
            try {
                act.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                act.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            } catch (_: Throwable) {}
        }
    }

    private fun clickViewByName(act: Activity, names: List<String>): Boolean {
        for (n in names) {
            try {
                val id = act.resources.getIdentifier(n, "id", act.packageName)
                if (id != 0) {
                    val v = act.findViewById<View>(id)
                    if (v != null && v.isShown) {
                        v.performClick()
                        return true
                    }
                }
            } catch (_: Throwable) {}
        }
        return false
    }

    private fun resolveActivePhotoModule(act: Activity): Any? {
        currentModuleRef?.get()?.let { return it }
        try { XposedHelpers.callMethod(act, "g2")?.let { return it } } catch (_: Throwable) {}
        try {
            val holder = XposedHelpers.callMethod(act, "ms")
            if (holder != null) return XposedHelpers.getObjectField(holder, "o")
        } catch (_: Throwable) {}
        return null
    }

    private fun startPreviewAsync(act: Activity, watchMac: String) {
        if (streaming.get() && activeWatchMac == watchMac) return
        stopPreview()
        activeWatchMac = watchMac
        streaming.set(true)
        paused.set(false)
        requestIdr.set(true)
        seqCounter.set(0)

        streamThread = Thread({
            runPreviewLoop(act, watchMac)
        }, "GWContact-BtCamPreview").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopPreview() {
        streaming.set(false)
        try { ctrlSocket?.close() } catch (_: Throwable) {}
        try { mediaSocket?.close() } catch (_: Throwable) {}
        ctrlSocket = null
        mediaSocket = null
    }

    private fun runPreviewLoop(act: Activity, watchMac: String) {
        val adapter: BluetoothAdapter = try {
            (act.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (_: Throwable) { null } ?: return

        val device = try { adapter.getRemoteDevice(watchMac) } catch (_: Throwable) { return }
        var cSock: BluetoothSocket? = null
        var mSock: BluetoothSocket? = null

        // 最多重试 20 次 × 250ms 等待手表端 RFCOMM 服务端就绪
        for (attempt in 0 until 20) {
            if (!streaming.get()) return
            try {
                cSock = device.createRfcommSocketToServiceRecord(CTRL_UUID)
                cSock.connect()
                mSock = device.createRfcommSocketToServiceRecord(MEDIA_UUID)
                mSock.connect()
                break
            } catch (_: Throwable) {
                try { cSock?.close() } catch (_: Throwable) {}
                try { mSock?.close() } catch (_: Throwable) {}
                cSock = null
                mSock = null
                try { Thread.sleep(250L) } catch (_: InterruptedException) { return }
            }
        }
        if (cSock == null || mSock == null) {
            XposedBridge.log("$TAG BT RFCOMM connect to $watchMac failed")
            streaming.set(false)
            return
        }
        ctrlSocket = cSock
        mediaSocket = mSock
        XposedBridge.log("$TAG BT H.264 preview connected to $watchMac")

        // 控制通道线程（KPA_ -> KPAR, PAUS, RESU, IDR_, EOS_ -> EOSR）
        val ctrlThread = Thread({
            try {
                val din = DataInputStream(cSock.inputStream)
                val dout = DataOutputStream(cSock.outputStream)
                val hdr = ByteArray(4)
                while (streaming.get()) {
                    din.readFully(hdr)
                    val len = din.readInt()
                    if (len in 1..65536) din.skipBytes(len)
                    when (String(hdr, Charsets.US_ASCII)) {
                        "KPA_" -> {
                            dout.write("KPAR".toByteArray(Charsets.US_ASCII))
                            dout.writeInt(0)
                            dout.flush()
                        }
                        "PAUS" -> paused.set(true)
                        "RESU" -> {
                            paused.set(false)
                            requestIdr.set(true)
                        }
                        "IDR_" -> requestIdr.set(true)
                        "EOS_" -> {
                            dout.write("EOSR".toByteArray(Charsets.US_ASCII))
                            dout.writeInt(0)
                            dout.flush()
                            streaming.set(false)
                            break
                        }
                    }
                }
            } catch (_: Throwable) {
                streaming.set(false)
            }
        }, "GWContact-BtCamCtrl").apply { isDaemon = true; start() }

        // H.264 编码 + PixelCopy 采集线程
        val mediaOut = DataOutputStream(mSock.outputStream)
        val copyThread = HandlerThread("GWContact-PixelCopy").apply { start() }
        val copyHandler = Handler(copyThread.looper)
        var codec: MediaCodec? = null
        var inputSurface: android.view.Surface? = null
        var csdBytes: ByteArray? = null

        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, PREVIEW_SIZE, PREVIEW_SIZE).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()

            val bmp = Bitmap.createBitmap(PREVIEW_SIZE, PREVIEW_SIZE, Bitmap.Config.ARGB_8888)
            val bufInfo = MediaCodec.BufferInfo()
            val startNs = System.nanoTime()

            while (streaming.get()) {
                val frameStart = System.currentTimeMillis()
                if (!paused.get()) {
                    val liveAct = cameraActRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: act
                    val sv = findPreviewSurfaceView(liveAct)
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var copyOk = false
                    if (sv != null && sv.width > 0 && sv.height > 0 && sv.holder.surface.isValid) {
                        val side = minOf(sv.width, sv.height)
                        val left = (sv.width - side) / 2
                        val top = (sv.height - side) / 2
                        try {
                            PixelCopy.request(sv, Rect(left, top, left + side, top + side), bmp, { res ->
                                copyOk = (res == PixelCopy.SUCCESS)
                                latch.countDown()
                            }, copyHandler)
                            latch.await(90, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (_: Throwable) {}
                    }
                    // 若切前摄/模式期间 SurfaceView 重建导致单帧失败，直接回退抓前台相机 Window 预览区
                    if (!copyOk) {
                        val win = try { liveAct.window } catch (_: Throwable) { null }
                        val decor = win?.decorView
                        if (win != null && decor != null && decor.width > 0 && decor.height > 0) {
                            val side = minOf(decor.width, decor.height)
                            val left = (decor.width - side) / 2
                            val top = (decor.height - side) / 2
                            val winLatch = java.util.concurrent.CountDownLatch(1)
                            try {
                                PixelCopy.request(win, Rect(left, top, left + side, top + side), bmp, { res ->
                                    copyOk = (res == PixelCopy.SUCCESS)
                                    winLatch.countDown()
                                }, copyHandler)
                                winLatch.await(90, java.util.concurrent.TimeUnit.MILLISECONDS)
                            } catch (_: Throwable) {}
                        }
                    }

                    if (copyOk && inputSurface != null) {
                        if (requestIdr.getAndSet(false)) {
                            try {
                                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                            } catch (_: Throwable) {}
                        }
                        try {
                            val canvas = inputSurface.lockHardwareCanvas()
                            canvas.drawBitmap(bmp, 0f, 0f, null)
                            inputSurface.unlockCanvasAndPost(canvas)
                        } catch (_: Throwable) {}
                    }

                    // Drain H.264 output frames
                    while (true) {
                        val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000)
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val of = codec.outputFormat
                            val csd0 = of.getByteBuffer("csd-0")
                            val csd1 = of.getByteBuffer("csd-1")
                            if (csd0 != null) {
                                val b0 = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
                                val b1 = if (csd1 != null) ByteArray(csd1.remaining()).also { csd1.duplicate().get(it) } else ByteArray(0)
                                csdBytes = b0 + b1
                            }
                        } else if (outIdx >= 0) {
                            val ob = codec.getOutputBuffer(outIdx)
                            if (ob != null && bufInfo.size > 0 && (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                ob.position(bufInfo.offset)
                                ob.limit(bufInfo.offset + bufInfo.size)
                                val raw = ByteArray(bufInfo.size)
                                ob.get(raw)
                                val isKey = (bufInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                val payload = if (isKey && csdBytes != null && !startsWithSps(raw)) {
                                    csdBytes!! + raw
                                } else raw
                                val ptsUs = (System.nanoTime() - startNs) / 1000L
                                writeViddFrame(mediaOut, payload, isKey, ptsUs, seqCounter.incrementAndGet())
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                        } else break
                    }
                }
                val elapsed = System.currentTimeMillis() - frameStart
                val sleepMs = (100L - elapsed).coerceAtLeast(10L)
                try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
            }
            bmp.recycle()
        } catch (t: Throwable) {
            XposedBridge.log("$TAG preview encode loop ended: $t")
        } finally {
            streaming.set(false)
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { inputSurface?.release() } catch (_: Throwable) {}
            try { copyThread.quitSafely() } catch (_: Throwable) {}
            stopPreview()
            ctrlThread.interrupt()
        }
    }

    private fun startsWithSps(buf: ByteArray): Boolean {
        if (buf.size < 5) return false
        return (buf[0].toInt() == 0 && buf[1].toInt() == 0 && buf[2].toInt() == 0 && buf[3].toInt() == 1 && (buf[4].toInt() and 0x1F) == 7)
    }

    private fun writeViddFrame(out: DataOutputStream, payload: ByteArray, isKey: Boolean, ptsUs: Long, seq: Int) {
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val hdr = ByteBuffer.allocate(28).apply {
            putInt(VIDD_MAGIC)
            putInt(payload.size)
            putInt(if (isKey) 1 else 0)
            putLong(ptsUs)
            putInt(seq)
            putInt(crc)
        }.array()
        out.write(hdr)
        out.write(payload)
        out.flush()
    }

    private fun findPreviewSurfaceView(act: Activity): SurfaceView? {
        val root = try { act.findViewById<View>(android.R.id.content) } catch (_: Throwable) { null } ?: return null
        val list = ArrayList<SurfaceView>(4)
        collectSurfaces(root, list)
        // 优先取面积最大、同面积取最新（树中靠后）且 surface 有效的 SurfaceView
        var best: SurfaceView? = null
        var bestArea = -1L
        for (sv in list) {
            if (!sv.isShown || sv.visibility != View.VISIBLE || sv.width <= 0 || sv.height <= 0) continue
            if (!sv.holder.surface.isValid) continue
            val area = sv.width.toLong() * sv.height.toLong()
            if (area >= bestArea) {
                bestArea = area
                best = sv
            }
        }
        return best
    }

    private fun collectSurfaces(v: View, out: MutableList<SurfaceView>) {
        if (v is SurfaceView) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                collectSurfaces(v.getChildAt(i), out)
            }
        }
    }

    private fun notifyWatchPlugin(event: String) {
        val ctx = cameraActRef?.get()?.applicationContext ?: return
        for (pkg in WatchSyncPluginHook.TARGET_PACKAGES) {
            try {
                ctx.sendBroadcast(
                    Intent(WatchSyncPluginHook.ACTION_CAM_EVENT).apply {
                        setPackage(pkg)
                        putExtra(WatchSyncPluginHook.EXTRA_EVENT, event)
                    }
                )
            } catch (_: Throwable) {}
        }
    }
}
