package com.hellofriend.shelfdroid.player

import com.hellofriend.shelfdroid.data.SessionChapter
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterNavigatorTest {
    private val single = TrackTimeline(listOf(3_600_000L))
    private val threeFiles = TrackTimeline(listOf(10_000L, 20_000L, 30_000L))

    // Chapters at 0, 100 s and 200 s of a single 300 s file.
    private val chapters = listOf(
        SessionChapter(0.0, 100.0, "One"),
        SessionChapter(100.0, 200.0, "Two"),
        SessionChapter(200.0, 300.0, "Three")
    )
    private val nav = ChapterNavigator.resolve(chapters, single)

    @Test
    fun nextGoesToTheFollowingChapterStart() {
        assertEquals(100_000L, nav.nextTargetMs(0L))
        assertEquals(200_000L, nav.nextTargetMs(150_000L))
    }

    @Test
    fun nextInTheLastChapterHasNoTarget() {
        assertNull(nav.nextTargetMs(250_000L))
        assertNull(nav.nextTargetMs(9_999_999L))
    }

    @Test
    fun previousRestartsTheChapterWhenPastTheThresholdElseGoesBack() {
        assertEquals(100_000L, nav.previousTargetMs(150_000L)) // 50 s in: restart
        assertEquals(100_000L, nav.previousTargetMs(103_001L)) // just past 3 s: restart
        assertEquals(0L, nav.previousTargetMs(102_000L)) // 2 s in: previous chapter
        assertEquals(100_000L, nav.previousTargetMs(203_000L)) // exactly 3 s: previous chapter
    }

    @Test
    fun previousInTheFirstChapterRestartsIt() {
        assertEquals(0L, nav.previousTargetMs(1_000L))
        assertEquals(0L, nav.previousTargetMs(50_000L))
    }

    @Test
    fun aPositionJustBeforeAChapterStartCountsAsInsideIt() {
        // A skip to 100.0 s lands at 99.999 s after the player rounds; next must advance, not repeat.
        assertEquals(1, nav.indexAt(99_999L))
        assertEquals(200_000L, nav.nextTargetMs(99_999L))
        assertEquals(0, nav.indexAt(99_000L))
    }

    @Test
    fun beforeTheFirstChapterPreviousGoesToItsStart() {
        val late = ChapterNavigator.resolve(listOf(SessionChapter(30.0, 90.0), SessionChapter(90.0, 150.0)), single)
        assertEquals(-1, late.indexAt(0L))
        assertEquals(30_000L, late.previousTargetMs(0L))
        assertEquals(30_000L, late.nextTargetMs(0L))
    }

    @Test
    fun noChaptersAndASingleFileMeansNoTargets() {
        val none = ChapterNavigator.resolve(emptyList(), single)
        assertTrue(none.isEmpty)
        assertNull(none.nextTargetMs(5_000L))
        assertNull(none.previousTargetMs(5_000L))
    }

    @Test
    fun unusableChaptersAreIgnored() {
        val bad = listOf(SessionChapter(10.0, 10.0), SessionChapter(-5.0, 5.0), SessionChapter(Double.NaN, 5.0))
        assertTrue(ChapterNavigator.resolve(bad, single).isEmpty)
    }

    @Test
    fun unsortedChaptersAreOrderedByStart() {
        val shuffled = ChapterNavigator.resolve(listOf(chapters[2], chapters[0], chapters[1]), single)
        assertEquals(100_000L, shuffled.nextTargetMs(0L))
    }

    @Test
    fun aMultiFileBookWithoutChaptersGetsOnePerFile() {
        val perFile = ChapterNavigator.resolve(emptyList(), threeFiles)
        assertEquals(3, perFile.size)
        assertEquals(10_000L, perFile.nextTargetMs(5_000L))
        assertEquals(30_000L, perFile.nextTargetMs(15_000L))
        assertNull(perFile.nextTargetMs(45_000L))
        assertEquals(10_000L, perFile.previousTargetMs(32_000L))
    }

    @Test
    fun aPerFileTargetSeeksIntoTheNextFileAtOffsetZero() {
        val perFile = ChapterNavigator.resolve(emptyList(), threeFiles)
        val target = perFile.nextTargetMs(5_000L)!!
        assertEquals(Pair(1, 0L), threeFiles.locate(target))
    }

    @Test
    fun aMultiFileBookWithChaptersUsesThemAcrossFileBoundaries() {
        // Chapter two starts 5 s into the second file (whole-book 15 s).
        val book = ChapterNavigator.resolve(listOf(SessionChapter(0.0, 15.0), SessionChapter(15.0, 60.0)), threeFiles)
        assertEquals(2, book.size)
        val target = book.nextTargetMs(2_000L)!!
        assertEquals(15_000L, target)
        assertEquals(Pair(1, 5_000L), threeFiles.locate(target))
    }

    @Test
    fun perFileFallbackStopsAtTheFirstFileOfUnknownLength() {
        val partial = ChapterNavigator.resolve(emptyList(), TrackTimeline(listOf(10_000L, 20_000L, 0L, 30_000L)))
        assertEquals(2, partial.size)
        assertNull(partial.nextTargetMs(15_000L))
        // Only one known file means nothing to skip between.
        assertTrue(ChapterNavigator.resolve(emptyList(), TrackTimeline(listOf(10_000L, 0L))).isEmpty)
    }

    @Test
    fun chapterSecondsRoundToWholeMilliseconds() {
        val rounded = ChapterNavigator.resolve(listOf(SessionChapter(0.0, 8066.9996), SessionChapter(8066.9996, 9000.0)), single)
        assertEquals(8_067_000L, rounded.nextTargetMs(0L)) // 8066.9996 s rounds to 8067.000 s
    }

    @Test
    fun resolveCarriesTheSessionChapterTitlesIntoTheSpans() {
        assertEquals(ChapterSpan(0L, 100_000L, "One"), nav.spanAt(0L))
        assertEquals("Two", nav.spanAt(150_000L)?.title)
        assertEquals(ChapterSpan(200_000L, 300_000L, "Three"), nav.spanAt(250_000L))
    }

    @Test
    fun spanAtUsesTheSameLookupAsIndexAt() {
        // Inside the start tolerance, just before chapter two, counts as chapter two.
        assertEquals("Two", nav.spanAt(99_999L)?.title)
        assertEquals("One", nav.spanAt(99_000L)?.title)
        val late = ChapterNavigator.resolve(listOf(SessionChapter(30.0, 90.0, "Late")), single)
        assertNull(late.spanAt(0L))
        assertNull(ChapterNavigator.resolve(emptyList(), single).spanAt(5_000L))
    }

    @Test
    fun theUnsortedChapterTitlesStayWithTheirTimes() {
        val shuffled = ChapterNavigator.resolve(listOf(chapters[2], chapters[0], chapters[1]), single)
        assertEquals("One", shuffled.spanAt(0L)?.title)
        assertEquals("Three", shuffled.spanAt(250_000L)?.title)
    }

    @Test
    fun theUntitledSpanFromASessionChapterIsBlank() {
        val book = ChapterNavigator.resolve(listOf(SessionChapter(0.0, 60.0), SessionChapter(60.0, 120.0)), single)
        assertEquals("", book.spanAt(0L)?.title)
    }

    @Test
    fun thePerFileFallbackSpansHaveNoTitles() {
        val perFile = ChapterNavigator.resolve(emptyList(), threeFiles)
        assertEquals(ChapterSpan(0L, 10_000L, ""), perFile.spanAt(5_000L))
        assertEquals("", perFile.spanAt(15_000L)?.title)
        assertEquals("", perFile.spanAt(45_000L)?.title)
    }

    @Test
    fun parseSessionChaptersReadsTheJsonArrayAndSkipsBadEntries() {
        val array = JSONArray(
            """[{"id":0,"start":0,"end":60.5,"title":"One"},{"start":60.5,"end":120},{"title":"no times"},"junk",{"start":"x","end":1}]"""
        )
        val parsed = ChapterNavigator.parseSessionChapters(array)
        assertEquals(2, parsed.size)
        assertEquals(SessionChapter(0.0, 60.5, "One"), parsed[0])
        assertEquals(SessionChapter(60.5, 120.0, ""), parsed[1])
        assertTrue(ChapterNavigator.parseSessionChapters(null).isEmpty())
    }
}
