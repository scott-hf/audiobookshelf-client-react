package com.hellofriend.shelfdroid.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.session.MediaButtonReceiver
import com.hellofriend.shelfdroid.MediaPlayerWidget
import com.hellofriend.shelfdroid.PlayerCommand
import com.hellofriend.shelfdroid.managers.DbManager
import com.hellofriend.shelfdroid.managers.SleepTimerManager
import com.hellofriend.shelfdroid.managers.SleepTimerOptions
import com.hellofriend.shelfdroid.managers.SleepTimerResetWatcher
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.ForwardingPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.source.ConcatenatingMediaSource
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.ui.PlayerNotificationManager
import com.google.android.exoplayer2.upstream.DefaultDataSource
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy
import com.hellofriend.shelfdroid.data.PlaybackSession
import com.hellofriend.shelfdroid.data.SessionChapter
import com.hellofriend.shelfdroid.data.SessionMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Foreground service owning the ExoPlayer instance, MediaSessionCompat, and playback
 * notification. Adapted (not ported verbatim) from the donor app's 2200-line
 * `PlayerNotificationService.kt`: this milestone strips database/downloader/cast and
 * MediaSessionConnector-driven queue navigation entirely, wiring the media session's playback
 * state and callback manually instead. Accepts exactly one already-resolved [PlaybackSession]
 * per `load()` call (from the Task 1 TS contract), never resolves one itself.
 *
 * It is also the app's `MediaBrowserServiceCompat` (FND-00466): Android Auto, System UI and the
 * Assistant connect through the `android.media.browse.MediaBrowserService` intent filter, get
 * this service's session token, and browse [BrowseCatalog] (offline catalog first, cached ABS
 * shelves once JS supplies them). The in-app Capacitor plugin still binds with a plain intent and
 * gets [LocalBinder]; see [onBind].
 */
class PlayerNotificationService : MediaBrowserServiceCompat() {
    private val tag = "PlayerNotificationService"
    private val binder = LocalBinder()

    /** Bridge to the Capacitor plugin: forwards each translated snapshot to the JS side, which
     * owns ABS progress-sync duties (per the Task 1 contract note) -- this service only signals
     * the need via [ReducerResult.syncFinalProgress], never syncs to the ABS server itself. */
    interface PlaybackStateEmitter {
        fun onPlayerState(snapshot: PlayerSnapshot)
    }

    var stateEmitter: PlaybackStateEmitter? = null

    /** Android Auto browse catalog (WI-1496 t900 Task 1, FND-00466). Offline-first: the
     * `DbManager` offline catalog (the same `shelfdroid_db` directory the download plugins use)
     * is always browsable, with no JS and no network; the JS side's cached ABS shelves join it
     * via [setBrowseRepository]. Lazy because the context is only attached after construction. */
    private val browseCatalog by lazy {
        val dbDir = java.io.File(applicationContext.filesDir, "shelfdroid_db")
        BrowseCatalog(OfflineBrowseRepository { DbManager(dbDir).localItems() })
    }

    /** `onLoadChildren`/`onSearch` work (offline catalog file reads, shelf callbacks) runs here,
     * never on the main thread; results are posted back to [mainHandler]. */
    private val browseExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Notified when Android Auto resolves a browse/search request to an already-known/cached
     * mediaId. This service never loads it itself (see [load]'s doc note); forwards to the JS
     * bridge, which owns ABS session-resolution + `load()`, exactly like any other play action. */
    @Volatile
    var playbackRequestListener: PlaybackRequestListener? = null
        set(value) {
            field = value
            // A streamed book tapped on Auto before the bridge existed (FND-04018) is replayed now.
            value?.let { coldStart.replay(it) }
        }

    /** Auto taps that arrive while [playbackRequestListener] is null (cold app process): a
     * downloaded book plays natively, a streamed one waits here for the listener. */
    private val coldStart by lazy {
        val dbDir = java.io.File(applicationContext.filesDir, "shelfdroid_db")
        ColdStartPlayback(
            pending = PendingPlaybackRequests(),
            localItem = { id -> DbManager(dbDir).localItems().firstOrNull { it.libraryItemId == id } },
            // Only a recovered session of the same book carries a position worth resuming.
            resumeSeconds = { id -> if (currentSession?.libraryItemId == id) lastSnapshot.currentTimeMs / 1000.0 else 0.0 },
            startNative = { session ->
                mainHandler.post {
                    load(session, accessToken = "", serverUrl = "", syncProgress = false)
                    play()
                }
            }
        )
    }

    /** Supplies the JS side's cached ABS shelves (merged after the offline catalog) and tells
     * connected browsers (Android Auto) to reload. */
    fun setBrowseRepository(repository: BrowseRepository) {
        browseCatalog.setShelves(repository)
        notifyChildrenChanged(BrowseTree.ROOT)
    }

    /** Over the tree the browser last loaded, so a tapped id resolves against what Auto showed. */
    private fun playbackPreparer(): MediaSessionPlaybackPreparer? =
        playbackRequestListener?.let { MediaSessionPlaybackPreparer(browseCatalog.tree(), it) }

    /** Called from [MediaSessionCallback.onPlayFromMediaId]. No-op (returns false) until
     * [playbackRequestListener] has been set. */
    fun preparePlaybackFromMediaId(mediaId: String): Boolean =
        playbackPreparer()?.onPrepareFromMediaId(mediaId) ?: coldStart.handle(browseCatalog.tree(), mediaId)

    /** Called from [MediaSessionCallback.onPlayFromSearch] (Android Auto voice search). */
    fun preparePlaybackFromSearch(query: String): Boolean =
        playbackPreparer()?.onPrepareFromSearch(query) ?: coldStart.handleSearch(browseCatalog.tree(), query)

    /** Allow-listed hosts (Android Auto, System UI, ...) browse the catalog; any other caller gets
     * an empty root (see [BrowseAccess]). Never null, so every caller can at least connect. */
    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot =
        BrowserRoot(BrowseAccess.rootIdFor(clientPackageName, clientUid, Process.myUid()), browserRootExtras())

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        answerOffMainThread(result) { browseCatalog.loadChildren(parentId) }
    }

