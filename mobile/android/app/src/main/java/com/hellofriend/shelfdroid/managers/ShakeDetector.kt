package com.hellofriend.shelfdroid.managers

import kotlin.math.sqrt

/**
 * Pure shake detection over accelerometer samples (testable on the JVM; the sensor wiring is in
 * [SleepTimerResetWatcher]). A shake is [REQUIRED_SPIKES] samples above [THRESHOLD_G] within
 * [SPIKE_WINDOW_MS], followed by a [DEBOUNCE_MS] cooldown so one shake resets the timer once.
 */
class ShakeDetector(private val clock: Clock = SystemClock()) {
    private var spikes = 0
    private var firstSpikeMs = 0L
    private var lastShakeMs = Long.MIN_VALUE / 2

    /** Feed one accelerometer sample in m/s^2 (gravity included); true when a shake is detected. */
    fun onSample(x: Float, y: Float, z: Float): Boolean {
        val now = clock.nowMs()
        if (now - lastShakeMs < DEBOUNCE_MS) return false
        val g = sqrt(x * x + y * y + z * z) / GRAVITY
        if (g < THRESHOLD_G) return false
        if (spikes == 0 || now - firstSpikeMs > SPIKE_WINDOW_MS) {
            spikes = 1
            firstSpikeMs = now
            return false
        }
        spikes++
        if (spikes < REQUIRED_SPIKES) return false
        spikes = 0
        lastShakeMs = now
        return true
    }

    companion object {
        const val GRAVITY = 9.80665f
        const val THRESHOLD_G = 2.7f
        const val REQUIRED_SPIKES = 2
        const val SPIKE_WINDOW_MS = 600L
        const val DEBOUNCE_MS = 1_500L
    }
}
