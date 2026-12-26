package dev.watchcontact.phone.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * 相机遥控无障碍执行器（对接手表端三星原生 CameraController Hook）：
 * - 支持小米相机（com.android.camera）及主流安卓相机；
 * - 收到手表指令后自动拉起相机、执行拍照/录像/前后摄切换/模式切换/变焦；
 * - 同步把标准三星 CameraController 状态（on-camera-started / on-set-current-states / on-picture-taken）
 *   回灌给手表端 WearableRepositoryImpl，让三星原生相机控制器真正可用。
 */
class CameraControlService : AccessibilityService() {

    @Volatile private var foregroundCameraPkg: String? = null
    @Volatile private var inVideoMode: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "CameraControlService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (CAM_PACKAGES.any { pkg.startsWith(it) }) {
            foregroundCameraPkg = pkg
            lastCamSeenAt = System.currentTimeMillis()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        stopPreview()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------- 取景画面回传：无障碍 takeScreenshot -> 裁剪中部正方形 -> JPEG -> 手表 ----------

    @Volatile private var lastCamSeenAt = 0L
    @Volatile private var previewing = false
    private val previewHandler = Handler(Looper.getMainLooper())
    private val encoder = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun startPreview() {
        if (Build.VERSION.SDK_INT < 30) return
        lastCamSeenAt = System.currentTimeMillis()
        if (previewing) return
        previewing = true
        previewHandler.post(previewTick)
        Log.i(TAG, "camera preview streaming started")
    }

    private fun stopPreview() {
        previewing = false
        previewHandler.removeCallbacks(previewTick)
    }

