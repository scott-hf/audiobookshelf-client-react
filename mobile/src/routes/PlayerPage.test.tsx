import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AbsClient } from '../api/absClient'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import { LOADING_TIMEOUT_MS, PlayerProvider, STALL_THRESHOLD_MS } from '../player/PlayerProvider'
import type { NativePlayerState } from '../player/playerTypes'
import { withClientDefaults } from '../test/absClientMock'
import { SettingsContext } from '../settings/SettingsProvider'
import { DefaultMobileSettings, type MobileSettings } from '../settings/settingsTypes'
import PlayerPage from './PlayerPage'

// Force the native branch of PlayerProvider.
vi.mock('@capacitor/core', () => ({
  Capacitor: { isNativePlatform: () => true },
  registerPlugin: () => ({})
}))

vi.mock('@capacitor/app', () => ({
  App: { addListener: vi.fn().mockResolvedValue({ remove: () => Promise.resolve() }) }
}))

const nativePlugin = vi.hoisted(() => ({
  load: vi.fn(),
  play: vi.fn(),
  pause: vi.fn(),
  seek: vi.fn(),
  setRate: vi.fn(),
  stop: vi.fn(),
  setSleepTimer: vi.fn(),
  getState: vi.fn(),
  addListener: vi.fn()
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

const downloadedItems = vi.hoisted(() => ({ localItems: [] as Array<Record<string, unknown>> }))

vi.mock('../downloads/DownloadProvider', () => ({
  useDownloads: () => ({
    queue: [],
    localItems: downloadedItems.localItems,
    pause: vi.fn(),
    resume: vi.fn(),
    cancel: vi.fn(),
    download: vi.fn(),
    isLocal: () => false
  })
}))

type SessionResult = { id: string; currentTime: number; audioTracks: Array<{ index: number; contentUrl: string; duration: number }> }

function makeSession(id = 's1'): SessionResult {
  return { id, currentTime: 0, audioTracks: [{ index: 0, contentUrl: '/api/items/b1/file/f1', duration: 3600 }] }
}

/** Pushes a native `playerState` event through whichever listener the provider registered. */
function emit(state: Partial<NativePlayerState> & Pick<NativePlayerState, 'state'>): void {
  const call = nativePlugin.addListener.mock.calls.filter(([event]) => event === 'playerState').at(-1)
  if (!call) throw new Error('no playerState listener registered')
  const listener = call[1] as (state: NativePlayerState) => void
  act(() => {
    listener({ currentTime: 0, duration: 3600, playbackRate: 1, playWhenReady: false, ...state })
  })
}

function renderPlayer(startSession: ReturnType<typeof vi.fn> = vi.fn().mockResolvedValue(makeSession()), libraryItem?: Record<string, unknown>, settings?: MobileSettings) {
  const client = withClientDefaults({
    startSession,
    closeSession: vi.fn().mockResolvedValue(undefined),
    syncSession: vi.fn().mockResolvedValue(undefined),
    getLibraryItem: libraryItem ? vi.fn().mockResolvedValue(libraryItem) : vi.fn().mockRejectedValue(new Error('offline'))
  } as unknown as Partial<AbsClient>)
  const authValue: AuthContextValue = {
    state: { status: 'authenticated', serverUrl: 'https://books.test' },
    client,
    acquisitionClient: null,
    login: vi.fn(),
    logout: vi.fn()
  }
  const page = (
    <PlayerProvider>
      <MemoryRouter initialEntries={['/player/b1']}>
        <Routes>
          <Route path="/player/:itemId" element={<PlayerPage />} />
        </Routes>
      </MemoryRouter>
    </PlayerProvider>
  )
  const rendered = render(
    <AuthContext.Provider value={authValue}>
      {settings ? <SettingsContext.Provider value={{ settings, update: vi.fn() }}>{page}</SettingsContext.Provider> : page}
    </AuthContext.Provider>
  )
  return { startSession, ...rendered }
}

/** Waits for play() to finish loading, then reports native buffering/playing like ExoPlayer would. */
async function settleLoaded() {
  await waitFor(() => expect(nativePlugin.play).toHaveBeenCalled())
  nativePlugin.play.mockClear()
}

beforeEach(() => {
  vi.clearAllMocks()
  downloadedItems.localItems = []
  nativePlugin.load.mockResolvedValue(undefined)
  nativePlugin.play.mockResolvedValue(undefined)
  nativePlugin.pause.mockResolvedValue(undefined)
  nativePlugin.seek.mockResolvedValue(undefined)
  nativePlugin.setRate.mockResolvedValue(undefined)
  nativePlugin.stop.mockResolvedValue(undefined)
  nativePlugin.setSleepTimer.mockResolvedValue(undefined)
  nativePlugin.getState.mockResolvedValue({ status: 'idle', itemId: null, currentTime: 0, duration: 0, error: null, rate: 1, playWhenReady: false })
  nativePlugin.addListener.mockResolvedValue({ remove: () => Promise.resolve() })
})

afterEach(() => {
  vi.useRealTimers()
})

describe('PlayerPage offline metadata fallback', () => {
  it('shows the downloaded manifest title, author and local cover when the server item is unreachable', async () => {
    downloadedItems.localItems = [
      {
        libraryItemId: 'b1',
        serverConnectionId: 'https://books.test',
        folderUri: '/d/b1',
        manifestJson: JSON.stringify({
          title: 'Offline Title',
          author: 'Offline Author',
          coverPath: '/d/b1/cover.jpg',
          tracks: [{ trackIndex: 0, path: '/d/b1/a.mp3', duration: 3600 }]
        }),
        completedAt: 1
      }
    ]
    renderPlayer()
    expect(await screen.findByRole('heading', { name: 'Offline Title' })).toBeInTheDocument()
    expect(screen.getByText('Offline Author')).toBeInTheDocument()
    expect(document.querySelector('img')?.getAttribute('src')).toContain('/d/b1/cover.jpg')
  })
})

describe('PlayerPage transport controls (native)', () => {
  it('shows Pause and a spinner while buffering with intent to play, and a tap pauses', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()

    emit({ state: 'buffering', currentTime: 12, playWhenReady: true })

    const button = await screen.findByRole('button', { name: 'Pause' })
    expect(button).toBeEnabled()
    expect(screen.getByTestId('player-spinner')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Play' })).not.toBeInTheDocument()

    await user.click(button)

    expect(nativePlugin.pause).toHaveBeenCalledTimes(1)
    expect(nativePlugin.play).not.toHaveBeenCalled()
    // Optimistic: the button flips to Play immediately, before any native event confirms it.
    expect(await screen.findByRole('button', { name: 'Play' })).toBeEnabled()
    expect(screen.getByTestId('player-spinner')).toBeInTheDocument()

    // Reconciles on the next native event.
    emit({ state: 'buffering', currentTime: 12, playWhenReady: false })
    expect(screen.getByRole('button', { name: 'Play' })).toBeInTheDocument()
  })

  it('shows an enabled Play button while buffering without intent to play, and a tap plays', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()

    emit({ state: 'buffering', playWhenReady: false })
    const button = await screen.findByRole('button', { name: 'Play' })
    expect(button).toBeEnabled()

    await user.click(button)
    expect(nativePlugin.play).toHaveBeenCalledTimes(1)
    expect(await screen.findByRole('button', { name: 'Pause' })).toBeInTheDocument()
  })

  it('restarts from the Play button after playback ended', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()

    emit({ state: 'ended', currentTime: 3600 })
    await user.click(await screen.findByRole('button', { name: 'Play' }))

    // The native play() handles STATE_ENDED (seek to 0) -- JS must still just ask it to play.
    expect(nativePlugin.play).toHaveBeenCalledTimes(1)
  })

  it('offers Retry from the error state and re-runs play(itemId) with a fresh session', async () => {
    const user = userEvent.setup()
    const startSession = vi.fn().mockResolvedValueOnce(makeSession('s1')).mockResolvedValueOnce(makeSession('s2'))
    renderPlayer(startSession)
    await settleLoaded()

    emit({ state: 'error', error: 'Source error' })
    expect(await screen.findByRole('alert')).toHaveTextContent('Source error')

    await user.click(screen.getByRole('button', { name: 'Retry' }))

    await waitFor(() => expect(startSession).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(nativePlugin.load).toHaveBeenCalledTimes(2))
    expect(nativePlugin.load.mock.calls[1][0].session.id).toBe('s2')
  })

  it('surfaces a rejected plugin call instead of swallowing it, and restores the button', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()

    emit({ state: 'playing', currentTime: 5, playWhenReady: true })
    nativePlugin.pause.mockRejectedValueOnce(new Error('Native player service not bound yet'))

    await user.click(await screen.findByRole('button', { name: 'Pause' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Native player service not bound yet')
    // The optimistic flip was reverted: playback is still going.
    expect(screen.getByRole('button', { name: 'Pause' })).toBeInTheDocument()
  })

  it('surfaces a rejected play() from the Play button', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()

    emit({ state: 'paused', currentTime: 5, playWhenReady: false })
    nativePlugin.play.mockRejectedValueOnce({ message: 'Native player service not bound yet' })

    await user.click(await screen.findByRole('button', { name: 'Play' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Native player service not bound yet')
  })

  it('jumps relative to the latest native position, not a stale one', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()

    emit({ state: 'playing', currentTime: 0, playWhenReady: true })
    // Ten minutes of playback arrive as position ticks with no state change.
    emit({ state: 'playing', currentTime: 300, playWhenReady: true })
    emit({ state: 'playing', currentTime: 600, playWhenReady: true })

    await user.click(screen.getByRole('button', { name: 'Jump forward' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 630 })

    // Back-to-back jumps build on the optimistic position rather than the last native snapshot.
    await user.click(screen.getByRole('button', { name: 'Jump forward' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 660 })

    await user.click(screen.getByRole('button', { name: 'Jump backward' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 650 })
  })
})

// jsdom does no layout, so these pin the STRUCTURE the "controls visible without scrolling" fix
// relies on (a non-scrolling, non-shrinking controls dock beside a self-scrolling info region),
// not any pixel position. Whether the controls actually land on screen is a device check.
describe('PlayerPage layout (structural guarantees)', () => {
  const SCROLLING = /(^|\s)overflow(-y)?-(auto|scroll|hidden)(\s|$)/

  function ancestorsOf(element: HTMLElement): HTMLElement[] {
    const chain: HTMLElement[] = []
    for (let node = element.parentElement; node && node !== document.body; node = node.parentElement) chain.push(node)
    return chain
  }

  it('renders every transport control inside a shrink-0 dock that has no scrolling ancestor', async () => {
    renderPlayer()
    await settleLoaded()
    emit({ state: 'playing', currentTime: 65, duration: 3600, playWhenReady: true })

    const dock = screen.getByTestId('player-controls')
    expect(dock.className).toContain('shrink-0')

    for (const control of [
      screen.getByRole('button', { name: 'Pause' }),
      screen.getByRole('button', { name: 'Jump backward' }),
      screen.getByRole('button', { name: 'Jump forward' }),
      screen.getByRole('slider', { name: 'Seek' }),
      screen.getByText('1:05'),
      screen.getByText('1:00:00')
    ]) {
      expect(dock).toContainElement(control)
    }

    // Neither the dock nor anything above it may scroll or clip it: the controls must not be able
    // to move out of view by scrolling a region they sit in.
    for (const node of [dock, ...ancestorsOf(dock)]) expect(node.className).not.toMatch(SCROLLING)
  })

  it('keeps the cover and metadata in a separate self-scrolling region that does not contain the controls', async () => {
    downloadedItems.localItems = [
      {
        libraryItemId: 'b1',
        serverConnectionId: 'https://books.test',
        folderUri: '/d/b1',
        manifestJson: JSON.stringify({
          title: 'Long Book',
          author: 'An Author',
          coverPath: '/d/b1/cover.jpg',
          tracks: [{ trackIndex: 0, path: '/d/b1/a.mp3', duration: 3600 }]
        }),
        completedAt: 1
      }
    ]
    renderPlayer()
    const heading = await screen.findByRole('heading', { name: 'Long Book' })

    const info = screen.getByTestId('player-info')
    const dock = screen.getByTestId('player-controls')
    expect(info.className).toMatch(/overflow-y-auto/)
    expect(info.className).toContain('min-h-0')
    expect(info.className).toContain('flex-1')
    expect(info).toContainElement(heading)
    expect(info).toContainElement(screen.getByText('An Author'))
    expect(info).toContainElement(document.querySelector('img'))
    expect(info).not.toContainElement(dock)
    expect(dock).not.toContainElement(info)

    // Siblings under one flex-column root, info first, so the dock is the bottom-most item and
    // the root fills the shell's scroll area (h-full) with a floor (min-h-*) below which the
    // shell's own scrolling takes over instead of clipping the dock.
    const root = info.parentElement as HTMLElement
    expect(dock.parentElement).toBe(root)
    expect(Array.from(root.children)).toEqual([info, dock])
    expect(root.className).toContain('flex-col')
    expect(root.className).toContain('h-full')
    expect(root.className).toMatch(/min-h-\[/)
  })

  it('caps the cover height by the viewport rather than its width', async () => {
    renderPlayer()
    await settleLoaded()
    const coverFrame = screen.getByTestId('player-info').firstElementChild as HTMLElement
    expect(coverFrame.className).toMatch(/h-\[min\(\d+dvh,/)
    expect(coverFrame.className).toContain('shrink-0')
  })

  // jsdom does no layout and does not evaluate media queries, so this guards the contract rather
  // than the pixels: in a viewport too short to stack (phone landscape), the single column becomes
  // two side by side. Measured on device before this, the speed/sleep row sat behind the tab bar
  // until you scrolled 161px and the cover was squeezed to a ~100px sliver.
  it('splits into two columns when the viewport is too short to stack', async () => {
    renderPlayer()
    await settleLoaded()

    const info = screen.getByTestId('player-info')
    const dock = screen.getByTestId('player-controls')
    const root = info.parentElement as HTMLElement
    const coverFrame = info.firstElementChild as HTMLElement

    // Row, and without the 15rem floor that would otherwise force the shell to scroll.
    expect(root.className).toContain('short:flex-row')
    expect(root.className).toContain('short:min-h-0')
    // Side by side, so neither is stacked below the other.
    expect(info.className).toContain('short:w-1/2')
    expect(dock.className).toContain('short:w-1/2')
    // With no dock beneath it, the cover takes the column's remaining height instead of a dvh cap.
    expect(coverFrame.className).toContain('short:flex-1')
    expect(coverFrame.className).toContain('short:min-h-0')
    // Still siblings, still in the same order: the portrait contract above is unchanged.
    expect(Array.from(root.children)).toEqual([info, dock])
  })

  it('keeps an error and its Retry button inside the dock so both stay on screen together', async () => {
    renderPlayer()
    await settleLoaded()
    emit({ state: 'error', error: 'Source error' })

    const dock = screen.getByTestId('player-controls')
    expect(dock).toContainElement(await screen.findByRole('alert'))
    expect(dock).toContainElement(screen.getByRole('button', { name: 'Retry' }))
  })
})

describe('PlayerPage watchdogs (native)', () => {
  it('reports a stall once buffering with intent to play outlasts the threshold', async () => {
    renderPlayer()
    await settleLoaded()

    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    emit({ state: 'buffering', playWhenReady: true })
    expect(screen.getByText('Buffering…')).toBeInTheDocument()

    // Position ticks while buffering must not restart the clock.
    act(() => {
      vi.advanceTimersByTime(STALL_THRESHOLD_MS - 1_000)
    })
    emit({ state: 'buffering', currentTime: 1, playWhenReady: true })
    act(() => {
      vi.advanceTimersByTime(1_000)
    })

    expect(screen.getByText('Still buffering. Check your connection.')).toBeInTheDocument()

    emit({ state: 'playing', currentTime: 2, playWhenReady: true })
    expect(screen.getByText('Playing')).toBeInTheDocument()
  })

  it('turns a hung session request into an error with a retry path', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    const startSession = vi.fn().mockReturnValue(new Promise(() => {}))
    renderPlayer(startSession)

    await act(async () => {
      for (let i = 0; i < 10; i++) await Promise.resolve()
    })
    expect(screen.getByText('Loading…')).toBeInTheDocument()

    await act(async () => {
      vi.advanceTimersByTime(LOADING_TIMEOUT_MS + 1)
      await Promise.resolve()
    })

    expect(screen.getByRole('alert')).toHaveTextContent('Loading took too long')
    expect(screen.getByRole('button', { name: 'Retry' })).toBeEnabled()
  })
})

describe('PlayerPage lifecycle', () => {
  /**
   * The page is mounted only on the `/play` routes, so every tab tap unmounts it. It used to call
   * `close()` on unmount, which stopped playback outright -- tapping Downloads mid-book killed the
   * audio. Audio belongs to the native foreground service and must outlive this page.
   */
  it('does not stop playback when the page unmounts', async () => {
    const { unmount } = renderPlayer()
    await settleLoaded()
    emit({ state: 'playing', currentTime: 42, playWhenReady: true })
    // `play()` tears the previous item down itself (`stop({ keepForeground: true })`) before
    // loading, so only what the unmount does is interesting here.
    nativePlugin.stop.mockClear()

    unmount()
    await act(async () => {
      await Promise.resolve()
    })

    expect(nativePlugin.stop).not.toHaveBeenCalled()
  })
})

/** An expanded single-file m4b with three chapters, as `getLibraryItem` returns it. */
function chapteredItem(
  chapters = [
    { id: 0, start: 0, end: 600, title: 'Opening Credits' },
    { id: 1, start: 600, end: 1800, title: 'An Unexpected Party' },
    { id: 2, start: 1800, end: 3600, title: 'Roast Mutton' }
  ]
) {
  return {
    id: 'b1',
    media: {
      metadata: { title: 'The Hobbit', authorName: 'J. R. R. Tolkien' },
      chapters,
      tracks: [{ index: 1, startOffset: 0, duration: 3600 }]
    }
  }
}

describe('PlayerPage chapters and previous/next track', () => {
  it('shows the playing chapter and where it sits in the book', async () => {
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })

    const toggle = await screen.findByTestId('player-chapter-toggle')
    expect(toggle).toHaveTextContent('An Unexpected Party')
    expect(toggle).toHaveTextContent('2 of 3')
  })

  it('scopes the seek bar and its two clocks to the chapter being played', async () => {
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    // 700 s of the book = 100 s into "An Unexpected Party" (600-1800), 1100 s left of it.
    emit({ state: 'playing', currentTime: 700, duration: 3600, playWhenReady: true })
    await screen.findByTestId('player-chapter-toggle')

    const seekBar = screen.getByRole('slider', { name: 'Seek' })
    expect(seekBar).toHaveAttribute('min', '600')
    expect(seekBar).toHaveAttribute('max', '1800')
    expect(seekBar).toHaveValue('700')
    expect(screen.getByTestId('player-chapter-elapsed')).toHaveTextContent('1:40')
    expect(screen.getByTestId('player-chapter-remaining')).toHaveTextContent('-18:20')
    // The whole-book position is still on screen, in the middle.
    expect(screen.getByTestId('player-book-time')).toHaveTextContent('11:40 / 1:00:00')
  })

  it('rescopes the bar when the chapter changes', async () => {
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, duration: 3600, playWhenReady: true })
    await screen.findByTestId('player-chapter-toggle')

    emit({ state: 'playing', currentTime: 1900, duration: 3600, playWhenReady: true })
    const seekBar = screen.getByRole('slider', { name: 'Seek' })
    expect(seekBar).toHaveAttribute('min', '1800')
    expect(seekBar).toHaveAttribute('max', '3600')
    expect(screen.getByTestId('player-chapter-elapsed')).toHaveTextContent('1:40')
  })

  it('spans the whole book when there are no chapters to scope to', async () => {
    renderPlayer(undefined, chapteredItem([]))
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, duration: 3600, playWhenReady: true })
    await screen.findByRole('heading', { name: 'The Hobbit' })

    const seekBar = screen.getByRole('slider', { name: 'Seek' })
    expect(seekBar).toHaveAttribute('min', '0')
    expect(seekBar).toHaveAttribute('max', '3600')
    expect(screen.getByTestId('player-chapter-elapsed')).toHaveTextContent('11:40')
    expect(screen.getByTestId('player-chapter-remaining')).toHaveTextContent('1:00:00')
    expect(screen.queryByTestId('player-book-time')).not.toBeInTheDocument()
  })

  it('next track skips to the start of the next chapter', async () => {
    const user = userEvent.setup()
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })
    await screen.findByTestId('player-chapter-toggle')

    await user.click(screen.getByRole('button', { name: 'Next Chapter' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 1800 })
    // Now in the last chapter: there is no next track.
    expect(screen.getByTestId('player-chapter-toggle')).toHaveTextContent('Roast Mutton')
    expect(screen.getByRole('button', { name: 'Next Chapter' })).toBeDisabled()
  })

  it('previous track restarts the chapter, and goes to the previous one right after a chapter starts', async () => {
    const user = userEvent.setup()
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })
    await screen.findByTestId('player-chapter-toggle')

    await user.click(screen.getByRole('button', { name: 'Previous Chapter' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 600 })

    // A second press straight away, at the chapter's start, goes back one chapter.
    await user.click(screen.getByRole('button', { name: 'Previous Chapter' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 0 })
    expect(screen.getByTestId('player-chapter-toggle')).toHaveTextContent('Opening Credits')
  })

  it('lists every chapter and seeks to the one tapped', async () => {
    const user = userEvent.setup()
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })

    await user.click(await screen.findByTestId('player-chapter-toggle'))
    const list = screen.getByRole('list')
    // The list takes the cover's place in the scrolling info region, never the controls dock.
    expect(screen.getByTestId('player-info')).toContainElement(list)
    expect(within(list).getAllByRole('button')).toHaveLength(3)
    expect(within(list).getByRole('button', { name: /An Unexpected Party/ })).toHaveAttribute('aria-current', 'true')

    await user.click(within(list).getByRole('button', { name: /Roast Mutton/ }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 1800 })
    expect(screen.queryByRole('list')).not.toBeInTheDocument()
  })

  it('treats each audio file as a track when a downloaded multi-file book has no chapters', async () => {
    const user = userEvent.setup()
    downloadedItems.localItems = [
      {
        libraryItemId: 'b1',
        serverConnectionId: 'https://books.test',
        folderUri: '/d/b1',
        manifestJson: JSON.stringify({
          title: 'Dracula',
          tracks: [
            { trackIndex: 0, path: '/d/b1/01.mp3', duration: 1200 },
            { trackIndex: 1, path: '/d/b1/02.mp3', duration: 1300 }
          ]
        }),
        completedAt: 1
      }
    ]
    renderPlayer()
    await settleLoaded()
    emit({ state: 'playing', currentTime: 100, duration: 2500, playWhenReady: true })

    expect(await screen.findByTestId('player-chapter-toggle')).toHaveTextContent('Track 1')
    await user.click(screen.getByRole('button', { name: 'Next Chapter' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 1200 })
  })

  it('offers no track skipping for a single-file book without chapters', async () => {
    renderPlayer(undefined, chapteredItem([]))
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })
    await screen.findByRole('heading', { name: 'The Hobbit' })

    expect(screen.queryByTestId('player-chapter-toggle')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Previous Chapter' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Next Chapter' })).toBeDisabled()
  })

  it('keeps a many-chaptered book scoped to the short chapter it is in', async () => {
    const manyChapters = Array.from({ length: 121 }, (_, index) => ({ id: index, start: index * 10, end: (index + 1) * 10, title: `Ch ${index + 1}` }))

    renderPlayer(undefined, chapteredItem(manyChapters))
    await settleLoaded()
    emit({ state: 'playing', currentTime: 5, duration: 1210, playWhenReady: true })
    expect(await screen.findByTestId('player-chapter-toggle')).toHaveTextContent('1 of 121')

    // 10 s of bar instead of 1210: the whole point of scoping -- on the full span these chapters
    // were a pixel apart.
    const seekBar = screen.getByRole('slider', { name: 'Seek' })
    expect(seekBar).toHaveAttribute('min', '0')
    expect(seekBar).toHaveAttribute('max', '10')
  })

  it('scopes to the one chapter when a single chapter covers the book', async () => {
    renderPlayer(undefined, chapteredItem([{ id: 0, start: 0, end: 3600, title: 'Whole Book' }]))
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })
    expect(await screen.findByTestId('player-chapter-toggle')).toHaveTextContent('1 of 1')
    expect(screen.getByRole('slider', { name: 'Seek' })).toHaveAttribute('max', '3600')
    expect(screen.getByRole('button', { name: 'Next Chapter' })).toBeDisabled()
  })

  it('uses the chapters stored in the download manifest when the server item is unreachable', async () => {
    const user = userEvent.setup()
    downloadedItems.localItems = [
      {
        libraryItemId: 'b1',
        serverConnectionId: 'https://books.test',
        folderUri: '/d/b1',
        manifestJson: JSON.stringify({
          title: 'Offline Book',
          tracks: [{ trackIndex: 0, path: '/d/b1/a.m4b', duration: 3600 }],
          chapters: [
            { id: 0, start: 0, end: 1000, title: 'One' },
            { id: 1, start: 1000, end: 3600, title: 'Two' }
          ]
        }),
        completedAt: 1
      }
    ]
    renderPlayer()
    await settleLoaded()
    emit({ state: 'playing', currentTime: 50, playWhenReady: true })

    expect(await screen.findByTestId('player-chapter-toggle')).toHaveTextContent('One')
    await user.click(screen.getByRole('button', { name: 'Next Chapter' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 1000 })
  })

  it('treats each audio file as a track for a streamed multi-file book without chapters', async () => {
    const user = userEvent.setup()
    const item = {
      id: 'b1',
      media: {
        metadata: { title: 'Dracula' },
        chapters: [],
        tracks: [
          { index: 1, startOffset: 0, duration: 1200 },
          { index: 2, startOffset: 1200, duration: 1300 }
        ]
      }
    }
    renderPlayer(undefined, item)
    await settleLoaded()
    emit({ state: 'playing', currentTime: 1500, duration: 2500, playWhenReady: true })

    expect(await screen.findByTestId('player-chapter-toggle')).toHaveTextContent('Track 2')
    expect(screen.getByRole('button', { name: 'Next Chapter' })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Previous Chapter' }))
    expect(nativePlugin.seek).toHaveBeenLastCalledWith({ seconds: 1200 })
  })

  it('keeps previous/next enabled while buffering', async () => {
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'buffering', currentTime: 700, playWhenReady: true })
    await screen.findByTestId('player-chapter-toggle')
    // Buffering is not disabled (the user may still skip away from a stalled buffer).
    expect(screen.getByRole('button', { name: 'Next Chapter' })).toBeEnabled()
  })

  it('puts previous/next track on either side of the jump controls, in the dock', async () => {
    renderPlayer(undefined, chapteredItem())
    await settleLoaded()
    emit({ state: 'playing', currentTime: 700, playWhenReady: true })
    await screen.findByTestId('player-chapter-toggle')

    const row = screen.getByRole('button', { name: 'Pause' }).parentElement as HTMLElement
    expect(screen.getByTestId('player-controls')).toContainElement(row)
    expect(Array.from(row.children).map((child) => child.getAttribute('aria-label'))).toEqual([
      'Previous Chapter',
      'Jump backward',
      'Pause',
      'Jump forward',
      'Next Chapter'
    ])
  })
})

