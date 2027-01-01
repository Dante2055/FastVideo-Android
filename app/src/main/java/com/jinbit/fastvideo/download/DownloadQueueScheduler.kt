package com.jinbit.fastvideo.download

import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.TaskStatus

/**
 * Pure, deterministic FIFO + priority-preemption scheduler for concurrent download tasks.
 *
 * Design invariants:
 * 1. Bounded active network downloads (`1..10`, default `5`). Excess enqueued tasks remain in
 *    [waitingQueueIds] in FIFO order (`#1, #2, ...`).
 * 2. Early network-slot handoff on local MP4 muxing: when a task finishes 100% of network segment
 *    downloads and enters offline disk muxing ([onTaskEnteredMuxing]), it immediately vacates its
 *    network download slot so the next queued task can start downloading at full bandwidth.
 * 3. Dynamic limit resize ([setMaxConcurrent]):
 *    - Increasing the limit immediately promotes waiting tasks in FIFO order.
 *    - Decreasing the limit immediately preempts the most-recently-started excess network downloads
 *      back to the front of [waitingQueueIds] (preserving their relative start order and on-disk breakpoints).
 * 4. Queue jumping ([prioritize]): immediately starts the target task; if active network slots are full,
 *    preempts the single most-recently-started active download to the front (`#1`) of [waitingQueueIds].
 */
