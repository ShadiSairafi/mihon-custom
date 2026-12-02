package eu.kanade.domain.manga.duplicate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import mihon.core.metro.AppCoroutineScope
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.MangaWithReadCount
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracksPerManga
import tachiyomi.domain.track.model.Track

enum class DuplicateMatchReason {
    TRACKER_ID,
    EXACT_TITLE,
    ALT_TITLE_DESCRIPTION,
    ALT_TITLE_ONLINE,
    COVER_ART,
    SYNOPSIS_SIMILARITY,
    FUZZY_TITLE,
}

data class SmartDuplicateMatch(
    val manga: Manga,
    val chapterCount: Long,
    val readCount: Long,
    val isInLibrary: Boolean,
    val sourceName: String,
    val confidence: Float,
    val primaryReason: DuplicateMatchReason,
) {
    fun toMangaWithChapterCount(): MangaWithChapterCount {
        return MangaWithChapterCount(manga = manga, chapterCount = chapterCount)
    }
}

/**
 * Maintains a reactive in-memory HashMap index over all Library and Previously Read manga
 * and matches candidate entries across sources via:
 *  1. Shared tracker IDs
 *  2. Normalized & space-compacted title HashMap (O(1))
 *  3. Alternate titles parsed from manga descriptions (O(1))
 *  4. Token-indexed fuzzy title matching
 *  5. Synopsis 3-gram Jaccard + author overlap
 *  6. Cover perceptual hash (64-bit dHash)
 *  7. Optional cached AniList / MangaDex alternate-title cross-referencing
 */
