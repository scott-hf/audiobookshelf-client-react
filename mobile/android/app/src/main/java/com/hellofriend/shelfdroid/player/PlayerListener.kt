package com.hellofriend.shelfdroid.player

import android.util.Log
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player

/** Translates ExoPlayer's [Player.Listener] callbacks into [PlayerEvent]s for [PlayerStateReducer]
 * and forwards each resulting [ReducerResult] to the owning [PlayerNotificationService]. Adapted
 * from the donor app's `PlayerListener.kt`, stripped of widget/cast/DB/sleep-timer/seek-back
 * concerns (out of scope for this milestone -- widget and cast are permanently out of scope per
 * the plan; sleep timer and seek-back land in Task 3). */
class PlayerListener(private val service: PlayerNotificationService) : Player.Listener {
    private val tag = "PlayerListener"
    private val reducer = PlayerStateReducer()

    override fun onPlayerError(error: PlaybackException) {
        val message = error.message ?: "Unknown playback error"
        Log.e(tag, "onPlayerError $message")
        service.applyReducerResult(reducer.reduce(PlayerEvent.Error(message)))
    }

    override fun onEvents(player: Player, events: Player.Events) {
        // PLAY_WHEN_READY_CHANGED: a tap on Play/Pause while buffering changes only playWhenReady
        // (no playback-state or isPlaying change), so without it JS never learns the new intent.
        // POSITION_DISCONTINUITY: seeks and track transitions move the position without any state
        // change, and the position ticker alone would leave a paused player's UI stale.
        val relevant = events.containsAny(
            Player.EVENT_PLAYBACK_STATE_CHANGED,
            Player.EVENT_IS_PLAYING_CHANGED,
            Player.EVENT_PLAY_WHEN_READY_CHANGED,
            Player.EVENT_POSITION_DISCONTINUITY,
            // Audio-focus suppression starting/ending changes no state or isPlaying value the
            // others see once playWhenReady stays true, so the UI would miss it.
            Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED
        )
        if (!relevant) return
        emitSnapshot(player)
    }

    /** Reduces the player's current state into a snapshot and forwards it to the service.
     * [isTick] marks a periodic position refresh (see [PlayerNotificationService]'s ticker), which
     * skips the heavier media-session/widget/persistence work an actual state change needs. */
    fun emitSnapshot(player: Player, isTick: Boolean = false) {
        // ExoPlayer's position/duration are for the CURRENT FILE (window) only; the snapshot
        // carries whole-book time (what the server and JS use), via the service's track timeline.
        val windowDurationMs = if (player.duration == C.TIME_UNSET) 0L else player.duration
        val timeline = service.currentTimeline()
        val positionMs: Long
        val durationMs: Long
        if (timeline.trackCount > 1) {
            positionMs = timeline.toGlobal(player.currentMediaItemIndex, player.currentPosition)
            val totalMs = timeline.totalDurationMs
            durationMs = when {
                totalMs <= 0 -> windowDurationMs // nothing known about the tracks: as before
                timeline.hasUnknownDuration -> maxOf(totalMs, positionMs) // total is a lower bound
                else -> totalMs
            }
        } else {
            positionMs = player.currentPosition
            durationMs = windowDurationMs
        }
        val rate = player.playbackParameters.speed
        val playWhenReady = player.playWhenReady

        val event = when {
            player.playbackState == Player.STATE_ENDED -> PlayerEvent.Ended(positionMs)
            player.playbackState == Player.STATE_BUFFERING -> PlayerEvent.Buffering(positionMs, durationMs, rate, playWhenReady)
            player.isPlaying -> PlayerEvent.Playing(positionMs, durationMs, rate, playWhenReady)
            player.playbackState == Player.STATE_READY -> PlayerEvent.Paused(positionMs, durationMs, rate, playWhenReady)
            else -> return // STATE_IDLE with nothing loaded yet -- no snapshot to emit
        }

        service.applyReducerResult(reducer.reduce(event), isTick)
    }
}
