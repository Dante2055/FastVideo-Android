package com.jinbit.fastvideo.ui

import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.TaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ListSelectionTest {
    private fun task(id: String, status: TaskStatus = TaskStatus.COMPLETED, bytes: Long = 100L) =
        DownloadTask(id, id, "720P", "https://example.com/$id", isHls = false,
            headers = emptyMap(), targetPath = "/video/$id.mp4", status = status,
            downloadedBytes = bytes, createdAt = 50)

    @Test
    fun invertRunningTaskSelectsOnlyTheThreeCompletedRecords() {
        val four = listOf(task("active", TaskStatus.DOWNLOADING, 10), task("a"), task("b"), task("c"))
        val state = ListSelection(DownloadTask::id)
        assertTrue(state.begin("active", four))
        assertEquals(SelectionSummary(10, 1), selectedDownloads(state.selected))
        state.invert()
        assertEquals(four.drop(1), state.selected)
        assertEquals(SelectionSummary(300, 0), selectedDownloads(state.selected))
        state.toggleAll()
        assertTrue(state.allSelected)
        assertEquals(SelectionSummary(310, 1), selectedDownloads(state.selected))
        state.toggleAll()
        assertTrue(state.active)
        assertTrue(state.selected.isEmpty())
        assertFalse(state.stillSelected(emptyList(), ::sameDownload))
        state.invert()
        assertTrue(state.allSelected)
    }

    @Test
    fun selectionIsScopedToAllSearchResultsNotJustVisibleRows() {
        val paths = List(500) { "/files/$it/video.mp4" }
        val state = ListSelection<String> { it }
        assertFalse(state.begin("stale", paths))
        assertFalse(state.active)
        assertTrue(state.begin(paths.first(), paths))
        state.toggle(paths.last())
        val filtered = paths.takeLast(80)
        state.update(filtered)
        assertEquals(listOf(paths.last()), state.selected)
        state.toggle(paths.first())
        state.toggleAll()
        assertEquals(filtered.toSet(), state.selected.toSet())
        state.update(paths.reversed())
        assertEquals(filtered.toSet(), state.selected.toSet())
        assertFalse(state.allSelected)
        state.update(emptyList())
        assertFalse(state.hasItems)
        assertFalse(state.allSelected)
        state.update(paths)
        assertTrue(state.selected.isEmpty())
    }

    @Test
    fun progressAndSortKeepSelectionButChangedTargetsInvalidateConfirmation() {
        val a = task("a", TaskStatus.DOWNLOADING)
        val b = task("b")
        val state = ListSelection(DownloadTask::id)
        state.begin(a.id, listOf(a, b))
        state.toggleAll()
        val snapshot = state.selected
        val changed = a.copy(downloadedBytes = 1234)
        state.update(listOf(task("new"), b, changed))
        assertEquals(1334L, selectedDownloads(state.selected).bytes)
        assertFalse(state.allSelected)
        assertTrue(state.stillSelected(snapshot, ::sameDownload))
        state.update(listOf(a.copy(status = TaskStatus.COMPLETED), b))
        assertFalse(state.stillSelected(snapshot, ::sameDownload))
        state.update(listOf(a.copy(targetPath = "/renamed.mp4"), b))
        assertFalse(state.stillSelected(snapshot, ::sameDownload))
        state.update(listOf(b))
        assertFalse(state.stillSelected(snapshot, ::sameDownload))
        state.update(listOf(a, b))
        assertEquals(listOf(b), state.selected)
    }

    @Test
    fun exitForgetsSelectionAndDoesNotRetargetOldDialogs() {
        val state = ListSelection<LocalVideoItem> { it.file.absolutePath }
        val video = LocalVideoItem(File("/a/clip.mp4"), "clip", 300, 456)
        val other = video.copy(file = File("/b/clip.mp4"))
        state.begin(video.file.absolutePath, listOf(video, other))
        val snapshot = state.selected
        assertTrue(state.stillSelected(snapshot, ::sameLocalVideo))
        state.update(listOf(video.copy(lastModified = 999), other))
        assertFalse(state.stillSelected(snapshot, ::sameLocalVideo))
        state.clear()
        assertFalse(state.active)
        assertTrue(state.selected.isEmpty())
        state.begin(other.file.absolutePath, listOf(video, other))
        assertFalse(state.stillSelected(snapshot, ::sameLocalVideo))
        assertEquals(listOf(other), state.selected)
    }

    @Test
    fun repeatedKeysCountOnceAndHiddenItemsCannotBeSelected() {
        val state = ListSelection(DownloadTask::id)
        state.begin("a", listOf(task("a"), task("a"), task("b", TaskStatus.MUXING), task("c", TaskStatus.PAUSED)))
        state.toggle("not-present")
        state.toggleAll()
        assertTrue(state.allSelected)
        assertEquals(SelectionSummary(300, 2), selectedDownloads(state.selected))
        state.toggle("b")
        state.invert()
        assertEquals(listOf("b"), state.selected.map { it.id })
    }
}
