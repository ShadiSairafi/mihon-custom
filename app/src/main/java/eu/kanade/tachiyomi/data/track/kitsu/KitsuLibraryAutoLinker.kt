package eu.kanade.tachiyomi.data.track.kitsu

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.duplicate.OnlineTitleCrossReferencer
import eu.kanade.domain.manga.duplicate.TitleNormalizer
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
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
                _state.value = State.Running(
                    processed = index + 1,
                    total = toLink.size,
                    linked = linked,
                    alreadyTracked = alreadyTracked,
                    unmatched = unmatched,
                    currentTitle = manga.title,
                )

                try {
                    val bestMatch = findBestKitsuMatch(kitsu, manga, useOnlineAliases)
                    if (bestMatch != null) {
                        bestMatch.manga_id = manga.id
                        addTracks.bind(kitsu, bestMatch, manga.id)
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

                // Gentle pacing to avoid tripping Kitsu rate limits
                delay(REQUEST_DELAY_MS)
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

        // Step 1: Search Kitsu with the manga's title (and cleaned title if different)
        val initialQueries = LinkedHashSet<String>().apply {
            add(manga.title.trim())
            if (normTitle != manga.title.trim().lowercase()) {
                add(normTitle)
            }
            // Add up to 2 Latin-script alt titles parsed from description
            descAlts
                .filter { it.any { ch -> ch in 'a'..'z' || ch in 'A'..'Z' } }
                .take(2)
                .forEach(::add)
        }

        var bestCandidate: Pair<TrackSearch, Double>? = null
        for (query in initialQueries) {
            val results = kitsu.search(query)
            val match = pickBestResult(results, knownNormalizedTitles)
            if (match != null && (bestCandidate == null || match.second > bestCandidate.second)) {
                bestCandidate = match
                if (match.second >= 0.98) return match.first
            }
        }
        if (bestCandidate != null && bestCandidate.second >= MIN_ACCEPT_SCORE) {
            return bestCandidate.first
        }

        // Step 2: Cross-reference AniList / MangaDex alternate titles (catches Korean/Japanese aliases)
        if (useOnlineAliases) {
            val resolved = onlineCrossReferencer.resolveAliases(manga.title)
            if (resolved.normalizedAliases.isNotEmpty()) {
                knownNormalizedTitles.addAll(resolved.normalizedAliases)
                val latinAliases = resolved.normalizedAliases
                    .filter { it.length >= 4 && it.any { ch -> ch in 'a'..'z' } }
                    .distinct()
                    .take(3)
                for (alias in latinAliases) {
                    val results = kitsu.search(alias)
                    val match = pickBestResult(results, knownNormalizedTitles)
                    if (match != null && (bestCandidate == null || match.second > bestCandidate.second)) {
                        bestCandidate = match
                        if (match.second >= 0.98) return match.first
                    }
                    delay(150L)
                }
            }
        }

        return bestCandidate?.takeIf { it.second >= MIN_ACCEPT_SCORE }?.first
    }

    private fun pickBestResult(
        results: List<TrackSearch>,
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
        private const val REQUEST_DELAY_MS = 350L
    }
}
