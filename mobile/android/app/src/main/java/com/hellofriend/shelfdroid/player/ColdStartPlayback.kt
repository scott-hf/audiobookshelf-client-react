package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.AudioTrack
import com.hellofriend.shelfdroid.data.LocalLibraryItem
import com.hellofriend.shelfdroid.data.PlaybackSession
import com.hellofriend.shelfdroid.data.SessionMetadata
import org.json.JSONObject

/**
 * Android Auto taps on a cold app process (FND-04018): no WebView/bridge exists, so no
 * [PlaybackRequestListener] is installed and the request used to be dropped.
 *
 * - A fully downloaded book plays natively from its local files: [OfflineSessionFactory] builds the
 *   same unsynced `offline:<id>` session the JS offline path builds (`PlayerProvider.loadOfflineTracks`);
 *   the app reconciles progress later through its offline-progress replayer.
 * - A streamed book needs the JS side to resolve an ABS session, so its id is kept in
 *   [PendingPlaybackRequests] and replayed once `AbsAudioPlayer` installs its listener.
 */
object OfflineSessionFactory {
    const val SESSION_PREFIX = "offline:"

    /** A native playback session over [item]'s downloaded files, or null when the manifest is
     * unreadable or partial (a partial download is never played offline, matching the JS rule). */
    fun fromLocalItem(item: LocalLibraryItem, resumeSeconds: Double): PlaybackSession? {
        val manifest = runCatching { JSONObject(item.manifestJson) }.getOrNull() ?: return null
        val raw = manifest.optJSONArray("tracks") ?: return null
        if (raw.length() == 0) return null
        val tracks = ArrayList<AudioTrack>()
        for (i in 0 until raw.length()) {
            val t = raw.optJSONObject(i) ?: return null
            val path = t.optString("path", "").takeIf { it.isNotBlank() } ?: return null
            if (!t.has("trackIndex")) return null
            tracks += AudioTrack(t.getInt("trackIndex"), toLocalUri(path), t.optDouble("duration", 0.0).takeIf { it > 0.0 } ?: 0.0)
        }
        fun text(key: String) = manifest.optString(key, "")
        val cover = text("coverPath")
        return PlaybackSession(
            id = SESSION_PREFIX + item.libraryItemId,
            currentTime = resumeSeconds.coerceAtLeast(0.0),
            audioTracks = tracks.sortedBy { it.index },
            chapters = ChapterNavigator.parseSessionChapters(manifest.optJSONArray("chapters")),
            metadata = SessionMetadata(
                title = text("title"),
                author = text("author"),
                narrator = text("narrator"),
                coverUrl = if (cover.isBlank()) "" else toLocalUri(cover)
            ),
            libraryItemId = item.libraryItemId
        )
    }

    private fun toLocalUri(path: String): String =
        if (path.startsWith("content://") || path.startsWith("file://")) path else "file://$path"
}

/** Holds the latest unplayed Auto request (a tap supersedes an earlier one) until a listener exists.
 * A request older than [maxAgeMs] is dropped: the service process can outlive the Auto drive by
 * hours, and opening the app then must not start a book tapped long ago. */
class PendingPlaybackRequests(
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var mediaId: String? = null
    private var storedAtMs = 0L

    @Synchronized
    fun store(id: String) {
        mediaId = id
        storedAtMs = clock()
    }

    /** Drops the stored id (a later tap started playback natively, so the older one is superseded). */
    @Synchronized
    fun clear() {
        mediaId = null
    }

    /** Returns and clears the stored id, so a request is replayed at most once; null when stale. */
    @Synchronized
    fun take(): String? {
        val id = mediaId ?: return null
        mediaId = null
        return id.takeIf { clock() - storedAtMs <= maxAgeMs }
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 5 * 60_000L
    }
}

class ColdStartPlayback(
    private val pending: PendingPlaybackRequests,
    private val localItem: (libraryItemId: String) -> LocalLibraryItem?,
    private val resumeSeconds: (libraryItemId: String) -> Double,
    private val startNative: (PlaybackSession) -> Unit
) {
    /** For a request that arrived with no listener installed.
     * @return true when it was started natively or stored for replay; false for an unknown or
     * non-playable id. */
    fun handle(tree: BrowseTree, mediaId: String): Boolean {
        val item = tree.item(mediaId) ?: return false
        if (!item.isPlayable) return false
        val bookId = BrowseTree.bookIdFromMediaId(item.mediaId) ?: return false
        val session = localItem(bookId)?.let { OfflineSessionFactory.fromLocalItem(it, resumeSeconds(bookId)) }
        if (session != null) {
            // This tap supersedes an earlier streamed one, which must not be replayed over it later.
            pending.clear()
            startNative(session)
        } else {
            pending.store(item.mediaId)
        }
        return true
    }

    /** Voice search with no listener: plays/stores the best playable match. */
    fun handleSearch(tree: BrowseTree, query: String): Boolean {
        val match = tree.search(query).firstOrNull() ?: return false
        return handle(tree, match.mediaId)
    }

    /** Hands a stored request to the newly installed [listener], once. */
    fun replay(listener: PlaybackRequestListener) {
        pending.take()?.let { listener.onPlaybackRequested(it) }
    }
}
