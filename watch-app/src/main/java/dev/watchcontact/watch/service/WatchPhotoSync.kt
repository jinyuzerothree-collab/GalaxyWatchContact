package dev.watchcontact.watch.service

import android.content.Context
import android.os.Environment
import android.util.Base64
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 手表未同步截图 / 照片一键补传至小米手机相册（Pictures/GalaxyWatch）：
 * - 扫描 /sdcard/DCIM/Screenshots、/sdcard/Pictures/Screenshots、/sdcard/Pictures、/sdcard/DCIM/Camera；
 * - 按 "name:size:mtime" 持久化已同步指纹，绝不重复上传，专为断联后漏传截图一键补齐设计。
 */
object WatchPhotoSync {

    private const val TAG = "GWContact/WatchPhotoSync"
    private const val PREF_SYNCED = "gw_synced_photos"
    private const val MAX_BYTES = 15 * 1024 * 1024L
    private const val CHUNK_BYTES = 24 * 1024
    private val EXTS = setOf("png", "jpg", "jpeg", "webp")

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GWContact-PhotoSync").apply { isDaemon = true }
    }
    @Volatile var syncing: Boolean = false; private set

    private fun candidateDirs(): List<File> {
        val ext = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { File("/sdcard") }
        return listOf(
            File(ext, "DCIM/Screenshots"),
            File(ext, "Pictures/Screenshots"),
            File(ext, "Pictures"),
            File(ext, "DCIM/Camera")
        ).filter { it.exists() && it.isDirectory }
    }

    private fun listUnsyncedFiles(ctx: Context): List<File> {
        val prefs = ctx.getSharedPreferences(PREF_SYNCED, Context.MODE_PRIVATE)
        val seen = HashSet<String>()
        val result = ArrayList<File>()
        for (dir in candidateDirs()) {
            val files = try { dir.listFiles() } catch (_: Throwable) { null } ?: continue
            for (f in files) {
                if (!f.isFile) continue
                if (f.extension.lowercase() !in EXTS) continue
                val size = f.length()
                if (size <= 256L || size > MAX_BYTES) continue
                val fp = "${f.name}:$size:${f.lastModified()}"
                if (prefs.getBoolean(fp, false)) continue
                if (seen.add(f.absolutePath)) result.add(f)
            }
        }
        return result.sortedBy { it.lastModified() }
    }

    fun countUnsynced(ctx: Context): Int = try {
        listUnsyncedFiles(ctx.applicationContext).size
    } catch (_: Throwable) {
        0
    }

    fun syncUnsyncedNow(context: Context, onFinished: (Int) -> Unit = {}) {
        val appCtx = context.applicationContext
        if (syncing) return
        syncing = true
        worker.execute {
            var sentCount = 0
            try {
                try {
                    Runtime.getRuntime().exec(
                        arrayOf(
                            "su", "-c",
                            "appops set dev.watchcontact.watch MANAGE_EXTERNAL_STORAGE allow; pm grant dev.watchcontact.watch android.permission.READ_MEDIA_IMAGES 2>/dev/null"
                        )
                    ).waitFor()
                } catch (_: Throwable) {}

                val prefs = appCtx.getSharedPreferences(PREF_SYNCED, Context.MODE_PRIVATE)
                val files = listUnsyncedFiles(appCtx)
                for (file in files) {
                    if (sendSinglePhoto(file)) {
                        val fp = "${file.name}:${file.length()}:${file.lastModified()}"
                        prefs.edit().putBoolean(fp, true).apply()
                        sentCount++
                    }
                }
                Log.i(TAG, "One-tap photo sync finished: sent=$sentCount/${files.size}")
            } catch (t: Throwable) {
                Log.w(TAG, "syncUnsyncedNow failed: $t")
            } finally {
                syncing = false
                android.os.Handler(android.os.Looper.getMainLooper()).post { onFinished(sentCount) }
            }
        }
    }

    private fun sendSinglePhoto(file: File): Boolean {
        return try {
            val size = file.length()
            val id = "img_${file.name.hashCode()}_${file.lastModified()}"
            val totalChunks = ((size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
            file.inputStream().use { ins ->
                val buf = ByteArray(CHUNK_BYTES)
                var idx = 0
                while (idx < totalChunks) {
                    val read = ins.read(buf)
                    if (read <= 0) break
                    val slice = if (read == buf.size) buf else buf.copyOf(read)
                    val obj = JSONObject().apply {
                        put("kind", "photo")
                        put("id", id)
                        put("name", file.name)
                        put("idx", idx)
                        put("total", totalChunks)
                        put("mtime", file.lastModified())
                        put("data", Base64.encodeToString(slice, Base64.NO_WRAP))
                    }
                    WatchLinkClient.sendJson(ContactProtocol.FRAME_AUDIO_SYNC, obj)
                    idx++
                    Thread.sleep(25L)
                }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "sendSinglePhoto(${file.name}) failed: $t")
            false
        }
    }
}
