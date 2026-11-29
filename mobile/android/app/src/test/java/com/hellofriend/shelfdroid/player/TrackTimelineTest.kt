package com.hellofriend.shelfdroid.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackTimelineTest {
    // Three files of 10 s, 20 s and 30 s: starts at 0, 10_000 and 30_000, total 60_000.
    private val three = TrackTimeline(listOf(10_000L, 20_000L, 30_000L))

    @Test
    fun totalDurationIsTheSumOfTheTracks() {
        assertEquals(60_000L, three.totalDurationMs)
        assertEquals(3, three.trackCount)
        assertFalse(three.hasUnknownDuration)
    }

    @Test
    fun singleTrackIsPassThrough() {
        val single = TrackTimeline(listOf(3_600_000L))
        assertEquals(3_600_000L, single.totalDurationMs)
        assertEquals(1_234L, single.toGlobal(0, 1_234L))
        assertEquals(Pair(0, 1_234L), single.locate(1_234L))
        // No upper clamp on a single track: ExoPlayer clamps the seek itself, exactly as before.
        assertEquals(Pair(0, 9_999_999L), single.locate(9_999_999L))
        assertEquals(Pair(0, 0L), single.locate(-5L))
    }

    @Test
    fun toGlobalOnTheThirdOfThreeFilesAddsTheEarlierTracks() {
        assertEquals(30_000L + 7_500L, three.toGlobal(2, 7_500L))
        assertEquals(10_000L + 500L, three.toGlobal(1, 500L))
        assertEquals(250L, three.toGlobal(0, 250L))
    }

    @Test
    fun locateInTheMiddleOfATrack() {
        assertEquals(Pair(1, 5_000L), three.locate(15_000L))
        assertEquals(Pair(2, 12_000L), three.locate(42_000L))
        assertEquals(Pair(0, 9_999L), three.locate(9_999L))
    }

    @Test
    fun locateExactlyOnABoundaryBelongsToTheLaterTrack() {
        assertEquals(Pair(1, 0L), three.locate(10_000L))
        assertEquals(Pair(2, 0L), three.locate(30_000L))
    }

    @Test
    fun locateBeforeZeroClampsToTheStart() {
        assertEquals(Pair(0, 0L), three.locate(-1L))
        assertEquals(Pair(0, 0L), three.locate(Long.MIN_VALUE))
    }

    @Test
    fun locatePastTheEndIsTheLastTrackAtItsEnd() {
        assertEquals(Pair(2, 30_000L), three.locate(60_000L))
        assertEquals(Pair(2, 30_000L), three.locate(999_999L))
    }

    @Test
    fun locateAndToGlobalRoundTrip() {
        for (global in listOf(0L, 1L, 9_999L, 10_000L, 29_999L, 30_000L, 59_999L)) {
            val (window, offset) = three.locate(global)
            assertEquals(global, three.toGlobal(window, offset))
        }
    }

    @Test
    fun zeroDurationTrackInTheMiddleIsSkippedAndDoesNotShiftLaterTracks() {
        val timeline = TrackTimeline(listOf(10_000L, 0L, 30_000L))
        assertTrue(timeline.hasUnknownDuration)
        assertEquals(40_000L, timeline.totalDurationMs)
        assertEquals(10_000L + 5_000L, timeline.toGlobal(2, 5_000L))
        // The boundary at 10_000 belongs to the later track; the empty one in between is skipped.
        assertEquals(Pair(2, 0L), timeline.locate(10_000L))
        assertEquals(Pair(2, 5_000L), timeline.locate(15_000L))
    }

    @Test
    fun zeroDurationLastTrackIsOpenEnded() {
        val timeline = TrackTimeline(listOf(10_000L, 0L))
        assertEquals(Pair(0, 4_000L), timeline.locate(4_000L))
        assertEquals(Pair(1, 0L), timeline.locate(10_000L))
        assertEquals(Pair(1, 7_000L), timeline.locate(17_000L))
    }

    @Test
    fun fallbackDurationsFillInUnknownTracks() {
        val timeline = TrackTimeline(listOf(10_000L, 0L, 30_000L)).withFallbacks { if (it == 1) 20_000L else 0L }
        assertFalse(timeline.hasUnknownDuration)
        assertEquals(60_000L, timeline.totalDurationMs)
        assertEquals(Pair(1, 5_000L), timeline.locate(15_000L))
        assertEquals(30_000L + 1L, timeline.toGlobal(2, 1L))
    }

    @Test
    fun fallbackNeverOverridesAKnownDuration() {
        val timeline = TrackTimeline(listOf(10_000L, 20_000L)).withFallbacks { 99_000L }
        assertEquals(30_000L, timeline.totalDurationMs)
    }

    @Test
    fun fromSessionSecondsConvertsToMilliseconds() {
        val timeline = TrackTimeline.fromSessionSeconds(listOf(1.5, 2.0, 0.0))
        assertEquals(3_500L, timeline.totalDurationMs)
        assertTrue(timeline.hasUnknownDuration)
        assertEquals(1_500L + 250L, timeline.toGlobal(1, 250L))
    }

    @Test
    fun emptyTimelineIsPassThrough() {
        val empty = TrackTimeline(emptyList())
        assertEquals(0L, empty.totalDurationMs)
        assertEquals(800L, empty.toGlobal(0, 800L))
        assertEquals(Pair(0, 800L), empty.locate(800L))
    }

    @Test
    fun startAndDurationAccessorsExposeTheFileLayout() {
        assertEquals(0L, three.startMs(0))
        assertEquals(10_000L, three.startMs(1))
        assertEquals(30_000L, three.startMs(2))
        assertEquals(20_000L, three.durationMs(1))
        assertEquals(0L, three.durationMs(9))
        assertEquals(30_000L, three.startMs(9)) // clamped to the last file
        assertEquals(0L, TrackTimeline(emptyList()).startMs(0))
    }

    @Test
    fun aChapterStartInWholeBookTimeLandsInTheRightFileAtTheRightOffset() {
        // Chapter starts as the server gives them (seconds), seeked the way the plugin does.
        val timeline = TrackTimeline.fromSessionSeconds(listOf(600.0, 1_200.5, 900.25))
        assertEquals(Pair(0, 0L), timeline.locate((0.0 * 1000).toLong()))
        assertEquals(Pair(0, 599_999L), timeline.locate((599.999 * 1000).toLong()))
        assertEquals(Pair(1, 0L), timeline.locate((600.0 * 1000).toLong()))
        assertEquals(Pair(1, 300_000L), timeline.locate((900.0 * 1000).toLong()))
        assertEquals(Pair(2, 0L), timeline.locate((1_800.5 * 1000).toLong()))
        assertEquals(Pair(2, 899_000L), timeline.locate((2_699.5 * 1000).toLong()))
    }

    @Test
    fun reportedPositionAndAcceptedSeekAreInverses() {
        val timeline = TrackTimeline.fromSessionSeconds(listOf(600.0, 1_200.5, 900.25))
        for (global in listOf(0L, 599_999L, 600_000L, 1_800_499L, 1_800_500L, 2_700_749L)) {
            val (window, offset) = timeline.locate(global)
            assertEquals(global, timeline.toGlobal(window, offset))
        }
    }

    @Test
    fun anUnknownLastTrackAcceptsPositionsPastTheKnownTracksUnclamped() {
        val timeline = TrackTimeline(listOf(10_000L, 20_000L, 0L))
        assertEquals(Pair(2, 0L), timeline.locate(30_000L))
        assertEquals(Pair(2, 5_000_000L), timeline.locate(5_030_000L))
    }

    @Test
    fun anUnknownFirstTrackIsSkippedByASeekToItsStart() {
        val timeline = TrackTimeline(listOf(0L, 20_000L))
        assertEquals(Pair(1, 0L), timeline.locate(0L))
        assertEquals(Pair(1, 5_000L), timeline.locate(5_000L))
    }

    @Test
    fun pastTheEndOfAFullyKnownBookIsTheLastTrackAtItsEnd() {
        val timeline = TrackTimeline(listOf(10_000L, 20_000L))
        assertEquals(Pair(1, 20_000L), timeline.locate(30_000L))
        assertEquals(Pair(1, 20_000L), timeline.locate(Long.MAX_VALUE))
    }

    @Test
    fun toGlobalToleratesAnOutOfRangeWindowIndex() {
        assertEquals(30_000L + 100L, three.toGlobal(7, 100L))
        assertEquals(100L, three.toGlobal(-1, 100L))
    }
}
