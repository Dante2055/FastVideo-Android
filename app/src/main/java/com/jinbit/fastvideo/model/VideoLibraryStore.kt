package com.jinbit.fastvideo.model

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Fast binary disk persistence & shared in-process memory cache for the Local Video Library
 * so both MainActivity (VideosViewController) and PlayerActivity (playlist drawer) share
 * instant 0ms video lists and pre-uploaded GPU thumbnails without redundant disk/FUSE scans.
 */
object VideoLibraryStore {

    private const val FILE_NAME = "video_library_index_v1.bin"
    private const val MAGIC = 0x46564958 // "FVIX"
    private const val SCHEMA_VERSION = 1

    @Volatile
    private var memorySnapshot: PersistedLibrarySnapshot? = null

    private val thumbCacheKb: Int = ((Runtime.getRuntime().maxMemory() / 1024L) / 7L)
        .toInt()
        .coerceIn(32 * 1024, 64 * 1024)

    val sharedThumbCache = object : LruCache<String, Bitmap>(thumbCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    val sharedDurationCache = ConcurrentHashMap<String, Long>()

    data class PersistedLibrarySnapshot(
        val includeHiddenAndNomedia: Boolean,
        val savedAtMs: Long,
        val maxMediaStoreDateAddedSec: Long,
        val knownDirMtimes: Map<String, Long>,
        val knownRootPaths: Set<String>,
        val videos: List<LocalVideoItem>
    )

    fun load(context: Context): PersistedLibrarySnapshot? {
        memorySnapshot?.let { return it }
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists() || file.length() < 16L) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 16 * 1024)).use { dis ->
                if (dis.readInt() != MAGIC) return null
                if (dis.readInt() != SCHEMA_VERSION) return null
                val includeHidden = dis.readBoolean()
                val savedAtMs = dis.readLong()
                val maxDateAdded = dis.readLong()

                val rootCount = dis.readInt()
                if (rootCount !in 0..256) throw IOException("Invalid rootCount: $rootCount")
                val roots = HashSet<String>(rootCount)
                repeat(rootCount) {
                    roots.add(dis.readUTF())
                }

                val dirCount = dis.readInt()
                if (dirCount !in 0..16_384) throw IOException("Invalid dirCount: $dirCount")
                val dirMtimes = LinkedHashMap<String, Long>(dirCount)
                repeat(dirCount) {
                    val dPath = dis.readUTF()
                    val mtime = dis.readLong()
                    dirMtimes[dPath] = mtime
                }

                val videoCount = dis.readInt()
                if (videoCount !in 0..100_000) throw IOException("Invalid videoCount: $videoCount")
                val list = ArrayList<LocalVideoItem>(videoCount)
                repeat(videoCount) {
                    val absPath = dis.readUTF()
                    val name = dis.readUTF()
                    val sizeBytes = dis.readLong()
                    val lastModified = dis.readLong()
                    val durationMs = dis.readLong()
                    val resolution = dis.readUTF()
                    val folderLabel = dis.readUTF()
                    list.add(
                        LocalVideoItem(
                            file = File(absPath),
                            name = name,
                            sizeBytes = sizeBytes,
                            lastModified = lastModified,
                            durationMs = durationMs,
                            resolution = resolution,
                            folderLabel = folderLabel
                        )
                    )
                }

                PersistedLibrarySnapshot(
                    includeHiddenAndNomedia = includeHidden,
                    savedAtMs = savedAtMs,
                    maxMediaStoreDateAddedSec = maxDateAdded,
                    knownDirMtimes = dirMtimes,
                    knownRootPaths = roots,
                    videos = list
                ).also { memorySnapshot = it }
            }
        } catch (_: Exception) {
            runCatching { file.delete() }
            null
        }
    }

    fun save(
        context: Context,
        includeHiddenAndNomedia: Boolean,
        maxMediaStoreDateAddedSec: Long,
        roots: List<StorageVolumeRoot>,
        videos: List<LocalVideoItem>
    ) {
        val target = File(context.filesDir, FILE_NAME)
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        try {
            val dirMtimes = LinkedHashMap<String, Long>()
            // Always track FastVideo's own download directories even when currently empty
            for (fvDir in StoragePaths.allScanDirs()) {
                if (fvDir.exists() && fvDir.isDirectory) {
                    val canon = try { fvDir.canonicalPath } catch (_: Exception) { fvDir.absolutePath }
                    dirMtimes[canon] = fvDir.lastModified()
                }
            }
            val parentCanonCache = HashMap<String, String>(64)
            for (v in videos) {
                val p = v.file.parentFile ?: continue
                val canon = parentCanonCache.getOrPut(p.absolutePath) {
                    try { p.canonicalPath } catch (_: Exception) { p.absolutePath }
                }
                if (canon !in dirMtimes) {
                    dirMtimes[canon] = p.lastModified()
                }
            }

            val savedAtMs = System.currentTimeMillis()
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 16 * 1024)).use { dos ->
                dos.writeInt(MAGIC)
                dos.writeInt(SCHEMA_VERSION)
                dos.writeBoolean(includeHiddenAndNomedia)
                dos.writeLong(savedAtMs)
                dos.writeLong(maxMediaStoreDateAddedSec)

                dos.writeInt(roots.size)
                for (r in roots) {
                    dos.writeUTF(r.canonicalRoot)
                }

                dos.writeInt(dirMtimes.size)
                for ((path, mtime) in dirMtimes) {
                    dos.writeUTF(path)
                    dos.writeLong(mtime)
                }

                dos.writeInt(videos.size)
                for (v in videos) {
                    dos.writeUTF(v.file.absolutePath)
                    dos.writeUTF(v.name)
                    dos.writeLong(v.sizeBytes)
                    dos.writeLong(v.lastModified)
                    dos.writeLong(v.durationMs)
                    dos.writeUTF(v.resolution)
                    dos.writeUTF(v.folderLabel)
                }
                dos.flush()
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            memorySnapshot = PersistedLibrarySnapshot(
                includeHiddenAndNomedia = includeHiddenAndNomedia,
                savedAtMs = savedAtMs,
                maxMediaStoreDateAddedSec = maxMediaStoreDateAddedSec,
                knownDirMtimes = dirMtimes,
                knownRootPaths = roots.mapTo(HashSet()) { it.canonicalRoot },
                videos = ArrayList(videos)
            )
        } catch (_: Exception) {
            runCatching { tmp.delete() }
        }
    }

    fun getCachedAllVideos(context: Context, includeHiddenAndNomedia: Boolean): List<LocalVideoItem>? {
        val snap = memorySnapshot ?: load(context) ?: return null
        if (snap.includeHiddenAndNomedia != includeHiddenAndNomedia || snap.videos.isEmpty()) return null
        return snap.videos
    }

    fun getCachedFolderVideos(
        context: Context,
        folder: File,
        ensureFile: File? = null
    ): List<LocalVideoItem>? {
        val snap = memorySnapshot ?: load(context) ?: return null
        if (snap.videos.isEmpty()) return null
        val folderAbs = folder.absolutePath
        val folderCanon = try { folder.canonicalPath } catch (_: Exception) { folderAbs }
        val savedMtime = snap.knownDirMtimes[folderCanon] ?: snap.knownDirMtimes[folderAbs]
        if (savedMtime == null || folder.lastModified() != savedMtime) {
            return null
        }
        val out = ArrayList<LocalVideoItem>()
        for (v in snap.videos) {
            val parentPath = v.file.parent ?: continue
            if ((parentPath == folderAbs || parentPath == folderCanon) && v.file.exists()) {
                out.add(v)
            }
        }
        if (out.isEmpty()) return null
        if (ensureFile != null && ensureFile.exists()) {
            val ensureAbs = ensureFile.absolutePath
            if (out.none { it.file.absolutePath == ensureAbs }) {
                out.add(
                    LocalVideoItem(
                        file = ensureFile,
                        name = ensureFile.nameWithoutExtension,
                        sizeBytes = ensureFile.length(),
                        lastModified = ensureFile.lastModified(),
                        durationMs = sharedDurationCache[ensureAbs] ?: -1L,
                        resolution = StoragePaths.guessResolutionFromName(ensureFile.nameWithoutExtension),
                        folderLabel = out.first().folderLabel
                    )
                )
            }
        }
        return out
    }

    fun queryCurrentMaxMediaStoreDateAdded(context: Context): Long {
        var maxAdded = 0L
        try {
            val queryArgs = Bundle().apply {
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Video.Media.DATE_ADDED))
                putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            }
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media.DATE_ADDED),
                queryArgs,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    maxAdded = c.getLong(0)
                }
            }
        } catch (_: Exception) {
        }
        return maxAdded
    }
}
