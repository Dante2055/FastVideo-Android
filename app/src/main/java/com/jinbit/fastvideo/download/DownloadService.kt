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
import java.util.concurrent.atomic.AtomicLong

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pauseGates = ConcurrentHashMap<String, HlsMuxDownloader.TaskPauseGate>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                val forceRestart = intent.getBooleanExtra(EXTRA_FORCE_RESTART, false)
                startTaskJob(id, forceRestart)
            }
            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                pauseTaskJob(id)
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                cancelTaskJob(id, deleteFile = true)
            }
        }
        return START_NOT_STICKY
    }

    private fun startTaskJob(taskId: String, forceRestart: Boolean = false) {
        if (forceRestart) {
            pauseGates.remove(taskId)?.resume()
            activeJobs.remove(taskId)?.cancel()
        } else if (activeJobs.containsKey(taskId)) {
            val existingGate = pauseGates[taskId]
            if (existingGate != null && existingGate.isPaused && activeJobs[taskId]?.isActive == true) {
                val resumed = DownloadRepository.updateTask(taskId, persist = true) {
                    it.copy(status = TaskStatus.DOWNLOADING, statusHint = "", errorMessage = "", speedBytesPerSec = 0L)
                } ?: return
                val curThreads = DownloadRepository.threadCount.value
                promoteForeground(
                    resumed.title,
                    tr("${resumed.progressPercent}% · 正在继续下载 (${curThreads}线程)...", "${resumed.progressPercent}% · Resuming (${curThreads}T)...")
                )
                existingGate.resume()
            }
            return
        }
        val initialTask = DownloadRepository.updateTask(taskId, persist = true) {
            it.copy(status = TaskStatus.DOWNLOADING, statusHint = "", errorMessage = "", speedBytesPerSec = 0L)
        } ?: return

        val pauseGate = HlsMuxDownloader.TaskPauseGate()
        pauseGates[taskId] = pauseGate

        val initThreads = DownloadRepository.threadCount.value
        promoteForeground(
            initialTask.title,
            if (initThreads <= 1) tr("正在建立单线程顺序连接...", "Connecting (1 thread)...") else tr("正在建立多线程高速连接...", "Connecting ($initThreads threads)...")
        )

        val job = scope.launch {
            val netBytesAccum = AtomicLong(0L)
            val currentSpeedBps = AtomicLong(0L)
            var lastSpeedTime = System.currentTimeMillis()
            var lastNetSnapshot = 0L
            var lastUiEmit = 0L

            val speedTicker = launch {
                while (isActive) {
                    delay(1000L)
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
                            if (networkDeltaBytes > 0L) {
                                netBytesAccum.addAndGet(networkDeltaBytes)
                            }
                            if (pauseGate.isPaused) {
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
                                if (pauseGate.isPaused || cur.status == TaskStatus.PAUSED) {
                                    cur
                                } else {
                                    cur.copy(
                                        status = nextStatus,
                                        completedSegments = completedSegs,
                                        totalSegments = totalSegs,
                                        downloadedBytes = downloadedBytes,
                                        totalBytes = if (totalBytes > 0L) totalBytes else cur.totalBytes,
                                        speedBytesPerSec = if (isMuxing) 0L else currentSpeedBps.get(),
                                        statusHint = statusHint
                                    )
                                }
                            }
                            if (updated != null && !pauseGate.isPaused && updated.status != TaskStatus.PAUSED) {
                                val sub = when {
                                    statusHint.isNotBlank() -> "${updated.progressPercent}% · $statusHint"
                                    else -> {
                                        val spdStr = StoragePaths.formatBytes(updated.speedBytesPerSec) + "/s"
                                        "${updated.progressPercent}% · $spdStr"
                                    }
                                }
                                updateNotification(updated.title, sub)
                            }
                        }
                    }
                )
                speedTicker.cancelAndJoin()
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
            } catch (ce: CancellationException) {
                speedTicker.cancel()
                DownloadRepository.updateTask(taskId, persist = true) { cur ->
                    if (cur.status != TaskStatus.PAUSED) {
                        cur.copy(status = TaskStatus.PAUSED, speedBytesPerSec = 0L, statusHint = "")
                    } else cur.copy(speedBytesPerSec = 0L, statusHint = "")
                }
            } catch (t: Throwable) {
                speedTicker.cancel()
                DownloadRepository.updateTask(taskId, persist = true) { cur ->
                    cur.copy(
                        status = TaskStatus.FAILED,
                        speedBytesPerSec = 0L,
                        statusHint = "",
                        errorMessage = t.message?.takeIf { it.isNotBlank() } ?: tr("下载中断 (${t.javaClass.simpleName})", "Download interrupted (${t.javaClass.simpleName})")
                    )
                }
            } finally {
                speedTicker.cancel()
                pauseGates.remove(taskId)
                activeJobs.remove(taskId)
                checkStopForeground()
            }
        }
        activeJobs[taskId] = job
    }

    private fun pauseTaskJob(taskId: String) {
        DownloadRepository.updateTask(taskId, persist = true) { cur ->
            cur.copy(status = TaskStatus.PAUSED, speedBytesPerSec = 0L, statusHint = "")
        }
        val gate = pauseGates[taskId]
        if (gate != null && activeJobs[taskId]?.isActive == true) {
            gate.pause()
        } else {
            pauseGates.remove(taskId)
            activeJobs.remove(taskId)?.cancel()
        }
        checkStopForeground()
    }

    private fun cancelTaskJob(taskId: String, deleteFile: Boolean) {
        pauseGates.remove(taskId)?.resume()
        activeJobs.remove(taskId)?.cancel()
        DownloadRepository.removeTask(taskId, deleteFile)
        checkStopForeground()
    }

    private fun checkStopForeground() {
        val hasUnpausedRunning = activeJobs.entries.any { (id, job) ->
            job.isActive && pauseGates[id]?.isPaused != true
        }
        if (!hasUnpausedRunning) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        if (activeJobs.isEmpty()) {
            stopSelf()
        }
    }

    private fun promoteForeground(title: String, subText: String) {
        val notif = buildNotification(title, subText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(title: String, subText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(title, subText))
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
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 2026
        private const val ACTION_START = "com.jinbit.fastvideo.START"
        private const val ACTION_PAUSE = "com.jinbit.fastvideo.PAUSE"
        private const val ACTION_CANCEL = "com.jinbit.fastvideo.CANCEL"
        private const val EXTRA_TASK_ID = "task_id"
        private const val EXTRA_FORCE_RESTART = "force_restart"

        fun enqueueAndStart(context: Context, task: DownloadTask, forceRestart: Boolean = false) {
            DownloadRepository.upsertTask(
                task.copy(status = TaskStatus.QUEUED, statusHint = "", errorMessage = "", speedBytesPerSec = 0L),
                persist = true
            )
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK_ID, task.id)
                putExtra(EXTRA_FORCE_RESTART, forceRestart)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun pause(context: Context, taskId: String) {
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_TASK_ID, taskId)
                }
            )
        }

        fun cancel(context: Context, taskId: String) {
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_TASK_ID, taskId)
                }
            )
        }
    }
}
