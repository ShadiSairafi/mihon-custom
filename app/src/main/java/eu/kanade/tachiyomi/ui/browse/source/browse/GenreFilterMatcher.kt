package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import java.text.Normalizer
import java.util.Locale

sealed interface GenreMatchResult {
    data class Matched(val matchedLabel: String) : GenreMatchResult
    data object NotFound : GenreMatchResult
}

/**
 * Resolves and applies genre filters across diverse Mihon/Tachiyomi extension filter structures
 * (nested groups, TriState, CheckBox, Select<Any> including Pair/custom objects, and genre Text filters),
 * handling punctuation/spelling differences, count suffixes, and common manga/manhwa aliases.
 */
object GenreFilterMatcher {

    private val diacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val prefixRegex = Regex("^(#|genre\\s*:|genres\\s*:|tag\\s*:|tags\\s*:|theme\\s*:|format\\s*:|demographic\\s*:)+", RegexOption.IGNORE_CASE)
    private val trailingCountRegex = Regex("(\\s*[(\\[\\-–—]\\s*\\d+[kKmM+]?\\s*[)\\]]?|\\s+\\d+)$")
    private val nonAlnumRegex = Regex("[^\\p{L}\\p{N}]+")
    private val multiSpaceRegex = Regex("\\s+")
    private val explicitGenrePrefixRegex = Regex("^(?:genre|tag):\\s*(.+)$", RegexOption.IGNORE_CASE)

    private val genreContainerKeywords = listOf(
        "genre",
        "tag",
        "theme",
        "category",
        "categories",
        "demographic",
        "format",
        "content",
        "subject",
        "type",
    )

    private val nonGenreContainerKeywords = listOf(
        "sort",
        "order",
        "status",
        "lang",
        "language",
        "year",
        "rating",
        "author",
        "artist",
        "studio",
        "scanlator",
        "exclude",
        "blacklist",
        "page",
    )

    private val placeholderSelectOptions = setOf(
        "",
        "all",
        "any",
        "none",
        "default",
        "select",
        "select genre",
        "all genres",
        "choose",
        "-",
        "--",
        "---",
    )

    private val lazyReloadHeaderHints = listOf(
        "press 'reset'",
        "press \"reset\"",
        "tap 'reset'",
        "tap \"reset\"",
        "hit 'reset'",
        "click 'reset'",
        "reset to attempt",
        "reset to show",
        "reset to load",
        "reset to fetch",
        "reset filter",
        "reload genre",
    )

    /**
     * Canonical synonym clusters for common manga/manhwa/manhua genres.
     * Every term in a cluster maps to the first (canonical) entry.
     */
    private val aliasToCanonical: Map<String, String> = buildMap {
        val clusters = listOf(
            listOf("sci fi", "science fiction", "scifi", "sf"),
            listOf("slice of life", "sol"),
            listOf("shounen", "shonen"),
            listOf("shoujo", "shojo"),
            listOf("boys love", "boy love", "shounen ai", "shonen ai", "bl", "yaoi"),
            listOf("girls love", "girl love", "shoujo ai", "shojo ai", "gl", "yuri"),
            listOf("martial arts", "martial art"),
            listOf("isekai", "another world", "otherworld", "different world"),
            listOf("school life", "school"),
            listOf("webtoon", "webtoons", "long strip"),
            listOf("manhwa", "korean"),
            listOf("manhua", "chinese"),
            listOf("super power", "super powers", "superpower", "superpowers"),
            listOf("video games", "video game", "gaming", "game", "games"),
            listOf("post apocalyptic", "post apocalypse", "apocalyptic", "apocalypse"),
            listOf("psychological", "psychology"),
            listOf("historical", "history"),
            listOf("philosophical", "philosophy"),
            listOf("crime", "criminal"),
            listOf("medical", "medicine"),
            listOf("cooking", "food", "culinary", "gourmet"),
            listOf("crossdressing", "cross dressing"),
            listOf("gender bender", "genderswap", "gender swap"),
            listOf("virtual reality", "vr"),
            listOf("full color", "full colour", "colored", "coloured", "color", "colour"),
            listOf("magic", "magical"),
            listOf("magic fantasy", "magical fantasy"),
            listOf("demons", "demon"),
            listOf("vampires", "vampire"),
            listOf("monsters", "monster"),
            listOf("zombies", "zombie"),
            listOf("ghosts", "ghost"),
            listOf("aliens", "alien"),
            listOf("animals", "animal"),
            listOf("sports", "sport"),
            listOf("music", "musical"),
            listOf("romance", "romantic"),
            listOf("comedy", "comedic"),
            listOf("tragedy", "tragic"),
            listOf("supernatural", "paranormal"),
            listOf("office workers", "office worker", "office"),
            listOf("time travel", "time loop"),
            listOf("adaptation", "adapted"),
            listOf("oneshot", "one shot"),
            listOf("4 koma", "yonkoma"),
            listOf("delinquents", "delinquent"),
            listOf("ninja", "ninjas"),
            listOf("samurai", "samurais"),
            listOf("mafia", "yakuza"),
            listOf("reincarnation", "reincarnated"),
            listOf("regression", "regressed"),
            listOf("overpowered", "op mc"),
            listOf("award winning", "award winner"),
        )
        for (cluster in clusters) {
            val canonical = cluster.first()
            for (term in cluster) {
                put(term, canonical)
                put(term.replace(" ", ""), canonical)
            }
        }
    }

