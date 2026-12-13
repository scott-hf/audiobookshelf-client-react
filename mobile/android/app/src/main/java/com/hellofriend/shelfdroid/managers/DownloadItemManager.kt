package com.hellofriend.shelfdroid.managers

import com.hellofriend.shelfdroid.data.LocalLibraryItem
import com.hellofriend.shelfdroid.device.FolderScanner
import com.hellofriend.shelfdroid.models.DownloadItem
import com.hellofriend.shelfdroid.models.DownloadItemPart
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/** Raw catalog persistence [DownloadItemManager] needs -- `DbManagerDownloadRepository` wraps
 * Task 2's `DbManager`; a fake implementation backs unit tests without touching the filesystem
 * through a real `DbManager` unless a test wants to (both are fine; `DbManagerDownloadRepository`
 * over a temp dir is used in `DownloadItemManagerTest` for realism, matching `DbManagerTest`'s
 * "reopen a real DbManager over the same dir" pattern). */
interface DownloadRepository {
    fun downloads(): List<DownloadItem>
    fun save(item: DownloadItem)
    fun remove(id: String)
    fun saveLocalItem(item: LocalLibraryItem)
    fun localItems(): List<LocalLibraryItem>
    fun removeLocalItem(libraryItemId: String)
}

class DbManagerDownloadRepository(private val dbManager: DbManager) : DownloadRepository {
    override fun downloads(): List<DownloadItem> = dbManager.downloads()
    override fun save(item: DownloadItem) = dbManager.saveDownload(item)
    override fun remove(id: String) = dbManager.removeDownload(id)
    override fun saveLocalItem(item: LocalLibraryItem) = dbManager.saveLocalItem(item)
    override fun localItems(): List<LocalLibraryItem> = dbManager.localItems()
    override fun removeLocalItem(libraryItemId: String) = dbManager.removeLocalItem(libraryItemId)
}

/** Notified as the queue changes -- `AbsDownloader` (the Capacitor bridge) and `DownloadService`
 * (the foreground notification) both implement this to forward to JS listeners / update the
 * notification, matching the donor app's `DownloadEventEmitter` split. */
interface DownloadEventListener {
    fun onItemUpdated(item: DownloadItem) {}
    fun onItemComplete(item: DownloadItem) {}
    fun onQueueChanged(hasWork: Boolean) {}

    companion object {
        val NOOP: DownloadEventListener = object : DownloadEventListener {}
    }
}

/** Network download policy seam -- the real implementation (`DownloadServiceHost`) checks
 * `ConnectivityManager` and the user's `wifiOnly` preference; tests substitute a controllable
 * fake so "waiting_for_network" gating is exercised without a `Context`. */
fun interface ConnectivityPolicy {
    fun isTransferAllowed(): Boolean
}

/** Free-space policy seam -- the real implementation checks `StatFs`; tests substitute a
 * controllable fake so "waiting_for_space" gating and mid-transfer disk exhaustion are exercised
 * without a `Context`. */
fun interface DiskSpacePolicy {
    fun hasAvailableSpace(target: File): Boolean
}

private val ALWAYS_ALLOWED = ConnectivityPolicy { true }
private val ALWAYS_AVAILABLE = DiskSpacePolicy { true }

/**
 * Foreground-download queue orchestrator (WI-1496 t800 Task 3), adapted from the donor app's
 * `DownloadItemManager` down to a coroutine-driven design built directly on OkHttp
 * (`InternalDownloadManager`) rather than the donor's `Call`-callback + WorkManager-adjacent
 * pattern -- `androidx.work` isn't a project dependency (see `IncompleteDownloadCleanup`'s design
 * note) and this milestone doesn't need cross-process durability beyond what `DbManager`'s
 * JSON-file persistence + `restoreQueue()` already provide. Every part transition is persisted via
 * [repository] so a process death mid-transfer resumes from the `.part` file's actual on-disk
 * length the next time `restoreQueue()` runs (see [restoreQueue]'s doc).
 *
 * No access token is ever persisted: [tokenProvider] is asked for the current token per item id
 * at transfer start, and [refreshToken] is asked once more after a 401 before giving up -- both
 * are plain callbacks so the production wiring (`AbsDownloader`, backed by the token supplied at
 * `enqueue()` time) and tests (a fixed/one-shot fake) can each decide what "refresh" means without
 * this class knowing about `SecureSessionPlugin` or the ABS auth model at all.
 */
