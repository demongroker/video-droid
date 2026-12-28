package com.xerxes.videodroid

import com.xerxes.videodroid.ui.LibraryCopy
import com.xerxes.videodroid.ui.LibrarySort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Library copy + rules, pinned off-device: sort labels and persistence keys, the storage
 * line, the view toggle, and the ordering itself (generic, so no MediaStore is needed).
 */
class LibraryCopyTest {

    private data class Row(val name: String, val size: Long, val date: Long)

    private val rows = listOf(
        Row("beta.mp4", 300L, 30L),
        Row("Alpha.mp4", 100L, 10L),
        Row("gamma.mp4", 200L, 20L),
    )

    @Test
    fun sortFromPrefFallsBackToDate() {
        assertEquals(LibrarySort.DATE, LibrarySort.fromPref("date"))
        assertEquals(LibrarySort.SIZE, LibrarySort.fromPref("size"))
        assertEquals(LibrarySort.NAME, LibrarySort.fromPref("name"))
        assertEquals(LibrarySort.DATE, LibrarySort.fromPref(null))
        assertEquals(LibrarySort.DATE, LibrarySort.fromPref("junk"))
    }

    @Test
    fun sortLabelsAreTheButtonCopy() {
        assertEquals("Sort: newest", LibrarySort.DATE.label)
        assertEquals("Sort: largest", LibrarySort.SIZE.label)
        assertEquals("Sort: name", LibrarySort.NAME.label)
    }

    @Test
    fun dateSortIsNewestFirst() {
        val sorted = LibraryCopy.sort(rows, LibrarySort.DATE, { it.date }, { it.size }, { it.name })
        assertEquals(listOf("beta.mp4", "gamma.mp4", "Alpha.mp4"), sorted.map { it.name })
    }

    @Test
    fun sizeSortIsLargestFirst() {
        val sorted = LibraryCopy.sort(rows, LibrarySort.SIZE, { it.date }, { it.size }, { it.name })
        assertEquals(listOf("beta.mp4", "gamma.mp4", "Alpha.mp4"), sorted.map { it.name })
    }

    @Test
    fun nameSortIsCaseInsensitiveAscending() {
        val sorted = LibraryCopy.sort(rows, LibrarySort.NAME, { it.date }, { it.size }, { it.name })
        assertEquals(listOf("Alpha.mp4", "beta.mp4", "gamma.mp4"), sorted.map { it.name })
    }

    @Test
    fun viewToggleOffersTheOtherView() {
        assertEquals("Grid", LibraryCopy.viewToggleLabel(listMode = true))
        assertEquals("List", LibraryCopy.viewToggleLabel(listMode = false))
    }

    @Test
    fun duplicatesHiddenOnAnEmptyLibrary() {
        assertFalse(LibraryCopy.showFindDuplicates(0))
        assertTrue(LibraryCopy.showFindDuplicates(1))
        assertEquals("Rescan", LibraryCopy.RESCAN_LABEL)
    }

    @Test
    fun scannedLabelShowsTimeOnlyWhenKnown() {
        assertEquals("", LibraryCopy.scannedLabel(""))
        assertEquals("", LibraryCopy.scannedLabel("  "))
        assertEquals("Scanned 14:05", LibraryCopy.scannedLabel("14:05"))
    }

    @Test
    fun selectionCountNeverTakesAPluralNoun() {
        assertEquals("1 selected", LibraryCopy.selectionCount(1))
        assertEquals("3 selected", LibraryCopy.selectionCount(3))
    }

    @Test
    fun storageLineMatchesTheFieldFormat() {
        val free = 20L * 1024 * 1024 * 1024
        val total = 64L * 1024 * 1024 * 1024
        assertEquals("20.0 GB free of 64.0 GB (device storage)", LibraryCopy.storageText(free, total))
        assertEquals(68, LibraryCopy.usedPercent(free, total))
    }

    @Test
    fun storagePercentIsHonestAtTheEdges() {
        assertEquals(0, LibraryCopy.usedPercent(100L, 100L))
        assertEquals(100, LibraryCopy.usedPercent(0L, 100L))
        assertEquals(0, LibraryCopy.usedPercent(0L, 0L))
        assertEquals(100, LibraryCopy.usedPercent(-5L, 100L))
    }

