package com.hellofriend.shelfdroid.player

import android.graphics.Bitmap
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.Mockito.mock

@OptIn(ExperimentalCoroutinesApi::class)
class CoverArtCacheTest {
    private val bitmapA = mock(Bitmap::class.java)
    private val bitmapB = mock(Bitmap::class.java)

    /** Records every fetch; the delay lets a test issue several requests while one is in flight. */
    private class FakeFetch(private val results: Map<String, Bitmap?>) {
        val calls = mutableListOf<String>()

        suspend fun fetch(url: String): Bitmap? {
            calls.add(url)
            delay(10)
            return results[url]
        }
    }

    private val fake = FakeFetch(mapOf("a" to bitmapA, "b" to bitmapB, "missing" to null))
    private val cache = CoverArtCache { url -> fake.fetch(url) }
    private var loaded = 0

    @Test
    fun fetchesOnceAndServesTheSecondCallFromCache() = runTest {
        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()
        assertSame(bitmapA, cache.cached("a"))
        assertEquals(1, loaded)

        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()
        assertSame(bitmapA, cache.cached("a"))
        assertEquals(listOf("a"), fake.calls)
        assertEquals(1, loaded) // already cached: no second "newly arrived" callback
    }

    @Test
    fun cachedIsNullBeforeTheFetchLands() = runTest {
        cache.request(this, "a") { loaded++ }
        assertNull(cache.cached("a"))
        advanceUntilIdle()
        assertSame(bitmapA, cache.cached("a"))
    }

    @Test
    fun aUrlChangeRefetchesAndEvictsThePreviousBitmap() = runTest {
        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()

        cache.request(this, "b") { loaded++ }
        assertNull(cache.cached("a"))
        advanceUntilIdle()

        assertSame(bitmapB, cache.cached("b"))
        assertNull(cache.cached("a"))
        assertEquals(listOf("a", "b"), fake.calls)
        assertEquals(2, loaded)
    }

    @Test
    fun aFailedFetchReturnsNothingCallsBackWithNothingAndIsNotRetried() = runTest {
        cache.request(this, "missing") { loaded++ }
        advanceUntilIdle()
        assertNull(cache.cached("missing"))

        cache.request(this, "missing") { loaded++ }
        cache.request(this, "missing") { loaded++ }
        advanceUntilIdle()

        assertEquals(listOf("missing"), fake.calls)
        assertEquals(0, loaded)
    }

    @Test
    fun aThrowingFetchDegradesToNoArtworkAndIsNotRetried() = runTest {
        var attempts = 0
        val throwing = CoverArtCache { _ ->
            attempts++
            throw IllegalStateException("unreachable server")
        }
        throwing.request(this, "a") { loaded++ }
        advanceUntilIdle()
        throwing.request(this, "a") { loaded++ }
        advanceUntilIdle()

        assertNull(throwing.cached("a"))
        assertEquals(1, attempts)
        assertEquals(0, loaded)
    }

    @Test
    fun aFailedUrlDoesNotBlockAFreshOne() = runTest {
        cache.request(this, "missing") { loaded++ }
        advanceUntilIdle()
        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()

        assertSame(bitmapA, cache.cached("a"))
        assertEquals(1, loaded)
    }

    @Test
    fun concurrentRequestsForTheSameUrlStartOneFetch() = runTest {
        cache.request(this, "a") { loaded++ }
        cache.request(this, "a") { loaded++ }
        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()

        assertEquals(listOf("a"), fake.calls)
        assertSame(bitmapA, cache.cached("a"))
        assertEquals(1, loaded)
    }

    @Test
    fun switchingUrlsWhileOneIsInFlightDropsTheStaleResult() = runTest {
        cache.request(this, "a") { loaded++ }
        cache.request(this, "b") { loaded++ }
        advanceUntilIdle()

        assertNull(cache.cached("a"))
        assertSame(bitmapB, cache.cached("b"))
        assertEquals(1, loaded) // only b's arrival is reported
    }

    @Test
    fun clearDropsEverythingSoTheNextRequestFetchesAgain() = runTest {
        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()
        cache.clear()
        assertNull(cache.cached("a"))

        cache.request(this, "a") { loaded++ }
        advanceUntilIdle()
        assertSame(bitmapA, cache.cached("a"))
        assertEquals(listOf("a", "a"), fake.calls)
    }
}
