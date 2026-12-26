package dev.watchcontact.watch.ui

import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/**
 * 手机端真实应用/通知图标 Base64 解码与内存 LRU 缓存（供手表实时动态列表与超级岛详情页复用）。
 */
object CardIconCache {
    private val cache = LruCache<String, ImageBitmap>(24)

    fun decode(iconB64: String): ImageBitmap? {
        if (iconB64.isBlank()) return null
        val key = iconB64.hashCode().toString() + "_" + iconB64.length
        cache.get(key)?.let { return it }
        return try {
            val bytes = Base64.decode(iconB64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val img = bmp.asImageBitmap()
            cache.put(key, img)
            img
        } catch (_: Throwable) {
            null
        }
    }
}
