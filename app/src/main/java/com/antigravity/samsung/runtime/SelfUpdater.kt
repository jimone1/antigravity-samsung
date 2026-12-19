package com.antigravity.samsung.runtime

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.antigravity.samsung.BuildConfig
import com.antigravity.samsung.shizuku.ShizukuBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

data class ReleaseInfo(
    val tag: String,
    val title: String,
    val body: String,
    val releaseUrl: String,
    val apkDownloadUrl: String?,
    val expectedSha256: String?,
    val remoteVersionCode: Int?,
    val publishedAt: String,
    val apkAssetApiUrl: String? = null
)

sealed class UpdateResult {
    data class Success(
        val message: String,
        val needsManualInstallIntent: Boolean = false,
        val apkFile: File? = null
    ) : UpdateResult()

    data class Failure(val message: String) : UpdateResult()
}

/**
 * Layer 2 GitHub Releases / GitHub Actions self-updater with strict host allowlist,
 * fail-closed SHA-256 verification, anti-downgrade & signing certificate pinning,
 * TOCTOU-proof Shizuku staged installation, rollback backup + digest verification, and Mutex serialization.
 */
class SelfUpdater(
    context: Context,
    private val prefs: AppPreferences
) {
    private val appContext: Context = context.applicationContext
    private val updaterPrefs = appContext.getSharedPreferences(UPDATER_PREFS_NAME, Context.MODE_PRIVATE)
    private val updateMutex = Mutex()

    private val _latestRelease = MutableStateFlow<ReleaseInfo?>(null)
    val latestRelease: StateFlow<ReleaseInfo?> = _latestRelease.asStateFlow()

    private val _statusText = MutableStateFlow("")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val manualInstallChannel = Channel<File>(Channel.BUFFERED)
    val manualInstallEvents: Flow<File> = manualInstallChannel.receiveAsFlow()

    private val updatesDir: File
        get() = File(appContext.filesDir, "updates").apply { mkdirs() }

    private val pendingApkFile: File
        get() = File(updatesDir, "pending.apk")

    private val rollbackApkFile: File
        get() = File(updatesDir, "rollback-last-good.apk")

    fun notifyManualInstall(apkFile: File) {
        manualInstallChannel.trySend(apkFile)
    }

    fun clearCache() {
        _latestRelease.value = null
        _statusText.value = ""
    }

    fun cleanupStalePendingApk() {
        runCatching {
            val f = pendingApkFile
            if (f.exists()) f.delete()
        }
    }

    suspend fun checkLatestRelease(): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        val repo = prefs.githubRepo
        if (!AppPreferences.isValidGithubRepo(repo)) {
            return@withContext Result.failure(IllegalArgumentException("Invalid GitHub repo: $repo"))
        }

        _statusText.value = "正在检查 $repo 最新版本…"
        val endpoint = "https://api.github.com/repos/$repo/releases/latest"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", USER_AGENT)
                val pat = prefs.githubPat
                if (pat.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $pat")
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = "GitHub API HTTP $code: ${body.take(200)}"
                _statusText.value = msg
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val info = parseReleaseJson(body, repo)
            _latestRelease.value = info
            _statusText.value = "最新版本: ${info.tag} (${info.title})"
            Result.success(info)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = "检查更新失败: ${t.javaClass.simpleName}: ${t.message}"
            _statusText.value = msg
            Result.failure(t)
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun downloadVerifyAndInstall(release: ReleaseInfo): UpdateResult = withContext(Dispatchers.IO) {
        updateMutex.withLock {
            _isBusy.value = true
            val tmpApk = File(updatesDir, "pending.apk.tmp.${UUID.randomUUID()}")
            try {
                val expectedSha = release.expectedSha256?.trim()?.lowercase(Locale.US)
                if (expectedSha.isNullOrBlank() || !SHA256_HEX_REGEX.matches(expectedSha)) {
                    val msg = "Release 缺少 SHA-256 校验值，已拒绝安装以防篡改"
                    _statusText.value = msg
                    return@withLock UpdateResult.Failure(msg)
                }

                val useAssetApi = prefs.githubPat.isNotBlank() &&
                    !release.apkAssetApiUrl.isNullOrBlank() &&
                    isAllowedDownloadUrl(release.apkAssetApiUrl)
                val downloadUrl = if (useAssetApi) {
                    release.apkAssetApiUrl!!.trim()
                } else {
                    release.apkDownloadUrl?.trim().orEmpty()
                }
                if (downloadUrl.isEmpty() || !isAllowedDownloadUrl(downloadUrl)) {
                    val msg = "Refused download: missing or disallowed APK URL ($downloadUrl)"
                    _statusText.value = msg
                    return@withLock UpdateResult.Failure(msg)
                }

                _statusText.value = "正在下载 ${release.tag}…"
                downloadWithAllowlistedRedirects(
                    initialUrl = downloadUrl,
                    destFile = tmpApk,
                    acceptOctetStreamOnApi = useAssetApi
                )

                val actualSha = sha256Hex(tmpApk)
                val hashOk = MessageDigest.isEqual(
                    actualSha.toByteArray(Charsets.US_ASCII),
                    expectedSha.toByteArray(Charsets.US_ASCII)
                )
                if (!hashOk) {
                    tmpApk.delete()
                    val msg = "SHA-256 校验失败！预期=${expectedSha.take(16)}…, 实际=${actualSha.take(16)}…"
                    _statusText.value = msg
                    return@withLock UpdateResult.Failure(msg)
                }

                _statusText.value = "正在校验 APK 包名、版本号与签名证书…"
                val verifyError = verifyApkMatchesInstalled(tmpApk, requireNonDowngrade = true)
                if (verifyError != null) {
                    tmpApk.delete()
                    _statusText.value = verifyError
                    return@withLock UpdateResult.Failure(verifyError)
                }

                if (!tmpApk.renameTo(pendingApkFile)) {
                    tmpApk.copyTo(pendingApkFile, overwrite = true)
                    tmpApk.delete()
                }

                _statusText.value = "正在备份当前版本用于回滚…"
                backupInstalledApkForRollback()

                if (ShizukuBridge.hasPermission()) {
                    _statusText.value = "正在通过 Shizuku 校验并静默安装 ${release.tag}…"
                    val res = ShizukuBridge.installApk(
                        apkFile = pendingApkFile,
                        expectedSha256 = actualSha,
                        allowDowngrade = false
                    )
                    if (res.exitCode == 0) {
                        val msg = "已通过 Shizuku 安装 ${release.tag} (SHA-256: ${actualSha.take(12)}…)"
                        _statusText.value = msg
                        UpdateResult.Success(msg, needsManualInstallIntent = false, apkFile = pendingApkFile)
                    } else {
                        cleanupStalePendingApk()
                        val detail = res.stderr.ifBlank { res.stdout }.take(300)
                        val msg = "Shizuku 安装失败 (exit=${res.exitCode}): $detail"
                        _statusText.value = msg
                        UpdateResult.Failure(msg)
                    }
                } else {
                    val msg = "已下载并验证 ${release.tag} (SHA-256: ${actualSha.take(12)}…)，请使用系统安装器完成升级"
                    _statusText.value = msg
                    UpdateResult.Success(msg, needsManualInstallIntent = true, apkFile = pendingApkFile)
                }
            } catch (ce: CancellationException) {
                runCatching { tmpApk.delete() }
                throw ce
            } catch (t: Throwable) {
                runCatching { tmpApk.delete() }
                val msg = "升级失败: ${t.javaClass.simpleName}: ${t.message}"
                _statusText.value = msg
                UpdateResult.Failure(msg)
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun hasRollbackApk(): Boolean {
        val f = rollbackApkFile
        return f.exists() && f.isFile && f.length() > 0L
    }

    suspend fun rollbackToLastGood(): UpdateResult = withContext(Dispatchers.IO) {
        updateMutex.withLock {
            _isBusy.value = true
            try {
                val rollback = rollbackApkFile
                if (!hasRollbackApk()) {
                    val msg = "未找到可回滚的上一版本 APK 备份"
                    _statusText.value = msg
                    return@withLock UpdateResult.Failure(msg)
                }

                val rollbackSha = sha256Hex(rollback)
                val savedSha = updaterPrefs.getString(KEY_ROLLBACK_APK_SHA256, null)?.trim()?.lowercase(Locale.US)
                if (!savedSha.isNullOrBlank()) {
                    val matched = MessageDigest.isEqual(
                        rollbackSha.toByteArray(Charsets.US_ASCII),
                        savedSha.toByteArray(Charsets.US_ASCII)
                    )
                    if (!matched) {
                        val msg = "回滚包 SHA-256 校验失败，备份文件可能已被篡改"
                        _statusText.value = msg
                        return@withLock UpdateResult.Failure(msg)
                    }
                }

                val sigError = verifyApkMatchesInstalled(rollback, requireNonDowngrade = false)
                if (sigError != null) {
                    val msg = "回滚包校验失败: $sigError"
                    _statusText.value = msg
                    return@withLock UpdateResult.Failure(msg)
                }

                val installedInfo = getInstalledPackageInfo()
                val archiveInfo = getArchivePackageInfo(rollback)
                val installedVersionCode = installedInfo?.longVersionCode ?: 0L
                val archiveVersionCode = archiveInfo?.longVersionCode ?: 0L
                val isDowngrade = archiveVersionCode < installedVersionCode

                if (isDowngrade && !BuildConfig.DEBUG) {
                    val msg = "当前已安装版本 (versionCode=$installedVersionCode) 高于备份版本 (versionCode=$archiveVersionCode)。" +
                        "Android 禁止非调试 Release APK 通过 Shizuku (uid=2000) 或系统安装器就地降级 (INSTALL_FAILED_VERSION_DOWNGRADE)。" +
                        "建议触发 GitHub Actions 编译更高 versionCode 的修复版本，或备份配置后手动卸载重装。"
                    _statusText.value = msg
                    return@withLock UpdateResult.Failure(msg)
                }

                if (ShizukuBridge.hasPermission()) {
                    _statusText.value = "正在通过 Shizuku 回滚上一版本…"
                    val res = ShizukuBridge.installApk(
                        apkFile = rollback,
                        expectedSha256 = rollbackSha,
                        allowDowngrade = BuildConfig.DEBUG && isDowngrade
                    )
                    if (res.exitCode == 0) {
                        val msg = "已通过 Shizuku 回滚到上一版本 (versionCode=$archiveVersionCode)"
                        _statusText.value = msg
                        UpdateResult.Success(msg, needsManualInstallIntent = false, apkFile = rollback)
                    } else {
                        val detail = res.stderr.ifBlank { res.stdout }.take(300)
                        val msg = "Shizuku 回滚失败 (exit=${res.exitCode}): $detail"
                        _statusText.value = msg
                        UpdateResult.Failure(msg)
                    }
                } else {
                    val msg = "回滚包已校验通过，请使用系统安装器完成回滚"
                    _statusText.value = msg
                    UpdateResult.Success(msg, needsManualInstallIntent = true, apkFile = rollback)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = "回滚异常: ${t.javaClass.simpleName}: ${t.message}"
                _statusText.value = msg
                UpdateResult.Failure(msg)
            } finally {
                _isBusy.value = false
            }
        }
    }

    suspend fun triggerWorkflowDispatch(
        ref: String = "main",
        releaseTag: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        val pat = prefs.githubPat.trim()
        if (pat.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("GitHub Personal Access Token (PAT) is not configured in Settings.")
            )
        }
        val repo = prefs.githubRepo
        if (!AppPreferences.isValidGithubRepo(repo)) {
            return@withContext Result.failure(IllegalArgumentException("Invalid GitHub repo: $repo"))
        }
        val cleanRef = ref.trim()
        if (!GIT_REF_REGEX.matches(cleanRef) || cleanRef.contains("..")) {
            return@withContext Result.failure(IllegalArgumentException("Invalid git ref: $cleanRef"))
        }
        val cleanTag = releaseTag.trim()
        if (cleanTag.isNotEmpty() && !RELEASE_TAG_REGEX.matches(cleanTag)) {
            return@withContext Result.failure(
                IllegalArgumentException("Invalid release_tag '$cleanTag' (expected e.g. v1.2.1)")
            )
        }

        val endpoint = "https://api.github.com/repos/$repo/actions/workflows/self-upgrade.yml/dispatches"
        val payload = JSONObject()
            .put("ref", cleanRef)
            .put("inputs", JSONObject().put("release_tag", cleanTag))
            .toString()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $pat")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                val tagNote = if (cleanTag.isNotEmpty()) ", release_tag=$cleanTag" else ""
                val msg = "已触发 GitHub Actions self-upgrade.yml (repo=$repo, ref=$cleanRef$tagNote)"
                _statusText.value = msg
                Result.success(msg)
            } else {
                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val msg = "触发工作流失败 HTTP $code: ${errBody.take(240)}"
                _statusText.value = msg
                Result.failure(IllegalStateException(msg))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = "触发工作流异常: ${t.javaClass.simpleName}: ${t.message}"
            _statusText.value = msg
            Result.failure(t)
        } finally {
            conn?.disconnect()
        }
    }

    private fun downloadWithAllowlistedRedirects(
        initialUrl: String,
        destFile: File,
        acceptOctetStreamOnApi: Boolean
    ) {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            if (!isAllowedDownloadUrl(currentUrl)) {
                throw SecurityException("Disallowed download redirect host: $currentUrl")
            }
            val parsedHost = URI(currentUrl).host?.lowercase(Locale.US).orEmpty()
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                val pat = prefs.githubPat
                if (parsedHost == "api.github.com") {
                    if (acceptOctetStreamOnApi) {
                        setRequestProperty("Accept", "application/octet-stream")
                    }
                    if (pat.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $pat")
                    }
                } else if (parsedHost == "github.com" && pat.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $pat")
                }
                // Never forward Authorization to objects.githubusercontent.com / release-assets.githubusercontent.com.
            }
            try {
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirect $code without Location header")
                    redirects++
                    if (redirects > MAX_REDIRECTS) {
                        throw IllegalStateException("Too many redirects ($redirects)")
                    }
                    currentUrl = URI(currentUrl).resolve(loc).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("APK download failed with HTTP $code")
                }

                val declaredLength = conn.contentLengthLong
                if (declaredLength > MAX_APK_BYTES) {
                    throw IllegalStateException("APK exceeds ${MAX_APK_BYTES / (1024 * 1024)} MB cap")
                }

                conn.inputStream.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n.toLong()
                            if (total > MAX_APK_BYTES) {
                                throw IllegalStateException("APK download exceeded ${MAX_APK_BYTES / (1024 * 1024)} MB cap")
                            }
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                }
                if (destFile.length() <= 0L) {
                    throw IllegalStateException("Downloaded APK is empty")
                }
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun getInstalledPackageInfo(): PackageInfo? {
        val pm = appContext.packageManager
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    appContext.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        }.getOrNull()
    }

    private fun getArchivePackageInfo(apkFile: File): PackageInfo? {
        val pm = appContext.packageManager
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        }.getOrNull()
    }

    private fun verifyApkMatchesInstalled(apkFile: File, requireNonDowngrade: Boolean): String? {
        val installedInfo = getInstalledPackageInfo()
            ?: return "Unable to inspect installed signing certificates"
        val archiveInfo = getArchivePackageInfo(apkFile)
            ?: return "Downloaded file is not a valid Android APK archive"

        if (archiveInfo.packageName != appContext.packageName) {
            return "Package name mismatch: expected ${appContext.packageName}, got ${archiveInfo.packageName}"
        }

        if (requireNonDowngrade && archiveInfo.longVersionCode < installedInfo.longVersionCode) {
            return "Refusing downgrade: APK versionCode (${archiveInfo.longVersionCode}) < installed (${installedInfo.longVersionCode})"
        }

        val installedCerts = extractCertSha256Set(installedInfo.signingInfo)
        val archiveCerts = extractCertSha256Set(archiveInfo.signingInfo)
        if (installedCerts.isEmpty() || archiveCerts.isEmpty()) {
            return "Missing signing certificates on installed or downloaded APK"
        }
        if (installedCerts != archiveCerts) {
            return "Signing certificate mismatch! Refusing to install APK signed by a different key."
        }
        return null
    }

    private fun extractCertSha256Set(signingInfo: android.content.pm.SigningInfo?): Set<String> {
        if (signingInfo == null) return emptySet()
        val signers = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            val history = signingInfo.signingCertificateHistory
            if (!history.isNullOrEmpty()) {
                arrayOf(history.last())
            } else {
                signingInfo.apkContentsSigners
            }
        } ?: return emptySet()
        return signers.map { sig -> sha256Hex(sig.toByteArray()) }.toSet()
    }

    private fun backupInstalledApkForRollback() {
        val sourcePath = appContext.applicationInfo.sourceDir ?: return
        val sourceApk = File(sourcePath)
        if (!sourceApk.exists() || !sourceApk.isFile) return
        val tmp = File(updatesDir, "rollback.apk.tmp.${UUID.randomUUID()}")
        try {
            sourceApk.copyTo(tmp, overwrite = true)
            val backupSha = sha256Hex(tmp)
            if (!tmp.renameTo(rollbackApkFile)) {
                tmp.copyTo(rollbackApkFile, overwrite = true)
                tmp.delete()
            }
            updaterPrefs.edit().putString(KEY_ROLLBACK_APK_SHA256, backupSha).commit()
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    companion object {
        private const val UPDATER_PREFS_NAME = "self_updater_prefs"
        private const val KEY_ROLLBACK_APK_SHA256 = "rollback_apk_sha256"

        private const val USER_AGENT = "AntigravitySamsung/SelfUpdater"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_APK_BYTES = 150L * 1024L * 1024L

        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "raw.githubusercontent.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val SHA256_BODY_REGEX = Regex("""(?i)SHA-?256(?:\*\*)?\s*[:=]\s*`?([0-9a-f]{64})`?""")
        private val VERSION_CODE_BODY_REGEX = Regex("""(?i)versionCode\s*[:=]?\s*`?(\d+)`?""")
        private val BODY_APK_URL_REGEX = Regex("""https://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+\.apk""")
        private val GIT_REF_REGEX = Regex("^[A-Za-z0-9._/-]{1,120}$")
        private val RELEASE_TAG_REGEX = Regex("^v?[0-9]+\\.[0-9]+\\.[0-9]+(-[a-zA-Z0-9._-]+)?$")

        fun isAllowedDownloadUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.contains('\\')) return false
            return runCatching {
                val uri = URI(trimmed)
                val url = URL(trimmed)
                val uriHost = uri.host?.lowercase(Locale.US)
                val urlHost = url.host?.lowercase(Locale.US)
                val schemeOk = uri.scheme.equals("https", ignoreCase = true) &&
                    url.protocol.equals("https", ignoreCase = true)
                val hostMatches = !uriHost.isNullOrBlank() && uriHost == urlHost
                val hostAllowed = uriHost in ALLOWED_HOSTS
                val portOk = (uri.port == -1 || uri.port == 443) && (url.port == -1 || url.port == 443)
                val noUserInfo = uri.userInfo == null && url.userInfo == null
                schemeOk && hostMatches && hostAllowed && portOk && noUserInfo
            }.getOrDefault(false)
        }

        fun parseReleaseJson(jsonStr: String, repo: String): ReleaseInfo {
            val obj = JSONObject(jsonStr)
            val tag = obj.optClean("tag_name")
            val title = obj.optClean("name").ifBlank { tag }
            val body = obj.optClean("body")
            val releaseUrl = obj.optClean("html_url")
            val publishedAt = obj.optClean("published_at")

            var apkUrl: String? = null
            var apkAssetApiUrl: String? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optClean("name")
                    val candidate = asset.optClean("browser_download_url")
                    val apiCandidate = asset.optClean("url")
                    if (name.endsWith(".apk", ignoreCase = true) && isAllowedDownloadUrl(candidate)) {
                        apkUrl = candidate
                        if (isAllowedDownloadUrl(apiCandidate)) {
                            apkAssetApiUrl = apiCandidate
                        }
                        break
                    }
                }
            }

            if (apkUrl == null) {
                val repoPrefix = "https://github.com/$repo/"
                val urlInBody = BODY_APK_URL_REGEX.findAll(body)
                    .map { it.value }
                    .firstOrNull { url ->
                        url.startsWith(repoPrefix, ignoreCase = true) && isAllowedDownloadUrl(url)
                    }
                apkUrl = urlInBody ?: if (tag.isNotBlank() && body.contains("AntigravitySamsung-$tag-arm64.apk")) {
                    val fallback = "https://github.com/$repo/raw/main/releases/AntigravitySamsung-$tag-arm64.apk"
                    fallback.takeIf { isAllowedDownloadUrl(it) }
                } else {
                    null
                }
            }

            val expectedSha = SHA256_BODY_REGEX.find(body)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)
            val remoteVersionCode = VERSION_CODE_BODY_REGEX.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()

            return ReleaseInfo(
                tag = tag,
                title = title,
                body = body,
                releaseUrl = releaseUrl,
                apkDownloadUrl = apkUrl,
                expectedSha256 = expectedSha,
                remoteVersionCode = remoteVersionCode,
                publishedAt = publishedAt,
                apkAssetApiUrl = apkAssetApiUrl
            )
        }

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
        }

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(Locale.US, it) }

        private fun JSONObject.optClean(key: String): String =
            if (!has(key) || isNull(key)) "" else optString(key, "")
    }
}
