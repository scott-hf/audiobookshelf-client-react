package com.hellofriend.shelfdroid.player

import android.graphics.Bitmap
import android.support.v4.media.MediaMetadataCompat

/** Maps [info] onto the media session's metadata: what the lock screen, Bluetooth/Auto displays
 * and the system media controls read. The artist falls back to the book title so the lock screen
 * is never left with an empty second line; ART/ALBUM_ART/DISPLAY_ICON are set only once [artwork]
 * has actually loaded, since different surfaces read different keys. */
fun mediaMetadataFrom(info: NowPlayingInfo, artwork: Bitmap?): MediaMetadataCompat {
    val builder = MediaMetadataCompat.Builder()
        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, info.contentTitle)
        .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, info.contentTitle)
        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, info.author.ifBlank { info.bookTitle })
        .putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST, info.author)
        .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, info.bookTitle)
        .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_DESCRIPTION, info.bookTitle)
        .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, info.contentText)
    if (info.durationMs > 0) builder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, info.durationMs)
    if (info.chapterCount > 0) {
        builder.putLong(MediaMetadataCompat.METADATA_KEY_NUM_TRACKS, info.chapterCount.toLong())
        builder.putLong(MediaMetadataCompat.METADATA_KEY_TRACK_NUMBER, (info.chapterIndex + 1).toLong())
    }
    if (artwork != null) {
        builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, artwork)
        builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
        builder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, artwork)
    }
    return builder.build()
}
