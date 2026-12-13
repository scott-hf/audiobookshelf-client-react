import { describe, expect, it } from 'vitest'
import type { AbsAudioPlayerLoadOptions, AbsAudioPlayerPlugin } from '../native/absAudioPlayerPlugin'
import type { NativePlayerState, PlayerSnapshot } from './playerTypes'
import { createNativeAudioPlayer } from './nativeAudioPlayer'

/** In-memory fake of the Capacitor bridge: records calls and lets the test drive
 * `playerState` events directly, without a real native runtime. */
function fakeNativePlugin() {
  const listeners: Array<(state: NativePlayerState) => void> = []
  const calls: { load: AbsAudioPlayerLoadOptions[]; sleep: Array<Parameters<AbsAudioPlayerPlugin['setSleepTimer']>[0]> } = { load: [], sleep: [] }

  const plugin: AbsAudioPlayerPlugin & { emit: (event: 'playerState', state: NativePlayerState) => void; calls: typeof calls } = {
    calls,
    async load(options) {
      calls.load.push(options)
    },
    async play() {},
    async pause() {},
    async seek() {},
    async setRate() {},
    async stop() {},
    async setSleepTimer(options) {
      calls.sleep.push(options)
    },
    async setBrowseShelves() {},
    async getState() {
      return { status: 'idle', itemId: null, currentTime: 0, duration: 0, error: null, rate: 1, playWhenReady: false } satisfies PlayerSnapshot
    },
    async addListener(event: string, listener: (state: never) => void) {
      if (event === 'playerState') listeners.push(listener as (state: NativePlayerState) => void)
      return { remove: async () => {} }
    },
    emit(event, state) {
      if (event !== 'playerState') return
      for (const listener of listeners) listener(state)
    }
  }
  return plugin
}

const sessionFixture: AbsAudioPlayerLoadOptions = {
  session: { id: 'session-1', currentTime: 0, audioTracks: [{ index: 0, contentUrl: '/fake/track.mp3', duration: 3600 }] },
  accessToken: 'fake-token',
  serverUrl: 'https://fake.example.test'
}

describe('createNativeAudioPlayer', () => {
  it('translates native events into the stable MobilePlayer contract', async () => {
    const plugin = fakeNativePlugin()
    const player = createNativeAudioPlayer(plugin)
    const states: PlayerSnapshot[] = []
    player.subscribe((state) => states.push(state))

    await player.load(sessionFixture)
    plugin.emit('playerState', { state: 'playing', currentTime: 42, duration: 3600, playbackRate: 1.25, playWhenReady: true })

    expect(states.at(-1)).toMatchObject({ status: 'playing', currentTime: 42, duration: 3600, rate: 1.25 })
    expect(plugin.calls.load).toEqual([sessionFixture])
  })

  it('forwards the sleep timer reset/fade options to the plugin, and omits them when not given', async () => {
    const plugin = fakeNativePlugin()
    const player = createNativeAudioPlayer(plugin)

    await player.setSleepTimer(900, { shakeReset: false, activityReset: true, fadeOut: false })
    await player.setSleepTimer(600)
    await player.setSleepTimer(null)

    expect(plugin.calls.sleep).toEqual([{ seconds: 900, shakeReset: false, activityReset: true, fadeOut: false }, { seconds: 600 }, { seconds: null }])
  })

  it('passes the presentation metadata through to the plugin untouched', async () => {
    const plugin = fakeNativePlugin()
    const player = createNativeAudioPlayer(plugin)
    const withMetadata: AbsAudioPlayerLoadOptions = {
      ...sessionFixture,
      metadata: { title: 'A Title', author: 'An Author', narrator: 'A Narrator', coverUrl: '/api/items/item-1/cover' }
    }

    await player.load(withMetadata)

    expect(plugin.calls.load).toEqual([withMetadata])
    expect(plugin.calls.load[0].metadata).toEqual({ title: 'A Title', author: 'An Author', narrator: 'A Narrator', coverUrl: '/api/items/item-1/cover' })
  })

  it('clamps position into 0..duration and maps buffering/ended/error states', async () => {
    const plugin = fakeNativePlugin()
    const player = createNativeAudioPlayer(plugin)
    const states: PlayerSnapshot[] = []
    player.subscribe((state) => states.push(state))

    plugin.emit('playerState', { state: 'buffering', currentTime: -5, duration: 100, playbackRate: 1, playWhenReady: false })
    expect(states.at(-1)).toMatchObject({ status: 'buffering', currentTime: 0, duration: 100 })

    plugin.emit('playerState', { state: 'playing', currentTime: 150, duration: 100, playbackRate: 1, playWhenReady: true })
    expect(states.at(-1)).toMatchObject({ status: 'playing', currentTime: 100, duration: 100 })

    plugin.emit('playerState', { state: 'ended', currentTime: 100, duration: 100, playbackRate: 1, playWhenReady: false })
    expect(states.at(-1)).toMatchObject({ status: 'ended', error: null })

    plugin.emit('playerState', { state: 'error', currentTime: 10, duration: 100, playbackRate: 1, playWhenReady: false, error: 'device offline' })
    expect(states.at(-1)).toMatchObject({ status: 'error', error: 'device offline' })
  })

  it('maps playWhenReady separately from status (buffering with and without intent to play)', () => {
    const plugin = fakeNativePlugin()
    const player = createNativeAudioPlayer(plugin)

    plugin.emit('playerState', { state: 'buffering', currentTime: 5, duration: 100, playbackRate: 1, playWhenReady: true })
    expect(player.getState()).toMatchObject({ status: 'buffering', playWhenReady: true })

    plugin.emit('playerState', { state: 'buffering', currentTime: 5, duration: 100, playbackRate: 1, playWhenReady: false })
    expect(player.getState()).toMatchObject({ status: 'buffering', playWhenReady: false })
  })

  it('propagates a rejected plugin call instead of swallowing it', async () => {
    const plugin = fakeNativePlugin()
    plugin.pause = async () => {
      throw new Error('Native player service not bound yet')
    }
    const player = createNativeAudioPlayer(plugin)
    await expect(player.pause()).rejects.toThrow('Native player service not bound yet')
  })

  it('getState reflects the latest snapshot', async () => {
    const plugin = fakeNativePlugin()
    const player = createNativeAudioPlayer(plugin)
    plugin.emit('playerState', { state: 'paused', currentTime: 5, duration: 60, playbackRate: 1, playWhenReady: false })
    expect(player.getState()).toMatchObject({ status: 'paused', currentTime: 5, duration: 60 })
  })
})
