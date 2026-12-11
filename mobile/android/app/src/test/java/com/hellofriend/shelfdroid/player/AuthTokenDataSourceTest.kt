package com.hellofriend.shelfdroid.player

import android.net.Uri
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.google.android.exoplayer2.upstream.TransferListener
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class AuthTokenDataSourceTest {

    /** Records every opened spec; answers with the queued response codes (200 when the queue is empty). */
    private class FakeUpstream(vararg codes: Int) : DataSource {
        val opened = mutableListOf<DataSpec>()
        val codes = ArrayDeque(codes.toList())
        var closes = 0

        override fun open(dataSpec: DataSpec): Long {
            opened += dataSpec
            val code = codes.removeFirstOrNull() ?: 200
            if (code != 200) {
                throw HttpDataSource.InvalidResponseCodeException(
                    code, "status $code", null, emptyMap(), dataSpec, ByteArray(0)
                )
            }
            return 42
        }

        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = null
        override fun close() {
            closes++
        }
    }

    private class FakeAuth(var token: String?, private val refreshed: String?) : RequestAuth {
        val refreshCalls = mutableListOf<String>()
        override fun currentToken(): String? = token
        override fun refreshAfter401(failedToken: String): String? {
            refreshCalls += failedToken
            refreshed?.let { token = it }
            return refreshed
        }
    }

    private fun uri(value: String): Uri {
        val uri = mock(Uri::class.java)
        `when`(uri.scheme).thenReturn(value.substringBefore(':'))
        `when`(uri.toString()).thenReturn(value)
        return uri
    }

    private fun spec(value: String = "https://abs.example/api/items/1/file/2") = DataSpec(uri(value))

    private fun DataSpec.bearer(): String? = httpRequestHeaders["Authorization"]

    @Test
    fun `each open carries the token current at open time, not at build time`() {
        val upstream = FakeUpstream()
        val auth = FakeAuth("t1", null)
        val source = AuthTokenDataSource(upstream, auth)

        assertEquals(42, source.open(spec()))
        source.close()
        auth.token = "t2" // e.g. JS refreshed and wrote the store
        source.open(spec())

        assertEquals(listOf("Bearer t1", "Bearer t2"), upstream.opened.map { it.bearer() })
        assertTrue(auth.refreshCalls.isEmpty())
    }

    @Test
    fun `a 401 refreshes with the failing token and retries once with the new one`() {
        val upstream = FakeUpstream(401)
        val auth = FakeAuth("old", "new")
        val source = AuthTokenDataSource(upstream, auth)

        assertEquals(42, source.open(spec()))

        assertEquals(listOf("old"), auth.refreshCalls)
        assertEquals(listOf("Bearer old", "Bearer new"), upstream.opened.map { it.bearer() })
    }

    @Test
    fun `a second 401 after the refresh is rethrown without another refresh`() {
        val upstream = FakeUpstream(401, 401)
        val auth = FakeAuth("old", "new")
        val source = AuthTokenDataSource(upstream, auth)

        val e = expectInvalidCode { source.open(spec()) }

        assertEquals(401, e.responseCode)
        assertEquals(listOf("old"), auth.refreshCalls)
        assertEquals(2, upstream.opened.size)
    }

    @Test
    fun `a failed refresh rethrows the original 401 without a retry`() {
        val upstream = FakeUpstream(401)
        val auth = FakeAuth("old", null)
        val source = AuthTokenDataSource(upstream, auth)

        val e = expectInvalidCode { source.open(spec()) }

        assertEquals(401, e.responseCode)
        assertEquals(1, upstream.opened.size)
    }

    @Test
    fun `a refresh that throws is treated as failed`() {
        val upstream = FakeUpstream(401)
        val auth = object : RequestAuth {
            override fun currentToken() = "old"
            override fun refreshAfter401(failedToken: String): String? = throw IllegalStateException("store")
        }

        val e = expectInvalidCode { AuthTokenDataSource(upstream, auth).open(spec()) }

        assertEquals(401, e.responseCode)
        assertEquals(1, upstream.opened.size)
    }

    @Test
    fun `other response codes are not refreshed`() {
        val upstream = FakeUpstream(403)
        val auth = FakeAuth("old", "new")

        val e = expectInvalidCode { AuthTokenDataSource(upstream, auth).open(spec()) }

        assertEquals(403, e.responseCode)
        assertTrue(auth.refreshCalls.isEmpty())
    }

    @Test
    fun `no token means no header and no refresh`() {
        val upstream = FakeUpstream(401)
        val auth = FakeAuth(null, "new")

        expectInvalidCode { AuthTokenDataSource(upstream, auth).open(spec()) }

        assertNull(upstream.opened.single().bearer())
        assertTrue(auth.refreshCalls.isEmpty())
    }

    @Test
    fun `local file specs pass through untouched`() {
        val upstream = FakeUpstream()
        val auth = FakeAuth("t1", null)
        val local = spec("file:///data/book/track1.mp3")

        AuthTokenDataSource(upstream, auth).open(local)

        assertSame(local, upstream.opened.single())
    }

    @Test
    fun `an IOException other than a response code propagates unchanged`() {
        val upstream = object : DataSource {
            override fun open(dataSpec: DataSpec): Long = throw IOException("offline")
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun read(buffer: ByteArray, offset: Int, length: Int) = -1
            override fun getUri(): Uri? = null
            override fun close() = Unit
        }
        val auth = FakeAuth("old", "new")
        try {
            AuthTokenDataSource(upstream, auth).open(spec())
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("offline", e.message)
        }
        assertTrue(auth.refreshCalls.isEmpty())
    }

    @Test
    fun `withTokenParam rewrites only an existing token param`() {
        assertEquals("https://h/a?x=1&token=n%2Fw#f", AuthTokenDataSource.withTokenParam("https://h/a?x=1&token=old#f", "n/w"))
        assertEquals("https://h/a?token=new", AuthTokenDataSource.withTokenParam("https://h/a?token=old", "new"))
        assertEquals("https://h/a?x=1", AuthTokenDataSource.withTokenParam("https://h/a?x=1", "new"))
        assertEquals("https://h/a", AuthTokenDataSource.withTokenParam("https://h/a", "new"))
        assertEquals("https://h/a?tokenx=1", AuthTokenDataSource.withTokenParam("https://h/a?tokenx=1", "new"))
    }

    @Test
    fun `fetchWithTokenRetry retries an unauthorized fetch once with the refreshed token`() {
        val auth = FakeAuth("old", "new")
        val tokens = mutableListOf<String?>()
        val result = fetchWithTokenRetry(auth, { it is SecurityException }) { token ->
            tokens += token
            if (token == "old") throw SecurityException("401") else "bitmap"
        }
        assertEquals("bitmap", result)
        assertEquals(listOf("old", "new"), tokens)
        assertEquals(listOf("old"), auth.refreshCalls)
    }

    @Test
    fun `fetchWithTokenRetry gives null, never a throw, on any other failure`() {
        val auth = FakeAuth("old", "new")
        assertNull(fetchWithTokenRetry<String>(auth, { it is SecurityException }) { throw IllegalStateException("404") })
        assertTrue(auth.refreshCalls.isEmpty())

        val failing = FakeAuth("old", null)
        assertNull(fetchWithTokenRetry<String>(failing, { true }) { throw SecurityException("401") })
        assertEquals(listOf("old"), failing.refreshCalls)

        val twice = FakeAuth("old", "new")
        var calls = 0
        assertNull(fetchWithTokenRetry<String>(twice, { true }) { calls++; throw SecurityException("401") })
        assertEquals(2, calls)
    }

    private fun expectInvalidCode(block: () -> Unit): HttpDataSource.InvalidResponseCodeException {
        try {
            block()
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            return e
        }
        fail("expected InvalidResponseCodeException")
        throw AssertionError()
    }
}
