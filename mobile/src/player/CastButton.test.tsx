import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const castNative = vi.hoisted(() => ({ isAvailable: vi.fn(), addListener: vi.fn() }))
vi.mock('../native/castPlugin', () => ({ default: castNative }))
vi.mock('./PlayerProvider', () => ({ usePlayer: vi.fn() }))

import { usePlayer } from './PlayerProvider'
import CastButton from './CastButton'

const mockUsePlayer = usePlayer as unknown as ReturnType<typeof vi.fn>

function setPlayer(overrides: Partial<Record<'connectCast' | 'disconnectCast' | 'isCasting' | 'canCast', ReturnType<typeof vi.fn>>> = {}) {
  const player = {
    connectCast: vi.fn().mockResolvedValue(undefined),
    disconnectCast: vi.fn().mockResolvedValue(undefined),
    isCasting: vi.fn().mockReturnValue(false),
    canCast: vi.fn().mockReturnValue(true),
    ...overrides
  }
  mockUsePlayer.mockReturnValue(player)
  return player
}

beforeEach(() => {
  castNative.isAvailable.mockResolvedValue({ available: true })
  castNative.addListener.mockResolvedValue({ remove: vi.fn().mockResolvedValue(undefined) })
})

afterEach(() => {
  vi.clearAllMocks()
})

describe('CastButton', () => {
  it('is shown and starts the handoff when Cast is available and the book is streamed', async () => {
    const player = setPlayer()
    render(<CastButton />)

    const button = await screen.findByTestId('player-cast')
    await userEvent.click(button)

    expect(player.connectCast).toHaveBeenCalledTimes(1)
    expect(player.disconnectCast).not.toHaveBeenCalled()
  })

  it('is hidden when the Cast plugin reports it is unavailable', async () => {
    castNative.isAvailable.mockResolvedValue({ available: false })
    setPlayer()
    render(<CastButton />)

    await waitFor(() => expect(castNative.isAvailable).toHaveBeenCalled())
    expect(screen.queryByTestId('player-cast')).not.toBeInTheDocument()
  })

  it('is hidden when the Cast plugin is not registered (web preview: isAvailable rejects)', async () => {
    castNative.isAvailable.mockRejectedValue(new Error('"Cast" plugin is not implemented on web'))
    setPlayer()
    render(<CastButton />)

    await waitFor(() => expect(castNative.isAvailable).toHaveBeenCalled())
    expect(screen.queryByTestId('player-cast')).not.toBeInTheDocument()
  })

  it('is hidden for an offline download or nothing loaded (canCast is false)', async () => {
    setPlayer({ canCast: vi.fn().mockReturnValue(false) })
    render(<CastButton />)

    await waitFor(() => expect(castNative.isAvailable).toHaveBeenCalled())
    expect(screen.queryByTestId('player-cast')).not.toBeInTheDocument()
  })

  it('ends the session instead of starting a second one while casting', async () => {
    const player = setPlayer({ isCasting: vi.fn().mockReturnValue(true) })
    render(<CastButton />)

    const button = await screen.findByRole('button', { name: 'Stop casting' })
    expect(button).toHaveAttribute('aria-pressed', 'true')
    await userEvent.click(button)

    expect(player.disconnectCast).toHaveBeenCalledTimes(1)
    expect(player.connectCast).not.toHaveBeenCalled()
  })

  it('re-reads the casting state when the receiver disconnects on its own', async () => {
    let casting = true
    setPlayer({ isCasting: vi.fn(() => casting) })
    render(<CastButton />)

    await screen.findByRole('button', { name: 'Stop casting' })
    await waitFor(() => expect(castNative.addListener).toHaveBeenCalledWith('disconnected', expect.any(Function)))
    const onDisconnected = castNative.addListener.mock.calls[0][1] as () => void

    casting = false
    act(() => onDisconnected())

    expect(await screen.findByRole('button', { name: 'Cast to a device' })).toHaveAttribute('aria-pressed', 'false')
  })
})
