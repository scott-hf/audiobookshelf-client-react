// Procedural WAV synthesis for the fake Audiobookshelf server. Nothing is written to disk: a
// file is described by its duration and a frequency-by-time function, and any byte range of the
// resulting 16-bit mono PCM WAV is computed on demand. That gives the server a real, playable,
// seekable audio file of any length (ExoPlayer and <audio> both need byte-range support) without
// committing binaries or needing ffmpeg.
//
// The tone is deliberately quiet (about 3% of full scale) and its pitch changes with the fixture's
// segment (chapter / audio file), so an audible or captured-audio check can tell segments apart.
import { Readable } from 'node:stream'

export const SAMPLE_RATE = 8000
const BYTES_PER_SAMPLE = 2
const HEADER_BYTES = 44
const AMPLITUDE = 1000
const CHUNK_BYTES = 64 * 1024

/** The 44-byte canonical PCM WAV header for `durationSeconds` of 16-bit mono audio. */
function wavHeader(dataSize) {
  const header = Buffer.alloc(HEADER_BYTES)
  header.write('RIFF', 0)
  header.writeUInt32LE(36 + dataSize, 4)
  header.write('WAVE', 8)
  header.write('fmt ', 12)
  header.writeUInt32LE(16, 16)
  header.writeUInt16LE(1, 20) // PCM
  header.writeUInt16LE(1, 22) // mono
  header.writeUInt32LE(SAMPLE_RATE, 24)
  header.writeUInt32LE(SAMPLE_RATE * BYTES_PER_SAMPLE, 28)
  header.writeUInt16LE(BYTES_PER_SAMPLE, 32)
  header.writeUInt16LE(16, 34)
  header.write('data', 36)
  header.writeUInt32LE(dataSize, 40)
  return header
}

/**
 * @param {number} durationSeconds
 * @param {(timeSeconds: number) => number} frequencyAt Tone frequency (Hz) at a time within the file.
 * @returns {{ size: number, durationSeconds: number, read: (start: number, endInclusive: number) => Readable }}
 */
export function createSyntheticWav(durationSeconds, frequencyAt) {
  const sampleCount = Math.round(durationSeconds * SAMPLE_RATE)
  const dataSize = sampleCount * BYTES_PER_SAMPLE
  const size = HEADER_BYTES + dataSize
  const header = wavHeader(dataSize)

  /** Bytes [start, endExclusive) of the file. */
  function bytes(start, endExclusive) {
    const out = Buffer.alloc(endExclusive - start)
    for (let position = start; position < endExclusive; ) {
      if (position < HEADER_BYTES) {
        out[position - start] = header[position]
        position += 1
        continue
      }
      const dataOffset = position - HEADER_BYTES
      const sample = dataOffset >> 1
      const time = sample / SAMPLE_RATE
      const value = Math.round(AMPLITUDE * Math.sin(2 * Math.PI * frequencyAt(time) * time))
      const low = value & 0xff
      const high = (value >> 8) & 0xff
      if ((dataOffset & 1) === 0) {
        out[position - start] = low
        if (position + 1 < endExclusive) out[position + 1 - start] = high
        position += 2
      } else {
        // A range that starts on the high byte of a sample.
        out[position - start] = high
        position += 1
      }
    }
    return out
  }

  return {
    size,
    durationSeconds,
    read(start, endInclusive) {
      const endExclusive = endInclusive + 1
      return Readable.from(
        (function* () {
          for (let at = start; at < endExclusive; at += CHUNK_BYTES) {
            yield bytes(at, Math.min(at + CHUNK_BYTES, endExclusive))
          }
        })()
      )
    }
  }
}

/** Parses an HTTP `Range` header against a file of `size` bytes. Only a single range is supported
 * (all a media player asks for). Returns null for no/ignorable header, 'unsatisfiable' for a 416,
 * else { start, end } (inclusive). */
export function parseRange(header, size) {
  if (!header) return null
  const match = /^bytes=(\d*)-(\d*)$/.exec(header.trim())
  if (!match) return null
  const [, rawStart, rawEnd] = match
  if (rawStart === '' && rawEnd === '') return null
  let start
  let end
  if (rawStart === '') {
    const suffix = Number(rawEnd)
    if (suffix === 0) return 'unsatisfiable'
    start = Math.max(0, size - suffix)
    end = size - 1
  } else {
    start = Number(rawStart)
    end = rawEnd === '' ? size - 1 : Math.min(Number(rawEnd), size - 1)
  }
  if (start >= size || start > end) return 'unsatisfiable'
  return { start, end }
}
