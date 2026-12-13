package com.hellofriend.shelfdroid.player

/**
 * One audio file of a Cast load (WI-3940 t2500, FND-00467): an absolute, receiver-fetchable
 * [contentUrl], its [durationMs] (0 = unknown) and its whole-book [offsetMs] (the first sample's
 * position in the book). [contentType] is the MIME type the Cast receiver needs to pick a decoder.
 */
data class CastTrack(
    val contentUrl: String,
    val durationMs: Long,
    val offsetMs: Long,
    val contentType: String
)

/**
 * Describes what to load onto a Cast receiver (WI-1496 t900 Task 3; multi-track WI-3940 t2500).
 * NOT the donor app's `CastTimeline` (a full `com.google.android.exoplayer2.Timeline` SPI
 * implementation backing its locally-forked `CastPlayer`) -- [CastPlaybackController]
 * (`CastPlayer.kt`) delegates per-item playback to the OFFICIAL `extension-cast` artifact's own
 * `CastPlayer`, and [CastTimeline] below only translates whole-book time to queue positions.
 *
 * [tracks] is the ordered queue (additive, WI-3940 t2500). Empty means a legacy single-file load
 * of [contentUrl]; see [queueTracks]. [startPositionMs] is WHOLE-BOOK time.
 */
data class CastMediaDescriptor(
    val contentUrl: String,
    val contentType: String,
    val title: String,
    val startPositionMs: Long,
    val tracks: List<CastTrack> = emptyList(),
    val rate: Float = 1f
) {
    /** The queue to load: [tracks] as given, or one open-ended track for a legacy single-url load. */
    fun queueTracks(): List<CastTrack> =
        if (tracks.isNotEmpty()) tracks
        else listOf(CastTrack(contentUrl = contentUrl, durationMs = 0L, offsetMs = 0L, contentType = contentType))
}

/** Where a whole-book position lands in the Cast queue: item [index], [offsetMs] inside it. */
data class CastQueuePosition(val index: Int, val offsetMs: Long)

/** What [CastPlaybackController.loadMedia] hands to the SDK's `setMediaItems`: the queue in play
 * order and the item/offset to start at. */
data class CastQueuePlan(val tracks: List<CastTrack>, val start: CastQueuePosition)

/**
 * Maps between the Cast receiver's per-queue-item positions and the whole-book time the ABS
 * server, the native player ([TrackTimeline]) and the JS side use. Free of `android.*`/ExoPlayer
 * types so it is JVM-unit-testable.
 *
 * Item `i` of the queue starts at `tracks[i].offsetMs`. JS computes those offsets as cumulative
 * known durations (`castHandoff.ts` `buildCastSource`), the same rule [TrackTimeline] and
 * `trackTimeline.ts` use, so the three agree on what "1:02:03 into the book" means.
 *
 * Boundary rule matches [TrackTimeline.locate]: a position exactly on a boundary belongs to the
 * LATER item; a position at or past the end is the last item at its end (unclamped when the last
 * duration is unknown); a 0/1-item queue is pass-through.
 */
class CastTimeline(val tracks: List<CastTrack>) {

    val trackCount: Int get() = tracks.size

    /** Whole-book position of [positionInItemMs] inside queue item [index] (index clamped). */
    fun toGlobal(index: Int, positionInItemMs: Long): Long {
        val position = positionInItemMs.coerceAtLeast(0)
        if (tracks.isEmpty()) return position
        return tracks[index.coerceIn(0, tracks.size - 1)].offsetMs.coerceAtLeast(0) + position
    }

    /** The queue item and offset inside it for whole-book [globalMs]. */
    fun locate(globalMs: Long): CastQueuePosition {
        val global = globalMs.coerceAtLeast(0)
        if (tracks.size <= 1) return CastQueuePosition(0, global)
        for (i in tracks.indices) {
            val track = tracks[i]
            if (track.durationMs > 0 && global < track.offsetMs + track.durationMs) {
                return CastQueuePosition(i, (global - track.offsetMs).coerceAtLeast(0))
            }
        }
        val last = tracks.size - 1
        val lastTrack = tracks[last]
        return if (lastTrack.durationMs > 0) CastQueuePosition(last, lastTrack.durationMs)
        else CastQueuePosition(last, (global - lastTrack.offsetMs).coerceAtLeast(0))
    }

    companion object {
        /** The queue plan for [descriptor]: its tracks in the given (play) order and the item/offset
         * its whole-book `startPositionMs` lands on. */
        fun plan(descriptor: CastMediaDescriptor): CastQueuePlan {
            val tracks = descriptor.queueTracks()
            return CastQueuePlan(tracks, CastTimeline(tracks).locate(descriptor.startPositionMs))
        }

        /**
         * [url] carrying [token] as its `token` query param: a Cast receiver cannot send an
         * `Authorization` header, and ABS accepts `?token=` on its stream/file routes. An existing
         * `token` param is replaced ([AuthTokenDataSource.withTokenParam]); a blank token leaves the
         * url unchanged.
         */
        fun withAccessToken(url: String, token: String): String {
            if (token.isBlank()) return url
            val replaced = AuthTokenDataSource.withTokenParam(url, token)
            if (replaced != url) return replaced
            val fragmentStart = url.indexOf('#').let { if (it < 0) url.length else it }
            val base = url.substring(0, fragmentStart)
            val separator = when {
                !base.contains('?') -> "?"
                base.endsWith("?") || base.endsWith("&") -> ""
                else -> "&"
            }
            return base + separator + "token=" + java.net.URLEncoder.encode(token, "UTF-8") + url.substring(fragmentStart)
        }
    }
}

/**
 * Remembers the last whole-book position the Cast receiver reported, so the `disconnected` event
 * can hand native playback the exact place casting stopped even after the SDK has dropped the
 * remote client (at which point the queue index is no longer trustworthy). Pure; the plugin feeds
 * it from a main-thread tick and item transitions.
 */
class CastPositionTracker(private val timeline: CastTimeline, startGlobalMs: Long) {
    var lastIndex: Int = timeline.locate(startGlobalMs).index
        private set
    var lastGlobalMs: Long = startGlobalMs.coerceAtLeast(0)
        private set

    /** Records a receiver report of [positionInItemMs] inside queue item [index]. A negative index
     * (no current item, e.g. the queue was cleared on disconnect) is ignored. */
    fun record(index: Int, positionInItemMs: Long) {
        if (index < 0 || timeline.trackCount == 0) return
        lastIndex = index.coerceIn(0, timeline.trackCount - 1)
        lastGlobalMs = timeline.toGlobal(lastIndex, positionInItemMs)
    }

    /** Last known whole-book position in seconds, the `disconnected` event payload. */
    fun lastGlobalSeconds(): Double = lastGlobalMs / 1000.0
}
