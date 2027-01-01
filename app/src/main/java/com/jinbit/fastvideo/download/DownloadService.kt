package com.jinbit.fastvideo.download

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.jinbit.fastvideo.FastVideoApp
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.TaskStatus
import com.jinbit.fastvideo.ui.MainActivity
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serviceLock = Any()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pauseGates = ConcurrentHashMap<String, HlsMuxDownloader.TaskPauseGate>()
    private val scheduler = DownloadQueueScheduler(DownloadRepository.maxConcurrentDownloads.value)
    private var pendingCleanups = 0
    private val isForegroundPromoted = AtomicBoolean(false)
    private val lastNotifEmitMs = AtomicLong(0L)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        scheduler.setMaxConcurrent(DownloadRepository.maxConcurrentDownloads.value)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 (API 35) enforces a 6-hour dataSync foreground-service timeout;
        // pause active network downloads cleanly (keeping disk checkpoints) and stop immediately.
        pauseAllTasks()
        releaseWakeLock()
        isForegroundPromoted.set(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                ensureForegroundCompliance(fromStartCommand = true)
                val id = intent.getStringExtra(EXTRA_TASK_ID)
                if (id == null) {
                    checkStopForeground()
                    return START_NOT_STICKY
                }
                val forceRestart = intent.getBooleanExtra(EXTRA_FORCE_RESTART, false)
                synchronized(serviceLock) {
                    scheduler.setMaxConcurrent(DownloadRepository.maxConcurrentDownloads.value)
                    if (forceRestart) {
                        pauseGates.remove(id)?.resume()
                        activeJobs.remove(id)?.cancel()
                    }
                    val diff = scheduler.enqueue(id, forceRestart = forceRestart)
                    applyScheduleDiffLocked(diff)
                }
                refreshForegroundNotification(force = true, allowForegroundStart = true)
                checkStopForeground()
            }

            ACTION_PRIORITIZE -> {
                ensureForegroundCompliance(fromStartCommand = true)
                val id = intent.getStringExtra(EXTRA_TASK_ID)
                if (id == null) {
                    checkStopForeground()
                    return START_NOT_STICKY
                }
                synchronized(serviceLock) {
                    scheduler.setMaxConcurrent(DownloadRepository.maxConcurrentDownloads.value)
                    val diff = scheduler.prioritize(id)
                    applyScheduleDiffLocked(diff)
                }
                refreshForegroundNotification(force = true, allowForegroundStart = true)
                checkStopForeground()
            }

            ACTION_RESUME_ALL -> {
                ensureForegroundCompliance(fromStartCommand = true)
                val ordered = DownloadQueueScheduler.planResumeAllOrder(DownloadRepository.tasks.value)
                val validIds = DownloadRepository.markBatchQueued(ordered.map { it.id })
                synchronized(serviceLock) {
                    scheduler.setMaxConcurrent(DownloadRepository.maxConcurrentDownloads.value)
                    val diff = scheduler.enqueueBatch(validIds)
                    applyScheduleDiffLocked(diff)
                }
                refreshForegroundNotification(force = true, allowForegroundStart = true)
                checkStopForeground()
            }

            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                pauseSingleTask(id)
            }

            ACTION_PAUSE_ALL -> {
                pauseAllTasks()
            }

            ACTION_CANCEL -> {
                val ids = intent.getStringArrayListExtra(EXTRA_TASK_IDS).orEmpty().toHashSet()
                cancelTaskJobs(ids, deleteFile = intent.getBooleanExtra(EXTRA_DELETE_FILE, false))
            }

            ACTION_UPDATE_CONCURRENCY -> {
                val newLimit = intent.getIntExtra(
                    EXTRA_MAX_CONCURRENT,
                    DownloadRepository.maxConcurrentDownloads.value
                )
                synchronized(serviceLock) {
                    val diff = scheduler.setMaxConcurrent(newLimit)
                    applyScheduleDiffLocked(diff)
                }
                refreshForegroundNotification(force = true, allowForegroundStart = false)
                checkStopForeground()
            }
        }
        return START_NOT_STICKY
    }

    private fun applyScheduleDiffLocked(diff: DownloadQueueScheduler.ScheduleDiff) {
        DownloadRepository.updateQueuedOrder(diff.queuedSnapshot)

        for (demotedId in diff.toDemoteToQueued) {
            pauseGates[demotedId]?.pause()
            DownloadRepository.updateTask(demotedId, persist = true) { cur ->
                if (cur.status == TaskStatus.DOWNLOADING) {
                    cur.copy(status = TaskStatus.QUEUED, speedBytesPerSec = 0L, statusHint = "")
                } else {
                    cur.copy(speedBytesPerSec = 0L)
                }
            }
        }

        for (startId in diff.toStartOrResume) {
            startOrResumeTaskJobLocked(startId)
        }
        syncWakeLockLocked()
    }

    private fun startOrResumeTaskJobLocked(taskId: String) {
        val existingJob = activeJobs[taskId]
        val existingGate = pauseGates[taskId]
        if (existingJob != null && existingJob.isActive) {
            if (existingGate != null && existingGate.isPaused) {
                val resumed = DownloadRepository.updateTask(taskId, persist = true) {
                    it.copy(status = TaskStatus.DOWNLOADING, statusHint = "", errorMessage = "", speedBytesPerSec = 0L)
                }
                if (resumed != null) {
                    ensureForegroundCompliance(fromStartCommand = false)
                    existingGate.resume()
                    return
                }
            } else {
                ensureForegroundCompliance(fromStartCommand = false)
                return
            }
        }

        val initialTask = DownloadRepository.updateTask(taskId, persist = true) {
            it.copy(status = TaskStatus.DOWNLOADING, statusHint = "", errorMessage = "", speedBytesPerSec = 0L)
        }
        if (initialTask == null) {
            val fallbackDiff = scheduler.onTaskStopped(taskId)
            applyScheduleDiffLocked(fallbackDiff)
            return
        }

        ensureForegroundCompliance(fromStartCommand = false)
        val pauseGate = HlsMuxDownloader.TaskPauseGate()
        pauseGates[taskId] = pauseGate

        lateinit var launchedJob: Job
        launchedJob = scope.launch {
            val netBytesAccum = AtomicLong(0L)
            val currentSpeedBps = AtomicLong(0L)
            var lastSpeedTime = System.currentTimeMillis()
            var lastNetSnapshot = 0L
            var lastUiEmit = 0L

            val speedTicker = launch {
                while (isActive) {
                    delay(1000L)
                    if (activeJobs[taskId] !== launchedJob) continue
                    val now = System.currentTimeMillis()
                    val dt = (now - lastSpeedTime).coerceAtLeast(1L)
                    val curNet = netBytesAccum.get()
                    val delta = (curNet - lastNetSnapshot).coerceAtLeast(0L)
                    lastSpeedTime = now
                    lastNetSnapshot = curNet
                    if (pauseGate.isPaused) {
                        currentSpeedBps.set(0L)
                        continue
                    }
                    val spd = (delta * 1000L) / dt
                    currentSpeedBps.set(spd)
                    DownloadRepository.updateTask(taskId, persist = false) { cur ->
                        if (cur.status == TaskStatus.DOWNLOADING) cur.copy(speedBytesPerSec = spd) else cur
                    }
                    refreshForegroundNotification(force = false, allowForegroundStart = false)
                }
            }

            try {
                val outFile = HlsMuxDownloader.execute(
                    context = applicationContext,
                    task = initialTask,
                    concurrency = DownloadRepository.threadCount.value,
                    concurrencyProvider = { DownloadRepository.threadCount.value },
                    pauseGate = pauseGate,
                    callback = object : HlsMuxDownloader.ProgressCallback {
                        override fun onProgress(
                            completedSegs: Int,
                            totalSegs: Int,
                            downloadedBytes: Long,
                            totalBytes: Long,
                            networkDeltaBytes: Long,
                            statusHint: String,
                            isMuxing: Boolean
                        ) {
                            if (activeJobs[taskId] !== launchedJob) return
                            if (networkDeltaBytes > 0L) {
                                netBytesAccum.addAndGet(networkDeltaBytes)
                            }
                            if (isMuxing) {
                                // Offline disk muxing cannot be preempted back to network queue:
                                // clear any racing demotion pause so muxing completes and releases its slot.
                                if (pauseGate.isPaused) {
                                    pauseGate.resume()
                                }
                                synchronized(serviceLock) {
                                    // Cancellation may have taken ownership while this callback waited.
                                    if (activeJobs[taskId] !== launchedJob) return
                                    val muxDiff = scheduler.onTaskEnteredMuxing(taskId)
                                    if (muxDiff != null) {
                                        applyScheduleDiffLocked(muxDiff)
                                    }
                                }
                            }
                            if (pauseGate.isPaused && !isMuxing) {
                                DownloadRepository.updateTask(taskId, persist = false) { cur ->
                                    cur.copy(
                                        completedSegments = maxOf(cur.completedSegments, completedSegs),
                                        totalSegments = if (totalSegs > 0) totalSegs else cur.totalSegments,
                                        downloadedBytes = maxOf(cur.downloadedBytes, downloadedBytes),
                                        totalBytes = if (totalBytes > 0L) totalBytes else cur.totalBytes,
                                        speedBytesPerSec = 0L
                                    )
                                }
                                return
                            }
                            val now = System.currentTimeMillis()
                            if (statusHint.isEmpty() && !isMuxing &&
                                now - lastUiEmit < 200L && (totalSegs <= 0 || completedSegs < totalSegs)
                            ) {
                                return
                            }
                            lastUiEmit = now

                            val dt = now - lastSpeedTime
                            if (dt >= 500L) {
                                val curNet = netBytesAccum.get()
                                val db = (curNet - lastNetSnapshot).coerceAtLeast(0L)
                                val spd = (db * 1000L) / dt
                                currentSpeedBps.set(spd)
                                lastSpeedTime = now
                                lastNetSnapshot = curNet
                            }

                            val nextStatus = if (isMuxing) TaskStatus.MUXING else TaskStatus.DOWNLOADING
                            val shouldPersistCheckpoint = totalSegs > 0 && completedSegs > 0 && completedSegs % 20 == 0
                            val updated = DownloadRepository.updateTask(taskId, persist = shouldPersistCheckpoint) { cur ->
                                if (!isMuxing && (pauseGate.isPaused || cur.status == TaskStatus.PAUSED || cur.status == TaskStatus.QUEUED)) {
                                    cur
                                } else {
                                    cur.copy(
                                        status = nextStatus,
                                        completedSegments = if (completedSegs > 0) completedSegs else cur.completedSegments,
                                        totalSegments = if (totalSegs > 0) totalSegs else cur.totalSegments,
                                        downloadedBytes = if (downloadedBytes > 0L) downloadedBytes else cur.downloadedBytes,
                                        totalBytes = if (totalBytes > 0L) totalBytes else cur.totalBytes,
                                        speedBytesPerSec = if (isMuxing) 0L else currentSpeedBps.get(),
                                        statusHint = statusHint
                                    )
                                }
                            }
                            if (updated != null && (isMuxing || (!pauseGate.isPaused &&
                                    updated.status != TaskStatus.PAUSED && updated.status != TaskStatus.QUEUED))
                            ) {
                                refreshForegroundNotification(force = false, focalTask = updated, allowForegroundStart = false)
                            }
                        }
                    }
                )
                speedTicker.cancelAndJoin()
                if (activeJobs[taskId] === launchedJob) {
                    val finalLen = outFile.length()
                    DownloadRepository.updateTask(taskId, persist = true) { cur ->
                        cur.copy(
                            targetPath = outFile.absolutePath,
                            status = TaskStatus.COMPLETED,
                            completedSegments = cur.totalSegments,
                            downloadedBytes = finalLen,
                            totalBytes = finalLen,
                            speedBytesPerSec = 0L,
                            statusHint = "",
                            errorMessage = ""
                        )
                    }
                }
            } catch (ce: CancellationException) {
                speedTicker.cancel()
                if (activeJobs[taskId] === launchedJob) {
                    DownloadRepository.updateTask(taskId, persist = true) { cur ->
                        val keepProgress = HlsMuxDownloader.hasResumableCacheOnDisk(applicationContext, cur)
                        val cleanSegs = if (keepProgress) cur.completedSegments else 0
                        val cleanBytes = if (keepProgress) cur.downloadedBytes else 0L
                        when (cur.status) {
                            TaskStatus.PAUSED, TaskStatus.QUEUED ->
                                cur.copy(completedSegments = cleanSegs, downloadedBytes = cleanBytes, speedBytesPerSec = 0L, statusHint = "")
                            else ->
                                cur.copy(status = TaskStatus.PAUSED, completedSegments = cleanSegs, downloadedBytes = cleanBytes, speedBytesPerSec = 0L, statusHint = "")
                        }
                    }
                }
            } catch (t: Throwable) {
                speedTicker.cancel()
                if (activeJobs[taskId] === launchedJob) {
                    DownloadRepository.updateTask(taskId, persist = true) { cur ->
                        if (pauseGate.isPaused && (cur.status == TaskStatus.PAUSED || cur.status == TaskStatus.QUEUED)) {
                            cur.copy(speedBytesPerSec = 0L, statusHint = "")
                        } else {
                            val hasResumableOnDisk = HlsMuxDownloader.hasResumableCacheOnDisk(applicationContext, cur)
                            cur.copy(
                                status = TaskStatus.FAILED,
                                completedSegments = if (hasResumableOnDisk) cur.completedSegments else 0,
                                downloadedBytes = if (hasResumableOnDisk) cur.downloadedBytes else 0L,
                                speedBytesPerSec = 0L,
                                statusHint = "",
                                errorMessage = t.message?.takeIf { it.isNotBlank() }
                                    ?: tr("下载中断 (${t.javaClass.simpleName})", "Download interrupted (${t.javaClass.simpleName})")
                            )
                        }
                    }
                }
            } finally {
                speedTicker.cancel()
                synchronized(serviceLock) {
                    pauseGates.remove(taskId, pauseGate)
                    val stillOwned = activeJobs.remove(taskId, launchedJob)
                    if (stillOwned && !scheduler.isQueued(taskId)) {
                        val nextDiff = scheduler.onTaskStopped(taskId)
                        applyScheduleDiffLocked(nextDiff)
                    } else {
                        syncWakeLockLocked()
                    }
                }
                refreshForegroundNotification(force = true, allowForegroundStart = false)
                checkStopForeground()
            }
        }
        activeJobs[taskId] = launchedJob
    }

    private fun canReleasePausedWorkerMemory(task: DownloadTask?): Boolean {
        if (task == null) return true
        val isHlsTask = task.isHls || task.sourceUrl.lowercase().contains(".m3u8")
        // Resumable packed-HLS and direct HTTP `.part` tasks persist 100% of checkpoints on disk,
        // so cancelling their paused coroutine releases all worker buffers immediately without data loss.
        return !isHlsTask || !DownloadRepository.isStreamDirectMuxEnabled()
    }

    private fun pauseSingleTask(taskId: String) {
        val updated = DownloadRepository.updateTask(taskId, persist = true) { cur ->
            if (cur.status == TaskStatus.MUXING || cur.status == TaskStatus.COMPLETED) {
                cur
            } else {
                cur.copy(status = TaskStatus.PAUSED, speedBytesPerSec = 0L, statusHint = "")
            }
        }
        if (updated?.status == TaskStatus.MUXING || updated?.status == TaskStatus.COMPLETED) {
            return
        }
        synchronized(serviceLock) {
            val gate = pauseGates[taskId]
            val job = activeJobs[taskId]
            if (canReleasePausedWorkerMemory(updated)) {
                pauseGates.remove(taskId)?.resume()
                activeJobs.remove(taskId)?.cancel()
            } else if (gate != null && job?.isActive == true) {
                gate.pause()
            } else {
                pauseGates.remove(taskId)
                activeJobs.remove(taskId)?.cancel()
            }
            val diff = scheduler.onTaskStopped(taskId)
            applyScheduleDiffLocked(diff)
        }
        refreshForegroundNotification(force = true, allowForegroundStart = false)
        checkStopForeground()
    }

    private fun pauseAllTasks() {
        synchronized(serviceLock) {
            val (affectedIds, diff) = scheduler.pauseAllNetworkAndQueued()
            val repoDownloadOrQueuedIds = DownloadRepository.tasks.value
                .filter { it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.QUEUED }
                .map { it.id }
            val allToPause = LinkedHashSet<String>(affectedIds.size + repoDownloadOrQueuedIds.size).apply {
                addAll(affectedIds)
                addAll(repoDownloadOrQueuedIds)
            }
            for (id in allToPause) {
                val updated = DownloadRepository.updateTask(id, persist = true) { cur ->
                    if (cur.status == TaskStatus.DOWNLOADING || cur.status == TaskStatus.QUEUED) {
                        cur.copy(status = TaskStatus.PAUSED, speedBytesPerSec = 0L, statusHint = "")
                    } else {
                        cur
                    }
                }
                val gate = pauseGates[id]
                val job = activeJobs[id]
                if (canReleasePausedWorkerMemory(updated)) {
                    pauseGates.remove(id)?.resume()
                    activeJobs.remove(id)?.cancel()
                } else if (gate != null && job?.isActive == true) {
                    gate.pause()
                } else {
                    pauseGates.remove(id)
                    activeJobs.remove(id)?.cancel()
                }
            }
            DownloadRepository.updateQueuedOrder(diff.queuedSnapshot)
            syncWakeLockLocked()
        }
        refreshForegroundNotification(force = true, allowForegroundStart = false)
        checkStopForeground()
    }

    private fun cancelTaskJobs(taskIds: Set<String>, deleteFile: Boolean) {
        synchronized(serviceLock) {
            val workers = taskIds.mapNotNull { id ->
                val job = activeJobs.remove(id)
                job?.cancel()
                pauseGates.remove(id)?.resume()
                job
            }
            val removed = DownloadRepository.removeTaskRecords(taskIds)
            applyScheduleDiffLocked(scheduler.onTasksStopped(taskIds))
            if (removed.isNotEmpty()) {
                pendingCleanups++
                DownloadTaskFiles.cleanAfterStop(applicationContext, removed, workers, deleteFile)
                    .invokeOnCompletion {
                        synchronized(serviceLock) { pendingCleanups-- }
                        checkStopForeground()
                    }
            }
        }
        refreshForegroundNotification(force = true, allowForegroundStart = false)
        checkStopForeground()
    }

    private fun syncWakeLockLocked() {
        val needWake = scheduler.activeDownloadCount() > 0 || scheduler.activeMuxingCount() > 0
        if (needWake) {
            var wl = wakeLock
            if (wl == null) {
                val pm = getSystemService(PowerManager::class.java)
                wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FastVideo:DownloadEngine")?.apply {
                    setReferenceCounted(false)
                }
                wakeLock = wl
            }
            if (wl != null && !wl.isHeld) {
                runCatching { wl.acquire(6L * 60L * 60L * 1000L) }
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        if (wl.isHeld) {
            runCatching { wl.release() }
        }
    }

    private fun checkStopForeground() {
        val shouldStopFg: Boolean
        val shouldStopSelf: Boolean
        synchronized(serviceLock) {
            val hasUnpausedRunning = activeJobs.entries.any { (id, job) ->
                job.isActive && pauseGates[id]?.isPaused != true
            }
            shouldStopFg = !hasUnpausedRunning && scheduler.activeDownloadCount() == 0 && scheduler.activeMuxingCount() == 0
            shouldStopSelf = shouldStopFg && activeJobs.isEmpty() && scheduler.queuedCount() == 0 && pendingCleanups == 0
            if (shouldStopFg) {
                releaseWakeLock()
            }
        }
        if (shouldStopFg) {
            isForegroundPromoted.set(false)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
        if (shouldStopSelf) {
            stopSelf()
        }
    }

    private fun ensureForegroundCompliance(fromStartCommand: Boolean) {
        if (!fromStartCommand && isForegroundPromoted.get()) return
        val (title, sub) = buildNotificationSummary(focalTask = null)
        promoteForeground(title, sub)
    }

    private fun refreshForegroundNotification(
        force: Boolean,
        focalTask: DownloadTask? = null,
        allowForegroundStart: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifEmitMs.get() < 450L) {
            return
        }
        val tasks = DownloadRepository.tasks.value
        val runningOrQueued = tasks.any {
            it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.MUXING || it.status == TaskStatus.QUEUED
        }
        if (!runningOrQueued) return
        lastNotifEmitMs.set(now)
        val (title, sub) = buildNotificationSummary(focalTask)
        if (!isForegroundPromoted.get()) {
            if (allowForegroundStart) {
                promoteForeground(title, sub)
            }
        } else {
            val nm = getSystemService(NotificationManager::class.java)
            runCatching { nm?.notify(NOTIF_ID, buildNotification(title, sub)) }
        }
    }

    private fun buildNotificationSummary(focalTask: DownloadTask?): Pair<String, String> {
        val tasks = DownloadRepository.tasks.value
        val downloading = tasks.filter { it.status == TaskStatus.DOWNLOADING }
        val muxing = tasks.filter { it.status == TaskStatus.MUXING }
        val queuedCount = tasks.count { it.status == TaskStatus.QUEUED }
        val activeTotal = downloading.size + muxing.size

        if (activeTotal == 1 && queuedCount == 0) {
            val single = focalTask?.takeIf {
                it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.MUXING
            } ?: downloading.firstOrNull() ?: muxing.first()
            val sub = when {
                single.statusHint.isNotBlank() -> "${single.progressPercent}% · ${single.statusHint}"
                single.status == TaskStatus.MUXING -> "${single.progressPercent}% · " + tr("混流封装 MP4 中...", "Muxing MP4...")
                single.speedBytesPerSec > 0L -> "${single.progressPercent}% · ${StoragePaths.formatBytes(single.speedBytesPerSec)}/s"
                else -> {
                    val th = DownloadRepository.threadCount.value
                    "${single.progressPercent}% · " + tr("正在连接 (${th}线程)...", "Connecting (${th}T)...")
                }
            }
            return single.title to sub
        }

        if (activeTotal == 0) {
            return "FastVideo" to tr("正在调度下载队列...", "Scheduling download queue...")
        }

        val title = when {
            downloading.isNotEmpty() && queuedCount > 0 ->
                tr("正在下载 ${downloading.size} 个任务（排队 $queuedCount 个）", "Downloading ${downloading.size} ($queuedCount queued)")
            downloading.isNotEmpty() ->
                tr("正在并行下载 ${downloading.size} 个视频", "Downloading ${downloading.size} videos")
            queuedCount > 0 ->
                tr("正在封装 ${muxing.size} 个视频（排队 $queuedCount 个）", "Muxing ${muxing.size} ($queuedCount queued)")
            else ->
                tr("正在封装 ${muxing.size} 个视频", "Muxing ${muxing.size} videos")
        }

        val totalSpeed = downloading.sumOf { it.speedBytesPerSec }
        val muxSuffix = if (muxing.isNotEmpty() && downloading.isNotEmpty()) {
            tr(" · ${muxing.size} 个封装中", " · ${muxing.size} muxing")
        } else ""
        val sub = if (downloading.isNotEmpty()) {
            val spdLabel = if (totalSpeed > 0L) {
                tr("总速度 ${StoragePaths.formatBytes(totalSpeed)}/s", "Total ${StoragePaths.formatBytes(totalSpeed)}/s")
            } else {
                tr("正在建立高速连接...", "Connecting...")
            }
            "$spdLabel$muxSuffix"
        } else {
            val firstMux = muxing.first()
            "${firstMux.progressPercent}% · " + (firstMux.statusHint.ifBlank { tr("正在按卷高速封装 MP4...", "Muxing MP4...") })
        }
        return title to sub
    }

    private fun promoteForeground(title: String, subText: String) {
        val notif = buildNotification(title, subText)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isForegroundPromoted.set(true)
        }
    }

    private fun buildNotification(title: String, subText: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).putExtra("open_tab", 1),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, FastVideoApp.CHANNEL_DOWNLOAD)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onDestroy() {
        releaseWakeLock()
        isForegroundPromoted.set(false)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 2026
        private const val ACTION_START = "com.jinbit.fastvideo.START"
        private const val ACTION_PRIORITIZE = "com.jinbit.fastvideo.PRIORITIZE"
        private const val ACTION_PAUSE = "com.jinbit.fastvideo.PAUSE"
        private const val ACTION_PAUSE_ALL = "com.jinbit.fastvideo.PAUSE_ALL"
        private const val ACTION_RESUME_ALL = "com.jinbit.fastvideo.RESUME_ALL"
        private const val ACTION_CANCEL = "com.jinbit.fastvideo.CANCEL"
        private const val ACTION_UPDATE_CONCURRENCY = "com.jinbit.fastvideo.UPDATE_CONCURRENCY"
        private const val EXTRA_TASK_ID = "task_id"
        private const val EXTRA_TASK_IDS = "task_ids"
        private const val EXTRA_FORCE_RESTART = "force_restart"
        private const val EXTRA_DELETE_FILE = "delete_file"
        private const val EXTRA_MAX_CONCURRENT = "max_concurrent"

        private fun startForegroundCompat(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun enqueueAndStart(context: Context, task: DownloadTask, forceRestart: Boolean = false) {
            val prepared = DownloadRepository.prepareTaskForEnqueue(task, forceRestart = forceRestart) ?: return
            startForegroundCompat(
                context,
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_TASK_ID, prepared.id)
                    putExtra(EXTRA_FORCE_RESTART, forceRestart)
                }
            )
        }

        fun resumeById(context: Context, taskId: String) {
            val prepared = DownloadRepository.prepareTaskForResumeOrPrioritizeById(taskId) ?: return
            startForegroundCompat(
                context,
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_TASK_ID, prepared.id)
                    putExtra(EXTRA_FORCE_RESTART, false)
                }
            )
        }

        fun prioritize(context: Context, task: DownloadTask) {
            prioritizeById(context, task.id)
        }

        fun prioritizeById(context: Context, taskId: String) {
            val prepared = DownloadRepository.prepareTaskForResumeOrPrioritizeById(taskId) ?: return
            startForegroundCompat(
                context,
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_PRIORITIZE
                    putExtra(EXTRA_TASK_ID, prepared.id)
                }
            )
        }

        fun pause(context: Context, taskId: String) {
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_TASK_ID, taskId)
                }
            )
        }

        fun pauseAll(context: Context) {
            val hasRunningOrQueued = DownloadRepository.tasks.value.any {
                it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.QUEUED
            }
            if (!hasRunningOrQueued) return
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_PAUSE_ALL
                }
            )
        }

        fun resumeAll(context: Context) {
            val hasResumable = DownloadRepository.tasks.value.any {
                it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED
            }
            if (!hasResumable) return
            startForegroundCompat(
                context,
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_RESUME_ALL
                }
            )
        }

        fun cancel(context: Context, taskId: String, deleteFile: Boolean = true) =
            cancelBatch(context, listOf(taskId), deleteFile)

        fun cancelBatch(context: Context, taskIds: List<String>, deleteFile: Boolean) {
            if (taskIds.isEmpty()) return
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putStringArrayListExtra(EXTRA_TASK_IDS, ArrayList(taskIds))
                    putExtra(EXTRA_DELETE_FILE, deleteFile)
                }
            )
        }

        fun onMaxConcurrentChanged(context: Context, newLimit: Int) {
            val clamped = DownloadQueueScheduler.clampConcurrency(newLimit)
            val hasActiveOrQueued = DownloadRepository.tasks.value.any {
                it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.QUEUED || it.status == TaskStatus.MUXING
            }
            if (!hasActiveOrQueued) return
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_UPDATE_CONCURRENCY
                    putExtra(EXTRA_MAX_CONCURRENT, clamped)
                }
            )
        }
    }
}