@Inject
@SingleIn(AppScope::class)
class SmartDuplicateDetector(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val mangaRepository: MangaRepository,
    private val getTracksPerManga: GetTracksPerManga,
    private val sourceManager: SourceManager,
    private val coverPerceptualHash: CoverPerceptualHash,
    private val onlineCrossReferencer: OnlineTitleCrossReferencer,
    private val libraryPreferences: LibraryPreferences,
) {

    private class IndexedEntry(
        val record: MangaWithReadCount,
        val normalizedTitle: String,
        val compactTitle: String,
        val altTitlesNormalized: Set<String>,
        val tokens: Set<String>,
        val authors: Set<String>,
        val descriptionShingles: Set<Int>,
        val trackerKeys: Set<Pair<Long, Long>>,
    ) {
        val manga: Manga get() = record.manga
        val isInLibrary: Boolean get() = record.manga.favorite
    }

    private class DuplicateIndex(
        val entries: List<IndexedEntry>,
        val titleMap: Map<String, List<IndexedEntry>>,
        val compactTitleMap: Map<String, List<IndexedEntry>>,
        val tokenIndex: Map<String, List<IndexedEntry>>,
        val trackerMap: Map<Pair<Long, Long>, List<IndexedEntry>>,
    ) {
        companion object {
            val EMPTY = DuplicateIndex(
                entries = emptyList(),
                titleMap = emptyMap(),
                compactTitleMap = emptyMap(),
                tokenIndex = emptyMap(),
                trackerMap = emptyMap(),
            )
        }
    }

    private val indexFlow = combine(
        mangaRepository.getLibraryAndReadMangaWithCountsAsFlow(),
        getTracksPerManga.subscribe(),
    ) { records, tracksByManga ->
        buildIndex(records, tracksByManga)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(appScope, SharingStarted.WhileSubscribed(30_000L), null)

    /**
     * Progressively observes duplicate matches for [targetFlow]:
     * - Emits instant local HashMap + text/synopsis matches immediately
     * - Merges cover perceptual-hash matches once decoded
     * - Merges cached online AniList/MangaDex alternate-title matches if enabled
     */
    fun observeMatchesForManga(
        targetFlow: Flow<Manga>,
        includeReadNonLibrary: Boolean = true,
    ): Flow<List<SmartDuplicateMatch>> {
        val distinctTargets = targetFlow.distinctUntilChanged { old, new ->
            old.id == new.id &&
                old.title == new.title &&
                old.description == new.description &&
                old.author == new.author &&
                old.artist == new.artist &&
                old.thumbnailUrl == new.thumbnailUrl &&
                old.favorite == new.favorite
        }

        return combine(
            distinctTargets,
            indexFlow,
            libraryPreferences.duplicateDetectionOnlineLookup.changes(),
        ) { target, index, onlineEnabled ->
            Triple(target, index, onlineEnabled)
        }
            .transformLatest { (target, currentIndex, onlineEnabled) ->
                if (target.favorite) {
                    emit(emptyList())
                    return@transformLatest
                }

                val index = currentIndex ?: buildIndexSnapshot()
                if (index.entries.isEmpty()) {
                    emit(emptyList())
                    return@transformLatest
                }

                val targetTracks = getTracksPerManga.await()[target.id].orEmpty()

                // Stage 1: Instant local HashMap + fuzzy + synopsis matches
                val accumulated = LinkedHashMap<Long, SmartDuplicateMatch>()
                matchLocalTextAndTrackers(
                    target = target,
                    targetTracks = targetTracks,
                    index = index,
                    includeReadNonLibrary = includeReadNonLibrary,
                    out = accumulated,
                )
                emit(sortMatches(accumulated.values))

                // Stage 2: Optional online alternate-title cross-referencing (AniList / MangaDex, cached — fast ~0-150ms)
                if (onlineEnabled) {
                    val onlineAdded = matchByOnlineAliases(
                        target = target,
                        index = index,
                        includeReadNonLibrary = includeReadNonLibrary,
                        out = accumulated,
                    )
                    if (onlineAdded) {
                        emit(sortMatches(accumulated.values))
                    }
                }

                // Stage 3: Perceptual cover hash comparison (catches identical cover art under different titles)
                val coverAdded = matchByCoverHash(
                    target = target,
                    index = index,
                    includeReadNonLibrary = includeReadNonLibrary,
                    out = accumulated,
                )
                if (coverAdded) {
                    emit(sortMatches(accumulated.values))
                }
            }
            .flowOn(Dispatchers.IO)
            .distinctUntilChanged()
    }

    /**
     * One-shot lookup used when adding a manga to the library (e.g. DuplicateMangaDialog).
     */
    suspend fun findDuplicateLibraryManga(
        target: Manga,
        includeReadNonLibrary: Boolean = false,
    ): List<SmartDuplicateMatch> = withContext(Dispatchers.IO) {
        val index = indexFlow.value ?: buildIndexSnapshot()
        if (index.entries.isEmpty()) return@withContext emptyList()

        val targetTracks = getTracksPerManga.await()[target.id].orEmpty()
        val accumulated = LinkedHashMap<Long, SmartDuplicateMatch>()

        matchLocalTextAndTrackers(
            target = target,
            targetTracks = targetTracks,
            index = index,
            includeReadNonLibrary = includeReadNonLibrary,
            out = accumulated,
        )

        matchByCoverHash(
            target = target,
            index = index,
            includeReadNonLibrary = includeReadNonLibrary,
            out = accumulated,
        )

        if (libraryPreferences.duplicateDetectionOnlineLookup.get() && accumulated.isEmpty()) {
            matchByOnlineAliases(
                target = target,
                index = index,
                includeReadNonLibrary = includeReadNonLibrary,
                out = accumulated,
            )
        }

        sortMatches(accumulated.values)
    }

    private suspend fun buildIndexSnapshot(): DuplicateIndex {
        val records = mangaRepository.getLibraryAndReadMangaWithCounts()
        val tracks = getTracksPerManga.await()
        return buildIndex(records, tracks)
    }

    private fun buildIndex(
        records: List<MangaWithReadCount>,
        tracksByManga: Map<Long, List<Track>>,
    ): DuplicateIndex {
        if (records.isEmpty()) return DuplicateIndex.EMPTY

        val entries = ArrayList<IndexedEntry>(records.size)
        val titleMap = HashMap<String, MutableList<IndexedEntry>>(records.size * 2)
        val compactTitleMap = HashMap<String, MutableList<IndexedEntry>>(records.size * 2)
        val tokenIndex = HashMap<String, MutableList<IndexedEntry>>(records.size * 4)
        val trackerMap = HashMap<Pair<Long, Long>, MutableList<IndexedEntry>>()

        for (record in records) {
            val manga = record.manga
            val normTitle = TitleNormalizer.normalizeTitle(manga.title)
            val compact = TitleNormalizer.compactKey(normTitle)
            val altTitles = TitleNormalizer.extractAltTitlesFromDescription(manga.description)
                .map { TitleNormalizer.normalizeTitle(it) }
                .filter { it.length >= 2 }
                .toSet()
            val tokens = TitleNormalizer.significantTokens(normTitle)
            val authors = TitleNormalizer.normalizeAuthors(manga.author, manga.artist)
            val shingles = TitleNormalizer.descriptionShingles(manga.description)
            val trackerKeys = tracksByManga[manga.id]
                .orEmpty()
                .filter { it.remoteId != 0L }
                .map { it.trackerId to it.remoteId }
                .toSet()

            val entry = IndexedEntry(
                record = record,
                normalizedTitle = normTitle,
                compactTitle = compact,
                altTitlesNormalized = altTitles,
                tokens = tokens,
                authors = authors,
                descriptionShingles = shingles,
                trackerKeys = trackerKeys,
            )
            entries.add(entry)

            if (normTitle.isNotEmpty()) {
                titleMap.getOrPut(normTitle) { mutableListOf() }.add(entry)
                compactTitleMap.getOrPut(compact) { mutableListOf() }.add(entry)
            }
            for (alt in altTitles) {
                titleMap.getOrPut(alt) { mutableListOf() }.add(entry)
                val altCompact = TitleNormalizer.compactKey(alt)
                if (altCompact.length >= 3) {
                    compactTitleMap.getOrPut(altCompact) { mutableListOf() }.add(entry)
                }
            }
            for (token in tokens) {
                tokenIndex.getOrPut(token) { mutableListOf() }.add(entry)
            }
            for (tk in trackerKeys) {
                trackerMap.getOrPut(tk) { mutableListOf() }.add(entry)
            }
        }

        return DuplicateIndex(
            entries = entries,
            titleMap = titleMap,
            compactTitleMap = compactTitleMap,
            tokenIndex = tokenIndex,
            trackerMap = trackerMap,
        )
    }

    private suspend fun matchLocalTextAndTrackers(
        target: Manga,
        targetTracks: List<Track>,
        index: DuplicateIndex,
        includeReadNonLibrary: Boolean,
        out: MutableMap<Long, SmartDuplicateMatch>,
    ) {
        val targetNorm = TitleNormalizer.normalizeTitle(target.title)
        val targetCompact = TitleNormalizer.compactKey(targetNorm)
        val targetAltTitles = TitleNormalizer.extractAltTitlesFromDescription(target.description)
            .map { TitleNormalizer.normalizeTitle(it) }
            .filter { it.length >= 2 }
        val targetTokens = TitleNormalizer.significantTokens(targetNorm)
        val targetAuthors = TitleNormalizer.normalizeAuthors(target.author, target.artist)
        val targetShingles = TitleNormalizer.descriptionShingles(target.description)

        // 1. Shared tracker IDs
        for (track in targetTracks) {
            if (track.remoteId == 0L) continue
            index.trackerMap[track.trackerId to track.remoteId]?.forEach { entry ->
                recordCandidate(target, entry, includeReadNonLibrary, 1.0f, DuplicateMatchReason.TRACKER_ID, out)
            }
        }

        // 2. O(1) Normalized title & compact title HashMap lookup
        if (targetNorm.isNotEmpty()) {
            index.titleMap[targetNorm]?.forEach { entry ->
                val reason = if (entry.normalizedTitle == targetNorm) {
                    DuplicateMatchReason.EXACT_TITLE
                } else {
                    DuplicateMatchReason.ALT_TITLE_DESCRIPTION
                }
                val conf = if (reason == DuplicateMatchReason.EXACT_TITLE) 0.98f else 0.95f
                recordCandidate(target, entry, includeReadNonLibrary, conf, reason, out)
            }
            if (targetCompact.length >= 4) {
                index.compactTitleMap[targetCompact]?.forEach { entry ->
                    val reason = if (entry.compactTitle == targetCompact) {
                        DuplicateMatchReason.EXACT_TITLE
                    } else {
                        DuplicateMatchReason.ALT_TITLE_DESCRIPTION
                    }
                    val conf = if (reason == DuplicateMatchReason.EXACT_TITLE) 0.97f else 0.94f
                    recordCandidate(target, entry, includeReadNonLibrary, conf, reason, out)
                }
            }
        }

        // 3. O(1) Target description-extracted alt titles -> Library HashMap
        for (alt in targetAltTitles) {
            index.titleMap[alt]?.forEach { entry ->
                recordCandidate(target, entry, includeReadNonLibrary, 0.95f, DuplicateMatchReason.ALT_TITLE_DESCRIPTION, out)
            }
            val altCompact = TitleNormalizer.compactKey(alt)
            if (altCompact.length >= 4) {
                index.compactTitleMap[altCompact]?.forEach { entry ->
                    recordCandidate(target, entry, includeReadNonLibrary, 0.94f, DuplicateMatchReason.ALT_TITLE_DESCRIPTION, out)
                }
            }
        }

        // 4. Token-narrowed fuzzy title match
        if (targetTokens.isNotEmpty()) {
            val candidateCounts = HashMap<IndexedEntry, Int>()
            for (token in targetTokens) {
                index.tokenIndex[token]?.forEach { entry ->
                    if (entry.manga.id != target.id) {
                        candidateCounts[entry] = (candidateCounts[entry] ?: 0) + 1
                    }
                }
            }
            for ((entry, sharedTokens) in candidateCounts) {
                if (entry.manga.id in out) continue
                if (!includeReadNonLibrary && !entry.isInLibrary) continue
                if (sharedTokens == 0) continue

                val score = TitleNormalizer.computeFuzzyTitleScore(
                    normA = targetNorm,
                    tokensA = targetTokens,
                    normB = entry.normalizedTitle,
                    tokensB = entry.tokens,
                )
                if (score >= 0.84) {
                    recordCandidate(
                        target = target,
                        entry = entry,
                        includeReadNonLibrary = includeReadNonLibrary,
                        confidence = score.toFloat().coerceIn(0.82f, 0.92f),
                        reason = DuplicateMatchReason.FUZZY_TITLE,
                        out = out,
                    )
                }
            }
        }

        // 5. Synopsis 3-gram similarity (+ optional author confirmation)
        if (targetShingles.size >= 8) {
            for (entry in index.entries) {
                if (entry.manga.id == target.id || entry.manga.id in out) continue
                if (!includeReadNonLibrary && !entry.isInLibrary) continue
                if (entry.descriptionShingles.size < 8) continue

                val (jaccard, shared) = TitleNormalizer.synopsisSimilarity(targetShingles, entry.descriptionShingles)
                val sameAuthor = targetAuthors.isNotEmpty() && entry.authors.any { it in targetAuthors }

                val matched = (jaccard >= 0.38 && shared >= 6) || (sameAuthor && jaccard >= 0.24 && shared >= 5)
                if (matched) {
                    val conf = (0.86 + jaccard * 0.12).toFloat().coerceAtMost(0.95f)
                    recordCandidate(
                        target = target,
                        entry = entry,
                        includeReadNonLibrary = includeReadNonLibrary,
                        confidence = conf,
                        reason = DuplicateMatchReason.SYNOPSIS_SIMILARITY,
                        out = out,
                    )
                }
            }
        }
    }

    private suspend fun matchByCoverHash(
        target: Manga,
        index: DuplicateIndex,
        includeReadNonLibrary: Boolean,
        out: MutableMap<Long, SmartDuplicateMatch>,
    ): Boolean {
        val targetHash = coverPerceptualHash.hashForManga(target) ?: return false
        val targetAuthors = TitleNormalizer.normalizeAuthors(target.author, target.artist)
        var added = false

        for (entry in index.entries) {
            currentCoroutineContext().ensureActive()
            if (entry.manga.id == target.id || entry.manga.id in out) continue
            if (!includeReadNonLibrary && !entry.isInLibrary) continue

            val candidateHash = coverPerceptualHash.hashFromDiskCache(entry.manga) ?: continue
            val distance = CoverPerceptualHash.hammingDistance(targetHash, candidateHash)
            val sameAuthor = targetAuthors.isNotEmpty() && entry.authors.any { it in targetAuthors }

            val isMatch = distance <= CoverPerceptualHash.MAX_STRICT_HAMMING_DISTANCE ||
                (sameAuthor && distance <= CoverPerceptualHash.MAX_RELAXED_HAMMING_DISTANCE)

            if (isMatch) {
                val conf = (0.94f - distance * 0.01f).coerceAtLeast(0.84f)
                if (recordCandidate(target, entry, includeReadNonLibrary, conf, DuplicateMatchReason.COVER_ART, out)) {
                    added = true
                }
            }
        }
        return added
    }

    private suspend fun matchByOnlineAliases(
        target: Manga,
        index: DuplicateIndex,
        includeReadNonLibrary: Boolean,
        out: MutableMap<Long, SmartDuplicateMatch>,
    ): Boolean {
        if (target.title.isBlank()) return false
        val resolved = onlineCrossReferencer.resolveAliases(target.title)
        if (resolved.normalizedAliases.isEmpty()) return false

        var added = false
        for (alias in resolved.normalizedAliases) {
            index.titleMap[alias]?.forEach { entry ->
                if (recordCandidate(target, entry, includeReadNonLibrary, 0.93f, DuplicateMatchReason.ALT_TITLE_ONLINE, out)) {
                    added = true
                }
            }
            val aliasCompact = TitleNormalizer.compactKey(alias)
            if (aliasCompact.length >= 4) {
                index.compactTitleMap[aliasCompact]?.forEach { entry ->
                    if (recordCandidate(target, entry, includeReadNonLibrary, 0.92f, DuplicateMatchReason.ALT_TITLE_ONLINE, out)) {
                        added = true
                    }
                }
            }
        }

        // Also check fuzzy match of returned online aliases against library titles (catches slight wording differences)
        if (!added) {
            for (alias in resolved.normalizedAliases) {
                if (alias.length < 6) continue
                val aliasTokens = TitleNormalizer.significantTokens(alias)
                if (aliasTokens.size < 2) continue
                val candidates = HashSet<IndexedEntry>()
                for (tok in aliasTokens) {
                    index.tokenIndex[tok]?.let { candidates.addAll(it) }
                }
                for (entry in candidates) {
                    if (entry.manga.id == target.id || entry.manga.id in out) continue
                    if (!includeReadNonLibrary && !entry.isInLibrary) continue
                    val score = TitleNormalizer.computeFuzzyTitleScore(
                        normA = alias,
                        tokensA = aliasTokens,
                        normB = entry.normalizedTitle,
                        tokensB = entry.tokens,
                    )
                    if (score >= 0.88) {
                        if (recordCandidate(target, entry, includeReadNonLibrary, 0.90f, DuplicateMatchReason.ALT_TITLE_ONLINE, out)) {
                            added = true
                        }
                    }
                }
            }
        }

        return added
    }

    private suspend fun recordCandidate(
        target: Manga,
        entry: IndexedEntry,
        includeReadNonLibrary: Boolean,
        confidence: Float,
        reason: DuplicateMatchReason,
        out: MutableMap<Long, SmartDuplicateMatch>,
    ): Boolean {
        if (entry.manga.id == target.id) return false
        if (!includeReadNonLibrary && !entry.isInLibrary) return false

        val existing = out[entry.manga.id]
        if (existing != null && existing.confidence >= confidence) {
            return false
        }

        val sourceName = sourceManager.getOrStub(entry.manga.source).name
        out[entry.manga.id] = SmartDuplicateMatch(
            manga = entry.manga,
            chapterCount = entry.record.chapterCount,
            readCount = entry.record.readCount,
            isInLibrary = entry.isInLibrary,
            sourceName = sourceName,
            confidence = confidence,
            primaryReason = reason,
        )
        return true
    }

    private fun sortMatches(matches: Collection<SmartDuplicateMatch>): List<SmartDuplicateMatch> {
        return matches.sortedWith(
            compareByDescending<SmartDuplicateMatch> { it.isInLibrary }
                .thenByDescending { it.confidence }
                .thenByDescending { it.readCount }
                .thenByDescending { it.chapterCount },
        )
    }
}