    @Test
    fun humanSizeKeepsItsOwnFormatter() {
        assertEquals("1.5 GB", LibraryCopy.human((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("512 MB", LibraryCopy.human(512L * 1024 * 1024))
        // %.0f rounds: 700 KB is under 1 MB and reads as "1 MB" — the formatter's contract.
        assertEquals("1 MB", LibraryCopy.human(700L * 1024))
    }

    @Test
    fun emptyStateHasOneConcreteNextAction() {
        assertEquals("Nothing downloaded yet", LibraryCopy.EMPTY_TITLE)
        assertTrue(LibraryCopy.EMPTY_HINT.contains("Download tab"))
        assertEquals("Go to Download", LibraryCopy.EMPTY_ACTION)
    }

    // ---- search -----------------------------------------------------------------------

    @Test
    fun searchIgnoresCaseAndSurroundingSpace() {
        assertTrue(LibraryCopy.matches("alpha", "Alpha.mp4"))
        assertTrue(LibraryCopy.matches("  .MP4 ", "Alpha.mp4"))
        assertTrue(!LibraryCopy.matches("beta", "Alpha.mp4"))
    }

    @Test
    fun blankQueryKeepsEverything() {
        assertEquals(rows.size, LibraryCopy.filter(rows, "   ") { it.name }.size)
        assertEquals(rows.size, LibraryCopy.filter(rows, "") { it.name }.size)
    }

    @Test
    fun filterKeepsSourceOrder() {
        val hit = LibraryCopy.filter(rows, "a") { it.name }.map { it.name }
        assertEquals(listOf("beta.mp4", "Alpha.mp4", "gamma.mp4"), hit)
    }

    @Test
    fun noMatchTitleQuotesTheQuery() {
        assertEquals("No downloads match “cats”", LibraryCopy.noMatchTitle(" cats "))
    }

    // ---- stale rows -------------------------------------------------------------------

    @Test
    fun missingOnlyWhenPathIsKnownAndFileIsGone() {
        assertTrue(LibraryCopy.isMissing("/storage/emulated/0/Download/VideoDroid/a.mp4", exists = false))
        assertFalse(LibraryCopy.isMissing("/storage/emulated/0/Download/VideoDroid/a.mp4", exists = true))
        // No path to stat (older provider) must not mark a healthy row as missing.
        assertFalse(LibraryCopy.isMissing(null, exists = false))
        assertFalse(LibraryCopy.isMissing("", exists = false))
    }

    @Test
    fun missingRowShowsFileMissingInsteadOfSize() {
        assertEquals(
            "File missing",
            LibraryCopy.badges(missing = true, sizeText = "0 MB", durationText = ""),
        )
        assertEquals(
            "File missing",
            LibraryCopy.badges(missing = true, sizeText = "425 MB", durationText = "1:15"),
        )
    }

    @Test
    fun presentRowKeepsSizeAndDurationBadges() {
        assertEquals("425 MB · 1:15", LibraryCopy.badges(missing = false, sizeText = "425 MB", durationText = "1:15"))
        assertEquals("425 MB", LibraryCopy.badges(missing = false, sizeText = "425 MB", durationText = ""))
        assertEquals("", LibraryCopy.badges(missing = false, sizeText = "", durationText = ""))
    }

    @Test
    fun libraryRowsComeOnlyFromTheExactDownloadRoot() {
        // MediaStore stores the trailing slash; both forms of the root itself are in-scope.
        assertTrue(LibraryCopy.isRootRelativePath("Download/VideoDroid/"))
        assertTrue(LibraryCopy.isRootRelativePath("Download/VideoDroid"))
        // Subfolders and any other folder whose name merely contains VideoDroid must not leak in.
        assertFalse(LibraryCopy.isRootRelativePath("Download/VideoDroid/duplicates/"))
        assertFalse(LibraryCopy.isRootRelativePath("Download/VideoDroid/sub/"))
        assertFalse(LibraryCopy.isRootRelativePath("Download/MyVideoDroid/"))
        assertFalse(LibraryCopy.isRootRelativePath("Download/Stash/Films/VideoDroid/"))
        assertFalse(LibraryCopy.isRootRelativePath("Download/"))
        assertFalse(LibraryCopy.isRootRelativePath(null))
        assertFalse(LibraryCopy.isRootRelativePath(""))

        assertTrue(LibraryCopy.isRootDataPath("/storage/emulated/0/Download/VideoDroid/a.mp4"))
        assertFalse(LibraryCopy.isRootDataPath("/storage/emulated/0/Download/VideoDroid/duplicates/a.mp4"))
        assertFalse(LibraryCopy.isRootDataPath("/storage/emulated/0/Download/MyVideoDroid/a.mp4"))
        assertFalse(LibraryCopy.isRootDataPath("/storage/emulated/0/Download/VideoDroid2/a.mp4"))
        assertFalse(LibraryCopy.isRootDataPath(null))
    }
}