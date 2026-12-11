package com.hellofriend.shelfdroid

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTokenRefresherTest {
    private class MemoryStore(var value: String?) : SecureStore {
        var durableWrites = 0
        override fun read(): String? = value
        override fun write(value: String) {
            this.value = value
        }
        override fun writeDurably(value: String) {
            durableWrites++
            this.value = value
        }
        override fun clear() {
            value = null
        }
    }

    private class FakeTransport(var response: RefreshResponse) : RefreshTransport {
        val calls = mutableListOf<Pair<String, String>>()
        var beforeReturn: () -> Unit = {}
        override fun refresh(serverUrl: String, refreshToken: String): RefreshResponse {
            calls += serverUrl to refreshToken
            beforeReturn()
            return response
        }
    }

    private fun blob(access: String = "a1", refresh: String = "r1", server: String = "https://books.test") =
        JSONObject().put("serverUrl", server).put("accessToken", access).put("refreshToken", refresh).toString()

    @Test
    fun `refreshes with the stored refresh token and writes the rotated pair durably`() {
        val store = MemoryStore(blob())
        val transport = FakeTransport(RefreshResponse(200, "a2", "r2"))
        val outcome = SessionTokenRefresher(store, transport).refresh("https://books.test/", "a1")
        assertEquals(RefreshOutcome.Refreshed(StoredTokens("https://books.test", "a2", "r2")), outcome)
        assertEquals(listOf("https://books.test" to "r1"), transport.calls)
        assertEquals(StoredTokens("https://books.test", "a2", "r2"), SessionTokenRefresher.parse(store.value))
        assertEquals(1, store.durableWrites)
    }

    @Test
    fun `keeps the old refresh token when the server does not rotate it`() {
        val store = MemoryStore(blob())
        SessionTokenRefresher(store, FakeTransport(RefreshResponse(200, "a2", null))).refresh(null, "a1")
        assertEquals(StoredTokens("https://books.test", "a2", "r1"), SessionTokenRefresher.parse(store.value))
    }

    @Test
    fun `a caller holding a stale token gets the stored one without a second network refresh`() {
        val store = MemoryStore(blob(access = "a2", refresh = "r2"))
        val transport = FakeTransport(RefreshResponse(200, "a3", "r3"))
        val outcome = SessionTokenRefresher(store, transport).refresh("https://books.test", "a1")
        assertEquals(RefreshOutcome.Refreshed(StoredTokens("https://books.test", "a2", "r2")), outcome)
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun `rejection, transport failure, empty store and another server change nothing`() {
        val store = MemoryStore(blob())
        assertEquals(RefreshOutcome.Rejected(401), SessionTokenRefresher(store, FakeTransport(RefreshResponse(401))).refresh(null, "a1"))
        assertEquals(RefreshOutcome.Unavailable, SessionTokenRefresher(store, FakeTransport(RefreshResponse(-1))).refresh(null, "a1"))
        assertEquals(RefreshOutcome.Unavailable, SessionTokenRefresher(store, FakeTransport(RefreshResponse(502))).refresh(null, "a1"))
        assertEquals(RefreshOutcome.NoSession, SessionTokenRefresher(store, FakeTransport(RefreshResponse(200, "x"))).refresh("https://other.test", "a1"))
        assertEquals(blob(), store.value)
        assertEquals(RefreshOutcome.NoSession, SessionTokenRefresher(MemoryStore(null), FakeTransport(RefreshResponse(200, "x"))).refresh(null, "a1"))
    }

    @Test
    fun `a logout during the request is not undone by the refresh`() {
        val store = MemoryStore(blob())
        val transport = FakeTransport(RefreshResponse(200, "a2", "r2")).apply { beforeReturn = { store.clear() } }
        assertEquals(RefreshOutcome.NoSession, SessionTokenRefresher(store, transport).refresh(null, "a1"))
        assertNull(store.value)
    }

    @Test
    fun `SyncAuth view returns the new access token or null`() {
        val ok = SessionTokenRefresher(MemoryStore(blob()), FakeTransport(RefreshResponse(200, "a2", "r2")))
        assertEquals("a1", ok.currentToken("https://books.test"))
        assertEquals("a2", ok.refreshAfter401("https://books.test", "a1"))
        assertNull(ok.currentToken("https://other.test"))
        val rejected = SessionTokenRefresher(MemoryStore(blob()), FakeTransport(RefreshResponse(403)))
        assertNull(rejected.refreshAfter401("https://books.test", "a1"))
    }

    @Test
    fun `OkHttp transport posts x-refresh-token to auth refresh and parses the user tokens`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"user":{"accessToken":"a2","refreshToken":"r2"}}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()
        try {
            val base = server.url("/").toString().trimEnd('/')
            val transport = OkHttpRefreshTransport()
            assertEquals(RefreshResponse(200, "a2", "r2"), transport.refresh("$base/", "r1"))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/auth/refresh", request.path)
            assertEquals("r1", request.getHeader("x-refresh-token"))
            assertEquals(401, transport.refresh(base, "r1").status)
        } finally {
            server.shutdown()
        }
        assertEquals(-1, OkHttpRefreshTransport().refresh("http://127.0.0.1:1", "r1").status)
    }
}
