package com.hellofriend.shelfdroid.plugins

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResult
import androidx.core.content.FileProvider
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.hellofriend.shelfdroid.data.LocalLibraryItem
import com.hellofriend.shelfdroid.device.FolderScanner
import com.hellofriend.shelfdroid.services.DownloadServiceHost
import java.io.File

/**
 * Capacitor bridge implementing the exact TS-side contract
 * `mobile/src/native/absFileSystemPlugin.ts` defines (WI-1496 t800 Task 1):
 * listLocalItems/chooseDownloadFolder/deleteLocalItem. Adapted (not ported verbatim) from the
 * donor app's `plugins/AbsFileSystem.kt`: this milestone drops the `com.anggrayudi.storage`
 * (SimpleStorage) third-party dependency entirely -- `chooseDownloadFolder` uses the plain
 * `androidx.documentfile`/`Intent.ACTION_OPEN_DOCUMENT_TREE` SAF APIs directly, since the donor
 * lib's only real value here (a folder-picker convenience wrapper) isn't worth a new dependency
 * for one call site.
 */
@CapacitorPlugin(name = "AbsFileSystem")
class AbsFileSystem : Plugin() {
    private val dbManager get() = DownloadServiceHost.database(context)

    @PluginMethod
    fun listLocalItems(call: PluginCall) {
        // A catalog row whose audio files are gone or truncated is not "downloaded": hide it so
        // the offline library (and the Download button) reflect what is actually on disk.
        val items = dbManager.localItems().filter { FolderScanner.isLocalItemIntact(it) }
        val arr = JSArray()
        items.forEach { arr.put(localItemJs(it)) }
        val result = JSObject()
        result.put("items", arr)
        call.resolve(result)
    }

    @PluginMethod
    fun deleteLocalItem(call: PluginCall) {
        val libraryItemId = call.getString("libraryItemId") ?: return call.reject("Missing 'libraryItemId'")
        // Also drops the queue rows (memory and downloads.json) so the book is not resurrected
        // by the next restart and can be downloaded again.
        DownloadServiceHost.removeLocal(context, libraryItemId)
        call.resolve()
    }

    /**
     * Launches the OS SAF folder picker and persists a read/write URI permission grant on the
     * chosen tree before resolving -- required so the app can still write into that folder after
     * process death, per the plan's "SAF destinations persist URI permission before queueing"
     * instruction. Untested on this machine (no device/emulator, same class of gap as t700 Tasks
     * 2-4): the `ActivityCallback` round trip only executes with a real Activity result.
     */
    @PluginMethod
    fun chooseDownloadFolder(call: PluginCall) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        startActivityForResult(call, intent, "chooseDownloadFolderResult")
    }

    /** `mobile/src/native/absFileSystemPlugin.ts`'s `Promise<{ folderUri: string } | null>`
     * return type is realized here as an always-resolved JSObject with `folderUri` either a
     * string or JS `null` -- Capacitor's bridge can't marshal a bare top-level `null` through
     * `PluginCall.resolve`, so a cancelled picker resolves `{ folderUri: null }` rather than
     * rejecting; only a genuine platform/activity error rejects. */
    @ActivityCallback
    private fun chooseDownloadFolderResult(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri == null) {
            call.resolve(JSObject().put("folderUri", null))
            return
        }
        persistFolderPermission(uri)
        call.resolve(JSObject().put("folderUri", uri.toString()))
    }

    /**
     * Shares a text file through the Android share sheet (WI-3940, ad-hoc review of the t2100 log
     * export): Android System WebView implements neither `navigator.share({ files })` nor blob-anchor
     * downloads, so `exportLogs.ts` needs this native path to produce a real file on device. The
     * text is written under `cacheDir/shared-text/` (served by the manifest's FileProvider
     * `cache-path`) and offered as `ACTION_SEND` with a read grant. Resolves `{ shared: true }` once
     * the chooser is launched; Android reports no result for a chooser.
     */
    @PluginMethod
    fun shareTextFile(call: PluginCall) {
        val requested = call.getString("fileName")?.takeIf { it.isNotBlank() } ?: return call.reject("Missing 'fileName'")
        val text = call.getString("text") ?: return call.reject("Missing 'text'")
        // Basename only: a path in fileName must never escape the share directory.
        val fileName = File(requested).name
        val title = call.getString("title")?.takeIf { it.isNotBlank() } ?: fileName
        val host = activity ?: return call.reject("No activity to show the share sheet")
        try {
            val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
            // Keep only the newest export; older ones are stale copies of the same ring buffer.
            dir.listFiles()?.filter { it.name != fileName }?.forEach { it.delete() }
            val file = File(dir, fileName)
            file.writeText(text)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = call.getString("mimeType")?.takeIf { it.isNotBlank() } ?: "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                clipData = ClipData.newRawUri(fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            host.startActivity(Intent.createChooser(send, title))
            call.resolve(JSObject().put("shared", true))
        } catch (e: Exception) {
            call.reject("Could not share $fileName: ${e.message}", e)
        }
    }

    private fun persistFolderPermission(uri: Uri) {
        context.contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
    }

    private fun localItemJs(item: LocalLibraryItem): JSObject {
        val obj = JSObject()
        obj.put("libraryItemId", item.libraryItemId)
        obj.put("serverConnectionId", item.serverConnectionId)
        obj.put("folderUri", item.folderUri)
        obj.put("manifestJson", item.manifestJson)
        obj.put("completedAt", item.completedAt)
        return obj
    }

    private companion object {
        /** Subdirectory of `cacheDir` holding the file handed to the share sheet. */
        const val SHARE_DIR = "shared-text"
    }
}
