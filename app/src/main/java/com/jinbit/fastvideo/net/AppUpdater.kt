package com.jinbit.fastvideo.net

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

object AppUpdater {
    const val GITHUB_REPO_URL = "https://github.com/Dante2055/FastVideo-Android"
    const val RELEASES_PAGE_URL = "https://github.com/Dante2055/FastVideo-Android/releases"
    const val SPONSOR_URL_ZH = "https://taojinniang.cn"
    const val SPONSOR_URL_EN = "https://taojinniang.cn/en/"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/Dante2055/FastVideo-Android/releases/latest"

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val notes: String,
        val apkName: String,
        val apkDownloadUrl: String,
        val apkSizeBytes: Long,
        val htmlUrl: String,
        val sha256: String
    )

    sealed class CheckResult {
        data class UpdateAvailable(val info: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    private val _availableUpdate = MutableStateFlow<ReleaseInfo?>(null)
    val availableUpdate: StateFlow<ReleaseInfo?> = _availableUpdate.asStateFlow()

    @Volatile
    private var autoCheckedThisProcess: Boolean = false

    @Volatile
    private var dismissedPromptTag: String = ""

    @Volatile
    private var pendingInstallFile: File? = null

    fun getCurrentVersionName(context: Context): String {
        return try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            pi.versionName?.takeIf { it.isNotBlank() } ?: "1.4.1"
        } catch (_: Exception) {
            "1.4.1"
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
        val currentVer = getCurrentVersionName(context)
        try {
            val req = Request.Builder()
                .url(LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "FastVideo-Android/$currentVer")
                .build()
            HttpClients.shared.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext CheckResult.Error("HTTP ${resp.code}")
                }
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) {
                    return@withContext CheckResult.Error(tr("返回数据为空", "Empty server response"))
                }
                val obj = JSONObject(raw)
                val tagName = obj.optString("tag_name").trim()
                val remoteVer = tagName.removePrefix("v").removePrefix("V").trim()
                if (remoteVer.isBlank()) {
                    return@withContext CheckResult.Error(tr("未解析到版本号", "Invalid version tag"))
                }
                val bodyNotes = obj.optString("body").trim()
                val htmlUrl = obj.optString("html_url").ifBlank { RELEASES_PAGE_URL }

                var apkName = ""
                var apkUrl = ""
                var apkSize = 0L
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
                            break
                        }
                    }
                }

                val shaMatch = Regex("(?i)SHA-256[^0-9a-fA-F]*([0-9a-fA-F]{64})")
                    .find(bodyNotes)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

                if (isNewerVersion(remoteVer, currentVer) && apkUrl.isNotBlank()) {
                    val info = ReleaseInfo(
                        tagName = tagName,
                        versionName = remoteVer,
                        notes = cleanReleaseNotes(bodyNotes),
                        apkName = apkName.ifBlank { "FastVideo-$tagName.apk" },
                        apkDownloadUrl = apkUrl,
                        apkSizeBytes = apkSize,
                        htmlUrl = htmlUrl,
                        sha256 = shaMatch
                    )
                    _availableUpdate.value = info
                    CheckResult.UpdateAvailable(info)
                } else {
                    _availableUpdate.value = null
                    CheckResult.UpToDate(currentVer)
                }
            }
        } catch (e: Exception) {
            CheckResult.Error(e.message ?: tr("网络连接失败", "Network request failed"))
        }
    }

    suspend fun downloadUpdateApk(
        context: Context,
        info: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val safeName = info.apkName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val targetFile = File(updatesDir, safeName)
            if (targetFile.exists() && targetFile.length() > 100_000L) {
                val sizeOk = (info.apkSizeBytes <= 0L || targetFile.length() == info.apkSizeBytes)
                val hashOk = (info.sha256.isBlank() || sha256OfFile(targetFile).equals(info.sha256, ignoreCase = true))
                if (sizeOk && hashOk) {
                    onProgress(targetFile.length(), targetFile.length())
                    return@runCatching targetFile
                }
                targetFile.delete()
            }

            // Clean up older update APKs to avoid wasting cache space
            updatesDir.listFiles()?.forEach { old ->
                if (old.name != safeName) old.delete()
            }

            val partFile = File(updatesDir, "$safeName.part")
            val req = Request.Builder()
                .url(info.apkDownloadUrl)
                .header("User-Agent", HttpClients.DEFAULT_UA)
                .build()

            HttpClients.shared.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty APK stream")
                val total = body.contentLength().takeIf { it > 0L } ?: info.apkSizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastEmitMs = 0L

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
                            if (now - lastEmitMs >= 80L) {
                                lastEmitMs = now
                                onProgress(downloaded, total)
                            }
                        }
                        output.fd.sync()
                    }
                }

                onProgress(downloaded, total)
                if (info.sha256.isNotBlank()) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(info.sha256, ignoreCase = true)) {
                        partFile.delete()
                        throw IllegalStateException(tr("安装包 SHA-256 校验不匹配", "APK SHA-256 checksum mismatch"))
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                targetFile
            }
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
            "Check out FastVideo — a lightweight (4.4 MB) ad-free Android video sniffer, multi-thread downloader & 1x–8x hardware player:\n$GITHUB_REPO_URL"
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
        val trimmed = raw.substringBefore("\n---").trim()
        return trimmed
            .replace("### ", "")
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

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = parseVersionParts(remote)
        val lParts = parseVersionParts(local)
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    private fun parseVersionParts(ver: String): List<Int> {
        return ver.removePrefix("v").removePrefix("V")
            .substringBefore("-")
            .split(".")
            .map { it.trim().toIntOrNull() ?: 0 }
    }
}
