import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AutoBrowseShelves } from './autoBrowse'
import { createAutoShelvesRefresher } from './autoShelvesRefresh'

const SHELVES: AutoBrowseShelves = { continueListening: [{ id: 'b1', title: 'One' }], libraries: [] }

describe('createAutoShelvesRefresher', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('pushNow builds and pushes immediately', async () => {
    const push = vi.fn().mockResolvedValue(undefined)
    const refresher = createAutoShelvesRefresher({ build: vi.fn().mockResolvedValue(SHELVES), push })
    await refresher.pushNow()
    expect(push).toHaveBeenCalledWith(SHELVES)
  })

  it('collapses a burst of schedule() calls into one push after the debounce', async () => {
    const build = vi.fn().mockResolvedValue(SHELVES)
    const push = vi.fn().mockResolvedValue(undefined)
    const refresher = createAutoShelvesRefresher({ build, push, debounceMs: 1000 })
    refresher.schedule()
    await vi.advanceTimersByTimeAsync(600)
    refresher.schedule()
    await vi.advanceTimersByTimeAsync(600)
    expect(push).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(500)
    expect(build).toHaveBeenCalledTimes(1)
    expect(push).toHaveBeenCalledTimes(1)
  })

  it('cancel drops a pending push and an in-flight build result', async () => {
    let resolveBuild: (shelves: AutoBrowseShelves) => void = () => undefined
    const push = vi.fn().mockResolvedValue(undefined)
    const refresher = createAutoShelvesRefresher({ build: () => new Promise((resolve) => (resolveBuild = resolve)), push, debounceMs: 1000 })
    const inFlight = refresher.pushNow()
    refresher.cancel()
    resolveBuild(SHELVES)
    await inFlight
    refresher.schedule()
    refresher.cancel()
    await vi.advanceTimersByTimeAsync(2000)
    expect(push).not.toHaveBeenCalled()
  })

  it('swallows a failing build', async () => {
    const push = vi.fn()
    const refresher = createAutoShelvesRefresher({ build: vi.fn().mockRejectedValue(new Error('offline')), push })
    await expect(refresher.pushNow()).resolves.toBeUndefined()
    expect(push).not.toHaveBeenCalled()
  })
})
