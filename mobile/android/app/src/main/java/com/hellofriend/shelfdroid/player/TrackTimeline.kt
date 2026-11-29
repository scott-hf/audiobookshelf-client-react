package com.hellofriend.shelfdroid.player

/**
 * Maps between ExoPlayer's per-window (per-audio-file) positions and the whole-book time the
 * Audiobookshelf server and the JS side use. [PlayerNotificationService.load] builds one window
 * per [com.hellofriend.shelfdroid.data.AudioTrack] (sorted by `index`), so index `i` here is
 * window `i` there. Free of `android.*`/ExoPlayer types so it is JVM-unit-testable.
 *
 * Unknown durations: a track whose duration is 0 (older offline download manifests) contributes
 * zero length. [withFallbacks] fills such tracks from ExoPlayer's own window duration once it is
 * known. A zero-length track in the middle is skipped by [locate] (a seek never lands in it); a
 * zero-length LAST track is treated as open-ended (see [locate]).
 *
 * A timeline of 0 or 1 tracks is pure pass-through, so single-file books behave exactly as they
 * did before this class existed.
 */
class TrackTimeline(durationsMs: List<Long>) {
    private val durations: List<Long> = durationsMs.map { it.coerceAtLeast(0) }

    /** Whole-book offset of each track's first sample. */
    private val starts: List<Long> = run {
        var sum = 0L
        durations.map { duration -> sum.also { sum += duration } }
    }

    val trackCount: Int get() = durations.size

    /** Whole-book offset of track [index]'s first sample (0 for an empty timeline; clamped). */
    fun startMs(index: Int): Long = if (starts.isEmpty()) 0L else starts[index.coerceIn(0, starts.size - 1)]

    /** Known duration of track [index], 0 when unknown or out of range. */
    fun durationMs(index: Int): Long = durations.getOrElse(index) { 0L }

    /** Sum of the known track durations (unknown tracks add nothing). */
    val totalDurationMs: Long = durations.sum()

    /** True when at least one track has no known duration, so [totalDurationMs] may be too short. */
    val hasUnknownDuration: Boolean = durations.any { it <= 0 }

    /** Whole-book position of [positionInWindowMs] inside window [windowIndex]. An out-of-range
     * index is clamped to the nearest window; an empty timeline returns the position unchanged. */
    fun toGlobal(windowIndex: Int, positionInWindowMs: Long): Long {
        val position = positionInWindowMs.coerceAtLeast(0)
        if (durations.isEmpty()) return position
        return starts[windowIndex.coerceIn(0, durations.size - 1)] + position
    }

    /** The window index and offset inside it for a whole-book position, clamped to
     * `[0, totalDurationMs]`. A position exactly on a boundary belongs to the LATER track; a
     * position at or past the end is the last track at its end. A single-track (or empty)
     * timeline is `(0, globalMs)` with no upper clamp, leaving that to ExoPlayer as before. If the
     * last track's duration is unknown, positions past the known tracks map into it unclamped. */
    fun locate(globalMs: Long): Pair<Int, Long> {
        val global = globalMs.coerceAtLeast(0)
        if (durations.size <= 1) return Pair(0, global)
        for (i in durations.indices) {
            if (global < starts[i] + durations[i]) return Pair(i, global - starts[i])
        }
        val last = durations.size - 1
        return if (durations[last] > 0) Pair(last, durations[last]) else Pair(last, global - starts[last])
    }

    /** A copy where every unknown (0) duration is replaced by `fallbackMs(index)` when that is
     * positive. Known durations are never overridden. */
    fun withFallbacks(fallbackMs: (Int) -> Long): TrackTimeline {
        if (!hasUnknownDuration) return this
        return TrackTimeline(durations.mapIndexed { i, duration -> if (duration > 0) duration else fallbackMs(i).coerceAtLeast(0) })
    }

    companion object {
        /** From session `AudioTrack.duration` values (seconds), already in window order. */
        fun fromSessionSeconds(durationsSec: List<Double>): TrackTimeline =
            TrackTimeline(durationsSec.map { if (it.isFinite() && it > 0) Math.round(it * 1000) else 0L })
    }
}
