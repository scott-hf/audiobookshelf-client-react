package com.hellofriend.shelfdroid.plugins

/**
 * Decides when the Cast plugin emits `castProgress` (FND-04015): every [intervalMs] of casting,
 * and immediately on a pause/stop ([force]). Driven by the plugin's 1 s position sample tick with
 * the elapsed clock passed in, so it is a pure function of time (JVM-testable).
 */
class CastProgressPacer(private val intervalMs: Long = DEFAULT_INTERVAL_MS) {
    private var lastEmitAtMs: Long? = null

    /** Restarts the cadence at [nowMs] (a new cast load): the first periodic emit is one interval later. */
    fun start(nowMs: Long) {
        lastEmitAtMs = nowMs
    }

    /** True when an event should be emitted now; records the emit. */
    fun shouldEmit(nowMs: Long, force: Boolean = false): Boolean {
        val last = lastEmitAtMs ?: nowMs.also { lastEmitAtMs = it }
        if (!force && nowMs - last < intervalMs) return false
        lastEmitAtMs = nowMs
        return true
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 10_000L
    }
}
