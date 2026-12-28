package com.xerxes.videodroid

import android.app.Activity
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xerxes.videodroid.ui.Insets
import com.xerxes.videodroid.ui.LibraryCopy
import com.xerxes.videodroid.ui.LibraryItem
import com.xerxes.videodroid.ui.LibraryScreen
import com.xerxes.videodroid.ui.LibrarySort
import com.xerxes.videodroid.ui.theme.VideoDroidTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Finished downloads: thumbnail grid/list with a storage bar, sort, duration/size badges,
 * long-press multi-select (share / move / delete) and an optional biometric lock.
 *
 * The screen is Compose ([LibraryScreen]); this Activity owns every side effect. Nothing here
 * deletes anything without an explicit confirmation, and "move" always copies and verifies
 * (byte-for-byte hash) before the source row is removed. While the lock gate is pending, no
 * thumbnail or name is rendered at all.
 */
class LibraryActivity : AppCompatActivity() {

    // Compose state: reload() and the selection actions write these; no adapter, no notifyDataSetChanged.
    private val items = mutableStateOf<List<LibraryItem>>(emptyList())
    private val allItems = mutableStateOf<List<LibraryItem>>(emptyList())
    internal val queryState = mutableStateOf("")
    private val selected = mutableStateOf<Set<Long>>(emptySet())
    internal val sortState = mutableStateOf(LibrarySort.DATE)
    internal val listMode = mutableStateOf(false)
    private val ready = mutableStateOf(false)
    private val storageTextState = mutableStateOf("")
    private val storagePercentState = mutableIntStateOf(0)
    private val lastScanState = mutableStateOf("")

    private var moving = false

