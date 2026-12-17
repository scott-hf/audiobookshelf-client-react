import { act, render, screen } from '@testing-library/react'
import { useEffect, useRef } from 'react'
import { describe, expect, it, vi } from 'vitest'
import type { AbsClient } from '../api/absClient'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import CastNative from '../native/castPlugin'
import { PlayerProvider, usePlayer } from './PlayerProvider'

// Force the native branch of PlayerProvider.play().
vi.mock('@capacitor/core', () => ({
  Capacitor: { isNativePlatform: () => true },
  registerPlugin: () => ({})
}))

vi.mock('@capacitor/app', () => ({
  App: { addListener: vi.fn().mockResolvedValue({ remove: () => Promise.resolve() }) }
}))

// vi.mock factories are hoisted above module scope, so the plugin double has to be created
// inside vi.hoisted() to exist by the time the factory runs.
const nativePlugin = vi.hoisted(() => ({
  load: vi.fn().mockResolvedValue(undefined),
  play: vi.fn().mockResolvedValue(undefined),
  pause: vi.fn().mockResolvedValue(undefined),
  seek: vi.fn().mockResolvedValue(undefined),
  setRate: vi.fn().mockResolvedValue(undefined),
  stop: vi.fn().mockResolvedValue(undefined),
  setSleepTimer: vi.fn().mockResolvedValue(undefined),
  getState: vi.fn().mockResolvedValue({ status: 'idle', itemId: null, currentTime: 0, duration: 0, error: null, rate: 1, playWhenReady: false }),
  addListener: vi.fn().mockResolvedValue({ remove: () => Promise.resolve() })
}))

vi.mock('../native/absAudioPlayerPlugin', () => ({ default: nativePlugin }))
const castHandlers = vi.hoisted(() => ({} as Record<string, (event: unknown) => void>))
vi.mock('../native/castPlugin', () => ({
  default: {
    addListener: vi.fn(async (event: string, listener: (event: unknown) => void) => {
      castHandlers[event] = listener
      return { remove: () => Promise.resolve() }
    }),
    load: vi.fn().mockResolvedValue(undefined),
    stop: vi.fn().mockResolvedValue(undefined),
    play: vi.fn().mockResolvedValue(undefined),
    pause: vi.fn().mockResolvedValue(undefined),
    seek: vi.fn().mockResolvedValue(undefined),
    setRate: vi.fn().mockResolvedValue(undefined),
    isConnected: vi.fn().mockResolvedValue({ connected: false })
  }
}))

// No local downloads -- exercise the streaming path.
vi.mock('../downloads/DownloadProvider', () => ({
  useDownloads: () => ({ queue: [], localItems: [], pause: vi.fn(), resume: vi.fn(), cancel: vi.fn(), download: vi.fn(), isLocal: () => false })
}))

/** Fires two overlapping play() calls for the same item, the way React StrictMode's
 * double-invoked effect does in PlayerPage. */
function DoublePlay({ itemId }: { itemId: string }) {
  const { play } = usePlayer()
  const fired = useRef(false)
  useEffect(() => {
    if (fired.current) return
    fired.current = true
    void play(itemId)
    void play(itemId)
  }, [play, itemId])
  return <span data-testid="ready">ready</span>
}

