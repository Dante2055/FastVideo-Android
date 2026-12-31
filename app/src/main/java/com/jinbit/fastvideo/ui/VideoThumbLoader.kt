package com.jinbit.fastvideo.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.view.View
import android.widget.TextView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.VideoLibraryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared thumbnail frame decoder, disk/memory cache warmer, and resolution badge styler
 * used by both [VideosViewController] and [PlayerActivity]'s playlist drawer.
 */
object VideoThumbLoader {

    data class ThumbLoadResult(
        val bitmap: Bitmap?,
        val durationMs: Long,
        val resolution: String
    )

    private val decodeSemaphore = Semaphore(3)
    private val negativeProbeSizeByPath = ConcurrentHashMap<String, Long>()

    fun thumbDirOf(context: Context): File =
        File(context.cacheDir, "video_thumbs").apply { mkdirs() }

    fun thumbCacheFile(thumbDir: File, path: String, sizeBytes: Long): File =
        File(thumbDir, "th_${path.hashCode()}_${sizeBytes}.jpg")

    fun warmDiskCachedThumbs(thumbDir: File, candidates: List<LocalVideoItem>) {
        val memCache = VideoLibraryStore.sharedThumbCache
        for (item in candidates) {
            val path = item.file.absolutePath
            if (memCache.get(path) != null) continue
            val cacheFile = thumbCacheFile(thumbDir, path, item.sizeBytes)
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                val bmp = BitmapFactory.decodeFile(cacheFile.absolutePath)
                if (bmp != null) {
                    bmp.prepareToDraw()
                    memCache.put(path, bmp)
                }
            }
        }
    }

    fun bindResolutionBadge(
        tvResBadge: TextView,
        resBadgeBg: GradientDrawable,
        res: String,
        strokePx: Int
    ) {
        if (res.isBlank()) {
            tvResBadge.visibility = View.GONE
            return
        }
        tvResBadge.text = res
        val safeStroke = strokePx.coerceAtLeast(1)
        val (textColor, fillColor, strokeColor) = when (res) {
            "4K", "2K" -> Triple(0xFFFFD166.toInt(), 0xCC0D1117.toInt(), 0x55FFD166)
            "1080P" -> Triple(0xFF38F29B.toInt(), 0xCC0B1411.toInt(), 0x5022E58A)
            else -> Triple(0xFFE6ECF2.toInt(), 0xC80E1318.toInt(), 0x36FFFFFF)
        }
        tvResBadge.setTextColor(textColor)
        resBadgeBg.setColor(fillColor)
        resBadgeBg.setStroke(safeStroke, strokeColor)
        tvResBadge.visibility = View.VISIBLE
    }

    suspend fun loadThumbAndMeta(thumbDir: File, item: LocalVideoItem): ThumbLoadResult {
        val path = item.file.absolutePath
        val result = withContext(Dispatchers.IO) {
            val cacheFile = thumbCacheFile(thumbDir, path, item.sizeBytes)
            val cachedMeta = DownloadRepository.getCachedVideoMeta(path, item.sizeBytes)
            val hasFullMeta = cachedMeta != null && (cachedMeta.durationMs > 0L || cachedMeta.resolution.isNotBlank())
            var dur = cachedMeta?.durationMs?.takeIf { it > 0L }
                ?: VideoLibraryStore.sharedDurationCache[path]?.takeIf { it > 0L }
                ?: item.durationMs
            var res = cachedMeta?.resolution?.takeIf { it.isNotBlank() } ?: item.resolution
            var probedLandscape: Boolean? = cachedMeta?.isLandscape
            var bitmap: Bitmap? = VideoLibraryStore.sharedThumbCache.get(path) ?: if (cacheFile.exists() && cacheFile.length() > 0L) {
                BitmapFactory.decodeFile(cacheFile.absolutePath)
            } else null

            val alreadyFailedSameSize = negativeProbeSizeByPath[path] == item.sizeBytes
            if (!alreadyFailedSameSize && (bitmap == null || (dur <= 0L && !hasFullMeta))) {
                decodeSemaphore.withPermit {
                    if (bitmap == null) {
                        bitmap = VideoLibraryStore.sharedThumbCache.get(path)
                            ?: if (cacheFile.exists() && cacheFile.length() > 0L) {
                                BitmapFactory.decodeFile(cacheFile.absolutePath)
                            } else null
                    }
                    val latestMeta = DownloadRepository.getCachedVideoMeta(path, item.sizeBytes)
                    if (dur <= 0L && latestMeta != null && latestMeta.durationMs > 0L) {
                        dur = latestMeta.durationMs
                    }
                    if (res.isBlank() && latestMeta != null && latestMeta.resolution.isNotBlank()) {
                        res = latestMeta.resolution
                    }
                    val stillNeedsProbe = negativeProbeSizeByPath[path] != item.sizeBytes &&
                        (bitmap == null || (dur <= 0L && (latestMeta == null || (latestMeta.durationMs <= 0L && latestMeta.resolution.isBlank()))))
                    if (!stillNeedsProbe) return@withPermit

                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(path)
                        if (dur <= 0L) {
                            dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        }
                        var vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                        var vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                        val vrot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                        val rotNorm = ((vrot % 360) + 360) % 360
                        val swapAxes = (rotNorm == 90 || rotNorm == 270)
                        if (bitmap == null || vw <= 0 || vh <= 0) {
                            val frameAt = if (dur > 20_000L) 10_000_000L else 1_000_000L
                            val dispW0 = if (swapAxes) vh else vw
                            val dispH0 = if (swapAxes) vw else vh
                            val targetW = 320
                            val targetH = if (dispW0 > 0 && dispH0 > 0) {
                                ((dispH0.toFloat() / dispW0) * targetW).toInt().coerceAtLeast(180)
                            } else 180
                            val scaled = if (dispW0 > 0 && dispH0 > 0) {
                                mmr.getScaledFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetW, targetH)
                            } else {
                                val raw = mmr.getFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                if (raw != null) {
                                    vw = raw.width
                                    vh = raw.height
                                    val h2 = ((vh.toFloat() / vw.coerceAtLeast(1)) * targetW).toInt().coerceAtLeast(180)
                                    val s = Bitmap.createScaledBitmap(raw, targetW, h2, true)
                                    if (s !== raw) raw.recycle()
                                    s
                                } else null
                            }
                            if (scaled != null && bitmap == null) {
                                bitmap = scaled
                                val tmpFile = File(thumbDir, "${cacheFile.name}.tmp")
                                runCatching {
                                    FileOutputStream(tmpFile).use { fos ->
                                        scaled.compress(Bitmap.CompressFormat.JPEG, 78, fos)
                                        fos.flush()
                                    }
                                    if (!tmpFile.renameTo(cacheFile)) {
                                        cacheFile.delete()
                                        tmpFile.renameTo(cacheFile)
                                    }
                                }.onFailure {
                                    tmpFile.delete()
                                }
                            }
                        }
                        val dispW = if (swapAxes) vh else vw
                        val dispH = if (swapAxes) vw else vh
                        if (dispW > 0 && dispH > 0) {
                            probedLandscape = dispW > dispH
                        }
                        val computedRes = StoragePaths.resolutionLabelOf(vw, vh)
                        if (computedRes.isNotBlank()) {
                            res = computedRes
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { mmr.release() } catch (_: Exception) {}
                    }
                    if (bitmap == null && dur <= 0L) {
                        if (negativeProbeSizeByPath.size > 2048) {
                            negativeProbeSizeByPath.clear()
                        }
                        negativeProbeSizeByPath[path] = item.sizeBytes
                    }
                }
            }
            if (res.isBlank()) {
                res = StoragePaths.guessResolutionFromName(item.name)
            }
            bitmap?.prepareToDraw()
            DownloadRepository.putCachedVideoMeta(path, item.sizeBytes, dur.coerceAtLeast(0L), res, probedLandscape)
            ThumbLoadResult(bitmap, dur, res)
        }

        if (result.bitmap != null) {
            VideoLibraryStore.sharedThumbCache.put(path, result.bitmap)
        }
        if (result.durationMs > 0L) {
            VideoLibraryStore.sharedDurationCache[path] = result.durationMs
            item.durationMs = result.durationMs
        }
        if (result.resolution.isNotBlank()) {
            item.resolution = result.resolution
        }
        return result
    }
}