    private val movePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val tree = result.data?.data
            if (result.resultCode == Activity.RESULT_OK && tree != null) {
                performMove(tree)
            } else {
                toast("Move cancelled — nothing was changed")
            }
        }

    private val deleteRequest =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                clearSelection()
                reload()
            } else {
                toast("Delete cancelled — nothing was removed")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Screenshot policy comes from SecureScreen (setting-backed, default = allowed).
        SecureScreen.apply(window)
        setContentView(R.layout.activity_library)
        Insets.applyTo(findViewById(R.id.libraryRoot))
        NavHelper.sync(this, R.id.tab_library)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        sortState.value = LibrarySort.fromPref(prefs.getString(KEY_SORT, "date"))
        listMode.value = prefs.getBoolean(KEY_LIST_MODE, false)

        findViewById<ComposeView>(R.id.libraryCompose).setContent {
            VideoDroidTheme {
                LibraryScreen(
                    items = items.value,
                    ready = ready.value,
                    listMode = listMode.value,
                    sort = sortState.value,
                    query = queryState.value,
                    onQuery = { q -> applyQuery(q) },
                    totalCount = allItems.value.size,
                    selectedIds = selected.value,
                    storageText = storageTextState.value,
                    storagePercent = storagePercentState.intValue,
                    lastScanned = lastScanState.value,
                    onRescan = {
                        Haptics.tick(this)
                        reload()
                    },
                    loadThumb = { item, iv -> LibraryThumbLoader.load(this, item.uri, iv) },
                    onOpen = { item -> open(item) },
                    onToggleSelect = { item -> toggleSelection(item) },
                    onSort = { entry -> applySort(entry) },
                    onToggleView = { toggleViewMode() },
                    onFindDuplicates = { scanDuplicates() },
                    onShareSelected = { shareSelected() },
                    onMoveSelected = { pickMoveTarget() },
                    onDeleteSelected = { confirmDeleteSelected() },
                    onClearSelection = { clearSelection() },
                    onGoDownload = { goDownload() },
                )
            }
        }

        updateStorage()
        gateThenLoad()
    }

    override fun onResume() {
        super.onResume()
        NavHelper.sync(this, R.id.tab_library)
        if (ready.value) reload()
    }

    // ---- lock gate ---------------------------------------------------------------

    private fun gateThenLoad() {
        if (!LibraryLock.enabled(this)) {
            ready.value = true
            reload()
            return
        }
        ready.value = false
        LibraryLock.authenticate(
            this,
            onSuccess = {
                ready.value = true
                reload()
            },
            onFail = {
                toast("Library locked")
                finish()
            },
            onNoCredential = {
                // No screen lock on the device: the gate cannot be enforced. Say so and open.
                toast("Set a phone PIN or fingerprint to lock the Library")
                ready.value = true
                reload()
            },
        )
    }

    // ---- listing / sorting --------------------------------------------------------

    private fun reload() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { loadItems() }
            if (isFinishing || isDestroyed) return@launch
            allItems.value = sortItems(loaded)
            publish()
            updateStorage()
            val now = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date())
            lastScanState.value = LibraryCopy.scannedLabel(now)
        }
    }

    /** One place writes [items]: sorted source filtered by the search box. */
    private fun publish() {
        items.value = LibraryCopy.filter(allItems.value, queryState.value) { it.name }
    }

    private fun applyQuery(q: String) {
        queryState.value = q
        publish()
    }

    private fun sortItems(list: List<LibraryItem>): List<LibraryItem> =
        LibraryCopy.sort(list, sortState.value, { it.dateAdded }, { it.size }, { it.name })

    private fun applySort(entry: LibrarySort) {
        sortState.value = entry
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_SORT, entry.pref).apply()
        allItems.value = sortItems(allItems.value)
        publish()
    }

    /** Grid (2 columns) or a single-column list; remembered between launches. */
    private fun toggleViewMode() {
        listMode.value = !listMode.value
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_LIST_MODE, listMode.value).apply()
        Haptics.tick(this)
    }

    private fun open(item: LibraryItem) {
        // Vela when it is installed, otherwise the system player, otherwise share.
        if (PlayerChoice.play(this, item.uri)) return
        shareOne(item.uri)
    }

    private fun goDownload() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    // ---- selection ----------------------------------------------------------------

    private fun toggleSelection(item: LibraryItem) {
        val next = selected.value.toMutableSet()
        if (!next.add(item.id)) next.remove(item.id)
        selected.value = next
    }

    private fun clearSelection() {
        selected.value = emptySet()
    }

    private fun selectedItems(): List<LibraryItem> = items.value.filter { selected.value.contains(it.id) }

    private fun shareSelected() {
        val uris = ArrayList(selectedItems().map { it.uri })
        if (uris.isEmpty()) return
        if (uris.size == 1) return shareOne(uris.first())
        runCatching {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "video/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    "Share ${uris.size} videos",
                ),
            )
        }
    }

    private fun shareOne(uri: Uri) {
        runCatching {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "video/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    "Share",
                ),
            )
        }
    }

    // ---- move ---------------------------------------------------------------------

    /** Copy → verify size → only then remove the original. Never a blind rename. */
    private fun pickMoveTarget() {
        if (selectedItems().isEmpty()) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        }
        runCatching { movePicker.launch(intent) }
            .onFailure { toast("No folder picker available on this device") }
    }

    private fun performMove(treeUri: Uri) {
        val targets = selectedItems()
        if (targets.isEmpty() || moving) return
        Haptics.tick(this)
        moving = true
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle("Moving…")
            .setMessage(Texts.files(targets.size))
            .setCancelable(false)
            .create()
        progress.show().also { d -> SecureScreen.secure(d) }

        lifecycleScope.launch {
            val results = withContext(Dispatchers.IO) {
                targets.map { it to moveOne(treeUri, it) }
            }
            runCatching { progress.dismiss() }
            moving = false
            clearSelection()
            reload()
            val ok = results.count { it.second.isEmpty() }
            val bad = results.size - ok
            val reason = results.firstOrNull { it.second.isNotEmpty() }?.second.orEmpty()
            toast(
                when {
                    bad == 0 -> "Moved $ok file${if (ok == 1) "" else "s"}"
                    ok == 0 && reason.isNotEmpty() -> "Could not move: $reason"
                    ok == 0 -> "Could not move anything — originals untouched"
                    reason.isNotEmpty() -> "Moved $ok, $bad failed — $reason"
                    else -> "Moved $ok, kept $bad (copy not verified)"
                },
            )
        }
    }

    private fun copyThenRemove(treeUri: Uri, item: LibraryItem): Boolean {
        val resolver = contentResolver
        return try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            val mime = resolver.getType(item.uri) ?: "video/mp4"
            // Hash the source first: if we cannot read it, we must not move it.
            val sourceHash = FileDigest.sha256(resolver, item.uri) ?: return false
            val dest = DocumentsContract.createDocument(resolver, parent, mime, item.name)
                ?: return false
            var copied = 0L
            resolver.openInputStream(item.uri)?.use { input ->
                resolver.openOutputStream(dest)?.use { out ->
                    copied = input.copyTo(out)
                }
            }
            if (copied <= 0 || (item.size > 0 && copied != item.size)) {
                runCatching { DocumentsContract.deleteDocument(resolver, dest) }
                return false
            }
            // Stage 5b: identical bytes, not just identical length. A copy that differs by one
            // byte is a corrupt file, and deleting the original then would lose the video.
            val destHash = FileDigest.sha256(resolver, dest)
            if (destHash == null || destHash != sourceHash) {
                runCatching { DocumentsContract.deleteDocument(resolver, dest) }
                toast("Copy did not match the original — nothing was moved")
                return false
            }
            // Verified by hash. Only now touch the original — and if the original cannot be
            // removed, undo the copy instead of leaving a silent duplicate behind.
            val removed = if (isTreeBacked(item.uri)) {
                runCatching { DocumentsContract.deleteDocument(resolver, item.uri) }.getOrDefault(false)
            } else {
                runCatching { resolver.delete(item.uri, null, null) > 0 }.getOrDefault(false)
            }
            if (!removed) {
                runCatching { DocumentsContract.deleteDocument(resolver, dest) }
                return false
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** True when this row is a SAF document under the chosen folder, not a MediaStore row. */
    private fun isTreeBacked(uri: Uri): Boolean =
        DownloadRoot.savedTreeUri(this) != null && DocumentsContract.isDocumentUri(this, uri)

    /** Parent document of a SAF document URI, derived from its document id ("primary:a/b/c"). */
    private fun parentDocumentUriOf(docUri: Uri): Uri? {
        val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: return null
        val parentId = docId.substringBeforeLast('/', "")
        if (parentId.isEmpty() || parentId == docId) return null
        return DocumentsContract.buildDocumentUriUsingTree(docUri, parentId)
    }

    /** The "duplicates" subfolder inside a granted tree, created on first use. */
    private fun ensureDuplicatesDir(treeUri: Uri): Uri? {
        val rootDoc = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val children = DownloadRoot.treeChildrenUri(treeUri)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        runCatching {
            contentResolver.query(children, projection, null, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (c.moveToNext()) {
                    val isDir = c.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                    if (isDir && c.getString(nameCol) == DUPLICATES_DIR_NAME) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(idCol))
                    }
                }
            }
        }
        return runCatching {
            DocumentsContract.createDocument(
                contentResolver,
                rootDoc,
                DocumentsContract.Document.MIME_TYPE_DIR,
                DUPLICATES_DIR_NAME,
            )
        }.getOrNull()
    }

    /**
     * Move one SAF document into [destTree] with DocumentsContract.moveDocument — the provider
     * relocates the file itself. Returns "" on success, else the reason to show. Falls back to
     * copy+hash+delete only when the platform refuses a direct move (different provider), and
     * never leaves a copy behind on failure.
     */
    private fun moveTreeDocument(item: LibraryItem, destTree: Uri): String {
        val destParent = DocumentsContract.buildDocumentUriUsingTree(
            destTree,
            DocumentsContract.getTreeDocumentId(destTree),
        )
        val sourceParent = parentDocumentUriOf(item.uri)
            ?: return "cannot resolve the source folder"
        return try {
            val moved = DocumentsContract.moveDocument(contentResolver, item.uri, sourceParent, destParent)
            if (moved == null) "the provider refused the move" else ""
        } catch (se: SecurityException) {
            "not permitted to move in the chosen folder"
        } catch (t: Throwable) {
            if (copyThenRemove(destTree, item)) "" else "copy failed"
        }
    }

    /** Move a row into the picked folder; "" on success, else a short reason. */
    private fun moveOne(destTree: Uri, item: LibraryItem): String = when {
        isTreeBacked(item.uri) -> moveTreeDocument(item, destTree)
        copyThenRemove(destTree, item) -> ""
        else -> "copy not verified"
    }

    // ---- delete -------------------------------------------------------------------

    private fun confirmDeleteSelected() {
        val targets = selectedItems()
        if (targets.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete ${Texts.videos(targets.size)}?")
            .setMessage("This removes the file from your phone. It cannot be undone.")
            .setNegativeButton("Keep", null)
            .setPositiveButton("Delete") { _, _ ->
                Haptics.thud(this)
                deleteItems(targets)
            }
            .show()
            .also { d -> SecureScreen.secure(d) }
    }

    private fun deleteItems(targets: List<LibraryItem>) {
        // SAF rows go straight to DocumentsContract.deleteDocument; MediaStore rows keep the
        // system consent flow. Mixing the two in one createDeleteRequest silently did nothing
        // for the SAF rows.
        val treeTargets = targets.filter { isTreeBacked(it.uri) }
        val mediaTargets = targets.filterNot { isTreeBacked(it.uri) }
        if (treeTargets.isNotEmpty()) {
            var deleted = 0
            var refused = 0
            treeTargets.forEach { t ->
                val ok = runCatching { DocumentsContract.deleteDocument(contentResolver, t.uri) }
                    .getOrDefault(false)
                if (ok) deleted++ else refused++
            }
            when {
                refused == 0 -> toast("Deleted $deleted file${if (deleted == 1) "" else "s"}")
                deleted == 0 -> toast("Not permitted to delete in the chosen folder — re-pick the folder in Settings")
                else -> toast("Deleted $deleted, not permitted to delete $refused")
            }
            if (mediaTargets.isEmpty()) {
                clearSelection()
                reload()
                return
            }
        }
        val uris = mediaTargets.map { it.uri }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // The system shows its own confirmation for media deletes; two gates, not one.
            runCatching {
                val pi: PendingIntent = MediaStore.createDeleteRequest(contentResolver, uris)
                deleteRequest.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            }.onFailure {
                // Fall back to a direct delete if the system request is unavailable.
                directDelete(uris)
            }
        } else {
            directDelete(uris)
        }
    }

    /**
     * Delete for Android 7-10 (and the fallback path everywhere).
     *
     * Only ever reached from [confirmDeleteSelected] — the confirmation dialog is the gate,
     * and Android 10 can still ask for its own consent through RecoverableSecurityException,
     * so that intent is launched rather than being swallowed as a silent failure.
     */
    private fun directDelete(uris: List<Uri>) {
        var ok = 0
        var consent: IntentSender? = null
        uris.forEach { uri ->
            try {
                if (contentResolver.delete(uri, null, null) > 0) ok++
            } catch (se: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val recoverable = se as? android.app.RecoverableSecurityException
                    consent = recoverable?.userAction?.actionIntent?.intentSender ?: consent
                }
            } catch (t: Throwable) {
                // Leave the row alone; the count below reports only real deletions.
            }
        }
        if (consent != null) {
            runCatching {
                deleteRequest.launch(IntentSenderRequest.Builder(consent).build())
            }.onFailure { toast("Android needs you to confirm this delete in Files") }
            return
        }
        toast("Deleted $ok of ${uris.size}")
        clearSelection()
        reload()
    }

    // ---- duplicates ----------------------------------------------------------------

    private fun scanDuplicates() {
        val byId = items.value.associateBy { it.id.toString() }
        val entries = items.value.map { DuplicateScan.Entry(it.id.toString(), it.name) }
        val groups = DuplicateScan.duplicates(entries)

        if (groups.isEmpty()) {
            toast("No duplicate videos found")
            return
        }

        val extras = DuplicateScan.extras(groups)
        val preview = groups.take(3).joinToString("\n") { g ->
            "• " + byId[g.first().id]?.name.orEmpty().take(40) + "  (+${g.size - 1})"
        }
        val more = if (groups.size > 3) "\n…and ${groups.size - 3} more" else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("${Texts.duplicates(extras.size)} found")
            .setMessage(
                "$preview$more\n\nMove the extra copies to Downloads/VideoDroid/duplicates? " +
                    "Nothing is deleted.",
            )
            .setNegativeButton("Keep all", null)
            .setPositiveButton("Move extras") { _, _ -> quarantine(extras) }
            .show()
            .also { d -> SecureScreen.secure(d) }
    }

    private fun quarantine(extras: List<DuplicateScan.Entry>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast("Needs Android 10 or newer")
            return
        }
        if (moving) return
        moving = true

        val progress = MaterialAlertDialogBuilder(this)
            .setTitle("Moving duplicates…")
            .setMessage(Texts.files(extras.size))
            .setCancelable(false)
            .create()
        progress.show().also { d -> SecureScreen.secure(d) }

        lifecycleScope.launch {
            val byId = items.value.associateBy { it.id.toString() }
            val targets = extras.mapNotNull { byId[it.id] }
            val movedTo = withContext(Dispatchers.IO) { moveExtras(targets) }
            runCatching { progress.dismiss() }
            moving = false
            reload()
            val (moved, failed) = movedTo
            toast(
                when {
                    moved == 0 ->
                        "Could not move any duplicates — nothing was deleted. Use Files → Downloads/VideoDroid."
                    failed == 0 -> "Moved $moved duplicate${if (moved == 1) "" else "s"} to VideoDroid/duplicates"
                    else -> "Moved $moved, could not move $failed (nothing deleted)"
                },
            )
        }
    }

    private fun moveExtras(targets: List<LibraryItem>): Pair<Int, Int> {
        var moved = 0
        var failed = 0
        val tree = DownloadRoot.savedTreeUri(this)
        if (tree != null) {
            // Tree-backed library: quarantine with DocumentsContract.moveDocument into the
            // "duplicates" folder inside the granted tree. The MediaStore RELATIVE_PATH
            // update does nothing for SAF rows.
            val destDir = ensureDuplicatesDir(tree) ?: return 0 to targets.size
            for (t in targets) {
                val sourceParent = parentDocumentUriOf(t.uri)
                val ok = if (sourceParent == null) {
                    false
                } else {
                    runCatching {
                        DocumentsContract.moveDocument(contentResolver, t.uri, sourceParent, destDir) != null
                    }.getOrDefault(false)
                }
                if (ok) moved++ else failed++
            }
            return moved to failed
        }
        for (t in targets) {
            val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, t.id)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, DUPLICATES_RELATIVE_PATH)
            }
            val ok = runCatching { contentResolver.update(uri, values, null, null) > 0 }
                .getOrDefault(false)
            if (ok) moved++ else failed++
        }
        return moved to failed
    }

    // ---- storage / listing -----------------------------------------------------------

    private fun updateStorage() {
        val stat = runCatching { StatFs(Environment.getExternalStorageDirectory().absolutePath) }
            .getOrNull() ?: return
        val free = stat.availableBytes
        val total = stat.totalBytes
        if (total <= 0) return
        storageTextState.value = LibraryCopy.storageText(free, total)
        storagePercentState.intValue = LibraryCopy.usedPercent(free, total)
    }

    private fun loadItems(): List<LibraryItem> {
        // A chosen SAF folder is the library root now: list its video documents directly.
        DownloadRoot.savedTreeUri(this)?.let { tree -> return loadTreeItems(tree) }
        val out = ArrayList<LibraryItem>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        // Exact root only: rows that live directly in Downloads/VideoDroid. A substring LIKE
        // also matched subfolders and any folder whose name contained "VideoDroid".
        val rootNoSlash = LibraryCopy.ROOT_RELATIVE
        val rootWithSlash = "$rootNoSlash/"
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?)"
        } else {
            "${MediaStore.MediaColumns.DATA} LIKE ?"
        }
        val args = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(rootWithSlash, rootNoSlash)
        } else {
            arrayOf("%/$rootNoSlash/%")
        }

        runCatching {
            contentResolver.query(
                collection,
                projection,
                selection,
                args,
                "${MediaStore.MediaColumns._ID} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val durCol = c.getColumnIndex(MediaStore.MediaColumns.DURATION)
                val dateCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                val relCol = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val uri = ContentUris.withAppendedId(collection, c.getLong(idCol))
                    // Stale rows keep their MediaStore entry after the file is gone. Stat the
                    // real path here (already off the main thread) so the row can say
                    // "File missing" instead of pretending it is a 0 MB download.
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    // Belt and braces: on pre-Q the LIKE can still match deeper folders.
                    val inRoot = if (relCol >= 0) {
                        LibraryCopy.isRootRelativePath(c.getString(relCol))
                    } else {
                        LibraryCopy.isRootDataPath(path)
                    }
                    if (!inRoot) continue
                    val exists = !path.isNullOrBlank() && File(path).isFile
                    out.add(
                        LibraryItem(
                            uri = uri,
                            name = c.getString(nameCol) ?: "video",
                            size = c.getLong(sizeCol),
                            durationMs = if (durCol >= 0) c.getLong(durCol) else 0L,
                            dateAdded = if (dateCol >= 0) c.getLong(dateCol) else 0L,
                            missing = LibraryCopy.isMissing(path, exists),
                        ),
                    )
                }
            }
        }
        return out
    }

    /** List video documents directly inside the granted SAF tree (configured Downloads folder). */
    private fun loadTreeItems(treeUri: Uri): List<LibraryItem> {
        val out = ArrayList<LibraryItem>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        runCatching {
            contentResolver.query(
                DownloadRoot.treeChildrenUri(treeUri),
                projection,
                null,
                null,
                null,
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val dateCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (c.moveToNext()) {
                    val mime = if (mimeCol >= 0) c.getString(mimeCol).orEmpty() else ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    if (mime.isNotEmpty() && !mime.startsWith("video/")) continue
                    val docId = c.getString(idCol) ?: continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val modified = if (dateCol >= 0) c.getLong(dateCol) else 0L
                    out.add(
                        LibraryItem(
                            uri = docUri,
                            name = c.getString(nameCol) ?: "video",
                            size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L,
                            durationMs = probeDuration(docUri),
                            dateAdded = modified / 1000L,
                        ),
                    )
                }
            }
        }
        return out
    }

    /** Best-effort duration (ms) for a SAF document URI; 0 when the provider cannot read it. */
    private fun probeDuration(uri: Uri): Long = runCatching {
        val mmr = android.media.MediaMetadataRetriever()
        try {
            mmr.setDataSource(this, uri)
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } finally {
            runCatching { mmr.release() }
        }
    }.getOrDefault(0L)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private companion object {
        const val DUPLICATES_RELATIVE_PATH = "Download/VideoDroid/duplicates"
        const val DUPLICATES_DIR_NAME = "duplicates"
        const val PREFS = "videodroid"
        const val KEY_SORT = "lib_sort"
        const val KEY_LIST_MODE = "lib_list_mode"
    }
}