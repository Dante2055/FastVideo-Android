package com.jinbit.fastvideo.model

import android.os.Environment
import com.jinbit.fastvideo.ui.tr
import java.io.File
import java.util.Locale

data class MediaVariant(
    val label: String,
    val height: Int,
    val bandwidth: Long,
    val estimatedBytes: Long,
    val url: String,
    val isHls: Boolean,
    val audioUrl: String? = null
)

data class SniffedMediaGroup(
    val id: String,
    val pageUrl: String,
    var pageTitle: String,
    var customTitle: String,
    var durationSec: Long,
    var thumbnailUrl: String?,
    val variants: MutableList<MediaVariant>,
    val headers: Map<String, String>,
    val createdAt: Long = System.currentTimeMillis()
) {
    val displayTitle: String
        get() = customTitle.ifBlank { pageTitle.ifBlank { tr("网页视频_${id.takeLast(6)}", "Video_${id.takeLast(6)}") } }

    val maxEstimatedBytes: Long
        get() = variants.maxOfOrNull { it.estimatedBytes } ?: 0L

    val maxHeight: Int
        get() = variants.maxOfOrNull { it.height } ?: 0

    val bestResolutionLabel: String
        get() = variants.firstOrNull()?.label.orEmpty()

    /**
     * Real duration in seconds when available; otherwise estimates equivalent duration
     * from file size (~1.5 Mbps = 192 KB/s) so large direct MP4 movies rank ahead of short clips.
     */
    val effectiveDurationSec: Long
        get() = when {
            durationSec > 0L -> durationSec
            maxEstimatedBytes > 0L -> (maxEstimatedBytes / (192L * 1024L)).coerceAtLeast(1L)
            else -> 0L
        }

    val isFeatureLength: Boolean
        get() = durationSec >= 60L || (durationSec <= 0L && maxEstimatedBytes >= 20L * 1024L * 1024L)

    val isShortNoiseClip: Boolean
        get() = (durationSec in 1L..15L) ||
            (durationSec <= 0L && maxEstimatedBytes in 1L until (2L * 1024L * 1024L))
}

enum class TaskStatus {
    QUEUED,
    DOWNLOADING,
    MUXING,
    PAUSED,
    COMPLETED,
    FAILED
}

data class DownloadTask(
    val id: String,
    val title: String,
    val resolutionLabel: String,
    val sourceUrl: String,
    val audioUrl: String? = null,
    val pageUrl: String = "",
    val isHls: Boolean,
    val headers: Map<String, String>,
    val targetPath: String,
    val status: TaskStatus = TaskStatus.QUEUED,
    val totalSegments: Int = 0,
    val completedSegments: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusHint: String = "",
    val errorMessage: String = "",
    val createdAt: Long = System.currentTimeMillis()
) {
    val effectivePageUrl: String
        get() {
            if (pageUrl.startsWith("http://") || pageUrl.startsWith("https://")) return pageUrl
            val ref = headers["Referer"] ?: headers["referer"] ?: ""
            if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
            return ""
        }

    val progressPercent: Int
        get() = when {
            status == TaskStatus.COMPLETED -> 100
            totalSegments > 0 -> ((completedSegments * 100L) / totalSegments).toInt().coerceIn(0, 99)
            totalBytes > 0L -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
            else -> 0
        }
}

data class BookmarkItem(
    val title: String,
    val url: String
)

data class LocalVideoItem(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
    var durationMs: Long = -1L,
    var resolution: String = "",
    val folderLabel: String = ""
)

data class CachedVideoMeta(
    val durationMs: Long,
    val resolution: String,
    val isLandscape: Boolean? = null
)

object StoragePaths {
    private val ILLEGAL_FILENAME_CHARS_REGEX = Regex("[\\\\/:*?\"<>|\\r\\n\\t]")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val EPISODE_CODE_REGEX = Regex("^([A-Za-z]{2,6}-\\d{2,5})")
    private val RES_SUFFIX_DOT_REGEX = Regex("_\\d{3,4}P\\.", RegexOption.IGNORE_CASE)
    private val RES_TIER_NAME_REGEX = Regex(
        "(?:^|[\\[_\\-\\s])(4K|2K|2160P|1440P|1080P|720P|540P|480P|360P)(?:$|[\\]_\\-\\s])",
        RegexOption.IGNORE_CASE
    )

