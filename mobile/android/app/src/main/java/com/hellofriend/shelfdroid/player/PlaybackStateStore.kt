package com.hellofriend.shelfdroid.player

import android.content.Context
import com.hellofriend.shelfdroid.data.AudioTrack
import com.hellofriend.shelfdroid.data.PlaybackSession
import com.hellofriend.shelfdroid.data.SessionMetadata
import org.json.JSONArray
import org.json.JSONObject

private const val PREFS_NAME = "shelfdroid_playback_state"
private const val KEY_STATE = "state"

/**
 * Minimal recovery snapshot persisted across process death / service recreation so a cold start
 * can offer to resume the last session (WI-1496 t700 Task 4). Deliberately excludes the access
 * token -- [PlayerProvider]'s restore path re-reads the current token from `SecureSessionPlugin`
 * instead of ever duplicating it here. `serverUrlFingerprint` (the raw server URL string) is not
 * in the plan doc's illustrative `StoredPlaybackState` snippet but IS called out in its prose
 * ("server URL fingerprint") -- added because restoring position/rate against the wrong
 * configured server would be silently wrong.
 */
data class StoredPlaybackState(
    val sessionId: String,
    val libraryItemId: String,
    val sessionJson: String,
    val positionMs: Long,
    val rate: Float,
    val shouldResume: Boolean,
    val serverUrlFingerprint: String,
    val updatedAt: Long,
    /** JS handed progress sync for this server session to native (`load({ syncProgress })`): a
     * restarted service re-binds [ProgressSyncer] to `sessionId` on `serverUrlFingerprint`, with
     * the token read from the secure store (never from here). False for older entries. */
    val syncProgress: Boolean = false
)

/** Storage seam so [PlaybackStateStore]'s JSON encode/decode is unit-testable on the JVM without
 * a real SharedPreferences instance (mirrors SecureSessionPlugin's `SecureStore`/
 * `EncryptedSecureStore` pattern). Unlike that plugin's store, nothing sensitive is ever written
 * here, so plain (unencrypted) SharedPreferences is fine. */
interface PlaybackStorage {
    fun read(): String?
    fun write(value: String)

    /** Like [write] but guaranteed to be on disk when it returns. For the one write that must
     * survive the process being killed immediately afterwards (see
     * [PlaybackStateStore.saveDurably]). Defaults to [write] for in-memory test doubles. */
    fun writeDurably(value: String) = write(value)

    fun clear()
}

class SharedPrefsPlaybackStorage(context: Context) : PlaybackStorage {
    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): String? = preferences.getString(KEY_STATE, null)

    override fun write(value: String) {
        preferences.edit().putString(KEY_STATE, value).apply()
    }

    // `commit()` blocks until the write reaches disk, unlike `apply()`'s fire-and-forget queue.
    override fun writeDurably(value: String) {
        preferences.edit().putString(KEY_STATE, value).commit()
    }

    override fun clear() {
        preferences.edit().remove(KEY_STATE).apply()
    }
}

/**
 * Persists/restores a single [StoredPlaybackState] as JSON. [PlayerNotificationService] writes
 * on every playing/buffering/paused snapshot and on `stop()`, and reads it once in `onCreate()`
 * so a freshly (re)started service instance can report a paused, recoverable session via
 * `getState()` before any `load()` call rebuilds an actual ExoPlayer media source.
 */
class PlaybackStateStore(private val storage: PlaybackStorage) {
    constructor(context: Context) : this(SharedPrefsPlaybackStorage(context))

    fun save(state: StoredPlaybackState) = storage.write(encode(state))

    /** [save], but flushed to disk before returning. Used for the final write on task removal
     * (`PlayerNotificationService.onTaskRemoved`), where the process may be killed right after and
     * an `apply()`-style async write could be lost -- along with the only record of the position. */
    fun saveDurably(state: StoredPlaybackState) = storage.writeDurably(encode(state))

