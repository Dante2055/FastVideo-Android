package com.jinbit.fastvideo.download

import android.content.Context
import android.widget.Toast
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.TaskStatus
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal object DownloadTaskFiles {
    // A service can be torn down as soon as its last download stops. Keep cleanup independent.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun cleanAfterStop(
        appContext: Context,
        removed: List<DownloadTask>,
        workers: List<Job>,
        deleteOutputFile: Boolean
    ): Job = cleanupScope.launch {
        val failures = clean(removed, workers, deleteOutputFile) { id ->
            HlsMuxDownloader.taskCacheDir(appContext, id)
        }
        if (failures > 0) {
            withContext(Dispatchers.Main) {
                val message = tr("有 ${failures} 个任务的文件未能全部删除", "Some files were kept for $failures tasks")
                Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    suspend fun clean(
        removed: List<DownloadTask>,
        workers: List<Job>,
        deleteOutputFile: Boolean,
        cacheDir: (String) -> File
    ): Int {
        workers.joinAll()
        var previous: List<DownloadTask>? = null
        val retainedIds = HashSet<String>()
        val retainedFiles = HashSet<String>()
        var failures = 0
        for (task in removed) {
            if (!deleteOutputFile && task.status == TaskStatus.COMPLETED) continue
            // Recheck after workers exit and whenever a new task snapshot arrives during a long cleanup.
            val current = DownloadRepository.tasks.value
            if (current !== previous) {
                retainedIds.clear()
                retainedFiles.clear()
                for (live in current) {
                    retainedIds.add(live.id)
                    for (file in files(live, includeOutput = true)) retainedFiles.add(file.key())
                }
                previous = current
            }
            val ok = try {
                task.id !in retainedIds && delete(task, deleteOutputFile, cacheDir(task.id), retainedFiles)
            } catch (_: SecurityException) {
                false
            }
            if (!ok) failures++
        }
        return failures
    }

    fun delete(
        task: DownloadTask,
        deleteOutputFile: Boolean,
        cache: File?,
        retainedFiles: Set<String> = emptySet()
    ): Boolean {
        if (!deleteOutputFile && task.status == TaskStatus.COMPLETED) return true
        var success = true
        for (file in files(task, includeOutput = deleteOutputFile)) {
            if (!file.exists()) continue
            if (file.key() in retainedFiles || !file.isFile || (!file.delete() && file.exists())) {
                success = false
            }
        }
        if (cache != null && cache.exists() && !cache.deleteRecursively()) success = false
        return success
    }

    private fun files(task: DownloadTask, includeOutput: Boolean): List<File> = buildList {
        val target = File(task.targetPath)
        if (includeOutput) add(target)
        add(File("${task.targetPath}.part"))
        target.parentFile?.let { parent ->
            val base = target.nameWithoutExtension
            add(File(parent, "$base.ts.part"))
            if (includeOutput) add(File(parent, "$base.srt"))
        }
    }

    // Public storage may resolve different capitalizations to the same file.
    private fun File.key(): String = absoluteFile.normalize().path.lowercase(Locale.ROOT)
}
