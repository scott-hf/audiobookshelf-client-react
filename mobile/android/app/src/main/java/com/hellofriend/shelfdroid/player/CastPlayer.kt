package com.hellofriend.shelfdroid.player

import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.MediaMetadata
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.ext.cast.CastPlayer
import com.google.android.exoplayer2.ext.cast.SessionAvailabilityListener
import com.google.android.gms.cast.framework.CastContext

/**
 * Thin app-level adapter around the OFFICIAL `com.google.android.exoplayer:extension-cast`
 * artifact's `com.google.android.exoplayer2.ext.cast.CastPlayer` (WI-1496 t900 Task 3) --
 * exposes only the play/pause/seek/load surface [CastManager] needs, matching
 * `PlayerNotificationService`'s own command vocabulary (t700) instead of the SDK's full
 * ExoPlayer `Player` interface. Deliberately NOT a reimplementation of the SDK's
 * `CastPlayer`/`Timeline`/track-selection internals -- see [CastManager]'s class doc for why the
 * donor app's local fork of those was not ported line for line.
 *
 * WI-3940 t2500 (FND-00467): a multi-file book loads as a multi-item Cast queue (one item per
 * file, in play order); [CastTimeline] maps whole-book time to (item, offset) for the start
 * position and seeks, and back for position reports. Must be used on the main thread (the SDK's
 * `CastPlayer` requirement).
 */
class CastPlaybackController(castContext: CastContext) {
    private val player = CastPlayer(castContext)
    private var timeline: CastTimeline = CastTimeline(emptyList())
    private var tracker: CastPositionTracker? = null

    init {
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                sample()
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                tracker?.record(newPosition.mediaItemIndex, newPosition.positionMs)
            }
        })
    }

    fun setSessionAvailabilityListener(listener: SessionAvailabilityListener?) {
        player.setSessionAvailabilityListener(listener)
    }

    fun isCastSessionAvailable(): Boolean = player.isCastSessionAvailable

    /** Loads [descriptor]'s queue and starts playback at its whole-book `startPositionMs` -- the
     * JS `castHandoff.ts` controller resolves that position from the native player's last
     * snapshot; this method never queries native playback state itself. */
    fun loadMedia(descriptor: CastMediaDescriptor) {
        val plan = CastTimeline.plan(descriptor)
        timeline = CastTimeline(plan.tracks)
        tracker = CastPositionTracker(timeline, descriptor.startPositionMs)
        val items = plan.tracks.mapIndexed { i, track ->
            MediaItem.Builder()
                .setUri(track.contentUrl)
                .setMimeType(track.contentType)
                .setMediaId("${descriptor.title}#$i")
                .setMediaMetadata(MediaMetadata.Builder().setTitle(descriptor.title).setTrackNumber(i + 1).build())
                .build()
        }
        player.setMediaItems(items, plan.start.index, plan.start.offsetMs)
        if (descriptor.rate > 0f && descriptor.rate != 1f) player.setPlaybackParameters(PlaybackParameters(descriptor.rate))
        player.prepare()
        player.playWhenReady = true
    }

    fun play() {
        player.playWhenReady = true
    }

    fun pause() {
        player.playWhenReady = false
    }

    /** Seeks to whole-book [globalMs] (mapped to its queue item). */
    fun seekTo(globalMs: Long) {
        val target = timeline.locate(globalMs)
        player.seekTo(target.index, target.offsetMs)
        tracker?.record(target.index, target.offsetMs)
    }

    fun setRate(rate: Float) {
        if (rate > 0f) player.setPlaybackParameters(PlaybackParameters(rate))
    }

    /** Records the receiver's current (item, position) while a remote client is attached. */
    fun sample() {
        if (!player.isCastSessionAvailable) return
        tracker?.record(player.currentMediaItemIndex, player.currentPosition)
    }

    /** Last whole-book position the receiver reported, in ms, or null if nothing was loaded. */
    fun lastGlobalPositionMs(): Long? = tracker?.lastGlobalMs

    /** Forgets the loaded queue (after a disconnect was reported). */
    fun clearLoaded() {
        tracker = null
        timeline = CastTimeline(emptyList())
    }

    fun hasLoadedMedia(): Boolean = tracker != null

    fun release() {
        player.setSessionAvailabilityListener(null)
        player.release()
    }
}
