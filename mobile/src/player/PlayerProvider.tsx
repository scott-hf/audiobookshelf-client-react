import { App as CapacitorApp } from '@capacitor/app'
import { Capacitor } from '@capacitor/core'
import { createContext, ReactNode, useContext, useEffect, useMemo, useRef, useState } from 'react'
import { useTypeSafeTranslations } from '@/hooks/useTypeSafeTranslations'
import { useAuth } from '../auth/AuthProvider'
import { useDownloads } from '../downloads/DownloadProvider'
import AbsAudioPlayerNative, { type NativeStateResult } from '../native/absAudioPlayerPlugin'
import CastNative from '../native/castPlugin'
import { autoPlayAction, buildAutoBrowseShelves } from './autoBrowse'
import { AutoShelvesRefresher, createAutoShelvesRefresher } from './autoShelvesRefresh'
import { buildCastSource, createCastHandoffController, CastHandoffController, CastSessionSource } from './castHandoff'
import type { CastProgressEvent } from '../native/castPlugin'
import { HtmlAudioPlayer } from './htmlAudioPlayer'
import { createNativeAudioPlayer, type SleepTimerOptions } from './nativeAudioPlayer'
import { createNativeProgressSync, NativeProgressSync } from './nativeProgressSync'
import { AbsApiError, type StartSessionOptions } from '../api/absClient'
import { createOfflineProgressReplayer, createOfflineProgressSync, localOfflineProgressStorage, replayUnsyncedOfflineProgress, resolveOfflineStartTime } from './offlineProgress'
import { LocalManifest, LocalTrack, parseLocalManifest, selectPlaybackSource } from './offlineSource'
import { offlineNowPlayingMetadata, streamNowPlayingMetadata } from './nowPlayingMetadata'
import { INITIAL_PLAYER_STATE, PlayerSnapshot, PlayerState } from './playerTypes'

const DEVICE_ID = 'shelfdroid-android'
/** What every playback session request (stream, offline-with-server, and the stranded-progress
 * replay) tells ABS about this device. */
const SESSION_START_OPTIONS: StartSessionOptions = {
  deviceInfo: { clientName: 'ShelfDroid', deviceId: DEVICE_ID },
  supportedMimeTypes: ['audio/mpeg', 'audio/mp4', 'audio/aac', 'audio/flac', 'application/vnd.apple.mpegurl'],
  mediaPlayer: 'exo',
  forceTranscode: false,
  forceDirectPlay: false
}
/** How long after launch (or login) the first stranded-progress replay waits, so it never competes
 * with the screens' own first loads for the connection. */
export const OFFLINE_REPLAY_STARTUP_DELAY_MS = 5_000
/** Player states in which the live player is actively working on its item. */
const ACTIVE_STATUSES: ReadonlySet<PlayerState['status']> = new Set<PlayerState['status']>(['loading', 'buffering', 'playing'])
const DEFAULT_JUMP_FORWARD_SECONDS = 30
const DEFAULT_JUMP_BACKWARD_SECONDS = 10
/** A `loading` state (session start + native load) that outlasts this becomes an `error`, so a hung
 * request cannot leave every control disabled forever. Longer than the session-start request
 * timeout (absClient's SESSION_START_TIMEOUT_MS) so a plain slow server surfaces its own error first. */
export const LOADING_TIMEOUT_MS = 30_000
/** Buffering with intent to play for longer than this is reported as `stalled` so the UI can say so
 * instead of showing a bare "Buffering…" indefinitely. */
export const STALL_THRESHOLD_MS = 15_000
/** How long an explicit close() waits for the ABS session-close request before moving on. */
const CLOSE_SESSION_WAIT_MS = 3_000

/** Capacitor rejections are not always `Error` instances (the native bridge can reject with a
 * plain `{ message }` object), so pull a message out of whatever was thrown. */
function errorMessage(error: unknown, fallback: string): string {
  if (error instanceof Error && error.message) return error.message
  if (typeof error === 'string' && error) return error
  if (typeof error === 'object' && error !== null && 'message' in error && typeof error.message === 'string' && error.message) return error.message
  return fallback
}

/** Folds a native snapshot into React state. Shared by the live `playerState` events and the
 * foreground resync (`getState()`), so both land in exactly the same shape.
 *
 * Keeps the seeded offline resume position visible through the pre-roll. `load()` emits a
 * `loading`/`buffering` snapshot with `currentTime: 0` before ExoPlayer has seeked to the session's
 * start position, which would otherwise flash the restored position back to 0:00 right after play()
 * seeded it (see the offline start-time resolution in play()). Transient by construction: the first
 * snapshot carrying a real position wins, because a seeked player reports its actual position. */
