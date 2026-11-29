package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.SessionChapter
import org.json.JSONArray

/** A chapter on the whole-book timeline, in milliseconds. [title] is blank for the per-file
 * fallback spans, which have no name of their own. */
data class ChapterSpan(val startMs: Long, val endMs: Long, val title: String = "")

/**
 * What "previous track" / "next track" mean natively: a "track" is a CHAPTER, for every book
 * (Kotlin mirror of `mobile/src/player/chapters.ts`, which the in-app buttons use, so the
 * notification, lock screen, headset buttons and the web UI all skip identically).
 *
 * All positions are WHOLE-BOOK milliseconds, the same timeline [TrackTimeline] maps onto the
 * per-file ExoPlayer windows; a target returned here is handed to `seekTo`, which lands it in the
 * right file. Free of `android.*`/ExoPlayer types so it is JVM-unit-testable.
 */
class ChapterNavigator(chapters: List<ChapterSpan>) {
    private val chapters: List<ChapterSpan> = chapters.sortedBy { it.startMs }

    val isEmpty: Boolean get() = chapters.isEmpty()
    val size: Int get() = chapters.size

    /** Index of the chapter playing at [positionMs], or -1 when there are none or the position is
     * before the first. A position within [START_TOLERANCE_MS] BEFORE a chapter's start counts as
     * inside it, so skipping to a chapter start that rounded down by a millisecond or two does not
     * make "next" compute the same chapter again. */
    fun indexAt(positionMs: Long): Int {
        var found = -1
        for (i in chapters.indices) {
            if (chapters[i].startMs <= positionMs + START_TOLERANCE_MS) found = i else break
        }
        return found
    }

    /** The chapter playing at [positionMs] (same rules as [indexAt]), or null when there are none or
     * the position is before the first. */
    fun spanAt(positionMs: Long): ChapterSpan? = chapters.getOrNull(indexAt(positionMs))

    /** Where "previous" goes: the start of the current chapter once more than
     * [PREVIOUS_RESTARTS_AFTER_MS] into it, else the previous chapter's start (the first chapter
     * just restarts). Null when there are no chapters. */
    fun previousTargetMs(positionMs: Long): Long? {
        if (chapters.isEmpty()) return null
        val index = indexAt(positionMs)
        if (index < 0) return chapters[0].startMs
        val current = chapters[index]
        if (positionMs - current.startMs > PREVIOUS_RESTARTS_AFTER_MS || index == 0) return current.startMs
        return chapters[index - 1].startMs
    }

    /** Where "next" goes: the next chapter's start. Null in the last chapter or with no chapters. */
    fun nextTargetMs(positionMs: Long): Long? {
        if (chapters.isEmpty()) return null
        return chapters.getOrNull(indexAt(positionMs) + 1)?.startMs
    }

    companion object {
        /** Mirrors `PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS` in chapters.ts. */
        const val PREVIOUS_RESTARTS_AFTER_MS = 3_000L

        /** Mirrors `START_TOLERANCE_SECONDS` in chapters.ts. */
        const val START_TOLERANCE_MS = 250L

        /** The session's own chapters when it has any usable ones; otherwise, for a multi-file book,
         * one chapter per audio file (the server's "Set chapters from tracks"), stopping at the first
         * file of unknown length since nothing after it can be placed; otherwise none. */
        fun resolve(sessionChapters: List<SessionChapter>, timeline: TrackTimeline): ChapterNavigator {
            val own = sessionChapters
                .filter { it.start.isFinite() && it.end.isFinite() && it.start >= 0 && it.end > it.start }
                .map { ChapterSpan(Math.round(it.start * 1000), Math.round(it.end * 1000), it.title) }
            if (own.isNotEmpty()) return ChapterNavigator(own)

            if (timeline.trackCount < 2) return ChapterNavigator(emptyList())
            val fromFiles = ArrayList<ChapterSpan>()
            for (i in 0 until timeline.trackCount) {
                val duration = timeline.durationMs(i)
                if (duration <= 0) break
                val start = timeline.startMs(i)
                fromFiles.add(ChapterSpan(start, start + duration))
            }
            return ChapterNavigator(if (fromFiles.size > 1) fromFiles else emptyList())
        }

        /** Reads the session JSON's optional `chapters` array (`[{start,end,title}]`, seconds).
         * Missing or malformed entries are skipped. */
        fun parseSessionChapters(array: JSONArray?): List<SessionChapter> {
            if (array == null) return emptyList()
            val out = ArrayList<SessionChapter>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (!obj.has("start") || !obj.has("end")) continue
                val start = obj.optDouble("start", Double.NaN)
                val end = obj.optDouble("end", Double.NaN)
                if (start.isNaN() || end.isNaN()) continue
                out.add(SessionChapter(start, end, obj.optString("title", "")))
            }
            return out
        }
    }
}
