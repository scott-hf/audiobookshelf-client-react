package com.hellofriend.shelfdroid.managers

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

/**
 * [SafDestination] over `DocumentFile` and the persisted tree grant `AbsFileSystem` takes when the
 * user picks a folder (WI-3940 t2200). Not unit-testable on the JVM (needs a real
 * `ContentResolver`); the manager logic that drives it is tested through a fake [SafDestination].
 */
class DocumentFileSafDestination(context: Context) : SafDestination {
    private val appContext = context.applicationContext

    override fun isWritable(treeUri: String): Boolean = try {
        val uri = Uri.parse(treeUri)
        val granted = appContext.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        granted && DocumentFile.fromTreeUri(appContext, uri)?.let { it.exists() && it.isDirectory && it.canWrite() } == true
    } catch (e: Exception) {
        LOG.log(Level.WARNING, "Could not check the SAF download folder", e)
        false
    }

    override fun publish(treeUri: String, folderName: String, files: List<File>): SafPublishResult? {
        var folder: DocumentFile? = null
        try {
            val root = DocumentFile.fromTreeUri(appContext, Uri.parse(treeUri)) ?: return null
            if (!root.canWrite()) return null
            root.findFile(folderName)?.delete()
            folder = root.createDirectory(folderName) ?: return null
            val uris = LinkedHashMap<String, String>()
            for (file in files) {
                val target = folder.createFile(mimeFor(file.name), file.name) ?: return abort(folder)
                // Providers may rename on collision or to add an extension: keep the real name.
                val out = appContext.contentResolver.openOutputStream(target.uri, "w") ?: return abort(folder)
                out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
                uris[file.name] = target.uri.toString()
            }
            return SafPublishResult(folder.uri.toString(), uris)
        } catch (e: Exception) {
            LOG.log(Level.WARNING, "Copying the download into the SAF folder failed", e)
            folder?.let { runCatching { it.delete() } }
            return null
        }
    }

    override fun deleteFolder(folderUri: String) {
        try {
            // The URI came from createDirectory, so it is a document URI the tree grant covers.
            DocumentFile.fromSingleUri(appContext, Uri.parse(folderUri))?.delete()
        } catch (e: Exception) {
            LOG.log(Level.WARNING, "Could not delete the SAF download folder", e)
        }
    }

    private fun abort(folder: DocumentFile): SafPublishResult? {
        runCatching { folder.delete() }
        return null
    }

    private fun mimeFor(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private companion object {
        val LOG: Logger = Logger.getLogger("DocumentFileSafDestination")
    }
}
