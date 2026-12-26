package dev.watchcontact.watch.service

import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import dev.watchcontact.watch.state.WatchContactStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * 手表屏幕共享推流控制器（root screencap -> JPEG -> FRAME_SCREEN_FRAME）。
 * 手机伴侣收到后弹出系统级白弹窗浮层。
 */
object ScreenShareController {

    private const val TAG = "GWContact/ScreenShare"
    @Volatile private var running = false
    private var worker: Thread? = null

    fun isRunning(): Boolean = running

    fun toggle(context: Context, enabled: Boolean) {
        if (enabled) start(context) else stop()
    }

    fun start(context: Context, intervalMs: Long = 140L) {
        if (running) return
        running = true
        WatchContactStore.setScreenShareActive(true)
        val appCtx = context.applicationContext
        worker = Thread({
            val btName = try {
                val bm = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                bm?.adapter?.name ?: Build.MODEL
            } catch (_: Throwable) {
                Build.MODEL
            }
            while (running) {
                try {
                    if (WatchLinkClient.linked) {
                        val fastLan = WatchLinkClient.lanFastActive
                        val imgBytes = captureFastFrame(
                            maxWidth = if (fastLan) 384 else 300,
                            quality = if (fastLan) 68 else 55
                        )
                        if (imgBytes != null) {
                            val json = JSONObject().apply {
                                put("active", true)
                                put("name", btName)
                                put("w", if (fastLan) 384 else 300)
                                put("img", Base64.encodeToString(imgBytes, Base64.NO_WRAP))
                            }
                            WatchLinkClient.sendJson(ContactProtocol.FRAME_SCREEN_FRAME, json)
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "screen push error: $t")
                }
                try {
                    val waitMs = if (WatchLinkClient.lanFastActive) 35L else intervalMs
                    Thread.sleep(waitMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "GWContact-ScreenShare").apply { start() }
    }

    fun stop(notifyPhone: Boolean = true) {
        if (!running) return
        running = false
        worker?.interrupt()
        worker = null
        WatchContactStore.setScreenShareActive(false)
        if (notifyPhone) {
            WatchLinkClient.sendJson(
                ContactProtocol.FRAME_SCREEN_FRAME,
                JSONObject().apply { put("active", false) }
            )
        }
    }

    /**
     * 极速抓帧（跳过 PNG 编码/解码）：
     * 优先走原始 `screencap` RGBA 帧缓冲直读（~25ms）+ WebP 有损压缩（体积比 JPEG 小 40%），
     * 仅在非 RGBA_8888 格式时自动回退 `screencap -p`。
     */
    private fun captureFastFrame(maxWidth: Int, quality: Int): ByteArray? = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "screencap"))
        val raw = p.inputStream.use { it.readBytes() }
        p.waitFor()
        val bmp: Bitmap? = if (raw.size > 16) {
            val bb = java.nio.ByteBuffer.wrap(raw, 0, 12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val w = bb.int
            val h = bb.int
            val fmt = bb.int
            val expected = w * h * 4
            if (w in 100..1024 && h in 100..1024 && fmt == 1 && raw.size >= 12 + expected) {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                    copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(raw, 12, expected))
                }
            } else null
        } else null

        val source = bmp ?: run {
            val p2 = Runtime.getRuntime().exec(arrayOf("su", "-c", "screencap -p"))
            val png = p2.inputStream.use { it.readBytes() }
            p2.waitFor()
            if (png.isEmpty()) null else BitmapFactory.decodeByteArray(png, 0, png.size)
        } ?: return null

        val scale = if (source.width > maxWidth) maxWidth.toFloat() / source.width else 1f
        val scaled = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else source

        var q = quality
        var bytes: ByteArray
        do {
            val out = ByteArrayOutputStream()
            if (Build.VERSION.SDK_INT >= 30) {
                scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, out)
            } else {
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
            }
            bytes = out.toByteArray()
            q -= 10
        } while (bytes.size > 28_000 && q >= 25)
        if (scaled !== source) scaled.recycle()
        source.recycle()
        bytes
    } catch (t: Throwable) {
        Log.w(TAG, "captureFastFrame failed: $t")
        null
    }
}
