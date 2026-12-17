import { describe, expect, it, vi } from 'vitest'
import type { AbsAudioPlayerPlugin } from '../native/absAudioPlayerPlugin'
import type { CastDisconnectedEvent, CastPlugin, CastProgressEvent } from '../native/castPlugin'
import type { PlayerSnapshot } from './playerTypes'
import { buildCastSource, createCastHandoffController, type CastSessionSource } from './castHandoff'

/** Flushes the disconnect handler's seek().then(play()) chain. */
async function settle(): Promise<void> {
  for (let i = 0; i < 5; i++) await Promise.resolve()
}

function snapshot(patch: Partial<PlayerSnapshot>): PlayerSnapshot {
  return { status: 'playing', itemId: 'item-1', currentTime: 0, duration: 3600, error: null, rate: 1, playWhenReady: true, ...patch }
}

/** In-memory fake of the native ExoPlayer bridge -- mirrors `nativeAudioPlayer.test.ts`'s
 * `fakeNativePlugin` pattern (mock functions instead of a full listener registry, since
 * `castHandoff` only calls `getState`/`pause`/`seek`/`play` on it). */
function fakeNative(): AbsAudioPlayerPlugin {
  return {
    load: vi.fn().mockResolvedValue(undefined),
    play: vi.fn().mockResolvedValue(undefined),
    pause: vi.fn().mockResolvedValue(undefined),
    seek: vi.fn().mockResolvedValue(undefined),
    setRate: vi.fn().mockResolvedValue(undefined),
    stop: vi.fn().mockResolvedValue(undefined),
    setSleepTimer: vi.fn().mockResolvedValue(undefined),
    getState: vi.fn().mockResolvedValue(snapshot({})),
    addListener: vi.fn().mockResolvedValue({ remove: async () => {} })
  } as unknown as AbsAudioPlayerPlugin
}

/** In-memory fake of the Cast bridge -- records `load` calls and lets the test drive a
 * `disconnected` event directly, without a real native runtime (same `emit` convention as
 * `nativeAudioPlayer.test.ts`'s fake). */
function fakeCastPlugin() {
  const listeners: Record<string, Array<(event: never) => void>> = {}
  const plugin: CastPlugin & { emit: (event: 'disconnected' | 'castProgress', payload: CastDisconnectedEvent | CastProgressEvent) => void } = {
    isAvailable: vi.fn().mockResolvedValue({ available: true }),
    load: vi.fn().mockResolvedValue(undefined),
    stop: vi.fn().mockResolvedValue(undefined),
    play: vi.fn().mockResolvedValue(undefined),
    pause: vi.fn().mockResolvedValue(undefined),
    seek: vi.fn().mockResolvedValue(undefined),
    setRate: vi.fn().mockResolvedValue(undefined),
    async addListener(event: string, listener: (event: never) => void) {
      ;(listeners[event] ??= []).push(listener)
      return { remove: async () => {} }
    },
    emit(event: string, payload: unknown) {
      for (const listener of listeners[event] ?? []) listener(payload as never)
    }
  } as unknown as CastPlugin & { emit: (event: 'disconnected' | 'castProgress', payload: CastDisconnectedEvent | CastProgressEvent) => void }
  return plugin
}

const sourceFixture: CastSessionSource = {
  contentUrl: 'https://abs.example.test/stream/session-1',
  contentType: 'audio/mpeg',
  title: 'Book One',
  accessToken: 'fake-token'
}

