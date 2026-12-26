package dev.watchcontact.watch.service

import android.content.Context
import android.os.Environment
import android.os.FileObserver
import android.util.Base64
import android.util.Log
import dev.watchcontact.protocol.ContactProtocol
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 手表录音机 -> 小米手机录音机自动同步器（零后台轮询，仅在手机互联在线时按需同步）：
 * - 扫描三星手表原生录音机目录（/sdcard/Voice Recorder、/sdcard/Recordings/Voice Recorder 等）；
 * - 发现新录音（.m4a / .3ga / .amr / .wav / .mp3，<= 15MB）时，通过 FRAME_AUDIO_SYNC 分块推送到手机；
 * - 已同步记录按 "name:size:mtime" 持久化，不重复上传。
 */
object WatchRecorderSync {

    private const val TAG = "GWContact/WatchRecSync"
    private const val PREF_SYNCED = "gw_synced_recordings"
    private const val MAX_BYTES = 15 * 1024 * 1024L
    private const val CHUNK_BYTES = 24 * 1024 // ~32KB base64 < 64KB frame limit
    private val EXTS = setOf("m4a", "3ga", "amr", "wav", "mp3", "aac", "ogg")

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GWContact-WatchRec").apply { isDaemon = true }
    }
    private val observers = mutableListOf<FileObserver>()
    @Volatile private var linkedNow = false

    fun syncNow(context: Context) {
        val appCtx = context.applicationContext
        worker.execute {
            ensureStorageAccess()
            startObservers(appCtx)
            scanAndSync(appCtx, force = true)
        }
    }

    private fun ensureStorageAccess() {
        try {
            Runtime.getRuntime().exec(
                arrayOf("su", "-c", "appops set dev.watchcontact.watch MANAGE_EXTERNAL_STORAGE allow; pm grant dev.watchcontact.watch android.permission.READ_MEDIA_AUDIO 2>/dev/null")
            ).waitFor()
        } catch (_: Throwable) {}
    }

    fun onLinkedChanged(context: Context, linked: Boolean) {
        linkedNow = linked
        val appCtx = context.applicationContext
        if (linked) {
            worker.execute {
                ensureStorageAccess()
                startObservers(appCtx)
                scanAndSync(appCtx)
            }
        } else {
            stopObservers()
        }
    }

    private fun candidateDirs(): List<File> {
        val ext = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { File("/sdcard") }
        return listOf(
            File(ext, "Voice Recorder"),
            File(ext, "Recordings/Voice Recorder"),
            File(ext, "Recordings"),
            File(ext, "Samsung/Voice Recorder")
        ).filter { it.exists() && it.isDirectory }
    }

    @Synchronized
    private fun startObservers(ctx: Context) {
        stopObservers()
        for (dir in candidateDirs()) {
            try {
                @Suppress("DEPRECATION")
                val obs = object : FileObserver(dir.absolutePath, CLOSE_WRITE or MOVED_TO) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path.isNullOrBlank() || !linkedNow) return
                        val f = File(dir, path)
                        worker.execute {
                            try { Thread.sleep(800L) } catch (_: InterruptedException) {}
                            syncSingleFile(ctx, f)
                        }
                    }
                }
                obs.startWatching()
                observers.add(obs)
            } catch (t: Throwable) {
                Log.w(TAG, "FileObserver failed for ${dir.absolutePath}: $t")
            }
        }
    }

    @Synchronized
    private fun stopObservers() {
        for (o in observers) {
            try { o.stopWatching() } catch (_: Throwable) {}
        }
        observers.clear()
    }

    private fun scanAndSync(ctx: Context, force: Boolean = false) {
        if (!linkedNow && !force) return
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000L // 仅同步最近 7 天录音
        for (dir in candidateDirs()) {
            val files = try { dir.listFiles() } catch (_: Throwable) { null } ?: continue
            files.filter { it.isFile && it.lastModified() >= cutoff }
                .sortedBy { it.lastModified() }
                .forEach { f ->
                    if (!linkedNow && !force) return
                    syncSingleFile(ctx, f, force)
                }
        }
    }

    private fun syncSingleFile(ctx: Context, file: File, force: Boolean = false) {
        if ((!linkedNow && !force) || !file.exists() || !file.isFile) return
        val ext = file.extension.lowercase()
        if (ext !in EXTS) return
        val size = file.length()
        if (size <= 256L || size > MAX_BYTES) return

        val prefs = ctx.getSharedPreferences(PREF_SYNCED, Context.MODE_PRIVATE)
        val fp = "${file.name}:$size:${file.lastModified()}"
        if (prefs.getBoolean(fp, false)) return

        try {
            val id = "rec_${file.name.hashCode()}_${file.lastModified()}"
            val totalChunks = ((size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
            file.inputStream().use { ins ->
                val buf = ByteArray(CHUNK_BYTES)
                var idx = 0
                while (idx < totalChunks) {
                    if (!linkedNow) return
                    val read = ins.read(buf)
                    if (read <= 0) break
                    val slice = if (read == buf.size) buf else buf.copyOf(read)
                    val obj = JSONObject().apply {
                        put("id", id)
                        put("name", file.name)
                        put("idx", idx)
                        put("total", totalChunks)
                        put("mtime", file.lastModified())
                        put("data", Base64.encodeToString(slice, Base64.NO_WRAP))
                    }
                    WatchLinkClient.sendJson(ContactProtocol.FRAME_AUDIO_SYNC, obj)
                    idx++
                    Thread.sleep(35L) // 轻节流避免挤占蓝牙控制帧
                }
            }
            prefs.edit().putBoolean(fp, true).apply()
            Log.i(TAG, "Synced watch recording -> phone: ${file.name} (${size}B, $totalChunks chunks)")
        } catch (t: Throwable) {
            Log.w(TAG, "syncSingleFile(${file.name}) failed: $t")
        }
    }
}
