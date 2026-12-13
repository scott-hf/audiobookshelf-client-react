import { registerPlugin, type PluginListenerHandle } from '@capacitor/core'
import type { AbsPlaybackSession } from '../types/abs'
import type { NowPlayingMetadata } from '../player/nowPlayingMetadata'
import type { NativePlayerState, PlayerSnapshot } from '../player/playerTypes'
import type { AutoBrowseShelves, AutoPlayRequest } from '../player/autoBrowse'

/** Options passed to the native plugin's `load` call: the resolved ABS playback session plus
 * the auth material the native ExoPlayer HTTP data source needs (it makes its own requests,
 * outside the JS `AbsClient`). */
export interface AbsAudioPlayerLoadOptions {
  session: AbsPlaybackSession
  accessToken: string
  serverUrl: string
  /** Presentation metadata (title, author, cover) for the media notification and lock screen.
   * Distinct from `session`, which is the server's playback session: native has no other source
   * for these. Optional so an older caller still loads, just with a blank notification. */
  metadata?: NowPlayingMetadata
  /** Hands ABS progress sync for `session.id` to native (`ProgressSyncer.kt`): native POSTs
   * `/api/session/:id/sync` itself while playing and on pause/end/error/stop/app exit, because a
   * backgrounded WebView is frozen and its JS timer never fires. Only for a real server session. */
  syncProgress?: boolean
}

/** `getState()` result: the snapshot plus, when native knows it, the library item of the loaded
 * (or recovered) session -- `itemId` there is the native SESSION id. */
export type NativeStateResult = PlayerSnapshot & { libraryItemId?: string }

/**
 * Typed contract for the Capacitor bridge to the native (Kotlin/ExoPlayer) audio player,
 * ported from the donor Android app in WI-1496 t700 Task 2. Task 1 defines and tests only the
 * TypeScript side of this contract; the native implementation (`AbsAudioPlayer.kt`) is out of
 * scope for this dispatch.
 */
export interface AbsAudioPlayerPlugin {
  load(options: AbsAudioPlayerLoadOptions): Promise<void>
  play(): Promise<void>
  pause(): Promise<void>
  seek(options: { seconds: number }): Promise<void>
  setRate(options: { rate: number }): Promise<void>
  /** Stops playback and clears the native session. By default it also leaves the foreground and
   * stops the service (removing the notification). `keepForeground: true` is for "another `load()`
   * follows" (an item replacement): the service stays foreground across the gap, because a
   * foreground service that has been dropped cannot reliably re-enter the foreground from the
   * background on Android 12+. Native releases it anyway if no `load()` arrives in time. */
  stop(options?: { keepForeground?: boolean }): Promise<void>
  /** `shakeReset` / `activityReset` / `fadeOut` default to true native-side when omitted: a shake or
   * screen-on / unlock restarts the timer at its original length; the last 30 s fade the volume out. */
  setSleepTimer(options: { seconds: number | null; shakeReset?: boolean; activityReset?: boolean; fadeOut?: boolean }): Promise<void>
  getState(): Promise<NativeStateResult>
  /** Android Auto browse shelves (Continue Listening, Libraries), merged natively after the offline
   * downloads catalog. Native holds them until its service binds. Built by `player/autoBrowse.ts`. */
  setBrowseShelves(shelves: AutoBrowseShelves): Promise<void>
  addListener(event: 'playerState', listener: (state: NativePlayerState) => void): Promise<PluginListenerHandle>
  /** Android Auto tapped (or voice-searched) a book: `PlayerProvider` plays it like an in-app tap.
   * Native retains the event until a listener is added. */
  addListener(event: 'playRequested', listener: (request: AutoPlayRequest) => void): Promise<PluginListenerHandle>
}

/** Native bridge to android/app/.../plugins/AbsAudioPlayer.kt. No web implementation is
 * registered -- there is no native player outside the Android app, matching
 * native/secureSession.ts's pattern for SecureSessionPlugin. `PlayerProvider` only constructs
 * an adapter around this when `Capacitor.isNativePlatform()` is true, so web/dev-preview never
 * calls it. */
const AbsAudioPlayerNative = registerPlugin<AbsAudioPlayerPlugin>('AbsAudioPlayer')

export default AbsAudioPlayerNative
