package com.jinbit.fastvideo.ui

import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.TaskStatus

internal fun selectedDownloads(tasks: List<DownloadTask>) = SelectionSummary(
    bytes = tasks.sumOf { it.downloadedBytes.coerceAtLeast(0L) },
    unfinished = tasks.count { it.status != TaskStatus.COMPLETED }
)

// Progress can change while a dialog is open. Completion changes what will be deleted.
internal fun sameDownload(old: DownloadTask, current: DownloadTask): Boolean =
    old.id == current.id && old.createdAt == current.createdAt && old.targetPath == current.targetPath &&
        (old.status == TaskStatus.COMPLETED) == (current.status == TaskStatus.COMPLETED)

internal fun sameLocalVideo(old: LocalVideoItem, current: LocalVideoItem): Boolean =
    old.file.absolutePath == current.file.absolutePath &&
        old.sizeBytes == current.sizeBytes && old.lastModified == current.lastModified
