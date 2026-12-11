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
        val tokens = mutableListOf<String>()
        /** Tokens the "server" accepts; null = any. A send with any other token is a 401. */
        var validTokens: Set<String>? = null
        override fun send(target: SyncTarget, body: SyncBody): SyncOutcome {
            sent += body
            tokens += target.accessToken
            val valid = validTokens
            if (valid != null && target.accessToken !in valid) return SyncOutcome.UNAUTHORIZED
            return if (accept) SyncOutcome.ACCEPTED else SyncOutcome.FAILED
        }
    }

    /** In-memory [SyncAuth] standing in for the secure store + `SessionTokenRefresher`. */
    private class FakeAuth(var stored: String?, var refreshTo: String?) : SyncAuth {
        val refreshCalls = mutableListOf<String>()
        override fun currentToken(serverUrl: String): String? = stored
        override fun refreshAfter401(serverUrl: String, failedAccessToken: String): String? {
            refreshCalls += failedAccessToken
            val fresh = refreshTo ?: return null
            stored = fresh
            return fresh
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
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val transport = OkHttpSyncTransport()
            assertEquals(SyncOutcome.ACCEPTED, transport.send(SyncTarget("s 1", base, "tok"), SyncBody(12.5, 15.0, 3600.0)))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/session/s+1/sync", request.path)
            assertEquals("Bearer tok", request.getHeader("Authorization"))
            val json = JSONObject(request.body.readUtf8())
            assertEquals(12.5, json.getDouble("currentTime"), 0.0)
            assertEquals(15.0, json.getDouble("timeListened"), 0.0)
            assertEquals(3600.0, json.getDouble("duration"), 0.0)
            assertEquals(SyncOutcome.FAILED, transport.send(SyncTarget("s1", base, "tok"), SyncBody(1.0, 1.0, 1.0)))
            assertEquals(SyncOutcome.UNAUTHORIZED, transport.send(SyncTarget("s1", base, "tok"), SyncBody(1.0, 1.0, 1.0)))
        } finally {
            server.shutdown()
        }
        // Unreachable server: FAILED, never throws.
        assertEquals(SyncOutcome.FAILED, OkHttpSyncTransport().send(SyncTarget("s1", "http://127.0.0.1:1", "tok"), SyncBody(1.0, 1.0, 1.0)))
    }

    private fun authSyncer(transport: SyncTransport, auth: SyncAuth, logs: MutableList<String> = mutableListOf()) =
        ProgressSyncer(transport, { it.run() }, { now }, auth = auth, log = { logs += it }).also { it.bind(target) }

    @Test
    fun `a 401 refreshes the token once and retries the same sync with the new one`() {
        val transport = RecordingTransport().apply { validTokens = setOf("fresh") }
        val auth = FakeAuth(stored = "token", refreshTo = "fresh")
        val s = authSyncer(transport, auth)
        play(s, 0, 15)
        assertEquals(listOf("token"), auth.refreshCalls)
        assertEquals(listOf("token", "fresh"), transport.tokens)
        assertEquals(listOf(SyncBody(15.0, 15.0, 3600.0), SyncBody(15.0, 15.0, 3600.0)), transport.sent)
        // Accepted: the listening time was consumed, and later syncs go straight out with "fresh".
        play(s, 15_000, 15)
        assertEquals(SyncBody(30.0, 15.0, 3600.0), transport.sent.last())
        assertEquals("fresh", transport.tokens.last())
        assertEquals(1, auth.refreshCalls.size)
    }

    @Test
    fun `a failed refresh logs once, stops calling the server, and resumes when the stored token changes`() {
        val transport = RecordingTransport().apply { validTokens = setOf("relogin") }
        val auth = FakeAuth(stored = "token", refreshTo = null)
        val logs = mutableListOf<String>()
        val s = authSyncer(transport, auth, logs)
        var position = play(s, 0, 15)
        assertEquals(1, transport.sent.size)
        assertEquals(1, auth.refreshCalls.size)
        assertEquals(1, logs.size)

        // An hour more of the same: no request, no refresh, no log (no retry storm).
        position = play(s, position, 3600)
        s.observe(snap(PlayerStatus.PAUSED, position))
        assertEquals(1, transport.sent.size)
        assertEquals(1, auth.refreshCalls.size)
        assertEquals(1, logs.size)

        // JS signs in again (a new token in the secure store): the accumulated time goes out with it.
        auth.stored = "relogin"
        s.observe(snap(PlayerStatus.PLAYING, position))
        s.flush(position)
        assertEquals(2, transport.sent.size)
        assertEquals("relogin", transport.tokens.last())
        assertEquals(3615.0, transport.sent.last().timeListened, 0.001)
    }

    @Test
    fun `a restored target with no token reads it from the store and does not re-send the known position`() {
        val transport = RecordingTransport()
        val auth = FakeAuth(stored = "stored-token", refreshTo = null)
        val s = ProgressSyncer(transport, { it.run() }, { now }, auth = auth)
        s.bind(SyncTarget("srv-session", "https://books.test", ""), knownPositionMs = 120_000)
        s.flush()
        assertTrue(transport.sent.isEmpty())
        play(s, 120_000, 15)
        assertEquals(listOf(SyncBody(135.0, 15.0, 3600.0)), transport.sent)
        assertEquals(listOf("stored-token"), transport.tokens)
    }
}
