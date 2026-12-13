package com.hellofriend.shelfdroid.managers

import com.hellofriend.shelfdroid.data.LocalLibraryItem
import com.hellofriend.shelfdroid.models.DownloadItem
import com.hellofriend.shelfdroid.models.DownloadItemPart
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** In-memory [DownloadRepository] fake -- gives tests direct assertion access to persisted rows
 * without depending on `DbManager`'s JSON round trip (that round trip is `DbManagerTest`'s job,
 * Task 2). */
private class FakeRepository : DownloadRepository {
    val items = LinkedHashMap<String, DownloadItem>()
    val localItems = mutableListOf<LocalLibraryItem>()
    override fun downloads(): List<DownloadItem> = items.values.toList()
    override fun save(item: DownloadItem) { items[item.id] = item }
    override fun remove(id: String) { items.remove(id) }
    override fun saveLocalItem(item: LocalLibraryItem) {
        localItems.removeAll { it.libraryItemId == item.libraryItemId }
        localItems.add(item)
    }
    override fun localItems(): List<LocalLibraryItem> = localItems.toList()
    override fun removeLocalItem(libraryItemId: String) { localItems.removeAll { it.libraryItemId == libraryItemId } }
}

/** [SafDestination] fake: "publishing" records the copied files' content and hands back
 * `content://` URIs; [writable]/[failPublish] model a lost grant and a copy error. */
private class FakeSafDestination(var writable: Boolean = true, var failPublish: Boolean = false) : SafDestination {
    val publishedContent = LinkedHashMap<String, String>()
    val publishCalls = mutableListOf<Pair<String, String>>()
    val deletedFolders = mutableListOf<String>()
    override fun isWritable(treeUri: String): Boolean = writable
    override fun publish(treeUri: String, folderName: String, files: List<File>): SafPublishResult? {
        publishCalls.add(treeUri to folderName)
        if (failPublish) return null
        val uris = LinkedHashMap<String, String>()
        files.forEach { file ->
            val uri = "content://saf/tree/$folderName/document/${file.name}"
            publishedContent[uri] = file.readText()
            uris[file.name] = uri
        }
        return SafPublishResult("content://saf/tree/$folderName", uris)
    }
    override fun deleteFolder(folderUri: String) {
        deletedFolders.add(folderUri)
    }
}

class DownloadItemManagerTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var repository: FakeRepository
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = File.createTempFile("download-manager-test", "").apply {
            delete()
            mkdirs()
        }
        repository = FakeRepository()
        client = OkHttpClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun manager(
        token: String? = "token-1",
        connectivity: ConnectivityPolicy = ConnectivityPolicy { true },
        diskSpace: DiskSpacePolicy = DiskSpacePolicy { true },
        refreshToken: (String) -> String? = { token },
        tokenProvider: ((String) -> String?)? = null,
        listener: DownloadEventListener = DownloadEventListener.NOOP,
        maxConcurrentParts: Int = DownloadItemManager.MAX_CONCURRENT_PARTS,
        saf: SafDestination? = null
    ) = DownloadItemManager(
        repository = repository,
        httpClient = client,
        tokenProvider = tokenProvider ?: { token },
        refreshToken = refreshToken,
        connectivity = connectivity,
        diskSpace = diskSpace,
        safDestination = saf,
        listener = listener,
        scope = CoroutineScope(SupervisorJob()),
        maxConcurrentParts = maxConcurrentParts
    )

    private fun completedPart(id: String): DownloadItemPart {
        val final = File(tempDir, "final/$id.mp3").apply {
            parentFile?.mkdirs()
            writeText("audio")
        }
        return part(id, contentLength = 5L, state = "complete").copy(completed = true, bytesDownloaded = 5L, finalDestinationPath = final.absolutePath)
    }

    private fun part(id: String, existingBytes: Long = 0L, contentLength: Long = -1L, state: String = "queued"): DownloadItemPart {
        val staging = File(tempDir, "$id.mp3.part")
        if (existingBytes > 0L) staging.writeBytes(ByteArray(existingBytes.toInt()) { 1 })
        return DownloadItemPart(
            id = id,
            downloadItemId = "item-1",
            trackIndex = 0,
            filename = "$id.mp3",
            serverPath = "/track/$id",
            finalDestinationPath = File(tempDir, "final/$id.mp3").absolutePath,
            stagingPath = staging.absolutePath,
            bytesDownloaded = existingBytes,
            contentLength = contentLength,
            state = state
        )
    }

    private fun item(vararg parts: DownloadItemPart) = DownloadItem(
        id = "item-1",
        libraryItemId = "lib-1",
        title = "Test Book",
        serverConnectionId = "conn-1",
        serverUrl = server.url("/").toString().trimEnd('/'),
        parts = parts.toMutableList()
    )

    @Test
    fun interruptedPartResumesFromPersistedByteOffset() = runTest {
        val remaining = "REST-OF-BODY"
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 1024-${1024 + remaining.length - 1}/${1024 + remaining.length}")
                .setBody(remaining)
        )
        val p = part("p1", existingBytes = 1024L, contentLength = (1024 + remaining.length).toLong())
        repository.save(item(p))

        val manager = manager()
        manager.restoreQueue()
        manager.awaitIdle()

        val request = server.takeRequest()
        assertEquals("bytes=1024-", request.getHeader("Range"))
        assertEquals("complete", manager.item("item-1")?.parts?.first { it.id == "p1" }?.state)
    }

    @Test
    fun unauthorizedResponseRefreshesTokenAndRetries() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(200).setBody("full-body"))
        val p = part("p1", contentLength = "full-body".length.toLong())

        val manager = manager(token = "stale", refreshToken = { "fresh" })
        manager.enqueue(item(p))
        manager.awaitIdle()

        assertEquals(2, server.requestCount)
        assertEquals("Bearer stale", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer fresh", server.takeRequest().getHeader("Authorization"))
        assertEquals("complete", manager.item("item-1")?.parts?.first()?.state)
    }

    @Test
    fun repeatedUnauthorizedFailsAfterOneRefreshAttempt() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val p = part("p1", contentLength = 10L)

        val manager = manager(token = "stale", refreshToken = { "still-stale" })
        manager.enqueue(item(p))
        manager.awaitIdle()

        assertEquals("failed", manager.item("item-1")?.parts?.first()?.state)
        assertEquals("Authentication failed", manager.item("item-1")?.error)
    }

    @Test
    fun byteCountMismatchIsDetectedAndFailsThePart() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("short"))
        val p = part("p1", contentLength = 999L)

        val manager = manager()
        manager.enqueue(item(p))
        manager.awaitIdle()

        val updated = manager.item("item-1")?.parts?.first()
        assertEquals("failed", updated?.state)
        assertTrue(updated?.let { manager.item("item-1")?.error }?.contains("Byte count mismatch") == true)
    }

    @Test
    fun processRestoreReloadsPersistedQueueAndResumesTransfers() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val p = part("p1", contentLength = "hello".length.toLong())
        repository.save(item(p))

        val manager = manager()
        manager.restoreQueue()
        manager.awaitIdle()

        assertEquals("complete", repository.items["item-1"]?.parts?.first()?.state)
        assertEquals(1, repository.localItems.size)
        assertEquals("lib-1", repository.localItems.first().libraryItemId)
    }

    @Test
    fun cancelStopsTransferAndDeletesStagingFile() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("body").setBodyDelay(2, java.util.concurrent.TimeUnit.SECONDS))
        val p = part("p1", contentLength = 4L)
        val stagingFile = File(p.stagingPath)

        val manager = manager()
        manager.enqueue(item(p))
        manager.cancel("item-1")

        assertFalse(stagingFile.exists())
        assertEquals(null, manager.item("item-1"))
        assertTrue(repository.downloads().isEmpty())
    }

    @Test
    fun diskExhaustionBeforeStartWaitsForSpaceInsteadOfFailing() = runTest {
        val p = part("p1", contentLength = 10L)
        val manager = manager(diskSpace = DiskSpacePolicy { false })
        manager.enqueue(item(p))
        manager.awaitIdle()

        assertEquals("waiting_for_space", manager.item("item-1")?.parts?.first()?.state)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun wifiOnlyPolicyGatesTransferInsteadOfFailing() = runTest {
        val p = part("p1", contentLength = 10L)
        val manager = manager(connectivity = ConnectivityPolicy { false })
        manager.enqueue(item(p))
        manager.awaitIdle()

        assertEquals("waiting_for_network", manager.item("item-1")?.parts?.first()?.state)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun completionRenamesStagingFileIntoFinalDestination() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("final-bytes"))
        val p = part("p1", contentLength = "final-bytes".length.toLong())
        val stagingFile = File(p.stagingPath)
        val finalFile = File(p.finalDestinationPath)

        val manager = manager()
        manager.enqueue(item(p))
        manager.awaitIdle()

        assertFalse(stagingFile.exists())
        assertTrue(finalFile.exists())
        assertEquals("final-bytes", finalFile.readText())
    }

    // ---- Fix 1: deleted books must not resurrect ----

    @Test
    fun restoreSkipsAllCompletedRowWithNoLocalItem() = runTest {
        repository.save(item(completedPart("p1")).also { it.state = "complete" })

        val manager = manager()
        manager.restoreQueue()
        manager.awaitIdle()

        assertEquals(null, manager.item("item-1"))
        assertTrue("stale row must be dropped from the persisted queue", repository.items.isEmpty())
        assertTrue("restore must not re-register a book with no files", repository.localItems.isEmpty())
    }

    @Test
    fun restoreKeepsCompletedRowThatHasALocalItemWithoutFinishingItTwice() = runTest {
        repository.save(item(completedPart("p1")).also { it.state = "complete" })
        repository.saveLocalItem(LocalLibraryItem("lib-1", "conn-1", tempDir.absolutePath, "{}", 1L))
        var completeEvents = 0

        val manager = manager(listener = object : DownloadEventListener {
            override fun onItemComplete(item: DownloadItem) {
                completeEvents++
            }
        })
        manager.restoreQueue()
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        assertEquals(0, completeEvents)
        assertEquals(1, repository.localItems.size)
    }

    @Test
    fun restoreStillFinishesAnItemInterruptedBetweenLastPartAndLocalRow() = runTest {
        // Every file landed but the process died before finishItem ran: state is not "complete".
        repository.save(item(completedPart("p1")))

        val manager = manager()
        manager.restoreQueue()
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        assertEquals(1, repository.localItems.size)
    }

    @Test
    fun removeDownloadedThenRestartDoesNotResurrectAndRedownloadWorks() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val first = part("p1", contentLength = 5L)
        val manager = manager()
        manager.enqueue(item(first))
        manager.awaitIdle()
        assertEquals(1, repository.localItems.size)
        assertTrue(File(first.finalDestinationPath).exists())

        manager.removeDownloaded("lib-1")

        assertEquals(null, manager.item("item-1"))
        assertTrue(repository.items.isEmpty())
        assertTrue(repository.localItems.isEmpty())
        assertFalse(File(first.finalDestinationPath).exists())

        // "Restart": a fresh manager over the same persisted state sees nothing to restore.
        val restarted = manager()
        restarted.restoreQueue()
        restarted.awaitIdle()
        assertEquals(null, restarted.item("item-1"))
        assertTrue(repository.localItems.isEmpty())

        // Re-download of the same id is no longer blocked by a stale queue entry.
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        restarted.enqueue(item(part("p1", contentLength = 5L)))
        restarted.awaitIdle()
        assertEquals("complete", restarted.item("item-1")?.state)
        assertEquals(1, repository.localItems.size)
    }

    @Test
    fun enqueueOverACompletedRowStartsOver() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val manager = manager()
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()

        server.enqueue(MockResponse().setResponseCode(200).setBody("again"))
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()

        assertEquals(2, server.requestCount)
        assertEquals("complete", manager.item("item-1")?.state)
    }

    // ---- Fix 4: resume of a failed item ----

    @Test
    fun resumeRequeuesAFailedPartAndClearsTheFailure() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val manager = manager()
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()
        assertEquals("failed", manager.item("item-1")?.state)
        assertTrue(manager.item("item-1")?.terminalFailureAt != null)

        manager.resume("item-1")
        manager.awaitIdle()

        val resumed = manager.item("item-1")!!
        assertEquals("complete", resumed.state)
        assertEquals(null, resumed.error)
        assertEquals(null, resumed.terminalFailureAt)
        assertEquals(1, repository.localItems.size)
    }

    // ---- Fix 5: tokens after a restart ----

    @Test
    fun noTokenFailsFastWithoutSendingABearerlessRequest() = runTest {
        val manager = manager(tokenProvider = { null })
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()

        assertEquals(0, server.requestCount)
        assertEquals("failed", manager.item("item-1")?.state)
        assertEquals("Authentication failed", manager.item("item-1")?.error)
    }

    @Test
    fun reEnqueueOfAFailedItemPicksUpTheFreshTokenAndCompletes() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        var token: String? = null
        val manager = manager(tokenProvider = { token }, refreshToken = { token })
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()
        assertEquals("failed", manager.item("item-1")?.state)

        token = "fresh"
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()

        assertEquals("Bearer fresh", server.takeRequest().getHeader("Authorization"))
        assertEquals("complete", manager.item("item-1")?.state)
    }

    @Test
    fun restoredQueueUsesTheTokenProviderNotAPersistedToken() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        repository.save(item(part("p1", contentLength = 5L)))

        val manager = manager(tokenProvider = { "from-vault" })
        manager.restoreQueue()
        manager.awaitIdle()

        assertEquals("Bearer from-vault", server.takeRequest().getHeader("Authorization"))
    }

    // ---- Fix 6: parked parts retry when the network comes back ----

    @Test
    fun retryWaitingRestartsPartsParkedOnTheNetwork() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        var online = false
        val manager = manager(connectivity = ConnectivityPolicy { online })
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()
        assertEquals("waiting_for_network", manager.item("item-1")?.state)

        online = true
        manager.retryWaiting()
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun retryWaitingKeepsPartsParkedWhileStillOffline() = runTest {
        val manager = manager(connectivity = ConnectivityPolicy { false })
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()
        manager.retryWaiting()
        manager.awaitIdle()

        assertEquals("waiting_for_network", manager.item("item-1")?.parts?.first()?.state)
        assertEquals(0, server.requestCount)
    }

    // ---- Fix 7: progress during a transfer ----

    @Test
    fun progressIsEmittedWhileAPartIsStillTransferring() = runTest {
        val body = ByteArray(200_000) { 7 }
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(body)))
        val seen = java.util.Collections.synchronizedList(mutableListOf<Triple<String, Long, Long>>())
        val manager = manager(listener = object : DownloadEventListener {
            override fun onItemUpdated(item: DownloadItem) {
                seen.add(Triple(item.state, item.bytesDownloaded, item.totalBytes))
            }
        })
        // contentLength unknown up front: the percentage must come from the response header.
        manager.enqueue(item(part("p1")))
        manager.awaitIdle()

        assertTrue(
            "expected a running update with a known total before completion, saw $seen",
            seen.any { (state, bytes, total) -> state == "running" && bytes > 0L && total == body.size.toLong() }
        )
    }

    // ---- Fix 8: concurrency cap, size verification ----

    @Test
    fun concurrentPartTransfersAreCapped() = runTest {
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val peak = java.util.concurrent.atomic.AtomicInteger(0)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                Thread.sleep(150)
                active.decrementAndGet()
                return MockResponse().setResponseCode(200).setBody("hello")
            }
        }
        val parts = (1..6).map { part("p$it", contentLength = 5L) }.toTypedArray()
        val manager = manager(maxConcurrentParts = 2)
        manager.enqueue(item(*parts))
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        assertTrue("peak concurrency ${peak.get()} exceeded the cap", peak.get() <= 2)
    }

    @Test
    fun responseWithNoSizeAnywhereCompletesButStaysMarkedUnverified() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setChunkedBody("chunked-body", 4))
        val manager = manager()
        manager.enqueue(item(part("p1")))
        manager.awaitIdle()

        val done = manager.item("item-1")!!
        assertEquals("complete", done.state)
        assertEquals("part keeps contentLength -1 so the lack of a check stays explicit", -1L, done.parts.first().contentLength)
        assertTrue(repository.localItems.first().manifestJson.contains("\"sizeVerified\":false"))
        assertEquals(done.bytesDownloaded, done.totalBytes)
    }

    // ---- Offline presentation metadata + cover ----

    private fun richItem(p: DownloadItemPart) = item(p).apply {
        author = "Andy Weir"
        narrator = "Ray Porter"
        duration = 3600.0
        coverServerPath = "/api/items/lib-1/cover"
        chaptersJson = "[{\"id\":0,\"start\":0,\"end\":1800,\"title\":\"One\"}]"
    }

    @Test
    fun finishedBookStoresCoverAndRecordsMetadataInTheManifest() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody("PNGDATA"))
        val p = part("p1", contentLength = 5L).copy(duration = 3600.0)

        val manager = manager()
        manager.enqueue(richItem(p))
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        server.takeRequest()
        val coverRequest = server.takeRequest()
        assertEquals("/api/items/lib-1/cover", coverRequest.path)
        assertEquals("Bearer token-1", coverRequest.getHeader("Authorization"))

        val cover = File(File(p.finalDestinationPath).parentFile, "cover.png")
        assertTrue(cover.isFile)
        val manifest = org.json.JSONObject(repository.localItems.single().manifestJson)
        assertEquals("Andy Weir", manifest.getString("author"))
        assertEquals("Ray Porter", manifest.getString("narrator"))
        assertEquals(3600.0, manifest.getDouble("duration"), 0.0)
        assertEquals(cover.absolutePath, manifest.getString("coverPath"))
        assertEquals("One", manifest.getJSONArray("chapters").getJSONObject(0).getString("title"))
        assertEquals(3600.0, manifest.getJSONArray("tracks").getJSONObject(0).getDouble("duration"), 0.0)
    }

    @Test
    fun failedCoverDownloadDoesNotFailOrDelayTheBook() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(404))
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(richItem(p))
        manager.awaitIdle()

        val done = manager.item("item-1")!!
        assertEquals("complete", done.state)
        assertEquals(null, done.error)
        assertTrue(File(p.finalDestinationPath).isFile)
        val manifest = org.json.JSONObject(repository.localItems.single().manifestJson)
        assertFalse(manifest.has("coverPath"))
        assertEquals("Andy Weir", manifest.getString("author"))
    }

    @Test
    fun nonImageCoverResponseIsIgnored() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("<html>login</html>"))
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(richItem(p))
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        assertEquals(0, File(p.finalDestinationPath).parentFile!!.listFiles { f -> f.name.startsWith("cover") }!!.size)
    }

    @Test
    fun itemWithoutMetadataWritesTheOldManifestShapeAndMakesNoCoverRequest() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val manager = manager()
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()

        assertEquals(1, server.requestCount)
        val manifest = org.json.JSONObject(repository.localItems.single().manifestJson)
        listOf("author", "narrator", "duration", "coverPath", "chapters").forEach { assertFalse(it, manifest.has(it)) }
        assertEquals("lib-1", manifest.getString("libraryItemId"))
        assertEquals(1, manifest.getJSONArray("tracks").length())
    }

    @Test
    fun removingADownloadedBookDeletesItsCoverToo() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "image/jpeg").setBody("JPG"))
        val p = part("p1", contentLength = 5L)
        val manager = manager()
        manager.enqueue(richItem(p))
        manager.awaitIdle()
        val cover = File(File(p.finalDestinationPath).parentFile, "cover.jpg")
        assertTrue(cover.isFile)

        manager.removeDownloaded("lib-1")

        assertFalse(cover.exists())
        assertFalse(File(p.finalDestinationPath).exists())
        assertTrue(repository.localItems.isEmpty())
    }

    // ---- Offline ebook ----

    private fun ebookItem(p: DownloadItemPart) = item(p).apply { ebookServerPath = "/api/items/lib-1/ebook" }

    @Test
    fun ebookIsFetchedAfterTheAudioAndRecordedInTheManifest() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/epub+zip").setBody("EPUBDATA"))
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(ebookItem(p))
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        server.takeRequest()
        val ebookRequest = server.takeRequest()
        assertEquals("/api/items/lib-1/ebook", ebookRequest.path)
        assertEquals("Bearer token-1", ebookRequest.getHeader("Authorization"))

        val ebook = File(File(p.finalDestinationPath).parentFile, "ebook.epub")
        assertTrue(ebook.isFile)
        assertEquals("EPUBDATA", ebook.readText())
        val manifest = org.json.JSONObject(repository.localItems.single().manifestJson)
        assertEquals(ebook.absolutePath, manifest.getString("ebookPath"))
        assertEquals(ebook.absolutePath, manager.item("item-1")?.ebookPath)
    }

    @Test
    fun ebookExtensionFallsBackToTheContentDispositionFilename() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/octet-stream")
                .setHeader("Content-Disposition", "attachment; filename=\"Book.AZW3\"").setBody("BOOK")
        )
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(ebookItem(p))
        manager.awaitIdle()

        assertTrue(File(File(p.finalDestinationPath).parentFile, "ebook.azw3").isFile)
    }

    @Test
    fun failedEbookDownloadDoesNotFailOrDelayTheBook() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(404))
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(ebookItem(p))
        manager.awaitIdle()

        val done = manager.item("item-1")!!
        assertEquals("complete", done.state)
        assertEquals(null, done.error)
        assertEquals(null, done.ebookPath)
        assertTrue(File(p.finalDestinationPath).isFile)
        assertFalse(org.json.JSONObject(repository.localItems.single().manifestJson).has("ebookPath"))
        assertEquals(0, File(p.finalDestinationPath).parentFile!!.listFiles { f -> f.name.startsWith("ebook") }!!.size)
    }

    @Test
    fun nonEbookResponseIsIgnored() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("<html>login</html>"))
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(ebookItem(p))
        manager.awaitIdle()

        assertEquals("complete", manager.item("item-1")?.state)
        assertEquals(0, File(p.finalDestinationPath).parentFile!!.listFiles { f -> f.name.startsWith("ebook") }!!.size)
    }

    @Test
    fun coverAndEbookAreBothFetchedWhenBothArePresent() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "image/png").setBody("PNGDATA"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/pdf").setBody("PDFDATA"))
        val p = part("p1", contentLength = 5L)

        val manager = manager()
        manager.enqueue(richItem(p).apply { ebookServerPath = "/api/items/lib-1/ebook" })
        manager.awaitIdle()

        val folder = File(p.finalDestinationPath).parentFile!!
        assertTrue(File(folder, "cover.png").isFile)
        assertTrue(File(folder, "ebook.pdf").isFile)
        val manifest = org.json.JSONObject(repository.localItems.single().manifestJson)
        assertTrue(manifest.has("coverPath"))
        assertTrue(manifest.has("ebookPath"))
    }

    @Test
    fun removingADownloadedBookDeletesItsEbookToo() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/epub+zip").setBody("EPUBDATA"))
        val p = part("p1", contentLength = 5L)
        val manager = manager()
        manager.enqueue(ebookItem(p))
        manager.awaitIdle()
        val ebook = File(File(p.finalDestinationPath).parentFile, "ebook.epub")
        assertTrue(ebook.isFile)

        manager.removeDownloaded("lib-1")

        assertFalse(ebook.exists())
        assertFalse(File(p.finalDestinationPath).exists())
        assertTrue(repository.localItems.isEmpty())
    }

    @Test
    fun itemWithoutEbookPathMakesNoEbookRequest() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val manager = manager()
        manager.enqueue(item(part("p1", contentLength = 5L)))
        manager.awaitIdle()

        assertEquals(1, server.requestCount)
        assertFalse(org.json.JSONObject(repository.localItems.single().manifestJson).has("ebookPath"))
    }

    // ---- A cancel must stay cancelled, including across a process restart ----

    /**
     * Regression: a cancelled download resumed itself on the next app launch and ran to completion
     * (a 19h book, ~547 MB, on 2026-11-24 -- cancelled at 21:38:57, complete at 21:47:29 after a
     * relaunch).
     *
     * `cancel()` removes the persisted row, but the transfer coroutine it just cancelled is
     * blocking inside OkHttp's read loop and does not notice immediately: it still has the chunk
     * it read before the socket was closed, writes it, and calls `onProgress` -> `persistThrottled`
     * -> `repository.save(item)`. Because `DbManager.saveDownload` is a read-modify-write that
     * re-adds the row, that single late persist re-creates it. `cancelledIds` lives only in this
     * process, so the next `restoreQueue()` has no memory of the cancel and resumes the transfer.
     *
     * The disk-space policy is the synchronisation seam here: `InternalDownloadManager` polls it
     * between chunks, which is exactly the point in the write loop where a real cancel lands.
     */
    @Test
    fun aCancelThatRacesAnInFlightProgressPersistStaysCancelledAcrossARestart() = runTest {
        val dbDir = File(tempDir, "db")
        val realRepository = DbManagerDownloadRepository(DbManager(dbDir))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(ByteArray(1024 * 1024))))

        val p = part("p1", contentLength = (1024 * 1024).toLong())
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val chunkPolls = java.util.concurrent.atomic.AtomicInteger(0)
        val managerRef = java.util.concurrent.atomic.AtomicReference<DownloadItemManager>()
        val diskSpace = DiskSpacePolicy {
            // Poll 1 is `transferPartOnce`'s pre-flight check; later polls are between chunks.
            if (chunkPolls.incrementAndGet() == 4) {
                Thread {
                    managerRef.get().cancel("item-1")
                    cancelled.countDown()
                }.start()
                cancelled.await(10, java.util.concurrent.TimeUnit.SECONDS)
                // Let the progress-persist throttle expire so the next `onProgress` really writes,
                // making the (otherwise ~millisecond-wide) field race deterministic.
                Thread.sleep(700)
            }
            true
        }
        // The manager's own scope, so the test can join the transfer coroutine: `awaitIdle()` is
        // useless here because `cancel()` drops the job from `jobs` while it is still running.
        val transferScope = CoroutineScope(SupervisorJob())
        val manager = DownloadItemManager(
            repository = realRepository,
            httpClient = client,
            tokenProvider = { "token-1" },
            refreshToken = { "token-1" },
            diskSpace = diskSpace,
            scope = transferScope
        )
        managerRef.set(manager)

        manager.enqueue(item(p))
        cancelled.await(10, java.util.concurrent.TimeUnit.SECONDS)
        transferScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }

        assertTrue("a cancelled item must leave no persisted queue row", realRepository.downloads().isEmpty())
        assertFalse("a cancelled item must leave no staging file", File(p.stagingPath).exists())

        // The user-visible consequence: a fresh process (empty `cancelledIds`) must not pick the
        // transfer back up. Nothing more is enqueued on the server, so a resumed transfer would
        // fail the request-count assertion even if the row somehow survived.
        val requestsBeforeRestart = server.requestCount
        val restarted = DownloadItemManager(
            repository = realRepository,
            httpClient = client,
            tokenProvider = { "token-1" },
            refreshToken = { "token-1" },
            scope = CoroutineScope(SupervisorJob())
        )
        restarted.restoreQueue()
        restarted.awaitIdle()

        assertTrue("a relaunch must not resurrect a cancelled download", restarted.listQueue().isEmpty())
        assertEquals("a relaunch must not re-request a cancelled download", requestsBeforeRestart, server.requestCount)
        assertFalse(File(p.finalDestinationPath).exists())
    }

    private fun callToTrack() = client.newCall(okhttp3.Request.Builder().url(server.url("/track/p1")).build())

    /**
     * The registration window `cancel()` cannot close on its own: a call born after `cancel()` read
     * `activeCalls` is in nobody's reach, and the coroutine is inside `transferPart`'s prologue with
     * no suspend point, so `Job.cancel()` does not stop it either -- it would stream the whole book.
     * Driven through `registerCall` directly because no path through `enqueue` can land a cancel in
     * that window deterministically.
     */
    @Test
    fun aCallCreatedAfterACancelIsAbortedAtRegistration() {
        val manager = manager()
        val p = part("p1")
        manager.cancel("item-1")
        val call = callToTrack()

        manager.registerCall("item-1", p, call)

        assertTrue("a call created after cancel() must be aborted at registration", call.isCanceled())
    }

    @Test
    fun aCallCreatedAfterAPauseIsAbortedAtRegistration() {
        val call = callToTrack()
        manager().registerCall("item-1", part("p1", state = "paused"), call)
        assertTrue("a call created after pause() must be aborted at registration", call.isCanceled())
    }

    @Test
    fun aCallForALiveTransferIsLeftAlone() {
        val call = callToTrack()
        manager().registerCall("item-1", part("p1", state = "running"), call)
        assertFalse("a live transfer's call must not be cancelled", call.isCanceled())
    }

    /**
     * What a cancel actually costs: the bytes still pulled off the socket after the user says stop.
     * The body is throttled so draining it takes seconds, far longer than an abort should -- if
     * `Call.cancel()` ever stops reaching the in-flight call, this test drains all 8 MB and fails.
     */
    @Test
    fun cancellingAnInFlightTransferStopsThePullInsteadOfDrainingTheBody() = runTest {
        val totalBytes = 8 * 1024 * 1024
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(ByteArray(totalBytes)))
                // ~1.6 MB/s: the whole body needs ~5 s.
                .throttleBody((64 * 1024).toLong(), 40, java.util.concurrent.TimeUnit.MILLISECONDS)
        )
        val p = part("p1", contentLength = totalBytes.toLong())
        val underway = java.util.concurrent.CountDownLatch(1)
        // Latched from the listener (called on the transfer thread) rather than polling the part's
        // plain `bytesDownloaded` field from here, which has no cross-thread visibility guarantee.
        val listener = object : DownloadEventListener {
            override fun onItemUpdated(item: DownloadItem) {
                if (item.bytesDownloaded >= 1024 * 1024) underway.countDown()
            }
        }
        val transferScope = CoroutineScope(SupervisorJob())
        val manager = DownloadItemManager(
            repository = repository,
            httpClient = client,
            tokenProvider = { "token-1" },
            refreshToken = { "token-1" },
            listener = listener,
            scope = transferScope
        )

        manager.enqueue(item(p))
        assertTrue("the transfer never got going", underway.await(20, java.util.concurrent.TimeUnit.SECONDS))
        manager.cancel("item-1")
        // `cancel()` drops the job from `jobs` while it is still running, so `awaitIdle()` would
        // return immediately; join the scope's children instead.
        transferScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }

        // `onProgress` keeps writing this after the cancel, so it is the total actually pulled.
        // The join above is the happens-before edge that makes it safe to read here.
        assertTrue(
            "a cancel must stop the pull, not drain the body: got ${p.bytesDownloaded} of $totalBytes bytes",
            p.bytesDownloaded < 3 * 1024 * 1024
        )
        assertFalse("a cancelled transfer must leave no staging file", File(p.stagingPath).exists())
        assertTrue("a cancelled transfer must leave no persisted row", repository.downloads().isEmpty())
    }

    // ---- SAF download destination (WI-3940 t2200) ----

    private fun safItem(p: DownloadItemPart) = item(p).apply {
        ebookServerPath = "/api/items/lib-1/ebook"
        safTreeUri = "content://saf/tree/chosen"
    }

    private fun enqueueSafBook(manager: DownloadItemManager, p: DownloadItemPart) {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/epub+zip").setBody("EPUBDATA"))
        manager.enqueue(safItem(p))
    }

    @Test
    fun safDestinationReceivesAudioAndEbookAndThePlayerManifestPointsAtThem() = runTest {
        val saf = FakeSafDestination()
        val p = part("p1", contentLength = 5L)
        val manager = manager(saf = saf)
        enqueueSafBook(manager, p)
        manager.awaitIdle()

        assertEquals(listOf("content://saf/tree/chosen" to "lib-1"), saf.publishCalls)
        val local = repository.localItems.single()
        assertEquals("content://saf/tree/lib-1", local.folderUri)
        val manifest = org.json.JSONObject(local.manifestJson)
        val trackPath = manifest.getJSONArray("tracks").getJSONObject(0).getString("path")
        assertEquals("content://saf/tree/lib-1/document/p1.mp3", trackPath)
        assertEquals("hello", saf.publishedContent[trackPath])
        assertEquals("EPUBDATA", saf.publishedContent[manifest.getString("ebookPath")])
        // The app-private copy is freed once the book lives in the user's folder.
        assertFalse(File(p.finalDestinationPath).exists())
        assertEquals("content://saf/tree/lib-1", repository.items["item-1"]?.safFolderUri)
        assertEquals(null, manager.item("item-1")?.notice)
    }

    @Test
    fun lostSafPermissionFallsBackToAppStorageWithANotice() = runTest {
        val saf = FakeSafDestination(writable = false)
        val p = part("p1", contentLength = 5L)
        val manager = manager(saf = saf)
        enqueueSafBook(manager, p)
        manager.awaitIdle()

        assertTrue("an unwritable tree is never copied to", saf.publishCalls.isEmpty())
        val item = manager.item("item-1")!!
        assertEquals(null, item.safTreeUri)
        assertEquals(DownloadItemManager.SAF_FALLBACK_NOTICE, item.notice)
        assertEquals("complete", item.state)
        assertEquals(File(p.finalDestinationPath).parentFile!!.absolutePath, repository.localItems.single().folderUri)
        assertEquals("hello", File(p.finalDestinationPath).readText())
    }

    @Test
    fun safRequestWithoutADestinationImplementationFallsBackToo() = runTest {
        val p = part("p1", contentLength = 5L)
        val manager = manager(saf = null)
        enqueueSafBook(manager, p)
        manager.awaitIdle()

        assertEquals(DownloadItemManager.SAF_FALLBACK_NOTICE, manager.item("item-1")?.notice)
        assertTrue(File(p.finalDestinationPath).isFile)
    }

    @Test
    fun failedSafCopyKeepsTheBookInAppStorageAndSaysSo() = runTest {
        val saf = FakeSafDestination(failPublish = true)
        val p = part("p1", contentLength = 5L)
        val manager = manager(saf = saf)
        enqueueSafBook(manager, p)
        manager.awaitIdle()

        val item = manager.item("item-1")!!
        assertEquals("complete", item.state)
        assertEquals(DownloadItemManager.SAF_PUBLISH_FAILED_NOTICE, item.notice)
        assertEquals(null, item.safFolderUri)
        assertEquals(File(p.finalDestinationPath).parentFile!!.absolutePath, repository.localItems.single().folderUri)
        assertTrue(File(p.finalDestinationPath).isFile)
    }

    @Test
    fun internalDownloadNeverTouchesTheSafDestination() = runTest {
        val saf = FakeSafDestination()
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        val p = part("p1", contentLength = 5L)
        val manager = manager(saf = saf)
        manager.enqueue(item(p))
        manager.awaitIdle()

        assertTrue(saf.publishCalls.isEmpty())
        assertEquals(null, manager.item("item-1")?.notice)
        assertTrue(File(p.finalDestinationPath).isFile)
    }

    @Test
    fun removingASafBookDeletesItsPublishedFolder() = runTest {
        val saf = FakeSafDestination()
        val p = part("p1", contentLength = 5L)
        val manager = manager(saf = saf)
        enqueueSafBook(manager, p)
        manager.awaitIdle()

        manager.removeDownloaded("lib-1")

        assertEquals(listOf("content://saf/tree/lib-1"), saf.deletedFolders)
        assertTrue(repository.localItems.isEmpty())
    }
}
