package com.hellofriend.shelfdroid.plugins

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.hellofriend.shelfdroid.player.CastAvailabilityListener
import com.hellofriend.shelfdroid.player.CastManager
import com.hellofriend.shelfdroid.player.CastMediaDescriptor
import com.hellofriend.shelfdroid.player.CastTimeline
import com.hellofriend.shelfdroid.player.CastTrack
import org.json.JSONArray

/**
 * The native side of `mobile/src/native/castPlugin.ts` (`registerPlugin('Cast')`), WI-3940 t2500
 * (FND-00467). Before this class the JS bridge had no implementation, so every Cast call
 * rejected with "not implemented" on a device.
 *
 * - `isAvailable()` -> `{available}`: the Cast framework exists and a receiver is on the network.
 * - `load(options)`: loads the book onto the receiver as a Cast queue (one item per audio file,
 *   `options.tracks`, or the legacy single `contentUrl`) starting at whole-book `startTime`. With
 *   no Cast session yet it first opens the system device picker and resolves once the session is
 *   up; it rejects if the picker is dismissed, the session fails to start, or nothing connects
 *   within [PENDING_LOAD_TIMEOUT_MS].
 * - `stop()`: ends the Cast session; the `disconnected` event follows.
 * - `disconnected` event `{currentTime}`: the session ended after a load; `currentTime` is the
 *   last whole-book position (seconds) the receiver reported, which `castHandoff.ts` resumes
 *   native playback at.
 *
 * Every Cast SDK call runs on the main thread ([onMain]); Capacitor invokes `@PluginMethod`s on
 * its own plugin thread.
 */
@CapacitorPlugin(name = "Cast")
class CastPlugin : Plugin() {
    private val main = Handler(Looper.getMainLooper())

    // All fields below are only touched on the main thread.
    private var manager: CastManager? = null
    private var managerInitialized = false
    private var pendingCall: PluginCall? = null
    private var pendingDescriptor: CastMediaDescriptor? = null
    private var casting = false
    private var playingIntent = true
    private var castRate = 1f
    private val progressPacer = CastProgressPacer()

    /** `castProgress` (FND-04015): the receiver's whole-book position, so JS can sync it to the server. */
    private fun emitProgress() {
        val ms = manager?.lastGlobalPositionMs() ?: return
        notifyListeners(
            "castProgress",
            JSObject().put("currentTime", ms / 1000.0).put("playing", playingIntent).put("rate", castRate.toDouble())
        )
    }

    private val sampleTick = object : Runnable {
        override fun run() {
            if (!casting) return
            manager?.samplePosition()
            if (progressPacer.shouldEmit(android.os.SystemClock.elapsedRealtime())) emitProgress()
            main.postDelayed(this, POSITION_SAMPLE_MS)
        }
    }

    private val pendingTimeout = Runnable { rejectPending("No Cast device connected") }

    private val availability = object : CastAvailabilityListener {
        override fun onCastSessionAvailable() {
            val descriptor = pendingDescriptor ?: return
            val call = pendingCall
            clearPending()
            try {
                startCasting(descriptor)
                call?.resolve()
            } catch (e: Exception) {
                call?.reject(e.message ?: "Cast load failed", e)
            }
        }

        override fun onCastSessionUnavailable() {
            rejectPending("Cast session ended")
            if (!casting) return
            val m = manager
            val lastSeconds = (m?.lastGlobalPositionMs() ?: 0L) / 1000.0
            if (progressPacer.shouldEmit(android.os.SystemClock.elapsedRealtime(), force = true)) {
                playingIntent = false
                emitProgress()
            }
            casting = false
            main.removeCallbacks(sampleTick)
            m?.clearLoaded()
            notifyListeners("disconnected", JSObject().put("currentTime", lastSeconds))
        }

        override fun onCastSessionStartFailed() {
            rejectPending("Could not connect to the Cast device")
        }
    }

    @PluginMethod
    fun isAvailable(call: PluginCall) {
        onMain {
            call.resolve(JSObject().put("available", manager()?.isReceiverAvailable() ?: false))
        }
    }

    @PluginMethod
    fun load(call: PluginCall) {
        val descriptor = try {
            parseDescriptor(call)
        } catch (e: Exception) {
            return call.reject(e.message ?: "Invalid Cast load options", e)
        }
        onMain {
            val m = manager() ?: return@onMain call.reject("Cast is not available on this device")
            if (m.isSessionConnected()) {
                try {
                    startCasting(descriptor)
                    call.resolve()
                } catch (e: Exception) {
                    call.reject(e.message ?: "Cast load failed", e)
                }
                return@onMain
            }
            // A newer load replaces an unanswered one.
            rejectPending("Superseded by a newer Cast load")
            pendingCall = call
            pendingDescriptor = descriptor
            main.postDelayed(pendingTimeout, PENDING_LOAD_TIMEOUT_MS)
            val host = activity
            val shown = host != null && m.showRouteChooser(host) { rejectPending("Cast device selection cancelled") }
            if (!shown) rejectPending("Cast device picker unavailable")
        }
    }

