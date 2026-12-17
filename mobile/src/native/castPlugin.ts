import { registerPlugin, type PluginListenerHandle } from '@capacitor/core'

/** One audio file of a Cast load, in play order (WI-3940 t2500, FND-00467). Seconds, like every
 * time on this bridge. `offset` is the file's whole-book start (cumulative known durations, the
 * same rule `trackTimeline.ts` and native `TrackTimeline.kt` use). `contentUrl` is absolute; the
 * native side appends the access token as `?token=` (a Cast receiver cannot send headers). */
export interface CastTrack {
  contentUrl: string
  duration: number
  offset: number
  /** MIME type the receiver needs; falls back to `CastLoadOptions.contentType`. */
  contentType?: string
}

/** What the native Cast bridge needs to load the ABS stream onto a receiver -- built from the
 * SAME already-authorized session `PlayerProvider` handed to the native player (see
 * `castHandoff.ts`'s doc note): this never triggers a second `AbsClient.startSession` call.
 *
 * `startTime` is WHOLE-BOOK seconds. `tracks` (additive, WI-3940 t2500) loads a multi-file book
 * as a Cast queue; absent/empty means the legacy single `contentUrl` load. */
export interface CastLoadOptions {
  contentUrl: string
  contentType: string
  title: string
  accessToken: string
  startTime: number
  rate: number
  tracks?: CastTrack[]
}

/** Emitted when the Cast session ends (user stopped casting, receiver disconnected, error) --
 * `currentTime` is the last WHOLE-BOOK position Cast reported, used to resume native playback
 * exactly where casting left off. */
export interface CastDisconnectedEvent {
  currentTime: number
}

/** Emitted every 10 s while casting and on every pause/stop (FND-04015): the receiver's WHOLE-BOOK
 * position, so listening on the receiver reaches the server before the Cast session ends. */
export interface CastProgressEvent {
  currentTime: number
  playing: boolean
  rate: number
}

/**
 * Typed contract for the Capacitor bridge to the native (Kotlin) Chromecast integration,
 * implemented by `plugins/CastPlugin.kt` (`@CapacitorPlugin(name = "Cast")`, registered in
 * `MainActivity.kt`; WI-3940 t2500) on top of `CastManager`/`CastPlayer`/`CastTimeline`.
 *
 * `load` opens the system Cast device picker when no Cast session is connected yet and resolves
 * once the receiver has the queue; it rejects if the picker is dismissed or the session fails.
 */
export interface CastPlugin {
  isAvailable(): Promise<{ available: boolean }>
  load(options: CastLoadOptions): Promise<void>
  /** Ends the Cast session; a `disconnected` event follows. */
  stop(): Promise<void>
  /** Receiver transport (FND-04015): act on the Cast receiver while casting. `seek` takes
   * WHOLE-BOOK seconds. Each emits a `castProgress` event once the receiver has acted. */
  play(): Promise<void>
  pause(): Promise<void>
  seek(options: { seconds: number }): Promise<void>
  setRate(options: { rate: number }): Promise<void>
  addListener(event: 'disconnected', listener: (event: CastDisconnectedEvent) => void): Promise<PluginListenerHandle>
  addListener(event: 'castProgress', listener: (event: CastProgressEvent) => void): Promise<PluginListenerHandle>
}

/** No web implementation is registered -- there is no Cast receiver outside the Android app,
 * matching `absAudioPlayerPlugin.ts`'s pattern. `PlayerProvider` only constructs a
 * `castHandoff` controller around this when `Capacitor.isNativePlatform()` is true. */
const CastNative = registerPlugin<CastPlugin>('Cast')

export default CastNative