describe('PlayerPage sleep timer', () => {
  it('offers several durations and sends the chosen one to the player', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()
    emit({ state: 'playing', currentTime: 0, playWhenReady: true })

    // Closed by default: the durations only appear once the user asks for them.
    expect(screen.queryByTestId('sleep-timer-options')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Set a sleep timer' }))

    // 30 used to be the only choice there was.
    for (const minutes of [5, 10, 15, 30, 45, 60, 90]) {
      expect(screen.getByRole('button', { name: `${minutes}m` })).toBeInTheDocument()
    }

    await user.click(screen.getByRole('button', { name: '45m' }))

    // No SettingsProvider here, so the defaults (all three behaviours on) go through to native.
    expect(nativePlugin.setSleepTimer).toHaveBeenCalledWith({ seconds: 45 * 60, shakeReset: true, activityReset: true, fadeOut: true })
    expect(screen.getByRole('button', { name: 'Sleep timer set to 45 minutes' })).toBeInTheDocument()
    expect(screen.queryByTestId('sleep-timer-options')).not.toBeInTheDocument()
  })

  it('passes the Settings toggles through and marks the Settings default duration', async () => {
    const user = userEvent.setup()
    const settings = { ...DefaultMobileSettings, sleepTimerDefaultMs: 20 * 60000, sleepTimerShakeReset: false, sleepTimerFadeOut: false }
    renderPlayer(undefined, undefined, settings)
    await settleLoaded()
    emit({ state: 'playing', currentTime: 0, playWhenReady: true })

    await user.click(screen.getByRole('button', { name: 'Set a sleep timer' }))
    // 20 is not in the fixed list: it is offered, and marked as the default.
    const twenty = screen.getByRole('button', { name: '20m' })
    expect(twenty).toHaveAttribute('data-default', 'true')
    expect(screen.getByRole('button', { name: '15m' })).not.toHaveAttribute('data-default')

    await user.click(twenty)
    expect(nativePlugin.setSleepTimer).toHaveBeenCalledWith({ seconds: 20 * 60, shakeReset: false, activityReset: true, fadeOut: false })
  })

  it('marks a default that is already in the list without duplicating it', async () => {
    const user = userEvent.setup()
    renderPlayer(undefined, undefined, { ...DefaultMobileSettings, sleepTimerDefaultMs: 30 * 60000 })
    await settleLoaded()
    emit({ state: 'playing', currentTime: 0, playWhenReady: true })

    await user.click(screen.getByRole('button', { name: 'Set a sleep timer' }))
    expect(screen.getAllByRole('button', { name: '30m' })).toHaveLength(1)
    expect(screen.getByRole('button', { name: '30m' })).toHaveAttribute('data-default', 'true')
  })

  it('clears the timer from the Off choice', async () => {
    const user = userEvent.setup()
    renderPlayer()
    await settleLoaded()
    emit({ state: 'playing', currentTime: 0, playWhenReady: true })

    await user.click(screen.getByRole('button', { name: 'Set a sleep timer' }))
    await user.click(screen.getByRole('button', { name: '15m' }))
    await user.click(screen.getByRole('button', { name: 'Sleep timer set to 15 minutes' }))
    await user.click(screen.getByRole('button', { name: 'Off' }))

    expect(nativePlugin.setSleepTimer).toHaveBeenLastCalledWith({ seconds: null })
    expect(screen.getByRole('button', { name: 'Set a sleep timer' })).toBeInTheDocument()
  })
})