    override fun onSearch(query: String, extras: Bundle?, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        answerOffMainThread(result) { browseCatalog.search(query) }
    }

    /** Detaches [result], resolves [items] on [browseExecutor], and sends the mapped list (null =
     * unknown id or a failed read, which the browser treats as an error) back on the main thread. */
    private fun answerOffMainThread(
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>,
        items: () -> List<BrowseItem>?
    ) {
        result.detach()
        try {
            browseExecutor.execute {
                val mapped = try {
                    items()?.mapTo(mutableListOf()) { it.toMediaItem() }
                } catch (e: Exception) {
                    Log.w(tag, "browse read failed: ${e.message}")
                    null
                }
                mainHandler.post { result.sendResult(mapped) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            result.sendResult(null) // service is being destroyed
        }
    }

    private fun BrowseItem.toMediaItem(): MediaBrowserCompat.MediaItem {
        val description = MediaDescriptionCompat.Builder()
            .setMediaId(mediaId)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        val flags = if (isPlayable) MediaBrowserCompat.MediaItem.FLAG_PLAYABLE else MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
        return MediaBrowserCompat.MediaItem(description, flags)
    }

    /** Android Auto content-style hints (list rows for both containers and books) and the
     * browse-search flag that routes Auto's search box to [onSearch]. */
    private fun browserRootExtras(): Bundle = Bundle().apply {
        putBoolean(BROWSER_SEARCH_SUPPORTED, true)
        putBoolean(CONTENT_STYLE_SUPPORTED, true)
        putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST_ITEM)
        putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM)
    }

    lateinit var player: ExoPlayer
        private set
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var playerNotificationManager: PlayerNotificationManager

    var currentSession: PlaybackSession? = null
        private set
    /** The token JS passed with the last `load()`, advanced whenever a stream/cover 401 refresh
     * succeeds. Only a FALLBACK for [requestAuth] (the secure store is the source of truth) and the
     * "is there any token" check in [coverUrlFor]. Read on loader/IO threads, hence volatile. */
    @Volatile
    private var accessToken: String = ""
    @Volatile
    private var serverUrl: String = ""

    // The refresher reads/writes the SAME encrypted store as SecureSessionPlugin (its prefs are
    // created lazily, on the sync executor / loader thread, long after onCreate attached the context).
    private val tokenRefresher = com.hellofriend.shelfdroid.SessionTokenRefresher(com.hellofriend.shelfdroid.EncryptedSecureStore(this))

    /** Per-request token for the stream data source and cover fetches: the stored token for the
     * loaded server at request time, so an expiry after `load()` does not 401 every later request. */
    private val requestAuth = object : RequestAuth {
        override fun currentToken(): String? {
            val server = serverUrl
            val stored = if (server.isBlank()) null else tokenRefresher.currentToken(server)
            return stored?.takeIf { it.isNotBlank() } ?: accessToken.takeIf { it.isNotBlank() }
        }

        override fun refreshAfter401(failedToken: String): String? {
            val server = serverUrl
            if (server.isBlank()) return null
            return tokenRefresher.refreshAfter401(server, failedToken)?.also {
                Log.i(tag, "stream/cover request got 401; access token refreshed")
                accessToken = it
            }
        }
    }

    /** Native ABS progress sync (see [ProgressSyncer]): JS cannot sync while its WebView is frozen. */
    private val syncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val progressSyncer = ProgressSyncer(
        OkHttpSyncTransport(),
        syncExecutor,
        android.os.SystemClock::elapsedRealtime,
        auth = tokenRefresher,
        log = { Log.w(tag, it) }
    )

    /** Whether the loaded session's progress is synced natively; persisted with the recovery state. */
    private var syncProgress = false

    /** Title/author/cover of the loaded book, as JS supplied them with `load()`; blank before the
     * first load. Main thread only, like everything that reads it. */
    private var sessionMetadata = SessionMetadata()

    /** Cover fetches (and their completion callbacks) run on the main looper so the cache and the
     * notification/session updates they trigger stay single-threaded; the actual download hops to
     * IO inside [loadCoverBitmap]. Cancelled in [onDestroy]. */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // The token is read from the secure store when a fetch runs (not captured), and a 401 refreshes once.
    private val coverCache = CoverArtCache { url -> loadCoverBitmap(applicationContext, url, requestAuth) }

    /** What [updateNowPlaying] last pushed; it skips the session/notification update while this
     * still matches. Reset on load/end so a new session always publishes. */
    private var lastNowPlayingKey: Pair<NowPlayingInfo, Boolean>? = null

    // Read by the Capacitor plugin thread via getState(); written on the main thread.
    @Volatile
    private var lastSnapshot = PlayerSnapshot(PlayerStatus.IDLE, 0, 0, 1f)

    /** WI-1496 t700 Task 4: survives process death / service recreation. Real store is plain
     * SharedPreferences (see PlaybackStateStore's doc note on why unencrypted is fine here);
     * mutable + open for test injection, mirroring SecureSessionPlugin's `storeOverride`. */
    lateinit var stateStore: PlaybackStateStore

    private lateinit var playerListener: PlayerListener

    /** Per-file durations of the loaded session, in window order (built in [load]); empty until
     * the first load. Immutable, so safe to read from any thread. */
    @Volatile
    private var trackTimeline = TrackTimeline(emptyList())

    /** The loaded session's chapters (whole-book seconds); empty until a load that carries some. */
    @Volatile
    private var sessionChapters: List<SessionChapter> = emptyList()