    private data class CandidateFilter(
        val label: String,
        val normalized: String,
        val compact: String,
        val singular: String,
        val canonical: String,
        val isGenreContext: Boolean,
        val activate: () -> Unit,
    )

    private data class TextGenreCandidate(
        val filter: Filter.Text,
        val priority: Int,
    )

    fun extractExplicitGenreQuery(rawQuery: String?): String? {
        if (rawQuery.isNullOrBlank()) return null
        val match = explicitGenrePrefixRegex.matchEntire(rawQuery.trim()) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    fun normalizeGenre(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        text = prefixRegex.replace(text, "").trim()
        text = trailingCountRegex.replace(text, "").trim()
        // Normalize smart apostrophes and diacritics
        text = text.replace('’', '\'').replace('‘', '\'').replace("'", "")
        text = Normalizer.normalize(text, Normalizer.Form.NFKD)
        text = diacriticsRegex.replace(text, "")
        text = text.lowercase(Locale.ROOT)
        text = nonAlnumRegex.replace(text, " ")
        return multiSpaceRegex.replace(text, " ").trim()
    }

    fun canonicalGenreKey(normalized: String): String {
        if (normalized.isEmpty()) return ""
        aliasToCanonical[normalized]?.let { return it }
        val compact = normalized.replace(" ", "")
        aliasToCanonical[compact]?.let { return it }
        val singular = singularize(normalized)
        aliasToCanonical[singular]?.let { return it }
        return singular
    }

    private fun singularize(normalized: String): String {
        if (normalized.length <= 3) return normalized
        return when {
            normalized.endsWith("ies") && normalized.length > 4 -> normalized.dropLast(3) + "y"
            normalized.endsWith("es") && !normalized.endsWith("ses") && normalized.length > 4 -> normalized.dropLast(1)
            normalized.endsWith("s") && !normalized.endsWith("ss") -> normalized.dropLast(1)
            else -> normalized
        }
    }

    /**
     * Extracts a human-readable label from a [Filter.Select] option value, supporting
     * Strings, Pairs (first = display label in most Mihon extensions), and custom objects.
     */
    fun selectOptionLabel(option: Any?): String {
        return when (option) {
            null -> ""
            is String -> option
            is Pair<*, *> -> option.first?.toString().orEmpty()
            else -> option.toString()
        }.trim()
    }

    /**
     * Checks whether an extension's [FilterList] looks like it uses lazy/async genre loading
     * (e.g. Madara/MangaThemesia showing a "Press 'Reset' to attempt to show genres" header).
     */
    fun needsLazyReload(filters: FilterList): Boolean {
        return checkLazyReload(filters)
    }

    private fun checkLazyReload(items: List<*>): Boolean {
        for (item in items) {
            when (item) {
                is Filter.Header -> {
                    val lower = item.name.lowercase(Locale.ROOT)
                    if (lazyReloadHeaderHints.any { lower.contains(it) }) {
                        return true
                    }
                }
                is Filter.Group<*> -> {
                    if (isGenreContainerName(item.name) && item.state.isEmpty()) {
                        return true
                    }
                    if (checkLazyReload(item.state)) return true
                }
                else -> {}
            }
        }
        return false
    }

    /**
     * Attempts to locate and activate the matching genre inside [filters].
     * Mutates the matching filter in-place and returns [GenreMatchResult.Matched] on success.
     */
    fun applyGenre(filters: FilterList, genreName: String): GenreMatchResult {
        val rawTarget = genreName.trim()
        val targetNorm = normalizeGenre(rawTarget)
        if (targetNorm.isEmpty()) return GenreMatchResult.NotFound

        val targetCompact = targetNorm.replace(" ", "")
        val targetSingular = singularize(targetNorm)
        val targetCanonical = canonicalGenreKey(targetNorm)

        val candidates = mutableListOf<CandidateFilter>()
        val textCandidates = mutableListOf<TextGenreCandidate>()

        collectCandidates(
            items = filters,
            inGenreContext = false,
            inExcludedContext = false,
            candidates = candidates,
            textCandidates = textCandidates,
        )

        // Prioritized matching tiers: prefer filters inside explicit genre/tag containers first.
        val matchers: List<(CandidateFilter) -> Boolean> = listOf(
            { it.isGenreContext && it.label.equals(rawTarget, ignoreCase = true) },
            { it.label.equals(rawTarget, ignoreCase = true) },
            { it.isGenreContext && it.normalized == targetNorm },
            { it.normalized == targetNorm },
            { it.isGenreContext && (it.compact == targetCompact || it.singular == targetSingular) },
            { it.compact == targetCompact || it.singular == targetSingular },
            { it.isGenreContext && it.canonical == targetCanonical },
            { it.canonical == targetCanonical },
        )

        for (predicate in matchers) {
            val matched = candidates.firstOrNull(predicate)
            if (matched != null) {
                matched.activate()
                return GenreMatchResult.Matched(matched.label)
            }
        }

        // Fallback: if the source exposes a dedicated genre/tag Text input filter, populate it.
        val bestText = textCandidates.minByOrNull { it.priority }
        if (bestText != null) {
            bestText.filter.state = rawTarget
            return GenreMatchResult.Matched(rawTarget)
        }

        return GenreMatchResult.NotFound
    }

    /**
     * Extracts clean, selectable genre names advertised by an extension's [FilterList],
     * used to power live genre suggestions in the Browse search bar.
     */
    fun extractAvailableGenres(filters: FilterList): List<String> {
        val explicitGenres = LinkedHashMap<String, String>()
        val fallbackGroupGenres = LinkedHashMap<String, String>()

        collectAvailableGenres(
            items = filters,
            inGenreContext = false,
            inExcludedContext = false,
            explicitGenres = explicitGenres,
            fallbackGroupGenres = fallbackGroupGenres,
        )

        return if (explicitGenres.isNotEmpty()) {
            explicitGenres.values.toList()
        } else {
            fallbackGroupGenres.values.toList()
        }
    }

    /**
     * Returns up to [limit] extension genres matching [query] (supporting plain text or `genre:` prefix).
     */
    fun suggestGenres(availableGenres: List<String>, query: String?, limit: Int = 8): List<String> {
        if (availableGenres.isEmpty() || query.isNullOrBlank()) return emptyList()
        val effectiveRaw = extractExplicitGenreQuery(query) ?: query.trim()
        val normQuery = normalizeGenre(effectiveRaw)
        if (normQuery.length < 2) return emptyList()

        val canonicalQuery = canonicalGenreKey(normQuery)
        val compactQuery = normQuery.replace(" ", "")

        return availableGenres
            .mapNotNull { genre ->
                val normGenre = normalizeGenre(genre)
                if (normGenre.isEmpty()) return@mapNotNull null
                val compactGenre = normGenre.replace(" ", "")
                val canonicalGenre = canonicalGenreKey(normGenre)

                val score = when {
                    normGenre == normQuery || canonicalGenre == canonicalQuery -> 0
                    normGenre.startsWith(normQuery) || compactGenre.startsWith(compactQuery) -> 1
                    normGenre.split(" ").any { it.startsWith(normQuery) } -> 2
                    normGenre.contains(normQuery) || compactGenre.contains(compactQuery) -> 3
                    canonicalGenre.contains(canonicalQuery) -> 4
                    else -> return@mapNotNull null
                }
                genre to score
            }
            .sortedWith(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first.length }.thenBy { it.first })
            .take(limit)
            .map { it.first }
    }

