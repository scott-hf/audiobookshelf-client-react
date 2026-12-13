package com.hellofriend.shelfdroid.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FND-00466 follow-up (WI-3940 t2450): an Android Auto play-from-id / search request reaches the
 * plugin's `playRequested` emit (the JS playback start path), and the JS shelves payload becomes
 * the browse catalog's Continue Listening / Libraries sections. */
class AutoPlaybackWiringTest {
    private val offline = object : BrowseRepository {
        override fun continueListening() = emptyList<BrowseBookEntry>()
        override fun libraries() = emptyList<BrowseLibraryEntry>()
        override fun booksInLibrary(libraryId: String) = emptyList<BrowseBookEntry>()
        override fun downloadedBooks() = listOf(BrowseBookEntry("dl1", "Downloaded Book", "A. Author"))
    }

    private val shelvesJson = JSONObject(
        """
        {
          "continueListening": [{"id": "cl1", "title": "Halfway There", "author": "B. Writer"}, {"title": "no id"}],
          "libraries": [
            {"id": "lib1", "title": "Audiobooks", "books": [{"id": "b1", "title": "First"}, {"id": "b2", "title": "", "author": null}]},
            {"title": "library without id"}
          ]
        }
        """.trimIndent()
    )

    private fun recordingForwarder(emitted: MutableList<Pair<String, String>>) =
        PlayRequestForwarder { libraryItemId, mediaId -> emitted += libraryItemId to mediaId }

    @Test
    fun playFromMediaIdReachesThePlaybackStartEmit() {
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(ShelfBrowseRepository.fromJson(shelvesJson))
        val emitted = mutableListOf<Pair<String, String>>()
        val preparer = MediaSessionPlaybackPreparer(catalog.tree(), recordingForwarder(emitted))

        assertTrue(preparer.onPrepareFromMediaId(BrowseTree.bookMediaId("dl1")))
        assertTrue(preparer.onPrepareFromMediaId(BrowseTree.bookMediaId("b1")))

        assertEquals(listOf("dl1" to "book:dl1", "b1" to "book:b1"), emitted)
    }

    @Test
    fun voiceSearchReachesThePlaybackStartEmit() {
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(ShelfBrowseRepository.fromJson(shelvesJson))
        val emitted = mutableListOf<Pair<String, String>>()

        assertTrue(MediaSessionPlaybackPreparer(catalog.tree(), recordingForwarder(emitted)).onPrepareFromSearch("halfway"))

        assertEquals(listOf("cl1" to "book:cl1"), emitted)
    }

    @Test
    fun containersAndUnknownIdsEmitNothing() {
        val catalog = BrowseCatalog(offline)
        val emitted = mutableListOf<Pair<String, String>>()
        val preparer = MediaSessionPlaybackPreparer(catalog.tree(), recordingForwarder(emitted))

        assertFalse(preparer.onPrepareFromMediaId(BrowseTree.DOWNLOADS_ROOT))
        assertFalse(preparer.onPrepareFromMediaId("book:missing"))
        // A forwarder handed a non-book id directly (defensive) drops it too.
        recordingForwarder(emitted).onPlaybackRequested(BrowseTree.libraryMediaId("lib1"))

        assertTrue(emitted.isEmpty())
    }

    @Test
    fun bookIdFromMediaIdRoundTripsOnlyBookIds() {
        assertEquals("abc", BrowseTree.bookIdFromMediaId(BrowseTree.bookMediaId("abc")))
        assertNull(BrowseTree.bookIdFromMediaId("book:"))
        assertNull(BrowseTree.bookIdFromMediaId(BrowseTree.libraryMediaId("abc")))
        assertNull(BrowseTree.bookIdFromMediaId(BrowseTree.CONTINUE_ROOT))
    }

    @Test
    fun shelvesPayloadFillsContinueListeningAndLibraries() {
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(ShelfBrowseRepository.fromJson(shelvesJson))

        assertEquals(listOf("book:cl1"), catalog.loadChildren(BrowseTree.CONTINUE_ROOT)!!.map { it.mediaId })
        assertEquals(listOf(BrowseItem("library:lib1", "Audiobooks", isPlayable = false)), catalog.loadChildren(BrowseTree.LIBRARIES_ROOT))
        val books = catalog.loadChildren("library:lib1")!!
        assertEquals(listOf("First", "b2"), books.map { it.title }) // blank title falls back to the id
        assertNull(books[1].subtitle) // explicit JSON null author is absent, not "null"
        // Downloads still come from the native offline catalog.
        assertEquals(listOf("book:dl1"), catalog.loadChildren(BrowseTree.DOWNLOADS_ROOT)!!.map { it.mediaId })
    }

    @Test
    fun emptyPayloadParsesToEmptySections() {
        val repository = ShelfBrowseRepository.fromJson(JSONObject("{}"))
        assertTrue(repository.continueListening().isEmpty())
        assertTrue(repository.libraries().isEmpty())
        assertTrue(repository.booksInLibrary("x").isEmpty())
        assertTrue(repository.downloadedBooks().isEmpty())
    }
}
