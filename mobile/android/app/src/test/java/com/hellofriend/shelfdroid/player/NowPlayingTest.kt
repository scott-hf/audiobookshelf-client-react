package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.SessionChapter
import com.hellofriend.shelfdroid.data.SessionMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NowPlayingTest {
    private val single = TrackTimeline(listOf(3_600_000L))
    private val threeFiles = TrackTimeline(listOf(10_000L, 20_000L, 30_000L))

    // Chapters at 0, 100 s and 200 s of a single 300 s file.
    private val titled = ChapterNavigator.resolve(
        listOf(
            SessionChapter(0.0, 100.0, "Opening Credits"),
            SessionChapter(100.0, 200.0, "The Road"),
            SessionChapter(200.0, 300.0, "Home")
        ),
        single
    )
    private val meta = SessionMetadata(title = "The Hobbit", author = "J.R.R. Tolkien", coverUrl = "/api/items/x/cover")
    private val noChapters = ChapterNavigator.resolve(emptyList(), single)

    @Test
    fun theBookTitleFallsBackWhenBlank() {
        assertEquals("The Hobbit", NowPlaying.describe(meta, titled, 0L, 1L).bookTitle)
        assertEquals(FALLBACK_BOOK_TITLE, NowPlaying.describe(SessionMetadata(), titled, 0L, 1L).bookTitle)
        assertEquals(FALLBACK_BOOK_TITLE, NowPlaying.describe(SessionMetadata(title = "   "), titled, 0L, 1L).bookTitle)
    }

    @Test
    fun theAuthorPassesThroughAndMayBeBlank() {
        assertEquals("J.R.R. Tolkien", NowPlaying.describe(meta, titled, 0L, 1L).author)
        assertEquals("", NowPlaying.describe(SessionMetadata(title = "T"), titled, 0L, 1L).author)
    }

    @Test
    fun theChapterTitleFollowsThePositionInsideEachChapter() {
        assertEquals("Opening Credits", NowPlaying.describe(meta, titled, 0L, 1L).chapterTitle)
        assertEquals("Opening Credits", NowPlaying.describe(meta, titled, 99_000L, 1L).chapterTitle)
        assertEquals("The Road", NowPlaying.describe(meta, titled, 100_000L, 1L).chapterTitle)
        assertEquals("The Road", NowPlaying.describe(meta, titled, 150_000L, 1L).chapterTitle)
        assertEquals("Home", NowPlaying.describe(meta, titled, 250_000L, 1L).chapterTitle)
        assertEquals("Home", NowPlaying.describe(meta, titled, 9_999_999L, 1L).chapterTitle)
    }

    @Test
    fun beforeTheFirstChapterThereIsNoChapterTitleAndTheIndexIsMinusOne() {
        val late = ChapterNavigator.resolve(
            listOf(SessionChapter(30.0, 90.0, "First"), SessionChapter(90.0, 150.0, "Second")),
            single
        )
        val info = NowPlaying.describe(meta, late, 5_000L, 1L)
        assertNull(info.chapterTitle)
        assertEquals(-1, info.chapterIndex)
        assertEquals(2, info.chapterCount)
        assertEquals("The Hobbit", info.contentTitle)
    }

    @Test
    fun untitledPerFileFallbackSpansAreNumbered() {
        val perFile = ChapterNavigator.resolve(emptyList(), threeFiles)
        assertEquals("Chapter 1", NowPlaying.describe(meta, perFile, 5_000L, 60_000L).chapterTitle)
        assertEquals("Chapter 2", NowPlaying.describe(meta, perFile, 15_000L, 60_000L).chapterTitle)
        assertEquals("Chapter 3", NowPlaying.describe(meta, perFile, 45_000L, 60_000L).chapterTitle)
    }

    @Test
    fun anUntitledSessionChapterIsNumberedToo() {
        val book = ChapterNavigator.resolve(listOf(SessionChapter(0.0, 100.0, ""), SessionChapter(100.0, 200.0, "  ")), single)
        assertEquals("Chapter 2", NowPlaying.describe(meta, book, 150_000L, 1L).chapterTitle)
    }

    @Test
    fun aBookWithoutChaptersHasNoChapterAtAll() {
        val info = NowPlaying.describe(meta, noChapters, 5_000L, 1L)
        assertNull(info.chapterTitle)
        assertEquals(-1, info.chapterIndex)
        assertEquals(0, info.chapterCount)
    }

    @Test
    fun chapterIndexCountAndDurationPassThrough() {
        val info = NowPlaying.describe(meta, titled, 150_000L, 12_345L)
        assertEquals(1, info.chapterIndex)
        assertEquals(3, info.chapterCount)
        assertEquals(12_345L, info.durationMs)
    }

    @Test
    fun aChapterAndAnAuthorShowChapterThenAuthorThenBook() {
        val info = NowPlaying.describe(meta, titled, 150_000L, 1L)
        assertEquals("The Road", info.contentTitle)
        assertEquals("J.R.R. Tolkien", info.contentText)
        assertEquals("The Hobbit", info.subText)
    }

    @Test
    fun aChapterWithoutAnAuthorMovesTheBookTitleToTheSecondLine() {
        val info = NowPlaying.describe(SessionMetadata(title = "The Hobbit"), titled, 150_000L, 1L)
        assertEquals("The Road", info.contentTitle)
        assertEquals("The Hobbit", info.contentText)
        assertNull(info.subText)
    }

    @Test
    fun noChapterWithAnAuthorShowsBookThenAuthor() {
        val info = NowPlaying.describe(meta, noChapters, 5_000L, 1L)
        assertEquals("The Hobbit", info.contentTitle)
        assertEquals("J.R.R. Tolkien", info.contentText)
        assertNull(info.subText)
    }

    @Test
    fun noChapterAndNoAuthorShowsOnlyTheBookTitle() {
        val info = NowPlaying.describe(SessionMetadata(title = "The Hobbit"), noChapters, 5_000L, 1L)
        assertEquals("The Hobbit", info.contentTitle)
        assertEquals("", info.contentText)
        assertNull(info.subText)
    }

    @Test
    fun aBlankAuthorCountsAsNoAuthor() {
        val info = NowPlaying.describe(SessionMetadata(title = "The Hobbit", author = "  "), titled, 150_000L, 1L)
        assertEquals("The Hobbit", info.contentText)
        assertNull(info.subText)
    }

    @Test
    fun aBlankCoverUrlBecomesNullAndARealOneIsKept() {
        assertNull(NowPlaying.describe(SessionMetadata(title = "T"), titled, 0L, 1L).coverUrl)
        assertNull(NowPlaying.describe(SessionMetadata(coverUrl = "   "), titled, 0L, 1L).coverUrl)
        assertEquals("/api/items/x/cover", NowPlaying.describe(meta, titled, 0L, 1L).coverUrl)
    }
}