    /** Position ticker: ExoPlayer only reports state changes, so while playing/buffering this
     * re-emits the snapshot every [POSITION_TICK_MS]. Runs on the main looper (the ExoPlayer's
     * application looper); started/stopped from [syncTicker] and torn down in [stop]/[onDestroy]. */
    private val tickHandler = Handler(Looper.getMainLooper())
    private var tickScheduled = false
    private var lastTickPersistAt = 0L
    private val tickRunnable = object : Runnable {
        override fun run() {
            tickScheduled = false
            if (!::player.isInitialized || !::playerListener.isInitialized) return
            if (shouldTick()) {
                playerListener.emitSnapshot(player, isTick = true)
                scheduleTick()
            }
        }
    }

    private val sleepTimerManager = SleepTimerManager()
    private val sleepCheckHandler = Handler(Looper.getMainLooper())
    private val sleepCheckRunnable = object : Runnable {
        override fun run() {
            if (sleepTimerManager.isRunning && sleepTimerManager.isExpired()) {
                Log.d(tag, "Sleep timer expired, pausing")
                pause() // restores full volume so the next play is not silent
                stopSleepTimer()
                return
            }
            if (sleepTimerManager.isRunning) {
                applySleepFade()
                sleepCheckHandler.postDelayed(this, 1_000)
            }
        }
    }
    private val sleepResetWatcher = SleepTimerResetWatcher(this) { resetSleepTimer() }

    /** Shake / screen-on: restart at the original length and undo any fade already applied. */
    private fun resetSleepTimer() {
        if (!sleepTimerManager.isRunning) return
        sleepTimerManager.reset()
        applySleepFade()
    }

    /** Fade only while audio is actually playing; a paused player is always at full volume. */
    private fun applySleepFade() {
        if (!::player.isInitialized) return
        player.volume = if (player.playWhenReady) sleepTimerManager.volumeFactor() else 1f
    }

    private fun stopSleepTimer() {
        sleepCheckHandler.removeCallbacks(sleepCheckRunnable)
        sleepResetWatcher.stop()
        sleepTimerManager.cancel()
        if (::player.isInitialized) player.volume = 1f
    }

    /** Armed by `stop(keepForeground = true)` (an item replacement): if no `load()` follows within
     * [FOREGROUND_HANDOVER_TIMEOUT_MS] the foreground status that was deliberately kept is released,
     * so a failed replacement cannot leave an idle foreground notification up forever. */
    private val foregroundReleaseHandler = Handler(Looper.getMainLooper())
    @Suppress("DEPRECATION")
    private val foregroundReleaseRunnable = Runnable {
        if (currentSession == null) {
            Log.d(tag, "No load() followed the item replacement, releasing the kept foreground")
            stopForeground(true)
            stopSelf()
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): PlayerNotificationService = this@PlayerNotificationService
    }

    /** A media-browser connection (Android Auto etc.) binds with [SERVICE_INTERFACE] and gets the
     * browser binder; the in-app plugin binds with a plain explicit intent and gets [LocalBinder]. */
    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    /** Only the media-button start is handled here. The home-screen widget's buttons no longer
     * start this service: it is exported (media-browser intent filter), so any app could send the
     * widget actions. They go to the non-exported [MediaPlayerWidget] receiver instead, which
     * calls [runWidgetCommand] on the already-running service. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            handleMediaButtonStart(intent)
        }
        return START_NOT_STICKY
    }

    /** A home-screen widget button (WI-1496 t900 Task 2), mapped by [MediaPlayerWidget.commandFor]
     * onto the existing play/pause/jump surface. Main thread (the widget receiver's `onReceive`). */
    fun runWidgetCommand(command: PlayerCommand) {
        if (!::player.isInitialized) return
        when (command) {
            PlayerCommand.PLAY_PAUSE -> if (player.isPlaying) pause() else play()
            PlayerCommand.JUMP_BACK -> jumpBackward()
            PlayerCommand.JUMP_FORWARD -> jumpForward()
        }
    }

    /** Being a media-browser service makes `MediaButtonReceiver` (the session's media-button
     * receiver, used once the process is gone) resolve to this service and start it with
     * `startForegroundService`, which obliges a `startForeground()` within seconds or the system
     * kills the app. So: enter the foreground with a placeholder, dispatch the button to the
     * session, and leave again unless that actually started playback (whose own notification then
     * replaces the placeholder under the same id). */
    @Suppress("DEPRECATION")
    private fun handleMediaButtonStart(intent: Intent) {
        val wasPlaying = playbackIntended()
        if (!wasPlaying) enterForegroundWithPlaceholder()
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        if (!wasPlaying && !playbackIntended()) {
            // play() on an empty player (nothing loaded since the process died) still flips
            // playWhenReady; clear it so the next load() does not start on its own.
            if (::player.isInitialized) player.playWhenReady = false
            stopForeground(true)
            if (currentSession == null) stopSelf()
        }
    }

    /** Playing, or about to: play intent on a player that actually holds media. */
    private fun playbackIntended(): Boolean =
        ::player.isInitialized && player.playWhenReady && player.mediaItemCount > 0

