package com.hellofriend.shelfdroid.data

/** Mirrors the TS `AbsPlaybackSession.audioTracks` shape (mobile/src/types/abs.ts) that the
 * JS side already resolves via `AbsClient.startSession` -- the native plugin receives it
 * pre-resolved through `AbsAudioPlayerLoadOptions.session` (Task 1), never fetches it itself. */
data class AudioTrack(
    val index: Int,
    val contentUrl: String,
    val duration: Double
)

/** One chapter of the book in WHOLE-BOOK seconds (the server's / download manifest's own units),
 * as carried by the session JSON's optional `chapters` array. */
data class SessionChapter(
    val start: Double,
    val end: Double,
    val title: String = ""
)

/** What the notification, lock screen and media session show for the loaded book. Supplied by the
 * JS side beside the session (the `metadata` argument of the Capacitor `load` call), not part of
 * the ABS session JSON itself. Every field may be blank: a missing title/author/cover degrades the
 * display, it never blocks playback. [coverUrl] is as the JS side sent it -- an absolute
 * `http(s)://` URL, a `file://`/`content://` URI, or a server-relative path the service resolves. */
data class SessionMetadata(
    val title: String = "",
    val author: String = "",
    val narrator: String = "",
    val coverUrl: String = ""
)

/** Minimal native session model: WI-1496 t700 milestone deliberately strips the donor's
 * database/downloader/local-item/podcast fields (out of scope per the plan's Task 2 stripping
 * instruction) -- only what's needed to build an ExoPlayer media source and report progress. */
data class PlaybackSession(
    val id: String,
    val currentTime: Double,
    val audioTracks: List<AudioTrack>,
    /** The book's chapters (whole-book seconds), empty when the session carries none. Previous/next
     * "track" in the notification and media session means previous/next CHAPTER; see
     * [com.hellofriend.shelfdroid.player.ChapterNavigator]. */
    val chapters: List<SessionChapter> = emptyList(),
    /** Title/author/cover for the notification and media session; blank when JS sent none. */
    val metadata: SessionMetadata = SessionMetadata(),
    /** The ABS library item this session plays; blank when JS sent none (older callers). Lets a
     * cold start match a recovered position to the item the user re-opens. */
    val libraryItemId: String = ""
)
