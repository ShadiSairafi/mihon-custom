package eu.kanade.tachiyomi.data.track.kitsu

import android.content.Context
import com.apollographql.apollo.exception.ApolloHttpException
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.duplicate.OnlineTitleCrossReferencer
import eu.kanade.domain.manga.duplicate.TitleNormalizer
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracksPerManga
import tachiyomi.i18n.MR

/**
 * Automatically searches Kitsu for all untracked manga/manhwa in the user's library
 * (falling back to description and AniList/MangaDex alternate titles when needed),
 * binds high-confidence matches, and syncs the user's current reading progress.
 *
 * Includes gentle pacing and automatic HTTP 429 exponential backoff so large libraries
 * link reliably without tripping Kitsu's API rate limits.
 */
@Inject
@SingleIn(AppScope::class)
class KitsuLibraryAutoLinker(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val trackerManager: TrackerManager,
    private val getFavorites: GetFavorites,
    private val getTracksPerManga: GetTracksPerManga,
    private val addTracks: AddTracks,
    private val onlineCrossReferencer: OnlineTitleCrossReferencer,
    private val libraryPreferences: LibraryPreferences,
) {

    sealed interface State {
        data object Idle : State
        data class Running(
            val processed: Int,
            val total: Int,
            val linked: Int,
            val alreadyTracked: Int,
            val unmatched: Int,
            val currentTitle: String,
        ) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    private var lastKitsuRequestAtMs: Long = 0L

    fun toggleStartOrCancel() {
        val existing = activeJob
        if (existing != null && existing.isActive) {
            existing.cancel()
            return
        }

        val kitsu = trackerManager.kitsu
        if (!kitsu.isLoggedIn || kitsu.getIfAuthExpired()) {
            context.toast(MR.strings.kitsu_auto_link_login_required)
            return
        }

        activeJob = appScope.launch(Dispatchers.IO) {
            runAutoLink(kitsu)
        }
    }

    private suspend fun runAutoLink(kitsu: Kitsu) {
        var linked = 0
        var alreadyTracked = 0
        var unmatched = 0

        try {
            val libraryManga = getFavorites.await().sortedBy { it.title.lowercase() }
            val tracksByManga = getTracksPerManga.await()

            val toLink = libraryManga.filter { manga ->
                val hasKitsu = tracksByManga[manga.id].orEmpty().any { it.trackerId == kitsu.id }
                if (hasKitsu) {
                    alreadyTracked++
                    false
                } else {
                    true
                }
            }

            if (toLink.isEmpty()) {
                withContext(Dispatchers.Main) {
                    context.toast(
                        context.stringResource(MR.strings.kitsu_auto_link_done, 0, alreadyTracked, 0),
                    )
                }
                return
            }

            val useOnlineAliases = libraryPreferences.duplicateDetectionOnlineLookup.get()

            toLink.forEachIndexed { index, manga ->
                fun updateProgress(label: String = manga.title) {
                    _state.value = State.Running(
                        processed = index + 1,
                        total = toLink.size,
                        linked = linked,
                        alreadyTracked = alreadyTracked,
                        unmatched = unmatched,
                        currentTitle = label,
                    )
                }

                updateProgress()

                try {
                    val bestMatch = findBestKitsuMatch(
                        kitsu = kitsu,
                        manga = manga,
                        useOnlineAliases = useOnlineAliases,
                        onRateLimitWait = { seconds ->
                            updateProgress("${manga.title} (Kitsu rate limit, retrying in ${seconds}s)")
                        },
                    )
                    if (bestMatch != null) {
                        bestMatch.manga_id = manga.id
                        withKitsuRateLimitRetry(
                            onRateLimitWait = { seconds ->
                                updateProgress("${manga.title} (Kitsu rate limit, retrying in ${seconds}s)")
                            },
                        ) {
                            addTracks.bind(kitsu, bestMatch, manga.id)
                        }
                        linked++
                    } else {
                        unmatched++
                    }
                } catch (e: KitsuTokenExpired) {
                    withContext(Dispatchers.Main) {
                        context.toast(e.message ?: "Kitsu session expired")
                    }
                    return
                } catch (e: KitsuNotAuthenticated) {
                    withContext(Dispatchers.Main) {
                        context.toast(e.message ?: "Not logged in to Kitsu")
                    }
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "Kitsu auto-link failed for '${manga.title}'" }
                    unmatched++
                }
            }

            withContext(Dispatchers.Main) {
                context.toast(
                    context.stringResource(MR.strings.kitsu_auto_link_done, linked, alreadyTracked, unmatched),
                )
            }
        } catch (_: CancellationException) {
            withContext(Dispatchers.Main) {
                context.toast(
                    context.stringResource(MR.strings.kitsu_auto_link_cancelled, linked),
                )
            }
        } finally {
            _state.value = State.Idle
            activeJob = null
        }
    }

    private suspend fun findBestKitsuMatch(
        kitsu: Kitsu,
        manga: Manga,
        useOnlineAliases: Boolean,
        onRateLimitWait: (Long) -> Unit,
    ): TrackSearch? {
        val normTitle = TitleNormalizer.normalizeTitle(manga.title)
        if (normTitle.isBlank()) return null

        val descAlts = TitleNormalizer.extractAltTitlesFromDescription(manga.description)
        val knownNormalizedTitles = LinkedHashSet<String>().apply {
            add(normTitle)
            descAlts.map { TitleNormalizer.normalizeTitle(it) }
                .filter { it.length >= 2 }
                .forEach(::add)
        }

        // Accumulate all Kitsu results returned across queries so newly discovered AniList/MangaDex
        // aliases can match romanized Korean/Japanese canonical titles without extra Kitsu calls.
        val collectedResults = LinkedHashMap<Long, TrackSearch>()
        val triedQueryKeys = HashSet<String>()

        suspend fun searchAndCollect(rawQuery: String): Pair<TrackSearch, Double>? {
            val trimmed = rawQuery.trim()
            val queryKey = TitleNormalizer.compactKey(TitleNormalizer.normalizeTitle(trimmed))
            if (trimmed.length < 2 || !triedQueryKeys.add(queryKey)) return null

            val results = withKitsuRateLimitRetry(onRateLimitWait) {
                kitsu.search(trimmed)
            }
            for (result in results) {
                collectedResults.putIfAbsent(result.remote_id, result)
            }
            return pickBestResult(collectedResults.values, knownNormalizedTitles)
        }

        // Step 1: Primary title (and at most 1 distinct description alt title)
        val initialQueries = buildList {
            add(manga.title.trim())
            descAlts
                .firstOrNull { alt ->
                    val altNorm = TitleNormalizer.normalizeTitle(alt)
                    altNorm.length >= 4 &&
                        alt.any { ch -> ch in 'a'..'z' || ch in 'A'..'Z' } &&
                        TitleNormalizer.compactKey(altNorm) != TitleNormalizer.compactKey(normTitle)
                }
                ?.let(::add)
        }

        var bestCandidate: Pair<TrackSearch, Double>? = null
        for (query in initialQueries) {
            val match = searchAndCollect(query)
            if (match != null && (bestCandidate == null || match.second > bestCandidate.second)) {
                bestCandidate = match
                if (match.second >= MIN_ACCEPT_SCORE) return match.first
            }
        }

        // Step 2: Cross-reference AniList / MangaDex alternate titles (no Kitsu quota cost!)
        if (useOnlineAliases) {
            val resolved = onlineCrossReferencer.resolveAliases(manga.title)
            if (resolved.normalizedAliases.isNotEmpty()) {
                knownNormalizedTitles.addAll(resolved.normalizedAliases)

                // Re-score Kitsu results already returned from Step 1 against all discovered aliases
                val cachedAliasMatch = pickBestResult(collectedResults.values, knownNormalizedTitles)
                if (cachedAliasMatch != null && cachedAliasMatch.second >= MIN_ACCEPT_SCORE) {
                    return cachedAliasMatch.first
                }

                // Only query Kitsu again for up to 2 distinct Latin aliases not yet searched
                val latinAliases = resolved.normalizedAliases
                    .filter { it.length >= 4 && it.any { ch -> ch in 'a'..'z' } }
                    .distinctBy { TitleNormalizer.compactKey(it) }
                    .filter { TitleNormalizer.compactKey(it) !in triedQueryKeys }
                    .take(2)
                for (alias in latinAliases) {
                    val match = searchAndCollect(alias)
                    if (match != null && (bestCandidate == null || match.second > bestCandidate.second)) {
                        bestCandidate = match
                        if (match.second >= MIN_ACCEPT_SCORE) return match.first
                    }
                }
            }
        }

        return bestCandidate?.takeIf { it.second >= MIN_ACCEPT_SCORE }?.first
    }

    private suspend fun <T> withKitsuRateLimitRetry(
        onRateLimitWait: (Long) -> Unit,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        while (true) {
            // Pace every Kitsu API request so bursts never trigger HTTP 429
            val elapsed = System.currentTimeMillis() - lastKitsuRequestAtMs
            if (elapsed < KITSU_REQUEST_SPACING_MS) {
                delay(KITSU_REQUEST_SPACING_MS - elapsed)
            }
            lastKitsuRequestAtMs = System.currentTimeMillis()

            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!isRateLimited(e) || attempt >= RATE_LIMIT_BACKOFF_MS.size) {
                    throw e
                }
                val waitMs = RATE_LIMIT_BACKOFF_MS[attempt++]
                logcat(LogPriority.WARN) {
                    "Kitsu rate limit (429) hit; backing off ${waitMs / 1000}s before retry #$attempt"
                }
                onRateLimitWait(waitMs / 1000L)
                delay(waitMs)
            }
        }
    }

    private fun isRateLimited(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 6) {
            if (current is HttpException && current.code == 429) return true
            if (current is ApolloHttpException && current.statusCode == 429) return true
            val msg = current.message
            if (msg != null && ("429" in msg || "too many requests" in msg.lowercase())) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun pickBestResult(
        results: Collection<TrackSearch>,
        knownNormalizedTitles: Set<String>,
    ): Pair<TrackSearch, Double>? {
        if (results.isEmpty()) return null

        val knownCompacts = knownNormalizedTitles.mapTo(HashSet()) { TitleNormalizer.compactKey(it) }
        val knownTokenList = knownNormalizedTitles.map { it to TitleNormalizer.significantTokens(it) }

        var best: Pair<TrackSearch, Double>? = null
        for (result in results) {
            val candNorm = TitleNormalizer.normalizeTitle(result.title)
            if (candNorm.isBlank()) continue
            val candCompact = TitleNormalizer.compactKey(candNorm)

            val score = when {
                candNorm in knownNormalizedTitles -> 1.0
                candCompact.length >= 4 && candCompact in knownCompacts -> 0.98
                else -> {
                    val candTokens = TitleNormalizer.significantTokens(candNorm)
                    knownTokenList.maxOfOrNull { (knownNorm, knownTokens) ->
                        TitleNormalizer.computeFuzzyTitleScore(
                            normA = knownNorm,
                            tokensA = knownTokens,
                            normB = candNorm,
                            tokensB = candTokens,
                        )
                    } ?: 0.0
                }
            }

            if (score >= MIN_ACCEPT_SCORE) {
                // Slight tie-breaker preferring serialized series over oneshots/doujinshi
                val typeBonus = when (result.publishing_type.lowercase()) {
                    "manhwa", "manga", "manhua" -> 0.004
                    "oneshot", "doujin" -> -0.008
                    else -> 0.0
                }
                val chapterBonus = if (result.total_chapters > 1) 0.002 else 0.0
                val weightedScore = score + typeBonus + chapterBonus
                if (best == null || weightedScore > best.second) {
                    best = result to weightedScore
                }
            }
        }
        return best
    }

    companion object {
        private const val MIN_ACCEPT_SCORE = 0.85
        private const val KITSU_REQUEST_SPACING_MS = 1_100L
        private val RATE_LIMIT_BACKOFF_MS = longArrayOf(15_000L, 30_000L, 60_000L)
    }
}