    private fun encode(state: StoredPlaybackState): String {
        val obj = JSONObject()
        obj.put("sessionId", state.sessionId)
        obj.put("libraryItemId", state.libraryItemId)
        obj.put("sessionJson", state.sessionJson)
        obj.put("positionMs", state.positionMs)
        obj.put("rate", state.rate.toDouble())
        obj.put("shouldResume", state.shouldResume)
        obj.put("serverUrlFingerprint", state.serverUrlFingerprint)
        obj.put("updatedAt", state.updatedAt)
        obj.put("syncProgress", state.syncProgress)
        return obj.toString()
    }

    fun load(): StoredPlaybackState? {
        val raw = storage.read() ?: return null
        return try {
            val obj = JSONObject(raw)
            StoredPlaybackState(
                sessionId = obj.getString("sessionId"),
                libraryItemId = obj.getString("libraryItemId"),
                sessionJson = obj.getString("sessionJson"),
                positionMs = obj.getLong("positionMs"),
                rate = obj.getDouble("rate").toFloat(),
                shouldResume = obj.getBoolean("shouldResume"),
                serverUrlFingerprint = obj.optString("serverUrlFingerprint", ""),
                updatedAt = obj.getLong("updatedAt"),
                syncProgress = obj.optBoolean("syncProgress", false)
            )
        } catch (e: Exception) {
            null
        }
    }

    fun clear() = storage.clear()

    companion object {
        /** Serializes a [PlaybackSession] into the JSON stored in
         * [StoredPlaybackState.sessionJson]. This is the native model's own serialization, not the
         * JS `session` object: the track fields follow the shape `AbsAudioPlayer.kt#load` parses
         * out of the Capacitor call's `session`, but the separately-supplied display metadata (the
         * call's sibling `metadata` argument) is nested here under `"metadata"` so a recovered
         * session still has a title to show. */
        fun sessionToJson(session: PlaybackSession): String {
            val obj = JSONObject()
            obj.put("id", session.id)
            obj.put("currentTime", session.currentTime)
            obj.put("libraryItemId", session.libraryItemId)
            val metadata = JSONObject()
            metadata.put("title", session.metadata.title)
            metadata.put("author", session.metadata.author)
            metadata.put("narrator", session.metadata.narrator)
            metadata.put("coverUrl", session.metadata.coverUrl)
            obj.put("metadata", metadata)
            val tracks = JSONArray()
            session.audioTracks.forEach { track ->
                val t = JSONObject()
                t.put("index", track.index)
                t.put("contentUrl", track.contentUrl)
                t.put("duration", track.duration)
                tracks.put(t)
            }
            obj.put("audioTracks", tracks)
            // Persisted so a recovered session can still name the chapter the user stopped in --
            // `ChapterNavigator` cannot rebuild them, and the per-file fallback needs a timeline
            // that only a real `load()` produces.
            val chapters = JSONArray()
            session.chapters.forEach { chapter ->
                val c = JSONObject()
                c.put("start", chapter.start)
                c.put("end", chapter.end)
                c.put("title", chapter.title)
                chapters.put(c)
            }
            obj.put("chapters", chapters)
            return obj.toString()
        }

        fun sessionFromJson(json: String): PlaybackSession {
            val obj = JSONObject(json)
            val tracksArray = obj.getJSONArray("audioTracks")
            val tracks = (0 until tracksArray.length()).map { i ->
                val t = tracksArray.getJSONObject(i)
                AudioTrack(index = t.getInt("index"), contentUrl = t.getString("contentUrl"), duration = t.getDouble("duration"))
            }
            // State written by an older build has no `metadata`: recover with blank display info.
            val meta = obj.optJSONObject("metadata")
            val metadata = if (meta == null) SessionMetadata() else SessionMetadata(
                title = meta.optString("title", ""),
                author = meta.optString("author", ""),
                narrator = meta.optString("narrator", ""),
                coverUrl = meta.optString("coverUrl", "")
            )
            // Same tolerance as `metadata`: state written by an older build simply has none. The
            // parser is shared with the Capacitor `load` path, so the two stay in step.
            val chapters = ChapterNavigator.parseSessionChapters(obj.optJSONArray("chapters"))
            return PlaybackSession(
                id = obj.getString("id"),
                currentTime = obj.getDouble("currentTime"),
                audioTracks = tracks,
                chapters = chapters,
                metadata = metadata,
                libraryItemId = obj.optString("libraryItemId", "")
            )
        }
    }
}
