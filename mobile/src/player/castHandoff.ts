import type { AbsAudioPlayerPlugin } from '../native/absAudioPlayerPlugin'
import type { CastDisconnectedEvent, CastPlugin, CastProgressEvent, CastTrack } from '../native/castPlugin'
import { createTrackTimeline } from './trackTimeline'

/** What `connectCast` needs to build a `CastLoadOptions` payload -- supplied by `PlayerProvider`
 * from the SAME session it already loaded into the native player (never re-resolved here, and
 * never a second `AbsClient.startSession` call -- see this module's class doc). `null` means
 * "nothing castable is loaded" (nothing playing, or an offline download whose local files a
 * receiver cannot fetch), in which case `connectCast` is a no-op and `canCast()` is false.
 *
 * `contentUrl`/`contentType` describe the first file (the legacy single-track contract);
 * `tracks` (WI-3940 t2500) is the whole book in play order -- see `buildCastSource`. */
export interface CastSessionSource {
  contentUrl: string
  contentType: string
  title: string
  accessToken: string
  tracks?: CastTrack[]
}

/** A streamed session's audio track as the server sends it. `mimeType` is in the real ABS
 * response but not in `AbsAudioTrack`'s minimal type, hence optional here. */
export interface CastableTrack {
  index: number
  contentUrl: string
  duration: number
  mimeType?: string
}

const DEFAULT_CAST_CONTENT_TYPE = 'audio/mpeg'

/**
 * The Cast source for a streamed session (WI-3940 t2500, FND-00467): every audio track, sorted by
 * `index` (the native player's window order), with absolute urls and whole-book offsets from
 * `createTrackTimeline` -- cumulative known durations, so Cast, the native player and the HTML
 * player all agree on what a whole-book position means. `null` when the session has no tracks.
 */
export function buildCastSource(input: { tracks: readonly CastableTrack[]; serverUrl: string; accessToken: string; title: string }): CastSessionSource | null {
  const sorted = [...input.tracks].sort((a, b) => a.index - b.index)
  if (sorted.length === 0) return null
  const timeline = createTrackTimeline(sorted.map((track) => track.duration))
  const absolute = (url: string) => (/^https?:\/\//.test(url) ? url : `${input.serverUrl.replace(/\/+$/, '')}${url}`)
  const tracks: CastTrack[] = sorted.map((track, i) => ({
    contentUrl: absolute(track.contentUrl),
    duration: timeline.trackDuration(i),
    offset: timeline.start(i),
    contentType: track.mimeType || DEFAULT_CAST_CONTENT_TYPE
  }))
  return {
    contentUrl: tracks[0].contentUrl,
    contentType: tracks[0].contentType ?? DEFAULT_CAST_CONTENT_TYPE,
    title: input.title,
    accessToken: input.accessToken,
    tracks
  }
}

export interface CastHandoffController {
  /** Pauses native playback, loads the current book into Cast at the native player's last known
   * whole-book position/rate, and keeps casting until the receiver disconnects. No-op if
   * `getSource()` returns `null`. If the Cast load fails (device picker dismissed, session did
   * not start) native playback is resumed when it had been playing, and the error is rethrown. */
  connectCast(): Promise<void>
  /** Ends casting; the `disconnected` event then resumes native playback. No-op when not casting. */
  disconnectCast(): Promise<void>
  isCasting(): boolean
  /** Receiver transport while casting (FND-04015); `seek` takes whole-book seconds. */
  play(): Promise<void>
  pause(): Promise<void>
  seek(seconds: number): Promise<void>
  setRate(rate: number): Promise<void>
  /** True when something castable is loaded (a streamed session, never an offline download). */
  canCast(): boolean
}

/**
 * Preserves ONE ABS playback session across native ExoPlayer <-> Chromecast (WI-1496 t900
 * Task 3; multi-track WI-3940 t2500), adapted from the donor app's `CastManager`
 * session-availability handoff (`switchToPlayer`) to this repo's simpler "one active backend at a
 * time" player model: rather than swapping ExoPlayer `Player` implementations inside a shared
 * `PlayerNotificationService`, this controller pauses the native player, hands the same
 * already-resolved tracks + access token to the Cast receiver (as a queue for a multi-file book),
 * and on disconnect seeks the native player back to the last Cast-reported whole-book position
 * and resumes it -- the ABS session id itself, and therefore progress-sync ownership
 * (`nativeProgressSync.ts`), never changes hands.
 */
export function createCastHandoffController(
  native: AbsAudioPlayerPlugin,
  cast: CastPlugin,
  getSource: () => CastSessionSource | null,
  /** Receives the receiver's `castProgress` events (every 10 s and on pause/stop) while casting. */
  onProgress?: (event: CastProgressEvent) => void
): CastHandoffController {
  let casting = false

  void cast.addListener('castProgress', (event: CastProgressEvent) => {
    if (casting) onProgress?.(event)
  })

  void cast.addListener('disconnected', (event: CastDisconnectedEvent) => {
    // A disconnect with nothing handed off (e.g. a session another app owned) must not seek or
    // start native playback.
    if (!casting) return
    casting = false
    const resumeAt = Number.isFinite(event.currentTime) && event.currentTime > 0 ? event.currentTime : 0
    void native
      .seek({ seconds: resumeAt })
      .then(() => native.play())
      .catch(() => undefined)
  })

  return {
    isCasting(): boolean {
      return casting
    },

    canCast(): boolean {
      return getSource() !== null
    },

    play: () => cast.play(),
    pause: () => cast.pause(),
    seek: (seconds: number) => cast.seek({ seconds }),
    setRate: (rate: number) => cast.setRate({ rate }),

    async connectCast(): Promise<void> {
      const source = getSource()
      if (!source) return

      const snapshot = await native.getState()

      await native.pause()
      try {
        await cast.load({
          contentUrl: source.contentUrl,
          contentType: source.contentType,
          title: source.title,
          accessToken: source.accessToken,
          startTime: snapshot.currentTime,
          rate: snapshot.rate,
          ...(source.tracks && source.tracks.length > 0 ? { tracks: source.tracks } : {})
        })
      } catch (error) {
        // Nothing reached the receiver: put the listener back where they were.
        if (snapshot.playWhenReady) await native.play().catch(() => undefined)
        throw error
      }
      casting = true
    },

    async disconnectCast(): Promise<void> {
      if (!casting) return
      await cast.stop()
    }
  }
}
