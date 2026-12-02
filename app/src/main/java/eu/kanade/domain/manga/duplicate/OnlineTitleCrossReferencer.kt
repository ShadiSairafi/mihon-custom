package eu.kanade.domain.manga.duplicate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resolves official, native, romaji, and fan-scanlation alternate titles for a manga/manhwa
 * using public, login-free AniList GraphQL and MangaDex REST APIs, backed by an in-memory
 * and disk-persisted cache.
 */
@Inject
@SingleIn(AppScope::class)
class OnlineTitleCrossReferencer(
    private val context: Context,
    private val networkHelper: NetworkHelper,
    private val json: Json,
) {

    @Serializable
    data class CachedAliasEntry(
        val canonicalKey: String?,
        val normalizedAliases: List<String>,
        val fetchedAtEpochMs: Long,
    )

    private val shortTimeoutClient by lazy {
        networkHelper.client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val memoryCache = ConcurrentHashMap<String, CachedAliasEntry>()
    private val cacheFile by lazy { File(context.cacheDir, CACHE_FILE_NAME) }

    @Volatile
    private var diskLoaded = false

    private val diskLock = Any()

    /**
     * Returns all verified normalized alternate titles (plus an optional canonical AniList/MangaDex key)
     * for [rawTitle]. Returns an empty list on network errors or when no confident match exists.
     */
    suspend fun resolveAliases(rawTitle: String): CachedAliasEntry = withContext(Dispatchers.IO) {
        val normQuery = TitleNormalizer.normalizeTitle(rawTitle)
        if (normQuery.length < 3) {
            return@withContext CachedAliasEntry(null, emptyList(), System.currentTimeMillis())
        }

        ensureDiskCacheLoaded()

        val now = System.currentTimeMillis()
        memoryCache[normQuery]?.let { cached ->
            if (now - cached.fetchedAtEpochMs < CACHE_TTL_MS) {
                return@withContext cached
            }
        }

        // Try AniList first (rich English + Romaji + Native + Synonyms), then MangaDex fallback
        // (especially strong for newly translated Korean/Chinese manhwa/manhua scanlations).
        val anilistResult = runCatching { queryAniList(rawTitle, normQuery) }
            .onFailure { logcat(LogPriority.DEBUG, it) { "AniList alt-title lookup failed for $rawTitle" } }
            .getOrNull()

        val mangadexResult = if (anilistResult == null || anilistResult.normalizedAliases.size <= 2) {
            runCatching { queryMangaDex(rawTitle, normQuery) }
                .onFailure { logcat(LogPriority.DEBUG, it) { "MangaDex alt-title lookup failed for $rawTitle" } }
                .getOrNull()
        } else {
            null
        }

        val mergedAliases = LinkedHashSet<String>()
        anilistResult?.normalizedAliases?.let { mergedAliases.addAll(it) }
        mangadexResult?.normalizedAliases?.let { mergedAliases.addAll(it) }
        mergedAliases.remove(normQuery)

        val canonicalKey = anilistResult?.canonicalKey ?: mangadexResult?.canonicalKey

        val entry = CachedAliasEntry(
            canonicalKey = canonicalKey,
            normalizedAliases = mergedAliases.toList(),
            fetchedAtEpochMs = now,
        )

        memoryCache[normQuery] = entry
        persistCacheAsync()
        entry
    }

    private suspend fun queryAniList(rawTitle: String, normQuery: String): CachedAliasEntry? {
        val payload = buildJsonObject {
            put(
                "query",
                "query(\$search: String) { Page(perPage: 5) { media(search: \$search, type: MANGA) { id title { romaji english native } synonyms } } }",
            )
            put(
                "variables",
                buildJsonObject {
                    put("search", rawTitle.trim())
                },
            )
        }.toString()

        val request = POST(
            url = ANILIST_URL,
            body = payload.toRequestBody(JSON_MEDIA_TYPE),
        )
        val response = shortTimeoutClient.newCall(request).await()
        val body = response.use {
            if (!it.isSuccessful) return null
            it.body.string()
        }

        val root = json.parseToJsonElement(body).jsonObject
        val mediaList = root["data"]?.jsonObject
            ?.get("Page")?.jsonObject
            ?.get("media")?.jsonArray
            ?: return null

        val queryTokens = TitleNormalizer.significantTokens(normQuery)
        var bestScore = 0.0
        var bestEntry: CachedAliasEntry? = null

        for (element in mediaList) {
            val media = element.jsonObject
            val id = media["id"]?.jsonPrimitive?.contentOrNull ?: continue
            val titlesObj = media["title"]?.jsonObject

            val rawTitles = buildList {
                titlesObj?.get("romaji")?.jsonPrimitive?.contentOrNull?.let(::add)
                titlesObj?.get("english")?.jsonPrimitive?.contentOrNull?.let(::add)
                titlesObj?.get("native")?.jsonPrimitive?.contentOrNull?.let(::add)
                media["synonyms"]?.jsonArray?.forEach { syn ->
                    syn.jsonPrimitive.contentOrNull?.let(::add)
                }
            }

            val normalizedSet = rawTitles
                .map { TitleNormalizer.normalizeTitle(it) }
                .filter { it.length >= 2 }
                .distinct()

            val matchScore = bestMatchAgainstCandidates(normQuery, queryTokens, normalizedSet)
            if (matchScore >= MIN_ONLINE_MATCH_THRESHOLD && matchScore > bestScore) {
                bestScore = matchScore
                bestEntry = CachedAliasEntry(
                    canonicalKey = "al:$id",
                    normalizedAliases = normalizedSet,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                )
            }
        }

        return bestEntry
    }

    private suspend fun queryMangaDex(rawTitle: String, normQuery: String): CachedAliasEntry? {
        val url = MANGADEX_URL.toHttpUrl().newBuilder()
            .addQueryParameter("title", rawTitle.trim())
            .addQueryParameter("limit", "5")
            .build()
            .toString()

        val response = shortTimeoutClient.newCall(GET(url)).await()
        val body = response.use {
            if (!it.isSuccessful) return null
            it.body.string()
        }

        val root = json.parseToJsonElement(body).jsonObject
        val dataList = root["data"]?.jsonArray ?: return null

        val queryTokens = TitleNormalizer.significantTokens(normQuery)
        var bestScore = 0.0
        var bestEntry: CachedAliasEntry? = null

        for (element in dataList) {
            val mangaObj = element.jsonObject
            val id = mangaObj["id"]?.jsonPrimitive?.contentOrNull ?: continue
            val attrs = mangaObj["attributes"]?.jsonObject ?: continue

            val rawTitles = buildList {
                attrs["title"]?.jsonObject?.values?.forEach { value ->
                    value.jsonPrimitive.contentOrNull?.let(::add)
                }
                attrs["altTitles"]?.jsonArray?.forEach { altObj ->
                    altObj.jsonObject.values.forEach { value ->
                        value.jsonPrimitive.contentOrNull?.let(::add)
                    }
                }
            }

            val normalizedSet = rawTitles
                .map { TitleNormalizer.normalizeTitle(it) }
                .filter { it.length >= 2 }
                .distinct()

            val matchScore = bestMatchAgainstCandidates(normQuery, queryTokens, normalizedSet)
            if (matchScore >= MIN_ONLINE_MATCH_THRESHOLD && matchScore > bestScore) {
                bestScore = matchScore
                bestEntry = CachedAliasEntry(
                    canonicalKey = "md:$id",
                    normalizedAliases = normalizedSet,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                )
            }
        }

        return bestEntry
    }

    private fun bestMatchAgainstCandidates(
        normQuery: String,
        queryTokens: Set<String>,
        candidates: List<String>,
    ): Double {
        val queryCompact = TitleNormalizer.compactKey(normQuery)
        var best = 0.0
        for (cand in candidates) {
            if (cand == normQuery || TitleNormalizer.compactKey(cand) == queryCompact) {
                return 1.0
            }
            val score = TitleNormalizer.computeFuzzyTitleScore(
                normA = normQuery,
                tokensA = queryTokens,
                normB = cand,
                tokensB = TitleNormalizer.significantTokens(cand),
            )
            if (score > best) best = score
        }
        return best
    }

    private fun ensureDiskCacheLoaded() {
        if (diskLoaded) return
        synchronized(diskLock) {
            if (diskLoaded) return
            try {
                if (cacheFile.exists()) {
                    val decoded = json.decodeFromString<Map<String, CachedAliasEntry>>(cacheFile.readText())
                    val now = System.currentTimeMillis()
                    decoded.forEach { (k, v) ->
                        if (now - v.fetchedAtEpochMs < CACHE_TTL_MS) {
                            memoryCache[k] = v
                        }
                    }
                }
            } catch (_: Throwable) {
                // Ignore corrupted cache; will rebuild naturally.
            }
            diskLoaded = true
        }
    }

    private fun persistCacheAsync() {
        synchronized(diskLock) {
            try {
                val snapshot = memoryCache.entries
                    .sortedByDescending { it.value.fetchedAtEpochMs }
                    .take(MAX_CACHE_ENTRIES)
                    .associate { it.key to it.value }
                val tmpFile = File(cacheFile.parentFile, "$CACHE_FILE_NAME.tmp")
                tmpFile.writeText(json.encodeToString(snapshot))
                if (!tmpFile.renameTo(cacheFile)) {
                    cacheFile.writeText(json.encodeToString(snapshot))
                    tmpFile.delete()
                }
            } catch (_: Throwable) {
                // Non-critical cache write
            }
        }
    }

    companion object {
        private const val ANILIST_URL = "https://graphql.anilist.co"
        private const val MANGADEX_URL = "https://api.mangadex.org/manga"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val CACHE_FILE_NAME = "duplicate_alt_titles_cache.json"
        private const val MAX_CACHE_ENTRIES = 600
        private const val MIN_ONLINE_MATCH_THRESHOLD = 0.84
        private val CACHE_TTL_MS = TimeUnit.DAYS.toMillis(30)
    }
}
