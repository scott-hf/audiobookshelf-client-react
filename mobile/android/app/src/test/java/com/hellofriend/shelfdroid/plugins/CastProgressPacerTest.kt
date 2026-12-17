package com.hellofriend.shelfdroid.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FND-04015: the Cast plugin emits `castProgress` every 10 s while casting and at once on pause/stop. */
class CastProgressPacerTest {
    @Test
    fun emitsEveryTenSecondsOfCasting() {
        val pacer = CastProgressPacer()
        pacer.start(1_000)
        val emittedAt = (2_000L..32_000L step 1_000L).filter { pacer.shouldEmit(it) }
        assertEquals(listOf(11_000L, 21_000L, 31_000L), emittedAt)
    }

    @Test
    fun pauseOrStopEmitsImmediatelyAndRestartsTheCadence() {
        val pacer = CastProgressPacer()
        pacer.start(0)
        assertFalse(pacer.shouldEmit(3_000))
        assertTrue(pacer.shouldEmit(3_500, force = true))
        assertFalse(pacer.shouldEmit(12_000))
        assertTrue(pacer.shouldEmit(13_500))
    }

    @Test
    fun aNewLoadRestartsTheCadence() {
        val pacer = CastProgressPacer()
        pacer.start(0)
        pacer.start(50_000)
        assertFalse(pacer.shouldEmit(55_000))
        assertTrue(pacer.shouldEmit(60_000))
    }
}
