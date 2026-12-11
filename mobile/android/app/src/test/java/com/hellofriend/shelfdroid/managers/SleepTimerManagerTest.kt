package com.hellofriend.shelfdroid.managers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeClock(var timeMs: Long = 0) : Clock {
    override fun nowMs(): Long = timeMs
}

class SleepTimerManagerTest {
    @Test
    fun timerPausesAtDeadlineAndCanBeExtended() {
        val clock = FakeClock()
        val manager = SleepTimerManager(clock)

        manager.start(600)
        clock.timeMs += 300_000
        assertFalse(manager.isExpired())

        manager.addSeconds(300)
        clock.timeMs += 599_000
        assertFalse(manager.isExpired())

        clock.timeMs += 1_000
        assertTrue(manager.isExpired())
    }

    @Test
    fun cancelClearsTheDeadline() {
        val clock = FakeClock()
        val manager = SleepTimerManager(clock)
        manager.start(60)
        manager.cancel()
        assertFalse(manager.isRunning)
        assertNull(manager.remainingSeconds())
    }

    @Test
    fun resetRestartsAtTheOriginalLengthNotTheExtendedOne() {
        val clock = FakeClock()
        val manager = SleepTimerManager(clock)
        manager.start(600)
        manager.addSeconds(300)
        clock.timeMs += 500_000
        manager.reset()
        assertEquals(600L, manager.remainingSeconds())
        clock.timeMs += 599_000
        assertFalse(manager.isExpired())
        clock.timeMs += 1_000
        assertTrue(manager.isExpired())
    }

    @Test
    fun resetWithoutARunningTimerDoesNothing() {
        val manager = SleepTimerManager(FakeClock())
        manager.reset()
        assertFalse(manager.isRunning)
    }

    @Test
    fun fadeVolumeIsFullThenRampsLinearlyToZero() {
        assertEquals(1f, SleepTimerManager.fadeVolume(600_000), 0.0001f)
        assertEquals(1f, SleepTimerManager.fadeVolume(30_000), 0.0001f)
        assertEquals(0.5f, SleepTimerManager.fadeVolume(15_000), 0.0001f)
        assertEquals(0.1f, SleepTimerManager.fadeVolume(3_000), 0.0001f)
        assertEquals(0f, SleepTimerManager.fadeVolume(0), 0.0001f)
        assertEquals(0f, SleepTimerManager.fadeVolume(-5), 0.0001f)
    }

    @Test
    fun volumeFactorFollowsTheClockOnlyWhenFadeIsEnabled() {
        val clock = FakeClock()
        val manager = SleepTimerManager(clock)
        assertEquals(1f, manager.volumeFactor(), 0.0001f)

        manager.start(60)
        clock.timeMs += 30_000
        assertEquals(1f, manager.volumeFactor(), 0.0001f)
        clock.timeMs += 15_000
        assertEquals(0.5f, manager.volumeFactor(), 0.0001f)

        manager.reset()
        assertEquals(1f, manager.volumeFactor(), 0.0001f)

        manager.start(60, SleepTimerOptions(fadeOut = false))
        clock.timeMs += 59_000
        assertEquals(1f, manager.volumeFactor(), 0.0001f)
        manager.cancel()
        assertEquals(1f, manager.volumeFactor(), 0.0001f)
    }

    @Test
    fun aFreshManagerIsNotExpiredAndNotRunning() {
        val manager = SleepTimerManager(FakeClock())
        assertFalse(manager.isRunning)
        assertFalse(manager.isExpired())
    }
}