    private fun collectCandidates(
        items: List<*>,
        inGenreContext: Boolean,
        inExcludedContext: Boolean,
        candidates: MutableList<CandidateFilter>,
        textCandidates: MutableList<TextGenreCandidate>,
    ) {
        for (item in items) {
            if (item !is Filter<*>) continue
            when (item) {
                is Filter.Group<*> -> {
                    val excluded = inExcludedContext || isNonGenreContainerName(item.name)
                    val genreCtx = !excluded && (inGenreContext || isGenreContainerName(item.name))
                    collectCandidates(
                        items = item.state,
                        inGenreContext = genreCtx,
                        inExcludedContext = excluded,
                        candidates = candidates,
                        textCandidates = textCandidates,
                    )
                }
                is Filter.TriState -> {
                    if (inExcludedContext) continue
                    addCandidate(candidates, item.name, inGenreContext) {
                        item.state = Filter.TriState.STATE_INCLUDE
                    }
                }
                is Filter.CheckBox -> {
                    if (inExcludedContext) continue
                    addCandidate(candidates, item.name, inGenreContext) {
                        item.state = true
                    }
                }
                is Filter.Select<*> -> {
                    val excluded = inExcludedContext || isNonGenreContainerName(item.name)
                    if (excluded) continue
                    val genreCtx = inGenreContext || isGenreContainerName(item.name)
                    item.values.forEachIndexed { index, option ->
                        val label = selectOptionLabel(option)
                        if (label.isNotEmpty() && label.lowercase(Locale.ROOT) !in placeholderSelectOptions) {
                            addCandidate(candidates, label, genreCtx) {
                                item.state = index
                            }
                        }
                    }
                }
                is Filter.Text -> {
                    val lower = item.name.lowercase(Locale.ROOT)
                    if (!inExcludedContext && !lower.contains("exclude") && !lower.contains("blacklist")) {
                        when {
                            lower.contains("genre") -> textCandidates.add(TextGenreCandidate(item, 0))
                            lower.contains("tag") -> textCandidates.add(TextGenreCandidate(item, 1))
                            inGenreContext -> textCandidates.add(TextGenreCandidate(item, 2))
                        }
                    }
                }
                else -> {}
            }
        }
    }

