package com.hellofriend.shelfdroid

import com.hellofriend.shelfdroid.player.SyncAuth
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** The session blob JS writes through [SecureSessionPlugin] (`StoredSession` in auth/vault.ts). */
data class StoredTokens(val serverUrl: String, val accessToken: String, val refreshToken: String)

/** What one `POST /auth/refresh` answered. [status] is -1 when no HTTP answer arrived. */
data class RefreshResponse(val status: Int, val accessToken: String? = null, val refreshToken: String? = null)

fun interface RefreshTransport {
    /** Never throws. */
    fun refresh(serverUrl: String, refreshToken: String): RefreshResponse
}

/** `POST <server>/auth/refresh` with the `x-refresh-token` header -- the exact request
 * `SessionStore.refresh` (src/auth/session.ts) sends; the reply carries `user.accessToken` and,
 * on servers that rotate, `user.refreshToken`. */
class OkHttpRefreshTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
) : RefreshTransport {
    override fun refresh(serverUrl: String, refreshToken: String): RefreshResponse = try {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/auth/refresh")
            .header("x-refresh-token", refreshToken)
            .post("".toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use RefreshResponse(response.code)
            val user = JSONObject(response.body?.string() ?: "").optJSONObject("user")
            RefreshResponse(
                response.code,
                user?.optString("accessToken")?.takeIf { it.isNotBlank() },
                user?.optString("refreshToken")?.takeIf { it.isNotBlank() }
            )
        }
    } catch (e: Exception) {
        RefreshResponse(-1)
    }
}

sealed interface RefreshOutcome {
    /** [tokens] are current and already written to the secure store. */
    data class Refreshed(val tokens: StoredTokens) : RefreshOutcome

    /** The server refused the refresh token (401/403/404): only a new login helps. */
    data class Rejected(val status: Int) : RefreshOutcome

    /** Offline, server down, 5xx, malformed reply: says nothing about the session's validity. */
    data object Unavailable : RefreshOutcome

    /** Nothing in the secure store (logged out), or it belongs to a different server. */
    data object NoSession : RefreshOutcome
}

/**
 * The ONE place an ABS access token is refreshed on Android.
 *
 * Single-owner scheme: refresh tokens may rotate, so two refreshes racing with the same refresh
 * token can leave one side holding a token the server already invalidated (and JS signs out on a
 * rejected refresh). So every refresh -- the playback service's [com.hellofriend.shelfdroid.player.ProgressSyncer]
 * after a 401 while the WebView is frozen, AND the JS `SessionStore.refresh` (via
 * `SecureSession.refresh`) -- runs here, serialized on the process-wide [LOCK], against the tokens
 * in the secure store, which is the single source of truth. A caller passes the access token that
 * just got the 401; when the store already holds a different one, someone else refreshed in the
 * meantime and that result is returned WITHOUT a network call. A refresh token is therefore spent
 * at most once, whoever notices the expiry first. JS only falls back to refreshing by itself when
 * there is no native side (web preview) or the store is empty ([RefreshOutcome.NoSession]).
 *
 * Never logs a token.
 */
class SessionTokenRefresher(
    private val store: SecureStore,
    private val transport: RefreshTransport = OkHttpRefreshTransport()
) : SyncAuth {

    fun current(): StoredTokens? = parse(store.read())

    /** Refreshes the stored session for [serverUrl] (null: whatever server is stored) after
     * [failedAccessToken] was answered 401. Blocking: call off the main thread. */
    fun refresh(serverUrl: String?, failedAccessToken: String?): RefreshOutcome = synchronized(LOCK) {
        val raw = store.read()
        val stored = parse(raw) ?: return RefreshOutcome.NoSession
        if (serverUrl != null && !sameServer(serverUrl, stored.serverUrl)) return RefreshOutcome.NoSession
        if (failedAccessToken != null && stored.accessToken != failedAccessToken) {
            return RefreshOutcome.Refreshed(stored) // another caller already refreshed
        }
        val response = transport.refresh(stored.serverUrl, stored.refreshToken)
        // JS writes/clears the store without [LOCK] (login, logout): if it did so during the
        // request, that newer state wins and must not be overwritten with a resurrected session.
        if (store.read() != raw) return RefreshOutcome.NoSession
        when {
            response.status in 200..299 && response.accessToken != null -> {
                val fresh = stored.copy(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken ?: stored.refreshToken
                )
                // Durable: a rotated refresh token lost to process death would sign the user out.
                store.writeDurably(encode(raw!!, fresh))
                RefreshOutcome.Refreshed(fresh)
            }
            response.status == 401 || response.status == 403 || response.status == 404 -> RefreshOutcome.Rejected(response.status)
            else -> RefreshOutcome.Unavailable
        }
    }

    override fun currentToken(serverUrl: String): String? =
        current()?.takeIf { sameServer(serverUrl, it.serverUrl) }?.accessToken

    override fun refreshAfter401(serverUrl: String, failedAccessToken: String): String? =
        (refresh(serverUrl, failedAccessToken) as? RefreshOutcome.Refreshed)?.tokens?.accessToken

    companion object {
        /** Process-wide: the plugin and the playback service each build their own refresher. */
        private val LOCK = Any()

        private fun sameServer(a: String, b: String) = a.trimEnd('/') == b.trimEnd('/')

        fun parse(raw: String?): StoredTokens? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(raw)
                val serverUrl = obj.optString("serverUrl")
                val accessToken = obj.optString("accessToken")
                val refreshToken = obj.optString("refreshToken")
                if (serverUrl.isBlank() || accessToken.isBlank() || refreshToken.isBlank()) null
                else StoredTokens(serverUrl, accessToken, refreshToken)
            } catch (e: Exception) {
                null
            }
        }

        /** Rewrites the two tokens in the stored blob, keeping any other field JS put there. */
        private fun encode(raw: String, tokens: StoredTokens): String =
            JSONObject(raw)
                .put("accessToken", tokens.accessToken)
                .put("refreshToken", tokens.refreshToken)
                .toString()
    }
}
