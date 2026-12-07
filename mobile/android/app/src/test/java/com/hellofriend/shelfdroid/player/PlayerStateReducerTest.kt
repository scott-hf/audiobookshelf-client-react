package com.hellofriend.shelfdroid.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerStateReducerTest {
    @Test
    fun endedStateStopsForegroundAndEmitsFinalPosition() {
        val reducer = PlayerStateReducer()
        val result = reducer.reduce(PlayerEvent.Ended(positionMs = 3_600_000))
        assertEquals(PlayerStatus.ENDED, result.snapshot.status)
        assertTrue(result.stopForeground)
        assertTrue(result.syncFinalProgress)
    }

    @Test
    fun playingStateDoesNotStopForegroundOrSync() {
        val reducer = PlayerStateReducer()
        val result = reducer.reduce(PlayerEvent.Playing(positionMs = 42_000, durationMs = 3_600_000, rate = 1.25f))
        assertEquals(PlayerStatus.PLAYING, result.snapshot.status)
        assertEquals(42_000L, result.snapshot.currentTimeMs)
        assertEquals(1.25f, result.snapshot.rate)
        assertFalse(result.stopForeground)
        assertFalse(result.syncFinalProgress)
    }

    @Test
    fun pausedStateRequestsFinalSyncButNotForegroundStop() {
        val reducer = PlayerStateReducer()
        val result = reducer.reduce(PlayerEvent.Paused(positionMs = 1_000, durationMs = 10_000, rate = 1f))
        assertEquals(PlayerStatus.PAUSED, result.snapshot.status)
        assertFalse(result.stopForeground)
        assertTrue(result.syncFinalProgress)
    }

    @Test
    fun onlyTerminalEventsDropTheForegroundSoBackgroundedPlaybackKeepsIt() {
        // Audio now keeps playing while the app is backgrounded, so the foreground service is what
        // keeps the process alive. Nothing during normal playback may release it -- not buffering
        // (a network stall), not a pause (the user may resume from the notification), not a tick.
        // Only the end of the book or an unrecoverable error does.
        val reducer = PlayerStateReducer()
        val keepsForeground = listOf(
            PlayerEvent.Playing(positionMs = 1_000, durationMs = 10_000, rate = 1f),
            PlayerEvent.Buffering(positionMs = 1_000, durationMs = 10_000, rate = 1f, playWhenReady = true),
            PlayerEvent.Buffering(positionMs = 1_000, durationMs = 10_000, rate = 1f, playWhenReady = false),
            PlayerEvent.Paused(positionMs = 1_000, durationMs = 10_000, rate = 1f)
        )
        keepsForeground.forEach { event -> assertFalse("$event", reducer.reduce(event).stopForeground) }

        assertTrue(reducer.reduce(PlayerEvent.Ended(positionMs = 10_000)).stopForeground)
        assertTrue(reducer.reduce(PlayerEvent.Error("boom")).stopForeground)
    }

    @Test
    fun positionClampsIntoZeroToDurationRange() {
        val reducer = PlayerStateReducer()
        val over = reducer.reduce(PlayerEvent.Playing(positionMs = 999_999, durationMs = 10_000, rate = 1f))
        assertEquals(10_000L, over.snapshot.currentTimeMs)

        val under = reducer.reduce(PlayerEvent.Buffering(positionMs = -5, durationMs = 10_000, rate = 1f))
        assertEquals(0L, under.snapshot.currentTimeMs)
    }

    @Test
    fun errorStateStopsForegroundAndCarriesMessage() {
        val reducer = PlayerStateReducer()
        val result = reducer.reduce(PlayerEvent.Error("device offline"))
        assertEquals(PlayerStatus.ERROR, result.snapshot.status)
        assertTrue(result.stopForeground)
        assertTrue(result.syncFinalProgress)
        assertEquals("device offline", result.snapshot.error)
    }

    @Test
    fun errorKeepsTheLastKnownPosition() {
        val reducer = PlayerStateReducer()
        reducer.reduce(PlayerEvent.Playing(positionMs = 42_000, durationMs = 100_000, rate = 1.5f))
        val snapshot = reducer.reduce(PlayerEvent.Error("HTTP 401")).snapshot
        assertEquals(42_000L, snapshot.currentTimeMs)
        assertEquals(100_000L, snapshot.durationMs)
    }

    @Test
    fun nonErrorStatesCarryNoErrorMessage() {
        val reducer = PlayerStateReducer()
        val result = reducer.reduce(PlayerEvent.Playing(positionMs = 0, durationMs = 1_000, rate = 1f))
        assertNull(result.snapshot.error)
    }

    @Test
    fun bufferingCarriesPlayWhenReadyIntent() {
        val reducer = PlayerStateReducer()
        val willPlay = reducer.reduce(PlayerEvent.Buffering(positionMs = 0, durationMs = 10_000, rate = 1f, playWhenReady = true))
        val paused = reducer.reduce(PlayerEvent.Buffering(positionMs = 0, durationMs = 10_000, rate = 1f, playWhenReady = false))
        assertEquals(PlayerStatus.BUFFERING, willPlay.snapshot.status)
        assertTrue(willPlay.snapshot.playWhenReady)
        assertFalse(paused.snapshot.playWhenReady)
    }

    @Test
    fun playingDefaultsToPlayWhenReadyAndPausedDoesNot() {
        val reducer = PlayerStateReducer()
        assertTrue(reducer.reduce(PlayerEvent.Playing(positionMs = 1, durationMs = 10, rate = 1f)).snapshot.playWhenReady)
        assertFalse(reducer.reduce(PlayerEvent.Paused(positionMs = 1, durationMs = 10, rate = 1f)).snapshot.playWhenReady)
    }
}
