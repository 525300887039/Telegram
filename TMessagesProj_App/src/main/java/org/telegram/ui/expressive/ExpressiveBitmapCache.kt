package org.telegram.ui.expressive

import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Process-scoped bounded LruCache for decoded avatar and media thumbnails.
 * Eliminates repeated disk decode and placeholder flashes during fast LazyColumn flings.
 */
internal object ExpressiveBitmapCache {
    private val maxBytes: Int = run {
        val runtimeLimit = (Runtime.getRuntime().maxMemory() / 16L).coerceIn(4L * 1024L * 1024L, 24L * 1024L * 1024L)
        runtimeLimit.toInt()
    }

    private val cache = object : LruCache<String, ImageBitmap>(maxBytes) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            // 4 bytes per ARGB_8888 pixel
            return (value.width.toLong() * value.height.toLong() * 4L).coerceIn(1024L, Int.MAX_VALUE.toLong()).toInt()
        }
    }

    internal fun keyFor(file: File, maxPx: Int): String = "${file.absolutePath}:${file.lastModified()}:${file.length()}:$maxPx"

    fun get(file: File?, maxPx: Int): ImageBitmap? {
        if (file == null) return null
        return cache.get(keyFor(file, maxPx))
    }

    suspend fun getOrDecode(file: File, maxPx: Int, bypassCache: Boolean = false): ImageBitmap? {
        val key = keyFor(file, maxPx)
        if (!bypassCache) {
            cache.get(key)?.let { return it }
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching { decodeCachedImage(file, maxPx)?.asImageBitmap() }.getOrNull()
        }
        if (decoded != null) {
            cache.put(key, decoded)
        } else if (bypassCache) {
            cache.remove(key)
        }
        return decoded
    }

    fun putForTest(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }

    fun evictAll() {
        cache.evictAll()
    }

    fun sizeBytes(): Int = cache.size()
}
