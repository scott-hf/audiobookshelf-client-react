package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.LocalLibraryItem
import com.hellofriend.shelfdroid.data.PlaybackSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FND-04018: an Android Auto tap with no JS bridge (cold app process) must not be dropped. */
class ColdStartPlaybackTest {
    private val manifest = """
        {"libraryItemId":"dl1","title":"Downloaded Book","author":"A. Author","coverPath":"/data/cover.jpg",
         "tracks":[{"trackIndex":1,"duration":20.0,"path":"/data/t1.m4b"},{"trackIndex":0,"duration":10.0,"path":"content://tree/t0.m4b"}]}
    """.trimIndent()
    private val local = LocalLibraryItem("dl1", "srv", "/data/dl1", manifest, 1L)

    private val repo = object : BrowseRepository {
        override fun continueListening() = listOf(BrowseBookEntry("st1", "Streamed Book", "B. Writer"))
        override fun libraries() = emptyList<BrowseLibraryEntry>()
        override fun booksInLibrary(libraryId: String) = emptyList<BrowseBookEntry>()
        override fun downloadedBooks() = listOf(BrowseBookEntry("dl1", "Downloaded Book", "A. Author"))
    }
    private val tree = BrowseTree(repo)

    private val started = mutableListOf<PlaybackSession>()
    private val pending = PendingPlaybackRequests()
    private fun coldStart(resume: Double = 0.0) = ColdStartPlayback(
        pending = pending,
        localItem = { id -> local.takeIf { it.libraryItemId == id } },
        resumeSeconds = { resume },
        startNative = { started += it }
    )

    @Test
    fun coldTapOnADownloadedBookStartsNativePlayback() {
        assertTrue(coldStart(resume = 42.5).handle(tree, BrowseTree.bookMediaId("dl1")))

        val session = started.single()
        assertEquals("offline:dl1", session.id)
        assertEquals("dl1", session.libraryItemId)
        assertEquals(42.5, session.currentTime, 0.0)
        assertEquals(listOf(0, 1), session.audioTracks.map { it.index })
        assertEquals(listOf("content://tree/t0.m4b", "file:///data/t1.m4b"), session.audioTracks.map { it.contentUrl })
        assertEquals("Downloaded Book", session.metadata.title)
        assertEquals("file:///data/cover.jpg", session.metadata.coverUrl)
        assertNull(pending.take())
    }

    @Test
    fun streamedBookIsStoredThenReplayedOnceWhenTheListenerAppears() {
        val cold = coldStart()
        assertTrue(cold.handle(tree, BrowseTree.bookMediaId("st1")))
        assertTrue(started.isEmpty())

        val replayed = mutableListOf<String>()
        cold.replay { replayed += it }
        cold.replay { replayed += it }

        assertEquals(listOf("book:st1"), replayed)
    }

    @Test
    fun laterTapReplacesTheStoredRequest() {
        val requests = PendingPlaybackRequests()
        requests.store("book:a")
        requests.store("book:b")
        assertEquals("book:b", requests.take())
        assertNull(requests.take())
    }

    @Test
    fun laterDownloadedTapCancelsTheStoredStreamedRequest() {
        val cold = coldStart()
        cold.handle(tree, BrowseTree.bookMediaId("st1"))
        cold.handle(tree, BrowseTree.bookMediaId("dl1"))

        val replayed = mutableListOf<String>()
        cold.replay { replayed += it }

        assertEquals("offline:dl1", started.single().id)
        assertTrue(replayed.isEmpty())
    }

    @Test
    fun staleStoredRequestIsNotReplayed() {
        var now = 1_000L
        val requests = PendingPlaybackRequests(maxAgeMs = 60_000L, clock = { now })
        requests.store("book:st1")
        now += 60_000L
        assertEquals("book:st1", requests.take())

        requests.store("book:st1")
        now += 60_001L
        assertNull(requests.take())
        assertNull(requests.take())
    }

    @Test
    fun unknownAndContainerIdsAreRefusedAndStoreNothing() {
        val cold = coldStart()
        assertFalse(cold.handle(tree, "book:missing"))
        assertFalse(cold.handle(tree, BrowseTree.DOWNLOADS_ROOT))
        assertTrue(started.isEmpty())
        assertNull(pending.take())
    }

    @Test
    fun voiceSearchOnAColdProcessPlaysTheDownloadedMatch() {
        assertTrue(coldStart().handleSearch(tree, "downloaded"))
        assertEquals("offline:dl1", started.single().id)
        assertFalse(coldStart().handleSearch(tree, "no such book"))
    }

    @Test
    fun partialOrUnreadableManifestIsNotPlayedOffline() {
        fun item(json: String) = LocalLibraryItem("dl1", "srv", "/d", json, 1L)
        assertNull(OfflineSessionFactory.fromLocalItem(item("not json"), 0.0))
        assertNull(OfflineSessionFactory.fromLocalItem(item("""{"tracks":[]}"""), 0.0))
        assertNull(OfflineSessionFactory.fromLocalItem(item("""{"tracks":[{"trackIndex":0,"duration":1.0}]}"""), 0.0))
    }
}
