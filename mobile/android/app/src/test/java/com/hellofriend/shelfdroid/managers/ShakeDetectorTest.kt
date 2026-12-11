package com.hellofriend.shelfdroid.managers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShakeDetectorTest {
    private class FakeClock(var timeMs: Long = 10_000) : Clock {
        override fun nowMs(): Long = timeMs
    }

    private val hard = 4f * ShakeDetector.GRAVITY // 4 g

    @Test
    fun restingAndGentleMotionNeverShake() {
        val detector = ShakeDetector(FakeClock())
        repeat(20) { assertFalse(detector.onSample(0f, 0f, ShakeDetector.GRAVITY)) }
        assertFalse(detector.onSample(1.5f * ShakeDetector.GRAVITY, 0f, 0f))
    }

    @Test
    fun aSingleSpikeIsNotAShake() {
        val clock = FakeClock()
        val detector = ShakeDetector(clock)
        assertFalse(detector.onSample(hard, 0f, 0f))
        clock.timeMs += 2_000
        assertFalse(detector.onSample(hard, 0f, 0f)) // first spike of a new window
    }

    @Test
    fun twoSpikesInsideTheWindowShakeOnceThenDebounce() {
        val clock = FakeClock()
        val detector = ShakeDetector(clock)
        assertFalse(detector.onSample(hard, 0f, 0f))
        clock.timeMs += 200
        assertTrue(detector.onSample(0f, hard, 0f))

        clock.timeMs += 300
        assertFalse(detector.onSample(hard, 0f, 0f)) // inside debounce
        clock.timeMs += 100
        assertFalse(detector.onSample(hard, 0f, 0f))

        clock.timeMs += ShakeDetector.DEBOUNCE_MS
        assertFalse(detector.onSample(hard, 0f, 0f))
        clock.timeMs += 100
        assertTrue(detector.onSample(hard, 0f, 0f))
    }
}