    private val previewTick: Runnable = object : Runnable {
        override fun run() {
            if (!previewing || Build.VERSION.SDK_INT < 30) return
            if (System.currentTimeMillis() - lastCamSeenAt > 20_000L) {
                stopPreview()
                return
            }
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val hb = result.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                        hb.close()
                        if (hw != null) encoder.execute { encodeAndSend(hw) }
                        // Android 14/15 无障碍 takeScreenshot 强制 1000ms 冷却，间隔 >= 1050ms 才不会触发 ERROR_INTERVAL_TIME_SHORT
                        val delay = if (Build.VERSION.SDK_INT >= 34) 1050L else if (PhoneLinkHub.lanConnected) 220L else 500L
                        if (previewing) previewHandler.postDelayed(this@CameraControlService.previewTick, delay)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot failure code=$errorCode")
                        val retryDelay = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 1150L else 1200L
                        if (previewing) previewHandler.postDelayed(this@CameraControlService.previewTick, retryDelay)
                    }
                })
            } catch (t: Throwable) {
                Log.w(TAG, "takeScreenshot failed: $t")
                if (previewing) previewHandler.postDelayed(this, 1500)
            }
        }
    }

    private fun encodeAndSend(hw: Bitmap) {
        try {
            val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
            hw.recycle()
            if (sw == null) return
            val side = minOf(sw.width, sw.height)
            val top = ((sw.height * 0.42f) - side / 2f).toInt().coerceIn(0, sw.height - side)
            val crop = Bitmap.createBitmap(sw, (sw.width - side) / 2, top, side, side)
            val scaled = Bitmap.createScaledBitmap(crop, 320, 320, true)
            var q = 60
            var bytes: ByteArray
            do {
                val out = java.io.ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                bytes = out.toByteArray()
                q -= 10
            } while (bytes.size > 42_000 && q >= 20)
            if (scaled !== crop) scaled.recycle()
            if (crop !== sw) crop.recycle()
            sw.recycle()
            PhoneLinkHub.sendCameraPreview(android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        } catch (t: Throwable) {
            Log.w(TAG, "encode preview failed: $t")
        }
    }

    private fun handleCommand(rawJson: String) {
        val o = try { JSONObject(rawJson) } catch (_: Throwable) { return }
        val cmd = o.optString("cmd", "")
        val msgId = o.optString("msgId", "")
        Log.i(TAG, "camera cmd=$cmd msgId=$msgId")

        val effectiveCmd = when {
            cmd.isNotBlank() -> cmd
            msgId in setOf(
                "notify-camera-controller-app-launched",
                "notify-camera-controller-app-resumed",
                "request-current-states",
                "request-camera-start"
            ) -> "open"
            msgId == "request-camera-terminate" -> "close"
            else -> ""
        }

        when (effectiveCmd) {
            "open" -> {
                ensureCameraOpen()
                pushReadyStates()
                startPreview()
            }
            "shot" -> {
                ensureCameraOpen()
                val targets = if (inVideoMode) {
                    listOf("开始录像", "停止录像", "暂停录像", "录像", "record", "video_shutter") + SHUTTER_DESCS
                } else {
                    SHUTTER_DESCS
                }
                val ok = clickByDesc(targets) || keyEventFallback(27)
                if (ok) {
                    PhoneLinkHub.sendCameraState("on-picture-taken", "1")
                }
            }
            "record_start", "record_stop" -> {
                ensureCameraOpen()
                if (!inVideoMode) {
                    if (clickByText(listOf("录像", "视频", "Video"))) {
                        inVideoMode = true
                        Thread.sleep(450)
                    }
                }
                clickByDesc(listOf("开始录像", "停止录像", "录像", "record", "video") + SHUTTER_DESCS)
            }
            "switch" -> {
                ensureCameraOpen()
                clickByDesc(listOf("翻转", "切换摄像头", "前置", "后置", "flip", "switch"))
            }
            "mode_photo" -> {
                ensureCameraOpen()
                if (clickByText(listOf("拍照", "照片", "Photo"))) inVideoMode = false
            }
            "mode_video" -> {
                ensureCameraOpen()
                if (clickByText(listOf("录像", "视频", "Video"))) inVideoMode = true
            }
            "mode_toggle" -> {
                ensureCameraOpen()
                val wantVideo = !inVideoMode
                val labels = if (wantVideo) listOf("录像", "视频", "Video") else listOf("拍照", "照片", "Photo")
                if (clickByText(labels) || clickByDesc(labels)) {
                    inVideoMode = wantVideo
                } else {
                    // 兜底：小米相机底部模式栏横滑切换
                    swipeHorizontal(left = wantVideo)
                    inVideoMode = wantVideo
                }
            }
            "zoom_in" -> keyEventFallback(24)
            "zoom_out" -> keyEventFallback(25)
            "close" -> {
                stopPreview()
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
        if (cmd != "close" && cmd.isNotBlank()) startPreview()
    }

    private fun ensureCameraOpen() {
        if (foregroundCameraPkg != null && CAM_PACKAGES.any { rootInActiveWindow?.packageName?.toString()?.startsWith(it) == true }) {
            return
        }
        val pkg = foregroundCameraPkg ?: "com.android.camera"
        val intent = (packageManager.getLaunchIntentForPackage(pkg)
            ?: Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
            Thread.sleep(750)
        } catch (t: Throwable) {
            Log.w(TAG, "launch camera via startActivity failed, trying root am start: $t")
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "am start -n com.android.camera/.Camera")).waitFor()
                Thread.sleep(750)
            } catch (_: Throwable) {}
        }
    }

    private fun pushReadyStates() {
        PhoneLinkHub.sendCameraState("on-set-special-states", JSONObject().put("oneui", 50101).toString())
        PhoneLinkHub.sendCameraState("on-camera-started", "1")
        PhoneLinkHub.sendCameraState(
            "on-set-current-states",
            JSONObject().apply {
                put("modeName", "Photo")
                put("isRecordingMode", false)
                // 三星 CameraController v4.0.00.26 ReceiveOnSetCurrentStateUseCase 要求 isSupported 为 int（1/0），布尔会触发 Gson 崩溃
                put("isSupported", 1)
            }.toString()
        )
    }

    private fun clickByDesc(descs: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard < 600) {
            val node = queue.removeFirst()
            guard++
            val cd = node.contentDescription?.toString() ?: ""
            val vid = node.viewIdResourceName ?: ""
            if (descs.any { cd.contains(it, true) || vid.contains(it, true) }) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun clickByText(labels: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        for (l in labels) {
            val found = root.findAccessibilityNodeInfosByText(l)
            for (n in found) {
                var cur: AccessibilityNodeInfo? = n
                var depth = 0
                while (cur != null && depth < 4) {
                    if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    cur = cur.parent
                    depth++
                }
                if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return false
    }

    private fun keyEventFallback(keyCode: Int): Boolean = try {
        Runtime.getRuntime().exec(arrayOf("su", "-c", "input keyevent $keyCode")).waitFor() == 0
    } catch (_: Throwable) {
        false
    }

    @Suppress("unused")
    private fun swipeHorizontal(left: Boolean) {
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(w * (if (left) 0.78f else 0.22f), h * 0.85f)
            lineTo(w * (if (left) 0.22f else 0.78f), h * 0.85f)
        }
        dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 220))
                .build(),
            null,
            null
        )
    }

    companion object {
        private const val TAG = "GWContact/CamA11y"
        @Volatile private var instance: CameraControlService? = null

        private val SHUTTER_DESCS = listOf(
            "拍照", "快门", "拍照键", "shutter", "take_picture", "shutter_button"
        )
        private val CAM_PACKAGES = listOf(
            "com.android.camera",
            "com.sec.android.app.camera",
            "com.google.android.GoogleCamera",
            "com.android.camera2"
        )

        fun dispatchFromWatch(rawJson: String): Boolean {
            val svc = instance ?: return false
            Thread { svc.handleCommand(rawJson) }.start()
            return true
        }
    }
}
