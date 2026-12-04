import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { INITIAL_PLAYER_STATE, type PlayerState } from '../player/playerTypes'
import NowPlayingBanner from './NowPlayingBanner'

vi.mock('../player/PlayerProvider', () => ({ usePlayer: vi.fn() }))
vi.mock('../player/useNowPlayingMeta', () => ({ useNowPlayingMeta: vi.fn() }))

// Imported AFTER the mocks above so these are the mocked functions, not the real implementations.
import { usePlayer } from '../player/PlayerProvider'
import { useNowPlayingMeta } from '../player/useNowPlayingMeta'

const mockUsePlayer = usePlayer as unknown as ReturnType<typeof vi.fn>
const mockUseNowPlayingMeta = useNowPlayingMeta as unknown as ReturnType<typeof vi.fn>

function setPlayer(overrides: Partial<PlayerState>, handlers: { pause?: ReturnType<typeof vi.fn>; resume?: ReturnType<typeof vi.fn> } = {}) {
  const pause = handlers.pause ?? vi.fn()
  const resume = handlers.resume ?? vi.fn().mockResolvedValue(undefined)
  mockUsePlayer.mockReturnValue({ state: { ...INITIAL_PLAYER_STATE, ...overrides }, pause, resume })
  return { pause, resume }
}

/** Renders the banner plus a destination route, so a tap's navigation can be observed landing. */
function renderBanner(initialPath = '/libraries') {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <NowPlayingBanner />
      <Routes>
        <Route path="/downloads/:itemId/play" element={<div data-testid="downloads-play" />} />
        <Route path="*" element={<div data-testid="other-route" />} />
      </Routes>
    </MemoryRouter>
  )
}

beforeEach(() => {
  mockUseNowPlayingMeta.mockReturnValue({ title: 'Project Hail Mary', authorName: 'Andy Weir', coverUrl: null })
})

afterEach(() => {
  vi.clearAllMocks()
})

describe('NowPlayingBanner', () => {
  it('is hidden when the player is idle', () => {
    setPlayer({ status: 'idle', itemId: null })
    renderBanner()
    expect(screen.queryByTestId('now-playing-banner')).not.toBeInTheDocument()
  })

  it('is visible while playing', () => {
    setPlayer({ status: 'playing', itemId: 'b1' })
    renderBanner()
    expect(screen.getByTestId('now-playing-banner')).toBeInTheDocument()
    expect(screen.getByText('Project Hail Mary')).toBeInTheDocument()
  })

  it('stays visible while paused -- the tap-to-return affordance matters most then', () => {
    setPlayer({ status: 'paused', itemId: 'b1' })
    renderBanner()
    expect(screen.getByTestId('now-playing-banner')).toBeInTheDocument()
  })

  it('is hidden on the full player screen itself, to avoid a double player bar', () => {
    setPlayer({ status: 'playing', itemId: 'b1' })
    renderBanner('/library/lib1/item/b1/play')
    expect(screen.queryByTestId('now-playing-banner')).not.toBeInTheDocument()
  })

  it('is hidden on the offline full player screen too', () => {
    setPlayer({ status: 'playing', itemId: 'b1' })
    renderBanner('/downloads/b1/play')
    expect(screen.queryByTestId('now-playing-banner')).not.toBeInTheDocument()
  })

  it('tapping it navigates to the offline player route for the current item', async () => {
    const user = userEvent.setup()
    setPlayer({ status: 'playing', itemId: 'b1' })
    renderBanner()

    await user.click(screen.getByText('Project Hail Mary'))

    expect(await screen.findByTestId('downloads-play')).toBeInTheDocument()
  })

  it('a tap on the play/pause control pauses without navigating', async () => {
    const user = userEvent.setup()
    const { pause } = setPlayer({ status: 'playing', itemId: 'b1' })
    renderBanner()

    await user.click(screen.getByRole('button', { name: 'Pause' }))

    expect(pause).toHaveBeenCalledTimes(1)
    expect(screen.queryByTestId('downloads-play')).not.toBeInTheDocument()
  })

  it('a tap on the play/pause control resumes when paused', async () => {
    const user = userEvent.setup()
    const { resume } = setPlayer({ status: 'paused', itemId: 'b1' })
    renderBanner()

    await user.click(screen.getByRole('button', { name: 'Play' }))

    expect(resume).toHaveBeenCalledTimes(1)
  })
})
