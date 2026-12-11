package com.hellofriend.shelfdroid.managers

/** Clock seam for deterministic JVM unit testing (mirrors PlayerStateReducer's separation of a
 * pure/testable core from its Android-facing shell). */
interface Clock {
    fun nowMs(): Long
}

class SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

/** Which of the old official app's sleep-timer behaviours are enabled (all on by default, matching
 * the JS settings defaults). */
data class SleepTimerOptions(
    val shakeReset: Boolean = true,
    val activityReset: Boolean = true,
    val fadeOut: Boolean = true
)

/**
 * Adapted from the donor app's `SleepTimerManager`: tracks a deadline and supports extending the
 * remaining time ([addSeconds]) and restarting at the original length ([reset], driven by shake /
 * phone activity -- see [SleepTimerResetWatcher]). The volume fade-out over the last
 * [FADE_OUT_MS] is pure math in [fadeVolume] / [volumeFactor];
 * [com.hellofriend.shelfdroid.player.PlayerNotificationService] polls [isExpired], applies the
 * volume and pauses playback when it flips true.
 */
class SleepTimerManager(private val clock: Clock = SystemClock()) {
    private var deadlineMs: Long? = null
    private var lengthMs: Long = 0

    var options: SleepTimerOptions = SleepTimerOptions()
        private set

    val isRunning: Boolean
        get() = deadlineMs != null

    fun start(seconds: Long, options: SleepTimerOptions = SleepTimerOptions()) {
        this.options = options
        lengthMs = seconds * 1000
        deadlineMs = clock.nowMs() + lengthMs
    }

    /** Extends the current deadline (or starts one from now if none is running). */
    fun addSeconds(seconds: Long) {
        val base = deadlineMs ?: clock.nowMs()
        deadlineMs = base + seconds * 1000
    }

    /** Restarts the running timer at its original length; a no-op when no timer runs. */
    fun reset() {
        if (deadlineMs == null) return
        deadlineMs = clock.nowMs() + lengthMs
    }

    fun cancel() {
        deadlineMs = null
    }

    fun remainingSeconds(): Long? {
        val deadline = deadlineMs ?: return null
        return maxOf(0, (deadline - clock.nowMs()) / 1000)
    }

    fun remainingMs(): Long? {
        val deadline = deadlineMs ?: return null
        return maxOf(0, deadline - clock.nowMs())
    }

    fun isExpired(): Boolean {
        val deadline = deadlineMs ?: return false
        return clock.nowMs() >= deadline
    }

    /** Player volume (0..1) for right now: 1 unless the timer runs with fade-out enabled and is in
     * its last [FADE_OUT_MS]. */
    fun volumeFactor(): Float {
        val remaining = remainingMs() ?: return 1f
        return if (options.fadeOut) fadeVolume(remaining) else 1f
    }

    companion object {
        /** Length of the linear volume ramp before the deadline. */
        const val FADE_OUT_MS = 30_000L

        /** Linear ramp: 1 until [fadeMs] remain, then down to 0 at the deadline. */
        fun fadeVolume(remainingMs: Long, fadeMs: Long = FADE_OUT_MS): Float {
            if (fadeMs <= 0 || remainingMs >= fadeMs) return 1f
            return (maxOf(0L, remainingMs).toFloat() / fadeMs).coerceIn(0f, 1f)
        }
    }
}
