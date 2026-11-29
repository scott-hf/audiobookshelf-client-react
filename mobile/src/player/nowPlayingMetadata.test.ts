import { describe, expect, it } from 'vitest'
import type { AbsPlaybackSession } from '../types/abs'
import { coverUrlForItem, offlineNowPlayingMetadata, streamNowPlayingMetadata } from './nowPlayingMetadata'
import type { LocalManifest } from './offlineSource'

const baseSession: AbsPlaybackSession = { id: 's1', currentTime: 0, audioTracks: [] }

const baseManifest: LocalManifest = { complete: true, tracks: [] }

describe('coverUrlForItem', () => {
  it('is a server-relative path with no token query', () => {
    expect(coverUrlForItem('abc')).toBe('/api/items/abc/cover')
  })

  it('url-encodes ids with awkward characters', () => {
    expect(coverUrlForItem('a b/c?d#e')).toBe('/api/items/a%20b%2Fc%3Fd%23e/cover')
  })
})

describe('streamNowPlayingMetadata', () => {
  it('prefers displayTitle/displayAuthor over mediaMetadata', () => {
    const metadata = streamNowPlayingMetadata(
      {
        ...baseSession,
        displayTitle: 'Display Title',
        displayAuthor: 'Display Author',
        mediaMetadata: { title: 'Raw Title', authorName: 'Raw Author', narratorName: 'Narrator' }
      },
      'item'
    )
    expect(metadata).toEqual({ title: 'Display Title', author: 'Display Author', narrator: 'Narrator', coverUrl: '/api/items/item/cover' })
  })

  it('falls back to mediaMetadata title and author when the display fields are missing', () => {
    const metadata = streamNowPlayingMetadata({ ...baseSession, mediaMetadata: { title: 'Raw Title', authorName: 'Raw Author' } }, 'item')
    expect(metadata).toEqual({ title: 'Raw Title', author: 'Raw Author', coverUrl: '/api/items/item/cover' })
  })

  it('falls back per field, not per object', () => {
    const metadata = streamNowPlayingMetadata({ ...baseSession, displayTitle: 'Display Title', mediaMetadata: { authorName: 'Raw Author' } }, 'item')
    expect(metadata).toMatchObject({ title: 'Display Title', author: 'Raw Author' })
  })

  it('falls back to mediaMetadata when the display fields are blank', () => {
    const metadata = streamNowPlayingMetadata(
      { ...baseSession, displayTitle: '  ', displayAuthor: '', mediaMetadata: { title: 'Raw Title', authorName: 'Raw Author' } },
      'item'
    )
    expect(metadata).toMatchObject({ title: 'Raw Title', author: 'Raw Author' })
  })

  it('carries only a cover for a minimal session', () => {
    expect(streamNowPlayingMetadata(baseSession, 'item')).toEqual({ coverUrl: '/api/items/item/cover' })
  })

  it("builds the cover URL from the session's libraryItemId in preference to the requested itemId", () => {
    expect(streamNowPlayingMetadata({ ...baseSession, libraryItemId: 'real-id' }, 'asked-id').coverUrl).toBe('/api/items/real-id/cover')
  })

  it('uses the requested itemId when the session has no (or a blank) libraryItemId', () => {
    expect(streamNowPlayingMetadata(baseSession, 'asked-id').coverUrl).toBe('/api/items/asked-id/cover')
    expect(streamNowPlayingMetadata({ ...baseSession, libraryItemId: ' ' }, 'asked-id').coverUrl).toBe('/api/items/asked-id/cover')
  })

  it('url-encodes the item id in the cover URL', () => {
    expect(streamNowPlayingMetadata({ ...baseSession, libraryItemId: 'a b/c' }, 'item').coverUrl).toBe('/api/items/a%20b%2Fc/cover')
  })

  it('omits blank and whitespace-only values instead of sending empty strings', () => {
    const metadata = streamNowPlayingMetadata(
      { ...baseSession, displayTitle: '', displayAuthor: '   ', mediaMetadata: { title: '\t', authorName: '', narratorName: ' \n ' } },
      'item'
    )
    expect(metadata).toEqual({ coverUrl: '/api/items/item/cover' })
    expect(Object.values(metadata)).not.toContain('')
  })
})

describe('offlineNowPlayingMetadata', () => {
  it('uses the manifest text and a file:// URI for a stored cover', () => {
    const metadata = offlineNowPlayingMetadata(
      { ...baseManifest, title: 'Offline Title', author: 'Offline Author', narrator: 'Offline Narrator', coverPath: '/data/b1/cover.jpg' },
      'b1'
    )
    expect(metadata).toEqual({ title: 'Offline Title', author: 'Offline Author', narrator: 'Offline Narrator', coverUrl: 'file:///data/b1/cover.jpg' })
  })

  it('does not double-prefix a coverPath that is already a file:// or content:// URI', () => {
    expect(offlineNowPlayingMetadata({ ...baseManifest, coverPath: 'file:///data/b1/cover.jpg' }, 'b1').coverUrl).toBe('file:///data/b1/cover.jpg')
    expect(offlineNowPlayingMetadata({ ...baseManifest, coverPath: 'content://media/b1/cover' }, 'b1').coverUrl).toBe('content://media/b1/cover')
  })

  it('falls back to the server cover URL when the download stored no cover', () => {
    expect(offlineNowPlayingMetadata({ ...baseManifest, title: 'Offline Title' }, 'b1')).toEqual({ title: 'Offline Title', coverUrl: '/api/items/b1/cover' })
  })

  it('falls back to the server cover URL when coverPath is blank', () => {
    expect(offlineNowPlayingMetadata({ ...baseManifest, coverPath: '  ' }, 'b1').coverUrl).toBe('/api/items/b1/cover')
  })

  it('has only the server cover URL for a null manifest', () => {
    expect(offlineNowPlayingMetadata(null, 'b1')).toEqual({ coverUrl: '/api/items/b1/cover' })
  })

  it('omits blank and whitespace-only manifest text instead of sending empty strings', () => {
    const metadata = offlineNowPlayingMetadata({ ...baseManifest, title: '', author: '  ', narrator: '\t' }, 'b1')
    expect(metadata).toEqual({ coverUrl: '/api/items/b1/cover' })
    expect(Object.values(metadata)).not.toContain('')
  })

  it('url-encodes the item id in the fallback cover URL', () => {
    expect(offlineNowPlayingMetadata(null, 'a b/c').coverUrl).toBe('/api/items/a%20b%2Fc/cover')
  })
})