    private fun collectAvailableGenres(
        items: List<*>,
        inGenreContext: Boolean,
        inExcludedContext: Boolean,
        explicitGenres: LinkedHashMap<String, String>,
        fallbackGroupGenres: LinkedHashMap<String, String>,
    ) {
        for (item in items) {
            if (item !is Filter<*>) continue
            when (item) {
                is Filter.Group<*> -> {
                    val excluded = inExcludedContext || isNonGenreContainerName(item.name)
                    if (excluded) continue
                    val genreCtx = inGenreContext || isGenreContainerName(item.name)
                    val toggleCount = item.state.count { it is Filter.CheckBox || it is Filter.TriState }
                    if (genreCtx) {
                        collectAvailableGenres(item.state, true, false, explicitGenres, fallbackGroupGenres)
                    } else if (toggleCount >= 4) {
                        // Many extensions name their genre group generically (e.g. "Filter" or localized text).
                        collectAvailableGenres(item.state, false, false, fallbackGroupGenres, fallbackGroupGenres)
                    } else {
                        collectAvailableGenres(item.state, false, false, explicitGenres, fallbackGroupGenres)
                    }
                }
                is Filter.TriState, is Filter.CheckBox -> {
                    if (inExcludedContext) continue
                    val label = item.name.trim()
                    val norm = normalizeGenre(label)
                    if (norm.isNotEmpty()) {
                        if (inGenreContext) {
                            explicitGenres.putIfAbsent(norm, label)
                        } else {
                            fallbackGroupGenres.putIfAbsent(norm, label)
                        }
                    }
                }
                is Filter.Select<*> -> {
                    val excluded = inExcludedContext || isNonGenreContainerName(item.name)
                    if (excluded) continue
                    val genreCtx = inGenreContext || isGenreContainerName(item.name)
                    if (genreCtx) {
                        item.values.forEach { option ->
                            val label = selectOptionLabel(option)
                            val norm = normalizeGenre(label)
                            if (norm.isNotEmpty() && label.lowercase(Locale.ROOT) !in placeholderSelectOptions) {
                                explicitGenres.putIfAbsent(norm, label)
                            }
                        }
                    }
                }
                else -> {}
            }
        }
    }

    private fun addCandidate(
        candidates: MutableList<CandidateFilter>,
        rawLabel: String,
        isGenreContext: Boolean,
        activate: () -> Unit,
    ) {
        val label = rawLabel.trim()
        val norm = normalizeGenre(label)
        if (norm.isEmpty()) return
        candidates.add(
            CandidateFilter(
                label = label,
                normalized = norm,
                compact = norm.replace(" ", ""),
                singular = singularize(norm),
                canonical = canonicalGenreKey(norm),
                isGenreContext = isGenreContext,
                activate = activate,
            ),
        )
    }

    private fun isGenreContainerName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return genreContainerKeywords.any { lower.contains(it) } && !isNonGenreContainerName(name)
    }

    private fun isNonGenreContainerName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return nonGenreContainerKeywords.any { lower.contains(it) }
    }
}
