import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AbsClient } from '../api/absClient'
import type { PlayerSnapshot } from './playerTypes'
import { createNativeProgressSync } from './nativeProgressSync'

function snapshot(overrides: Partial<PlayerSnapshot> = {}): PlayerSnapshot {
  return { status: 'playing', itemId: 'b1', currentTime: 0, duration: 3600, error: null, rate: 1, playWhenReady: true, ...overrides }
}

function fakeApi(): AbsClient {
  return {
    getLibraries: vi.fn(),
    getLibraryItems: vi.fn(),
    getLibraryItem: vi.fn(),
    startSession: vi.fn(),
    syncSession: vi.fn().mockResolvedValue(undefined),
    closeSession: vi.fn().mockResolvedValue(undefined),
    authorizedStreamUrl: vi.fn(),
    getServerUrl: vi.fn(() => 'https://books.test'),
    getAccessToken: vi.fn(() => 'token')
  } as unknown as AbsClient
}

describe('native progress sync', () => {
  let api: AbsClient

  beforeEach(() => {
    vi.useFakeTimers()
    api = fakeApi()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('delegated to native: never syncs (native counts timeListened), closes with the position only', async () => {
    const sync = createNativeProgressSync(api, 's1', { delegatedToNative: true })
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'playing', currentTime: 30 }))
    await vi.advanceTimersByTimeAsync(60_000)
    sync.observe(snapshot({ status: 'paused', currentTime: 42 }))
    sync.observe(snapshot({ status: 'error', currentTime: 42 }))
    await sync.flush()
    expect(api.syncSession).not.toHaveBeenCalled()

    // An idle snapshot (native stop() precedes close) must not zero the position.
    sync.observe(snapshot({ status: 'idle', currentTime: 0 }))
    await sync.close()
    expect(api.closeSession).toHaveBeenCalledWith('s1', { currentTime: 42, timeListened: 0 })
  })

  it('starts a periodic sync once playing begins', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'playing', currentTime: 30 }))
    await vi.advanceTimersByTimeAsync(15_000)
    expect(api.syncSession).toHaveBeenCalledWith('s1', expect.objectContaining({ currentTime: 30, timeListened: 30 }))
  })

  it('pausing syncs the current position immediately and stops the timer', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'paused', currentTime: 7 }))
    expect(api.syncSession).toHaveBeenCalledWith('s1', expect.objectContaining({ currentTime: 7, timeListened: 7 }))
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockClear()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(api.syncSession).not.toHaveBeenCalled()
  })

  it('an error snapshot reports the preserved position once and stops the timer', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'error', currentTime: 42 }))
    expect(api.syncSession).toHaveBeenCalledWith('s1', expect.objectContaining({ currentTime: 42, timeListened: 42 }))
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockClear()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(api.syncSession).not.toHaveBeenCalled()
  })

  it('ended snapshots stop the timer without a sync call', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'ended', currentTime: 3600 }))
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockClear()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(api.syncSession).not.toHaveBeenCalled()
  })

  it('flush reports the current position now and leaves the session and timer running', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'playing', currentTime: 9 }))
    await sync.flush()

    expect(api.syncSession).toHaveBeenCalledTimes(1)
    expect(api.syncSession).toHaveBeenCalledWith('s1', expect.objectContaining({ currentTime: 9, timeListened: 9 }))
    expect(api.closeSession).not.toHaveBeenCalled()

    // Not double-counted by the next periodic sync, which keeps firing.
    sync.observe(snapshot({ status: 'playing', currentTime: 20 }))
    await vi.advanceTimersByTimeAsync(15_000)
    expect(api.syncSession).toHaveBeenCalledTimes(2)
    expect(api.syncSession).toHaveBeenLastCalledWith('s1', expect.objectContaining({ currentTime: 20, timeListened: 11 }))
  })

  it('flush does nothing when no time has been listened since the last report', async () => {
    const sync = createNativeProgressSync(api, 's1')
    await sync.flush()
    sync.observe(snapshot({ status: 'playing', currentTime: 5 }))
    await sync.flush()
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockClear()
    await sync.flush()
    expect(api.syncSession).not.toHaveBeenCalled()
  })

  it('flush never rejects when the server rejects', async () => {
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockRejectedValue(new Error('server gone'))
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 12 }))
    await expect(sync.flush()).resolves.toBeUndefined()
    expect(api.syncSession).toHaveBeenCalledTimes(1)
  })

  it('a failing periodic sync is swallowed instead of becoming an unhandled rejection', async () => {
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockRejectedValue(new Error('server gone'))
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'playing', currentTime: 15 }))
    // An unhandled rejection would fail the vitest run; reaching the assertion means it was caught.
    await vi.advanceTimersByTimeAsync(15_000)
    expect(api.syncSession).toHaveBeenCalledTimes(1)
  })

  it('flush after close does not report to the closed session', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 12 }))
    await sync.close()
    await sync.flush()
    expect(api.syncSession).not.toHaveBeenCalled()
  })

  it('close reports final progress and stops the timer', async () => {
    const sync = createNativeProgressSync(api, 's1')
    sync.observe(snapshot({ status: 'playing', currentTime: 0 }))
    sync.observe(snapshot({ status: 'playing', currentTime: 12 }))
    await sync.close()
    expect(api.closeSession).toHaveBeenCalledWith('s1', expect.objectContaining({ currentTime: 12, timeListened: 12 }))
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockClear()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(api.syncSession).not.toHaveBeenCalled()
  })

  it('reportCastProgress (JS-owned sync) reports the receiver position and the advance as time listened', async () => {
    const sync = createNativeProgressSync(api, 's1')
    await sync.reportCastProgress(100)
    expect(api.syncSession).toHaveBeenLastCalledWith('s1', { currentTime: 100, timeListened: 30 })
    await sync.reportCastProgress(110)
    expect(api.syncSession).toHaveBeenLastCalledWith('s1', { currentTime: 110, timeListened: 10 })
    // A pause on the receiver reports the same position: nothing new listened, nothing sent.
    await sync.reportCastProgress(110)
    expect(api.syncSession).toHaveBeenCalledTimes(2)
    await sync.close()
    await sync.reportCastProgress(120)
    expect(api.syncSession).toHaveBeenCalledTimes(2)
  })

  it('reportCastProgress (delegated to native) syncs from JS, caps a seek jump, and never rejects', async () => {
    const sync = createNativeProgressSync(api, 's1', { delegatedToNative: true })
    await sync.reportCastProgress(500)
    expect(api.syncSession).toHaveBeenLastCalledWith('s1', { currentTime: 500, timeListened: 0 })
    await sync.reportCastProgress(510)
    expect(api.syncSession).toHaveBeenLastCalledWith('s1', { currentTime: 510, timeListened: 10 })
    await sync.reportCastProgress(2000)
    expect(api.syncSession).toHaveBeenLastCalledWith('s1', { currentTime: 2000, timeListened: 30 })
    ;(api.syncSession as ReturnType<typeof vi.fn>).mockRejectedValueOnce(new Error('offline'))
    await expect(sync.reportCastProgress(2010)).resolves.toBeUndefined()
    await sync.close()
    expect(api.closeSession).toHaveBeenCalledWith('s1', { currentTime: 2010, timeListened: 0 })
  })
})
