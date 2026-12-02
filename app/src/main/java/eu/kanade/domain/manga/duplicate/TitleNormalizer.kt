package eu.kanade.domain.manga.duplicate

import com.aallam.similarity.NormalizedLevenshtein
import java.text.Normalizer
import java.util.Locale

/**
 * Normalizes manga/manhwa/manhua titles, extracts embedded alternate titles from descriptions,
 * and computes token, edit-distance, and synopsis-shingle similarity scores.
 */
object TitleNormalizer {

    private val normalizedLevenshtein = NormalizedLevenshtein()

    private val diacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val bracketedNoiseRegex = Regex(
        """[\[(][^)\]]*(official|manhwa|manhua|manga|webtoon|colored|full\s*color|uncensored|censored|novel|raw|scan|scans|tapas|tappytoon|webtoons|asura|reaper|flame|season\s*\d+|s\d+|part\s*\d+|20\d{2}|19\d{2}|remake|reupload|digital|hd|hq|eng|en)[^)\]]*[\])]""",
        RegexOption.IGNORE_CASE,
    )
    private val genericTrailingBracketRegex = Regex("""\s*[\[(][^)\]]{1,24}[\])]\s*$""")
    private val seasonSuffixRegex = Regex("""\s*(?:[-:]\s*)?(?:season\s*\d+|part\s*\d+|s\d+)$""", RegexOption.IGNORE_CASE)
    private val nonWordCharsRegex = Regex("""[^\p{L}\p{N}]+""")
    private val multiSpaceRegex = Regex("""\s+""")

