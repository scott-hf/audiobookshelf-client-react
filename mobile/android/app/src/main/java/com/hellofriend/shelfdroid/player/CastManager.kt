package com.hellofriend.shelfdroid.player

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.media.MediaRouter
import com.google.android.exoplayer2.ext.cast.SessionAvailabilityListener
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.SessionManagerListener

interface CastAvailabilityListener {
    fun onCastSessionAvailable()
    fun onCastSessionUnavailable()
    /** A route was picked but the Cast session could not start (receiver app failed to launch,
     * network error). WI-3940 t2500: lets a pending `load` reject instead of hanging. */
    fun onCastSessionStartFailed() {}
}

/**
 * Chromecast session-lifecycle coordinator (WI-1496 t900 Task 3), adapted from the donor app's
 * `player/CastManager.kt` down to the session-availability plumbing this repo's simpler "one
 * active playback backend at a time" model needs. WI-3940 t2500 adds [showRouteChooser]: the
 * app has no Cast button of its own, so the native `Cast.load` bridge call (`CastPlugin.kt`)
 * opens the androidx `MediaRouteChooserDialog` itself when no Cast session is connected yet
 * (`BridgeActivity` is an `AppCompatActivity` on an AppCompat theme, which that dialog needs).
 *
 * Deliberately does NOT reimplement ExoPlayer2's `CastPlayer`/`Timeline`/`TrackSelection` SPI
 * (the donor's `player/CastPlayer.kt` (1019 lines) / `CastTimeline.kt` / `CastTimelineTracker.kt`
 * / `CastTrackSelection.kt`) -- this class imports the OFFICIAL
 * `com.google.android.exoplayer:extension-cast` artifact's real `SessionAvailabilityListener`
 * directly. [CastPlaybackController] (`CastPlayer.kt`) holds this app's own thin adapter around
 * the artifact's `CastPlayer`, not a reimplementation of it; `CastTimeline.kt` holds the load
 * descriptor and the whole-book <-> queue-item time mapping, not a `Timeline` SPI implementation.
 *
 * Never opens a second ABS session: [loadMedia]'s [CastMediaDescriptor] is built by the caller
 * from the SAME stream tracks / access token the native player already loaded -- the JS
 * `castHandoff.ts` controller is the actual position/rate handoff logic; this class only tracks
 * Cast session availability and proxies play/pause/seek/load to the Cast receiver.
 *
 * Main thread only: `CastContext.getSharedInstance` and the SDK `CastPlayer` both require it.
 */
class CastManager(private val context: Context, private val listener: CastAvailabilityListener) {
    private val tag = "CastManager"

    private val controller: CastPlaybackController? by lazy {
        castContext()?.let { CastPlaybackController(it) }
    }

    private val sessionAvailabilityListener = object : SessionAvailabilityListener {
        override fun onCastSessionAvailable() {
            Log.d(tag, "onCastSessionAvailable")
            listener.onCastSessionAvailable()
        }

        override fun onCastSessionUnavailable() {
            Log.d(tag, "onCastSessionUnavailable")
            listener.onCastSessionUnavailable()
        }
    }

    /** Only the start-failure signal is used; availability itself comes from the SDK
     * `CastPlayer`'s [SessionAvailabilityListener] above. */
    private val sessionManagerListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            Log.w(tag, "onSessionStartFailed: $error")
            listener.onCastSessionStartFailed()
        }

        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStarted(session: CastSession, sessionId: String) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionEnded(session: CastSession, error: Int) {}
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    fun start() {
        controller?.setSessionAvailabilityListener(sessionAvailabilityListener)
        castContext()?.sessionManager?.addSessionManagerListener(sessionManagerListener, CastSession::class.java)
    }

    fun stop() {
        controller?.setSessionAvailabilityListener(null)
        castContext()?.sessionManager?.removeSessionManagerListener(sessionManagerListener, CastSession::class.java)
    }

    /** False when the Cast framework is missing (no Play services) or no receiver is on the
     * network. (Before WI-3940 t2500 a missing framework read as "available".) */
    fun isReceiverAvailable(): Boolean = castContext()?.let { it.castState != CastState.NO_DEVICES_AVAILABLE } ?: false

    fun isSessionConnected(): Boolean = controller?.isCastSessionAvailable() ?: false

    /**
     * Opens the system "Cast to" device picker. [onDismissedWithoutRoute] runs when the dialog
     * closes with no Cast route selected (the user backed out). Returns false when the Cast
     * framework is unavailable, in which case no dialog is shown.
     */
    fun showRouteChooser(activity: Activity, onDismissedWithoutRoute: () -> Unit): Boolean {
        val cast = castContext() ?: return false
        val selector = cast.mergedSelector ?: return false
        val dialog = MediaRouteChooserDialog(activity)
        dialog.routeSelector = selector
        dialog.setOnDismissListener {
            val selected = MediaRouter.getInstance(context).selectedRoute
            if (selected.isDefault || !selected.matchesSelector(selector)) onDismissedWithoutRoute()
        }
        dialog.show()
        return true
    }

    /** Ends the current Cast session (stopping the receiver app, per CastOptionsProvider). */
    fun endSession() {
        castContext()?.sessionManager?.endCurrentSession(true)
    }

    fun loadMedia(descriptor: CastMediaDescriptor) {
        controller?.loadMedia(descriptor)
    }

    fun play() = controller?.play() ?: Unit
    fun pause() = controller?.pause() ?: Unit
    fun seekTo(globalMs: Long) = controller?.seekTo(globalMs) ?: Unit
    fun setRate(rate: Float) = controller?.setRate(rate) ?: Unit

    /** Records the receiver's current position (called on a main-thread tick while casting). */
    fun samplePosition() = controller?.sample() ?: Unit

    fun lastGlobalPositionMs(): Long? = controller?.lastGlobalPositionMs()
    fun hasLoadedMedia(): Boolean = controller?.hasLoadedMedia() ?: false
    fun clearLoaded() = controller?.clearLoaded() ?: Unit

    fun release() {
        stop()
        controller?.release()
    }

    private fun castContext(): CastContext? = try {
        CastContext.getSharedInstance(context)
    } catch (e: Exception) {
        // No Google Play services / Cast framework available on this device -- not fatal, Cast
        // is simply unavailable. Explicit here (unlike the donor, which assumes CastContext
        // always resolves) because this app doesn't otherwise require Play services.
        Log.w(tag, "CastContext unavailable: ${e.message}")
        null
    }
}
