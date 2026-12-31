package com.jinbit.fastvideo.net

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.jinbit.fastvideo.ui.I18n
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

object AppUpdater {
    const val GITHUB_REPO_URL = "https://github.com/Dante2055/FastVideo-Android"
    const val RELEASES_PAGE_URL = "https://github.com/Dante2055/FastVideo-Android/releases"
    const val SPONSOR_URL_ZH = "https://taojinniang.cn"
    const val SPONSOR_URL_EN = "https://taojinniang.cn/en/"

    private const val LATEST_RELEASE_API = "https://api.github.com/repos/Dante2055/FastVideo-Android/releases/latest"
    private const val RAW_VERSION_JSON = "https://raw.githubusercontent.com/Dante2055/FastVideo-Android/main/version.json"
    private const val JSDELIVR_CF_VERSION_JSON = "https://testingcf.jsdelivr.net/gh/Dante2055/FastVideo-Android@main/version.json"
    private const val JSDELIVR_GCORE_VERSION_JSON = "https://gcore.jsdelivr.net/gh/Dante2055/FastVideo-Android@main/version.json"
    private const val JSDELIVR_FASTLY_VERSION_JSON = "https://fastly.jsdelivr.net/gh/Dante2055/FastVideo-Android@main/version.json"

    private val DEFAULT_MIRROR_PREFIXES = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/"
    )

    private val probeClient by lazy {
        HttpClients.shared.newBuilder()
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(4500, TimeUnit.MILLISECONDS)
            .callTimeout(5500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val downloadClient by lazy {
        HttpClients.shared.newBuilder()
            .connectTimeout(4500, TimeUnit.MILLISECONDS)
            .readTimeout(10000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val notes: String,
        val notesZh: String = "",
        val notesEn: String = "",
        val apkName: String,
        val apkDownloadUrl: String,
        val apkMirrors: List<String> = emptyList(),
        val mirrorPrefixes: List<String> = DEFAULT_MIRROR_PREFIXES,
        val apkSizeBytes: Long,
        val htmlUrl: String,
        val sha256: String
    ) {
        fun localizedNotes(): String {
            return if (I18n.isEnglish()) {
                notesEn.ifBlank { notes }
            } else {
                notesZh.ifBlank { notes }
            }
        }

        fun browserFallbackUrl(): String {
            if (lastGithubDirectOk) return htmlUrl
            val candidates = buildOrderedDownloadUrls(this)
            return candidates.firstOrNull() ?: htmlUrl
        }
    }

    sealed class CheckResult {
        data class UpdateAvailable(val info: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    private data class ProbeSource(
        val url: String,
        val isGithubApi: Boolean
    )

    private val _availableUpdate = MutableStateFlow<ReleaseInfo?>(null)
    val availableUpdate: StateFlow<ReleaseInfo?> = _availableUpdate.asStateFlow()

    @Volatile
    private var autoCheckedThisProcess: Boolean = false

    @Volatile
    private var dismissedPromptTag: String = ""

    @Volatile
    private var pendingInstallFile: File? = null

    @Volatile
    private var lastGithubDirectOk: Boolean = false

    fun getCurrentVersionName(context: Context): String {
        return try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            pi.versionName?.takeIf { it.isNotBlank() } ?: "1.5.4"
        } catch (_: Exception) {
            "1.5.4"
        }
    }

    fun shouldRunStartupAutoCheck(): Boolean {
        if (autoCheckedThisProcess) return false
        autoCheckedThisProcess = true
        return true
    }

    fun markPromptDismissed(tagName: String) {
        dismissedPromptTag = tagName
    }

    fun wasPromptDismissed(tagName: String): Boolean = (dismissedPromptTag == tagName)

    suspend fun checkLatestRelease(context: Context): CheckResult = withContext(Dispatchers.IO) {
        lastGithubDirectOk = false
        val currentVer = getCurrentVersionName(context)
        val wave1 = listOf(
            ProbeSource(LATEST_RELEASE_API, isGithubApi = true),
            ProbeSource("https://ghfast.top/$RAW_VERSION_JSON", isGithubApi = false),
            ProbeSource(JSDELIVR_CF_VERSION_JSON, isGithubApi = false)
        )
        val wave2 = listOf(
            ProbeSource(JSDELIVR_GCORE_VERSION_JSON, isGithubApi = false),
            ProbeSource(JSDELIVR_FASTLY_VERSION_JSON, isGithubApi = false),
            ProbeSource("https://gh-proxy.com/$RAW_VERSION_JSON", isGithubApi = false)
        )

        var lastError = ""
        val bestWave1 = probeWave(wave1, currentVer) { err -> lastError = err }
        val chosen = bestWave1 ?: probeWave(wave2, currentVer) { err -> if (lastError.isBlank()) lastError = err }

        if (chosen == null) {
            return@withContext CheckResult.Error(
                lastError.ifBlank { tr("网络连接失败，请稍后重试", "Network request failed") }
            )
        }

        if (isNewerVersion(chosen.versionName, currentVer) && chosen.apkDownloadUrl.isNotBlank()) {
            _availableUpdate.value = chosen
            CheckResult.UpdateAvailable(chosen)
        } else {
            _availableUpdate.value = null
            CheckResult.UpToDate(currentVer)
        }
    }

    private suspend fun probeWave(
        sources: List<ProbeSource>,
        currentVer: String,
        onError: (String) -> Unit
    ): ReleaseInfo? = coroutineScope {
        val mutex = Mutex()
        val results = mutableListOf<ReleaseInfo>()
        var completedCount = 0
        val firstUpdateSignal = CompletableDeferred<Unit>()
        val firstValidSignal = CompletableDeferred<Unit>()
        val allDoneSignal = CompletableDeferred<Unit>()

        val parentJob = SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
        for (src in sources) {
            launch(parentJob) {
                val res = runCatching { fetchReleaseFromSource(src, currentVer) }
                mutex.withLock {
                    completedCount++
                    res.onSuccess { info ->
                        if (src.isGithubApi) {
                            lastGithubDirectOk = true
                        }
                        results.add(info)
                        if (!firstValidSignal.isCompleted) {
                            firstValidSignal.complete(Unit)
                        }
                        if (isNewerVersion(info.versionName, currentVer) && !firstUpdateSignal.isCompleted) {
                            firstUpdateSignal.complete(Unit)
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (src.isGithubApi) {
                            lastGithubDirectOk = false
                        }
                        onError(err.message ?: "Request failed")
                    }
                    if (completedCount >= sources.size) {
                        if (!firstValidSignal.isCompleted) firstValidSignal.complete(Unit)
                        if (!allDoneSignal.isCompleted) allDoneSignal.complete(Unit)
                    }
                }
            }
        }

        // Wait until at least one source returns a valid response (or all finish)
        firstValidSignal.await()

        val hasImmediateUpdate = mutex.withLock {
            results.any { isNewerVersion(it.versionName, currentVer) }
        }
        if (hasImmediateUpdate) {
            // Brief 450ms grace window so sibling probe can finish if already in flight (e.g. richer manifest / direct flag)
            withTimeoutOrNull(450L) { allDoneSignal.await() }
        } else {
            // First responder said UpToDate (or all failed); give fresher non-cached siblings up to 1200ms before cancelling hung connections
            val stillRunning = mutex.withLock { completedCount < sources.size && results.isNotEmpty() }
            if (stillRunning) {
                withTimeoutOrNull(1200L) {
                    val race = async { firstUpdateSignal.await() }
                    val all = async { allDoneSignal.await() }
                    race.await()
                    all.cancel()
                }
            }
        }

        parentJob.cancelChildren()
        parentJob.cancel()

        mutex.withLock {
            pickBestReleaseInfo(results)
        }
    }

    private fun pickBestReleaseInfo(candidates: List<ReleaseInfo>): ReleaseInfo? {
        if (candidates.isEmpty()) return null
        var best = candidates.first()
        for (c in candidates.drop(1)) {
            if (isNewerVersion(c.versionName, best.versionName)) {
                best = c
            } else if (!isNewerVersion(best.versionName, c.versionName)) {
                // Same version: merge richer fields (notesZh/notesEn, mirrorPrefixes, sha256)
                best = best.copy(
                    notesZh = best.notesZh.ifBlank { c.notesZh },
                    notesEn = best.notesEn.ifBlank { c.notesEn },
                    notes = best.notes.ifBlank { c.notes },
                    sha256 = best.sha256.ifBlank { c.sha256 },
                    apkSizeBytes = if (best.apkSizeBytes > 0L) best.apkSizeBytes else c.apkSizeBytes,
                    apkMirrors = (best.apkMirrors + c.apkMirrors).distinct(),
                    mirrorPrefixes = (best.mirrorPrefixes + c.mirrorPrefixes).distinct()
                )
            }
        }
        return best
    }

    private fun fetchReleaseFromSource(src: ProbeSource, currentVer: String): ReleaseInfo {
        val reqBuilder = Request.Builder()
            .url(src.url)
            .header("User-Agent", "FastVideo-Android/$currentVer")
            .header("Cache-Control", "no-cache")
        if (src.isGithubApi) {
            reqBuilder.header("Accept", "application/vnd.github+json")
        } else {
            reqBuilder.header("Accept", "application/json")
        }
        probeClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            val raw = resp.body?.string().orEmpty().trim()
            if (raw.isBlank() || !raw.startsWith("{")) {
                throw IOException("Invalid JSON payload")
            }
            val obj = JSONObject(raw)
            return if (src.isGithubApi) {
                parseGithubReleaseJson(obj)
            } else {
                parseManifestVersionJson(obj)
            }
        }
    }

    private fun parseGithubReleaseJson(obj: JSONObject): ReleaseInfo {
        val tagName = obj.optString("tag_name").trim()
        val remoteVer = tagName.removePrefix("v").removePrefix("V").trim()
        if (remoteVer.isBlank()) {
            throw IOException("Missing tag_name")
        }
        val bodyNotes = obj.optString("body").trim()
        val htmlUrl = obj.optString("html_url").ifBlank { RELEASES_PAGE_URL }

        var apkName = ""
        var apkUrl = ""
        var apkSize = 0L
        var assetDigestSha = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                val dl = a.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true) && dl.isNotBlank()) {
                    apkName = name
                    apkUrl = dl
                    apkSize = a.optLong("size", 0L)
                    val rawDigest = a.optString("digest").trim()
                    if (rawDigest.startsWith("sha256:", ignoreCase = true)) {
                        val hex = rawDigest.substringAfter(':').trim().lowercase()
                        if (isValidSha256Hex(hex)) assetDigestSha = hex
                    }
                    break
                }
            }
        }
        if (apkUrl.isBlank()) {
            apkName = "FastVideo-$tagName.apk"
            apkUrl = "$GITHUB_REPO_URL/releases/download/$tagName/$apkName"
        }
        val shaMatch = Regex("(?i)SHA-?256[\\s\\S]{0,160}?\\b([0-9a-fA-F]{64})\\b")
            .find(bodyNotes)?.groupValues?.getOrNull(1)?.lowercase()
            ?.takeIf { isValidSha256Hex(it) }
            ?: assetDigestSha

        return ReleaseInfo(
            tagName = tagName,
            versionName = remoteVer,
            notes = cleanReleaseNotes(bodyNotes),
            apkName = apkName.ifBlank { "FastVideo-$tagName.apk" },
            apkDownloadUrl = apkUrl,
            mirrorPrefixes = DEFAULT_MIRROR_PREFIXES,
            apkSizeBytes = apkSize,
            htmlUrl = htmlUrl,
            sha256 = shaMatch
        )
    }

    private fun parseManifestVersionJson(obj: JSONObject): ReleaseInfo {
        val rawVer = obj.optString("versionName").trim()
        val rawTag = obj.optString("tagName").trim()
        val remoteVer = rawVer.ifBlank { rawTag.removePrefix("v").removePrefix("V").trim() }
        if (remoteVer.isBlank()) {
            throw IOException("Missing versionName in version.json")
        }
        val tagName = rawTag.ifBlank { "v$remoteVer" }
        val apkName = obj.optString("apkName").trim().ifBlank { "FastVideo-$tagName.apk" }
        val apkUrl = obj.optString("apkUrl").trim().ifBlank {
            "$GITHUB_REPO_URL/releases/download/$tagName/$apkName"
        }
        val apkSize = obj.optLong("apkSize", 0L)
        val sha256 = obj.optString("sha256").trim().lowercase()
        val htmlUrl = obj.optString("htmlUrl").trim().ifBlank { "$GITHUB_REPO_URL/releases/tag/$tagName" }
        val notesZh = obj.optString("notesZh").trim()
        val notesEn = obj.optString("notesEn").trim()
        val notesFallback = obj.optString("notes").trim().ifBlank { notesZh.ifBlank { notesEn } }

        val prefixes = mutableListOf<String>()
        val prefixArr = obj.optJSONArray("mirrorPrefixes")
        if (prefixArr != null) {
            for (i in 0 until prefixArr.length()) {
                val p = prefixArr.optString(i).trim()
                if (p.startsWith("https://")) {
                    prefixes.add(if (p.endsWith("/")) p else "$p/")
                }
            }
        }
        for (d in DEFAULT_MIRROR_PREFIXES) {
            if (d !in prefixes) prefixes.add(d)
        }

        val explicitMirrors = mutableListOf<String>()
        val mirrorArr = obj.optJSONArray("apkMirrors")
        if (mirrorArr != null) {
            for (i in 0 until mirrorArr.length()) {
                val m = mirrorArr.optString(i).trim()
                if (m.startsWith("https://")) {
                    explicitMirrors.add(m)
                }
            }
        }

        return ReleaseInfo(
            tagName = tagName,
            versionName = remoteVer,
            notes = cleanReleaseNotes(notesFallback),
            notesZh = cleanReleaseNotes(notesZh),
            notesEn = cleanReleaseNotes(notesEn),
            apkName = apkName,
            apkDownloadUrl = apkUrl,
            apkMirrors = explicitMirrors,
            mirrorPrefixes = prefixes,
            apkSizeBytes = apkSize,
            htmlUrl = htmlUrl,
            sha256 = sha256
        )
    }

    private fun buildOrderedDownloadUrls(info: ReleaseInfo): List<String> {
        val rawUrl = info.apkDownloadUrl.trim()
        val mirrorUrls = mutableListOf<String>()
        mirrorUrls.addAll(info.apkMirrors)
        if (rawUrl.startsWith("https://github.com/")) {
            for (rawPrefix in info.mirrorPrefixes) {
                val prefix = if (rawPrefix.endsWith("/")) rawPrefix else "$rawPrefix/"
                mirrorUrls.add("$prefix$rawUrl")
            }
        }
        return if (lastGithubDirectOk) {
            (listOf(rawUrl) + mirrorUrls).filter { it.isNotBlank() }.distinct()
        } else {
            (mirrorUrls + listOf(rawUrl)).filter { it.isNotBlank() }.distinct()
        }
    }

    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    internal fun isValidSha256Hex(sha256: String): Boolean =
        SHA256_HEX_REGEX.matches(sha256.trim())

    suspend fun downloadUpdateApk(
        context: Context,
        info: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val expectedSha = info.sha256.trim().lowercase()
            if (!isValidSha256Hex(expectedSha)) {
                throw IOException(
                    tr(
                        "该版本缺少有效的 SHA-256 校验摘要，请前往浏览器下载页核验安装",
                        "Missing valid SHA-256 checksum; please download from browser Releases page"
                    )
                )
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val safeName = sanitizeApkFileName(info.apkName)
            val targetFile = File(updatesDir, safeName)
            if (targetFile.exists() && targetFile.length() > 500_000L && hasValidApkHeader(targetFile)) {
                val sizeOk = (info.apkSizeBytes <= 0L || targetFile.length() == info.apkSizeBytes)
                val hashOk = sha256OfFile(targetFile).equals(expectedSha, ignoreCase = true)
                if (sizeOk && hashOk) {
                    onProgress(targetFile.length(), targetFile.length())
                    return@runCatching targetFile
                }
                targetFile.delete()
            }

            updatesDir.listFiles()?.forEach { old ->
                if (old.name != safeName) old.delete()
            }

            val candidates = buildOrderedDownloadUrls(info)
            if (candidates.isEmpty()) {
                throw IllegalStateException(tr("未找到有效的安装包下载地址", "No valid APK download URL"))
            }

            val partFile = File(updatesDir, "$safeName.part")
            val errors = mutableListOf<String>()

            for (candidateUrl in candidates) {
                coroutineContext.ensureActive()
                if (partFile.exists()) partFile.delete()
                try {
                    downloadFromSingleUrl(
                        url = candidateUrl,
                        partFile = partFile,
                        expectedSize = info.apkSizeBytes,
                        expectedSha256 = expectedSha,
                        onProgress = onProgress
                    )
                    if (targetFile.exists()) targetFile.delete()
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    return@runCatching targetFile
                } catch (e: CancellationException) {
                    partFile.delete()
                    throw e
                } catch (e: Exception) {
                    partFile.delete()
                    val host = runCatching { Uri.parse(candidateUrl).host.orEmpty() }.getOrDefault("mirror")
                    errors.add("$host: ${e.message ?: "error"}")
                }
            }

            throw IOException(
                errors.lastOrNull() ?: tr("所有下载线路均连接失败", "All download mirrors failed")
            )
        }
    }

    private suspend fun downloadFromSingleUrl(
        url: String,
        partFile: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", HttpClients.DEFAULT_UA)
            .build()

        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response stream")
            val total = body.contentLength().takeIf { it > 0L } ?: expectedSize
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastEmitMs = 0L
            val startMs = System.currentTimeMillis()

            body.byteStream().use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - startMs >= 6000L && downloaded < 64 * 1024L) {
                            throw IOException("Stalled stream (<10 KB/s)")
                        }
                        if (now - lastEmitMs >= 80L) {
                            lastEmitMs = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.fd.sync()
                }
            }

            if (downloaded < 500_000L || !hasValidApkHeader(partFile)) {
                throw IOException(tr("返回文件不是有效安装包", "Invalid APK payload"))
            }
            if (expectedSize > 0L && downloaded != expectedSize) {
                throw IOException("Incomplete APK size ($downloaded / $expectedSize)")
            }
            if (!isValidSha256Hex(expectedSha256)) {
                throw IOException(tr("缺少安装包 SHA-256 校验值", "Missing expected SHA-256 checksum"))
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                throw IOException(tr("安装包 SHA-256 校验不匹配", "APK SHA-256 checksum mismatch"))
            }
            onProgress(downloaded, total.takeIf { it > 0L } ?: downloaded)
        }
    }

    private fun hasValidApkHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val b0 = raf.read()
                val b1 = raf.read()
                val b2 = raf.read()
                val b3 = raf.read()
                // Standard ZIP / APK local file header magic: PK\x03\x04
                b0 == 0x50 && b1 == 0x4B && b2 == 0x03 && b3 == 0x04
            }
        } catch (_: Exception) {
            false
        }
    }

    fun installApk(context: Context, apkFile: File) {
        if (!apkFile.exists()) {
            Toast.makeText(context, tr("安装包文件不存在", "APK file not found"), Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = apkFile
            Toast.makeText(
                context,
                tr("请先允许安装应用更新，返回后将自动继续安装", "Allow installing updates, then return to continue"),
                Toast.LENGTH_LONG
            ).show()
            try {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
                return
            } catch (_: Exception) {
            }
        }

        pendingInstallFile = null
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(
                context,
                tr("无法调起系统安装器: ${e.message}", "Cannot launch installer: ${e.message}"),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun resumePendingInstallIfAllowed(context: Context) {
        val pending = pendingInstallFile ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = null
            installApk(context, pending)
        }
    }

    fun shareAppLink(context: Context) {
        val shareText = tr(
            "推荐一款轻快无广告的 Android 视频嗅探下载与高倍速播放工具 FastVideo：\n$GITHUB_REPO_URL",
            "Check out FastVideo — a lightweight (4.5 MB) ad-free Android video sniffer, multi-thread downloader & 1x–8x hardware player:\n$GITHUB_REPO_URL"
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "FastVideo for Android")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        val chooser = Intent.createChooser(
            sendIntent,
            tr("推荐 FastVideo 给朋友", "Recommend FastVideo")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
    }

    private fun cleanReleaseNotes(raw: String): String {
        if (raw.isBlank()) return ""
        val trimmed = raw.substringBefore("\n---").substringBefore("### Checksum").trim()
        return trimmed
            .replace("### ", "")
            .replace("## ", "")
            .replace("**", "")
            .replace("`", "")
            .trim()
            .take(500)
    }

    private fun sha256OfFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun sanitizeApkFileName(rawName: String): String {
        val cleaned = rawName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trimStart('.', '_')
        val base = cleaned.ifBlank { "FastVideo-update.apk" }
        return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
    }

    internal fun isNewerVersion(remote: String, local: String): Boolean {
        val (rParts, rPreRelease) = parseVersionTuple(remote)
        val (lParts, lPreRelease) = parseVersionTuple(local)
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        // Same numeric version: final stable release (empty pre-release) is newer than -rc/-beta pre-release
        if (lPreRelease.isNotEmpty() && rPreRelease.isEmpty()) return true
        return false
    }

    private fun parseVersionTuple(ver: String): Pair<List<Int>, String> {
        val noBuild = ver.trim()
            .removePrefix("v")
            .removePrefix("V")
            .trim()
            .substringBefore("+")
        val dashIdx = noBuild.indexOf('-')
        val core = if (dashIdx >= 0) noBuild.substring(0, dashIdx) else noBuild
        val pre = if (dashIdx >= 0) noBuild.substring(dashIdx + 1).trim() else ""
        val parts = core.split(".").map { it.trim().toIntOrNull() ?: 0 }
        return parts to pre
    }
}
