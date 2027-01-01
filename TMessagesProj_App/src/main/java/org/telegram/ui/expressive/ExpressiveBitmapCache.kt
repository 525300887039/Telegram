package org.telegram.ui.expressive

import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Process-scoped bounded LruCache for decoded avatar and media thumbnails.
 * Eliminates repeated disk decode and placeholder flashes during fast LazyColumn flings.
 */
internal object ExpressiveBitmapCache {
    private val maxBytes: Int = run {
        // A screen of pictures at their full sharpness takes some 15 MB.
        val runtimeLimit = (Runtime.getRuntime().maxMemory() / 8L).coerceIn(8L * 1024L * 1024L, 48L * 1024L * 1024L)
        runtimeLimit.toInt()
    }

    private val cache = object : LruCache<String, ImageBitmap>(maxBytes) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            // 4 bytes per ARGB_8888 pixel
            return (value.width.toLong() * value.height.toLong() * 4L).coerceIn(1024L, Int.MAX_VALUE.toLong()).toInt()
        }
    }

    private val latestStampKeys = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun keyFor(file: File, maxPx: Int): String = "${file.absolutePath}:${file.lastModified()}:${file.length()}:${maxPx}"

    /** Non-statting in-memory lookup safe for synchronous Compose composition on the main thread. */
    fun getCached(path: String?, maxPx: Int): ImageBitmap? {
        if (path.isNullOrBlank()) return null
        val stamped = latestStampKeys["${path}:${maxPx}"] ?: return null
        return cache.get(stamped)
    }

    fun get(file: File?, maxPx: Int): ImageBitmap? {
        if (file == null) return null
        val key = keyFor(file, maxPx)
        val hit = cache.get(key)
        if (hit != null) {
            latestStampKeys["${file.absolutePath}:${maxPx}"] = key
        }
        return hit
    }

    /** P2-A3: concurrent requests for the same key share one decode. */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<ImageBitmap?>>()
    private val decodeScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    suspend fun getOrDecode(
        file: File,
        maxPx: Int,
        bypassCache: Boolean = false,
        decoder: (File, Int) -> android.graphics.Bitmap? = ::decodeCachedImage
    ): ImageBitmap? {
        val key = keyFor(file, maxPx)
        if (!bypassCache) {
            cache.get(key)?.let {
                latestStampKeys["${file.absolutePath}:${maxPx}"] = key
                return it
            }
        }
        val job = if (bypassCache) null else inFlight.computeIfAbsent(key) {
            decodeScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    runCatching { decoder(file, maxPx)?.asImageBitmap() }.getOrNull()?.also {
                        cache.put(key, it)
                        latestStampKeys["${file.absolutePath}:${maxPx}"] = key
                    }
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        if (job != null) return job.await()
        val decoded = withContext(Dispatchers.IO) {
            runCatching { decoder(file, maxPx)?.asImageBitmap() }.getOrNull()
        }
        if (decoded != null) {
            cache.put(key, decoded)
            latestStampKeys["${file.absolutePath}:${maxPx}"] = key
        } else {
            cache.remove(key)
        }
        return decoded
    }

    /** P2-A3: ComponentCallbacks2 levels → shrink or drop the cache. */
    fun trim(level: Int) {
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                cache.evictAll()
                latestStampKeys.clear()
            }
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> cache.trimToSize(maxBytes / 4)
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> cache.trimToSize(maxBytes / 2)
        }
    }

    fun putForTest(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }

    fun evictAll() {
        cache.evictAll()
        latestStampKeys.clear()
    }

    fun sizeBytes(): Int = cache.size()
}
