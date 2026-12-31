package com.jinbit.fastvideo.model

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.ui.tr
import java.io.File
import java.util.Locale

data class StorageVolumeRoot(
    val rootDir: File,
    val canonicalRoot: String,
    val label: String,
    val isRemovable: Boolean
)

data class VideoFolderBucket(
    val folderFile: File,
    val canonicalPath: String,
    val folderName: String,
    val displayPath: String,
    val isRemovable: Boolean,
    val videos: List<LocalVideoItem>,
    val totalBytes: Long,
    val latestModified: Long,
    val coverVideo: LocalVideoItem
)

object LocalVideoScanner {

    val VIDEO_EXTS = setOf(
        "mp4", "mkv", "ts", "webm", "mov", "avi", "m4v",
        "flv", "3gp", "wmv", "rmvb", "mpg", "mpeg"
    )

    // Common non-video file extensions skipped purely in memory before making expensive Android FUSE stat() syscalls
    private val NON_VIDEO_SKIP_STAT_EXTS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "svg", "ico",
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "amr", "wma",
        "pdf", "txt", "log", "json", "xml", "csv", "md", "html", "htm", "css", "js",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "apk", "dex", "so", "oat", "vdex", "art", "db", "sqlite", "journal", "wal", "shm",
        "srt", "ass", "ssa", "vtt", "lrc", "part", "temp", "tmp", "crdownload", "download"
    )

    private const val MIN_EXTERNAL_VIDEO_BYTES = 1_048_576L // 1 MB filter against chat/UI animation fragments
    private const val MAX_WALK_DEPTH = 12

    private val JUNK_DIR_NAMES = setOf(
        ".thumbnails", "thumbnails", ".trash", ".trashes", "trash",
        "\$recycle.bin", "system volume information", "lost.dir",
        ".cache", "cache", "code_cache", "webview", ".git",
        ".android_secure", "temp", "tmp", "adcache", "splash",
        "emoji", "stickers", "avatarcache", "imagecache"
    )

    private data class MediaStoreHint(
        val durationMs: Long,
        val resolution: String
    )

    fun hasAllFilesAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun discoverStorageRoots(context: Context): List<StorageVolumeRoot> {
        val roots = ArrayList<StorageVolumeRoot>()
        val seenCanonical = HashSet<String>()

        fun tryAddRoot(dir: File?, label: String, removable: Boolean) {
            if (dir == null || !dir.exists() || !dir.isDirectory) return
            val canon = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (seenCanonical.add(canon)) {
                roots.add(StorageVolumeRoot(dir, canon, label, removable))
            }
        }

        // 1. Primary shared storage (/storage/emulated/0)
        tryAddRoot(Environment.getExternalStorageDirectory(), tr("内部存储", "Internal Storage"), removable = false)

        // 2. StorageManager volumes (catches Type-C USB OTG drives & SD cards on Android 10-15+)
        try {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            if (sm != null) {
                for (sv in sm.storageVolumes) {
                    if (sv.state != Environment.MEDIA_MOUNTED && sv.state != Environment.MEDIA_MOUNTED_READ_ONLY) {
                        continue
                    }
                    val volDir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        sv.directory
                    } else {
                        runCatching {
                            val m = sv.javaClass.getMethod("getPathFile")
                            m.invoke(sv) as? File
                        }.getOrNull()
                    }
                    val desc = sv.getDescription(context)?.takeIf { it.isNotBlank() }
                        ?: if (sv.isRemovable) tr("外接存储", "USB / SD") else tr("内部存储", "Internal Storage")
                    tryAddRoot(volDir, desc, removable = sv.isRemovable)
                }
            }
        } catch (_: Exception) {
        }

        // 3. Fallback via getExternalFilesDirs (/storage/<XXXX-XXXX>/Android/data/<pkg>/files)
        try {
            for (extAppDir in ContextCompat.getExternalFilesDirs(context, null)) {
                if (extAppDir == null) continue
                val path = extAppDir.absolutePath
                val markerIdx = path.indexOf("/Android/data/")
                if (markerIdx > 0) {
                    val rootFile = File(path.substring(0, markerIdx))
                    val isPrimary = rootFile.absolutePath.contains("/emulated/")
                    tryAddRoot(rootFile, if (isPrimary) tr("内部存储", "Internal Storage") else tr("外接存储 (${rootFile.name})", "USB (${rootFile.name})"), removable = !isPrimary)
                }
            }
        } catch (_: Exception) {
        }

        // 4. Direct /storage scan when full file access allows seeing mounted OTG volumes
        try {
            val storageParent = File("/storage")
            val children = storageParent.listFiles()
            if (children != null) {
                for (child in children) {
                    val n = child.name
                    if (n == "emulated" || n == "self" || n.startsWith("enc_") || n.startsWith("knox")) continue
                    if (child.isDirectory && child.canRead()) {
                        tryAddRoot(child, tr("外接存储 ($n)", "USB ($n)"), removable = true)
                    }
                }
            }
        } catch (_: Exception) {
        }

        return roots
    }

    /**
     * Scans only FastVideo's dedicated download directories (clean default tab).
     */
    fun scanDownloadedVideos(
        durationFallback: Map<String, Long>? = null
    ): List<LocalVideoItem> {
        val seenPaths = HashSet<String>()
        val out = ArrayList<LocalVideoItem>()
        for (dir in StoragePaths.allScanDirs()) {
            if (!dir.exists() || !dir.isDirectory) continue
            val names = dir.list() ?: continue
            val dirCanon = safeCanonical(dir)
            for (name in names) {
                if (name.isEmpty() || name.startsWith(".")) continue
                val dot = name.lastIndexOf('.')
                if (dot <= 0 || dot == name.lastIndex) continue
                val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
                if (ext !in VIDEO_EXTS) continue
                val f = File(dir, name)
                if (!isValidVideoFilename(f, minBytes = 1L)) continue
                val canon = "$dirCanon/$name"
                if (seenPaths.add(canon)) {
                    out.add(buildVideoItem(f, folderLabel = "Download/${dir.name}", hint = null, durationFallback = durationFallback))
                }
            }
        }
        return out
    }

    /**
     * Ultra-fast (<2ms on IO) fingerprint of FastVideo download folders + mounted roots + MediaStore state,
     * used to skip redundant full-device filesystem walks when switching tabs.
     */
    fun computeQuickLibrarySignature(
        context: Context,
        includeHiddenAndNomedia: Boolean
    ): String {
        val sb = StringBuilder(192)
        sb.append("hid=").append(includeHiddenAndNomedia).append('|')
        for (dir in StoragePaths.allScanDirs()) {
            if (dir.exists()) {
                val count = dir.list()?.size ?: 0
                sb.append(dir.absolutePath).append(':').append(dir.lastModified()).append(':').append(count).append(';')
            }
        }
        val roots = discoverStorageRoots(context)
        for (r in roots) {
            sb.append(r.canonicalRoot).append(',')
        }
        sb.append('|')
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                for (volName in MediaStore.getExternalVolumeNames(context).sorted()) {
                    sb.append(volName).append('=').append(MediaStore.getVersion(context, volName)).append(',')
                }
            }
            val qArgs = Bundle().apply {
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Video.Media.DATE_MODIFIED))
                putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            }
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DATE_MODIFIED),
                qArgs,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    sb.append("top=").append(c.getLong(0)).append('_').append(c.getLong(1))
                }
            }
        } catch (_: Exception) {
        }
        return sb.toString()
    }

    /**
     * Scans a single specific directory (used when PlayerActivity locks playlist to the current video's folder).
     */
    fun scanSingleFolder(
        folder: File,
        context: Context? = null,
        durationFallback: Map<String, Long>? = null
    ): List<LocalVideoItem> {
        if (!folder.exists() || !folder.isDirectory) return emptyList()
        val names = folder.list() ?: return emptyList()
        val roots = if (context != null) discoverStorageRoots(context) else emptyList()
        val folderDisplay = formatFolderDisplayPath(folder, roots)
        val folderCanon = safeCanonical(folder)
        val seenPaths = HashSet<String>()
        val out = ArrayList<LocalVideoItem>()
        for (name in names) {
            if (name.isEmpty() || name.startsWith(".")) continue
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.lastIndex) continue
            val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
            if (ext !in VIDEO_EXTS) continue
            val f = File(folder, name)
            if (!isValidVideoFilename(f, minBytes = 1L)) continue
            val canon = "$folderCanon/$name"
            if (seenPaths.add(canon)) {
                out.add(buildVideoItem(f, folderLabel = folderDisplay, hint = null, durationFallback = durationFallback))
            }
        }
        return out
    }

    /**
     * Fast hybrid scan across MediaStore + all mounted internal & USB/SD storage volumes.
     */
    fun scanAllDeviceVideos(
        context: Context,
        includeHiddenAndNomedia: Boolean = DownloadRepository.isScanHiddenDirsEnabled(),
        durationFallback: Map<String, Long>? = null
    ): List<LocalVideoItem> {
        val roots = discoverStorageRoots(context)
        val fastVideoCanonDirs = StoragePaths.allScanDirs().mapTo(HashSet()) { safeCanonical(it) }
        val hints = HashMap<String, MediaStoreHint>(256)
        val mediaStoreFiles = ArrayList<File>(256)

        queryMediaStoreHintsAndFiles(context, hints, mediaStoreFiles)

        val seenPaths = HashSet<String>(512)
        val results = ArrayList<LocalVideoItem>(256)

        // 1. Always include FastVideo's own download directories first (even < 1MB test clips)
        for (dir in StoragePaths.allScanDirs()) {
            if (!dir.exists() || !dir.isDirectory) continue
            val label = formatFolderDisplayPath(dir, roots)
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!isValidVideoFilename(f, minBytes = 1L)) continue
                val canon = safeCanonical(f)
                if (seenPaths.add(canon)) {
                    results.add(buildVideoItem(f, label, hints[canon] ?: hints[f.absolutePath], durationFallback))
                }
            }
        }

        // 2. Recursive filesystem walk across all storage roots (catches .mkv/.ts, USB OTG, and .nomedia dirs)
        if (hasAllFilesAccess(context)) {
            val visitedDirs = HashSet<String>(512)
            for (vol in roots) {
                walkDirectoryRecursive(
                    dir = vol.rootDir,
                    vol = vol,
                    allRoots = roots,
                    fastVideoCanonDirs = fastVideoCanonDirs,
                    includeHiddenAndNomedia = includeHiddenAndNomedia,
                    depth = 0,
                    visitedDirs = visitedDirs,
                    seenFiles = seenPaths,
                    hints = hints,
                    durationFallback = durationFallback,
                    out = results
                )
            }
        }

        // 3. Supplement with MediaStore entries (essential when MANAGE_EXTERNAL_STORAGE is not granted)
        val mediaParentCanonCache = HashMap<String, String>(64)
        for (f in mediaStoreFiles) {
            if (!f.exists() || !f.isFile) continue
            val parent = f.parentFile ?: continue
            if (isPathInsideJunk(f.absolutePath)) continue
            if (!includeHiddenAndNomedia && isHiddenOrNomediaPath(parent)) continue
            val parentCanon = mediaParentCanonCache.getOrPut(parent.absolutePath) { safeCanonical(parent) }
            val minB = if (parentCanon in fastVideoCanonDirs) 1L else MIN_EXTERNAL_VIDEO_BYTES
            if (!isValidVideoFilename(f, minBytes = minB)) continue
            val canon = "$parentCanon/${f.name}"
            if (seenPaths.add(canon)) {
                val folderLabel = formatFolderDisplayPath(parent, roots)
                results.add(buildVideoItem(f, folderLabel, hints[canon] ?: hints[f.absolutePath], durationFallback))
            }
        }

        return results
    }

    data class IncrementalSyncResult(
        val changed: Boolean,
        val roots: List<StorageVolumeRoot>,
        val allVideos: List<LocalVideoItem>,
        val maxMediaStoreDateAddedSec: Long
    )

    /**
     * Incrementally reconciles a persisted library snapshot in ~3-10ms without walking the entire filesystem:
     * 1) Detects newly mounted/unmounted USB OTG volumes (scans only the newly plugged USB volume);
     * 2) Checks mtime of known video folders + FastVideo download folders (catches adds/deletes/renames even in .nomedia dirs);
     * 3) Queries MediaStore only for DATE_ADDED > snapshot.maxMediaStoreDateAddedSec (catches brand-new folders);
     * 4) Optionally verifies file.exists() across cached items to prune externally deleted videos silently.
     * Returns null only if includeHiddenAndNomedia setting changed (requiring a full scan).
     */
    fun syncSnapshotIncrementally(
        context: Context,
        snapshot: VideoLibraryStore.PersistedLibrarySnapshot,
        includeHiddenAndNomedia: Boolean,
        verifyFileExistence: Boolean,
        durationFallback: Map<String, Long>? = null
    ): IncrementalSyncResult? {
        if (snapshot.includeHiddenAndNomedia != includeHiddenAndNomedia) {
            return null
        }

        val roots = discoverStorageRoots(context)
        val currentRootCanons = roots.mapTo(HashSet()) { it.canonicalRoot }
        val fastVideoCanonDirs = StoragePaths.allScanDirs().mapTo(HashSet()) { safeCanonical(it) }

        var changed = false
        val parentCanonCache = HashMap<String, String>(64)
        fun parentCanonOf(f: File): String {
            val p = f.parentFile ?: return ""
            return parentCanonCache.getOrPut(p.absolutePath) { safeCanonical(p) }
        }

        // Start from persisted items, filtering out any unplugged removable USB roots
        val unpluggedRoots = snapshot.knownRootPaths.filter { it !in currentRootCanons }
        val byCanonPath = LinkedHashMap<String, LocalVideoItem>(snapshot.videos.size + 16)
        for (v in snapshot.videos) {
            val pCanon = parentCanonOf(v.file)
            if (unpluggedRoots.isNotEmpty() && unpluggedRoots.any { pCanon == it || pCanon.startsWith("$it/") }) {
                changed = true
                continue
            }
            val itemCanon = if (pCanon.isNotEmpty()) "$pCanon/${v.file.name}" else v.file.absolutePath
            byCanonPath[itemCanon] = v
        }

        // 1. If a brand-new removable USB OTG / SD volume was plugged in, scan ONLY that new volume
        val newlyMountedRoots = roots.filter { it.canonicalRoot !in snapshot.knownRootPaths }
        if (newlyMountedRoots.isNotEmpty()) {
            changed = true
            val visited = HashSet<String>(128)
            val seen = HashSet<String>(byCanonPath.keys)
            val usbItems = ArrayList<LocalVideoItem>()
            for (vol in newlyMountedRoots) {
                walkDirectoryRecursive(
                    dir = vol.rootDir,
                    vol = vol,
                    allRoots = roots,
                    fastVideoCanonDirs = fastVideoCanonDirs,
                    includeHiddenAndNomedia = includeHiddenAndNomedia,
                    depth = 0,
                    visitedDirs = visited,
                    seenFiles = seen,
                    hints = emptyMap(),
                    durationFallback = durationFallback,
                    out = usbItems
                )
            }
            for (u in usbItems) {
                val pc = parentCanonOf(u.file)
                val ic = if (pc.isNotEmpty()) "$pc/${u.file.name}" else u.file.absolutePath
                byCanonPath[ic] = u
            }
        }

        // 2. Check mtime of known video folders + FastVideo's own download folders
        val dirsToInspect = LinkedHashMap<String, Long>(snapshot.knownDirMtimes)
        for (fv in fastVideoCanonDirs) {
            if (fv !in dirsToInspect) dirsToInspect[fv] = -1L
        }

        for ((dirCanon, savedMtime) in dirsToInspect) {
            val dir = File(dirCanon)
            if (!dir.exists() || !dir.isDirectory) {
                val removedAny = byCanonPath.entries.removeIf { (_, item) -> parentCanonOf(item.file) == dirCanon }
                if (removedAny) changed = true
                continue
            }
            if (!includeHiddenAndNomedia && (dir.name.startsWith(".") || File(dir, ".nomedia").exists())) {
                val removedAny = byCanonPath.entries.removeIf { (_, item) -> parentCanonOf(item.file) == dirCanon }
                if (removedAny) changed = true
                continue
            }
            val curMtime = dir.lastModified()
            if (curMtime != savedMtime) {
                // Re-scan ONLY this single modified directory shallowly
                val oldForDir = HashMap<String, LocalVideoItem>()
                val iter = byCanonPath.entries.iterator()
                while (iter.hasNext()) {
                    val e = iter.next()
                    if (parentCanonOf(e.value.file) == dirCanon) {
                        oldForDir[e.key] = e.value
                        iter.remove()
                    }
                }
                val isFv = dirCanon in fastVideoCanonDirs
                val minB = if (isFv) 1L else MIN_EXTERNAL_VIDEO_BYTES
                val folderLabel = formatFolderDisplayPath(dir, roots)
                val freshForDir = HashMap<String, LocalVideoItem>()
                val names = dir.list()
                if (names != null) {
                    for (name in names) {
                        if (name.isEmpty() || name.startsWith(".")) continue
                        val dot = name.lastIndexOf('.')
                        if (dot <= 0 || dot == name.length - 1) continue
                        val ext = name.substring(dot + 1).lowercase(Locale.US)
                        if (ext !in VIDEO_EXTS) continue
                        val f = File(dir, name)
                        if (!f.isFile) continue
                        val len = f.length()
                        if (len < minB) continue
                        val fCanon = "$dirCanon/$name"
                        val prev = oldForDir[fCanon]
                        if (prev != null && prev.sizeBytes == len && prev.lastModified == f.lastModified()) {
                            freshForDir[fCanon] = prev
                        } else {
                            freshForDir[fCanon] = buildVideoItem(f, folderLabel, hint = null, durationFallback = durationFallback)
                        }
                    }
                }
                if (freshForDir.keys != oldForDir.keys || freshForDir.any { (k, v) ->
                        val o = oldForDir[k]
                        o == null || o.sizeBytes != v.sizeBytes || o.lastModified != v.lastModified
                    }
                ) {
                    changed = true
                }
                byCanonPath.putAll(freshForDir)
            }
        }

        // 3. Incremental MediaStore query for brand-new videos added into folders not yet in knownDirMtimes
        var maxDateAdded = snapshot.maxMediaStoreDateAddedSec
        try {
            val projection = arrayOf(
                MediaStore.Video.Media.DATA,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.DATE_ADDED
            )
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media.DATE_ADDED} > ?",
                arrayOf(snapshot.maxMediaStoreDateAddedSec.toString()),
                "${MediaStore.Video.Media.DATE_ADDED} ASC"
            )?.use { c ->
                val iData = c.getColumnIndex(MediaStore.Video.Media.DATA)
                val iDur = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                val iW = c.getColumnIndex(MediaStore.Video.Media.WIDTH)
                val iH = c.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                val iAdd = c.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                while (c.moveToNext()) {
                    val added = if (iAdd >= 0) c.getLong(iAdd) else 0L
                    if (added > maxDateAdded) maxDateAdded = added
                    val path = if (iData >= 0) c.getString(iData) else null
                    if (path.isNullOrBlank() || isPathInsideJunk(path)) continue
                    val f = File(path)
                    if (!f.exists() || !f.isFile) continue
                    val parent = f.parentFile ?: continue
                    if (!includeHiddenAndNomedia && isHiddenOrNomediaPath(parent)) continue
                    val pCanon = parentCanonOf(f)
                    val minB = if (pCanon in fastVideoCanonDirs) 1L else MIN_EXTERNAL_VIDEO_BYTES
                    if (!isValidVideoFilename(f, minBytes = minB)) continue
                    val fCanon = "$pCanon/${f.name}"
                    if (fCanon !in byCanonPath) {
                        val dur = if (iDur >= 0) c.getLong(iDur) else 0L
                        val w = if (iW >= 0) c.getInt(iW) else 0
                        val h = if (iH >= 0) c.getInt(iH) else 0
                        val hint = MediaStoreHint(dur, StoragePaths.resolutionLabelOf(w, h))
                        val label = formatFolderDisplayPath(parent, roots)
                        byCanonPath[fCanon] = buildVideoItem(f, label, hint, durationFallback)
                        changed = true
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 4. Silent file-existence verification (catches files deleted or renamed even when FUSE skipped folder mtime bump)
        if (verifyFileExistence) {
            val dirtyParentDirs = LinkedHashSet<String>()
            val iter = byCanonPath.entries.iterator()
            while (iter.hasNext()) {
                val item = iter.next().value
                if (!item.file.exists()) {
                    val pCanon = parentCanonOf(item.file)
                    if (pCanon.isNotEmpty()) {
                        dirtyParentDirs.add(pCanon)
                    }
                    iter.remove()
                    changed = true
                }
            }
            for (dirCanon in dirtyParentDirs) {
                val dir = File(dirCanon)
                if (!dir.exists() || !dir.isDirectory) continue
                if (!includeHiddenAndNomedia && (dir.name.startsWith(".") || File(dir, ".nomedia").exists())) continue
                val minB = if (dirCanon in fastVideoCanonDirs) 1L else MIN_EXTERNAL_VIDEO_BYTES
                val folderLabel = formatFolderDisplayPath(dir, roots)
                val names = dir.list() ?: continue
                for (name in names) {
                    if (name.isEmpty() || name.startsWith(".")) continue
                    val dot = name.lastIndexOf('.')
                    if (dot <= 0 || dot == name.length - 1) continue
                    val ext = name.substring(dot + 1).lowercase(Locale.US)
                    if (ext !in VIDEO_EXTS) continue
                    val fCanon = "$dirCanon/$name"
                    if (fCanon in byCanonPath) continue
                    val f = File(dir, name)
                    if (!f.isFile || f.length() < minB) continue
                    byCanonPath[fCanon] = buildVideoItem(f, folderLabel, hint = null, durationFallback = durationFallback)
                    changed = true
                }
            }
        }

        return IncrementalSyncResult(
            changed = changed || (maxDateAdded != snapshot.maxMediaStoreDateAddedSec),
            roots = roots,
            allVideos = ArrayList(byCanonPath.values),
            maxMediaStoreDateAddedSec = maxDateAdded
        )
    }

    fun groupVideosByFolder(
        videos: List<LocalVideoItem>,
        roots: List<StorageVolumeRoot>
    ): List<VideoFolderBucket> {
        if (videos.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<LocalVideoItem>>()
        val folderFiles = HashMap<String, File>()
        val parentCanonCache = HashMap<String, String>(64)
        for (v in videos) {
            val parent = v.file.parentFile ?: continue
            val canonParent = parentCanonCache.getOrPut(parent.absolutePath) { safeCanonical(parent) }
            folderFiles[canonParent] = parent
            grouped.getOrPut(canonParent) { ArrayList() }.add(v)
        }

        val buckets = ArrayList<VideoFolderBucket>(grouped.size)
        for ((canonParent, list) in grouped) {
            val dir = folderFiles[canonParent] ?: continue
            val sortedVideos = list.sortedByDescending { it.lastModified }
            val matchedVol = roots.firstOrNull { canonParent.startsWith(it.canonicalRoot) }
            val isRemovable = matchedVol?.isRemovable == true
            val dispPath = formatFolderDisplayPath(dir, roots)
            val folderTitle = when {
                canonParent == matchedVol?.canonicalRoot -> matchedVol.label
                isRemovable -> tr("[外接] ${dir.name}", "[USB] ${dir.name}")
                else -> dir.name
            }
            buckets.add(
                VideoFolderBucket(
                    folderFile = dir,
                    canonicalPath = canonParent,
                    folderName = folderTitle,
                    displayPath = dispPath,
                    isRemovable = isRemovable,
                    videos = sortedVideos,
                    totalBytes = sortedVideos.sumOf { it.sizeBytes },
                    latestModified = sortedVideos.maxOf { it.lastModified },
                    coverVideo = sortedVideos.first()
                )
            )
        }
        return buckets
    }

    /**
     * Resolves file://, raw path, MediaStore content://, or ExternalStorageProvider document URIs
     * to a physical File when possible so PlayerActivity can locate sibling videos in the same folder.
     */
    fun resolveRealFileFromUri(context: Context, uriStr: String): File? {
        if (uriStr.isBlank()) return null
        if (uriStr.startsWith("/")) {
            return File(uriStr).takeIf { it.exists() }
        }
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
        when (uri.scheme?.lowercase(Locale.US)) {
            "file" -> {
                val p = uri.path ?: return null
                return File(p).takeIf { it.exists() }
            }
            "content" -> {
                // 1. Try ExternalStorageProvider document ID (e.g. primary:Movies/a.mp4 or 1234-5678:Movies/a.mp4)
                try {
                    if (DocumentsContract.isDocumentUri(context, uri) &&
                        uri.authority == "com.android.externalstorage.documents"
                    ) {
                        val docId = DocumentsContract.getDocumentId(uri)
                        val parts = docId.split(":", limit = 2)
                        if (parts.size == 2) {
                            val volId = parts[0]
                            val rel = parts[1]
                            val baseDir = if (volId.equals("primary", ignoreCase = true)) {
                                Environment.getExternalStorageDirectory()
                            } else {
                                File("/storage/$volId")
                            }
                            val candidate = File(baseDir, rel)
                            if (candidate.exists()) return candidate
                        }
                    }
                } catch (_: Exception) {
                }

                // 2. Try MediaStore DATA column
                try {
                    context.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.MediaColumns.DATA),
                        null,
                        null,
                        null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val dataPath = c.getString(0)
                            if (!dataPath.isNullOrBlank()) {
                                val f = File(dataPath)
                                if (f.exists()) return f
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    private fun walkDirectoryRecursive(
        dir: File,
        vol: StorageVolumeRoot,
        allRoots: List<StorageVolumeRoot>,
        fastVideoCanonDirs: Set<String>,
        includeHiddenAndNomedia: Boolean,
        depth: Int,
        visitedDirs: MutableSet<String>,
        seenFiles: MutableSet<String>,
        hints: Map<String, MediaStoreHint>,
        durationFallback: Map<String, Long>?,
        out: MutableList<LocalVideoItem>
    ) {
        if (depth > MAX_WALK_DEPTH) return
        if (depth > 0) {
            val nameLower = dir.name.lowercase(Locale.US)
            if (nameLower in JUNK_DIR_NAMES) return
            if (!includeHiddenAndNomedia && dir.name.startsWith(".")) return
        }
        val dirCanon = safeCanonical(dir)
        if (!visitedDirs.add(dirCanon)) return
        if (depth > 0 && isAndroidAppPrivateDir(dirCanon, vol.canonicalRoot)) return

        val names = dir.list() ?: return
        if (!includeHiddenAndNomedia && depth > 0 && names.any { it == ".nomedia" }) return
        val isFastVideoDir = dirCanon in fastVideoCanonDirs
        val minBytes = if (isFastVideoDir) 1L else MIN_EXTERNAL_VIDEO_BYTES
        var folderLabelCache: String? = null

        for (name in names) {
            if (name.isEmpty()) continue
            if (!includeHiddenAndNomedia && name.startsWith(".")) continue
            val dot = name.lastIndexOf('.')
            if (dot > 0 && dot < name.length - 1) {
                val ext = name.substring(dot + 1).lowercase(Locale.US)
                if (ext in NON_VIDEO_SKIP_STAT_EXTS) continue
                if (ext in VIDEO_EXTS) {
                    val child = File(dir, name)
                    if (child.isFile && !name.startsWith(".") && child.length() >= minBytes) {
                        val fCanon = "$dirCanon/$name"
                        if (seenFiles.add(fCanon)) {
                            val label = folderLabelCache ?: formatFolderDisplayPath(dir, allRoots).also { folderLabelCache = it }
                            out.add(buildVideoItem(child, label, hints[fCanon] ?: hints[child.absolutePath], durationFallback))
                        }
                    } else if (child.isDirectory) {
                        walkDirectoryRecursive(
                            dir = child,
                            vol = vol,
                            allRoots = allRoots,
                            fastVideoCanonDirs = fastVideoCanonDirs,
                            includeHiddenAndNomedia = includeHiddenAndNomedia,
                            depth = depth + 1,
                            visitedDirs = visitedDirs,
                            seenFiles = seenFiles,
                            hints = hints,
                            durationFallback = durationFallback,
                            out = out
                        )
                    }
                    continue
                }
            }
            val child = File(dir, name)
            if (child.isDirectory) {
                walkDirectoryRecursive(
                    dir = child,
                    vol = vol,
                    allRoots = allRoots,
                    fastVideoCanonDirs = fastVideoCanonDirs,
                    includeHiddenAndNomedia = includeHiddenAndNomedia,
                    depth = depth + 1,
                    visitedDirs = visitedDirs,
                    seenFiles = seenFiles,
                    hints = hints,
                    durationFallback = durationFallback,
                    out = out
                )
            }
        }
    }

    private fun queryMediaStoreHintsAndFiles(
        context: Context,
        hintsOut: MutableMap<String, MediaStoreHint>,
        filesOut: MutableList<File>
    ) {
        val uris = ArrayList<Uri>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                for (volName in MediaStore.getExternalVolumeNames(context)) {
                    uris.add(MediaStore.Video.Media.getContentUri(volName))
                }
            } catch (_: Exception) {
            }
        }
        if (uris.isEmpty()) {
            uris.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        }

        val projection = arrayOf(
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT
        )

        for (uri in uris) {
            try {
                context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                    val idxData = c.getColumnIndex(MediaStore.Video.Media.DATA)
                    val idxDur = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                    val idxW = c.getColumnIndex(MediaStore.Video.Media.WIDTH)
                    val idxH = c.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                    while (c.moveToNext()) {
                        val path = if (idxData >= 0) c.getString(idxData) else null
                        if (path.isNullOrBlank()) continue
                        val dur = if (idxDur >= 0) c.getLong(idxDur) else 0L
                        val w = if (idxW >= 0) c.getInt(idxW) else 0
                        val h = if (idxH >= 0) c.getInt(idxH) else 0
                        val res = StoragePaths.resolutionLabelOf(w, h)
                        val f = File(path)
                        filesOut.add(f)
                        if (dur > 0L || res.isNotBlank()) {
                            val hint = MediaStoreHint(dur, res)
                            hintsOut[path] = hint
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun buildVideoItem(
        f: File,
        folderLabel: String,
        hint: MediaStoreHint?,
        durationFallback: Map<String, Long>?
    ): LocalVideoItem {
        val len = f.length()
        val cachedMeta = DownloadRepository.getCachedVideoMeta(f.absolutePath, len)
        val dur = when {
            cachedMeta != null && cachedMeta.durationMs > 0L -> cachedMeta.durationMs
            hint != null && hint.durationMs > 0L -> hint.durationMs
            else -> durationFallback?.get(f.absolutePath) ?: -1L
        }
        val res = cachedMeta?.resolution?.takeIf { it.isNotBlank() }
            ?: hint?.resolution?.takeIf { it.isNotBlank() }
            ?: StoragePaths.guessResolutionFromName(f.nameWithoutExtension)

        if (cachedMeta == null && dur > 0L && res.isNotBlank()) {
            DownloadRepository.putCachedVideoMeta(f.absolutePath, len, dur, res)
        }

        return LocalVideoItem(
            file = f,
            name = f.nameWithoutExtension,
            sizeBytes = len,
            lastModified = f.lastModified(),
            durationMs = dur,
            resolution = res,
            folderLabel = folderLabel
        )
    }

    private fun isValidVideoFilename(f: File, minBytes: Long): Boolean {
        if (!f.isFile) return false
        val name = f.name
        if (name.startsWith(".")) return false // Also blocks macOS ._ AppleDouble files on USB drives!
        val lower = name.lowercase(Locale.US)
        if (lower.endsWith(".part") || lower.endsWith(".temp") || lower.endsWith(".tmp") ||
            lower.endsWith(".crdownload") || lower.endsWith(".download")
        ) {
            return false
        }
        val dot = lower.lastIndexOf('.')
        if (dot <= 0 || dot == lower.length - 1) return false
        val ext = lower.substring(dot + 1)
        if (ext !in VIDEO_EXTS) return false
        return f.length() >= minBytes
    }

    private fun isAndroidAppPrivateDir(dirCanon: String, rootCanon: String): Boolean {
        if (!dirCanon.startsWith(rootCanon)) return false
        val rel = dirCanon.removePrefix(rootCanon).trimStart('/').lowercase(Locale.US)
        return rel == "android/data" || rel.startsWith("android/data/") ||
            rel == "android/obb" || rel.startsWith("android/obb/") ||
            rel == "android/sandbox" || rel.startsWith("android/sandbox/")
    }

    private fun isPathInsideJunk(absPath: String): Boolean {
        val norm = absPath.replace('\\', '/').lowercase(Locale.US)
        if (norm.contains("/android/data/") || norm.contains("/android/obb/")) return true
        val segments = norm.split('/')
        for (i in 0 until (segments.size - 1)) {
            if (segments[i] in JUNK_DIR_NAMES) return true
        }
        return false
    }

    private fun isHiddenOrNomediaPath(folder: File): Boolean {
        var cur: File? = folder
        var guard = 0
        while (cur != null && guard++ < 16) {
            val n = cur.name
            if (n.startsWith(".") && n.length > 1) return true
            if (File(cur, ".nomedia").exists()) return true
            if (cur.absolutePath == "/storage" || cur.parentFile == null) break
            cur = cur.parentFile
        }
        return false
    }

    fun formatFolderDisplayPath(dir: File, roots: List<StorageVolumeRoot>): String {
        val canon = safeCanonical(dir)
        val matched = roots.firstOrNull { canon == it.canonicalRoot || canon.startsWith("${it.canonicalRoot}/") }
        if (matched != null) {
            val rel = canon.removePrefix(matched.canonicalRoot).trimStart('/')
            return if (matched.isRemovable) {
                if (rel.isBlank()) matched.label else "${matched.label}/$rel"
            } else {
                rel.ifBlank { tr("根目录", "Root") }
            }
        }
        return dir.name.ifBlank { canon }
    }

    private fun safeCanonical(f: File): String {
        return try { f.canonicalPath } catch (_: Exception) { f.absolutePath }
    }

    /**
     * Zero-regex case-insensitive natural alphanumeric comparator ("EP2" < "EP10", "第2集" < "第10集").
     */
    fun compareNaturalNames(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val na = a.length
        val nb = b.length
        while (ia < na && ib < nb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var za = ia
                while (za < na && a[za] == '0') za++
                var ea = za
                while (ea < na && a[ea].isDigit()) ea++

                var zb = ib
                while (zb < nb && b[zb] == '0') zb++
                var eb = zb
                while (eb < nb && b[eb].isDigit()) eb++

                val lenA = ea - za
                val lenB = eb - zb
                if (lenA != lenB) return lenA.compareTo(lenB)
                for (k in 0 until lenA) {
                    val d = a[za + k].compareTo(b[zb + k])
                    if (d != 0) return d
                }
                val rawLenDiff = (ea - ia).compareTo(eb - ib)
                if (rawLenDiff != 0) return rawLenDiff
                ia = ea
                ib = eb
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                ia++
                ib++
            }
        }
        return (na - ia).compareTo(nb - ib)
    }
}
