package com.xerxes.videodroid

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * Where downloads are written and where the Library scans.
 *
 * Default is the classic Downloads/VideoDroid (MediaStore RELATIVE_PATH
 * DIRECTORY_DOWNLOADS + "/VideoDroid") so existing installs keep the exact old behaviour.
 * When the owner picks a folder with ACTION_OPEN_DOCUMENT_TREE in Settings, the persisted
 * SAF tree URI wins for both the output engine and the Library listing.
 */
object DownloadRoot {

    const val PREFS = "videodroid"
    const val KEY_TREE_URI = "download_tree_uri"
    val DEFAULT_RELATIVE_PATH = Environment.DIRECTORY_DOWNLOADS + "/VideoDroid"
    const val DEFAULT_FOLDER_NAME = "VideoDroid"

    /** Null when the owner never chose a folder: callers fall back to the default path. */
    fun savedTreeUri(ctx: Context): Uri? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun setTreeUri(ctx: Context, uri: Uri?) {
        val ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (uri == null) ed.remove(KEY_TREE_URI) else ed.putString(KEY_TREE_URI, uri.toString())
        ed.apply()
    }

    /** The classic public Downloads/VideoDroid folder on legacy storage. */
    fun defaultDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "VideoDroid",
    )

    /** Readable folder name from a tree document id ("primary:Download/Shows" → "Shows"). */
    fun folderNameFromTreeId(id: String?): String? {
        if (id.isNullOrBlank()) return null
        return id.substringAfterLast(':').substringAfterLast('/').takeIf { it.isNotBlank() }
    }

    /** Label for the Settings row: the chosen folder's name, or the default "VideoDroid". */
    fun folderLabel(ctx: Context): String {
        val uri = savedTreeUri(ctx) ?: return DEFAULT_FOLDER_NAME
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        return folderNameFromTreeId(id) ?: DEFAULT_FOLDER_NAME
    }

    fun treeDocumentUri(treeUri: Uri): Uri = DocumentsContract.buildDocumentUriUsingTree(
        treeUri,
        DocumentsContract.getTreeDocumentId(treeUri),
    )

    fun treeChildrenUri(treeUri: Uri): Uri = DocumentsContract.buildChildDocumentsUriUsingTree(
        treeUri,
        DocumentsContract.getTreeDocumentId(treeUri),
    )
}
