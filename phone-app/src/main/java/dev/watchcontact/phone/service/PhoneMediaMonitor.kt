package dev.watchcontact.phone.service

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 手机媒体会话监听（依赖“通知使用权”授予 CardListenerService）：
 * - 实时采集当前播放 App / 曲目 / 播放状态，变化时回调推送给手表；
 * - 播放暂停/切歌走 MediaController.transportControls，比模拟媒体键可靠。
 */
object PhoneMediaMonitor {

    private const val TAG = "GWContact/Media"

    @Volatile var playing = false; private set
    @Volatile var title = ""; private set
    @Volatile var artist = ""; private set
    @Volatile var app = ""; private set
    @Volatile var artB64 = ""; private set
    @Volatile var positionMs = 0L; private set
    @Volatile var durationMs = 0L; private set
    @Volatile var updatedAt = 0L; private set
    @Volatile var available = false; private set
    private var lastArtKey = ""

    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var onChange: (() -> Unit)? = null
    private var msm: MediaSessionManager? = null

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
        override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
        override fun onSessionDestroyed() {
            controller = null
            pickFromActive()
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        pick(list.orEmpty())
    }

    private var appCtxRef: Context? = null

    fun start(context: Context, onChange: () -> Unit) {
        this.onChange = onChange
        val appCtx = context.applicationContext
        appCtxRef = appCtx
        main.post {
            try {
                val m = appCtx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                msm = m
                val comp = ComponentName(appCtx, CardListenerService::class.java)
                m.addOnActiveSessionsChangedListener(sessionsListener, comp, main)
                pick(m.getActiveSessions(comp))
                available = true
            } catch (se: SecurityException) {
                available = false
                Log.w(TAG, "通知使用权未授予，无法读取媒体会话: $se")
            } catch (t: Throwable) {
                Log.w(TAG, "media monitor start failed: $t")
            }
        }
    }

    fun refreshActive(context: Context) {
        val appCtx = context.applicationContext
        appCtxRef = appCtx
        try {
            val m = msm ?: (appCtx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager) ?: return
            msm = m
            val comp = ComponentName(appCtx, CardListenerService::class.java)
            pick(m.getActiveSessions(comp))
            available = true
        } catch (_: Throwable) {}
    }

    private fun pickFromActive() {
        val m = msm ?: return
        val ctx = appCtxRef ?: return
        try {
            pick(m.getActiveSessions(ComponentName(ctx, CardListenerService::class.java)))
        } catch (_: Throwable) {
            refresh()
        }
    }

    private fun pick(list: List<MediaController>) {
        val next = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull()
        if (next?.sessionToken != controller?.sessionToken) {
            try { controller?.unregisterCallback(callback) } catch (_: Throwable) {}
            controller = next
            try { next?.registerCallback(callback, main) } catch (_: Throwable) {}
        }
        refresh()
    }

    private fun refresh() {
        val c = controller
        val pb = c?.playbackState
        val st = pb?.state
        val md = c?.metadata
        val newPlaying = st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
        val newTitle = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val newArtist = (md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty()
        val newApp = c?.packageName.orEmpty()
        val newDuration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val rawPos = pb?.position?.coerceAtLeast(0L) ?: 0L
        val elapsedSinceUpdate = if (newPlaying && pb != null && pb.lastPositionUpdateTime > 0L) {
            ((android.os.SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime).coerceAtLeast(0L) *
                pb.playbackSpeed.coerceAtLeast(0f)).toLong()
        } else 0L
        val newPos = if (newDuration > 0L) (rawPos + elapsedSinceUpdate).coerceIn(0L, newDuration) else rawPos
        val now = System.currentTimeMillis()

        val artKey = "$newApp|$newTitle|$newArtist"
        var newArt = artB64
        if (artKey != lastArtKey || newArt.isBlank()) {
            lastArtKey = artKey
            newArt = encodeAlbumArt(md)
        }

        val posJump = kotlin.math.abs(newPos - positionMs) > 2500L
        val changed = newPlaying != playing || newTitle != title || newArtist != artist ||
            newApp != app || newDuration != durationMs || newArt != artB64 || posJump
        playing = newPlaying
        title = newTitle
        artist = newArtist
        app = newApp
        artB64 = newArt
        positionMs = newPos
        durationMs = newDuration
        updatedAt = now
        if (changed) onChange?.invoke()
    }

    private fun encodeAlbumArt(md: MediaMetadata?): String {
        if (md == null) return ""
        val raw = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: return ""
        return try {
            val scaled = android.graphics.Bitmap.createScaledBitmap(raw, 120, 120, true)
            val baos = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, baos)
            if (scaled !== raw) scaled.recycle()
            android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun resolveActiveController(): MediaController? {
        val ctx = appCtxRef
        if (ctx != null) {
            try {
                val m = msm ?: (ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager)
                if (m != null) {
                    msm = m
                    val list = m.getActiveSessions(ComponentName(ctx, CardListenerService::class.java))
                    val picked = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                        ?: list.firstOrNull()
                    if (picked != null) {
                        if (picked.sessionToken != controller?.sessionToken) {
                            try { controller?.unregisterCallback(callback) } catch (_: Throwable) {}
                            controller = picked
                            try { picked.registerCallback(callback, main) } catch (_: Throwable) {}
                        }
                        return picked
                    }
                }
            } catch (_: Throwable) {}
        }
        return controller
    }

    /** @return true 表示已经通过媒体会话处理 */
    fun toggle(): Boolean {
        val c = resolveActiveController() ?: return false
        val isPlayingNow = c.playbackState?.state == PlaybackState.STATE_PLAYING ||
            c.playbackState?.state == PlaybackState.STATE_BUFFERING
        main.post {
            try {
                if (isPlayingNow) c.transportControls.pause() else c.transportControls.play()
            } catch (_: Throwable) {}
        }
        return true
    }

    fun next(): Boolean {
        val c = resolveActiveController() ?: return false
        main.post {
            try { c.transportControls.skipToNext() } catch (_: Throwable) {}
        }
        return true
    }

    fun previous(): Boolean {
        val c = resolveActiveController() ?: return false
        main.post {
            try { c.transportControls.skipToPrevious() } catch (_: Throwable) {}
        }
        return true
    }
}
