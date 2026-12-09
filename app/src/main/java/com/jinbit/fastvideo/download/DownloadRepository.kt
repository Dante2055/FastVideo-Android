package com.jinbit.fastvideo.download

import android.content.Context
import android.content.SharedPreferences
import com.jinbit.fastvideo.model.BookmarkItem
import com.jinbit.fastvideo.model.CachedVideoMeta
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.TaskStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

object DownloadRepository {
    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var metaPrefs: SharedPreferences
    private lateinit var tasksFile: File
    private val videoMetaMemCache = ConcurrentHashMap<String, CachedVideoMeta>()
    private val tasksDiskLock = Any()
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var checkpointPersistJob: Job? = null

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _threadCount = MutableStateFlow(24)
    val threadCount: StateFlow<Int> = _threadCount.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("fastvideo_prefs", Context.MODE_PRIVATE)
        metaPrefs = appContext.getSharedPreferences("fastvideo_video_meta", Context.MODE_PRIVATE)
        tasksFile = File(appContext.filesDir, "download_tasks.json")
        loadVideoMetaCache()
        _threadCount.value = prefs.getInt("hls_threads", 24).coerceIn(1, 32)
        if (!prefs.getBoolean("adblock_reset_v120", false)) {
            prefs.edit().putBoolean("adblock_enabled", true).putBoolean("adblock_reset_v120", true).apply()
        }
        if (!prefs.getBoolean("stream_direct_default_v132", false)) {
            prefs.edit().putBoolean("stream_direct_mux", true).putBoolean("stream_direct_default_v132", true).apply()
        }
        com.jinbit.fastvideo.sniffer.AdBlocker.enabled = prefs.getBoolean("adblock_enabled", true)
        loadTasks()
    }

    fun setAdBlockEnabled(enabled: Boolean) {
        com.jinbit.fastvideo.sniffer.AdBlocker.enabled = enabled
        prefs.edit().putBoolean("adblock_enabled", enabled).apply()
    }

    fun isStreamDirectMuxEnabled(): Boolean = prefs.getBoolean("stream_direct_mux", true)

    fun setStreamDirectMuxEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("stream_direct_mux", enabled).apply()
    }

    fun isAutoRateLimitHealEnabled(): Boolean = prefs.getBoolean("auto_ratelimit_heal", true)

    fun setAutoRateLimitHealEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("auto_ratelimit_heal", enabled).apply()
    }

    fun isDefaultSoftwareDecoder(): Boolean = prefs.getBoolean("player_default_sw", false)

    fun setDefaultSoftwareDecoder(enabled: Boolean) {
        prefs.edit().putBoolean("player_default_sw", enabled).apply()
    }

    fun getLongPressSpeed(): Int = prefs.getInt("player_longpress_speed", 3).let {
        if (it in intArrayOf(2, 3, 4, 6)) it else 3
    }

    fun setLongPressSpeed(speed: Int) {
        val valid = if (speed in intArrayOf(2, 3, 4, 6)) speed else 3
        prefs.edit().putInt("player_longpress_speed", valid).apply()
    }

    fun isShortClipFilterEnabled(): Boolean = prefs.getBoolean("filter_short_clips", true)

    fun setShortClipFilterEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("filter_short_clips", enabled).apply()
    }

    fun isScanHiddenDirsEnabled(): Boolean = prefs.getBoolean("scan_hidden_nomedia_dirs", true)

    fun setScanHiddenDirsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("scan_hidden_nomedia_dirs", enabled).apply()
    }

    fun getAppLanguage(): String {
        if (!::prefs.isInitialized) return "system"
        return prefs.getString("app_language_mode", "system").orEmpty().ifBlank { "system" }
    }

    fun setAppLanguage(mode: String) {
        val valid = when (mode) {
            "zh", "en" -> mode
            else -> "system"
        }
        prefs.edit().putString("app_language_mode", valid).apply()
    }

    fun isAutoCheckUpdateEnabled(): Boolean = prefs.getBoolean("auto_check_github_update", true)

    fun setAutoCheckUpdateEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("auto_check_github_update", enabled).apply()
    }

    fun getVideoLibraryMode(): String =
        prefs.getString("video_lib_mode_v2", "downloaded").orEmpty().ifBlank { "downloaded" }

    fun getSelectedVideoFolder(): String =
        prefs.getString("video_lib_selected_folder", "").orEmpty()

    fun setVideoLibraryMode(mode: String, selectedFolderCanon: String = "") {
        prefs.edit()
            .putString("video_lib_mode_v2", mode)
            .putString("video_lib_selected_folder", selectedFolderCanon)
            .apply()
    }

    fun getHiddenVideoFolders(): Set<String> {
        val raw = prefs.getString("hidden_video_folders_json", null) ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            val out = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val p = arr.optString(i)
                if (p.isNotBlank()) out.add(p)
            }
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun setHiddenVideoFolders(paths: Set<String>) {
        val arr = JSONArray()
        paths.forEach { if (it.isNotBlank()) arr.put(it) }
        prefs.edit().putString("hidden_video_folders_json", arr.toString()).apply()
    }

    fun calculateReclaimableCacheBytes(): Long {
        val activeIds = _tasks.value
            .filter { it.status != TaskStatus.COMPLETED }
            .mapTo(HashSet()) { "hls_work_${it.id}" }
        var total = 0L
        val children = appContext.cacheDir.listFiles() ?: return 0L
        for (f in children) {
            if (f.name == "video_thumbs") continue
            if (f.name.startsWith("hls_work_") && f.name in activeIds) continue
            total += dirOrFileSize(f)
        }
        return total
    }

    fun clearReclaimableCache(): Long {
        val before = calculateReclaimableCacheBytes()
        val activeIds = _tasks.value
            .filter { it.status != TaskStatus.COMPLETED }
            .mapTo(HashSet()) { "hls_work_${it.id}" }
        val children = appContext.cacheDir.listFiles() ?: return 0L
        for (f in children) {
            if (f.name == "video_thumbs") continue
            if (f.name.startsWith("hls_work_") && f.name in activeIds) continue
            f.deleteRecursively()
        }
        return before
    }

    private fun dirOrFileSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.listFiles()?.forEach { sum += dirOrFileSize(it) }
        return sum
    }

    fun setThreadCount(count: Int) {
        val c = count.coerceIn(1, 32)
        _threadCount.value = c
        prefs.edit().putInt("hls_threads", c).apply()
    }

    @Synchronized
    fun upsertTask(task: DownloadTask, persist: Boolean = true) {
        val list = _tasks.value.toMutableList()
        val idx = list.indexOfFirst { it.id == task.id }
        val fresh = task.copy()
        if (idx >= 0) {
            list[idx] = fresh
        } else {
            list.add(0, fresh)
        }
        val snapshot = list.toList()
        _tasks.value = snapshot
        if (persist) persistTasksNow(snapshot)
    }

    @Synchronized
    fun updateTask(taskId: String, persist: Boolean = true, transform: (DownloadTask) -> DownloadTask): DownloadTask? {
        val list = _tasks.value.toMutableList()
        val idx = list.indexOfFirst { it.id == taskId }
        if (idx < 0) return null
        val prev = list[idx]
        val updated = transform(prev)
        list[idx] = updated
        val snapshot = list.toList()
        _tasks.value = snapshot
        if (persist) {
            val isCriticalStateChange = prev.status != updated.status ||
                prev.targetPath != updated.targetPath ||
                updated.status != TaskStatus.DOWNLOADING
            if (isCriticalStateChange) {
                persistTasksNow(snapshot)
            } else {
                scheduleThrottledCheckpoint()
            }
        }
        return updated
    }

    @Synchronized
    fun removeTask(taskId: String, deleteFile: Boolean) {
        val list = _tasks.value.toMutableList()
        val removed = list.firstOrNull { it.id == taskId }
        list.removeAll { it.id == taskId }
        val snapshot = list.toList()
        _tasks.value = snapshot
        persistTasksNow(snapshot)
        if (deleteFile && removed != null) {
            File(removed.targetPath).delete()
            File("${removed.targetPath}.part").delete()
            HlsMuxDownloader.taskCacheDir(appContext, taskId).deleteRecursively()
        } else if (removed != null && removed.status != TaskStatus.COMPLETED) {
            HlsMuxDownloader.taskCacheDir(appContext, taskId).deleteRecursively()
        }
    }

    fun getTask(taskId: String): DownloadTask? = _tasks.value.firstOrNull { it.id == taskId }

    fun saveResumePosition(key: String, positionMs: Long) {
        prefs.edit().putLong("pos_${key.hashCode()}", positionMs).apply()
    }

    fun getResumePosition(key: String): Long {
        return prefs.getLong("pos_${key.hashCode()}", 0L)
    }

    fun getPlayerLoopMode(): Int = prefs.getInt("player_loop_mode", 1).coerceIn(0, 2)

    fun setPlayerLoopMode(modeOrdinal: Int) {
        prefs.edit().putInt("player_loop_mode", modeOrdinal.coerceIn(0, 2)).apply()
    }

    fun getVideoLibrarySortField(): Int = prefs.getInt("video_lib_sort_field", 0).coerceIn(0, 2)

    fun isVideoLibrarySortAscending(): Boolean = prefs.getBoolean("video_lib_sort_asc", false)

    fun setVideoLibrarySort(fieldOrdinal: Int, ascending: Boolean) {
        prefs.edit()
            .putInt("video_lib_sort_field", fieldOrdinal.coerceIn(0, 2))
            .putBoolean("video_lib_sort_asc", ascending)
            .apply()
    }

    fun getPlayerPlaylistSort(): Int = prefs.getInt("player_playlist_sort", 0).coerceIn(0, 2)

    fun isPlayerPlaylistSortAscending(): Boolean = prefs.getBoolean("player_playlist_sort_asc", false)

    fun setPlayerPlaylistSort(modeOrdinal: Int, ascending: Boolean = false) {
        prefs.edit()
            .putInt("player_playlist_sort", modeOrdinal.coerceIn(0, 2))
            .putBoolean("player_playlist_sort_asc", ascending)
            .apply()
    }

    private fun metaKey(path: String, sizeBytes: Long): String = "$path|$sizeBytes"

    private fun loadVideoMetaCache() {
        try {
            for ((k, rawVal) in metaPrefs.all) {
                val s = rawVal as? String ?: continue
                val sep1 = s.indexOf('|')
                if (sep1 <= 0) continue
                val dur = s.substring(0, sep1).toLongOrNull() ?: continue
                val sep2 = s.indexOf('|', sep1 + 1)
                val res: String
                val isLand: Boolean?
                if (sep2 < 0) {
                    res = s.substring(sep1 + 1)
                    isLand = null
                } else {
                    res = s.substring(sep1 + 1, sep2)
                    isLand = when (s.substring(sep2 + 1)) {
                        "L" -> true
                        "P" -> false
                        else -> null
                    }
                }
                videoMetaMemCache[k] = CachedVideoMeta(dur, res, isLand)
            }
        } catch (_: Exception) {
        }
    }

    private fun serializeVideoMeta(meta: CachedVideoMeta): String {
        val orientTag = when (meta.isLandscape) {
            true -> "|L"
            false -> "|P"
            null -> ""
        }
        return "${meta.durationMs}|${meta.resolution}$orientTag"
    }

    fun getCachedVideoMeta(path: String, sizeBytes: Long): CachedVideoMeta? {
        return videoMetaMemCache[metaKey(path, sizeBytes)]
    }

    fun getCachedVideoOrientation(path: String, sizeBytes: Long): Boolean? {
        return videoMetaMemCache[metaKey(path, sizeBytes)]?.isLandscape
    }

    fun putCachedVideoMeta(
        path: String,
        sizeBytes: Long,
        durationMs: Long,
        resolution: String,
        isLandscape: Boolean? = null
    ) {
        val k = metaKey(path, sizeBytes)
        val effectiveIsLand = isLandscape ?: videoMetaMemCache[k]?.isLandscape
        val meta = CachedVideoMeta(durationMs, resolution, effectiveIsLand)
        val prev = videoMetaMemCache.put(k, meta)
        if (prev != meta && ::metaPrefs.isInitialized) {
            metaPrefs.edit().putString(k, serializeVideoMeta(meta)).apply()
        }
    }

    fun putCachedVideoOrientation(path: String, sizeBytes: Long, isLandscape: Boolean) {
        val k = metaKey(path, sizeBytes)
        val existing = videoMetaMemCache[k]
        if (existing?.isLandscape == isLandscape) return
        val meta = CachedVideoMeta(
            durationMs = existing?.durationMs ?: 0L,
            resolution = existing?.resolution.orEmpty(),
            isLandscape = isLandscape
        )
        videoMetaMemCache[k] = meta
        if (::metaPrefs.isInitialized) {
            metaPrefs.edit().putString(k, serializeVideoMeta(meta)).apply()
        }
    }

    fun getBookmarks(): List<BookmarkItem> {
        val raw = prefs.getString("bookmarks_json", null)
        if (raw.isNullOrBlank()) {
            val defaults = listOf(
                BookmarkItem("Bilibili", "https://m.bilibili.com"),
                BookmarkItem("YouTube", "https://m.youtube.com"),
                BookmarkItem("Google", "https://www.google.com"),
                BookmarkItem("DuckDuckGo", "https://duckduckgo.com")
            )
            saveBookmarks(defaults)
            return defaults
        }
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(BookmarkItem(o.optString("title"), o.optString("url")))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveBookmarks(items: List<BookmarkItem>) {
        val arr = JSONArray()
        for (b in items) {
            arr.put(JSONObject().put("title", b.title).put("url", b.url))
        }
        prefs.edit().putString("bookmarks_json", arr.toString()).apply()
    }

    @Synchronized
    private fun loadTasks() {
        val rawJson = readTextWithAtomicFallback(tasksFile) ?: return
        try {
            val arr = parseTasksJsonOrFallback(rawJson, tasksFile) ?: return
            val list = ArrayList<DownloadTask>(arr.length())
            var needsResave = false
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val hdrObj = o.optJSONObject("headers")
                val hdrs = LinkedHashMap<String, String>()
                if (hdrObj != null) {
                    val keys = hdrObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        hdrs[k] = hdrObj.optString(k)
                    }
                }
                val rawStatusStr = o.optString("status", "PAUSED")
                var status = try {
                    TaskStatus.valueOf(rawStatusStr)
                } catch (_: Exception) {
                    TaskStatus.PAUSED
                }
                if (status == TaskStatus.DOWNLOADING || status == TaskStatus.MUXING || status == TaskStatus.QUEUED) {
                    status = TaskStatus.PAUSED
                    needsResave = true
                }
                val tgtPath = o.getString("targetPath")
                val tgtFile = File(tgtPath)
                if (status != TaskStatus.COMPLETED && tgtFile.exists() && tgtFile.length() > 0L) {
                    status = TaskStatus.COMPLETED
                    needsResave = true
                }
                var loadedCompletedSegs = o.optInt("completedSegments", 0)
                var loadedDownloadedBytes = if (status == TaskStatus.COMPLETED && tgtFile.exists()) {
                    tgtFile.length()
                } else {
                    o.optLong("downloadedBytes", 0L)
                }
                val candidate = DownloadTask(
                    id = o.getString("id"),
                    title = o.optString("title"),
                    resolutionLabel = o.optString("resolutionLabel"),
                    sourceUrl = o.getString("sourceUrl"),
                    audioUrl = o.optString("audioUrl", "").takeIf { it.isNotBlank() },
                    pageUrl = o.optString("pageUrl", ""),
                    isHls = o.optBoolean("isHls", true),
                    headers = hdrs,
                    targetPath = tgtPath,
                    status = status,
                    totalSegments = o.optInt("totalSegments", 0),
                    completedSegments = loadedCompletedSegs,
                    downloadedBytes = loadedDownloadedBytes,
                    totalBytes = if (status == TaskStatus.COMPLETED && tgtFile.exists()) tgtFile.length() else o.optLong("totalBytes", 0L),
                    speedBytesPerSec = 0L,
                    errorMessage = if (status == TaskStatus.COMPLETED) "" else o.optString("errorMessage", ""),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
                if (status != TaskStatus.COMPLETED &&
                    (loadedCompletedSegs > 0 || loadedDownloadedBytes > 0L) &&
                    !HlsMuxDownloader.hasResumableCacheOnDisk(appContext, candidate)
                ) {
                    loadedCompletedSegs = 0
                    loadedDownloadedBytes = 0L
                    needsResave = true
                }
                list.add(
                    if (loadedCompletedSegs == candidate.completedSegments && loadedDownloadedBytes == candidate.downloadedBytes) {
                        candidate
                    } else {
                        candidate.copy(completedSegments = 0, downloadedBytes = 0L)
                    }
                )
            }
            val snapshot = list.toList()
            _tasks.value = snapshot
            if (needsResave) {
                persistTasksNow(snapshot)
            }
        } catch (_: Exception) {
        }
    }

    private fun parseTasksJsonOrFallback(primaryText: String, targetFile: File): JSONArray? {
        runCatching { return JSONArray(primaryText) }
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        if (tmpFile.exists() && tmpFile.length() > 0L) {
            return runCatching { JSONArray(tmpFile.readText(Charsets.UTF_8)) }.getOrNull()
        }
        return null
    }

    private fun scheduleThrottledCheckpoint() {
        if (checkpointPersistJob?.isActive == true) return
        checkpointPersistJob = persistScope.launch {
            delay(1500L)
            persistTasksToDisk(_tasks.value)
        }
    }

    private fun persistTasksNow(snapshot: List<DownloadTask>) {
        checkpointPersistJob?.cancel()
        checkpointPersistJob = null
        if (!::tasksFile.isInitialized) return
        persistTasksToDisk(snapshot)
    }

    private fun persistTasksToDisk(list: List<DownloadTask>) {
        if (!::tasksFile.isInitialized) return
        try {
            val json = serializeTasksJson(list)
            synchronized(tasksDiskLock) {
                writeTextAtomically(tasksFile, json)
            }
        } catch (_: Exception) {
        }
    }

    internal fun serializeTasksJson(list: List<DownloadTask>): String {
        val arr = JSONArray()
        for (t in list) {
            val hdrObj = JSONObject()
            t.headers.forEach { (k, v) -> hdrObj.put(k, v) }
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("resolutionLabel", t.resolutionLabel)
                    .put("sourceUrl", t.sourceUrl)
                    .put("audioUrl", t.audioUrl.orEmpty())
                    .put("pageUrl", t.pageUrl)
                    .put("isHls", t.isHls)
                    .put("headers", hdrObj)
                    .put("targetPath", t.targetPath)
                    .put("status", t.status.name)
                    .put("totalSegments", t.totalSegments)
                    .put("completedSegments", t.completedSegments)
                    .put("downloadedBytes", t.downloadedBytes)
                    .put("totalBytes", t.totalBytes)
                    .put("errorMessage", t.errorMessage)
                    .put("createdAt", t.createdAt)
            )
        }
        return arr.toString()
    }

    internal fun writeTextAtomically(targetFile: File, content: String) {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        val bytes = content.toByteArray(Charsets.UTF_8)
        FileOutputStream(tmpFile).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmpFile.renameTo(targetFile)) {
            targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }

    internal fun readTextWithAtomicFallback(targetFile: File): String? {
        if (targetFile.exists() && targetFile.length() > 0L) {
            runCatching { return targetFile.readText(Charsets.UTF_8) }
        }
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        if (tmpFile.exists() && tmpFile.length() > 0L) {
            return runCatching { tmpFile.readText(Charsets.UTF_8) }.getOrNull()
        }
        return null
    }
}
