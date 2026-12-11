package com.hellofriend.shelfdroid.player

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.bumptech.glide.Glide
import com.bumptech.glide.load.HttpException
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "CoverImageLoader"

/** Longest side, in pixels, a cover is decoded to for the notification and media session. A
 * full-size cover bitmap handed across Binder (notification large icon, session metadata) can
 * exceed the transaction limit and drop the whole update; this is plenty for the lock screen. */
const val COVER_MAX_DIMENSION_PX = 512

/** Loads [uri] as a bitmap via Glide, returning null on failure so callers can fall back to a
 * static icon. Adapted from the donor app's `CoverImageLoader.kt`. Unauthenticated and not
 * downsampled: the notification path uses [loadCoverBitmap]. */
suspend fun resolveUriAsBitmap(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
    try {
        Glide.with(context).asBitmap().load(uri).submit().get()
    } catch (e: Exception) {
        Log.e(TAG, "Failed to load cover bitmap for uri: $uri", e)
        null
    }
}

/** Loads the cover at the absolute [url] for the notification and media session, downsampled to
 * [COVER_MAX_DIMENSION_PX]. `http(s)` covers are fetched with the CURRENT bearer token from
 * [auth] (ABS cover endpoints need it), refreshed and retried once on a 401, like the audio data
 * source ([AuthTokenDataSource]); `file://`/`content://` (offline downloads) are read directly.
 * Returns null on ANY failure -- a missing cover must never break playback. */
suspend fun loadCoverBitmap(context: Context, url: String, auth: RequestAuth): Bitmap? = withContext(Dispatchers.IO) {
    val glide = { model: Any ->
        Glide.with(context.applicationContext)
            .asBitmap()
            .load(model)
            .override(COVER_MAX_DIMENSION_PX, COVER_MAX_DIMENSION_PX)
            .submit()
            .get()
    }
    if (url.startsWith("http://") || url.startsWith("https://")) {
        fetchWithTokenRetry(auth, ::isHttp401) { token ->
            try {
                glide(
                    if (token == null) GlideUrl(url)
                    else GlideUrl(url, LazyHeaders.Builder().addHeader("Authorization", "Bearer $token").build())
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load cover bitmap: ${e.message}")
                throw e
            }
        }
    } else {
        try {
            glide(Uri.parse(url))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load cover bitmap: ${e.message}")
            null
        }
    }
}

/** Whether [t] (Glide wraps load failures in ExecutionException -> GlideException, whose root
 * causes carry the fetcher's [HttpException]) is an HTTP 401. */
fun isHttp401(t: Throwable): Boolean {
    val seen = HashSet<Throwable>()
    val queue = ArrayDeque<Throwable>().apply { add(t) }
    while (queue.isNotEmpty()) {
        val next = queue.removeFirst()
        if (!seen.add(next)) continue
        if (next is HttpException && next.statusCode == 401) return true
        if (next is GlideException) queue.addAll(next.rootCauses)
        next.cause?.let { queue.add(it) }
    }
    return false
}
