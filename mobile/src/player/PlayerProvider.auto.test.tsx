import { render, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import type { AbsClient } from '../api/absClient'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import type { AutoPlayRequest } from './autoBrowse'
import { PlayerProvider } from './PlayerProvider'

vi.mock('@capacitor/core', () => ({
  Capacitor: { isNativePlatform: () => true },
  registerPlugin: () => ({})
}))

vi.mock('@capacitor/app', () => ({
  App: { addListener: vi.fn().mockResolvedValue({ remove: () => Promise.resolve() }) }
}))

const nativePlugin = vi.hoisted(() => ({
  load: vi.fn().mockResolvedValue(undefined),
  play: vi.fn().mockResolvedValue(undefined),
  pause: vi.fn().mockResolvedValue(undefined),
  seek: vi.fn().mockResolvedValue(undefined),
  setRate: vi.fn().mockResolvedValue(undefined),
  stop: vi.fn().mockResolvedValue(undefined),
  setSleepTimer: vi.fn().mockResolvedValue(undefined),
  setBrowseShelves: vi.fn().mockResolvedValue(undefined),
  getState: vi.fn().mockResolvedValue({ status: 'idle', itemId: null, currentTime: 0, duration: 0, error: null, rate: 1, playWhenReady: false }),
  addListener: vi.fn().mockResolvedValue({ remove: () => Promise.resolve() })
}))

vi.mock('../native/absAudioPlayerPlugin', () => ({ default: nativePlugin }))
vi.mock('../native/castPlugin', () => ({
  default: {
    addListener: vi.fn().mockResolvedValue({ remove: () => Promise.resolve() }),
    load: vi.fn().mockResolvedValue(undefined),
    stop: vi.fn().mockResolvedValue(undefined),
    isConnected: vi.fn().mockResolvedValue({ connected: false })
  }
}))

vi.mock('../downloads/DownloadProvider', () => ({
  useDownloads: () => ({ queue: [], localItems: [], pause: vi.fn(), resume: vi.fn(), cancel: vi.fn(), download: vi.fn(), isLocal: () => false })
}))

function renderProvider(client: AbsClient) {
  const authValue: AuthContextValue = {
    state: { status: 'authenticated', serverUrl: 'https://books.test' },
    client,
    acquisitionClient: null,
    login: vi.fn(),
    logout: vi.fn()
  }
  return render(
    <AuthContext.Provider value={authValue}>
      <PlayerProvider>
        <span>child</span>
      </PlayerProvider>
    </AuthContext.Provider>
  )
}

function baseClient(overrides: Partial<Record<string, unknown>> = {}): AbsClient {
  return {
    startSession: vi.fn().mockResolvedValue({ id: 's1', currentTime: 0, audioTracks: [{ index: 0, contentUrl: '/api/items/b1/file/f1', duration: 3600 }] }),
    closeSession: vi.fn().mockResolvedValue(undefined),
    syncSession: vi.fn().mockResolvedValue(undefined),
    getAccessToken: () => 'token',
    getServerUrl: () => 'https://books.test',
    getLibraries: vi.fn().mockResolvedValue({ libraries: [] }),
    getLibraryItems: vi.fn().mockResolvedValue({ results: [], total: 0 }),
    getLibraryPersonalized: vi.fn().mockResolvedValue([]),
    ...overrides
  } as unknown as AbsClient
}

describe('PlayerProvider Android Auto wiring', () => {
  it('starts playback of the book an Auto playRequested event names', async () => {
    nativePlugin.addListener.mockClear()
    const client = baseClient()
    renderProvider(client)

    await waitFor(() => expect(nativePlugin.addListener.mock.calls.some(([event]) => event === 'playRequested')).toBe(true))
    const onPlayRequested = nativePlugin.addListener.mock.calls.find(([event]) => event === 'playRequested')![1] as (request: AutoPlayRequest) => void
    onPlayRequested({ libraryItemId: 'b1', mediaId: 'book:b1' })

    // The ordinary play(itemId) path: a server session for the item, loaded and played natively.
    await waitFor(() => expect(nativePlugin.play).toHaveBeenCalled())
    expect(client.startSession).toHaveBeenCalledWith('b1', expect.anything())
    expect(nativePlugin.load).toHaveBeenCalledWith(expect.objectContaining({ session: expect.objectContaining({ id: 's1', libraryItemId: 'b1' }) }))
  })

  it('pushes the Auto browse shelves once signed in', async () => {
    nativePlugin.setBrowseShelves.mockClear()
    const client = baseClient({
      getLibraries: vi.fn().mockResolvedValue({ libraries: [{ id: 'lib1', name: 'Audiobooks', mediaType: 'book' }] }),
      getLibraryItems: vi.fn().mockResolvedValue({ results: [{ id: 'b1', libraryId: 'lib1', media: { metadata: { title: 'First', authorName: 'A. Author' } } }], total: 1 }),
      getLibraryPersonalized: vi.fn().mockResolvedValue([{ id: 'continue-listening', entities: [{ id: 'b1', libraryId: 'lib1', media: { metadata: { title: 'First' } } }] }])
    })
    renderProvider(client)

    await waitFor(() => expect(nativePlugin.setBrowseShelves).toHaveBeenCalledTimes(1))
    expect(nativePlugin.setBrowseShelves).toHaveBeenCalledWith({
      continueListening: [{ id: 'b1', title: 'First' }],
      libraries: [{ id: 'lib1', title: 'Audiobooks', books: [{ id: 'b1', title: 'First', author: 'A. Author' }] }]
    })
  })
})