    private fun enterForegroundWithPlaceholder() {
        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(com.google.android.exoplayer2.ui.R.drawable.exo_notification_small_icon)
            .setContentTitle(NOTIFICATION_CHANNEL_NAME)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: IllegalStateException) {
            Log.w(tag, "media-button startForeground refused: ${e.message}")
        } catch (e: SecurityException) {
            Log.w(tag, "media-button startForeground not permitted: ${e.message}")
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Context isn't attached during Service construction, so this can't be a field
        // initializer -- PlaybackStateStore(this) would NPE inside getSharedPreferences() before
        // onCreate() runs (confirmed via real-device crash, WI-1496).
        stateStore = PlaybackStateStore(this)

        mediaSession = MediaSessionCompat(this, tag).apply {
            setSessionActivity(launchActivityPendingIntent())
            setCallback(MediaSessionCallback(this@PlayerNotificationService))
            setMediaButtonReceiver(
                PendingIntent.getBroadcast(
                    this@PlayerNotificationService,
                    0,
                    Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this@PlayerNotificationService, MediaButtonReceiver::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            isActive = true
        }
        // Media-browser clients (Android Auto) control playback through this same session.
        sessionToken = mediaSession.sessionToken

        val resolvedChannelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel()
        } else {
            NOTIFICATION_CHANNEL_ID
        }

        val builder = PlayerNotificationManager.Builder(this, NOTIFICATION_ID, resolvedChannelId)
        builder.setNotificationListener(PlayerNotificationListener(this))
        // Without an adapter the notification has no title/text/artwork of its own and just reads
        // "<app> is running"; the session metadata alone does not feed it.
        builder.setMediaDescriptionAdapter(NotificationDescriptionAdapter())
        playerNotificationManager = builder.build()
        playerNotificationManager.setMediaSessionToken(mediaSession.sessionToken)
        playerNotificationManager.setUsePlayPauseActions(true)
        // Previous/next are CHAPTER navigation (see [ChapterNavigationPlayer]); the buttons only
        // appear while the loaded book has chapters to skip between.
        playerNotificationManager.setUseNextAction(true)
        playerNotificationManager.setUsePreviousAction(true)
        playerNotificationManager.setUseNextActionInCompactView(true)
        playerNotificationManager.setUsePreviousActionInCompactView(true)
        playerNotificationManager.setUseChronometer(false)
        playerNotificationManager.setUseStopAction(false)
        playerNotificationManager.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        playerNotificationManager.setPriority(NotificationCompat.PRIORITY_LOW)

        initializePlayer()
        restoreRecoveryState()
        // A browser that connects before any player event must already see the play-from-id/search
        // actions, or Android Auto renders the catalog as untappable.
        updateMediaSessionPlaybackState(lastSnapshot)
    }

    /** Reads any [PlaybackStateStore] entry written by a prior instance of this service (this
     * process, an earlier process before it died, etc.) and surfaces it as a paused, recoverable
     * snapshot -- `currentSession`/`getState()` reflect it immediately, before any `load()` call
     * rebuilds a real ExoPlayer media source. Never touches the player or requests a token: full
     * resumption of audio is the JS side's job (re-fetch the token from `SecureSessionPlugin`,
     * call `load()` again) once it observes this recoverable state via `getState()`. */
    private fun restoreRecoveryState() {
        val stored = stateStore.load() ?: return
        val recovered = PlaybackStateStore.sessionFromJson(stored.sessionJson)
        currentSession = recovered
        // Title/author and the chapters they are read against, both persisted with the snapshot.
        // No cover is fetched: there is no access token until JS re-supplies one with load(), and
        // `coverUrlFor` declines an http cover without it rather than starting a doomed request.
        sessionMetadata = recovered.metadata
        sessionChapters = recovered.chapters
        lastSnapshot = PlayerSnapshot(PlayerStatus.PAUSED, stored.positionMs, lastSnapshot.durationMs, stored.rate)
        // Native sync survives the restart: session id + server come from the recovery entry, the
        // token from the secure store (blank here = the syncer reads it on its executor). The
        // recovered position is NOT pushed on its own (the JS cold start reconciles it with the
        // server's); only listening after a resume is synced.
        if (stored.syncProgress && stored.serverUrlFingerprint.isNotBlank()) {
            serverUrl = stored.serverUrlFingerprint
            syncProgress = true
            progressSyncer.bind(SyncTarget(stored.sessionId, stored.serverUrlFingerprint, ""), knownPositionMs = stored.positionMs)
        }
        // Publish it now. Nothing else will until the next load(): with no media source there are
        // no player events, so without this the session a lock screen or Bluetooth head unit finds
        // during the recovery window reports `metadata: null`, exactly as before this feature.
        updateNowPlaying()
    }

    private fun createNotificationChannel(): String {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        )
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        return NOTIFICATION_CHANNEL_ID
    }

    private fun initializePlayer() {
        // Explicit buffer windows (see PlayerConstants) instead of the defaults, so a stalled
        // connection re-buffers quickly once data flows again.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, BUFFER_FOR_PLAYBACK_MS, BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
            .build()
        player = ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        player.setHandleAudioBecomingNoisy(true)
        playerListener = PlayerListener(this)
        player.addListener(playerListener)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        player.setAudioAttributes(audioAttributes, true)
        playerNotificationManager.setPlayer(ChapterNavigationPlayer(player))
    }

    /*
      User-callable methods -- called by plugins/AbsAudioPlayer.kt.
     */