class DownloadQueueScheduler(
    initialMaxConcurrent: Int = DEFAULT_CONCURRENT_DOWNLOADS
) {
    data class ScheduleDiff(
        val toStartOrResume: List<String> = emptyList(),
        val toDemoteToQueued: List<String> = emptyList(),
        val queuedSnapshot: List<String> = emptyList(),
        val activeDownloadCount: Int = 0,
        val activeMuxingCount: Int = 0
    )

    private var maxConcurrent: Int = clampConcurrency(initialMaxConcurrent)
    private val activeDownloadingIds = LinkedHashSet<String>()
    private val activeMuxingIds = LinkedHashSet<String>()
    private val waitingQueueIds = ArrayDeque<String>()

    @Synchronized
    fun getMaxConcurrent(): Int = maxConcurrent

    @Synchronized
    fun activeDownloadCount(): Int = activeDownloadingIds.size

    @Synchronized
    fun activeMuxingCount(): Int = activeMuxingIds.size

    @Synchronized
    fun queuedCount(): Int = waitingQueueIds.size

    @Synchronized
    fun isActivelyDownloading(taskId: String): Boolean = taskId in activeDownloadingIds

    @Synchronized
    fun isMuxing(taskId: String): Boolean = taskId in activeMuxingIds

    @Synchronized
    fun isQueued(taskId: String): Boolean = taskId in waitingQueueIds

    /**
     * Returns 1-based queue position (`1` = next to start), or `0` if not currently in [waitingQueueIds].
     */
    @Synchronized
    fun queuePositionOf(taskId: String): Int {
        val idx = waitingQueueIds.indexOf(taskId)
        return if (idx >= 0) idx + 1 else 0
    }

    @Synchronized
    fun snapshot(): ScheduleDiff = ScheduleDiff(
        queuedSnapshot = waitingQueueIds.toList(),
        activeDownloadCount = activeDownloadingIds.size,
        activeMuxingCount = activeMuxingIds.size
    )

    @Synchronized
    fun enqueue(taskId: String, forceRestart: Boolean = false): ScheduleDiff {
        if (forceRestart) {
            activeDownloadingIds.remove(taskId)
            activeMuxingIds.remove(taskId)
            waitingQueueIds.remove(taskId)
        } else {
            if (taskId in activeDownloadingIds || taskId in activeMuxingIds || taskId in waitingQueueIds) {
                return snapshot()
            }
        }

        val promoted = ArrayList<String>(1)
        if (activeDownloadingIds.size < maxConcurrent) {
            activeDownloadingIds.add(taskId)
            promoted.add(taskId)
        } else {
            waitingQueueIds.addLast(taskId)
        }
        return buildDiff(toStartOrResume = promoted)
    }

    @Synchronized
    fun enqueueBatch(taskIdsInOrder: List<String>): ScheduleDiff {
        val promoted = ArrayList<String>()
        for (taskId in taskIdsInOrder) {
            if (taskId in activeDownloadingIds || taskId in activeMuxingIds || taskId in waitingQueueIds) {
                continue
            }
            if (activeDownloadingIds.size < maxConcurrent) {
                activeDownloadingIds.add(taskId)
                promoted.add(taskId)
            } else {
                waitingQueueIds.addLast(taskId)
            }
        }
        return buildDiff(toStartOrResume = promoted)
    }

    @Synchronized
    fun prioritize(taskId: String): ScheduleDiff {
        if (taskId in activeDownloadingIds || taskId in activeMuxingIds) {
            return snapshot()
        }
        waitingQueueIds.remove(taskId)

        val demoted = ArrayList<String>()
        while (activeDownloadingIds.size >= maxConcurrent && activeDownloadingIds.isNotEmpty()) {
            val newestActive = activeDownloadingIds.last()
            activeDownloadingIds.remove(newestActive)
            demoted.add(newestActive)
        }
        // Prepend demoted tasks to the front of waitingQueueIds preserving their original start order
        for (id in demoted) {
            waitingQueueIds.addFirst(id)
        }

        activeDownloadingIds.add(taskId)
        return buildDiff(
            toStartOrResume = listOf(taskId),
            toDemoteToQueued = demoted.reversed()
        )
    }

    /**
     * Transitions [taskId] from network downloading to local disk muxing, immediately freeing
     * its network download slot for the next waiting task. Returns `null` if [taskId] was already
     * in [activeMuxingIds] (fast idempotent no-op for repeated mux progress ticks).
     */
    @Synchronized
    fun onTaskEnteredMuxing(taskId: String): ScheduleDiff? {
        if (taskId in activeMuxingIds) return null
        val removedFromDownload = activeDownloadingIds.remove(taskId)
        waitingQueueIds.remove(taskId)
        activeMuxingIds.add(taskId)
        if (!removedFromDownload) {
            return snapshot()
        }
        val promoted = drainWaitingToCapacity()
        return buildDiff(toStartOrResume = promoted)
    }

    fun onTaskStopped(taskId: String): ScheduleDiff = onTasksStopped(setOf(taskId))

    /** Remove every selected queue entry before filling slots so no cancelled job is promoted. */
    @Synchronized
    fun onTasksStopped(taskIds: Set<String>): ScheduleDiff {
        if (taskIds.isEmpty()) return snapshot()
        activeDownloadingIds.removeAll(taskIds)
        activeMuxingIds.removeAll(taskIds)
        waitingQueueIds.removeAll(taskIds)
        return buildDiff(toStartOrResume = drainWaitingToCapacity())
    }

    /**
     * Pauses all active network downloads and clears all waiting queue entries, leaving any
     * already-in-progress local disk muxers ([activeMuxingIds]) untouched to finish cleanly.
     * Returns all task IDs that were actively downloading or waiting in the queue.
     */
    @Synchronized
    fun pauseAllNetworkAndQueued(): Pair<List<String>, ScheduleDiff> {
        val affected = ArrayList<String>(activeDownloadingIds.size + waitingQueueIds.size)
        affected.addAll(activeDownloadingIds)
        affected.addAll(waitingQueueIds)
        activeDownloadingIds.clear()
        waitingQueueIds.clear()
        return affected to snapshot()
    }

    @Synchronized
    fun setMaxConcurrent(newLimit: Int): ScheduleDiff {
        val target = clampConcurrency(newLimit)
        maxConcurrent = target

        if (activeDownloadingIds.size < target && waitingQueueIds.isNotEmpty()) {
            val promoted = drainWaitingToCapacity()
            return buildDiff(toStartOrResume = promoted)
        }

        if (activeDownloadingIds.size > target) {
            val excessCount = activeDownloadingIds.size - target
            val activeList = activeDownloadingIds.toList()
            val victimsInStartOrder = activeList.takeLast(excessCount)
            for (id in victimsInStartOrder) {
                activeDownloadingIds.remove(id)
            }
            // Prepend in reverse so victimsInStartOrder[0] lands at index 0 (#1 in queue)
            for (i in victimsInStartOrder.indices.reversed()) {
                waitingQueueIds.addFirst(victimsInStartOrder[i])
            }
            return buildDiff(toDemoteToQueued = victimsInStartOrder)
        }

        return snapshot()
    }

    private fun drainWaitingToCapacity(): List<String> {
        if (activeDownloadingIds.size >= maxConcurrent || waitingQueueIds.isEmpty()) {
            return emptyList()
        }
        val promoted = ArrayList<String>()
        while (activeDownloadingIds.size < maxConcurrent && waitingQueueIds.isNotEmpty()) {
            val nextId = waitingQueueIds.removeFirst()
            activeDownloadingIds.add(nextId)
            promoted.add(nextId)
        }
        return promoted
    }

    private fun buildDiff(
        toStartOrResume: List<String> = emptyList(),
        toDemoteToQueued: List<String> = emptyList()
    ): ScheduleDiff = ScheduleDiff(
        toStartOrResume = toStartOrResume,
        toDemoteToQueued = toDemoteToQueued,
        queuedSnapshot = waitingQueueIds.toList(),
        activeDownloadCount = activeDownloadingIds.size,
        activeMuxingCount = activeMuxingIds.size
    )

    companion object {
        const val MIN_CONCURRENT_DOWNLOADS = 1
        const val MAX_CONCURRENT_DOWNLOADS = 10
        const val DEFAULT_CONCURRENT_DOWNLOADS = 5

        fun clampConcurrency(value: Int): Int =
            value.coerceIn(MIN_CONCURRENT_DOWNLOADS, MAX_CONCURRENT_DOWNLOADS)

        /**
         * Orders `PAUSED` and `FAILED` tasks for batch "Resume All":
         * partially-downloaded tasks resume first (so nearly-done videos finish and release cache space sooner),
         * breaking ties by original creation order (`createdAt` ascending = FIFO).
         */
        fun planResumeAllOrder(tasks: List<DownloadTask>): List<DownloadTask> {
            return tasks
                .filter { it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED }
                .sortedWith(
                    compareByDescending<DownloadTask> { it.completedSegments > 0 || it.downloadedBytes > 0L }
                        .thenBy { it.createdAt }
                )
        }
    }
}
