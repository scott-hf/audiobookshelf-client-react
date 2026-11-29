import type { AbsClient } from '../api/absClient'
import { AudioLike, INITIAL_PLAYER_STATE, PlayerState } from './playerTypes'
import { createTrackTimeline, type TrackTimeline } from './trackTimeline'

const SYNC_INTERVAL_MS = 15_000
const DEVICE_ID = 'shelfdroid-android'

export type PlayerListener = (state: PlayerState) => void

/** The fields of a session audio track this player needs. */
interface PlayerTrack {
  index: number
  contentUrl: string
  duration: number
}

const EMPTY_TIMELINE = createTrackTimeline([])

export interface HtmlAudioPlayerDeps {
  api: AbsClient
  /** Defaults to `new Audio()`; tests inject an in-memory AudioLike double. */
  createAudio?: () => AudioLike
}

/**
 * Milestone-one playback adapter: HTML5 `<audio>` streaming with periodic ABS progress sync.
 * A later native player can replace this class without changing PlayerProvider's contract
 * (subscribe/play/pause/resume/seek/close).
 */
export class HtmlAudioPlayer {
  private readonly api: AbsClient
  private readonly createAudio: () => AudioLike

  private audio: AudioLike | null = null
  private sessionId: string | null = null
  /**
   * The book's audio files in track order, and the map between whole-book time and a position
   * inside one of them. One `<audio>` element plays them in turn (its `src` is swapped on a
   * rollover or a seek across a file boundary), so everything this class reports outward --
   * `duration`, `currentTime`, every progress sync -- is whole-book time, exactly as the native
   * Android player reports it. Before this, only `audioTracks[0]` was ever loaded, so a
   * three-file book stopped (and reported a duration) at the end of its first file.
   */
  private tracks: PlayerTrack[] = []
  private timeline: TrackTimeline = EMPTY_TIMELINE
  private trackIndex = 0
  private syncTimer: ReturnType<typeof setInterval> | null = null
  private lastSyncedAt = 0
  private readonly listeners = new Set<PlayerListener>()
  private state: PlayerState = INITIAL_PLAYER_STATE
  /**
   * Incremented by every `play()` and `close()` so an in-flight `play()` can detect that it has
   * been superseded and clean up after itself.
   *
   * Without this, two overlapping `play()` calls each `await startSession()` and then each
   * assign `this.audio` -- last writer wins, and the first Audio element is orphaned: still
   * playing, no longer referenced, impossible for `close()` to pause. React StrictMode's
   * double-invoked effects reproduce it every time in dev (PlayerPage mounts, plays, is torn
   * down and remounted before the first session resolves), but any rapid re-entry does it too.
   * It also opened a second ABS playback session that was never closed.
   */
  private playGeneration = 0

  constructor(deps: HtmlAudioPlayerDeps) {
    this.api = deps.api
    this.createAudio = deps.createAudio ?? (() => new Audio() as unknown as AudioLike)
  }

  subscribe(listener: PlayerListener): () => void {
    this.listeners.add(listener)
    return () => this.listeners.delete(listener)
  }

  getState(): PlayerState {
    return this.state
  }

  private setState(patch: Partial<PlayerState>): void {
    this.state = { ...this.state, ...patch }
    for (const listener of this.listeners) listener(this.state)
  }

  async play(itemId: string): Promise<void> {
    // Claim this generation first so any already-running play() sees itself superseded.
    const generation = ++this.playGeneration
    await this.teardown()
    if (generation !== this.playGeneration) return

    this.setState({ status: 'loading', itemId, currentTime: 0, duration: 0, error: null, playWhenReady: false })

    try {
      const session = await this.api.startSession(itemId, {
        deviceInfo: { clientName: 'ShelfDroid', deviceId: DEVICE_ID },
        supportedMimeTypes: ['audio/mpeg', 'audio/mp4', 'audio/aac', 'audio/flac', 'application/vnd.apple.mpegurl'],
        mediaPlayer: 'html5',
        forceTranscode: false,
        forceDirectPlay: false
      })

      // Superseded while the session was opening: close the session we just opened rather than
      // leaking it, and never touch this.audio (a newer play() owns it now).
      if (generation !== this.playGeneration) {
        await this.api.closeSession(session.id, { currentTime: session.currentTime, timeListened: 0 })
        return
      }

      // Sorted by `index`, not taken in array order: the server's order is not guaranteed and the
      // whole-book timeline is only correct in file order (the fixture books number tracks from 1).
      const tracks: PlayerTrack[] = [...session.audioTracks]
        .sort((a, b) => a.index - b.index)
        .map((track) => ({ index: track.index, contentUrl: track.contentUrl, duration: track.duration }))
      if (tracks.length === 0) throw new Error('Session has no audio tracks')

      const timeline = createTrackTimeline(tracks.map((track) => track.duration))
      // `session.currentTime` is whole-book time, so resuming can land in any file, not just the first.
      const start = timeline.locate(session.currentTime)

      const audio = this.createAudio()
      audio.onended = () => this.handleTrackEnded(audio)
      audio.src = this.api.authorizedStreamUrl(tracks[start.index].contentUrl)
      audio.currentTime = start.offset

      this.audio = audio
      this.sessionId = session.id
      this.tracks = tracks
      this.timeline = timeline
      this.trackIndex = start.index
      this.lastSyncedAt = timeline.toGlobal(start.index, start.offset)

      await audio.play()

      // Superseded while the element was starting: stop the audio we just started, and close
      // the session unless a newer play()/close() already took ownership of our fields.
      if (generation !== this.playGeneration) {
        audio.pause()
        audio.onended = null
        if (this.audio === audio) {
          this.audio = null
          this.sessionId = null
          this.tracks = []
          this.timeline = EMPTY_TIMELINE
          this.trackIndex = 0
        }
        await this.api.closeSession(session.id, { currentTime: timeline.toGlobal(start.index, audio.currentTime), timeListened: 0 })
        return
      }

      this.setState({ status: 'playing', playWhenReady: true, duration: timeline.totalDuration, currentTime: this.wholeBookTime() })
      this.startSyncTimer()
    } catch (error) {
      // A superseded attempt must not clobber the newer attempt's state or surface its failure.
      if (generation !== this.playGeneration) return
      this.setState({ status: 'error', playWhenReady: false, error: error instanceof Error ? error.message : 'Playback failed' })
      throw error
    }
  }