    /** [syncProgress]: JS handed ABS progress sync for this (real, server-side) session to native. */
    fun load(session: PlaybackSession, accessToken: String, serverUrl: String, syncProgress: Boolean = false) {
        this.syncProgress = syncProgress && serverUrl.isNotBlank()
        progressSyncer.bind(if (this.syncProgress) SyncTarget(session.id, serverUrl, accessToken) else null)
        if (session.audioTracks.isEmpty()) {
            Log.e(tag, "load: session ${session.id} has no audio tracks")
            applyReducerResult(
                ReducerResult(
                    PlayerSnapshot(PlayerStatus.ERROR, 0, 0, lastSnapshot.rate, "Session has no audio tracks"),
                    stopForeground = false,
                    syncFinalProgress = false
                )
            )
            return
        }

        // The replacement this load completes (if any) has arrived: stop the handover countdown.
        foregroundReleaseHandler.removeCallbacks(foregroundReleaseRunnable)

        this.currentSession = session
        this.accessToken = accessToken
        this.serverUrl = serverUrl
        sessionMetadata = session.metadata
        // A reload of the same cover must retry: a fetch that failed without a token (cold-start
        // recovery) would otherwise be remembered as failed for this url.
        coverCache.clear()
        lastNowPlayingKey = null

        // WI-1496 t800 Task 5: `DefaultDataSource.Factory` wraps the HTTP factory but delegates to
        // `FileDataSource`/`ContentDataSource`/`AssetDataSource` internally for `file://`/
        // `content://`/`asset://` URIs -- required for offline playback, which passes a local
        // downloader-owned file/content URI (see `offlineSource.ts`'s `toLocalUri`) instead of a
        // server-relative or absolute HTTP URL. The HTTP path (streaming, the pre-existing
        // behavior) is unaffected: it's still exactly this same auth'd HTTP factory underneath.
        // The bearer token is NOT baked into the factory: [AuthTokenDataSource] reads the current
        // one from the secure store on every open and refreshes + retries once on a 401, so a
        // token that expires mid-book does not break the next track/segment request.
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(NOTIFICATION_CHANNEL_ID)
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
        val dataSourceFactory = DefaultDataSource.Factory(this, AuthTokenDataSource.Factory(httpDataSourceFactory, requestAuth))
        // Bounded retry (with ExoPlayer's built-in backoff) before surfacing PlaybackException, so
        // a dead connection ends in the error state the UI can offer a retry from.
        val loadErrorPolicy = DefaultLoadErrorHandlingPolicy(LOAD_RETRY_COUNT)

        val sortedTracks = session.audioTracks.sortedBy { it.index }
        val mediaSource: MediaSource = if (sortedTracks.size == 1) {
            ProgressiveMediaSource.Factory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
                .createMediaSource(MediaItem.fromUri(resolveTrackUrl(sortedTracks[0].contentUrl)))
        } else {
            val concatenating = ConcatenatingMediaSource()
            sortedTracks.forEach { track ->
                concatenating.addMediaSource(
                    ProgressiveMediaSource.Factory(dataSourceFactory)
                        .setLoadErrorHandlingPolicy(loadErrorPolicy)
                        .createMediaSource(MediaItem.fromUri(resolveTrackUrl(track.contentUrl)))
                )
            }
            concatenating
        }

        // Audio plays with the screen off, which lets the CPU (and Wi-Fi) doze: without a wake lock a
        // backgrounded stream stutters or stops even though the foreground service is alive.
        // ExoPlayer holds the lock only while actually playing. Network mode adds a Wi-Fi lock, which
        // offline (file/content) playback does not need.
        val allLocal = sortedTracks.all { track -> LOCAL_URI_SCHEMES.any { scheme -> !scheme.startsWith("http") && track.contentUrl.startsWith(scheme) } }
        player.setWakeMode(if (allLocal) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)

        // One window per track, in `sortedTracks` order: the timeline maps whole-book time (what
        // `session.currentTime` and every JS-facing position is) onto those windows.
        val timeline = TrackTimeline.fromSessionSeconds(sortedTracks.map { it.duration })
        trackTimeline = timeline
        sessionChapters = session.chapters

        player.setMediaSource(mediaSource)
        val (startWindow, startOffsetMs) = timeline.locate((session.currentTime * 1000).toLong())
        player.seekTo(startWindow, startOffsetMs)
        player.prepare()

        // After the chapters/timeline above are in place, so the first metadata already names the
        // chapter the session resumes in rather than waiting for the first player event.
        updateNowPlaying()
    }

    /** Whole-book position right now. Falls back to the last snapshot's before [initializePlayer]
     * has run AND while the player holds no media: a recovered session has a real position but an
     * empty player, whose `currentPosition` of 0 would name the first chapter wherever the user
     * actually stopped. Main thread only (reads the player through [currentChapters]). */
    private fun nowPlaying(): NowPlayingInfo {
        val hasMedia = ::player.isInitialized && player.mediaItemCount > 0
        val positionMs = if (hasMedia) globalPositionMs() else lastSnapshot.currentTimeMs
        return NowPlaying.describe(sessionMetadata, currentChapters(), positionMs, lastSnapshot.durationMs)
    }

    /** The absolute cover url for [info], or null when there is none worth fetching: no cover, a
     * server-relative path with no server to prefix, or an http(s) cover with no token to
     * authenticate it with. */
    private fun coverUrlFor(info: NowPlayingInfo): String? {
        val raw = info.coverUrl ?: return null
        val resolved = resolveAgainstServer(raw)
        if (LOCAL_URI_SCHEMES.none { resolved.startsWith(it) }) return null
        if (resolved.startsWith("http") && accessToken.isBlank()) return null
        return resolved
    }

    /** Starts the cover fetch for [url] (a no-op while it is cached, loading or failed) and
     * re-publishes the metadata once it lands so ART arrives; [onBitmap] additionally hands the
     * bitmap to a notification [PlayerNotificationManager.BitmapCallback] waiting on it. */
    private fun requestCover(url: String, onBitmap: ((Bitmap) -> Unit)? = null) {
        coverCache.request(serviceScope, url) {
            coverCache.cached(url)?.let { bitmap -> onBitmap?.invoke(bitmap) }
            updateNowPlaying()
        }
    }

    /** Publishes the title/chapter/cover to the media session (lock screen, Bluetooth, Auto) and
     * refreshes the notification text. Called from every snapshot INCLUDING ticks: crossing a chapter
     * boundary while playing raises no ExoPlayer event, so the ticker is the only thing that
     * notices -- the dedupe key keeps that to one comparison per tick. */
    private fun updateNowPlaying() {
        if (!::mediaSession.isInitialized || currentSession == null) return
        val info = nowPlaying()
        val coverUrl = coverUrlFor(info)
        val artwork = coverUrl?.let { coverCache.cached(it) }
        val key = info to (artwork != null)
        if (key == lastNowPlayingKey) return
        lastNowPlayingKey = key

        mediaSession.setMetadata(mediaMetadataFrom(info, artwork))
        if (::playerNotificationManager.isInitialized) playerNotificationManager.invalidate()
        if (coverUrl != null && artwork == null) requestCover(coverUrl)
    }