describe('createCastHandoffController', () => {
  it('moves position and rate to Cast then resumes native playback on disconnect', async () => {
    const native = fakeNative()
    ;(native.getState as ReturnType<typeof vi.fn>).mockResolvedValue(snapshot({ currentTime: 420, rate: 1.25, status: 'playing' }))
    const cast = fakeCastPlugin()
    const controller = createCastHandoffController(native, cast, () => sourceFixture)

    await controller.connectCast()

    expect(cast.load).toHaveBeenCalledWith(expect.objectContaining({ startTime: 420, rate: 1.25 }))
    expect(native.pause).toHaveBeenCalled()
    expect(controller.isCasting()).toBe(true)

    cast.emit('disconnected', { currentTime: 600 })
    await Promise.resolve()
    await Promise.resolve()

    expect(native.seek).toHaveBeenCalledWith({ seconds: 600 })
    expect(controller.isCasting()).toBe(false)
  })

  it('is a no-op when nothing is currently loaded', async () => {
    const native = fakeNative()
    const cast = fakeCastPlugin()
    const controller = createCastHandoffController(native, cast, () => null)

    await controller.connectCast()

    expect(cast.load).not.toHaveBeenCalled()
    expect(native.pause).not.toHaveBeenCalled()
    expect(controller.isCasting()).toBe(false)
    expect(controller.canCast()).toBe(false)
  })

  // WI-3940 t2500 (FND-00467): multi-track books cast as an ordered queue.
  describe('multi-track', () => {
    // Three files of 240 s, 180 s, 330 s, delivered out of index order as a server may send them.
    const multi = buildCastSource({
      tracks: [
        { index: 3, contentUrl: '/api/items/i/file/c', duration: 330 },
        { index: 1, contentUrl: '/api/items/i/file/a', duration: 240, mimeType: 'audio/mp4' },
        { index: 2, contentUrl: 'https://cdn.example.test/b.mp3', duration: 180 }
      ],
      serverUrl: 'https://abs.example.test/',
      accessToken: 'fake-token',
      title: 'Long Book'
    })

    it('builds the queue in index order with absolute urls and whole-book offsets', () => {
      expect(multi).not.toBeNull()
      expect(multi!.tracks).toEqual([
        { contentUrl: 'https://abs.example.test/api/items/i/file/a', duration: 240, offset: 0, contentType: 'audio/mp4' },
        { contentUrl: 'https://cdn.example.test/b.mp3', duration: 180, offset: 240, contentType: 'audio/mpeg' },
        { contentUrl: 'https://abs.example.test/api/items/i/file/c', duration: 330, offset: 420, contentType: 'audio/mpeg' }
      ])
      // The legacy single-track fields describe the first file.
      expect(multi!.contentUrl).toBe('https://abs.example.test/api/items/i/file/a')
      expect(multi!.contentType).toBe('audio/mp4')
    })

    it('has no source for a session without tracks', () => {
      expect(buildCastSource({ tracks: [], serverUrl: 'https://abs.example.test', accessToken: 't', title: 'x' })).toBeNull()
    })

    it('loads the whole queue at the whole-book position, not a per-file one', async () => {
      const native = fakeNative()
      // 300 s into the book = 60 s into the second file; Cast gets the whole-book time and the
      // queue, and native CastTimeline maps it to (item 1, 60 s).
      ;(native.getState as ReturnType<typeof vi.fn>).mockResolvedValue(snapshot({ currentTime: 300, rate: 1.5 }))
      const cast = fakeCastPlugin()
      const controller = createCastHandoffController(native, cast, () => multi)

      await controller.connectCast()

      expect(cast.load).toHaveBeenCalledTimes(1)
      const options = (cast.load as ReturnType<typeof vi.fn>).mock.calls[0][0]
      expect(options.startTime).toBe(300)
      expect(options.rate).toBe(1.5)
      expect(options.accessToken).toBe('fake-token')
      expect(options.tracks.map((t: { offset: number }) => t.offset)).toEqual([0, 240, 420])
      expect(controller.canCast()).toBe(true)
    })

    it('resumes native at the last whole-book Cast position after a disconnect in a later file', async () => {
      const native = fakeNative()
      ;(native.getState as ReturnType<typeof vi.fn>).mockResolvedValue(snapshot({ currentTime: 300 }))
      const cast = fakeCastPlugin()
      const controller = createCastHandoffController(native, cast, () => multi)
      await controller.connectCast()

      // The receiver advanced into the third file: 12.5 s into it is 432.5 s into the book.
      cast.emit('disconnected', { currentTime: 432.5 })
      await settle()

      expect(native.seek).toHaveBeenCalledWith({ seconds: 432.5 })
      expect(native.play).toHaveBeenCalled()
      expect(controller.isCasting()).toBe(false)
    })
  })

  it('ignores a disconnect when nothing was handed off', async () => {
    const native = fakeNative()
    const cast = fakeCastPlugin()
    createCastHandoffController(native, cast, () => sourceFixture)

    cast.emit('disconnected', { currentTime: 99 })
    await settle()

    expect(native.seek).not.toHaveBeenCalled()
    expect(native.play).not.toHaveBeenCalled()
  })

  it('resumes native and rethrows when the Cast load fails (picker dismissed)', async () => {
    const native = fakeNative()
    ;(native.getState as ReturnType<typeof vi.fn>).mockResolvedValue(snapshot({ currentTime: 50, playWhenReady: true }))
    const cast = fakeCastPlugin()
    ;(cast.load as ReturnType<typeof vi.fn>).mockRejectedValue(new Error('Cast device selection cancelled'))
    const controller = createCastHandoffController(native, cast, () => sourceFixture)

    await expect(controller.connectCast()).rejects.toThrow('Cast device selection cancelled')

    expect(native.pause).toHaveBeenCalled()
    expect(native.play).toHaveBeenCalled()
    expect(controller.isCasting()).toBe(false)
  })

  it('disconnectCast stops the Cast session only while casting', async () => {
    const native = fakeNative()
    const cast = fakeCastPlugin()
    const controller = createCastHandoffController(native, cast, () => sourceFixture)

    await controller.disconnectCast()
    expect(cast.stop).not.toHaveBeenCalled()

    await controller.connectCast()
    await controller.disconnectCast()
    expect(cast.stop).toHaveBeenCalledTimes(1)
  })
})

describe('cast transport and progress (FND-04015)', () => {
  it('routes play/pause/seek/setRate to the Cast receiver, never the native player', async () => {
    const native = fakeNative()
    const cast = fakeCastPlugin()
    const controller = createCastHandoffController(native, cast, () => sourceFixture)

    await controller.play()
    await controller.pause()
    await controller.seek(90)
    await controller.setRate(1.5)

    expect(cast.play).toHaveBeenCalledTimes(1)
    expect(cast.pause).toHaveBeenCalledTimes(1)
    expect(cast.seek).toHaveBeenCalledWith({ seconds: 90 })
    expect(cast.setRate).toHaveBeenCalledWith({ rate: 1.5 })
    expect(native.pause).not.toHaveBeenCalled()
    expect(native.seek).not.toHaveBeenCalled()
  })

  it('forwards castProgress events only while casting', async () => {
    const native = fakeNative()
    const cast = fakeCastPlugin()
    const onProgress = vi.fn()
    const controller = createCastHandoffController(native, cast, () => sourceFixture, onProgress)

    cast.emit('castProgress', { currentTime: 5, playing: true, rate: 1 })
    expect(onProgress).not.toHaveBeenCalled()

    await controller.connectCast()
    cast.emit('castProgress', { currentTime: 15, playing: true, rate: 1 })
    expect(onProgress).toHaveBeenCalledWith({ currentTime: 15, playing: true, rate: 1 })

    cast.emit('disconnected', { currentTime: 20 })
    await settle()
    cast.emit('castProgress', { currentTime: 25, playing: false, rate: 1 })
    expect(onProgress).toHaveBeenCalledTimes(1)
  })
})
