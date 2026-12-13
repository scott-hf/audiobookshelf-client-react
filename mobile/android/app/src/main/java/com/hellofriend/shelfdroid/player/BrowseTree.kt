package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.LocalLibraryItem
import org.json.JSONObject

/**
 * Read-only Android Auto / media-browser tree (WI-1496 t900 Task 1). Adapted from the donor
 * app's `player/BrowseTree.kt`, which builds `MediaMetadataCompat` rows straight off a live
 * `MediaManager`/Room-backed library -- this repo has neither yet, so [BrowseTree] is a plain
 * JVM-testable core (no `android.*` types, same "testable core, thin Android shell" pattern as
 * `PlayerStateReducer`/`PlaybackStateStore`) built over a small [BrowseRepository] seam instead.
 * `PlayerNotificationService` (a `MediaBrowserServiceCompat`) serves it through [BrowseCatalog]
 * over [OfflineFirstBrowseRepository]: the `DbManager`-backed offline catalog
 * ([OfflineBrowseRepository]) always, plus the JS side's cached ABS shelves once supplied;
 * tests substitute a fixture.
 *
 * Deliberately excludes any acquisition/download-initiation affordance: every [BrowseItem] here
 * is either a read-only container or an already-known/cached playable book -- browsing and voice
 * search never trigger the gateway's download-initiation flow.
 */
data class BrowseItem(
    val mediaId: String,
    val title: String,
    val subtitle: String? = null,
    val isPlayable: Boolean
)

data class BrowseLibraryEntry(val id: String, val title: String)

data class BrowseBookEntry(val id: String, val title: String, val author: String? = null)

/** What [BrowseTree] needs from the local catalog / cached ABS shelves. Kept as a plain
 * interface so production wiring (JS-cache-backed) and test fixtures can each supply it without
 * [BrowseTree] depending on either concretely. */
interface BrowseRepository {
    fun continueListening(): List<BrowseBookEntry>
    fun libraries(): List<BrowseLibraryEntry>
    fun booksInLibrary(libraryId: String): List<BrowseBookEntry>
    fun downloadedBooks(): List<BrowseBookEntry>
}

class BrowseTree(private val repository: BrowseRepository) {
    private val itemsById = mutableMapOf<String, BrowseItem>()
    private val childrenById = mutableMapOf<String, MutableList<BrowseItem>>()

    init {
        build()
    }

    fun children(mediaId: String): List<BrowseItem> = childrenById[mediaId] ?: emptyList()

    fun item(mediaId: String): BrowseItem? = itemsById[mediaId]

    /** Voice search: normalizes [query] and returns matching playable items only (never a
     * container) -- read-only against already-known/cached items, exactly like browsing. */
    fun search(query: String): List<BrowseItem> {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return emptyList()
        return itemsById.values.filter { it.isPlayable && it.title.lowercase().contains(normalized) }
    }

    private fun build() {
        val root = mutableListOf<BrowseItem>()
        addContainer(root, CONTINUE_ROOT, "Continue Listening")
        addContainer(root, LIBRARIES_ROOT, "Libraries")
        addContainer(root, DOWNLOADS_ROOT, "Downloads")
        childrenById[ROOT] = root

        repository.continueListening().forEach { addBook(CONTINUE_ROOT, it) }

        val libraryItems = mutableListOf<BrowseItem>()
        repository.libraries().forEach { library ->
            val libraryMediaId = libraryMediaId(library.id)
            val libraryItem = BrowseItem(libraryMediaId, library.title, isPlayable = false)
            itemsById[libraryMediaId] = libraryItem
            libraryItems += libraryItem
            repository.booksInLibrary(library.id).forEach { addBook(libraryMediaId, it) }
        }
        childrenById[LIBRARIES_ROOT] = libraryItems

        repository.downloadedBooks().forEach { addBook(DOWNLOADS_ROOT, it) }
    }

    private fun addContainer(root: MutableList<BrowseItem>, mediaId: String, title: String) {
        val item = BrowseItem(mediaId, title, isPlayable = false)
        itemsById[mediaId] = item
        root += item
    }

    private fun addBook(parentId: String, book: BrowseBookEntry) {
        val mediaId = bookMediaId(book.id)
        val item = BrowseItem(mediaId, book.title, book.author, isPlayable = true)
        itemsById[mediaId] = item
        val children = childrenById.getOrPut(parentId) { mutableListOf() }
        if (children.none { it.mediaId == mediaId }) children += item
    }

