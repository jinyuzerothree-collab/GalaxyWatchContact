package dev.watchcontact.phone.service

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机端手表录音接收器：
 * - 接收手表 WatchRecorderSync 发来的 FRAME_AUDIO_SYNC 分块帧；
 * - 拼装后写入小米原生录音机目录 /sdcard/MIUI/sound_recorder/（若无权限自动回退外部 Recordings），
 *   并立即触发 MediaScannerConnection.scanFile 刷新小米录音机列表！
 */
object PhoneRecorderSync {

    private const val TAG = "GWContact/PhoneRecSync"

    private data class IncomingAudio(
        val kind: String,
        val name: String,
        val total: Int,
        val mtime: Long,
        val chunks: Array<ByteArray?> = arrayOfNulls(total),
        var received: Int = 0
    )

    private val inflight = ConcurrentHashMap<String, IncomingAudio>()

    fun handleFrame(context: Context, rawJson: String) {
        try {
            val o = JSONObject(rawJson)
            val kind = o.optString("kind", "audio")
            val id = o.optString("id", "")
            val name = o.optString("name", "").replace(Regex("[/\\\\:*?\"<>|]"), "_")
            val idx = o.optInt("idx", -1)
            val total = o.optInt("total", 0)
            val mtime = o.optLong("mtime", System.currentTimeMillis())
            val b64 = o.optString("data", "")
            if (id.isBlank() || name.isBlank() || idx < 0 || total <= 0 || idx >= total || b64.isBlank()) return

            val state = inflight.computeIfAbsent(id) { IncomingAudio(kind, name, total, mtime) }
            synchronized(state) {
                if (state.chunks[idx] == null) {
                    state.chunks[idx] = Base64.decode(b64, Base64.DEFAULT)
                    state.received++
                }
                if (state.received < state.total) return
            }
            inflight.remove(id)
            if (state.kind == "photo") {
                saveToXiaomiGallery(context.applicationContext, state)
            } else {
                saveToXiaomiRecorder(context.applicationContext, state)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "handleFrame failed: $t")
        }
    }

    private fun saveToXiaomiGallery(ctx: Context, photo: IncomingAudio) {
        val targetName = photo.name
        val mime = when (File(targetName).extension.lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, targetName)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GalaxyWatch")
                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { os ->
                        for (c in photo.chunks) if (c != null) os.write(c)
                    }
                    values.clear()
                    values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    Log.i(TAG, "Saved watch photo via MediaStore: Pictures/GalaxyWatch/$targetName ($mime)")
                    return
                }
            } catch (t: Throwable) {
                Log.w(TAG, "MediaStore Pictures/GalaxyWatch insert failed: $t")
            }
        }
        try {
            val ext = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { File("/sdcard") }
            val dir = File(ext, "Pictures/GalaxyWatch").apply { mkdirs() }
            val out = File(dir, targetName)
            FileOutputStream(out).use { fos ->
                for (c in photo.chunks) if (c != null) fos.write(c)
            }
            out.setLastModified(photo.mtime)
            MediaScannerConnection.scanFile(ctx, arrayOf(out.absolutePath), arrayOf(mime), null)
            Log.i(TAG, "Saved watch photo to ${out.absolutePath}")
        } catch (t: Throwable) {
            Log.w(TAG, "saveToXiaomiGallery fallback failed: $t")
        }
    }

    private fun saveToXiaomiRecorder(ctx: Context, audio: IncomingAudio) {
        val targetName = if (audio.name.startsWith("Watch_")) audio.name else "Watch_${audio.name}"
        val mime = when (File(targetName).extension.lowercase()) {
            "m4a", "aac" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "amr" -> "audio/amr"
            else -> "audio/mp4"
        }

        // 优先走 Android 11+ MediaStore 直写 /sdcard/MIUI/sound_recorder/（免 Root、免全盘权限、小米录音机立即可见）
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, targetName)
                    put(android.provider.MediaStore.Audio.Media.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, "MIUI/sound_recorder")
                    put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { os ->
                        for (c in audio.chunks) if (c != null) os.write(c)
                    }
                    values.clear()
                    values.put(android.provider.MediaStore.Audio.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    Log.i(TAG, "Saved watch recording via MediaStore: MIUI/sound_recorder/$targetName ($mime)")
                    return
                }
            } catch (t: Throwable) {
                Log.w(TAG, "MediaStore MIUI/sound_recorder insert failed, falling back: $t")
            }
        }

        val ext = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { File("/sdcard") }
        val miuiDir = File(ext, "MIUI/sound_recorder")
        val finalFile = try {
            if (!miuiDir.exists()) miuiDir.mkdirs()
            val out = File(miuiDir, targetName)
            FileOutputStream(out).use { fos ->
                for (c in audio.chunks) if (c != null) fos.write(c)
            }
            out
        } catch (_: Throwable) {
            val tmp = File(ctx.cacheDir, targetName)
            FileOutputStream(tmp).use { fos ->
                for (c in audio.chunks) if (c != null) fos.write(c)
            }
            val destPath = File(miuiDir, targetName).absolutePath
            try {
                Runtime.getRuntime().exec(
                    arrayOf("su", "-c", "mkdir -p '${miuiDir.absolutePath}' && cp '${tmp.absolutePath}' '$destPath' && chmod 664 '$destPath'")
                ).waitFor()
                tmp.delete()
                File(destPath)
            } catch (t: Throwable) {
                Log.w(TAG, "root copy to MIUI/sound_recorder failed: $t")
                tmp
            }
        }
        try {
            finalFile.setLastModified(audio.mtime)
            MediaScannerConnection.scanFile(ctx, arrayOf(finalFile.absolutePath), arrayOf(mime), null)
            Log.i(TAG, "Saved watch recording to Xiaomi Recorder: ${finalFile.absolutePath} ($mime)")
        } catch (_: Throwable) {}
    }
}
