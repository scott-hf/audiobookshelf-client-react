package com.hellofriend.shelfdroid.player

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Holds the decoded cover for the CURRENT url only, so the notification and media session can ask
 * for it on every metadata refresh without re-downloading it. A different url evicts the previous
 * bitmap (a book change must never show the old cover), and a url that failed is remembered and not
 * retried: a missing or unreachable cover degrades to no artwork instead of a fetch loop.
 *
 * Main thread only. [fetch] runs wherever it chooses (the real one hops to `Dispatchers.IO`);
 * [request]'s callback is delivered on the scope's dispatcher, which is the main thread for the
 * service's scope. Takes the fetch as a lambda so the behaviour is unit-testable with a fake.
 */
class CoverArtCache(private val fetch: suspend (String) -> Bitmap?) {
    private var url: String? = null
    private var bitmap: Bitmap? = null
    private var failed = false
    private var loading = false
    private var job: Job? = null

    // Bumped whenever the cached url changes, so a fetch that finishes after a switch (or a
    // clear) can tell it is stale. Comparing urls alone would let A -> B -> A accept the old fetch.
    private var generation = 0

    /** The bitmap loaded for [url], or null when it is not (yet) available. */
    fun cached(url: String): Bitmap? = if (url == this.url) bitmap else null

    /** Starts loading [url] unless it is already loaded, loading, or known to have failed.
     * [onLoaded] runs once, only when a bitmap newly arrives for [url] -- not for a failure, and not
     * when the url was switched away while the fetch was running. */
    fun request(scope: CoroutineScope, url: String, onLoaded: () -> Unit) {
        if (url != this.url) reset(url)
        if (bitmap != null || failed || loading) return

        loading = true
        val requested = generation
        job = scope.launch {
            val loaded = try {
                fetch(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (requested != generation) return@launch
            loading = false
            if (loaded == null) {
                failed = true
                return@launch
            }
            bitmap = loaded
            onLoaded()
        }
    }

    fun clear() = reset(null)

    private fun reset(newUrl: String?) {
        job?.cancel()
        job = null
        generation++
        loading = false
        failed = false
        bitmap = null
        url = newUrl
    }
}