    private val altTitleLineRegex = Regex(
        """^\s*(?:alternative(?:\s+titles?|\s+names?)?|alt\.?\s*(?:titles?|names?)?|also\s+known\s+as|a\.?k\.?a\.?|synonyms?|other\s+(?:titles?|names?)|associated\s+names?|original\s+title|native\s+title|korean\s+title|japanese\s+title|chinese\s+title|romaji)\s*[:：\-–—]\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val altTitleSplitRegex = Regex("""\s*(?:/|;|\||•|、|\n)\s*""")

    private val descriptionBoilerplateRegex = Regex(
        """(?im)^\s*(?:alternative|alt\.?\s*name|also\s+known\s+as|synonyms?|associated\s+names?|other\s+names?|original\s+title|synopsis|summary|description|source|note|read\s+.+\s+online)\s*[:：\-].*$""",
    )

    private val stopWords = setOf(
        "the", "a", "an", "of", "in", "on", "at", "to", "for", "and", "or", "with", "by", "from",
        "is", "are", "was", "be", "my", "i", "no", "wa", "ga", "wo", "ni", "de",
    )

    /**
     * Produces a canonical lowercase alphanumeric representation of a manga title,
     * preserving non-Latin scripts (Hangul, Kanji/Kana, Hanzi, Cyrillic) while stripping
     * edition tags, punctuation, apostrophes, and diacritics.
     */
    fun normalizeTitle(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""

        // Remove known noise brackets first (e.g. "[Official]", "(Colored)", "(Manhwa)")
        text = bracketedNoiseRegex.replace(text, " ")
        // Strip a single trailing bracketed qualifier only if a substantial title remains
        val withoutTrailing = genericTrailingBracketRegex.replace(text, "").trim()
        if (withoutTrailing.length >= 4) {
            text = withoutTrailing
        }
        val withoutSeason = seasonSuffixRegex.replace(text, "").trim()
        if (withoutSeason.length >= 4) {
            text = withoutSeason
        }

        text = text
            .replace('&', ' ')
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace("'", "")

        text = Normalizer.normalize(text, Normalizer.Form.NFKD)
        text = diacriticsRegex.replace(text, "")
        text = text.lowercase(Locale.ROOT)
        text = nonWordCharsRegex.replace(text, " ")
        return multiSpaceRegex.replace(text, " ").trim()
    }

    /**
     * Space-removed normalized key so "Nano Machine" matches "Nanomachine".
     */
    fun compactKey(normalizedTitle: String): String {
        return normalizedTitle.replace(" ", "")
    }

    /**
     * Extracts alternate titles/synonyms embedded inside a manga description.
     */
    fun extractAltTitlesFromDescription(description: String?): List<String> {
        if (description.isNullOrBlank()) return emptyList()
        val results = LinkedHashSet<String>()
        val lines = description.lines()

        for (i in lines.indices) {
            val line = lines[i].trim()
            val match = altTitleLineRegex.matchEntire(line)
            if (match != null) {
                val payload = match.groupValues[1].trim()
                if (payload.isNotEmpty()) {
                    splitAltTitlePayload(payload, results)
                } else if (i + 1 < lines.size) {
                    // Some sites put the heading on one line and the names on the next line.
                    val nextLine = lines[i + 1].trim()
                    if (nextLine.isNotEmpty() && nextLine.length <= 250) {
                        splitAltTitlePayload(nextLine, results)
                    }
                }
            }
        }
        return results.toList()
    }

    private fun splitAltTitlePayload(payload: String, out: MutableSet<String>) {
        // First split on unambiguous title delimiters
        val chunks = altTitleSplitRegex.split(payload)
        for (chunk in chunks) {
            val trimmed = chunk.trim().trim('"', '\'', ',', '.', '-')
            if (trimmed.length in 2..120) {
                // If a chunk contains multiple comma-separated short titles without sentence structure, split them too
                val commaParts = trimmed.split(",")
                if (commaParts.size in 2..8 && commaParts.all { it.trim().length in 2..60 && !it.contains(". ") }) {
                    commaParts.forEach { part ->
                        val cleaned = part.trim().trim('"', '\'')
                        if (cleaned.length >= 2) out.add(cleaned)
                    }
                } else {
                    out.add(trimmed)
                }
            }
        }
    }

    /**
     * Extracts significant words for inverted-index lookup and token-overlap verification.
     */
    fun significantTokens(normalizedTitle: String): Set<String> {
        if (normalizedTitle.isBlank()) return emptySet()
        val allTokens = normalizedTitle.split(" ").filter { it.length >= 2 }
        if (allTokens.isEmpty()) return emptySet()
        val filtered = allTokens.filter { it !in stopWords }
        return (if (filtered.isNotEmpty()) filtered else allTokens).toSet()
    }

    /**
     * Normalizes an author/artist field into lowercase token sets for cross-source comparison.
     */
    fun normalizeAuthors(author: String?, artist: String?): Set<String> {
        val raw = listOfNotNull(author, artist)
            .flatMap { it.split(",", "/", ";", "&", "+") }
            .map { normalizeTitle(it) }
            .filter { it.length >= 2 && it != "unknown" && it != "n a" && it != "na" }
        return raw.toSet()
    }

    /**
     * Computes 3-word hashed shingles from a manga's synopsis/description for fast Jaccard comparison.
     */
    fun descriptionShingles(description: String?): Set<Int> {
        if (description.isNullOrBlank()) return emptySet()
        val cleaned = descriptionBoilerplateRegex.replace(description, " ")
        val normalized = Normalizer.normalize(cleaned, Normalizer.Form.NFKD)
            .let { diacriticsRegex.replace(it, "") }
            .lowercase(Locale.ROOT)
            .let { nonWordCharsRegex.replace(it, " ") }
            .trim()

        val words = normalized.split(" ").filter { it.length >= 2 }
        if (words.size < 12) return emptySet()

        val shingles = HashSet<Int>(words.size)
        for (i in 0..(words.size - 3)) {
            val h = 31 * (31 * words[i].hashCode() + words[i + 1].hashCode()) + words[i + 2].hashCode()
            shingles.add(h)
        }
        return shingles
    }

    /**
     * Returns pair of (jaccardSimilarity, sharedShingleCount).
     */
    fun synopsisSimilarity(a: Set<Int>, b: Set<Int>): Pair<Double, Int> {
        if (a.isEmpty() || b.isEmpty()) return 0.0 to 0
        val (smaller, larger) = if (a.size <= b.size) a to b else b to a
        var shared = 0
        for (shingle in smaller) {
            if (shingle in larger) shared++
        }
        if (shared == 0) return 0.0 to 0
        val union = a.size + b.size - shared
        return (shared.toDouble() / union.toDouble()) to shared
    }

    /**
     * Normalized Levenshtein similarity in [0.0, 1.0].
     */
    fun levenshteinSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        return normalizedLevenshtein.similarity(a, b)
    }

    /**
     * Token overlap ratio (shared / min(sizeA, sizeB)) to detect when one title is an
     * abbreviated/extended variant of another while guarding against short generic overlaps.
     */
    fun tokenDiceSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val shared = a.count { it in b }
        if (shared == 0) return 0.0
        return (2.0 * shared) / (a.size + b.size)
    }

    /**
     * Checks whether two normalized titles are a strong fuzzy match without matching unrelated
     * series that only share a template prefix (e.g. "Return of the X" vs "Return of the Y").
     */
    fun computeFuzzyTitleScore(
        normA: String,
        tokensA: Set<String>,
        normB: String,
        tokensB: Set<String>,
    ): Double {
        if (normA.length < 4 || normB.length < 4) return 0.0
        val lev = levenshteinSimilarity(normA, normB)
        val dice = tokenDiceSimilarity(tokensA, tokensB)

        // Strong edit-distance match AND strong token agreement
        if (lev >= 0.84 && dice >= 0.60) {
            return (lev * 0.6 + dice * 0.4)
        }

        // Prefix/containment match for titles where one site adds a subtitle or possessive
        // e.g. "Omniscient Reader" vs "Omniscient Reader's Viewpoint"
        val (shorter, longer) = if (normA.length <= normB.length) normA to normB else normB to normA
        val shorterTokens = if (normA.length <= normB.length) tokensA else tokensB
        val longerTokens = if (normA.length <= normB.length) tokensB else tokensA
        val allTokensMatched = shorterTokens.all { tok ->
            tok in longerTokens ||
                "${tok}s" in longerTokens ||
                (tok.length > 3 && tok.endsWith("s") && tok.dropLast(1) in longerTokens)
        }
        if (
            shorter.length >= 10 &&
            shorterTokens.size >= 2 &&
            longer.startsWith(shorter) &&
            allTokensMatched &&
            shorter.length.toDouble() / longer.length.toDouble() >= 0.55
        ) {
            return 0.85
        }

        return 0.0
    }
}
