export type PlayerStatus = 'idle' | 'loading' | 'buffering' | 'playing' | 'paused' | 'ended' | 'error'

export interface PlayerState {
  status: PlayerStatus
  itemId: string | null
  currentTime: number
  duration: number
  error: string | null
  /** The user's intent to be playing (ExoPlayer's `playWhenReady`). Distinguishes "buffering and
   * will start playing" from "buffering while paused" -- `status` alone cannot, which is what made
   * the play/pause button unresponsive while buffering. */
  playWhenReady: boolean
}

export const INITIAL_PLAYER_STATE: PlayerState = {
  status: 'idle',
  itemId: null,
  currentTime: 0,
  duration: 0,
  error: null,
  playWhenReady: false
}

/**
 * Extension of `PlayerState` for playback backends that additionally report a live rate
 * (native ExoPlayer does; the milestone-one HTML5 player does not track it separately).
 * Extends rather than replaces `PlayerState` -- existing `HtmlAudioPlayer`/`PlayerProvider`
 * consumers of `PlayerState` are unaffected by this addition.
 */
export interface PlayerSnapshot extends PlayerState {
  rate: number
}

export const INITIAL_PLAYER_SNAPSHOT: PlayerSnapshot = {
  ...INITIAL_PLAYER_STATE,
  rate: 1
}

/** Raw state payload emitted by the native `AbsAudioPlayerPlugin` `playerState` event. */
export type NativePlayerStatus = 'buffering' | 'playing' | 'paused' | 'ended' | 'error'

export interface NativePlayerState {
  state: NativePlayerStatus
  currentTime: number
  duration: number
  playbackRate: number
  playWhenReady: boolean
  error?: string
}

/** Minimal HTMLMediaElement surface the player depends on -- lets tests inject a fake
 * in-memory implementation instead of relying on jsdom's unimplemented audio playback. */
export interface AudioLike {
  src: string
  currentTime: number
  duration: number
  paused: boolean
  play(): Promise<void>
  pause(): void
  /** Fired at the end of the loaded file. The player uses it to roll a multi-file book over into
   * its next audio file, so it is the one event the whole-book timeline depends on. Optional so a
   * test double only needs it when it exercises a rollover. */
  onended?: (() => void) | null
}