function toPlayerState(previous: PlayerState, snapshot: PlayerSnapshot, itemId: string | null): PlayerState {
  return {
    status: snapshot.status,
    itemId,
    currentTime: snapshot.currentTime === 0 && previous.currentTime > 0 && (snapshot.status === 'loading' || snapshot.status === 'buffering') ? previous.currentTime : snapshot.currentTime,
    duration: snapshot.duration,
    error: snapshot.error,
    playWhenReady: snapshot.playWhenReady
  }
}

export interface PlayerContextValue {
  state: PlayerState
  /** True once the player has been buffering with intent to play for STALL_THRESHOLD_MS. */
  stalled: boolean
  /** Live playback rate; only the native player actually varies it (HtmlAudioPlayer's
   * <audio>.playbackRate is not wired up in the milestone-one web path). Exposed regardless
   * of platform so PlayerPage doesn't need to branch on `Capacitor.isNativePlatform()` itself. */
  rate: number
  play: (itemId: string) => Promise<void>
  pause: () => void
  resume: () => Promise<void>
  seek: (time: number) => void
  close: () => Promise<void>
  /** No-ops on the web/dev-preview path (HtmlAudioPlayer doesn't implement them yet) -- see the
   * Task 1 contract note on the divergence between HtmlAudioPlayer and the native adapter. */
  setRate: (rate: number) => void
  jumpForward: (seconds?: number) => void
  jumpBackward: (seconds?: number) => void
  setSleepTimer: (seconds: number | null, options?: SleepTimerOptions) => void
  /** No-op on the web/dev-preview path -- Chromecast handoff (WI-1496 t900 Task 3) only applies
   * to the native player. `connectCast` is a no-op if nothing castable is loaded; it opens the
   * system Cast device picker when no Cast session is connected yet. */
  connectCast: () => Promise<void>
  /** Ends casting; native playback resumes at the last Cast position. */
  disconnectCast: () => Promise<void>
  isCasting: () => boolean
  /** Whether a Cast control should be offered: a streamed session is loaded on the native player
   * (offline downloads are not castable -- the receiver cannot read device files). */
  canCast: () => boolean
}

export const PlayerContext = createContext<PlayerContextValue | null>(null)

