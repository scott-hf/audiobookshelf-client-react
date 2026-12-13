package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.LocalLibraryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The JVM core behind `PlayerNotificationService`'s media-browser `onGetRoot`/`onLoadChildren`/
 * `onSearch` and play-from-id paths (FND-00466): [BrowseCatalog] over the offline-first merge. */
class BrowseTreeBrowserServiceTest {
    private fun localItem(id: String, manifestJson: String) =
        LocalLibraryItem(libraryItemId = id, serverConnectionId = "c", folderUri = "/d/$id", manifestJson = manifestJson, completedAt = 1)

    private var offlineRows = listOf(
        localItem("d1", """{"libraryItemId":"d1","title":"Downloaded One","author":"Author D","tracks":[]}"""),
        localItem("d2", "not json")
    )
    private val offline = OfflineBrowseRepository { offlineRows }

    private val shelves = object : BrowseRepository {
        override fun continueListening() = listOf(BrowseBookEntry("b1", "Book One", "Author A"))
        override fun libraries() = listOf(BrowseLibraryEntry("lib1", "Library One"))
        override fun booksInLibrary(libraryId: String) =
            if (libraryId == "lib1") listOf(BrowseBookEntry("b1", "Book One", "Author A"), BrowseBookEntry("b2", "Book Two")) else emptyList()
        override fun downloadedBooks() = listOf(BrowseBookEntry("d1", "Shelf title for d1"), BrowseBookEntry("b2", "Book Two"))
    }

    @Test
    fun loadChildrenRootLevelListsTheThreeContainers() {
        val catalog = BrowseCatalog(offline)
        val root = catalog.loadChildren(BrowseTree.ROOT)!!
        assertEquals(listOf("continue", "libraries", "downloads"), root.map { it.mediaId })
        assertTrue(root.none { it.isPlayable })
    }

    @Test
    fun offlineCatalogIsBrowsableBeforeAnyShelvesAreSupplied() {
        val catalog = BrowseCatalog(offline)
        catalog.loadChildren(BrowseTree.ROOT)
        val downloads = catalog.loadChildren(BrowseTree.DOWNLOADS_ROOT)!!
        assertEquals(listOf("book:d1", "book:d2"), downloads.map { it.mediaId })
        assertEquals("Downloaded One", downloads[0].title)
        assertEquals("Author D", downloads[0].subtitle)
        assertEquals("d2", downloads[1].title) // unparseable manifest still lists, titled by id
        assertTrue(catalog.loadChildren(BrowseTree.LIBRARIES_ROOT)!!.isEmpty())
        assertTrue(catalog.loadChildren(BrowseTree.CONTINUE_ROOT)!!.isEmpty())
    }

    @Test
    fun loadChildrenLibraryAndItemLevels() {
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(shelves)
        catalog.loadChildren(BrowseTree.ROOT)

        assertEquals(listOf("library:lib1"), catalog.loadChildren(BrowseTree.LIBRARIES_ROOT)!!.map { it.mediaId })
        val books = catalog.loadChildren("library:lib1")!!
        assertEquals(listOf("book:b1", "book:b2"), books.map { it.mediaId })
        assertTrue(books.all { it.isPlayable })

        // Item level: a playable book is a leaf; an id never handed out is an error (null).
        assertEquals(emptyList<BrowseItem>(), catalog.loadChildren("book:b1"))
        assertNull(catalog.loadChildren("library:nope"))
        assertEquals(emptyList<BrowseItem>(), catalog.loadChildren(BrowseTree.EMPTY_ROOT))
    }

    @Test
    fun downloadsAreOfflineFirstThenShelfOnlyExtras() {
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(shelves)
        val downloads = catalog.loadChildren(BrowseTree.DOWNLOADS_ROOT)!!
        assertEquals(listOf("book:d1", "book:d2", "book:b2"), downloads.map { it.mediaId })
        assertEquals("Downloaded One", downloads[0].title)
    }

    @Test
    fun failingShelvesNeverHideTheOfflineCatalog() {
        val broken = object : BrowseRepository {
            override fun continueListening(): List<BrowseBookEntry> = throw IllegalStateException("cache gone")
            override fun libraries(): List<BrowseLibraryEntry> = throw IllegalStateException("cache gone")
            override fun booksInLibrary(libraryId: String): List<BrowseBookEntry> = throw IllegalStateException("cache gone")
            override fun downloadedBooks(): List<BrowseBookEntry> = throw IllegalStateException("cache gone")
        }
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(broken)
        assertEquals(listOf("book:d1", "book:d2"), catalog.loadChildren(BrowseTree.DOWNLOADS_ROOT)!!.map { it.mediaId })
    }

    @Test
    fun rootLoadPicksUpNewlyFinishedDownloads() {
        val catalog = BrowseCatalog(offline)
        catalog.loadChildren(BrowseTree.ROOT)
        offlineRows = offlineRows + localItem("d3", """{"title":"Fresh"}""")
        assertEquals(2, catalog.loadChildren(BrowseTree.DOWNLOADS_ROOT)!!.size) // same browse session
        catalog.loadChildren(BrowseTree.ROOT)
        assertEquals(listOf("book:d1", "book:d2", "book:d3"), catalog.loadChildren(BrowseTree.DOWNLOADS_ROOT)!!.map { it.mediaId })
    }

    @Test
    fun playFromIdAndSearchResolveAgainstTheServedTree() {
        val catalog = BrowseCatalog(offline)
        catalog.setShelves(shelves)
        catalog.loadChildren(BrowseTree.ROOT)
        val requested = mutableListOf<String>()
        val preparer = MediaSessionPlaybackPreparer(catalog.tree()) { requested += it }

        assertTrue(preparer.onPrepareFromMediaId("book:d1"))
        assertTrue(preparer.onPrepareFromMediaId("book:b2"))
        assertFalse(preparer.onPrepareFromMediaId("library:lib1")) // container, not playable
        assertFalse(preparer.onPrepareFromMediaId("book:unknown"))
        assertTrue(preparer.onPrepareFromSearch("downloaded"))
        assertEquals(listOf("book:d1", "book:b2", "book:d1"), requested)

        assertEquals(listOf("book:b1"), catalog.search("book one").map { it.mediaId })
    }

    @Test
    fun onlyAllowListedCallersBrowseTheCatalog() {
        val ownUid = 10123
        assertEquals(BrowseTree.ROOT, BrowseAccess.rootIdFor("com.google.android.projection.gearhead", 10050, ownUid))
        assertEquals(BrowseTree.ROOT, BrowseAccess.rootIdFor("com.android.systemui", 10020, ownUid))
        assertEquals(BrowseTree.ROOT, BrowseAccess.rootIdFor("com.hellofriend.shelfdroid", ownUid, ownUid))
        assertEquals(BrowseTree.ROOT, BrowseAccess.rootIdFor("android", BrowseAccess.SYSTEM_UID, ownUid))
        assertEquals(BrowseTree.EMPTY_ROOT, BrowseAccess.rootIdFor("com.example.snoop", 10099, ownUid))
    }
}