describe('PlayerProvider native path', () => {
  it('does not leak an ABS session when play() is re-entered before the session resolves', async () => {
    const sessions = ['s1', 's2', 's3']
    let issued = 0
    const startSession = vi.fn().mockImplementation(
      () =>
        new Promise((resolve) =>
          setTimeout(
            () => resolve({ id: sessions[issued++], currentTime: 0, audioTracks: [{ index: 0, contentUrl: '/api/items/b1/file/f1', duration: 3600 }] }),
            0
          )
        )
    )
    const closeSession = vi.fn().mockResolvedValue(undefined)

    const client = {
      startSession,
      closeSession,
      syncSession: vi.fn().mockResolvedValue(undefined),
      getAccessToken: () => 'token',
      getServerUrl: () => 'https://books.test',
      authorizedStreamUrl: (u: string) => `https://books.test${u}`
    } as unknown as AbsClient

    const authValue: AuthContextValue = {
      state: { status: 'authenticated', serverUrl: 'https://books.test' },
      client,
      acquisitionClient: null,
      login: vi.fn(),
      logout: vi.fn()
    }

    render(
      <AuthContext.Provider value={authValue}>
        <PlayerProvider>
          <DoublePlay itemId="b1" />
        </PlayerProvider>
      </AuthContext.Provider>
    )
    await screen.findByTestId('ready')
    // Let both play() chains settle.
    await new Promise((r) => setTimeout(r, 50))

    // Every session that was opened must also have been closed -- before the fix the first
    // play()'s session was dropped when progressSyncRef was overwritten, and stayed open.
    const opened = startSession.mock.calls.length
    const closed = new Set(closeSession.mock.calls.map((call) => call[0] as string))
    const stillOpen = sessions.slice(0, opened).filter((id) => !closed.has(id))

    // The surviving attempt keeps exactly one session open for playback.
    expect(stillOpen).toHaveLength(1)
  })

  it('hands the streamed session presentation metadata to the native load, with a server-relative cover', async () => {
    nativePlugin.load.mockClear()
    const startSession = vi.fn().mockResolvedValue({
      id: 's-meta',
      libraryItemId: 'b1',
      displayTitle: 'The Title',
      displayAuthor: 'The Author',
      mediaMetadata: { narratorName: 'The Narrator' },
      currentTime: 0,
      audioTracks: [{ index: 0, contentUrl: '/api/items/b1/file/f1', duration: 3600 }]
    })
    const client = {
      startSession,
      closeSession: vi.fn().mockResolvedValue(undefined),
      syncSession: vi.fn().mockResolvedValue(undefined),
      getAccessToken: () => 'token',
      getServerUrl: () => 'https://books.test'
    } as unknown as AbsClient
    const authValue: AuthContextValue = {
      state: { status: 'authenticated', serverUrl: 'https://books.test' },
      client,
      acquisitionClient: null,
      login: vi.fn(),
      logout: vi.fn()
    }

    function PlayOnce() {
      const { play } = usePlayer()
      useEffect(() => {
        void play('b1')
      }, [play])
      return <span data-testid="played">played</span>
    }

    render(
      <AuthContext.Provider value={authValue}>
        <PlayerProvider>
          <PlayOnce />
        </PlayerProvider>
      </AuthContext.Provider>
    )
    await screen.findByTestId('played')
    await vi.waitFor(() => expect(nativePlugin.load).toHaveBeenCalled())

    expect(nativePlugin.load.mock.calls[0][0].metadata).toEqual({
      title: 'The Title',
      author: 'The Author',
      narrator: 'The Narrator',
      coverUrl: '/api/items/b1/cover'
    })
  })

  it('reloads with a fresh session instead of native play() when Play is pressed in the error state', async () => {
    nativePlugin.load.mockClear()
    nativePlugin.play.mockClear()
    nativePlugin.addListener.mockClear()
    const startSession = vi.fn().mockResolvedValue({
      id: 's-err',
      libraryItemId: 'b1',
      currentTime: 10,
      audioTracks: [{ index: 0, contentUrl: '/api/items/b1/file/f1', duration: 3600 }]
    })
    const client = {
      startSession,
      closeSession: vi.fn().mockResolvedValue(undefined),
      syncSession: vi.fn().mockResolvedValue(undefined),
      getAccessToken: () => 'token',
      getServerUrl: () => 'https://books.test'
    } as unknown as AbsClient
    const authValue: AuthContextValue = {
      state: { status: 'authenticated', serverUrl: 'https://books.test' },
      client,
      acquisitionClient: null,
      login: vi.fn(),
      logout: vi.fn()
    }

    let api: ReturnType<typeof usePlayer> | null = null
    function Capture() {
      api = usePlayer()
      return <span data-testid="captured">captured</span>
    }

    render(
      <AuthContext.Provider value={authValue}>
        <PlayerProvider>
          <Capture />
        </PlayerProvider>
      </AuthContext.Provider>
    )
    await screen.findByTestId('captured')
    await act(async () => {
      await api!.play('b1')
    })
    expect(nativePlugin.load).toHaveBeenCalledTimes(1)
    nativePlugin.play.mockClear() // play() itself starts playback after load; only the retry matters

    // Native reports a failed stream (e.g. 401 on an expired token).
    const emit = nativePlugin.addListener.mock.calls.find((call) => call[0] === 'playerState')![1]
    act(() => {
      emit({ state: 'error', currentTime: 1234, duration: 3600, playbackRate: 1, playWhenReady: false, error: 'HTTP 401' })
    })
    await vi.waitFor(() => expect(api!.state.status).toBe('error'))

    await act(async () => {
      await api!.resume()
    })

    expect(startSession).toHaveBeenCalledTimes(2)
    expect(nativePlugin.load).toHaveBeenCalledTimes(2)
    // The server's own progress (10s) is stale; the reload resumes from the preserved position.
    expect(nativePlugin.load.mock.calls[1][0].session.currentTime).toBe(1234)
  })

  it('casts a multi-file streamed book as the whole ordered queue (WI-3940 t2500)', async () => {
    const castLoad = CastNative.load as ReturnType<typeof vi.fn>
    castLoad.mockClear()
    nativePlugin.getState.mockResolvedValue({ status: 'playing', itemId: 's-multi', currentTime: 300, duration: 750, error: null, rate: 1, playWhenReady: true })
    const client = {
      startSession: vi.fn().mockResolvedValue({
        id: 's-multi',
        libraryItemId: 'b2',
        displayTitle: 'Long Book',
        currentTime: 0,
        audioTracks: [
          { index: 1, contentUrl: '/api/items/b2/file/f2', duration: 180 },
          { index: 0, contentUrl: '/api/items/b2/file/f1', duration: 240 }
        ]
      }),
      closeSession: vi.fn().mockResolvedValue(undefined),
      syncSession: vi.fn().mockResolvedValue(undefined),
      getAccessToken: () => 'token',
      getServerUrl: () => 'https://books.test'
    } as unknown as AbsClient
    const authValue: AuthContextValue = {
      state: { status: 'authenticated', serverUrl: 'https://books.test' },
      client,
      acquisitionClient: null,
      login: vi.fn(),
      logout: vi.fn()
    }

    let api: ReturnType<typeof usePlayer> | null = null
    function Capture() {
      api = usePlayer()
      return <span data-testid="captured-cast">captured</span>
    }

    render(
      <AuthContext.Provider value={authValue}>
        <PlayerProvider>
          <Capture />
        </PlayerProvider>
      </AuthContext.Provider>
    )
    await screen.findByTestId('captured-cast')
    expect(api!.canCast()).toBe(false)
    await act(async () => {
      await api!.play('b2')
    })
    expect(api!.canCast()).toBe(true)
    await act(async () => {
      await api!.connectCast()
    })

    expect(castLoad).toHaveBeenCalledTimes(1)
    const options = castLoad.mock.calls[0][0]
    expect(options.title).toBe('Long Book')
    expect(options.startTime).toBe(300)
    expect(options.tracks).toEqual([
      { contentUrl: 'https://books.test/api/items/b2/file/f1', duration: 240, offset: 0, contentType: 'audio/mpeg' },
      { contentUrl: 'https://books.test/api/items/b2/file/f2', duration: 180, offset: 240, contentType: 'audio/mpeg' }
    ])
    expect(api!.isCasting()).toBe(true)
  })

  it('while casting: transport goes to the receiver and castProgress syncs the server (FND-04015)', async () => {
    const cast = CastNative as unknown as Record<'play' | 'pause' | 'seek' | 'setRate', ReturnType<typeof vi.fn>>
    nativePlugin.getState.mockResolvedValue({ status: 'playing', itemId: 's-cast', currentTime: 300, duration: 600, error: null, rate: 1, playWhenReady: true })
    const syncSession = vi.fn().mockResolvedValue(undefined)
    const client = {
      startSession: vi.fn().mockResolvedValue({
        id: 's-cast',
        libraryItemId: 'b3',
        displayTitle: 'Cast Book',
        currentTime: 0,
        audioTracks: [{ index: 0, contentUrl: '/api/items/b3/file/f1', duration: 600 }]
      }),
      closeSession: vi.fn().mockResolvedValue(undefined),
      syncSession,
      getAccessToken: () => 'token',
      getServerUrl: () => 'https://books.test'
    } as unknown as AbsClient
    const authValue: AuthContextValue = {
      state: { status: 'authenticated', serverUrl: 'https://books.test' },
      client,
      acquisitionClient: null,
      login: vi.fn(),
      logout: vi.fn()
    }

    let api: ReturnType<typeof usePlayer> | null = null
    function Capture() {
      api = usePlayer()
      return <span data-testid="captured-cast-transport">captured</span>
    }
    render(
      <AuthContext.Provider value={authValue}>
        <PlayerProvider>
          <Capture />
        </PlayerProvider>
      </AuthContext.Provider>
    )
    await screen.findByTestId('captured-cast-transport')
    await act(async () => {
      await api!.play('b3')
    })
    await act(async () => {
      await api!.connectCast()
    })
    nativePlugin.pause.mockClear()
    nativePlugin.seek.mockClear()

    await act(async () => {
      api!.pause()
      await api!.resume()
      api!.seek(450)
      api!.setRate(1.5)
    })
    expect(cast.pause).toHaveBeenCalledTimes(1)
    expect(cast.play).toHaveBeenCalledTimes(1)
    expect(cast.seek).toHaveBeenCalledWith({ seconds: 450 })
    expect(cast.setRate).toHaveBeenCalledWith({ rate: 1.5 })
    expect(nativePlugin.pause).not.toHaveBeenCalled()
    expect(nativePlugin.seek).not.toHaveBeenCalled()

    await act(async () => {
      castHandlers.castProgress({ currentTime: 460, playing: true, rate: 1.5 })
    })
    expect(syncSession).toHaveBeenCalledWith('s-cast', expect.objectContaining({ currentTime: 460 }))
  })
})
