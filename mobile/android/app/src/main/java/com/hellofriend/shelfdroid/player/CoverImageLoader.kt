package com.hellofriend.shelfdroid.player

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.bumptech.glide.Glide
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
 * [COVER_MAX_DIMENSION_PX]. `http(s)` covers are fetched with the same bearer token the audio
 * data source uses (ABS cover endpoints need it); `file://`/`content://` (offline downloads) are
 * read directly. Returns null on ANY failure -- a missing cover must never break playback. */
suspend fun loadCoverBitmap(context: Context, url: String, accessToken: String): Bitmap? = withContext(Dispatchers.IO) {
    try {
        val model: Any = if (url.startsWith("http://") || url.startsWith("https://")) {
            if (accessToken.isBlank()) GlideUrl(url)
            else GlideUrl(url, LazyHeaders.Builder().addHeader("Authorization", "Bearer $accessToken").build())
        } else {
            Uri.parse(url)
        }
        Glide.with(context.applicationContext)
            .asBitmap()
            .load(model)
            .override(COVER_MAX_DIMENSION_PX, COVER_MAX_DIMENSION_PX)
            .submit()
            .get()
    } catch (e: Exception) {
        Log.w(TAG, "Failed to load cover bitmap: ${e.message}")
        null
    }
}
