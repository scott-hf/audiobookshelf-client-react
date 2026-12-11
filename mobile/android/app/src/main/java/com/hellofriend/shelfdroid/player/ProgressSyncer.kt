package com.hellofriend.shelfdroid.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Where progress goes: one ABS playback session on one server, with the bearer token JS loaded it
 * with (blank: read it from [SyncAuth], e.g. after a process restart). The token is never put in
 * [PlaybackStateStore]; only `sessionId` + `serverUrl` are persisted there. */
data class SyncTarget(val sessionId: String, val serverUrl: String, val accessToken: String)

/** The body of `POST /api/session/:id/sync`, in seconds -- the same fields `AbsClient.syncSession`
 * sends from JS (`currentTime`, `timeListened`) plus `duration`, which the server also accepts. */
data class SyncBody(val currentTime: Double, val timeListened: Double, val duration: Double)

enum class SyncOutcome { ACCEPTED, UNAUTHORIZED, FAILED }

/** Sends one sync; never throws. */
fun interface SyncTransport {
    fun send(target: SyncTarget, body: SyncBody): SyncOutcome
}

/** Token access for [ProgressSyncer], backed by the secure store (`SessionTokenRefresher`).
 * Both calls may block (keystore, network): they only run on the sync executor. */
interface SyncAuth {
    /** The stored access token for [serverUrl], or null (logged out / another server). */
    fun currentToken(serverUrl: String): String?

    /** A fresh access token after [failedAccessToken] got a 401, or null when refreshing failed. */
    fun refreshAfter401(serverUrl: String, failedAccessToken: String): String?
}

/** [SyncTransport] over OkHttp with short timeouts: a sync is best-effort and is retried with the
 * then-accumulated listening time on the next tick, so a slow server must not pile requests up. */
class OkHttpSyncTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
) : SyncTransport {
    override fun send(target: SyncTarget, body: SyncBody): SyncOutcome = try {
        val json = JSONObject()
            .put("currentTime", body.currentTime)
            .put("timeListened", body.timeListened)
            .put("duration", body.duration)
            .toString()
        val request = Request.Builder()
            .url("${target.serverUrl.trimEnd('/')}/api/session/${java.net.URLEncoder.encode(target.sessionId, "UTF-8")}/sync")
            .header("Authorization", "Bearer ${target.accessToken}")
            .post(json.toRequestBody(JSON))
            .build()
        client.newCall(request).execute().use {
            when {
                it.isSuccessful -> SyncOutcome.ACCEPTED
                it.code == 401 -> SyncOutcome.UNAUTHORIZED
                else -> SyncOutcome.FAILED
            }
        }
    } catch (e: Exception) {
        SyncOutcome.FAILED
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Native ABS progress sync for [PlayerNotificationService].
 *
 * Why native: Android freezes a backgrounded WebView, so the JS 15 s sync interval
 * (`nativeProgressSync.ts`) stops while the foreground service keeps playing -- a whole night of
 * listening (and the sleep-timer pause at the end of it) never reached the server. This class is
 * fed every reduced snapshot (state changes AND the 500 ms position ticks, which keep running with
 * the screen off because ExoPlayer holds a wake lock while playing) and:
 *  - while PLAYING, syncs every [intervalMs];
 *  - on PAUSED (user, headset, sleep timer), ENDED and ERROR, syncs at once;
 *  - [flush]/[flushBlocking] for stop / task removal.
 *
 * `timeListened` is wall-clock time spent playing, capped by how far the position actually moved
 * (so a forward seek is not "listening" and a backward seek adds nothing). It accumulates in
 * [pendingListenedMs] and is only subtracted once the server accepted it: a failed sync (offline,
 * server down, 401) is silent and its time rides along with the next one.
 *
 * Token expiry (ABS servers with short-lived JWT access tokens): a 401 makes the syncer ask [auth]
 * for a refresh (the single-owner `SessionTokenRefresher`, which also writes the new tokens to the
 * secure store JS reads) and retry that sync ONCE. If the refresh fails, the syncer logs once and
 * stops calling the server for this target until the stored token changes (JS refreshed or the
 * user logged in again) or it is rebound -- no 401 every 15 s all night. The position is not lost:
 * [PlaybackStateStore] keeps it, and the JS cold start pushes max(server, recovered).
 *
 * Threading: [bind]/[observe]/[flush] are called on the main thread; HTTP runs on [executor].
 * [clock] must be monotonic (elapsedRealtime in production). Unbound (no target) = inert.
 */
class ProgressSyncer(
    private val transport: SyncTransport,
    private val executor: Executor,
    private val clock: () -> Long,
    private val intervalMs: Long = SYNC_INTERVAL_MS,
    private val auth: SyncAuth? = null,
    private val log: (String) -> Unit = {}
) {
    @Volatile
    var target: SyncTarget? = null
        private set

    private val pendingListenedMs = AtomicLong(0)
    private val inFlight = AtomicBoolean(false)

    /** Per-bind auth state, only touched on the executor thread (a fresh one per [bind], so a sync
     * still queued for the previous target cannot leak its token into the new one). [token]: the
     * access token in use (a refresh replaces it). [deadToken]: set after a failed refresh. */
    private class AuthState(@Volatile var token: String) {
        @Volatile var deadToken: String? = null
    }

    @Volatile
    private var authState = AuthState("")

    // Main-thread bookkeeping.
    private var lastStatus: PlayerStatus? = null
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    private var lastObservedAt = 0L
    private var lastSyncAt = 0L
    private var lastSentPositionMs = -1L

    /** Starts syncing [newTarget] (null: stop). Called on every load; resets all counters, so
     * nothing listened in a previous session is attributed to the new one.
     *
     * [knownPositionMs]: a position the server is assumed to already have (a session recovered
     * after a process restart). It is not re-sent on its own -- another device may have moved the
     * server past it since; only real listening from here on is synced. */
    fun bind(newTarget: SyncTarget?, knownPositionMs: Long? = null) {
        target = newTarget
        authState = AuthState(newTarget?.accessToken ?: "")
        pendingListenedMs.set(0)
        lastStatus = null
        lastPositionMs = knownPositionMs ?: 0
        lastDurationMs = 0
        lastObservedAt = clock()
        lastSyncAt = clock()
        lastSentPositionMs = knownPositionMs ?: -1
    }

    fun observe(snapshot: PlayerSnapshot) {
        if (target == null) return
        val now = clock()
        if (lastStatus == PlayerStatus.PLAYING) {
            val advancedMs = snapshot.currentTimeMs - lastPositionMs
            val elapsedMs = now - lastObservedAt
            if (advancedMs > 0 && elapsedMs > 0) pendingListenedMs.addAndGet(minOf(advancedMs, elapsedMs))
        }
        val previous = lastStatus
        lastStatus = snapshot.status
        lastObservedAt = now
        // ERROR snapshots carry the last live position (PlayerStateReducer); IDLE carries 0.
        if (snapshot.status != PlayerStatus.IDLE) {
            lastPositionMs = snapshot.currentTimeMs
            if (snapshot.durationMs > 0) lastDurationMs = snapshot.durationMs
        }

        when (snapshot.status) {
            PlayerStatus.PLAYING -> if (now - lastSyncAt >= intervalMs) send(force = false)
            PlayerStatus.PAUSED, PlayerStatus.ENDED, PlayerStatus.ERROR ->
                if (previous != snapshot.status) send(force = true)
            else -> Unit
        }
    }

    /** Syncs whatever is pending now, asynchronously (e.g. before `stop()` forgets the session). */
    fun flush(positionMs: Long = lastPositionMs) {
        lastPositionMs = positionMs
        send(force = true)
    }

    /** [flush], but waits up to [timeoutMs] for the request: for `onTaskRemoved`, after which the
     * process may be killed. Returns whether a sync was sent and accepted in time. */
    fun flushBlocking(positionMs: Long, timeoutMs: Long): Boolean {
        lastPositionMs = positionMs
        val latch = CountDownLatch(1)
        var accepted = false
        if (!send(force = true) { ok -> accepted = ok; latch.countDown() }) return false
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS) && accepted
        } catch (e: InterruptedException) {
            false
        }
    }

    /** Returns false when there was nothing to send (or no target / a periodic send still in flight). */
    private fun send(force: Boolean, onDone: ((Boolean) -> Unit)? = null): Boolean {
        val bound = target ?: return false
        val state = authState
        val listenedMs = pendingListenedMs.get()
        val positionMs = lastPositionMs
        if (listenedMs <= 0 && positionMs == lastSentPositionMs) return false
        // A periodic sync waits for the previous one; a forced (state-change/teardown) one does not.
        if (!force && !inFlight.compareAndSet(false, true)) return false
        lastSyncAt = clock()
        val body = SyncBody(positionMs / 1000.0, listenedMs / 1000.0, lastDurationMs / 1000.0)
        try {
            executor.execute {
                val ok = deliver(bound, state, body)
                if (ok) {
                    pendingListenedMs.addAndGet(-listenedMs)
                }
                if (!force) inFlight.set(false)
                onDone?.invoke(ok)
            }
        } catch (e: Exception) {
            // Executor shut down (service destroyed): nothing more can be sent.
            if (!force) inFlight.set(false)
            return false
        }
        // Optimistic: the same position is not re-sent on its own; a failure still leaves
        // pendingListenedMs > 0, so the next tick retries with the current position.
        lastSentPositionMs = positionMs
        return true
    }

    /** One sync on the executor thread: 401 -> one refresh -> one retry. True when accepted. */
    private fun deliver(bound: SyncTarget, state: AuthState, body: SyncBody): Boolean {
        var current = state.token
        val gaveUpOn = state.deadToken
        if (gaveUpOn != null || current.isBlank()) {
            // Gave up after a failed refresh, or no token yet (restored after a restart): only a
            // token that differs from the dead one is worth a request.
            val stored = auth?.currentToken(bound.serverUrl)
            if (stored.isNullOrBlank() || stored == gaveUpOn) return false
            current = stored
            state.token = stored
            state.deadToken = null
        }
        var outcome = transport.send(bound.copy(accessToken = current), body)
        if (outcome == SyncOutcome.UNAUTHORIZED) {
            val fresh = auth?.refreshAfter401(bound.serverUrl, current)
            if (fresh != null) {
                state.token = fresh
                current = fresh
                outcome = transport.send(bound.copy(accessToken = fresh), body)
            }
            if (outcome == SyncOutcome.UNAUTHORIZED) {
                state.deadToken = current
                log("progress sync for session ${bound.sessionId}: 401 and token refresh failed; pausing native sync until the token changes")
            }
        }
        return outcome == SyncOutcome.ACCEPTED
    }

    companion object {
        /** Matches the JS `SYNC_INTERVAL_MS` in nativeProgressSync.ts / htmlAudioPlayer.ts. */
        const val SYNC_INTERVAL_MS = 15_000L
    }
}
