package eu.kanade.tachiyomi.data.coil

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

/**
 * Automatically heals broken/stale library cover URLs (e.g., when a scanlation site migrates
 * its image CDN or domain, leaving old thumbnail URLs returning 404/410 or TLS handshake errors)
 * by querying the manga's source for its current thumbnail URL and persisting it to the database.
 */
@Inject
@SingleIn(AppScope::class)
class LibraryCoverRefresher(
    private val mangaRepository: MangaRepository,
    private val sourceManager: SourceManager,
    private val coverCache: CoverCache,
) {
    private val lastAttemptMs = ConcurrentHashMap<Long, Long>()
    private val refreshSemaphore = Semaphore(MAX_CONCURRENT_REFRESHES)

    suspend fun refreshStaleCoverUrl(mangaId: Long, failedUrl: String): String? {
        val now = System.currentTimeMillis()
        val previousAttempt = lastAttemptMs[mangaId]
        if (previousAttempt != null && now - previousAttempt < RETRY_COOLDOWN_MS) {
            return null
        }
        lastAttemptMs[mangaId] = now

        return refreshSemaphore.withPermit {
            try {
                val manga = try {
                    mangaRepository.getMangaById(mangaId)
                } catch (_: Exception) {
                    return@withPermit null
                }
                if (!manga.favorite) return@withPermit null

                // Another concurrent request may already have refreshed this manga's cover URL
                val currentStored = manga.thumbnailUrl
                if (!currentStored.isNullOrBlank() && currentStored != failedUrl) {
                    return@withPermit currentStored
                }

                val source = sourceManager.get(manga.source) as? HttpSource ?: return@withPermit null
                val update = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    source.getMangaUpdate(
                        manga = manga.toSManga(),
                        chapters = emptyList(),
                        fetchDetails = true,
                        fetchChapters = false,
                    )
                } ?: return@withPermit null

                val freshUrl = update.manga.thumbnail_url
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it != failedUrl }
                    ?: return@withPermit null

                coverCache.deleteFromCache(manga, deleteCustomCover = false)
                mangaRepository.updateRemote(
                    MangaRemoteUpdate(
                        id = manga.id,
                        title = null,
                        author = null,
                        artist = null,
                        description = null,
                        genre = null,
                        status = manga.status,
                        thumbnailUrl = freshUrl,
                        updateStrategy = manga.updateStrategy,
                        memo = manga.memo,
                        initialized = manga.initialized,
                        coverLastModified = Clock.System.now(),
                    ),
                )

                logcat(LogPriority.INFO) {
                    "Auto-healed stale cover for '${manga.title}': $failedUrl -> $freshUrl"
                }
                freshUrl
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) { "Failed to auto-heal cover for mangaId=$mangaId" }
                null
            }
        }
    }

    companion object {
        private const val MAX_CONCURRENT_REFRESHES = 3
        private const val FETCH_TIMEOUT_MS = 15_000L
        private const val RETRY_COOLDOWN_MS = 10 * 60 * 1000L
    }
}
