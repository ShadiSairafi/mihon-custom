package eu.kanade.domain.manga.duplicate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.cache.CoverCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Computes compact 64-bit Difference Hashes (dHash) for manga covers to detect identical
 * or re-compressed/resized cover art across different sources.
 */
@Inject
@SingleIn(AppScope::class)
class CoverPerceptualHash(
    private val context: Context,
    private val coverCache: CoverCache,
) {

    // Maps cache key -> computed 64-bit dHash (or NO_HASH sentinel if unavailable/flat)
    private val hashCache = ConcurrentHashMap<String, Long>()

    /**
     * Computes or returns a cached 64-bit dHash from local disk cover cache only (zero network).
     */
    fun hashFromDiskCache(manga: Manga): Long? {
        val cacheKey = cacheKeyFor(manga)
        hashCache[cacheKey]?.let { return it.takeUnless { it == NO_HASH } }

        val coverFile = resolveDiskCoverFile(manga) ?: return null
        val hash = computeDHash(coverFile)
        hashCache[cacheKey] = hash ?: NO_HASH
        return hash
    }

    /**
     * Computes or returns a cached 64-bit dHash for [manga], falling back to Coil's
     * ImageLoader (which shares the memory/disk cache of the currently opened MangaScreen).
     */
    suspend fun hashForManga(manga: Manga): Long? = withContext(Dispatchers.IO) {
        val cacheKey = cacheKeyFor(manga)
        hashCache[cacheKey]?.let { return@withContext it.takeUnless { it == NO_HASH } }

        resolveDiskCoverFile(manga)?.let { file ->
            val hash = computeDHash(file)
            if (hash != null) {
                hashCache[cacheKey] = hash
                return@withContext hash
            }
        }

        val request = ImageRequest.Builder(context)
            .data(manga)
            .size(64, 64)
            .allowHardware(false)
            .build()

        val result = runCatching { context.imageLoader.execute(request) }.getOrNull() as? SuccessResult
            ?: return@withContext null

        val bitmap = runCatching { result.image.toBitmap() }.getOrNull() ?: return@withContext null
        val hash = computeDHash(bitmap)
        hashCache[cacheKey] = hash ?: NO_HASH
        hash
    }

    private fun resolveDiskCoverFile(manga: Manga): File? {
        val custom = coverCache.getCustomCoverFile(manga.id)
        if (custom.exists() && custom.length() > 0L) return custom
        val regular = coverCache.getCoverFile(manga.thumbnailUrl)
        if (regular != null && regular.exists() && regular.length() > 0L) return regular
        return null
    }

    private fun cacheKeyFor(manga: Manga): String {
        return "${manga.id}:${manga.thumbnailUrl.orEmpty()}:${manga.coverLastModified?.epochSeconds ?: 0L}"
    }

    companion object {
        private const val NO_HASH = Long.MIN_VALUE
        private const val HASH_WIDTH = 9
        private const val HASH_HEIGHT = 8
        private const val MIN_LUMA_VARIANCE = 120.0

        const val MAX_STRICT_HAMMING_DISTANCE = 6
        const val MAX_RELAXED_HAMMING_DISTANCE = 9

        fun hammingDistance(a: Long, b: Long): Int {
            return java.lang.Long.bitCount(a xor b)
        }

        fun computeDHash(file: File): Long? {
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

                var sampleSize = 1
                while (bounds.outWidth / (sampleSize * 2) >= 64 && bounds.outHeight / (sampleSize * 2) >= 64) {
                    sampleSize *= 2
                }

                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
                try {
                    computeDHash(decoded)
                } finally {
                    decoded.recycle()
                }
            } catch (_: Throwable) {
                null
            }
        }

        fun computeDHash(source: Bitmap): Long? {
            if (source.width < 8 || source.height < 8) return null
            val scaled = Bitmap.createScaledBitmap(source, HASH_WIDTH, HASH_HEIGHT, true)
            try {
                val pixels = IntArray(HASH_WIDTH * HASH_HEIGHT)
                scaled.getPixels(pixels, 0, HASH_WIDTH, 0, 0, HASH_WIDTH, HASH_HEIGHT)

                val luma = DoubleArray(pixels.size)
                var sum = 0.0
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val gray = 0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p)
                    luma[i] = gray
                    sum += gray
                }

                // Reject flat/solid placeholder covers so they never false-match each other
                val mean = sum / luma.size
                var variance = 0.0
                for (g in luma) {
                    val diff = g - mean
                    variance += diff * diff
                }
                variance /= luma.size
                if (variance < MIN_LUMA_VARIANCE) return null

                var hash = 0L
                var bitIndex = 0
                for (y in 0 until HASH_HEIGHT) {
                    val rowOffset = y * HASH_WIDTH
                    for (x in 0 until HASH_WIDTH - 1) {
                        if (luma[rowOffset + x] > luma[rowOffset + x + 1]) {
                            hash = hash or (1L shl bitIndex)
                        }
                        bitIndex++
                    }
                }
                // Avoid colliding with the NO_HASH sentinel
                return if (hash == NO_HASH) hash xor 1L else hash
            } finally {
                if (scaled !== source) {
                    scaled.recycle()
                }
            }
        }
    }
}
