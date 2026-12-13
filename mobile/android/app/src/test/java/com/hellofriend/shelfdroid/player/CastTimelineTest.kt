package com.hellofriend.shelfdroid.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** WI-3940 t2500 (FND-00467): multi-track Cast queue order, whole-book <-> queue-item mapping and
 * the last-position bookkeeping the `disconnected` event resumes native playback from. */
class CastTimelineTest {
    private fun track(name: String, durationMs: Long, offsetMs: Long, type: String = "audio/mpeg") =
        CastTrack("https://abs.test/api/items/i/file/$name", durationMs, offsetMs, type)

    // Three files of 240 s, 180 s and 330 s: whole-book starts at 0, 240_000 and 420_000.
    private val tracks = listOf(
        track("a", 240_000, 0),
        track("b", 180_000, 240_000, "audio/mp4"),
        track("c", 330_000, 420_000)
    )
    private val timeline = CastTimeline(tracks)

    private fun descriptor(startMs: Long, queue: List<CastTrack> = tracks) =
        CastMediaDescriptor(contentUrl = queue.firstOrNull()?.contentUrl ?: "https://abs.test/one.mp3", contentType = "audio/mpeg", title = "Book", startPositionMs = startMs, tracks = queue)

    @Test
    fun planKeepsTheQueueInTheGivenPlayOrder() {
        val plan = CastTimeline.plan(descriptor(0))
        assertEquals(listOf("a", "b", "c"), plan.tracks.map { it.contentUrl.substringAfterLast('/') })
        assertEquals(listOf("audio/mpeg", "audio/mp4", "audio/mpeg"), plan.tracks.map { it.contentType })
    }

    @Test
    fun planStartsAtTheItemTheWholeBookPositionFallsIn() {
        assertEquals(CastQueuePosition(0, 100_000), CastTimeline.plan(descriptor(100_000)).start)
        assertEquals(CastQueuePosition(1, 60_000), CastTimeline.plan(descriptor(300_000)).start)
        assertEquals(CastQueuePosition(2, 5_000), CastTimeline.plan(descriptor(425_000)).start)
    }

    @Test
    fun boundaryBelongsToTheLaterItem() {
        assertEquals(CastQueuePosition(1, 0), timeline.locate(240_000))
        assertEquals(CastQueuePosition(2, 0), timeline.locate(420_000))
    }

    @Test
    fun pastTheEndClampsToTheLastItemsEnd() {
        assertEquals(CastQueuePosition(2, 330_000), timeline.locate(10_000_000))
        assertEquals(CastQueuePosition(0, 0), timeline.locate(-5))
    }

    @Test
    fun itemPositionsMapBackToWholeBookTime() {
        assertEquals(0L, timeline.toGlobal(0, 0))
        assertEquals(300_000L, timeline.toGlobal(1, 60_000))
        assertEquals(425_000L, timeline.toGlobal(2, 5_000))
        // Out-of-range index clamps.
        assertEquals(420_000L + 1_000, timeline.toGlobal(9, 1_000))
    }

    @Test
    fun locateAndToGlobalRoundTrip() {
        for (global in listOf(0L, 1L, 239_999L, 240_000L, 419_999L, 420_000L, 749_999L)) {
            val at = timeline.locate(global)
            assertEquals(global, timeline.toGlobal(at.index, at.offsetMs))
        }
    }

    @Test
    fun unknownLastDurationIsOpenEnded() {
        val open = CastTimeline(listOf(track("a", 240_000, 0), track("b", 0, 240_000)))
        assertEquals(CastQueuePosition(1, 760_000), open.locate(1_000_000))
    }

    @Test
    fun legacySingleUrlLoadIsOnePassThroughItem() {
        val legacy = CastMediaDescriptor("https://abs.test/one.mp3", "audio/mpeg", "Book", 42_000)
        val plan = CastTimeline.plan(legacy)
        assertEquals(1, plan.tracks.size)
        assertEquals("https://abs.test/one.mp3", plan.tracks[0].contentUrl)
        assertEquals(CastQueuePosition(0, 42_000), plan.start)
    }

    @Test
    fun disconnectReportsTheLastWholeBookPositionTheReceiverReported() {
        val tracker = CastPositionTracker(timeline, startGlobalMs = 300_000)
        assertEquals(1, tracker.lastIndex)
        assertEquals(300_000L, tracker.lastGlobalMs)

        tracker.record(1, 170_000) // late in file b
        tracker.record(2, 12_500) // the queue advanced into file c
        // After the SDK drops the remote client it reports no current item: ignored.
        tracker.record(-1, 0)

        assertEquals(432_500L, tracker.lastGlobalMs)
        assertEquals(432.5, tracker.lastGlobalSeconds(), 0.0)
    }

    @Test
    fun accessTokenIsAddedOrReplacedAsAQueryParam() {
        assertEquals("https://abs.test/f?token=t%2B1", CastTimeline.withAccessToken("https://abs.test/f", "t+1"))
        assertEquals("https://abs.test/f?x=1&token=tok", CastTimeline.withAccessToken("https://abs.test/f?x=1", "tok"))
        assertEquals("https://abs.test/f?token=new&x=1", CastTimeline.withAccessToken("https://abs.test/f?token=old&x=1", "new"))
        assertEquals("https://abs.test/f?token=tok#frag", CastTimeline.withAccessToken("https://abs.test/f#frag", "tok"))
        assertEquals("https://abs.test/f", CastTimeline.withAccessToken("https://abs.test/f", ""))
    }
}
