package com.jinbit.fastvideo.ui

import android.content.Context
import android.media.MediaScannerConnection
import android.provider.MediaStore
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.LocalVideoScanner
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Shared by single and multi-select deletion. The caller runs this on Dispatchers.IO. */
internal object LocalVideoDeletion {
    private val subtitleExtensions = setOf("srt", "vtt", "ass", "ssa")

    data class Result(
        val deletedPaths: List<String>,
        val failedPaths: Set<String>,
        val subtitlePaths: List<String>
    ) {
        val deleted: Int get() = deletedPaths.size
        val failed: Int get() = failedPaths.size
    }

    fun delete(context: Context, items: List<LocalVideoItem>): Result {
        val result = deleteFiles(items) { file ->
            context.contentResolver.delete(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(file.absolutePath)
            ) > 0
        }
        if (result.deleted > 0) {
            result.deletedPaths.forEach(DownloadRepository::clearResumePosition)
            val scanPaths = result.deletedPaths + result.subtitlePaths
            runCatching { MediaScannerConnection.scanFile(context, scanPaths.toTypedArray(), null, null) }
        }
        return result
    }

    internal fun deleteFiles(
        items: List<LocalVideoItem>,
        deleteViaMediaStore: (File) -> Boolean = { false }
    ): Result {
        val failed = linkedSetOf<String>()
        val removed = ArrayList<File>()
        for (item in items.distinctBy { it.file.absolutePath }) {
            val file = item.file
            val deleted = runCatching {
                // A path from the library snapshot may have been reused since confirmation.
                item.matchesFile() &&
                    (file.delete() || (item.matchesFile() && deleteViaMediaStore(file))) &&
                    Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            }.getOrDefault(false)
            if (deleted) {
                removed.add(file)
            } else {
                failed.add(file.absolutePath)
            }
        }

        // Scan each folder once, after all video removals, so other videos keep their subtitles.
        val subtitlePaths = ArrayList<String>()
        val skipped = failed.map { File(it) }.groupBy({ it.parentFile }, { it.nameWithoutExtension.lowercase() })
        for ((folder, videos) in removed.groupBy { it.parentFile }) {
            val siblings = runCatching { folder?.listFiles() }.getOrNull() ?: continue
            val deletedBases = videos.mapTo(HashSet()) { it.nameWithoutExtension.lowercase() }
            val remainingBases = siblings.asSequence().filter { it.extension.lowercase() in LocalVideoScanner.VIDEO_EXTS }
                .mapTo(HashSet()) { it.nameWithoutExtension.lowercase() }
            remainingBases.addAll(skipped[folder].orEmpty())
            for (sibling in siblings) {
                if (sibling.extension.lowercase() !in subtitleExtensions) continue
                if (!belongsToDeletedVideo(sibling.nameWithoutExtension, deletedBases, remainingBases)) continue
                val removedSubtitle = runCatching {
                    Files.isRegularFile(sibling.toPath(), LinkOption.NOFOLLOW_LINKS) && sibling.delete()
                }.getOrDefault(false)
                if (removedSubtitle) subtitlePaths.add(sibling.absolutePath)
            }
        }
        return Result(removed.map { it.absolutePath }, failed, subtitlePaths)
    }

    private fun LocalVideoItem.matchesFile(): Boolean =
        file.extension.lowercase() in LocalVideoScanner.VIDEO_EXTS &&
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            file.length() == sizeBytes && file.lastModified() == lastModified

    // Resolve the most specific stem first: "clip_02.en.srt" belongs to clip_02 before clip.
    private fun belongsToDeletedVideo(name: String, deleted: Set<String>, remaining: Set<String>): Boolean {
        var base = name.lowercase()
        while (base.isNotEmpty()) {
            if (base in remaining) return false
            if (base in deleted) return true
            val separator = maxOf(base.lastIndexOf('.'), base.lastIndexOf('_'))
            if (separator < 0) return false
            base = base.substring(0, separator)
        }
        return false
    }
}
