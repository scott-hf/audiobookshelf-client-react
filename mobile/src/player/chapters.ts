/**
 * Chapter navigation for the player: what "previous track" and "next track" mean.
 *
 * A "track" is a CHAPTER, for every book. Nearly every book on the server is a single m4b with
 * embedded chapters, where an audio-file "track" would be the whole book and skipping it would be
 * meaningless. Multi-file books get chapters from the server too, and those are in whole-book time,
 * the same timeline the player reports (the native player maps it across the files). This matches the
 * official Audiobookshelf apps, whose skip buttons are previous/next chapter.
 *
 * Fallback: a multi-file book with no chapter list gets one chapter per audio file (in file order),
 * the same mapping as the server's "Set chapters from tracks". A single-file book without chapters
 * has nothing to skip between, so both directions report no target.
 *
 * Everything here is in seconds of whole-book time.
 */

export interface PlayerChapter {
  start: number
  end: number
  /** Empty when the source had no title (e.g. a chapter made from an audio file). */
  title: string
}

/** A chapter as the server or a download manifest gives it. Extra fields are ignored. */
export interface ChapterSource {
  start: number
  end: number
  title?: string | null
}

/** An audio file of the book, as the expanded item's `media.tracks` or a download manifest lists it. */
export interface TrackSource {
  index: number
  duration: number
  /** Whole-book start of this file. The server sends it; a download manifest does not, so it is
   * derived from the earlier files' durations when absent. */
  startOffset?: number | null
}

/** Pressing previous within this many seconds of a chapter's start goes to the previous chapter;
 * any later, it restarts the current one. The usual media-player convention, and the one the
 * Audiobookshelf players use. */
export const PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS = 3

/** Positions this close BEFORE a chapter's start count as inside it. A seek lands on whole
 * milliseconds (the native side truncates), so a chapter starting at 8066.9995 s is reported at
 * 8066.999 s right after skipping to it; without this, "next" from there would compute the same
 * chapter again and the button would appear to do nothing. */
const START_TOLERANCE_SECONDS = 0.25

function isUsableChapter(chapter: ChapterSource): boolean {
  return Number.isFinite(chapter.start) && Number.isFinite(chapter.end) && chapter.start >= 0 && chapter.end > chapter.start
}

/** The chapter list the player navigates by: the book's own chapters when it has any, otherwise one
 * per audio file for a multi-file book, otherwise none. Always sorted by start. */
export function resolveChapters(chapters: readonly ChapterSource[] | null | undefined, tracks: readonly TrackSource[] | null | undefined): PlayerChapter[] {
  const own = (chapters ?? []).filter(isUsableChapter)
  if (own.length > 0) {
    return own.map((chapter) => ({ start: chapter.start, end: chapter.end, title: chapter.title ?? '' })).sort((a, b) => a.start - b.start)
  }

  const files = [...(tracks ?? [])].sort((a, b) => a.index - b.index)
  if (files.length < 2) return []
  const fromFiles: PlayerChapter[] = []
  let offset = 0
  for (const file of files) {
    const start = typeof file.startOffset === 'number' && Number.isFinite(file.startOffset) ? file.startOffset : offset
    const duration = Number.isFinite(file.duration) && file.duration > 0 ? file.duration : 0
    offset = start + duration
    // A file of unknown length cannot be placed on the timeline after it, so stop there rather
    // than invent positions: skipping would land in the wrong place.
    if (duration === 0) break
    fromFiles.push({ start, end: start + duration, title: '' })
  }
  return fromFiles.length > 1 ? fromFiles : []
}

/** Index of the chapter playing at `time`, or -1 when there are no chapters or `time` is before
 * the first one. */
export function chapterIndexAt(chapters: readonly PlayerChapter[], time: number): number {
  let found = -1
  for (let index = 0; index < chapters.length; index++) {
    if (chapters[index].start <= time + START_TOLERANCE_SECONDS) found = index
    else break
  }
  return found
}

/** Where "previous" goes from `time`: the start of the current chapter once more than
 * PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS into it, else the start of the previous chapter (the
 * first chapter just restarts). Null when there are no chapters. */
export function previousChapterTarget(chapters: readonly PlayerChapter[], time: number): number | null {
  if (chapters.length === 0) return null
  const index = chapterIndexAt(chapters, time)
  if (index < 0) return chapters[0].start
  const current = chapters[index]
  if (time - current.start > PREVIOUS_RESTARTS_CHAPTER_AFTER_SECONDS || index === 0) return current.start
  return chapters[index - 1].start
}

/** Where "next" goes from `time`: the start of the following chapter. Null in the last chapter
 * (there is no next track) or when there are no chapters. */
export function nextChapterTarget(chapters: readonly PlayerChapter[], time: number): number | null {
  if (chapters.length === 0) return null
  const index = chapterIndexAt(chapters, time)
  const next = chapters[index + 1]
  return next ? next.start : null
}
