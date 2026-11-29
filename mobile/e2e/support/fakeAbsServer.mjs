#!/usr/bin/env node
// Disposable, in-memory fake Audiobookshelf + acquisition-gateway backend for ShelfDroid's
// Playwright vertical-slice journey. Zero npm dependencies (Node's built-in http only), same
// spirit as cypress/e2e/support/fakeAbsServer.mjs but far simpler: ShelfDroid is a pure
// bearer-token client (mobile/src/auth/session.ts), so there's no JWT-shaping, no cookies, no
// server-init/status probing to satisfy -- just the exact endpoints
// mobile/src/api/absClient.ts and mobile/src/api/acquisitionClient.ts call.
import http from 'node:http'
import { pipeline } from 'node:stream'
import zlib from 'node:zlib'
import { createSyntheticWav, parseRange } from './syntheticWav.mjs'

const PORT = Number(process.env.FAKE_ABS_PORT || 4545)
// 0.0.0.0 (not 127.0.0.1) so an Android emulator can reach this server at http://10.0.2.2:<port>.
const HOST = process.env.FAKE_ABS_HOST || '0.0.0.0'
const LIBRARY_ID = process.env.FAKE_ABS_LIBRARY_ID || 'lib1'
const ITEM_ID = 'abs_e2e_item_1'
const ACCESS_TOKEN = 'e2e-access-token'
const REFRESH_TOKEN = 'e2e-refresh-token'

function send(res, status, body) {
  const payload = JSON.stringify(body)
  res.writeHead(status, { 'content-type': 'application/json', 'content-length': Buffer.byteLength(payload) })
  res.end(payload)
}

function readBody(req) {
  return new Promise((resolve) => {
    let data = ''
    req.on('data', (chunk) => (data += chunk))
    req.on('end', () => resolve(data ? JSON.parse(data) : {}))
  })
}

const libraryItem = {
  id: ITEM_ID,
  libraryId: LIBRARY_ID,
  media: {
    metadata: { title: 'Project Hail Mary', authorName: 'Andy Weir', description: 'A lone astronaut.' },
    duration: 3600
  },
  userMediaProgress: null
}

// --- Playback fixtures for manual / emulator verification of previous- and next-track ----------
// Real, seekable WAV audio is synthesized on demand (see syntheticWav.mjs); ffmpeg is not needed.
// Track indexes are 1-based, as on a real Audiobookshelf server.

/** Single audio file with embedded chapters (the common m4b shape). 14 minutes, 8 chapters. */
const CHAPTERED_ID = 'abs_e2e_chaptered'
const CHAPTER_STARTS = [0, 90, 200, 300, 420, 540, 660, 750]
const CHAPTERED_DURATION = 840
const CHAPTER_TITLES = [
  'Opening Credits',
  'Chapter 1: The Departure',
  'Chapter 2: Open Water',
  'Chapter 3: The Storm',
  'Chapter 4: Landfall',
  'Chapter 5: The Long Road',
  'Chapter 6: Homecoming',
  'Epilogue'
]
const chapteredChapters = CHAPTER_STARTS.map((start, index) => ({
  id: index,
  start,
  end: index + 1 < CHAPTER_STARTS.length ? CHAPTER_STARTS[index + 1] : CHAPTERED_DURATION,
  title: CHAPTER_TITLES[index]
}))

/** Several audio files and NO chapters: exercises the one-chapter-per-file fallback. */
const MULTIFILE_ID = 'abs_e2e_multifile'
const MULTIFILE_DURATIONS = [240, 180, 330]
const MULTIFILE_DURATION = MULTIFILE_DURATIONS.reduce((total, d) => total + d, 0)

/** `<itemId>/<file id>` -> synthetic wav. Pitch steps up with each chapter / file. */
const audioFiles = new Map()
audioFiles.set(
  `${CHAPTERED_ID}/t1`,
  createSyntheticWav(CHAPTERED_DURATION, (time) => {
    let chapter = 0
    for (let i = 0; i < CHAPTER_STARTS.length; i++) if (time >= CHAPTER_STARTS[i]) chapter = i
    return 220 * 2 ** (chapter / 6)
  })
)
MULTIFILE_DURATIONS.forEach((duration, i) => {
  audioFiles.set(`${MULTIFILE_ID}/t${i + 1}`, createSyntheticWav(duration, () => 220 * 2 ** ((i * 2) / 6)))
})

