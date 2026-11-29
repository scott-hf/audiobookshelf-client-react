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
    val chapters: List<SessionChapter> = emptyList()
)
