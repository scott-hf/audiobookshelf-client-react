/**
 * Maps between per-file positions and the whole-book time the Audiobookshelf server uses.
 *
 * A multi-file book is one continuous timeline to everyone outside the playback backend: the
 * server's progress, the chapter list (`chapters.ts`) and the player UI are all in whole-book
 * seconds. The backend, however, plays one file at a time. This module is the translation layer
 * for the HTML `<audio>` backend; the native Android player has the same logic in
 * `mobile/android/.../player/TrackTimeline.kt` (milliseconds there, seconds here), and the two
 * must agree or the two backends would write incompatible progress for the same book.
 *
 * Unknown durations: a track whose duration is 0 or non-finite contributes zero length. A
 * zero-length track in the middle is skipped by `locate` (a seek never lands in it); a zero-length
 * LAST track is treated as open-ended.
 *
 * A timeline of 0 or 1 tracks is pure pass-through, so single-file books behave exactly as they
 * did before this module existed.
 */

export interface TrackLocation {
  /** Index into the timeline's track list. */
  index: number
  /** Offset in seconds inside that track. */
  offset: number
}

export interface TrackTimeline {
  readonly trackCount: number
  /** Sum of the known track durations (unknown tracks add nothing). */
  readonly totalDuration: number
  /** True when at least one track has no known duration, so `totalDuration` may be too short. */
  readonly hasUnknownDuration: boolean
  /** Whole-book offset of track `index`'s first sample (0 for an empty timeline; clamped). */
  start(index: number): number
  /** Known duration of track `index`, 0 when unknown or out of range. */
  trackDuration(index: number): number
  /** Whole-book position of `positionInTrack` inside track `index`. An out-of-range index is
   * clamped to the nearest track; an empty timeline returns the position unchanged. */
  toGlobal(index: number, positionInTrack: number): number
  /** The track and offset inside it for a whole-book position, clamped to `[0, totalDuration]`. */
  locate(global: number): TrackLocation
}

function sanitize(duration: number): number {
  return Number.isFinite(duration) && duration > 0 ? duration : 0
}

/** `durations` are the session's audio-track durations in seconds, already in track order. */
export function createTrackTimeline(durations: readonly number[]): TrackTimeline {
  const lengths = durations.map(sanitize)
  const starts: number[] = []
  let sum = 0
  for (const length of lengths) {
    starts.push(sum)
    sum += length
  }
  const totalDuration = sum

  const clampIndex = (index: number) => (lengths.length === 0 ? 0 : Math.min(Math.max(index, 0), lengths.length - 1))

  return {
    trackCount: lengths.length,
    totalDuration,
    hasUnknownDuration: lengths.some((length) => length <= 0),

    start(index) {
      return lengths.length === 0 ? 0 : starts[clampIndex(index)]
    },

    trackDuration(index) {
      return lengths[index] ?? 0
    },

    toGlobal(index, positionInTrack) {
      const position = Number.isFinite(positionInTrack) ? Math.max(positionInTrack, 0) : 0
      if (lengths.length === 0) return position
      return starts[clampIndex(index)] + position
    },

    /**
     * A position exactly on a boundary belongs to the LATER track (so "next track" from 240 s of a
     * 240/180/330 book starts the second file at 0, not the first file at its very last sample).
     * A position at or past the end is the last track at its end. A single-track (or empty)
     * timeline is `(0, global)` with no upper clamp, leaving that to the media element as before.
     * If the last track's duration is unknown, positions past the known tracks map into it
     * unclamped.
     */
    locate(global) {
      const position = Number.isFinite(global) ? Math.max(global, 0) : 0
      if (lengths.length <= 1) return { index: 0, offset: position }
      for (let i = 0; i < lengths.length; i++) {
        if (position < starts[i] + lengths[i]) return { index: i, offset: position - starts[i] }
      }
      const last = lengths.length - 1
      return lengths[last] > 0 ? { index: last, offset: lengths[last] } : { index: last, offset: position - starts[last] }
    }
  }
}