  pause(): void {
    if (!this.audio) return
    this.audio.pause()
    this.stopSyncTimer()
    this.setState({ status: 'paused', playWhenReady: false, currentTime: this.wholeBookTime() })
    this.syncNow()
  }

  async resume(): Promise<void> {
    if (!this.audio) return
    await this.audio.play()
    this.setState({ status: 'playing', playWhenReady: true })
    this.startSyncTimer()
  }

  /** `time` is whole-book seconds; the right file is loaded when it is not the one playing. */
  seek(time: number): void {
    const audio = this.audio
    if (!audio) return
    const target = this.timeline.locate(time)
    const track = this.tracks[target.index]

    if (track && target.index !== this.trackIndex) {
      this.trackIndex = target.index
      audio.src = this.api.authorizedStreamUrl(track.contentUrl)
      // Swapping `src` resets the element to paused; keep going if the user was playing.
      if (this.state.playWhenReady) void this.resumeAfterSrcChange(audio)
    }
    audio.currentTime = target.offset

    const patch: Partial<PlayerState> = { currentTime: this.timeline.toGlobal(target.index, target.offset) }
    // Seeking back out of the finished state makes the book playable again rather than leaving
    // the UI stuck on "ended" at a position that is no longer the end.
    if (this.state.status === 'ended') patch.status = 'paused'
    this.setState(patch)
  }

  /** Whole-book position of the element's per-file `currentTime`. */
  private wholeBookTime(): number {
    if (!this.audio) return this.state.currentTime
    return this.timeline.toGlobal(this.trackIndex, this.audio.currentTime)
  }

  /**
   * End of one audio file. For a multi-file book that is a rollover into the next file, not the end
   * of the book: `ended` is reported only after the LAST file, matching the native player, which
   * plays the whole book as one ExoPlayer playlist.
   */
  private handleTrackEnded(audio: AudioLike): void {
    if (this.audio !== audio) return

    const next = this.trackIndex + 1
    const nextTrack = this.tracks[next]
    if (nextTrack) {
      this.trackIndex = next
      audio.src = this.api.authorizedStreamUrl(nextTrack.contentUrl)
      audio.currentTime = 0
      this.setState({ currentTime: this.timeline.start(next) })
      if (this.state.playWhenReady) void this.resumeAfterSrcChange(audio)
      return
    }

    this.stopSyncTimer()
    this.setState({ status: 'ended', playWhenReady: false, currentTime: this.timeline.totalDuration })
    // The end of the book, not the element's position in the last file -- the server must record
    // the whole book as listened.
    this.syncProgress(this.timeline.totalDuration)
  }

  private async resumeAfterSrcChange(audio: AudioLike): Promise<void> {
    try {
      await audio.play()
    } catch (error) {
      if (this.audio !== audio) return
      this.setState({ status: 'error', playWhenReady: false, error: error instanceof Error ? error.message : 'Playback failed' })
    }
  }

  private startSyncTimer(): void {
    this.stopSyncTimer()
    this.syncTimer = setInterval(() => this.syncNow(), SYNC_INTERVAL_MS)
  }

  private stopSyncTimer(): void {
    if (this.syncTimer !== null) {
      clearInterval(this.syncTimer)
      this.syncTimer = null
    }
  }

  private syncNow(): void {
    if (!this.audio || !this.sessionId) return
    const currentTime = this.wholeBookTime()
    this.setState({ currentTime })
    this.syncProgress(currentTime)
  }

  /** Reports `currentTime` (whole-book seconds) and the time listened since the last report. */
  private syncProgress(currentTime: number): void {
    if (!this.sessionId) return
    const timeListened = Math.max(0, currentTime - this.lastSyncedAt)
    this.lastSyncedAt = currentTime
    if (timeListened > 0) {
      void this.api.syncSession(this.sessionId, { currentTime, timeListened })
    }
  }

  /** Explicit stop or item replacement: stop syncing, report final progress, and release the audio
   * element. (No longer called on app-background -- PlayerProvider lets audio keep playing there.) */
  async close(): Promise<void> {
    // Supersede any in-flight play() so it tears down its own audio/session instead of
    // installing them after we have already cleaned up.
    this.playGeneration++
    await this.teardown()
    this.setState({ status: 'idle', itemId: null, playWhenReady: false })
  }

  /** Releases the current audio element and ABS session. Does not touch `playGeneration` --
   * callers decide whether they are superseding an in-flight play(). */
  private async teardown(): Promise<void> {
    this.stopSyncTimer()
    const audio = this.audio
    const sessionId = this.sessionId
    const currentTime = this.wholeBookTime()
    this.audio = null
    this.sessionId = null
    this.tracks = []
    this.timeline = EMPTY_TIMELINE
    this.trackIndex = 0

    if (audio) audio.onended = null

    if (audio && sessionId) {
      const timeListened = Math.max(0, currentTime - this.lastSyncedAt)
      audio.pause()
      await this.api.closeSession(sessionId, { currentTime, timeListened })
    }
  }
}