function buildTracks(itemId, durations) {
  let offset = 0
  return durations.map((duration, i) => {
    const track = {
      index: i + 1,
      startOffset: offset,
      duration,
      title: `Part ${i + 1}.wav`,
      contentUrl: `/api/items/${itemId}/file/t${i + 1}`,
      mimeType: 'audio/x-wav',
      codec: 'pcm_s16le',
      metadata: { filename: `Part ${i + 1}.wav`, ext: '.wav', size: 44 + Math.round(duration * 8000) * 2 }
    }
    offset += duration
    return track
  })
}

const fixtureItems = [
  {
    id: CHAPTERED_ID,
    libraryId: LIBRARY_ID,
    mediaType: 'book',
    media: {
      metadata: { title: 'The Chaptered Voyage', authorName: 'Test Author', description: 'One audio file with eight embedded chapters.' },
      duration: CHAPTERED_DURATION,
      chapters: chapteredChapters,
      tracks: buildTracks(CHAPTERED_ID, [CHAPTERED_DURATION])
    },
    userMediaProgress: null
  },
  {
    id: MULTIFILE_ID,
    libraryId: LIBRARY_ID,
    mediaType: 'book',
    media: {
      metadata: { title: 'Three Part Harmony', authorName: 'Test Author', description: 'Three audio files and no chapters.' },
      duration: MULTIFILE_DURATION,
      chapters: [],
      tracks: buildTracks(MULTIFILE_ID, MULTIFILE_DURATIONS)
    },
    userMediaProgress: null
  }
]
const itemsById = new Map([[ITEM_ID, libraryItem], ...fixtureItems.map((item) => [item.id, item])])

// --- Cover art ------------------------------------------------------------------------------
// A real, decodable PNG built in code so no binary asset is committed and no dependency is added.
// Solid colour per book: a screenshot of the notification then proves WHICH cover loaded.

const CRC_TABLE = Array.from({ length: 256 }, (_, n) => {
  let c = n
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
  return c >>> 0
})

function crc32(buffer) {
  let c = 0xffffffff
  for (const byte of buffer) c = CRC_TABLE[(c ^ byte) & 0xff] ^ (c >>> 8)
  return (c ^ 0xffffffff) >>> 0
}

function pngChunk(type, data) {
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data])
  const length = Buffer.alloc(4)
  length.writeUInt32BE(data.length)
  const crc = Buffer.alloc(4)
  crc.writeUInt32BE(crc32(body))
  return Buffer.concat([length, body, crc])
}

/** A `size` x `size` 8-bit RGB PNG filled with one colour. */
function createSolidPng([red, green, blue], size = 128) {
  const header = Buffer.alloc(13)
  header.writeUInt32BE(size, 0)
  header.writeUInt32BE(size, 4)
  header[8] = 8 // bit depth
  header[9] = 2 // colour type: truecolour RGB
  const row = Buffer.alloc(1 + size * 3) // leading 0 = filter type "none"
  for (let x = 0; x < size; x++) row.set([red, green, blue], 1 + x * 3)
  const pixels = Buffer.concat(Array.from({ length: size }, () => row))
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', header),
    pngChunk('IDAT', zlib.deflateSync(pixels)),
    pngChunk('IEND', Buffer.alloc(0))
  ])
}

/** `<itemId>` -> cover PNG. Orange, blue and green are far apart on screen. */
const covers = new Map([
  [CHAPTERED_ID, createSolidPng([230, 120, 20])],
  [MULTIFILE_ID, createSolidPng([30, 100, 220])],
  [ITEM_ID, createSolidPng([40, 170, 80])]
])

/** A list result never carries chapters/tracks (the app asks for the minified list). */
function minified(item) {
  const { chapters, tracks, ...media } = item.media
  return { ...item, media }
}

/** Streams a synthetic WAV with HTTP range support (ExoPlayer requires 206 partial content). */
function serveAudio(req, res, wav) {
  const range = parseRange(req.headers.range, wav.size)
  const base = { 'content-type': 'audio/wav', 'accept-ranges': 'bytes' }
  if (range === 'unsatisfiable') {
    res.writeHead(416, { ...base, 'content-range': `bytes */${wav.size}` })
    return res.end()
  }
  const start = range ? range.start : 0
  const end = range ? range.end : wav.size - 1
  res.writeHead(range ? 206 : 200, {
    ...base,
    'content-length': end - start + 1,
    ...(range ? { 'content-range': `bytes ${start}-${end}/${wav.size}` } : {})
  })
  if (req.method === 'HEAD') return res.end()
  pipeline(wav.read(start, end), res, () => {
    /* a player closing the connection mid-stream is normal */
  })
}

