package com.hellofriend.shelfdroid.player

import android.net.Uri
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.google.android.exoplayer2.upstream.TransferListener

/**
 * Where the playback service's HTTP requests (stream and cover) get their bearer token.
 *
 * Backed by the secure store through `SessionTokenRefresher`, the ONE place a token is refreshed:
 * an ABS access token expires (1 h by default), so a token captured when `load()` ran would make
 * every later track/segment/cover request answer 401. Both calls are blocking and must run off the
 * main thread (ExoPlayer's loader thread, the cover fetch's IO dispatcher).
 */
interface RequestAuth {
    /** The access token to send right now, or null/blank for none. */
    fun currentToken(): String?

    /** A newer token after [failedToken] got a 401, or null when refreshing failed. */
    fun refreshAfter401(failedToken: String): String?
}

/**
 * Wraps an HTTP [DataSource] so each [open] carries the CURRENT token from [auth] (an
 * `Authorization: Bearer` header, plus a rewrite of any `token=` query param already in the url),
 * instead of the one the source was built with.
 *
 * On a 401 it asks [auth] for a refresh with the token that failed and re-opens ONCE with the new
 * one. No refresh (or the same token back) and a second 401 both rethrow the original
 * [HttpDataSource.InvalidResponseCodeException], so ExoPlayer's load-error policy and the
 * service's existing playback-error path see exactly what they saw before.
 *
 * Only http(s) specs are touched; `DefaultDataSource` never routes file/content/asset uris here
 * anyway, and this keeps downloaded playback out of it even if it did.
 */
class AuthTokenDataSource(
    private val upstream: DataSource,
    private val auth: RequestAuth
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val auth: RequestAuth
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = AuthTokenDataSource(upstreamFactory.createDataSource(), auth)
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        if (!isHttp(dataSpec)) return upstream.open(dataSpec)
        val token = auth.currentToken()?.takeIf { it.isNotBlank() }
        try {
            return upstream.open(authorized(dataSpec, token))
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 401 || token == null) throw e
            val fresh = refreshQuietly(token)
            if (fresh.isNullOrBlank() || fresh == token) throw e
            closeQuietly()
            return upstream.open(authorized(dataSpec, fresh))
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    private fun refreshQuietly(token: String): String? = try {
        auth.refreshAfter401(token)
    } catch (e: Exception) {
        null
    }

    private fun closeQuietly() {
        try {
            upstream.close()
        } catch (e: Exception) {
            // The failed open already released what it could; the retry opens afresh.
        }
    }

    companion object {
        private fun isHttp(dataSpec: DataSpec): Boolean {
            val scheme = dataSpec.uri.scheme?.lowercase()
            return scheme == "http" || scheme == "https"
        }

        private fun authorized(dataSpec: DataSpec, token: String?): DataSpec {
            if (token == null) return dataSpec
            val raw = dataSpec.uri.toString()
            val rewritten = withTokenParam(raw, token)
            val spec = if (rewritten == raw) dataSpec else dataSpec.buildUpon().setUri(Uri.parse(rewritten)).build()
            return spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $token"))
        }

        /** Replaces the value of every `token=` query param in [url] with [token] (URL-encoded); a
         * url without one is returned unchanged (no credential is ever ADDED to a url). */
        fun withTokenParam(url: String, token: String): String {
            val queryStart = url.indexOf('?')
            if (queryStart < 0) return url
            val fragmentStart = url.indexOf('#', queryStart).let { if (it < 0) url.length else it }
            val query = url.substring(queryStart + 1, fragmentStart)
            var changed = false
            val parts = query.split('&').map { part ->
                if (part == "token" || part.startsWith("token=")) {
                    changed = true
                    "token=" + java.net.URLEncoder.encode(token, "UTF-8")
                } else {
                    part
                }
            }
            if (!changed) return url
            return url.substring(0, queryStart + 1) + parts.joinToString("&") + url.substring(fragmentStart)
        }
    }
}

/**
 * Runs [fetch] with the current token, and once more with a refreshed one when it fails with an
 * auth failure ([isUnauthorized]). Best effort for covers: any failure ends in null, never a throw.
 */
fun <T : Any> fetchWithTokenRetry(
    auth: RequestAuth,
    isUnauthorized: (Throwable) -> Boolean,
    fetch: (token: String?) -> T?
): T? {
    val token = auth.currentToken()?.takeIf { it.isNotBlank() }
    return try {
        fetch(token)
    } catch (e: Exception) {
        if (token == null || !isUnauthorized(e)) return null
        val fresh = try {
            auth.refreshAfter401(token)
        } catch (r: Exception) {
            null
        }
        if (fresh.isNullOrBlank() || fresh == token) return null
        try {
            fetch(fresh)
        } catch (retry: Exception) {
            null
        }
    }
}
