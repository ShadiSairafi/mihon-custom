package eu.kanade.tachiyomi.data.track.kitsu

import eu.kanade.tachiyomi.data.track.kitsu.dto.KitsuOAuth
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import tachiyomi.core.common.util.system.logcat
import java.io.IOException

class KitsuInterceptor(
    private val kitsu: Kitsu,
    private val json: Json,
) : Interceptor {

    /**
     * OAuth object used for authenticated requests.
     */
    @Volatile
    private var oauth: KitsuOAuth? = kitsu.restoreToken()

    override fun intercept(chain: Interceptor.Chain): Response {
        if (kitsu.getIfAuthExpired()) {
            throw KitsuTokenExpired()
        }

        val originalRequest = chain.request()

        var currAuth = oauth ?: kitsu.restoreToken()?.also { oauth = it } ?: throw KitsuNotAuthenticated()

        // Proactively refresh access token if expired, once across concurrent requests.
        if (currAuth.isExpired()) {
            currAuth = refreshToken(failedAuth = currAuth, force = false)
        }

        val authRequest = buildAuthorizedRequest(originalRequest, currAuth.accessToken)
        val response = chain.proceed(authRequest)

        if (!isUnauthorizedResponse(response)) {
            return response
        }

        // Token was rejected server-side (401 or GraphQL NotAuthorized); try refreshing once.
        logcat(LogPriority.WARN) { "Kitsu: Request rejected (${response.code}), attempting token refresh" }
        val refreshedAuth = try {
            refreshToken(failedAuth = currAuth, force = true)
        } catch (e: Throwable) {
            response.close()
            throw e
        }

        response.close()
        val retryRequest = buildAuthorizedRequest(originalRequest, refreshedAuth.accessToken)
        val retryResponse = chain.proceed(retryRequest)

        if (isUnauthorizedResponse(retryResponse)) {
            retryResponse.close()
            kitsu.setAuthExpired()
            throw KitsuTokenExpired()
        }

        return retryResponse
    }

    private fun buildAuthorizedRequest(originalRequest: Request, accessToken: String): Request {
        // Keep Apollo's Content-Type/Accept (application/json) and NetworkHelper's User-Agent intact
        // so Cloudflare cookies and GraphQL content negotiation stay consistent with OAuth requests.
        return originalRequest.newBuilder()
            .header("Authorization", "Bearer $accessToken")
            .build()
    }

    private fun refreshToken(failedAuth: KitsuOAuth, force: Boolean): KitsuOAuth = synchronized(this) {
        if (kitsu.getIfAuthExpired()) {
            throw KitsuTokenExpired()
        }

        val latest = oauth ?: kitsu.restoreToken()?.also { oauth = it } ?: throw KitsuNotAuthenticated()
        if (!force && !latest.isExpired()) {
            return@synchronized latest
        }
        if (force && latest.accessToken != failedAuth.accessToken) {
            return@synchronized latest
        }

        val refreshToken = latest.refreshToken?.takeIf { it.isNotBlank() } ?: run {
            kitsu.setAuthExpired()
            throw KitsuTokenExpired()
        }

        // Use kitsu.client (outer OkHttpClient without KitsuInterceptor) so User-Agent and
        // Cloudflare handling apply cleanly without recursing into this interceptor.
        val response = try {
            kitsu.client.newCall(KitsuApi.refreshTokenRequest(refreshToken)).execute()
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Kitsu: Failed to execute token refresh request" }
            throw KitsuTokenRefreshFailed()
        }

        if (response.code == 400 || response.code == 401) {
            val errorBody = runCatching { response.body.string() }.getOrNull()
            logcat(LogPriority.ERROR) { "Kitsu: Refresh token rejected (${response.code}): $errorBody" }
            response.close()
            kitsu.setAuthExpired()
            throw KitsuTokenExpired()
        }

        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            logcat(LogPriority.ERROR) { "Kitsu: Token refresh failed with HTTP $code" }
            throw KitsuTokenRefreshFailed()
        }

        return try {
            with(json) { response.parseAs<KitsuOAuth>() }.also {
                kitsu.clearAuthExpired()
                newAuth(it)
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Kitsu: Failed to parse refreshed OAuth token" }
            throw KitsuTokenRefreshFailed()
        }
    }

    private fun isUnauthorizedResponse(response: Response): Boolean {
        if (response.code == 401) return true
        // Kitsu's GraphQL API also signals invalid/revoked bearer tokens via HTTP 500 with
        // "NotAuthorized" on mutations, or HTTP 200 with a GraphQL errors array on queries.
        if (response.code == 500) {
            val preview = runCatching { response.peekBody(PEEK_LIMIT_BYTES).string() }.getOrNull() ?: return false
            return preview.contains("NotAuthorized", ignoreCase = true) ||
                preview.contains("NotAuthenticated", ignoreCase = true)
        }
        if (response.code == 200) {
            val preview = runCatching { response.peekBody(PEEK_LIMIT_BYTES).string() }.getOrNull() ?: return false
            // Require a GraphQL "errors" key so manga synopses containing "not authorized" never false-trigger.
            if (preview.contains("\"errors\"")) {
                return preview.contains("You must be authorized", ignoreCase = true) ||
                    preview.contains("NotAuthorized", ignoreCase = true) ||
                    preview.contains("NotAuthenticated", ignoreCase = true) ||
                    preview.contains("Invalid token", ignoreCase = true)
            }
        }
        return false
    }

    fun newAuth(oauth: KitsuOAuth?) {
        this.oauth = oauth
        kitsu.saveToken(oauth)
    }

    companion object {
        private const val PEEK_LIMIT_BYTES = 4096L
    }
}

class KitsuNotAuthenticated : IOException("Kitsu: Not authenticated. Please log in via Settings → Tracking.")
class KitsuTokenRefreshFailed : IOException("Kitsu: Failed to refresh session token. Please try again.")
class KitsuTokenExpired : IOException("Kitsu: Session expired (401). Please log out and log back in via Settings → Tracking.")