let acquisitions = []
let acquisitionSeq = 0

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://localhost:${PORT}`)
  const auth = req.headers.authorization

  // The mobile app is served from a different origin (Vite's dev port) and calls this fake
  // server directly by absolute URL, exactly like the packaged app calls a real ABS server --
  // so, unlike the same-origin web app's Next.js proxy, every response needs real CORS headers
  // or the browser drops it client-side before ShelfDroid ever sees a status code.
  res.setHeader('access-control-allow-origin', '*')
  res.setHeader('access-control-allow-methods', 'GET, HEAD, POST, DELETE, OPTIONS')
  res.setHeader('access-control-allow-headers', 'authorization, content-type, range, x-return-tokens, x-refresh-token')
  res.setHeader('access-control-expose-headers', 'content-length, content-range, accept-ranges')
  if (req.method === 'OPTIONS') {
    res.writeHead(204)
    return res.end()
  }

  // --- ABS auth ---
  if (req.method === 'POST' && url.pathname === '/login') {
    return send(res, 200, { user: { id: 'u1', accessToken: ACCESS_TOKEN, refreshToken: REFRESH_TOKEN } })
  }
  if (req.method === 'POST' && url.pathname === '/auth/refresh') {
    return send(res, 200, { user: { accessToken: ACCESS_TOKEN, refreshToken: REFRESH_TOKEN } })
  }

  // The <audio> element (and, on Android, ExoPlayer) loads this directly. absClient's
  // authorizedStreamUrl appends the token as a query param, since <audio src> cannot carry an
  // Authorization header; a native client may send the Bearer header instead, so either is
  // accepted. Byte-range requests are honoured (206). The original fixture item serves a tiny
  // valid silent WAV so a headless browser's audio.play() resolves instead of rejecting.
  const fileMatch = url.pathname.match(/^\/api\/items\/([^/]+)\/file\/([^/]+)$/)
  if ((req.method === 'GET' || req.method === 'HEAD') && fileMatch) {
    if (url.searchParams.get('token') !== ACCESS_TOKEN && auth !== `Bearer ${ACCESS_TOKEN}`) return send(res, 401, { message: 'Unauthorized' })
    if (fileMatch[1] === ITEM_ID && fileMatch[2] === 'f1') return serveAudio(req, res, createSyntheticWav(1, () => 0))
    const wav = audioFiles.get(`${fileMatch[1]}/${fileMatch[2]}`)
    if (!wav) return send(res, 404, { message: 'No such audio file' })
    return serveAudio(req, res, wav)
  }

  if (auth !== `Bearer ${ACCESS_TOKEN}`) {
    return send(res, 401, { message: 'Unauthorized' })
  }

  // --- ABS browse/stream ---
  if (req.method === 'GET' && url.pathname === '/api/libraries') {
    return send(res, 200, { libraries: [{ id: LIBRARY_ID, name: 'E2E Library', mediaType: 'book' }] })
  }
  if (req.method === 'GET' && url.pathname === `/api/libraries/${LIBRARY_ID}/items`) {
    const results = [...itemsById.values()].map(minified)
    return send(res, 200, { results, total: results.length })
  }
  // The library home screen's shelves: none needed, but the endpoint must answer 200.
  if (req.method === 'GET' && url.pathname === `/api/libraries/${LIBRARY_ID}/personalized`) return send(res, 200, [])
  if (req.method === 'GET' && url.pathname === '/api/me') {
    return send(res, 200, { id: 'u1', username: 'e2e-admin', type: 'admin', mediaProgress: [] })
  }
  const itemMatch = url.pathname.match(/^\/api\/items\/([^/]+)$/)
  if (req.method === 'GET' && itemMatch && itemsById.has(itemMatch[1])) {
    return send(res, 200, itemsById.get(itemMatch[1]))
  }
  // After the bearer check on purpose (unlike the audio route above): native fetches the cover with
  // an `Authorization: Bearer` header, and this must exercise that path rather than a query token.
  const coverMatch = url.pathname.match(/^\/api\/items\/([^/]+)\/cover$/)
  if ((req.method === 'GET' || req.method === 'HEAD') && coverMatch) {
    const cover = covers.get(decodeURIComponent(coverMatch[1]))
    if (!cover) return send(res, 404, { message: 'No such cover' })
    res.writeHead(200, { 'content-type': 'image/png', 'content-length': cover.length })
    return res.end(req.method === 'HEAD' ? undefined : cover)
  }
  const playMatch = url.pathname.match(/^\/api\/items\/([^/]+)\/play$/)
  if (req.method === 'POST' && playMatch && itemsById.has(playMatch[1])) {
    const item = itemsById.get(playMatch[1])
    // What a real server's play response carries for the media notification; `coverPath` is the
    // server-side file path, not a fetchable URL (the cover is served at /api/items/:id/cover).
    const presentation = {
      libraryItemId: item.id,
      displayTitle: item.media.metadata.title,
      displayAuthor: item.media.metadata.authorName,
      coverPath: `/metadata/items/${item.id}/cover.png`
    }
    if (item.id === ITEM_ID) {
      return send(res, 200, { id: 'session1', ...presentation, currentTime: 0, audioTracks: [{ index: 0, contentUrl: `/api/items/${ITEM_ID}/file/f1`, duration: 3600 }] })
    }
    const audioTracks = item.media.tracks.map(({ index, startOffset, duration, contentUrl, mimeType }) => ({ index, startOffset, duration, contentUrl, mimeType }))
    return send(res, 200, { id: `session-${item.id}`, ...presentation, currentTime: 0, duration: item.media.duration, audioTracks, chapters: item.media.chapters })
  }
  if (req.method === 'POST' && /^\/api\/session\/[^/]+\/(sync|close)$/.test(url.pathname)) return send(res, 200, {})

  // --- Acquisition gateway ---
  if (req.method === 'GET' && url.pathname === '/acquisition-api/v1/status') {
    return send(res, 200, { version: 'e2e', ready: true, librarr: { reachable: true }, staging: { ready: true }, libraries: [{ id: LIBRARY_ID, enabled: true }] })
  }
  if (req.method === 'GET' && url.pathname === '/acquisition-api/v1/search/audiobooks') {
    return send(res, 200, {
      searchSessionId: 'search-e2e-1',
      results: [
        {
          releaseId: 'rel-e2e-1',
          title: 'Project Hail Mary',
          author: 'Andy Weir',
          narrators: ['Ray Porter'],
          format: 'm4b',
          sizeBytes: 512_000_000,
          sizeLabel: null,
          durationSeconds: 3600,
          sourceLabel: 'AudioBookBay',
          qualityLabel: 'V0',
          seeders: 12,
          coverUrl: null,
          alreadyOwned: false,
          existingAbsItemId: null,
          requestable: true
        }
      ]
    })
  }
  if (req.method === 'POST' && url.pathname === '/acquisition-api/v1/acquisitions') {
    const body = await readBody(req)
    acquisitionSeq += 1
    const acquisition = {
      id: `acq-e2e-${acquisitionSeq}`,
      libraryId: LIBRARY_ID,
      title: 'Project Hail Mary',
      author: 'Andy Weir',
      state: 'queued',
      progressPercent: null,
      absItemId: null,
      error: null,
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      idempotencyKey: body.idempotencyKey
    }
    acquisitions = [acquisition, ...acquisitions]
    return send(res, 201, acquisition)
  }
  if (req.method === 'GET' && url.pathname === '/acquisition-api/v1/acquisitions') {
    return send(res, 200, acquisitions)
  }
  const retryMatch = url.pathname.match(/^\/acquisition-api\/v1\/acquisitions\/(.+)\/retry$/)
  if (req.method === 'POST' && retryMatch) {
    const acquisition = acquisitions.find((a) => a.id === retryMatch[1])
    if (acquisition) acquisition.state = 'submitted'
    return send(res, 200, acquisition)
  }
  const cancelMatch = url.pathname.match(/^\/acquisition-api\/v1\/acquisitions\/(.+)$/)
  if (req.method === 'DELETE' && cancelMatch) {
    const acquisition = acquisitions.find((a) => a.id === cancelMatch[1])
    if (acquisition) acquisition.state = 'cancelled'
    return send(res, 200, acquisition)
  }

  console.log(`[fake-abs] unhandled ${req.method} ${url.pathname}`)
  return send(res, 404, { code: 'not_found', message: 'unhandled fake route' })
})

server.listen(PORT, HOST, () => {
  console.log(`[fake-abs] listening on http://${HOST}:${PORT} (library ${LIBRARY_ID}); emulator URL http://10.0.2.2:${PORT}`)
})