    companion object {
        const val ROOT = "/"
        const val CONTINUE_ROOT = "continue"
        const val LIBRARIES_ROOT = "libraries"
        const val DOWNLOADS_ROOT = "downloads"

        /** Root handed to a caller outside [BrowseAccess]'s allow-list: it may connect (and so
         * control the session), but browsing it yields nothing. */
        const val EMPTY_ROOT = "@empty@"

        private const val BOOK_PREFIX = "book:"

        fun bookMediaId(bookId: String) = "$BOOK_PREFIX$bookId"
        fun libraryMediaId(libraryId: String) = "library:$libraryId"

        /** The library item id behind a [bookMediaId], or null for a container or foreign id. */
        fun bookIdFromMediaId(mediaId: String): String? =
            mediaId.takeIf { it.startsWith(BOOK_PREFIX) }?.removePrefix(BOOK_PREFIX)?.takeIf { it.isNotBlank() }
    }
}

/**
 * The JS side's cached ABS shelves as a [BrowseRepository] (FND-00466): Continue Listening and
 * each book library with a bounded page of its books, pushed by the `AbsAudioPlayer` plugin's
 * `setBrowseShelves` call (JS `autoBrowse.ts` builds the payload). Downloads are not part of it:
 * [OfflineBrowseRepository] serves those natively. Immutable once parsed.
 */
class ShelfBrowseRepository(
    private val continueEntries: List<BrowseBookEntry>,
    private val libraryEntries: List<Pair<BrowseLibraryEntry, List<BrowseBookEntry>>>
) : BrowseRepository {
    override fun continueListening(): List<BrowseBookEntry> = continueEntries
    override fun libraries(): List<BrowseLibraryEntry> = libraryEntries.map { it.first }
    override fun booksInLibrary(libraryId: String): List<BrowseBookEntry> =
        libraryEntries.firstOrNull { it.first.id == libraryId }?.second ?: emptyList()
    override fun downloadedBooks(): List<BrowseBookEntry> = emptyList()

    companion object {
        /** Parses `{continueListening: [{id, title, author?}], libraries: [{id, title, books: [...]}]}`.
         * A row without an id is dropped; a blank title falls back to the id; a missing list is empty. */
        fun fromJson(json: JSONObject): ShelfBrowseRepository {
            val libraries = json.optJSONArray("libraries")
            val parsedLibraries = (0 until (libraries?.length() ?: 0)).mapNotNull { i ->
                val library = libraries?.optJSONObject(i) ?: return@mapNotNull null
                val id = library.textOrNull("id") ?: return@mapNotNull null
                BrowseLibraryEntry(id, library.textOrNull("title") ?: id) to parseBooks(library.optJSONArray("books"))
            }
            return ShelfBrowseRepository(parseBooks(json.optJSONArray("continueListening")), parsedLibraries)
        }

        private fun parseBooks(array: org.json.JSONArray?): List<BrowseBookEntry> =
            (0 until (array?.length() ?: 0)).mapNotNull { i ->
                val book = array?.optJSONObject(i) ?: return@mapNotNull null
                val id = book.textOrNull("id") ?: return@mapNotNull null
                BrowseBookEntry(id, book.textOrNull("title") ?: id, book.textOrNull("author"))
            }

        /** `optString` turns an explicit JSON null into the text "null"; treat it, and blank, as absent. */
        private fun JSONObject.textOrNull(name: String): String? =
            if (isNull(name)) null else optString(name, "").takeIf { it.isNotBlank() }
    }
}

/**
 * The native offline catalog as a [BrowseRepository] (FND-00466): the `LocalLibraryItem` rows
 * `DbManager` holds for completed downloads, titled from their `manifestJson` (written by
 * `DownloadItemManager.manifestJsonFor`). Needs no JS and no network, so Android Auto can browse
 * Downloads even when the app's WebView has never started. A row whose manifest does not parse
 * still lists, titled by its id. [localItems] is read on every call (the catalog changes as
 * downloads finish); it runs off the main thread in the service.
 */
class OfflineBrowseRepository(
    private val localItems: () -> List<LocalLibraryItem>
) : BrowseRepository {
    override fun continueListening(): List<BrowseBookEntry> = emptyList()
    override fun libraries(): List<BrowseLibraryEntry> = emptyList()
    override fun booksInLibrary(libraryId: String): List<BrowseBookEntry> = emptyList()

    override fun downloadedBooks(): List<BrowseBookEntry> = localItems().map { item ->
        val manifest = runCatching { JSONObject(item.manifestJson) }.getOrNull()
        BrowseBookEntry(
            id = item.libraryItemId,
            title = manifest?.optString("title")?.takeIf { it.isNotBlank() } ?: item.libraryItemId,
            author = manifest?.optString("author")?.takeIf { it.isNotBlank() }
        )
    }
}

