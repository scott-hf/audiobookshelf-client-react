package com.hellofriend.shelfdroid.player

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Native ABS progress sync ([ProgressSyncer]) on the JVM: a fake clock, a direct executor and a
 * recording transport. The OkHttp transport is checked against a MockWebServer. */
class ProgressSyncerTest {
    private val target = SyncTarget("srv-session", "https://books.test", "token")
    private var now = 0L

    private class RecordingTransport(var accept: Boolean = true) : SyncTransport {
        val sent = mutableListOf<SyncBody>()
        override fun send(target: SyncTarget, body: SyncBody): Boolean {
            sent += body
            return accept
        }
    }

    private fun syncer(transport: SyncTransport) = ProgressSyncer(transport, { it.run() }, { now }).also { it.bind(target) }

    private fun snap(status: PlayerStatus, positionMs: Long) = PlayerSnapshot(status, positionMs, 3_600_000, 1f)

    /** Plays from [fromMs] for [seconds], ticking every 500 ms like the service's ticker. */
    private fun play(syncer: ProgressSyncer, fromMs: Long, seconds: Int): Long {
        var position = fromMs
        syncer.observe(snap(PlayerStatus.PLAYING, position))
        repeat(seconds * 2) {
            now += 500
            position += 500
            syncer.observe(snap(PlayerStatus.PLAYING, position))
        }
        return position
    }

    @Test
    fun `syncs every 15 s while playing with the wall-clock time listened`() {
        val transport = RecordingTransport()
        val s = syncer(transport)
        play(s, 60_000, 31)
        assertEquals(2, transport.sent.size)
        assertEquals(SyncBody(75.0, 15.0, 3600.0), transport.sent[0])
        assertEquals(SyncBody(90.0, 15.0, 3600.0), transport.sent[1])
    }

    @Test
    fun `a pause (user or sleep timer) syncs at once, a repeated paused snapshot does not`() {
        val transport = RecordingTransport()
        val s = syncer(transport)
        val position = play(s, 0, 5)
        s.observe(snap(PlayerStatus.PAUSED, position))
        s.observe(snap(PlayerStatus.PAUSED, position))
        assertEquals(listOf(SyncBody(5.0, 5.0, 3600.0)), transport.sent)
    }

    @Test
    fun `ended and error sync immediately, error keeps the last live position`() {
        val transport = RecordingTransport()
        val s = syncer(transport)
        val position = play(s, 0, 4)
        s.observe(PlayerSnapshot(PlayerStatus.ERROR, position, 3_600_000, 1f, "boom"))
        assertEquals(SyncBody(4.0, 4.0, 3600.0), transport.sent.last())

        val endedTransport = RecordingTransport()
        val ended = syncer(endedTransport)
        val endPos = play(ended, 3_590_000, 10)
        ended.observe(snap(PlayerStatus.ENDED, endPos))
        assertEquals(listOf(SyncBody(3600.0, 10.0, 3600.0)), endedTransport.sent)
    }

    @Test
    fun `a failed sync is silent and its listening time rides along with the next one`() {
        val transport = RecordingTransport(accept = false)
        val s = syncer(transport)
        var position = play(s, 0, 15) // first attempt fails
        transport.accept = true
        position = play(s, position, 15)
        assertEquals(SyncBody(15.0, 15.0, 3600.0), transport.sent[0])
        assertEquals(SyncBody(30.0, 30.0, 3600.0), transport.sent[1])
    }

    @Test
    fun `a seek is not listening time`() {
        val transport = RecordingTransport()
        val s = syncer(transport)
        var position = play(s, 0, 2)
        // Jump forward 10 minutes, then back 30 s, within single ticks.
        now += 500; position += 600_000; s.observe(snap(PlayerStatus.PLAYING, position))
        now += 500; position -= 30_000; s.observe(snap(PlayerStatus.PLAYING, position))
        s.observe(snap(PlayerStatus.PAUSED, position))
        assertEquals(1, transport.sent.size)
        assertEquals(2.5, transport.sent[0].timeListened, 0.001)
        assertEquals(position / 1000.0, transport.sent[0].currentTime, 0.001)
    }

    @Test
    fun `unbound is inert and rebinding resets the counters`() {
        val transport = RecordingTransport()
        val s = ProgressSyncer(transport, { it.run() }, { now })
        play(s, 0, 20)
        s.flush()
        assertTrue(transport.sent.isEmpty())

        s.bind(target)
        val position = play(s, 0, 3)
        s.bind(null)
        s.observe(snap(PlayerStatus.PAUSED, position))
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `flushBlocking reports whether the final sync was accepted`() {
        val transport = RecordingTransport()
        val s = syncer(transport)
        val position = play(s, 0, 3)
        assertTrue(s.flushBlocking(position + 200, 1_000))
        assertEquals(SyncBody(3.2, 3.0, 3600.0), transport.sent.last())
        // Nothing new to report.
        assertFalse(s.flushBlocking(position + 200, 1_000))
    }

    @Test
    fun `OkHttp transport posts the JSON body with the bearer token`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(404))
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val transport = OkHttpSyncTransport()
            assertTrue(transport.send(SyncTarget("s 1", base, "tok"), SyncBody(12.5, 15.0, 3600.0)))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/session/s+1/sync", request.path)
            assertEquals("Bearer tok", request.getHeader("Authorization"))
            val json = JSONObject(request.body.readUtf8())
            assertEquals(12.5, json.getDouble("currentTime"), 0.0)
            assertEquals(15.0, json.getDouble("timeListened"), 0.0)
            assertEquals(3600.0, json.getDouble("duration"), 0.0)
            assertFalse(transport.send(SyncTarget("s1", base, "tok"), SyncBody(1.0, 1.0, 1.0)))
        } finally {
            server.shutdown()
        }
        // Unreachable server: false, never throws.
        assertFalse(OkHttpSyncTransport().send(SyncTarget("s1", "http://127.0.0.1:1", "tok"), SyncBody(1.0, 1.0, 1.0)))
    }
}
