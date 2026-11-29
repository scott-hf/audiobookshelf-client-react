import { describe, expect, it } from 'vitest'
import { createTrackTimeline } from './trackTimeline'

/** 240 / 180 / 330 = a 750 s book -- the `abs_e2e_multifile` fixture's shape. */
const THREE_FILES = [240, 180, 330]

describe('createTrackTimeline', () => {
  it('sums the track durations into the whole book', () => {
    const timeline = createTrackTimeline(THREE_FILES)

    expect(timeline.trackCount).toBe(3)
    expect(timeline.totalDuration).toBe(750)
    expect(timeline.hasUnknownDuration).toBe(false)
    expect([timeline.start(0), timeline.start(1), timeline.start(2)]).toEqual([0, 240, 420])
    expect(timeline.trackDuration(1)).toBe(180)
  })

  it('maps a per-file position to whole-book time', () => {
    const timeline = createTrackTimeline(THREE_FILES)

    expect(timeline.toGlobal(0, 0)).toBe(0)
    expect(timeline.toGlobal(1, 30)).toBe(270)
    expect(timeline.toGlobal(2, 330)).toBe(750)
    // Out-of-range indices clamp rather than produce NaN.
    expect(timeline.toGlobal(9, 5)).toBe(425)
    expect(timeline.toGlobal(-1, 5)).toBe(5)
  })

  it('locates a whole-book position in the right file', () => {
    const timeline = createTrackTimeline(THREE_FILES)

    expect(timeline.locate(0)).toEqual({ index: 0, offset: 0 })
    expect(timeline.locate(239)).toEqual({ index: 0, offset: 239 })
    expect(timeline.locate(300)).toEqual({ index: 1, offset: 60 })
    expect(timeline.locate(500)).toEqual({ index: 2, offset: 80 })
  })

  it('puts a position exactly on a boundary at the start of the LATER file', () => {
    const timeline = createTrackTimeline(THREE_FILES)

    expect(timeline.locate(240)).toEqual({ index: 1, offset: 0 })
    expect(timeline.locate(420)).toEqual({ index: 2, offset: 0 })
  })

  it('clamps a position at or past the end to the end of the last file', () => {
    const timeline = createTrackTimeline(THREE_FILES)

    expect(timeline.locate(750)).toEqual({ index: 2, offset: 330 })
    expect(timeline.locate(99_999)).toEqual({ index: 2, offset: 330 })
    expect(timeline.locate(-5)).toEqual({ index: 0, offset: 0 })
    expect(timeline.locate(Number.NaN)).toEqual({ index: 0, offset: 0 })
  })

  it('is pass-through for a single-file book, with no upper clamp', () => {
    const timeline = createTrackTimeline([3600])

    expect(timeline.totalDuration).toBe(3600)
    expect(timeline.locate(1234)).toEqual({ index: 0, offset: 1234 })
    // A single file is the media element's own business, exactly as before this module existed.
    expect(timeline.locate(5000)).toEqual({ index: 0, offset: 5000 })
    expect(timeline.toGlobal(0, 42)).toBe(42)
  })

  it('is pass-through for an empty timeline', () => {
    const timeline = createTrackTimeline([])

    expect(timeline.trackCount).toBe(0)
    expect(timeline.totalDuration).toBe(0)
    expect(timeline.start(0)).toBe(0)
    expect(timeline.toGlobal(0, 12)).toBe(12)
    expect(timeline.locate(12)).toEqual({ index: 0, offset: 12 })
  })

  it('skips a zero-length file in the middle and leaves a zero-length last file open-ended', () => {
    const middle = createTrackTimeline([240, 0, 330])
    expect(middle.hasUnknownDuration).toBe(true)
    expect(middle.totalDuration).toBe(570)
    // 240 is where the unknown file would start; a seek there must land in the file that follows.
    expect(middle.locate(240)).toEqual({ index: 2, offset: 0 })

    const last = createTrackTimeline([240, 180, 0])
    expect(last.totalDuration).toBe(420)
    expect(last.locate(500)).toEqual({ index: 2, offset: 80 })
  })

  it('treats a non-finite or negative duration as unknown', () => {
    const timeline = createTrackTimeline([240, Number.NaN, -10, 330])

    expect(timeline.totalDuration).toBe(570)
    expect(timeline.hasUnknownDuration).toBe(true)
    expect(timeline.locate(240)).toEqual({ index: 3, offset: 0 })
  })
})
