package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.SessionMetadata

/** Shown when the JS side sent no title, so the notification and lock screen are never blank. */
const val FALLBACK_BOOK_TITLE = "Audiobook"

/**
 * Everything the notification, lock screen and media session display about what is playing right
 * now, already resolved against the book's chapters. Free of `android.*`/ExoPlayer types so the
 * mapping is JVM-unit-testable; [mediaMetadataFrom] and the notification's description adapter are
 * the thin Android-facing consumers.
 *
 * [chapterIndex] is 0-based and -1 for none (no chapters, or before the first one).
 */
data class NowPlayingInfo(
    val bookTitle: String,
    val author: String,
    val chapterTitle: String?,
    val chapterIndex: Int,
    val chapterCount: Int,
    val durationMs: Long,
    val coverUrl: String?
) {
    /** The chapter when there is one, so a skip visibly changes the line users watch; else the book. */
    val contentTitle: String get() = chapterTitle ?: bookTitle

    /** The author when known. With no author and a chapter on the title line, the book title moves
     * down here rather than leaving the second line empty. */
    val contentText: String
        get() = when {
            author.isNotBlank() -> author
            chapterTitle != null -> bookTitle
            else -> ""
        }

    /** The book title as a third line, only when it is not already shown as [contentText] (that is,
     * a chapter is the title line AND the author took the second one). */
    val subText: String? get() = if (chapterTitle != null && author.isNotBlank()) bookTitle else null
}

object NowPlaying {
    /** [positionMs] is WHOLE-BOOK time, the timeline [chapters] is built on. */
    fun describe(metadata: SessionMetadata, chapters: ChapterNavigator, positionMs: Long, durationMs: Long): NowPlayingInfo {
        val span = chapters.spanAt(positionMs)
        val index = chapters.indexAt(positionMs)
        // A per-file fallback span has no title of its own; a numbered name still beats showing
        // the book title twice. Before the first chapter there is nothing to name.
        val chapterTitle = when {
            span == null -> null
            span.title.isNotBlank() -> span.title
            else -> "Chapter ${index + 1}"
        }
        return NowPlayingInfo(
            bookTitle = metadata.title.ifBlank { FALLBACK_BOOK_TITLE },
            author = metadata.author,
            chapterTitle = chapterTitle,
            chapterIndex = index,
            chapterCount = chapters.size,
            durationMs = durationMs,
            coverUrl = metadata.coverUrl.takeIf { it.isNotBlank() }
        )
    }
}
