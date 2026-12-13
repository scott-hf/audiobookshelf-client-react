package com.hellofriend.shelfdroid.managers

import java.io.File

/** Result of copying a finished download into the user's chosen SAF folder tree. */
data class SafPublishResult(
    /** `content://` URI of the per-book folder created under the chosen tree. */
    val folderUri: String,
    /** `content://` document URI of each copied file, keyed by its file name. */
    val fileUris: Map<String, String>
)

/**
 * The user-chosen Storage Access Framework download destination, as the download manager sees it
 * (WI-3940 t2200). A seam so [DownloadItemManager]'s decisions (fall back when the grant is lost,
 * publish on completion, delete with the book) are JVM-testable without a real `Context`;
 * `DocumentFileSafDestination` is the Android implementation.
 *
 * Downloads always stream into app-private staging (resumable `.part` files need real file I/O);
 * the finished book is then copied under the chosen tree and playback reads the `content://` URIs
 * (ExoPlayer's default data source handles them).
 */
interface SafDestination {
    /** True when [treeUri] still carries a persisted read+write grant and its root is writable. */
    fun isWritable(treeUri: String): Boolean

    /** Copies [files] into a folder named [folderName] under [treeUri], replacing a previous copy.
     * Returns the created URIs, or null on any failure (a partial copy is removed). */
    fun publish(treeUri: String, folderName: String, files: List<File>): SafPublishResult?

    /** Deletes a folder previously returned in [SafPublishResult.folderUri]; best-effort. */
    fun deleteFolder(folderUri: String)
}