    fun fastVideoDir(): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "FastVideo"
        )
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun allScanDirs(): List<File> {
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return listOf(
            File(dl, "FastVideo"),
            File(dl, "AnyPlay/Downloader"),
            File(dl, "VideoDownloader")
        )
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(ILLEGAL_FILENAME_CHARS_REGEX, "_")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .trim('.')
        val capped = if (cleaned.length > 90) cleaned.substring(0, 90).trim() else cleaned
        return capped.ifBlank { "video_${System.currentTimeMillis()}" }
    }

    fun targetMp4File(title: String, resolutionLabel: String): File {
        val base = sanitizeFileName(title)
        val suffix = if (resolutionLabel.isNotBlank() &&
            !base.endsWith("_$resolutionLabel", ignoreCase = true) &&
            resolutionLabel != "源画质" &&
            !resolutionLabel.equals("Source", ignoreCase = true)
        ) {
            "_$resolutionLabel"
        } else {
            ""
        }
        return File(fastVideoDir(), "$base$suffix.mp4")
    }

    /**
     * Checks whether a given title + resolution already exists locally (either exact
     * `<title>_<res>.mp4`/`.ts` or `<title>.mp4` or prefix-matched code like `EP-01`).
     */
    fun findExistingDownloadedFile(title: String, resolutionLabel: String): File? {
        val dir = fastVideoDir()
        if (!dir.exists()) return null
        val base = sanitizeFileName(title)
        val exactMp4 = File(dir, "${base}_${resolutionLabel}.mp4")
        if (exactMp4.exists() && exactMp4.length() > 0L) return exactMp4
        val exactTs = File(dir, "${base}_${resolutionLabel}.ts")
        if (exactTs.exists() && exactTs.length() > 0L) return exactTs
        val plainMp4 = File(dir, "$base.mp4")
        if (plainMp4.exists() && plainMp4.length() > 0L && (resolutionLabel == "1080P" || resolutionLabel == "源画质")) {
            return plainMp4
        }
        // Check standard prefix ID (e.g., EP-01 / CLIP-102) if title starts with an episode/media code
        val codeMatch = EPISODE_CODE_REGEX.find(base)?.groupValues?.getOrNull(1)
        if (!codeMatch.isNullOrBlank()) {
            val files = dir.listFiles() ?: return null
            for (f in files) {
                if (!f.isFile || f.length() <= 0L) continue
                val n = f.name
                if (n.endsWith(".temp", true) || n.endsWith(".part", true)) continue
                if (n.startsWith(codeMatch, ignoreCase = true)) {
                    if (n.contains("_${resolutionLabel}.", ignoreCase = true)) return f
                    if (!n.contains(RES_SUFFIX_DOT_REGEX) && resolutionLabel == "1080P") {
                        return f
                    }
                }
            }
        }
        return null
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "--"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            else -> String.format(Locale.US, "%.0f KB", bytes / kb)
        }
    }

    fun formatDurationSec(sec: Long): String {
        if (sec <= 0L) return "--:--"
        return formatPositionSec(sec)
    }

    fun formatPositionSec(sec: Long): String {
        if (sec < 0L) return "--:--"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    /**
     * Maps decoded video pixel dimensions (landscape, portrait, or cinemascope 2.39:1)
     * to standard resolution tier labels (`4K`, `2K`, `1080P`, `720P`, `540P`, `480P`, `360P`).
     */
    fun resolutionLabelOf(width: Int, height: Int): String {
        if (width <= 0 || height <= 0) return ""
        val longSide = maxOf(width, height)
        val shortSide = minOf(width, height)
        return when {
            longSide >= 3800 || shortSide >= 2100 -> "4K"
            longSide >= 2500 || shortSide >= 1400 -> "2K"
            longSide >= 1900 || shortSide >= 1000 -> "1080P"
            longSide >= 1200 || shortSide >= 700 -> "720P"
            longSide >= 950 || shortSide >= 520 -> "540P"
            longSide >= 800 || shortSide >= 460 -> "480P"
            else -> "360P"
        }
    }

    fun guessResolutionFromName(nameWithoutExt: String): String {
        val m = RES_TIER_NAME_REGEX
            .find(nameWithoutExt)
            ?.groupValues
            ?.getOrNull(1)
            ?.uppercase(Locale.US)
            ?: return ""
        return when (m) {
            "2160P" -> "4K"
            "1440P" -> "2K"
            else -> m
        }
    }
}
