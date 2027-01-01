package com.jinbit.fastvideo.download

import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.TaskStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadBatchCancellationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun removesSelectedDownloadersMuxersAndQueuedTasksBeforeRefillingSlots() {
        val scheduler = DownloadQueueScheduler(initialMaxConcurrent = 3)
        scheduler.enqueueBatch(
            listOf("mux1", "mux2", "drop1", "keep1", "drop2", "drop3", "keep2", "drop4", "keep3", "keep4")
        )
        scheduler.onTaskEnteredMuxing("mux1")
        scheduler.onTaskEnteredMuxing("mux2")
        val selection = setOf("drop1", "drop2", "drop3", "drop4", "mux1", "missing")
        val diff = scheduler.onTasksStopped(selection)

        assertEquals(listOf("keep2", "keep3"), diff.toStartOrResume)
        assertEquals(listOf("keep4"), diff.queuedSnapshot)
        assertEquals(3, diff.activeDownloadCount)
        assertEquals(1, diff.activeMuxingCount)
        assertTrue(scheduler.isMuxing("mux2"))
        assertTrue(scheduler.isActivelyDownloading("keep1"))
        val after = scheduler.snapshot()
        assertEquals(after, scheduler.onTasksStopped(selection))
        assertEquals(after, scheduler.onTasksStopped(emptySet()))
        assertEquals(listOf("keep4"), scheduler.onTaskStopped("keep1").toStartOrResume)
    }

    @Test
    fun cancellingEntireLargeQueueStartsNothing() {
        val scheduler = DownloadQueueScheduler(initialMaxConcurrent = 5)
        val ids = List(2_000) { "item-$it" }
        scheduler.enqueueBatch(ids)
        assertEquals(DownloadQueueScheduler.ScheduleDiff(), scheduler.onTasksStopped(ids.toSet()))
    }

    @Test
    fun removesRecordsInOneEmissionAndIgnoresRepeatedAndMissingIds() = runBlocking {
        val tasks = listOf(task("a"), task("b"), task("c"), task("d"))
        val ids = tasks.mapTo(HashSet()) { it.id }
        val before = DownloadRepository.tasks.value
        tasks.forEach { DownloadRepository.upsertTask(it, persist = false) }
        val snapshots = mutableListOf<List<DownloadTask>>()
        val watcher = launch(Dispatchers.Unconfined) {
            DownloadRepository.tasks.collect { snapshots.add(it) }
        }
        try {
            val selection = listOf("a", "c", "c", "missing").toSet()
            assertEquals(listOf(tasks[2], tasks[0]), DownloadRepository.removeTaskRecords(selection))
            val remaining = DownloadRepository.tasks.value
            assertEquals(listOf(tasks[3], tasks[1]) + before, remaining)
            assertTrue(DownloadRepository.removeTaskRecords(selection).isEmpty())
            assertSame(remaining, DownloadRepository.tasks.value)
            assertEquals(2, snapshots.size) // Initial state, then one batch.
            assertEquals(tasks[1], DownloadRepository.removeTaskRecord("b"))
        } finally {
            watcher.cancel()
            DownloadRepository.removeTaskRecords(ids)
        }
    }

    @Test
    fun recordOnlyPreservesFinishedFilesAndWaitsForWorkerBeforeCleaningPartialData() = runBlocking {
        val completed = List(3) { task("done$it") }
        val running = task("running", status = TaskStatus.DOWNLOADING)
        val files = completed.map { folder.newFile("${it.id}.mp4") }
        val subtitle = folder.newFile("done0.srt")
        val part = folder.newFile("running.mp4.part")
        val tsPart = folder.newFile("running.ts.part")
        val cache = folder.newFolder("running")
        File(cache, "chunk.pack").writeText("saved")
        val worker = Job()
        val cleanup = async(start = CoroutineStart.UNDISPATCHED) {
            DownloadTaskFiles.clean(completed + running, listOf(worker), false, ::cacheDir)
        }
        assertFalse(cleanup.isCompleted)
        assertTrue(part.exists() && tsPart.exists() && cache.exists())
        worker.complete()
        assertEquals(0, cleanup.await())
        assertTrue(files.all { it.exists() } && subtitle.exists())
        assertFalse(part.exists() || tsPart.exists() || cache.exists())
    }

    @Test
    fun preservesReusedPathsAndSharedSidecarsAndContinuesAfterFailures() = runBlocking {
        val shared = folder.newFile("shared.mp4")
        val sharedSubtitle = folder.newFile("shared.srt")
        val sharedPart = folder.newFile("shared.mp4.part")
        val otherFormat = folder.newFile("shared.webm")
        val blocked = folder.newFolder("blocked.mp4")
        val disposable = folder.newFile("disposable.mp4")
        val disposableSubtitle = folder.newFile("disposable.srt")
        val tasks = listOf(task("shared"), task("other", otherFormat), task("blocked"), task("disposable"))
        val worker = Job()
        val cleanup = async(start = CoroutineStart.UNDISPATCHED) {
            DownloadTaskFiles.clean(tasks, listOf(worker), true, ::cacheDir)
        }
        val live = task("new", shared)
        try {
            DownloadRepository.upsertTask(live, persist = false)
            worker.complete()
            assertEquals(3, cleanup.await())
            assertTrue(shared.exists() && sharedSubtitle.exists() && sharedPart.exists())
            assertTrue(blocked.isDirectory)
            assertFalse(otherFormat.exists() || disposable.exists() || disposableSubtitle.exists())
        } finally {
            worker.cancel()
            DownloadRepository.removeTaskRecord(live.id)
        }
    }

    private fun cacheDir(id: String) = File(folder.root, id)

    private fun task(
        id: String,
        file: File = File(folder.root, "$id.mp4"),
        status: TaskStatus = TaskStatus.COMPLETED
    ) = DownloadTask(
        id = id,
        title = id,
        resolutionLabel = "720P",
        sourceUrl = "https://example.com/$id",
        isHls = false,
        headers = emptyMap(),
        targetPath = file.absolutePath,
        status = status
    )
}
