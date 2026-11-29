import { describe, expect, it } from 'vitest'
import { chapterIndexAt, nextChapterTarget, PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS, previousChapterTarget, resolveChapters } from './chapters'

const BOOK = [
  { id: 2, start: 600, end: 1500, title: 'Three' },
  { id: 0, start: 0, end: 100, title: 'One' },
  { id: 1, start: 100, end: 600, title: 'Two' }
]

describe('resolveChapters', () => {
  it('uses the book chapters, sorted by start, for a single-file m4b', () => {
    const chapters = resolveChapters(BOOK, [{ index: 1, startOffset: 0, duration: 1500 }])
    expect(chapters.map((chapter) => chapter.title)).toEqual(['One', 'Two', 'Three'])
    expect(chapters[2]).toEqual({ start: 600, end: 1500, title: 'Three' })
  })

  it('prefers the book chapters over audio files for a multi-file book', () => {
    const chapters = resolveChapters(BOOK, [
      { index: 1, startOffset: 0, duration: 750 },
      { index: 2, startOffset: 750, duration: 750 }
    ])
    expect(chapters.map((chapter) => chapter.start)).toEqual([0, 100, 600])
  })

  it('falls back to one chapter per audio file, in file order, when a multi-file book has none', () => {
    const chapters = resolveChapters(
      [],
      [
        { index: 2, startOffset: 300, duration: 200 },
        { index: 1, startOffset: 0, duration: 300 },
        { index: 3, startOffset: 500, duration: 100 }
      ]
    )
    expect(chapters).toEqual([
      { start: 0, end: 300, title: '' },
      { start: 300, end: 500, title: '' },
      { start: 500, end: 600, title: '' }
    ])
  })

  it('derives file offsets from durations when a download manifest gives none', () => {
    const chapters = resolveChapters(undefined, [
      { index: 0, duration: 120.5 },
      { index: 1, duration: 60 }
    ])
    expect(chapters.map((chapter) => [chapter.start, chapter.end])).toEqual([
      [0, 120.5],
      [120.5, 180.5]
    ])
  })

  it('has nothing to navigate for a single-file book without chapters', () => {
    expect(resolveChapters(null, [{ index: 1, startOffset: 0, duration: 3600 }])).toEqual([])
  })

  it('stops at an audio file of unknown length instead of inventing later positions', () => {
    const chapters = resolveChapters(null, [
      { index: 0, duration: 100 },
      { index: 1, duration: 100 },
      { index: 2, duration: 0 },
      { index: 3, duration: 100 }
    ])
    expect(chapters.map((chapter) => chapter.start)).toEqual([0, 100])
  })

  it('drops malformed chapters', () => {
    const chapters = resolveChapters(
      [
        { start: 0, end: 100, title: 'Good' },
        { start: Number.NaN, end: 200, title: 'NaN' },
        { start: 300, end: 300, title: 'Empty' }
      ],
      []
    )
    expect(chapters.map((chapter) => chapter.title)).toEqual(['Good'])
  })
})

describe('chapter navigation', () => {
  const chapters = resolveChapters(BOOK, [])

  it('finds the chapter playing at a position', () => {
    expect(chapterIndexAt(chapters, 0)).toBe(0)
    expect(chapterIndexAt(chapters, 99.5)).toBe(0)
    expect(chapterIndexAt(chapters, 100)).toBe(1)
    expect(chapterIndexAt(chapters, 1499)).toBe(2)
    expect(chapterIndexAt([], 10)).toBe(-1)
  })

  it('counts a position a few milliseconds short of a chapter start as inside it', () => {
    // A seek truncates to whole ms; 'next' from here must move on, not land on chapter 3 again.
    expect(chapterIndexAt(chapters, 599.999)).toBe(2)
    expect(nextChapterTarget(chapters, 599.999)).toBeNull()
  })

  it('next goes to the start of the following chapter and has no target in the last one', () => {
    expect(nextChapterTarget(chapters, 0)).toBe(100)
    expect(nextChapterTarget(chapters, 250)).toBe(600)
    expect(nextChapterTarget(chapters, 900)).toBeNull()
    expect(nextChapterTarget([], 10)).toBeNull()
  })

  it('previous restarts the current chapter once past the threshold', () => {
    expect(previousChapterTarget(chapters, 600 + PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS + 0.5)).toBe(600)
    expect(previousChapterTarget(chapters, 1200)).toBe(600)
  })

  it('previous goes to the previous chapter right after a chapter starts', () => {
    expect(previousChapterTarget(chapters, 600)).toBe(100)
    expect(previousChapterTarget(chapters, 600 + PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS)).toBe(100)
  })

  it('previous in the first chapter goes back to its start', () => {
    expect(previousChapterTarget(chapters, 1)).toBe(0)
    expect(previousChapterTarget(chapters, 50)).toBe(0)
    expect(previousChapterTarget([], 50)).toBeNull()
  })
})