    /** What the notification shows, from [nowPlaying]. Called by the notification manager on its own
     * schedule (any player event, or [PlayerNotificationManager.invalidate]), always on the main
     * thread. */
    private inner class NotificationDescriptionAdapter : PlayerNotificationManager.MediaDescriptionAdapter {
        override fun getCurrentContentTitle(player: Player): CharSequence = nowPlaying().contentTitle

        override fun createCurrentContentIntent(player: Player): PendingIntent? = launchActivityPendingIntent()

        override fun getCurrentContentText(player: Player): CharSequence = nowPlaying().contentText

        override fun getCurrentSubText(player: Player): CharSequence? = nowPlaying().subText

        override fun getCurrentLargeIcon(player: Player, callback: PlayerNotificationManager.BitmapCallback): Bitmap? {
            val url = coverUrlFor(nowPlaying()) ?: return null
            coverCache.cached(url)?.let { return it }
            requestCover(url) { bitmap -> callback.onBitmap(bitmap) }
            return null
        }
    }

    /** Opens the app; the media session's activity and the notification's content intent both use
     * this, so tapping either lands in the same place. Null when the package has no launch intent. */
    private fun launchActivityPendingIntent(): PendingIntent? =
        packageManager?.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }

    /** The current session's [TrackTimeline], with any unknown (0) track duration filled from the
     * duration ExoPlayer has learned for that window so far. Main thread only (reads the player). */
    fun currentTimeline(): TrackTimeline {
        val base = trackTimeline
        if (!base.hasUnknownDuration || !::player.isInitialized) return base
        val timeline = player.currentTimeline
        val window = Timeline.Window()
        return base.withFallbacks { index ->
            if (index < timeline.windowCount) {
                val durationMs = timeline.getWindow(index, window).durationMs
                if (durationMs == C.TIME_UNSET) 0L else durationMs
            } else 0L
        }
    }

    /** Chapter navigation for the loaded session: its own chapters, else one per file for a
     * multi-file book, else none. Main thread only (via [currentTimeline]). */
    fun currentChapters(): ChapterNavigator = ChapterNavigator.resolve(sessionChapters, currentTimeline())

    /** Whole-book position right now, for jumps and the task-removed recovery write. */
    private fun globalPositionMs(): Long =
        currentTimeline().toGlobal(player.currentMediaItemIndex, player.currentPosition)

    /** WI-1496 t800 Task 5: `content://`/`file://` are already-complete local-playback URIs
     * (`offlineSource.ts`'s `toLocalUri` output) -- pass through untouched, exactly like the
     * pre-existing `http(s)://` case, rather than mistaking them for a server-relative path and
     * mangling them with `$serverUrl$contentUrl`. */
    private fun resolveTrackUrl(contentUrl: String): String = resolveAgainstServer(contentUrl)

    /** Shared by track and cover urls: complete URIs pass through, a server-relative path gets the
     * server prefixed. */
    private fun resolveAgainstServer(url: String): String =
        if (LOCAL_URI_SCHEMES.any { url.startsWith(it) }) url else "$serverUrl$url"

    /** Sets intent to play, first recovering a player that cannot make progress on its own:
     * `STATE_ENDED` restarts from the beginning, and `STATE_IDLE` with media still set (a prior
     * load/network error leaves the player idle) re-prepares it. Without these, flipping
     * `playWhenReady` alone is a silent no-op in both states. */
    fun play() {
        when (player.playbackState) {
            Player.STATE_ENDED -> player.seekTo(0, 0L)
            Player.STATE_IDLE -> if (currentSession != null && player.mediaItemCount > 0) player.prepare()
            else -> Unit
        }
        // Transient audio-focus loss (another app, e.g. YouTube) SUPPRESSES playback while leaving
        // playWhenReady true: the snapshot reads PAUSED, the Play button shows, yet
        // `playWhenReady = true` is a no-op (no change -> no new focus request), so the tap did
        // nothing. Cycle it so ExoPlayer abandons the stale focus state and re-requests focus.
        if (player.playWhenReady && player.playbackState == Player.STATE_READY && !player.isPlaying) {
            player.playWhenReady = false
        }
        player.playWhenReady = true
    }

    fun pause() {
        player.playWhenReady = false
        player.volume = 1f // a sleep-timer fade must not leave the next play quiet
    }

    /** [positionMs] is WHOLE-BOOK time (as for the JS bridge and the media session); it is mapped
     * onto the right file (window) via [currentTimeline]. */
    fun seekTo(positionMs: Long) {
        val (windowIndex, offsetMs) = currentTimeline().locate(positionMs)
        // A stale timeline (e.g. before any load) must not point past the player's windows.
        player.seekTo(windowIndex.coerceAtMost(maxOf(0, player.mediaItemCount - 1)), offsetMs)
    }

    fun jumpForward() {
        seekTo(globalPositionMs() + JUMP_FORWARD_MS)
    }

    fun jumpBackward() {
        seekTo(globalPositionMs() - JUMP_BACKWARD_MS)
    }

    fun setRate(rate: Float) {
        player.playbackParameters = PlaybackParameters(rate)
    }

    fun setSleepTimer(seconds: Long?, options: SleepTimerOptions = SleepTimerOptions()) {
        stopSleepTimer()
        if (seconds == null) return
        sleepTimerManager.start(seconds, options)
        sleepResetWatcher.start(options)
        sleepCheckHandler.postDelayed(sleepCheckRunnable, 1_000)
    }

    /** "Next track" is the next CHAPTER (same meaning as the in-app buttons, see
     * [ChapterNavigator]); a no-op in the last chapter or when the book has no chapters. The target
     * is whole-book time, mapped onto the right file by [seekTo]. */
    fun skipToNext() {
        if (!::player.isInitialized) return
        val target = currentChapters().nextTargetMs(globalPositionMs()) ?: return
        seekTo(target)
    }

    /** "Previous track": restarts the current chapter once past its first few seconds, else goes to
     * the previous chapter. */
    fun skipToPrevious() {
        if (!::player.isInitialized) return
        val target = currentChapters().previousTargetMs(globalPositionMs()) ?: return
        seekTo(target)
    }

    /** What the notification's previous/next buttons talk to: the real player for everything except
     * track navigation, which is chapter navigation. ExoPlayer would otherwise skip whole audio
     * files (the entire book, for the usual single m4b) and hide the buttons on a single file. */
    private inner class ChapterNavigationPlayer(wrapped: Player) : ForwardingPlayer(wrapped) {
        override fun getAvailableCommands(): Player.Commands {
            val builder = Player.Commands.Builder().addAll(super.getAvailableCommands())
            if (currentChapters().isEmpty) builder.removeAll(*NAVIGATION_COMMANDS) else builder.addAll(*NAVIGATION_COMMANDS)
            return builder.build()
        }

        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
        override fun hasNextMediaItem(): Boolean = currentChapters().nextTargetMs(globalPositionMs()) != null
        override fun hasPreviousMediaItem(): Boolean = !currentChapters().isEmpty
        override fun seekToNext() = skipToNext()
        override fun seekToNextMediaItem() = skipToNext()
        override fun seekToPrevious() = skipToPrevious()
        override fun seekToPreviousMediaItem() = skipToPrevious()
    }

    /** Stops playback and clears the session.
     *
     * [keepForeground] = false (explicit close): also leaves the foreground, removes the notification
     * and stops the service.
     *
     * [keepForeground] = true (the JS `play()` of ANOTHER item, which always tears the old one down
     * first and then `load()`s): the service stays foreground and started. Dropping the foreground
     * here and relying on [PlayerNotificationListener.onNotificationPosted] to re-enter it for the
     * next item is only safe while the app is visible -- audio now keeps playing in the background,
     * and on Android 12+ `startForeground()` from the background throws
     * `ForegroundServiceStartNotAllowedException` unless an exemption applies. A countdown
     * ([foregroundReleaseRunnable]) releases it if the follow-up `load()` never comes. */
    @Suppress("DEPRECATION")
    fun stop(keepForeground: Boolean = false) {
        progressSyncer.flush(globalPositionMs())
        progressSyncer.bind(null)
        syncProgress = false
        endPlayback()
        stateEmitter?.onPlayerState(lastSnapshot)
        stateStore.clear()
        if (keepForeground) {
            foregroundReleaseHandler.removeCallbacks(foregroundReleaseRunnable)
            foregroundReleaseHandler.postDelayed(foregroundReleaseRunnable, FOREGROUND_HANDOVER_TIMEOUT_MS)
        } else {
            foregroundReleaseHandler.removeCallbacks(foregroundReleaseRunnable)
            stopForeground(true)
            stopSelf()
        }
    }

    /** Silences the player and forgets the session; shared by [stop] and [onTaskRemoved]. Leaves the
     * foreground state, the emitter and [stateStore] to the caller, which differ per path. */
    private fun endPlayback() {
        stopTicker()
        stopSleepTimer()
        player.stop()
        trackTimeline = TrackTimeline(emptyList())
        sessionChapters = emptyList()
        currentSession = null
        sessionMetadata = SessionMetadata()
        coverCache.clear()
        lastNowPlayingKey = null
        lastSnapshot = PlayerSnapshot(PlayerStatus.IDLE, 0, 0, lastSnapshot.rate)
    }

    /** The user swiped the app out of recents -- the product rule is that audio keeps playing when
     * merely backgrounded but STOPS when the app is exited. Because this is a foreground service
     * the process is not killed with the task, so without this the audio would play on with no UI.
     *
     * Order matters: the final position is captured BEFORE [endPlayback] resets the snapshot, and
     * written AFTER it (with [PlaybackStateStore.saveDurably]) so nothing the stop triggers can clear
     * or overwrite it. It is saved because the WebView dies with the task, so JS can never sync this
     * position to the server; the next cold start recovers it from here. The recovery state is
     * `shouldResume = false`: a restart shows the position, it does not auto-play. */
    @Suppress("DEPRECATION")
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(tag, "onTaskRemoved: app exited, stopping playback")
        val finalState = PlaybackRecovery.taskRemovedState(
            lastSnapshot = lastSnapshot,
            session = currentSession,
            livePositionMs = if (::player.isInitialized) globalPositionMs() else lastSnapshot.currentTimeMs,
            serverUrl = serverUrl,
            nowMs = System.currentTimeMillis(),
            syncProgress = syncProgress
        )
        foregroundReleaseHandler.removeCallbacks(foregroundReleaseRunnable)
        // The WebView dies with the task, so this is the only chance to tell the server.
        finalState?.let { progressSyncer.flushBlocking(it.positionMs, TASK_REMOVED_SYNC_WAIT_MS) }
        progressSyncer.bind(null)
        if (::player.isInitialized) {
            // Detached so a late listener event cannot run `persistRecoveryState` (whose IDLE branch
            // clears the store) after the final write below.
            if (::playerListener.isInitialized) player.removeListener(playerListener)
            endPlayback()
        }
        finalState?.let { stateStore.saveDurably(it) }
        // `setPlayer(null)` cancels the notification outright; `stopForeground(true)` alone could be
        // undone by the notification manager re-posting it on the next player event.
        if (::playerNotificationManager.isInitialized) playerNotificationManager.setPlayer(null)
        stopForeground(true)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    fun getState(): PlayerSnapshot = lastSnapshot

    /** Called by [PlayerListener] with each reduced snapshot. */
    @Suppress("DEPRECATION")
    fun applyReducerResult(result: ReducerResult, isTick: Boolean = false) {
        lastSnapshot = result.snapshot
        stateEmitter?.onPlayerState(result.snapshot)
        progressSyncer.observe(result.snapshot)
        if (isTick) {
            // Periodic position refresh: the media session extrapolates position from its last
            // state + speed and widgets only show play/pause, so skip both. Keep the recovery
            // position fresh, but throttled -- state-change events persist immediately.
            val now = System.currentTimeMillis()
            if (now - lastTickPersistAt >= TICK_PERSIST_INTERVAL_MS) {
                lastTickPersistAt = now
                persistRecoveryState(result.snapshot)
            }
            updateNowPlaying()
            return
        }
        updateMediaSessionPlaybackState(result.snapshot)
        persistRecoveryState(result.snapshot)
        notifyWidgets(result.snapshot)
        updateNowPlaying()
        if (result.stopForeground) {
            stopForeground(true)
        }
        syncTicker()
    }

    private fun shouldTick(): Boolean =
        ::player.isInitialized && (player.isPlaying || player.playbackState == Player.STATE_BUFFERING)

    /** Starts the ticker while the player is playing/buffering, stops it otherwise. Called after
     * every state-change snapshot, so pause/end/error/idle all cancel it. */
    private fun syncTicker() {
        if (shouldTick()) scheduleTick() else stopTicker()
    }

    private fun scheduleTick() {
        if (tickScheduled) return
        tickScheduled = true
        tickHandler.postDelayed(tickRunnable, POSITION_TICK_MS)
    }

    private fun stopTicker() {
        tickHandler.removeCallbacks(tickRunnable)
        tickScheduled = false
    }

    /** Pushes the latest snapshot to every home-screen widget instance (WI-1496 t900 Task 2) --
     * a no-op when zero widgets are placed ([MediaPlayerWidget.widgetIds] returns an empty
     * array). See [MediaPlayerWidget]'s class doc for the title/author placeholder-text gap. */
    private fun notifyWidgets(snapshot: PlayerSnapshot) {
        val appWidgetManager = AppWidgetManager.getInstance(this)
        MediaPlayerWidget.widgetIds(this).forEach { id ->
            MediaPlayerWidget.updateAppWidget(
                context = this,
                appWidgetManager = appWidgetManager,
                appWidgetId = id,
                isPlaying = snapshot.status == PlayerStatus.PLAYING,
                hasSession = currentSession != null
            )
        }
    }

    /** Persists (playing/buffering/paused), keeps (error) or clears (ended/idle) the recovery snapshot on
     * every reduced player event -- cheaper than trying to catch every possible teardown path
     * individually, and self-correcting if one is missed. Never persists [accessToken]. */
    private fun persistRecoveryState(snapshot: PlayerSnapshot) {
        when (snapshot.status) {
            PlayerStatus.ENDED, PlayerStatus.IDLE -> stateStore.clear()
            // ERROR keeps the last live snapshot: it holds the position to resume from, and the
            // JS side reloads (fresh session + token) from it.
            PlayerStatus.ERROR -> Unit
            // Playing/buffering/paused with a session -> save; anything else (e.g. LOADING, or no
            // session yet) leaves the store as it is. The decision lives in [PlaybackRecovery].
            else -> PlaybackRecovery.liveState(snapshot, currentSession, serverUrl, System.currentTimeMillis(), syncProgress)?.let { stateStore.save(it) }
        }
    }

    private fun updateMediaSessionPlaybackState(snapshot: PlayerSnapshot) {
        val state = when (snapshot.status) {
            PlayerStatus.PLAYING -> PlaybackStateCompat.STATE_PLAYING
            PlayerStatus.PAUSED -> PlaybackStateCompat.STATE_PAUSED
            PlayerStatus.BUFFERING, PlayerStatus.LOADING -> PlaybackStateCompat.STATE_BUFFERING
            PlayerStatus.ENDED -> PlaybackStateCompat.STATE_STOPPED
            PlayerStatus.ERROR -> PlaybackStateCompat.STATE_ERROR
            PlayerStatus.IDLE -> PlaybackStateCompat.STATE_NONE
        }
        var actions = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_SEEK_TO or PlaybackStateCompat.ACTION_FAST_FORWARD or
            PlaybackStateCompat.ACTION_REWIND or PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
        // Lock screen / Android Auto / headset previous+next are chapters, offered only when there are some.
        if (::player.isInitialized && !currentChapters().isEmpty) {
            actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        }
        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setState(state, snapshot.currentTimeMs, snapshot.rate)
                .setActions(actions)
                .build()
        )
    }

    private companion object {
        /** Main-thread wait for the final sync in onTaskRemoved (well under the service ANR limit). */
        const val TASK_REMOVED_SYNC_WAIT_MS = 2_000L

        // Media-browser root extras understood by Android Auto / Automotive (string keys per the
        // Android for Cars media docs; androidx.media 1.7 has no constants for them).
        const val BROWSER_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        const val CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        const val CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        const val CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        const val CONTENT_STYLE_LIST_ITEM = 1

        val NAVIGATION_COMMANDS = intArrayOf(
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        )
    }

    override fun onDestroy() {
        stopTicker()
        sleepCheckHandler.removeCallbacks(sleepCheckRunnable)
        sleepResetWatcher.stop()
        foregroundReleaseHandler.removeCallbacks(foregroundReleaseRunnable)
        serviceScope.cancel()
        syncExecutor.shutdown() // queued syncs still run; nothing new is accepted
        browseExecutor.shutdown()
        if (::player.isInitialized) player.release()
        if (::mediaSession.isInitialized) mediaSession.release()
        super.onDestroy()
    }
}
