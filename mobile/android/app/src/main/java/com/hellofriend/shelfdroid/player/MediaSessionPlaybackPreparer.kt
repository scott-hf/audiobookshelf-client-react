package com.hellofriend.shelfdroid.player

/**
 * Resolves an Android Auto media-browser prepare/play request (by media id, or free-text voice
 * search) against a [BrowseTree] (WI-1496 t900 Task 1).
 *
 * Adapted from the donor app's `MediaSessionConnector`-based `MediaSessionPlaybackPreparer.kt` --
 * this repo has no `exoplayer-mediasession` extension, so this class does not implement
 * `MediaSessionConnector.PlaybackPreparer`; it is a plain resolver. [MediaSessionCallback]'s
 * `onPlayFromMediaId`/`onPlayFromSearch` reach it through
 * [PlayerNotificationService.preparePlaybackFromMediaId]/[PlayerNotificationService.preparePlaybackFromSearch],
 * over the same [BrowseCatalog] tree the service's media-browser `onLoadChildren` serves (FND-00466).
 *
 * [PlayerNotificationService] never resolves its own catalog (see that class's doc note: it
 * accepts exactly one already-resolved `PlaybackSession` per `load()` call) -- so a resolved
 * request here is handed to [listener] rather than played directly. The JS side (Capacitor
 * plugin bridge) owns the actual ABS session-resolution + `load()` call, exactly like every
 * other play action; this preparer's job stops at "which already-known/cached mediaId was
 * meant", never acquisition/download-initiation.
 */
fun interface PlaybackRequestListener {
    fun onPlaybackRequested(mediaId: String)
}

/**
 * The production [PlaybackRequestListener] (FND-00466 follow-up): `AbsAudioPlayer` installs one on
 * the bound service and [emit]s each resolved book as the plugin's [EVENT] event, which
 * `PlayerProvider` turns into its ordinary `play(libraryItemId)` (offline-first, same as a tap in
 * the app). A resolved id that is not a book ([BrowseTree.bookIdFromMediaId] null) is dropped.
 */
class PlayRequestForwarder(
    private val emit: (libraryItemId: String, mediaId: String) -> Unit
) : PlaybackRequestListener {
    override fun onPlaybackRequested(mediaId: String) {
        val libraryItemId = BrowseTree.bookIdFromMediaId(mediaId) ?: return
        emit(libraryItemId, mediaId)
    }

    companion object {
        /** Capacitor listener event name; the TS side is `AbsAudioPlayerPlugin.addListener('playRequested')`. */
        const val EVENT = "playRequested"
    }
}

class MediaSessionPlaybackPreparer(
    private val browseTree: BrowseTree,
    private val listener: PlaybackRequestListener
) {
    /** @return true if [mediaId] resolved to a playable item and [listener] was notified. */
    fun onPrepareFromMediaId(mediaId: String): Boolean {
        val item = browseTree.item(mediaId) ?: return false
        if (!item.isPlayable) return false
        listener.onPlaybackRequested(item.mediaId)
        return true
    }

    /** Normalizes [query] via [BrowseTree.search] and prepares the best (first) playable match,
     * if any. @return true if a match was found and [listener] was notified. */
    fun onPrepareFromSearch(query: String): Boolean {
        val match = browseTree.search(query).firstOrNull() ?: return false
        listener.onPlaybackRequested(match.mediaId)
        return true
    }
}