class DownloadItemManager(
    private val repository: DownloadRepository,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val tokenProvider: (itemId: String) -> String?,
    private val refreshToken: (itemId: String) -> String? = tokenProvider,
    private val connectivity: ConnectivityPolicy = ALWAYS_ALLOWED,
    private val diskSpace: DiskSpacePolicy = ALWAYS_AVAILABLE,
    /** The user-chosen SAF download folder, when the host supports one (null = internal only). */
    private val safDestination: SafDestination? = null,
    private val listener: DownloadEventListener = DownloadEventListener.NOOP,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    maxConcurrentParts: Int = MAX_CONCURRENT_PARTS
) {
    private val transfer = InternalDownloadManager(httpClient)
    private val queue = ConcurrentHashMap<String, DownloadItem>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val lastPersist = ConcurrentHashMap<String, Long>()
    private val lastEmit = ConcurrentHashMap<String, Long>()
    // Caps simultaneous part transfers across the whole manager: a 50-file book would otherwise
    // open 50 connections at once. Parts waiting on a permit stay `queued`.
    private val transferGate = Semaphore(maxConcurrentParts.coerceAtLeast(1))
    // Guards the (enqueue-races-cancel) window between `scope.launch { runPart(...) }` being
    // scheduled and actually starting to run: `cancel()` removes `id` from `queue` synchronously,
    // but a `runPart` coroutine captured `item`/`part` object references directly and would
    // otherwise still perform the transfer against a cancelled/removed item once it gets a
    // thread. Checked at every stage boundary in `runPart` below.
    private val cancelledIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** Reloads the persisted queue (e.g. after process death) and resumes every unfinished part.
     * Trusts the `.part` staging file's actual on-disk length over whatever byte count was last
     * persisted -- a process can die mid-`FileOutputStream.write` between a chunk landing on disk
     * and the throttled progress persist that would have recorded it, so the file itself is the
     * only source of truth for "how much do we actually have". Also runs
     * [IncompleteDownloadCleanup.sweep] first, mirroring the donor's `init { cleanupExpired() }`. */
    @Synchronized
    fun restoreQueue() {
        val persisted = try {
            IncompleteDownloadCleanup.sweep(repository)
            repository.downloads()
        } catch (e: Exception) {
            LOG.log(Level.SEVERE, "Could not load the persisted download queue; starting empty", e)
            emptyList()
        }
        val localIds = try {
            repository.localItems().map { it.libraryItemId }.toSet()
        } catch (e: Exception) {
            LOG.log(Level.WARNING, "Could not load local library items while restoring the queue", e)
            emptySet()
        }
        persisted.forEach { item ->
            if (isStaleCompletedRow(item, localIds)) {
                // Every part is complete but there is no local library row for it: the book was
                // deleted (or never finished being registered) -- restoring it would re-register
                // an item with no files, so drop the row instead of resurrecting it.
                runCatching { repository.remove(item.id) }
                return@forEach
            }
            item.parts.forEach { part ->
                if (!part.completed) {
                    part.bytesDownloaded = File(part.stagingPath).takeIf(File::exists)?.length() ?: 0L
                    if (part.state !in RESUMABLE_WAIT_STATES) part.state = "queued"
                }
            }
            queue[item.id] = item
            listener.onItemUpdated(item)
        }
        if (queue.isNotEmpty()) {
            LOG.info("Restored ${queue.size} persisted download row(s): " + queue.values.joinToString { "${it.id}=${it.state}" })
        }
        queue.values.toList().forEach { startNextParts(it) }
        notifyQueueChanged()
    }

    /** All parts complete, no matching local row, and not the "crashed between the last part
     * landing and the local row being written" case (state not yet `complete` with every file
     * still present, which `startNextParts` legitimately finishes). */
    private fun isStaleCompletedRow(item: DownloadItem, localIds: Set<String>): Boolean {
        if (item.parts.isEmpty() || !item.parts.all { it.completed }) return false
        if (item.libraryItemId in localIds) return false
        val interruptedFinish = item.state != "complete" && item.parts.none { FolderScanner.isPartFileMissing(it) }
        return !interruptedFinish
    }

    @Synchronized
    fun enqueue(item: DownloadItem) {
        val existing = queue[item.id]
        if (existing != null) {
            if (existing.state != "complete") {
                // Already queued: the caller has just supplied a fresh token (the host stores it
                // before calling), so revive a stuck/failed item instead of silently ignoring
                // the request. A user-paused item stays paused.
                if (existing.state == "failed" || existing.parts.any { it.state == "failed" }) resume(existing.id) else startNextParts(existing)
                return
            }
            // A completed row whose files are gone (or are being replaced) -- start over.
            queue.remove(item.id)
            repository.remove(item.id)
        }
        cancelledIds.remove(item.id)
        resolveSafDestination(item)
        queue[item.id] = item
        repository.save(item)
        listener.onItemUpdated(item)
        startNextParts(item)
        notifyQueueChanged()
    }

    /** Keeps the requested SAF destination only while its persisted grant is still usable; a lost
     * permission or an unwritable tree sends this book to app storage and says so in [DownloadItem.notice]. */
    private fun resolveSafDestination(item: DownloadItem) {
        val tree = item.safTreeUri?.takeIf { it.isNotBlank() }
        if (tree == null) {
            item.safTreeUri = null
            return
        }
        val usable = runCatching { safDestination?.isWritable(tree) == true }.getOrDefault(false)
        if (!usable) {
            item.safTreeUri = null
            item.notice = SAF_FALLBACK_NOTICE
            LOG.warning("SAF folder for ${item.id} is not writable; using app storage")
        }
    }

    fun listQueue(): List<DownloadItem> = queue.values.toList()

    fun item(id: String): DownloadItem? = queue[id]

    fun part(id: String): DownloadItemPart? = queue.values.flatMap { it.parts }.find { it.id == id }

    @Synchronized
    fun pause(id: String) {
        val item = queue[id] ?: return
        item.parts.filter { !it.completed }.forEach { part ->
            // State first, call second: [registerCall] re-reads `part.state`, so a call created in
            // the window where `activeCalls` was still empty still gets aborted. Reversing these
            // two lines re-opens that window.
            part.state = "paused"
            activeCalls.remove(part.id)?.cancel()
            jobs.remove(part.id)?.cancel()
        }
        item.state = "paused"
        repository.save(item)
        listener.onItemUpdated(item)
        notifyQueueChanged()
    }

    @Synchronized
    fun resume(id: String) {
        val item = queue[id] ?: return
        item.parts.filter { !it.completed && it.state in RESUMABLE_FROM_STATES }.forEach {
            it.state = "queued"
            it.failed = false
        }
        item.error = null
        item.terminalFailureAt = null
        item.state = "running"
        repository.save(item)
        listener.onItemUpdated(item)
        startNextParts(item)
        notifyQueueChanged()
    }

    /** Re-evaluates parts parked on `waiting_for_network`/`waiting_for_space` -- the host calls
     * this when a network becomes available or the Wi-Fi-only preference is relaxed. A part
     * that is still not allowed to run simply parks again (without re-emitting). */
    @Synchronized
    fun retryWaiting() {
        queue.values.toList().forEach { item ->
            if (item.parts.any { !it.completed && it.state in WAIT_STATES && !jobs.containsKey(it.id) }) startNextParts(item)
        }
    }

    @Synchronized
    fun cancel(id: String) {
        cancelledIds.add(id)
        val item = queue.remove(id)
        if (item == null) {
            // Not in memory, but a persisted row may still exist (e.g. skipped at restore).
            repository.remove(id)
            return
        }
        // Byte counts as they stand at the moment of the cancel, logged here rather than at the end
        // of this method because by then the transfer has already stopped. Paired with the
        // "stopped after writing N" line from [transferPartOnce], the difference is exactly what a
        // cancel still costs the user on a metered connection.
        LOG.info(
            "Cancelling download $id (${item.parts.size} part(s)) at " +
                item.parts.joinToString { "${it.id}=${it.bytesDownloaded}B" }
        )
        // Drop the persisted row BEFORE stopping anything: a process killed part-way through this
        // method must not leave a row behind for `restoreQueue()` to pick back up. Everything
        // below is cleanup that a restart can redo (or that `IncompleteDownloadCleanup` sweeps);
        // the row is the only thing that can resurrect the transfer. `cancelledIds` is already
        // set, so [isCancelled] stops any later write from re-creating it.
        repository.remove(id)
        jobs.remove(finishJobKey(id))?.cancel()
        item.parts.forEach { part ->
            activeCalls.remove(part.id)?.cancel()
            jobs.remove(part.id)?.cancel()
            File(part.stagingPath).delete()
        }
        deleteExtraFiles(item)
        lastPersist.remove(id)
        lastEmit.remove(id)
        item.state = "cancelled"
        listener.onItemUpdated(item)
        notifyQueueChanged()
        LOG.info("Cancelled download $id (${item.parts.size} part(s))")
    }

    /**
     * Registers [call] so [cancel] and [pause] can abort it, then re-checks that the transfer is
     * still wanted.
     *
     * Without that re-check there is a window -- after [cancel]/[pause] have taken their snapshot
     * of `activeCalls`, which does not yet hold this call, and before `onCallCreated` puts it there
     * -- in which nothing ever cancels the call. The coroutine is inside `transferPart`'s prologue
     * (`mkdirs`, `length`, building the request) with no suspend point, so `Job.cancel()` is not
     * observed either, and OkHttp then streams the entire book: a few milliseconds wide, but it
     * costs a whole 19-hour audiobook of bandwidth when it hits.
     *
     * The re-check is race-free because both stoppers publish their intent BEFORE touching
     * `activeCalls`: [cancel] adds to `cancelledIds` (a concurrent set) and [pause] writes
     * `part.state`. So if their `activeCalls.remove` missed this call, their intent is already
     * visible here.
     *
     * `internal` rather than private so that window is directly unit-testable -- it cannot be hit
     * deterministically through [enqueue], since every other path into the transfer has a suspend
     * point where `Job.cancel()` wins the race first.
     */
    internal fun registerCall(itemId: String, part: DownloadItemPart, call: Call) {
        activeCalls[part.id] = call
        if (isCancelled(itemId) || part.state == "paused") {
            activeCalls.remove(part.id, call)
            call.cancel()
            LOG.info("Aborted a transfer for part ${part.id} created after the download was stopped")
        }
    }

    /**
     * True once [cancel] has been called for [itemId] and it has not been re-enqueued. Checked
     * before every repository write and every state transition.
     *
     * A cancel cannot stop an in-flight transfer instantly: the coroutine is blocked inside
     * OkHttp's read loop and only notices when the cancelled `Call` makes the next read throw --
     * and anything already buffered is still delivered first. So one more `onProgress` can run
     * after [cancel] has finished. OkHttp streams rather than buffering a whole response, so the
     * abort does land: measured on an SM-G736U1 against this server, a cancel mid-book stopped the
     * transfer 774 ms and 8.7 MB later (183,885,484 B at the cancel, 192,962,220 B when the
     * coroutine stopped) -- a real cost on a metered connection, but bounded, not the rest of the
     * book. A response small enough to be fully buffered, or a test double that hands over the
     * whole body, can still run to the end, which is why every write path below is gated rather
     * than trusting the abort. The "Cancelling download" and "Swept cancelled part" log lines
     * carry those two byte counts so the cost stays measurable rather than assumed.
     * `DbManager.saveDownload` is a read-modify-write that re-adds the row, so a single late
     * persist silently re-creates the row [cancel] just removed. `cancelledIds` lives only in this
     * process, so the next [restoreQueue] has no memory of the cancel and resumes the transfer to
     * completion -- a cancelled 19h book (~547 MB) re-downloaded itself across an app relaunch on
     * 2026-11-24, wasting the bandwidth and the storage the user had explicitly declined to spend.
     */
    private fun isCancelled(itemId: String): Boolean = cancelledIds.contains(itemId)

    /** Forgets everything about a downloaded (or partially downloaded) book: stops any transfer,
     * drops the in-memory and persisted queue rows (so a restart cannot resurrect it and a
     * re-download is not blocked by a stale id), deletes its files and removes its local library
     * row. Matches by queue id or `libraryItemId`. The caller deletes the item's folder. */
    @Synchronized
    fun removeDownloaded(libraryItemId: String) {
        val matches = LinkedHashMap<String, DownloadItem>()
        queue.values.filter { it.id == libraryItemId || it.libraryItemId == libraryItemId }.forEach { matches[it.id] = it }
        runCatching { repository.downloads() }.getOrDefault(emptyList())
            .filter { it.id == libraryItemId || it.libraryItemId == libraryItemId }
            .forEach { matches.putIfAbsent(it.id, it) }
        matches.values.forEach { item ->
            cancel(item.id)
            item.parts.forEach { part ->
                File(part.finalDestinationPath).delete()
                File(part.stagingPath).delete()
            }
            deleteExtraFiles(item)
        }
        // A book published to a SAF folder lives there, not in app storage: delete that copy too
        // (the queue row may be gone, so also look the folder up through the local library row).
        val safFolders = LinkedHashSet<String>()
        matches.values.forEach { item -> item.safFolderUri?.let(safFolders::add) }
        runCatching { repository.localItems() }.getOrDefault(emptyList())
            .filter { it.libraryItemId == libraryItemId && it.folderUri.startsWith("content://") }
            .forEach { safFolders.add(it.folderUri) }
        safFolders.forEach { folder -> runCatching { safDestination?.deleteFolder(folder) } }
        repository.removeLocalItem(libraryItemId)
    }

    fun hasWork(): Boolean = queue.values.any { item ->
        item.parts.any { !it.completed && it.state != "paused" && it.state != "failed" }
    }

    /** Test-only convenience: suspends until every in-flight part transfer has finished (success,
     * failure, or a gated wait state that never started a job). Mirrors the plan's
     * `manager.awaitIdle()` step. */
    suspend fun awaitIdle() {
        while (true) {
            val active = jobs.values.toList()
            if (active.isEmpty()) return
            active.forEach { it.join() }
        }
    }

    fun destroy() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        scope.cancel()
    }

    private fun startNextParts(item: DownloadItem) {
        if (isCancelled(item.id)) return
        if (item.parts.isNotEmpty() && item.parts.all { it.completed }) {
            // An item already registered as complete (restored alongside its local row) needs no
            // second finish -- that would rewrite the local row and re-fire onItemComplete.
            if (item.state != "complete") finalizeItem(item)
            return
        }
        item.parts.filter { !it.completed && it.state != "paused" && it.state != "failed" }.forEach { part ->
            if (jobs.containsKey(part.id)) return@forEach
            // Lazy start: the job must be in `jobs` before it can run, otherwise a part that
            // returns immediately (e.g. parked on the network) removes a not-yet-inserted entry
            // and leaves a dead job registered forever.
            val job = scope.launch(start = CoroutineStart.LAZY) { runPart(item, part) }
            jobs[part.id] = job
            job.start()
        }
    }

    private suspend fun runPart(item: DownloadItem, part: DownloadItemPart) {
        val self = currentCoroutineContext()[Job]
        try {
            transferGate.withPermit { transferPartOnce(item, part) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.log(Level.WARNING, "Part ${part.id} failed unexpectedly", e)
            if (!isCancelled(item.id)) failPart(item, part, e.message ?: "Download failed")
        } finally {
            if (self != null) jobs.remove(part.id, self) else jobs.remove(part.id)
            // Last line of defence, once this coroutine can no longer write anything: whatever it
            // managed to persist or leave on disk before noticing the cancel is undone here, so a
            // cancel is final even if a future write path forgets to check [isCancelled].
            if (isCancelled(item.id)) {
                runCatching { File(part.stagingPath).delete() }
                runCatching { repository.remove(item.id) }
                // `part.bytesDownloaded` is written by `onProgress` on every chunk and this
                // coroutine has now stopped, so it is the true total pulled off the socket --
                // subtract the count in the "Cancelling download" line to get what the cancel
                // cost after the user asked to stop. Logged here rather than in
                // [transferPartOnce], whose own cancelled branch is usually preempted by the
                // `CancellationException` that `withContext` throws when the job is cancelled.
                LOG.info("Swept cancelled part ${part.id}, transfer stopped at ${part.bytesDownloaded}B")
            }
        }
    }

    private suspend fun transferPartOnce(item: DownloadItem, part: DownloadItemPart) {
        if (isCancelled(item.id)) return
        if (!connectivity.isTransferAllowed()) {
            setWaitState(item, part, "waiting_for_network")
            return
        }
        val stagingFile = File(part.stagingPath)
        if (!diskSpace.hasAvailableSpace(stagingFile)) {
            setWaitState(item, part, "waiting_for_space")
            return
        }
        if (isCancelled(item.id)) return

        var token = tokenProvider(item.id)
        if (token.isNullOrBlank()) {
            // Nothing to authenticate with (e.g. process restart with no signed-in session):
            // fail fast rather than sending `Bearer ` and waiting for a 401.
            failPart(item, part, "Authentication failed")
            return
        }

        part.state = "running"
        item.state = "running"
        persist(item, force = true)
        listener.onItemUpdated(item)

        val url = resolveUrl(item.serverUrl, part.serverPath)
        var outcome = transferOnIo(url, token, stagingFile, part, item)

        if (outcome is InternalDownloadManager.Outcome.Unauthorized) {
            val refreshed = refreshToken(item.id)
            if (!refreshed.isNullOrBlank() && refreshed != token) {
                token = refreshed
                outcome = transferOnIo(url, token, stagingFile, part, item)
            }
        }

        if (isCancelled(item.id)) {
            // A cancel() landed while the transfer was in flight -- the call was already
            // asked to cancel via activeCalls, but the response may have raced it to
            // completion. Undo any file it managed to write instead of finalizing/failing
            // a part that no longer belongs to a queued item.
            val written = stagingFile.takeIf { it.exists() }?.length() ?: 0L
            LOG.info("Cancelled part ${part.id} stopped after writing $written byte(s); discarding")
            stagingFile.delete()
            return
        }

        when (val result = outcome) {
            is InternalDownloadManager.Outcome.Success -> completePart(item, part, result.bytesDownloaded, result.contentLength, result.sizeVerified)
            is InternalDownloadManager.Outcome.Unauthorized -> failPart(item, part, "Authentication failed")
            is InternalDownloadManager.Outcome.Failure -> failPart(item, part, result.message)
        }
    }

    private suspend fun transferOnIo(
        url: String,
        token: String,
        stagingFile: File,
        part: DownloadItemPart,
        item: DownloadItem
    ): InternalDownloadManager.Outcome = withContext(Dispatchers.IO) {
        try {
            transfer.transferPart(
                url,
                token,
                stagingFile,
                part.contentLength,
                { diskSpace.hasAvailableSpace(stagingFile) },
                onCallCreated = { call -> registerCall(item.id, part, call) },
                onTotalKnown = { total -> if (part.contentLength <= 0L) part.contentLength = total },
                onProgress = { bytes ->
                    part.bytesDownloaded = bytes
                    persistThrottled(item)
                    emitProgressThrottled(item)
                }
            )
        } finally {
            activeCalls.remove(part.id)
        }
    }

    private fun completePart(item: DownloadItem, part: DownloadItemPart, bytes: Long, contentLength: Long, sizeVerified: Boolean = true) {
        if (isCancelled(item.id)) return
        val staging = File(part.stagingPath)
        val final = File(part.finalDestinationPath)
        val onDisk = if (staging.exists()) staging.length() else -1L
        if (onDisk != bytes) {
            failPart(item, part, "Downloaded file size mismatch: expected $bytes got $onDisk")
            return
        }
        if (bytes <= 0L) {
            failPart(item, part, "Empty response")
            return
        }
        final.parentFile?.mkdirs()
        if (final.exists()) final.delete()
        if (!staging.renameTo(final)) {
            failPart(item, part, "Could not finalize downloaded file")
            return
        }
        part.completed = true
        part.failed = false
        part.state = "complete"
        part.bytesDownloaded = bytes
        // Only a size somebody actually supplied counts as known: an unverified part keeps
        // `contentLength = -1` so "never checked against an expected size" stays explicit.
        if (part.contentLength <= 0L && sizeVerified) part.contentLength = contentLength
        if (!sizeVerified) LOG.warning("Part ${part.id} finished with no expected size to verify against ($bytes bytes)")
        refreshAggregates(item)
        persist(item, force = true)
        listener.onItemUpdated(item)
        if (item.parts.all { it.completed }) finalizeItem(item) else startNextParts(item)
    }

    private fun failPart(item: DownloadItem, part: DownloadItemPart, message: String) {
        // A cancelled item has no failure to report: persisting one would re-create the row and
        // emitting `downloadFailed` would put the entry back in the React queue.
        if (isCancelled(item.id)) return
        part.failed = true
        part.state = "failed"
        part.retryCount += 1
        item.error = message
        item.state = "failed"
        item.terminalFailureAt = item.terminalFailureAt ?: System.currentTimeMillis()
        persist(item, force = true)
        listener.onItemUpdated(item)
        notifyQueueChanged()
    }

    private fun setWaitState(item: DownloadItem, part: DownloadItemPart, state: String) {
        if (isCancelled(item.id)) return
        val unchanged = part.state == state && item.state == state
        part.state = state
        if (item.parts.none { it.state == "running" }) item.state = state
        if (unchanged) return
        persist(item, force = true)
        listener.onItemUpdated(item)
        notifyQueueChanged()
    }

    /** Every audio part is complete: fetch the cover and the ebook (each best-effort, off the
     * caller's thread) and then register the book. A missing or failed cover/ebook never prevents
     * the registration -- the audio is already safely on disk. */
    private fun finalizeItem(item: DownloadItem) {
        val needsCover = !item.coverServerPath.isNullOrBlank() && item.coverPath?.let(::isPresent) != true
        val needsEbook = !item.ebookServerPath.isNullOrBlank() && item.ebookPath?.let(::isPresent) != true
        if (!needsCover && !needsEbook) {
            finishItem(item)
            return
        }
        val key = finishJobKey(item.id)
        if (jobs.containsKey(key)) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                if (needsCover) fetchCover(item)
                if (needsEbook && !isCancelled(item.id)) fetchEbook(item)
                if (isCancelled(item.id)) deleteExtraFiles(item) else finishItem(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.log(Level.WARNING, "Finishing ${item.id} failed after the cover/ebook step", e)
            } finally {
                if (self != null) jobs.remove(key, self) else jobs.remove(key)
            }
        }
        jobs[key] = job
        job.start()
    }

    /** Downloads the cover next to the audio files. Entirely best-effort: any failure (no token,
     * HTTP error, non-image response, I/O error) leaves [DownloadItem.coverPath] null and is only
     * logged. */
    private suspend fun fetchCover(item: DownloadItem) {
        val serverPath = item.coverServerPath?.takeIf { it.isNotBlank() } ?: return
        item.coverPath = fetchAuxFile(item, serverPath, COVER_BASENAME, "Cover") { response ->
            val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (contentType.startsWith("image/")) coverExtension(contentType) else null
        } ?: item.coverPath
    }

    /** Downloads the ebook next to the audio files, after the audio parts. Entirely best-effort,
     * like [fetchCover]: a failure leaves [DownloadItem.ebookPath] null and never fails the book. */
    private suspend fun fetchEbook(item: DownloadItem) {
        val serverPath = item.ebookServerPath?.takeIf { it.isNotBlank() } ?: return
        item.ebookPath = fetchAuxFile(item, serverPath, EBOOK_BASENAME, "Ebook") { response -> ebookExtension(response) } ?: item.ebookPath
    }

    /** Shared best-effort fetch of one non-audio file into the item's folder as
     * `<basename>.<extension>`. [extensionFor] returns the file extension for an acceptable
     * response, or null to reject it. Returns the stored file's absolute path, or null on any
     * failure (the staging file is removed). */
    private suspend fun fetchAuxFile(
        item: DownloadItem,
        serverPath: String,
        basename: String,
        label: String,
        extensionFor: (okhttp3.Response) -> String?
    ): String? = withContext(Dispatchers.IO) {
        val folder = item.parts.firstOrNull()?.let { File(it.finalDestinationPath).parentFile } ?: return@withContext null
        var staging: File? = null
        try {
            val token = tokenProvider(item.id)
            if (token.isNullOrBlank()) return@withContext null
            val request = Request.Builder().url(resolveUrl(item.serverUrl, serverPath)).addHeader("Authorization", "Bearer $token").build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val extension = extensionFor(response) ?: return@withContext null
                val body = response.body ?: return@withContext null
                folder.mkdirs()
                val target = File(folder, "$basename.$extension")
                val tmp = File(folder, "${target.name}.part").also { staging = it }
                tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                if (tmp.length() <= 0L) {
                    tmp.delete()
                    return@withContext null
                }
                if (target.exists()) target.delete()
                if (tmp.renameTo(target)) {
                    target.absolutePath
                } else {
                    tmp.delete()
                    null
                }
            }
        } catch (e: CancellationException) {
            staging?.delete()
            throw e
        } catch (e: Exception) {
            staging?.delete()
            LOG.log(Level.WARNING, "$label download for ${item.id} failed; continuing without a local ${label.lowercase()}", e)
            null
        }
    }

    private fun coverExtension(contentType: String): String = when (contentType) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "jpg"
    }

    /** The stored extension for an ebook response, or null when it is not an ebook (an HTML, JSON,
     * text or image body is a login/error page, not a book). Known ebook MIME types map directly;
     * any other binary type falls back to the `Content-Disposition` filename extension, then `bin`. */
    private fun ebookExtension(response: okhttp3.Response): String? {
        val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        EBOOK_MIME_EXTENSIONS[contentType]?.let { return it }
        if (contentType.startsWith("text/") || contentType.startsWith("image/") || contentType.contains("json") || contentType.contains("html")) return null
        val disposition = response.header("Content-Disposition").orEmpty()
        val named = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.get(1)
        val fromName = named?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c.isLetterOrDigit() } }
        return fromName ?: "bin"
    }

    /** Deletes the locally stored cover and ebook (and any half-written staging file). */
    private fun deleteExtraFiles(item: DownloadItem) {
        item.coverPath?.let { File(it).delete() }
        item.ebookPath?.let { File(it).delete() }
        val folder = item.parts.firstOrNull()?.let { File(it.finalDestinationPath).parentFile }
        folder?.listFiles { f -> f.isFile && (f.name.startsWith("$COVER_BASENAME.") || f.name.startsWith("$EBOOK_BASENAME.")) }?.forEach { it.delete() }
        item.coverPath = null
        item.ebookPath = null
    }

    private fun finishJobKey(itemId: String) = "$itemId#finish"

    private fun finishItem(item: DownloadItem) {
        // Registering a cancelled book would write a local library row (putting it in the Offline
        // Library) and fire `downloadComplete`.
        if (isCancelled(item.id)) return
        item.state = "complete"
        item.error = null
        item.terminalFailureAt = null
        refreshAggregates(item)
        if (item.totalBytes <= 0L || item.totalBytes < item.bytesDownloaded) item.totalBytes = item.bytesDownloaded
        val folder = item.parts.firstOrNull()?.let { File(it.finalDestinationPath).parentFile }
        publishToSaf(item, folder)
        // Cancelled while the copy ran: drop the published copy instead of registering the book.
        if (isCancelled(item.id)) {
            item.safFolderUri?.let { uri -> runCatching { safDestination?.deleteFolder(uri) } }
            return
        }
        repository.saveLocalItem(
            LocalLibraryItem(
                libraryItemId = item.libraryItemId,
                serverConnectionId = item.serverConnectionId,
                folderUri = item.safFolderUri ?: folder?.absolutePath ?: "",
                manifestJson = manifestJsonFor(item),
                completedAt = System.currentTimeMillis()
            )
        )
        // Persisted only after the local row exists, so a persisted `complete` row always has
        // one (restoreQueue relies on that to tell "deleted" from "finished").
        persist(item, force = true)
        listener.onItemComplete(item)
        notifyQueueChanged()
    }

    /** Copies the finished book (audio, cover, ebook) under the user's SAF folder and repoints the
     * item at the `content://` copies, then removes the app-private ones. Any failure (grant lost
     * mid-download, copy error) keeps the book in app storage and records a [DownloadItem.notice]
     * -- the download itself never fails because of the destination. */
    private fun publishToSaf(item: DownloadItem, folder: File?) {
        val tree = item.safTreeUri ?: return
        val internalFiles = ArrayList<File>()
        item.parts.sortedBy { it.trackIndex }.forEach { internalFiles.add(File(it.finalDestinationPath)) }
        item.coverPath?.takeIf { !it.startsWith("content://") }?.let { internalFiles.add(File(it)) }
        item.ebookPath?.takeIf { !it.startsWith("content://") }?.let { internalFiles.add(File(it)) }
        val published = runCatching {
            safDestination?.takeIf { it.isWritable(tree) }?.publish(tree, FolderScanner.safeId(item.libraryItemId), internalFiles)
        }.getOrNull()
        if (published == null || internalFiles.any { published.fileUris[it.name] == null }) {
            published?.folderUri?.let { uri -> runCatching { safDestination?.deleteFolder(uri) } }
            item.safFolderUri = null
            item.notice = SAF_PUBLISH_FAILED_NOTICE
            LOG.warning("Publishing ${item.id} to the SAF folder failed; keeping it in app storage")
            return
        }
        item.parts.forEach { part -> part.publishedUri = published.fileUris[File(part.finalDestinationPath).name] }
        item.coverPath?.let { path -> published.fileUris[File(path).name]?.let { item.coverPath = it } }
        item.ebookPath?.let { path -> published.fileUris[File(path).name]?.let { item.ebookPath = it } }
        item.safFolderUri = published.folderUri
        // Bytes now live in the user's folder; free the app-private copy.
        internalFiles.forEach { it.delete() }
        folder?.delete()
    }

    private fun isPresent(path: String): Boolean = path.startsWith("content://") || File(path).isFile

    private fun refreshAggregates(item: DownloadItem) {
        item.bytesDownloaded = item.parts.sumOf { it.bytesDownloaded }
        val known = item.parts.filter { it.contentLength > 0L }
        val knownTotal = known.sumOf { it.contentLength }
        val unknownCount = item.parts.size - known.size
        when {
            unknownCount == 0 && known.isNotEmpty() -> item.totalBytes = knownTotal
            // Some sizes are not known yet (the response headers of later parts have not
            // arrived): estimate them from the known ones so the percentage is determinate
            // instead of absent until the very last part. Never below what already arrived.
            known.isNotEmpty() -> item.totalBytes = maxOf(knownTotal + (knownTotal / known.size) * unknownCount, item.bytesDownloaded)
        }
    }

    private fun emitProgressThrottled(item: DownloadItem) {
        val now = System.currentTimeMillis()
        if (now - (lastEmit[item.id] ?: 0L) < PROGRESS_EMIT_INTERVAL_MS) return
        // A late progress event would put a cancelled entry straight back into the React queue.
        if (isCancelled(item.id)) return
        lastEmit[item.id] = now
        refreshAggregates(item)
        listener.onItemUpdated(item)
    }

    private fun manifestJsonFor(item: DownloadItem): String {
        val tracks = org.json.JSONArray()
        item.parts.sortedBy { it.trackIndex }.forEach { part ->
            tracks.put(
                org.json.JSONObject()
                    .put("trackIndex", part.trackIndex)
                    .put("duration", part.duration)
                    .put("filename", part.filename)
                    .put("path", part.publishedUri ?: part.finalDestinationPath)
                    .put("size", File(part.finalDestinationPath).takeIf { it.isFile }?.length() ?: part.bytesDownloaded)
                    .put("sizeVerified", part.contentLength > 0L)
            )
        }
        val manifest = org.json.JSONObject()
            .put("libraryItemId", item.libraryItemId)
            .put("title", item.title)
            .put("tracks", tracks)
        // Additive presentation metadata: absent for older manifests and omitted when unknown.
        item.author?.takeIf { it.isNotBlank() }?.let { manifest.put("author", it) }
        item.narrator?.takeIf { it.isNotBlank() }?.let { manifest.put("narrator", it) }
        val totalDuration = item.duration.takeIf { it > 0.0 } ?: item.parts.sumOf { it.duration }
        if (totalDuration > 0.0) manifest.put("duration", totalDuration)
        item.coverPath?.takeIf(::isPresent)?.let { manifest.put("coverPath", it) }
        item.ebookPath?.takeIf(::isPresent)?.let { manifest.put("ebookPath", it) }
        item.chaptersJson?.let { raw ->
            runCatching { org.json.JSONArray(raw) }.getOrNull()?.takeIf { it.length() > 0 }?.let { manifest.put("chapters", it) }
        }
        return manifest.toString()
    }

    /** The only place a queue row is written. Refuses a cancelled item (see [isCancelled]). */
    private fun persist(item: DownloadItem, force: Boolean = false) {
        if (!force) return persistThrottled(item)
        if (isCancelled(item.id)) return
        lastPersist[item.id] = System.currentTimeMillis()
        repository.save(item)
    }

    private fun persistThrottled(item: DownloadItem) {
        val now = System.currentTimeMillis()
        if (now - (lastPersist[item.id] ?: 0L) < PERSIST_INTERVAL_MS) return
        if (isCancelled(item.id)) return
        lastPersist[item.id] = now
        repository.save(item)
    }

    private fun notifyQueueChanged() = listener.onQueueChanged(hasWork())

    private fun resolveUrl(serverUrl: String, path: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path else "$serverUrl$path"

    companion object {
        const val MAX_CONCURRENT_PARTS = 3
        const val COVER_BASENAME = "cover"
        const val EBOOK_BASENAME = "ebook"
        const val SAF_FALLBACK_NOTICE = "The chosen download folder is no longer available, so this book is being saved to app storage instead."
        const val SAF_PUBLISH_FAILED_NOTICE = "Could not copy this book to the chosen download folder, so it was kept in app storage."
        private val EBOOK_MIME_EXTENSIONS = mapOf(
            "application/epub+zip" to "epub",
            "application/pdf" to "pdf",
            "application/x-mobipocket-ebook" to "mobi",
            "application/vnd.amazon.ebook" to "azw3",
            "application/vnd.amazon.mobi8-ebook" to "azw3",
            "application/vnd.comicbook+zip" to "cbz",
            "application/vnd.comicbook-rar" to "cbr",
            "application/x-cbz" to "cbz",
            "application/x-cbr" to "cbr"
        )
        private const val PERSIST_INTERVAL_MS = 500L
        private const val PROGRESS_EMIT_INTERVAL_MS = 750L
        private val LOG: Logger = Logger.getLogger("DownloadItemManager")
        private val WAIT_STATES = setOf("waiting_for_network", "waiting_for_space")
        private val RESUMABLE_FROM_STATES = setOf("paused", "failed")
        private val RESUMABLE_WAIT_STATES = setOf("waiting_for_network", "waiting_for_space", "paused", "failed")
    }
}