    /** Receiver transport while casting (FND-04015). Rejects when no cast session is loaded. */
    private fun transport(call: PluginCall, force: Boolean, action: CastManager.() -> Unit) {
        onMain {
            val m = manager
            if (!casting || m == null) return@onMain call.reject("Not casting")
            m.action()
            m.samplePosition()
            if (force) {
                progressPacer.shouldEmit(android.os.SystemClock.elapsedRealtime(), force = true)
                emitProgress()
            }
            call.resolve()
        }
    }

    @PluginMethod
    fun play(call: PluginCall) = transport(call, false) { play(); playingIntent = true }

    /** Pause also emits a progress event at once, so a pause never loses the last listened stretch. */
    @PluginMethod
    fun pause(call: PluginCall) = transport(call, true) { pause(); playingIntent = false }

    @PluginMethod
    fun seek(call: PluginCall) {
        val ms = secondsToMs(call.getDouble("seconds") ?: return call.reject("Missing 'seconds'"))
        transport(call, false) { seekTo(ms) }
    }

    @PluginMethod
    fun setRate(call: PluginCall) {
        val rate = call.getFloat("rate") ?: return call.reject("Missing 'rate'")
        transport(call, false) { setRate(rate); castRate = rate }
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        onMain {
            rejectPending("Cast stopped")
            manager()?.endSession()
            call.resolve()
        }
    }

    private fun startCasting(descriptor: CastMediaDescriptor) {
        val m = manager() ?: throw IllegalStateException("Cast is not available on this device")
        m.loadMedia(descriptor)
        casting = true
        playingIntent = true
        castRate = descriptor.rate
        progressPacer.start(android.os.SystemClock.elapsedRealtime())
        main.removeCallbacks(sampleTick)
        main.postDelayed(sampleTick, POSITION_SAMPLE_MS)
    }

    private fun rejectPending(message: String) {
        val call = pendingCall ?: return
        clearPending()
        call.reject(message)
    }

    private fun clearPending() {
        pendingCall = null
        pendingDescriptor = null
        main.removeCallbacks(pendingTimeout)
    }

    /** Lazily built on the main thread; null when the Cast framework is unavailable. */
    private fun manager(): CastManager? {
        if (!managerInitialized) {
            managerInitialized = true
            manager = try {
                CastManager(context, availability).also { it.start() }
            } catch (e: Exception) {
                Log.w(TAG, "Cast unavailable: ${e.message}")
                null
            }
        }
        return manager
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    /** `CastLoadOptions` -> [CastMediaDescriptor]. Times arrive in seconds (JS convention) and are
     * converted to ms; every url gets the access token as `?token=` (the receiver cannot send
     * headers). */
    private fun parseDescriptor(call: PluginCall): CastMediaDescriptor {
        val token = call.getString("accessToken") ?: ""
        val defaultType = call.getString("contentType")?.takeIf { it.isNotBlank() } ?: DEFAULT_CONTENT_TYPE
        val tracks = parseTracks(call.getArray("tracks"), token, defaultType)
        val contentUrl = call.getString("contentUrl")?.takeIf { it.isNotBlank() }
            ?: tracks.firstOrNull()?.contentUrl
            ?: throw IllegalArgumentException("Missing 'contentUrl' or 'tracks'")
        return CastMediaDescriptor(
            contentUrl = CastTimeline.withAccessToken(contentUrl, token),
            contentType = defaultType,
            title = call.getString("title") ?: "",
            startPositionMs = secondsToMs(call.getDouble("startTime") ?: 0.0),
            tracks = tracks,
            rate = call.getFloat("rate", 1f) ?: 1f
        )
    }

    private fun parseTracks(array: JSONArray?, token: String, defaultType: String): List<CastTrack> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { i ->
            val t = array.getJSONObject(i)
            val url = t.optString("contentUrl", "")
            if (url.isBlank()) throw IllegalArgumentException("Cast track $i has no contentUrl")
            CastTrack(
                contentUrl = CastTimeline.withAccessToken(url, token),
                durationMs = secondsToMs(t.optDouble("duration", 0.0)),
                offsetMs = secondsToMs(t.optDouble("offset", 0.0)),
                contentType = t.optString("contentType", "").takeIf { it.isNotBlank() } ?: defaultType
            )
        }
    }

    private fun secondsToMs(seconds: Double): Long =
        if (seconds.isFinite() && seconds > 0) Math.round(seconds * 1000) else 0L

    override fun handleOnDestroy() {
        main.removeCallbacks(sampleTick)
        main.removeCallbacks(pendingTimeout)
        pendingCall = null
        pendingDescriptor = null
        casting = false
        manager?.release()
        manager = null
        managerInitialized = false
        super.handleOnDestroy()
    }

    private companion object {
        const val TAG = "CastPlugin"
        const val DEFAULT_CONTENT_TYPE = "audio/mpeg"
        const val POSITION_SAMPLE_MS = 1000L
        const val PENDING_LOAD_TIMEOUT_MS = 60_000L
    }
}