export function PlayerProvider({ children }: { children: ReactNode }) {
  const { client, state: authState } = useAuth()
  const authenticated = authState.status === 'authenticated'
  // WI-1496 t800 Task 5: `DownloadProvider` is always an ancestor of `PlayerProvider` (see
  // App.tsx's provider nesting) -- reading `localItems` here, rather than requiring every `play()`
  // caller to look it up and pass it in, is what lets `play(itemId)` transparently choose offline
  // vs stream without every call site (PlayerPage, the offline catalog's "Play offline" button)
  // needing to duplicate that decision.
  const { localItems } = useDownloads()
  const isNative = useMemo(() => Capacitor.isNativePlatform(), [])
  const t = useTypeSafeTranslations()

  const htmlPlayer = useMemo(() => (isNative ? null : new HtmlAudioPlayer({ api: client })), [client, isNative])
  const nativePlayer = useMemo(() => (isNative ? createNativeAudioPlayer(AbsAudioPlayerNative) : null), [isNative])
  // WI-1496 t900 Task 3: built directly on the raw `AbsAudioPlayerPlugin` bridge (not the
  // `nativePlayer` wrapper) -- the handoff controller needs the same low-level
  // getState/pause/seek surface the bridge exposes, matching `castHandoff.ts`'s contract.
  const castHandoff = useMemo<CastHandoffController | null>(
    () =>
      isNative
        ? createCastHandoffController(AbsAudioPlayerNative, CastNative, () => castSourceRef.current, (event) => castProgressRef.current(event))
        : null,
    [isNative]
  )
  // Latest `castProgress` handler (reads refs/setters), so the controller built once keeps working.
  const castProgressRef = useRef<(event: CastProgressEvent) => void>(() => undefined)

  const [state, setState] = useState<PlayerState>(INITIAL_PLAYER_STATE)
  const [rate, setRateState] = useState(1)
  const [stalled, setStalled] = useState(false)
  // Error from a transport command (play/pause/seek/...) that was rejected by the native bridge.
  // Kept apart from `state.error` because every native snapshot (now ticking twice a second)
  // replaces `state` wholesale and would wipe it immediately.
  const [actionError, setActionError] = useState<string | null>(null)
  // Latest committed state for event handlers: jump/seek must work from the current position, not
  // from whatever `state` the memoized context value happened to close over.
  const stateRef = useRef<PlayerState>(state)
  useEffect(() => {
    stateRef.current = state
  }, [state])

  const progressSyncRef = useRef<NativeProgressSync | null>(null)
  /** Position native restored from PlaybackStateStore on cold start, keyed by library item. */
  const recoveredPositionRef = useRef<{ libraryItemId: string; currentTime: number } | null>(null)
  const itemIdRef = useRef<string | null>(null)
  /**
   * Incremented by every `play()` and `close()` so an in-flight native `play()` can detect that
   * it has been superseded and hand back whatever it already acquired.
   *
   * Same race `HtmlAudioPlayer.playGeneration` guards (see htmlAudioPlayer.ts): two overlapping
   * `play()` calls each `await client.startSession(...)`, then each overwrite
   * `progressSyncRef.current`. Unlike the web path there is only one ExoPlayer, so audio does
   * not double up -- but the first ABS session is dropped without ever being synced or closed,
   * leaking an open session on the server.
   */
  const playGenerationRef = useRef(0)
  // WI-1496 t900 Task 3: the currently-loaded stream's Cast-load source, kept in lockstep with
  // whatever was last handed to `nativePlayer.load()` (stream or offline) -- `castHandoff`'s
  // `connectCast()` reads this instead of re-resolving a session, preserving the ONE ABS
  // session invariant.
  const castSourceRef = useRef<CastSessionSource | null>(null)

  // Pushes progress listened offline for EVERY stranded item once the server is reachable, instead of
  // waiting for each book to be played again (`startOfflineSession` still replays the item being
  // opened). Native-only (the web path keeps no offline record) and only once signed in.
  //
  // The item the live player is working on is left out while it is playing/buffering/loading: its
  // own progress sync is then the single writer. A merely paused item is fair game -- an offline
  // session has no server sync, so without this the book listened to last would stay stranded for as
  // long as it stays loaded. The shared per-item lock and the store-owned counter in
  // `createOfflineProgressSync` cover the instant a play() overlaps a push.
  const offlineReplayer = useMemo(
    () =>
      isNative && authenticated
        ? createOfflineProgressReplayer(client, SESSION_START_OPTIONS, {
            isItemActive: (libraryItemId) => itemIdRef.current === libraryItemId && ACTIVE_STATUSES.has(stateRef.current.status)
          })
        : null,
    [client, isNative, authenticated]
  )

  // Triggers other than foreground (below): launch/login, after a short delay so it never competes
  // with the first screens' loads, and the WebView's `online` event. Both are best-effort and
  // `run()` never rejects. Only the throttled startup run respects the minimum interval; coming
  // back online always gets a run, since an earlier attempt may have failed precisely because the
  // network was down.
  useEffect(() => {
    if (!offlineReplayer) return
    const startup = setTimeout(() => void offlineReplayer.run(), OFFLINE_REPLAY_STARTUP_DELAY_MS)
    const onOnline = () => void offlineReplayer.run({ force: true })
    window.addEventListener('online', onOnline)
    return () => {
      clearTimeout(startup)
      window.removeEventListener('online', onOnline)
    }
  }, [offlineReplayer])

  // Web path: HtmlAudioPlayer owns its own PlayerState and sync timer -- just relay it.
  useEffect(() => {
    if (!htmlPlayer) return
    return htmlPlayer.subscribe(setState)
  }, [htmlPlayer])

  // Native path: the native side only reports position/play-state snapshots (per the Task 1
  // contract note) -- React owns ABS session start/sync/close via nativeProgressSync.
  useEffect(() => {
    if (!nativePlayer) return
    return nativePlayer.subscribe((snapshot: PlayerSnapshot) => {
      setState((previous) => toPlayerState(previous, snapshot, itemIdRef.current))
      setRateState(snapshot.rate)
      progressSyncRef.current?.observe(snapshot)
    })
  }, [nativePlayer])

  // Stall watchdog: buffering *with intent to play* that outlasts STALL_THRESHOLD_MS is surfaced
  // so the UI can say so. Keyed on the status/intent transition, not on each snapshot, so the
  // native position ticks do not restart the clock.
  const buffering = state.status === 'buffering' && state.playWhenReady
  useEffect(() => {
    if (!buffering) return
    const timer = setTimeout(() => setStalled(true), STALL_THRESHOLD_MS)
    return () => {
      clearTimeout(timer)
      setStalled(false)
    }
  }, [buffering])

  // Loading watchdog (native path): a hung session request / native load becomes an error after
  // LOADING_TIMEOUT_MS instead of leaving every control disabled. Bumping the generation makes the
  // hung play() hand back whatever it eventually acquires rather than installing it.
  const loading = state.status === 'loading'
  useEffect(() => {
    if (!nativePlayer || !loading) return
    const timer = setTimeout(() => {
      playGenerationRef.current++
      setState((previous) => ({ ...INITIAL_PLAYER_STATE, status: 'error', itemId: previous.itemId, error: t('MessagePlayerLoadTimeout') }))
    }, LOADING_TIMEOUT_MS)
    return () => clearTimeout(timer)
  }, [nativePlayer, loading, t])

  // Backgrounding (home button, screen lock, app switcher) must NOT stop playback; only exiting the
  // app does, and that is native's job (`PlayerNotificationService.onTaskRemoved`) because by then
  // the WebView is gone. This reverses the original vertical-slice rule of closing on background
  // (docs/implementation-status.md, Task 4): audiobooks are listened to with the screen off, and the
  // native service is already a `mediaPlayback` foreground service that keeps playing regardless.
  //
  // What backgrounding DOES break is JS: Android throttles or suspends a backgrounded WebView's
  // timers, so the 15 s progress-sync interval cannot be relied on, and position ticks (2 per
  // second from native) are missed while it is frozen.
  //   - leaving the foreground: flush progress right now, while the WebView is still alive;
  //   - returning: re-read native state, because the UI missed an unknown number of ticks (and
  //     possibly a pause/end that happened while away), and let the sync timer pick back up.
  // Native path only: the web/dev-preview <audio> keeps playing in a hidden tab on its own.
  useEffect(() => {
    if (!nativePlayer) return
    let cancelled = false

    const resyncFromNative = async (): Promise<void> => {
      // Same direct plugin round trip as the recovery effect below (not `nativePlayer.getState()`,
      // which only echoes the last `playerState` event this possibly-frozen WebView managed to see).
      const generation = playGenerationRef.current
      let snapshot: PlayerSnapshot
      try {
        snapshot = await AbsAudioPlayerNative.getState()
      } catch {
        return // Service not bound (yet) -- the next live snapshot will catch the UI up.
      }
      const itemId = itemIdRef.current
      if (cancelled || generation !== playGenerationRef.current) return // a play()/close() overtook us
      // Nothing is loaded on the JS side, or a load is still in flight (its own snapshots own the
      // state), or native has nothing: do not overwrite the UI with a stale/empty picture. The
      // snapshot's own `itemId` is the native *session* id, so the JS `itemIdRef` is used instead.
      if (!itemId || stateRef.current.status === 'loading' || snapshot.status === 'idle') return
      setState((previous) => toPlayerState(previous, snapshot, itemId))
      setRateState(snapshot.rate)
      // Feeds the sync's last-known position (stale after a frozen stretch) and restarts/stops its
      // timer to match what native actually did while away (e.g. a sleep-timer pause).
      progressSyncRef.current?.observe(snapshot)
    }

    const listenerHandle = CapacitorApp.addListener('appStateChange', ({ isActive }) => {
      if (isActive) {
        void resyncFromNative()
        // Back in the foreground is often when the network is back too (plane -> home Wi-Fi);
        // throttled, silent, and a no-op when nothing is stranded.
        void offlineReplayer?.run()
      } else {
        // flush() never rejects by contract; the catch is belt-and-braces for a future sync impl.
        void progressSyncRef.current
          ?.flush()
          .catch(() => undefined)
          .then(() => shelvesRefresherRef.current?.schedule())
      }
    })
    return () => {
      cancelled = true
      void listenerHandle.then((handle) => handle.remove())
    }
  }, [nativePlayer, offlineReplayer])

  // WI-1496 t700 Task 4: pick up a session PlayerNotificationService restored from
  // PlaybackStateStore (process death / service recreation) instead of assuming idle on cold
  // start. This only reflects the recovered position/status for display -- it does not rebuild
  // an ExoPlayer media source or resume audio (no token is persisted natively; the user re-enters
  // the item via `play()` to actually resume playback, which reloads a fresh session + token).
  useEffect(() => {
    if (!nativePlayer) return
    let cancelled = false
    // Calls the plugin directly (not `nativePlayer.getState()`, which only returns the
    // in-memory snapshot already tracked from `playerState` events and is synchronous) -- this
    // needs the async round trip to the native side to observe state restored before any
    // `playerState` event has fired yet.
    AbsAudioPlayerNative.getState()
      .then(({ libraryItemId, ...snapshot }: NativeStateResult) => {
        if (cancelled || snapshot.status === 'idle' || !snapshot.itemId) return
        // Remembered so re-opening this item resumes from max(server, recovered): after the app was
        // swiped away the native position may be newer than anything the server received.
        if (libraryItemId) recoveredPositionRef.current = { libraryItemId, currentTime: snapshot.currentTime }
        itemIdRef.current = snapshot.itemId
        setState(snapshot)
        setRateState(snapshot.rate)
      })
      .catch(() => {
        // Service not bound yet or nothing to recover -- fine, stay idle.
      })
    return () => {
      cancelled = true
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [nativePlayer])

  // Android Auto (FND-00466): a tapped / voice-searched book arrives as a native `playRequested`
  // event and starts exactly like an in-app tap -- `play()` picks offline vs stream. The latest
  // play/resume are read through a ref because they close over `localItems` and `client`.
  const autoPlayRef = useRef<(libraryItemId: string) => Promise<void>>(() => Promise.resolve())
  autoPlayRef.current = (libraryItemId) =>
    autoPlayAction(libraryItemId, itemIdRef.current, stateRef.current.status) === 'resume' ? resume() : play(libraryItemId)
  useEffect(() => {
    if (!nativePlayer) return
    const handle = AbsAudioPlayerNative.addListener('playRequested', ({ libraryItemId }) => {
      if (libraryItemId) void autoPlayRef.current(libraryItemId).catch(() => undefined) // play() surfaces its own failure as state
    })
    return () => {
      void handle.then((h) => h.remove())
    }
  }, [nativePlayer])

  // Android Auto's Continue Listening / Libraries sections (FND-04017). Pushed on sign-in (this
  // effect re-runs when the client or auth state changes), then re-pushed, debounced, whenever the
  // server's view of the listener's progress changes: a closed session (`teardownNative`), a pause or
  // end of playback, and a background progress flush. Best-effort: Auto's Downloads section is served
  // natively and needs none of this.
  const shelvesRefresherRef = useRef<AutoShelvesRefresher | null>(null)
  useEffect(() => {
    if (!nativePlayer || !authenticated) return
    const refresher = createAutoShelvesRefresher({
      build: () => buildAutoBrowseShelves(client),
      push: (shelves) => AbsAudioPlayerNative.setBrowseShelves(shelves)
    })
    shelvesRefresherRef.current = refresher
    void refresher.pushNow()
    return () => {
      refresher.cancel()
      if (shelvesRefresherRef.current === refresher) shelvesRefresherRef.current = null
    }
  }, [nativePlayer, authenticated, client])
  // Playback paused or finished: the last progress sync (or the next one) moves Continue Listening.
  useEffect(() => {
    if (state.status === 'paused' || state.status === 'ended') shelvesRefresherRef.current?.schedule()
  }, [state.status])

  async function closeNative(): Promise<void> {
    // Supersede any in-flight play() so it releases its own session instead of installing it
    // after we have already cleaned up.
    playGenerationRef.current++
    await teardownNative({ waitForClose: true })
  }

  /** Releases the native player and the current ABS session. Does not touch `playGenerationRef`
   * -- callers decide whether they are superseding an in-flight play().
   *
   * Never rejects and never waits unboundedly on the server: a failed `stop()` is moot because the
   * next `load()` (or the user's close) surfaces any real problem, and the ABS session close is
   * fire-and-forget (`waitForClose: false`, used when replacing an item so a slow/dead server
   * cannot block the new load) or time-boxed (`waitForClose: true`, used by an explicit close()).
   *
   * `keepForeground` is set only when replacing an item (`play()`): another `load()` follows, and
   * native must not drop its foreground service in between. Now that audio keeps playing in the
   * background, that gap can happen while backgrounded (Android Auto / voice picking another book),
   * where a service that left the foreground may not be allowed back in on Android 12+. An explicit
   * close() leaves it false: the user is looking at the app, and the notification should go. */
  async function teardownNative({ waitForClose, keepForeground = false }: { waitForClose: boolean; keepForeground?: boolean }): Promise<void> {
    if (!nativePlayer) return
    const sync = progressSyncRef.current
    progressSyncRef.current = null
    try {
      await nativePlayer.stop(keepForeground ? { keepForeground } : undefined)
    } catch {
      // Service not bound / already stopped -- nothing to release.
    }
    if (sync) {
      const closing = sync
        .close()
        .catch(() => {
          // Best-effort: the server may already have closed it, or be unreachable.
        })
        // The closed session carries the final progress: refresh Auto's Continue Listening from it.
        .finally(() => shelvesRefresherRef.current?.schedule())
      if (waitForClose) await Promise.race([closing, new Promise<void>((resolve) => setTimeout(resolve, CLOSE_SESSION_WAIT_MS))])
    }
    itemIdRef.current = null
    castSourceRef.current = null
    setState({ ...INITIAL_PLAYER_STATE })
  }

  /** WI-1496 t800 Task 5: plays a complete local download's tracks by URI instead of the ABS
   * stream. Still tries to open/sync a real ABS session first (progress reconciliation once
   * online) via the same `nativeProgressSync` plumbing the stream path uses -- but unlike the
   * stream path, a failure to reach the server (offline/airplane-mode, the whole point of offline
   * playback) is not fatal: playback proceeds unsynced, using the item id itself as a stable
   * session identifier for the player's own state. Progress made that way is pushed by
   * `offlineReplayer` once the server is reachable again (foreground / network back / launch), and
   * also here, for this item, as soon as a session is obtained.
   *
   * `serverCurrentTime` is the position the server session reports, or null when it fell back to
   * unsynced (no server to ask). The caller combines it with the local offline record
   * (`resolveOfflineStartTime`) -- it is NOT the start position on its own, because after offline
   * listening the server is stale. When a session was obtained, any progress recorded offline is
   * pushed up first (`replayUnsyncedOfflineProgress`; best-effort, never throws). */
  async function startOfflineSession(itemId: string): Promise<{ sessionId: string; sync: NativeProgressSync | null; serverCurrentTime: number | null }> {
    try {
      const session = await client.startSession(itemId, SESSION_START_OPTIONS)
      await replayUnsyncedOfflineProgress(client, session.id, itemId, session.currentTime)
      // Returned rather than assigned to progressSyncRef so the caller can drop it (closing the
      // session) if this play() attempt was superseded while the request was in flight.
      return { sessionId: session.id, sync: createNativeProgressSync(client, session.id, { delegatedToNative: true }), serverCurrentTime: session.currentTime }
    } catch (error) {
      // A server that answered with a 4xx (401 after the client's own token refresh failed, 403,
      // 404) is not "offline": playing unsynced would hide a real auth/permission problem.
      if (error instanceof AbsApiError && error.status >= 400 && error.status < 500) throw error
      // No network / server unreachable -- expected for offline playback. Play unsynced.
      // Prefixed so it can never equal the library item id: the recovery effect adopts the native
      // session id as `state.itemId`, and PlayerPage skips play() when `state.itemId === itemId`,
      // which left a recovered offline session as a dead player on the next cold start.
      return { sessionId: `offline:${itemId}`, sync: null, serverCurrentTime: null }
    }
  }

  async function loadOfflineTracks(sessionId: string, tracks: LocalTrack[], currentTime: number, manifest: LocalManifest | null, itemId: string, syncProgress: boolean): Promise<void> {
    if (!nativePlayer) return
    const chapters = manifest?.chapters
    await nativePlayer.load({
      // Native syncs a real server session itself (silently retrying while offline); an unsynced
      // `offline:` session has nothing server-side to sync to.
      syncProgress,
      session: {
        id: sessionId,
        libraryItemId: itemId,
        currentTime,
        audioTracks: tracks.map((track) => ({ index: track.index, contentUrl: track.contentUrl, duration: track.duration })),
        // A streamed session already carries the server's chapters; without these an offline load
        // would leave the native notification/lock-screen/headset buttons skipping whole files
        // while the in-app buttons skip chapters.
        ...(chapters && chapters.length > 0 ? { chapters } : {})
      },
      accessToken: client.getAccessToken() ?? '',
      serverUrl: client.getServerUrl() ?? '',
      // From the manifest, so an offline notification still has a title and cover with no server.
      metadata: offlineNowPlayingMetadata(manifest, itemId)
    })
  }

  /** [resumeAt] (seconds) is the position a retry after a failure must not rewind past: the
   * server's own progress is stale by whatever was listened since the last sync. */
  async function play(itemId: string, resumeAt = 0): Promise<void> {
    if (nativePlayer) {
      // Claim this generation first so any already-running play() sees itself superseded.
      const generation = ++playGenerationRef.current
      setActionError(null)

      // Consumed once: a position native recovered on cold start for THIS item wins over an older
      // server position (resumeAt is already max-ed against the server below).
      const recovered = recoveredPositionRef.current
      recoveredPositionRef.current = null
      if (recovered && recovered.libraryItemId === itemId) resumeAt = Math.max(resumeAt, recovered.currentTime)

      const local = localItems.find((entry) => entry.libraryItemId === itemId)
      const manifest = parseLocalManifest(local)
      const source = selectPlaybackSource({ id: itemId }, manifest)

      /**
       * Superseded mid-flight: hand our ABS session back so it is not left open forever.
       *
       * Deliberately does NOT touch the native player. There is only one ExoPlayer and the
       * play() that superseded us already owns it (its teardownNative() stopped it, and it is
       * about to load its own content) -- stopping it here would kill the newer playback.
       * The close is best-effort: if the newer teardown already closed this session the server
       * rejects the second attempt, which is harmless and must not surface as a playback error.
       */
      const abandon = async (sync: NativeProgressSync | null): Promise<void> => {
        if (!sync) return
        try {
          await sync.close()
        } catch {
          // Already closed by the superseding teardown -- nothing left to release.
        }
      }

      try {
        // Inside the try so a failure here lands in the error state (with a retry path) rather
        // than escaping with the UI stuck on whatever state preceded it.
        await teardownNative({ waitForClose: false, keepForeground: true })
        if (generation !== playGenerationRef.current) return

        // Read AFTER teardownNative: closing the previous playback flushes its local record, and
        // re-opening the same item must see that flush. Only offline playback keeps a local record
        // (a downloaded item always resolves to `source.kind === 'offline'`), so the stream path
        // has nothing to seed.
        const localProgress = source.kind === 'offline' ? localOfflineProgressStorage.read(itemId) : null

        itemIdRef.current = itemId
        // Seeded from the local record so the UI shows the resume position while loading instead
        // of flashing 0:00 (the native snapshots take over once the player is ready).
        setState({ ...INITIAL_PLAYER_STATE, status: 'loading', itemId, currentTime: localProgress?.currentTime ?? 0 })

        if (source.kind === 'offline') {
          // WI-1496 t900 Task 3: offline tracks are local file/content URIs -- not reachable by
          // a Cast receiver (a separate device on the network), so Cast handoff is unavailable
          // for offline playback until a local HTTP relay exists. Left null rather than handed
          // to `cast.load()` with a URI the receiver could never fetch.
          castSourceRef.current = null

          const { sessionId, sync, serverCurrentTime } = await startOfflineSession(itemId)
          if (generation !== playGenerationRef.current) return await abandon(sync)

          // max(server, local), not "prefer the server": after offline listening the server is
          // stale and preferring it would rewind the user, then overwrite their real progress.
          await loadOfflineTracks(sessionId, source.tracks, Math.max(resumeAt, resolveOfflineStartTime(serverCurrentTime, localProgress)), manifest, itemId, sync !== null)
          if (generation !== playGenerationRef.current) return await abandon(sync)

          // Always populated for offline playback (even with no server session) so a local record
          // is kept whether or not the server is reachable -- that is what makes the NEXT offline
          // resume work. `sync` is the server sync it wraps, or null when unsynced.
          progressSyncRef.current = createOfflineProgressSync(itemId, sync)
          await nativePlayer.play()
          return
        }

        const started = await client.startSession(itemId, SESSION_START_OPTIONS)
        // max(server, resumeAt): resumeAt also carries a position native recovered after the app
        // was killed, which the server may never have received (same rule as the offline path).
        const session = resumeAt > started.currentTime ? { ...started, currentTime: resumeAt } : started
        const sync = createNativeProgressSync(client, session.id, { delegatedToNative: true })
        if (generation !== playGenerationRef.current) return await abandon(sync)

        const accessToken = client.getAccessToken()
        const serverUrl = client.getServerUrl()
        if (!accessToken || !serverUrl) throw new Error('Not authenticated')

        progressSyncRef.current = sync
        await nativePlayer.load({ session: { ...session, libraryItemId: itemId }, accessToken, serverUrl, metadata: streamNowPlayingMetadata(session, itemId), syncProgress: true })
        if (generation !== playGenerationRef.current) return await abandon(sync)
        // Push the advanced position now (best-effort): native only syncs once listening starts.
        if (session !== started) void client.syncSession(session.id, { currentTime: session.currentTime, timeListened: 0 }).catch(() => undefined)

        // WI-3940 t2500 (FND-00467): every track, in index order, so a multi-file book casts as a
        // Cast queue whose whole-book time matches the native player's (`buildCastSource`).
        castSourceRef.current = buildCastSource({
          tracks: session.audioTracks,
          serverUrl,
          accessToken,
          title: streamNowPlayingMetadata(session, itemId).title ?? itemId
        })
        await nativePlayer.play()
      } catch (error) {
        // A superseded attempt must not clobber the newer attempt's state or surface its failure.
        if (generation !== playGenerationRef.current) return
        setState({ ...INITIAL_PLAYER_STATE, status: 'error', itemId, error: errorMessage(error, 'Playback failed') })
        throw error
      }
      return
    }
    await htmlPlayer?.play(itemId)
  }

  /** Optimistic local `playWhenReady`: flips the intent immediately on tap so the button reflects
   * it without waiting on the native round trip; the next native snapshot reconciles it. */
  function setPlayWhenReady(playWhenReady: boolean): void {
    stateRef.current = { ...stateRef.current, playWhenReady }
    setState((previous) => (previous.status === 'idle' ? previous : { ...previous, playWhenReady }))
  }

  /** Runs a native transport command, surfacing a rejection (e.g. "Native player service not bound
   * yet") through `actionError` instead of discarding it; `revert` undoes any optimistic update. */
  async function runNativeCommand(command: Promise<void>, fallback: string, revert?: () => void): Promise<void> {
    setActionError(null)
    try {
      await command
    } catch (error) {
      revert?.()
      setActionError(errorMessage(error, fallback))
    }
  }

  function pause(): void {
    if (castHandoff?.isCasting()) {
      const previous = stateRef.current.playWhenReady
      setPlayWhenReady(false)
      void runNativeCommand(castHandoff.pause(), 'Could not pause playback', () => setPlayWhenReady(previous))
      return
    }
    if (nativePlayer) {
      const previous = stateRef.current.playWhenReady
      setPlayWhenReady(false)
      void runNativeCommand(nativePlayer.pause(), 'Could not pause playback', () => setPlayWhenReady(previous))
      return
    }
    htmlPlayer?.pause()
  }

  async function resume(): Promise<void> {
    if (castHandoff?.isCasting()) {
      const previous = stateRef.current.playWhenReady
      setPlayWhenReady(true)
      await runNativeCommand(castHandoff.play(), 'Could not start playback', () => setPlayWhenReady(previous))
      return
    }
    if (nativePlayer) {
      // A failed player (e.g. the stream's baked-in bearer token expired, or the connection died
      // during a long pause) cannot be fixed by native play(): it would re-prepare the same media
      // with the same stale token. Reload through play(), which opens a fresh session + token.
      const failed = stateRef.current
      if (failed.status === 'error' && failed.itemId) {
        await play(failed.itemId, failed.currentTime).catch(() => undefined) // play() surfaces its own failure as state
        return
      }
      const previous = stateRef.current.playWhenReady
      setPlayWhenReady(true)
      await runNativeCommand(nativePlayer.play(), 'Could not start playback', () => setPlayWhenReady(previous))
      return
    }
    try {
      await htmlPlayer?.resume()
    } catch (error) {
      setActionError(errorMessage(error, 'Could not start playback'))
    }
  }

  function seek(time: number): void {
    if (castHandoff?.isCasting()) {
      stateRef.current = { ...stateRef.current, currentTime: time }
      setState((previous) => ({ ...previous, currentTime: time }))
      void runNativeCommand(castHandoff.seek(time), 'Could not seek')
      return
    }
    if (nativePlayer) {
      // Optimistic position too: back-to-back jumps must build on each other, not on the last
      // native snapshot.
      stateRef.current = { ...stateRef.current, currentTime: time }
      setState((previous) => ({ ...previous, currentTime: time }))
      void runNativeCommand(nativePlayer.seek(time), 'Could not seek')
      return
    }
    htmlPlayer?.seek(time)
  }

  async function close(): Promise<void> {
    setActionError(null)
    if (nativePlayer) {
      await closeNative()
      // The item just released was excluded from replays while it played; now it is not.
      void offlineReplayer?.run({ force: true })
      return
    }
    await htmlPlayer?.close()
  }

  function setRate(nextRate: number): void {
    if (castHandoff?.isCasting()) {
      void runNativeCommand(castHandoff.setRate(nextRate), 'Could not change playback speed')
      setRateState(nextRate)
      return
    }
    if (nativePlayer) {
      void runNativeCommand(nativePlayer.setRate(nextRate), 'Could not change playback speed')
      setRateState(nextRate)
    }
    // HtmlAudioPlayer doesn't implement rate control yet -- no-op on web.
  }

  function jumpForward(seconds = DEFAULT_JUMP_FORWARD_SECONDS): void {
    const { currentTime, duration } = stateRef.current
    const target = currentTime + seconds
    seek(duration > 0 ? Math.min(target, duration) : target)
  }

  function jumpBackward(seconds = DEFAULT_JUMP_BACKWARD_SECONDS): void {
    seek(Math.max(0, stateRef.current.currentTime - seconds))
  }

  /** A failed handoff (device picker dismissed, receiver unreachable) has already put native
   * playback back; the reason is surfaced like any other rejected transport command. */
  async function connectCast(): Promise<void> {
    if (!castHandoff) return
    setActionError(null)
    try {
      await castHandoff.connectCast()
    } catch (error) {
      setActionError(errorMessage(error, 'Could not start casting'))
    }
  }

  async function disconnectCast(): Promise<void> {
    await runNativeCommand(castHandoff?.disconnectCast() ?? Promise.resolve(), 'Could not stop casting')
  }

  // FND-04015: while casting the native player is paused, so the receiver's position is the only
  // live one: show it, and report it to the server (native's own syncer is idle).
  castProgressRef.current = (event) => {
    const next = { currentTime: event.currentTime, playWhenReady: event.playing, status: event.playing ? ('playing' as const) : ('paused' as const) }
    stateRef.current = { ...stateRef.current, ...next }
    setState((previous) => (previous.status === 'idle' ? previous : { ...previous, ...next }))
    setRateState(event.rate)
    void progressSyncRef.current?.reportCastProgress(event.currentTime)
  }

  function isCasting(): boolean {
    return castHandoff?.isCasting() ?? false
  }

  /** WI-3940 t2500: false for offline downloads (a receiver cannot fetch on-device files) and when
   * nothing is loaded -- a Cast control must be hidden, not shown and failing, in that case. */
  function canCast(): boolean {
    return castHandoff?.canCast() ?? false
  }

  function setSleepTimer(seconds: number | null, options?: SleepTimerOptions): void {
    if (nativePlayer) {
      void runNativeCommand(nativePlayer.setSleepTimer(seconds, options), 'Could not set the sleep timer')
    }
    // No sleep timer support on the web/dev-preview path.
  }

  const visibleState = useMemo<PlayerState>(() => (actionError && !state.error ? { ...state, error: actionError } : state), [state, actionError])

  const value = useMemo<PlayerContextValue>(
    () => ({ state: visibleState, stalled, rate, play, pause, resume, seek, close, setRate, jumpForward, jumpBackward, setSleepTimer, connectCast, disconnectCast, isCasting, canCast }),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [visibleState, stalled, rate, htmlPlayer, nativePlayer, castHandoff, client, localItems, offlineReplayer]
  )

  return <PlayerContext.Provider value={value}>{children}</PlayerContext.Provider>
}

export function usePlayer(): PlayerContextValue {
  const value = useContext(PlayerContext)
  if (!value) {
    throw new Error('usePlayer must be used within a PlayerProvider')
  }
  return value
}