/**
 * Offline-first merge of the native catalog ([offline]) with the JS side's cached ABS shelves
 * ([shelves], null until supplied): Downloads always comes from [offline] first, with any
 * shelf-reported download it lacks appended; the shelf-only sections (Continue Listening,
 * Libraries) come from [shelves]. A failing source contributes nothing rather than emptying the
 * whole tree, so a broken shelf cache never hides the downloads.
 */
class OfflineFirstBrowseRepository(
    private val offline: BrowseRepository,
    private val shelves: BrowseRepository?
) : BrowseRepository {
    override fun continueListening(): List<BrowseBookEntry> = safely { shelves?.continueListening() }
    override fun libraries(): List<BrowseLibraryEntry> = safely { shelves?.libraries() }
    override fun booksInLibrary(libraryId: String): List<BrowseBookEntry> = safely { shelves?.booksInLibrary(libraryId) }

    override fun downloadedBooks(): List<BrowseBookEntry> {
        val local = safely { offline.downloadedBooks() }
        val localIds = local.mapTo(HashSet()) { it.id }
        return local + safely { shelves?.downloadedBooks() }.filter { it.id !in localIds }
    }

    private fun <T> safely(read: () -> List<T>?): List<T> = runCatching(read).getOrNull() ?: emptyList()
}

/**
 * What the media-browser service answers (FND-00466), kept free of `android.*` types so the
 * service's `onLoadChildren`/`onSearch`/play-from-id paths are JVM-testable; the service only
 * maps [BrowseItem]s onto `MediaBrowserCompat.MediaItem`s. Rebuilds the [BrowseTree] on every
 * root load (a new browse session, or a `notifyChildrenChanged`) so finished downloads appear;
 * deeper levels reuse the tree that root load built, so ids handed out stay resolvable.
 */
class BrowseCatalog(private val offline: BrowseRepository) {
    @Volatile
    private var shelves: BrowseRepository? = null

    @Volatile
    private var current: BrowseTree? = null

    /** Supplies (or clears) the JS side's cached shelves and rebuilds the tree. */
    fun setShelves(repository: BrowseRepository?) {
        shelves = repository
        refresh()
    }

    fun refresh(): BrowseTree = BrowseTree(OfflineFirstBrowseRepository(offline, shelves)).also { current = it }

    /** The tree the last root load built, building one on first use. */
    fun tree(): BrowseTree = current ?: refresh()

    /** Children of [parentId]: an empty list for a leaf (a playable book) or [BrowseTree.EMPTY_ROOT],
     * null for an id this catalog never handed out (the browser service reports that as an error). */
    fun loadChildren(parentId: String): List<BrowseItem>? {
        if (parentId == BrowseTree.EMPTY_ROOT) return emptyList()
        val tree = if (parentId == BrowseTree.ROOT) refresh() else tree()
        if (parentId != BrowseTree.ROOT && tree.item(parentId) == null) return null
        return tree.children(parentId)
    }

    /** Browse-screen search (Android Auto's search box): playable matches only, like voice search. */
    fun search(query: String): List<BrowseItem> = tree().search(query)
}

/**
 * Who may browse the catalog (FND-00466): this app, the system, and the known Android Auto /
 * Automotive / System UI / Assistant hosts get [BrowseTree.ROOT]; any other caller gets
 * [BrowseTree.EMPTY_ROOT] -- it can connect (and so drive the media session, as any controller
 * can), but sees no library titles. Package names only, no signature pinning: the tree exposes
 * titles of already-known books and never an acquisition action.
 */
object BrowseAccess {
    const val SYSTEM_UID = 1000

    val TRUSTED_PACKAGES = setOf(
        "com.google.android.projection.gearhead", // Android Auto (phone projection, and the DHU)
        "com.android.car.media", // Android Automotive OS media center
        "com.google.android.carassistant", // Assistant on Android Automotive OS
        "com.google.android.googlequicksearchbox", // Google Assistant
        "com.android.systemui" // System UI media controls
    )

    fun rootIdFor(clientPackageName: String, clientUid: Int, ownUid: Int): String =
        if (clientUid == ownUid || clientUid == SYSTEM_UID || clientPackageName in TRUSTED_PACKAGES) {
            BrowseTree.ROOT
        } else {
            BrowseTree.EMPTY_ROOT
        }
}
