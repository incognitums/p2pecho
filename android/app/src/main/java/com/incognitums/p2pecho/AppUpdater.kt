package com.incognitums.p2pecho

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdater {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_AUTO_CHECK_ENABLED = "update_auto_check_v1"
    private const val KEY_LAST_CHECK_MS = "update_last_check_ms_v1"
    private const val KEY_SKIPPED_TAG = "update_skipped_tag_v1"
    private const val KEY_CACHED_TAG = "update_cached_tag_v1"
    private const val KEY_CACHED_HTML_URL = "update_cached_url_v1"
    private const val KEY_CACHED_APK_URL = "update_cached_apk_url_v1"
    private const val KEY_CACHED_APK_NAME = "update_cached_apk_name_v1"
    private const val KEY_CACHED_APK_SIZE = "update_cached_apk_size_v1"
    private const val KEY_CACHED_SHA_URL = "update_cached_sha_url_v1"
    private const val KEY_CACHED_NOTES = "update_cached_notes_v1"

    const val CHECK_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
    const val OFFICIAL_RELEASE_CERT_SHA256 =
        "4e403797f416466de8f893170f9fc0cf030ca8e093b888b8880ab3a93b65a0ae"
    const val API_LATEST_RELEASE_URL =
        "https://api.github.com/repos/incognitums/p2pecho/releases/latest"
    const val FALLBACK_RELEASE_PAGE =
        "https://github.com/incognitums/p2pecho/releases/latest"

    private const val MAX_APK_BYTES = 100L * 1024L * 1024L
    private const val MAX_SHA_FILE_BYTES = 64 * 1024
    private const val MAX_REDIRECTS = 5
    private const val MAX_NOTES_CHARS = 2000
    private const val STALE_APK_AGE_MS = 24L * 60L * 60L * 1000L
    private val APK_ASSET_REGEX = Regex("^p2pecho-android-.*-arm64-v8a-release\\.apk$")
    private val SHA_LINE_REGEX = Regex("^([0-9a-fA-F]{64})\\s+\\*?(\\S+)$")

    data class ReleaseInfo(
        val tagName: String,
        val htmlUrl: String,
        val releaseNotes: String,
        val apkAssetName: String?,
        val apkDownloadUrl: String?,
        val apkSizeBytes: Long,
        val sha256SumsUrl: String?,
    )

    sealed class DownloadStage {
        object DownloadingSha : DownloadStage()
        data class DownloadingApk(val downloadedBytes: Long, val totalBytes: Long) : DownloadStage()
        object Verifying : DownloadStage()
    }

    sealed class VerifyInstallResult {
        data class ReadyToInstall(
            val apkFile: File,
            val sha256Hex: String,
            val versionName: String,
        ) : VerifyInstallResult()

        data class DebugBuildSignatureMismatch(
            val sha256Hex: String,
            val remoteTag: String,
        ) : VerifyInstallResult()

        object Cancelled : VerifyInstallResult()
        data class Failed(val reason: String) : VerifyInstallResult()
    }

    private data class ArchivedApkInfo(
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val certSha256s: List<String>,
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAllowedGitHubUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.contains('\\')) return false
        return try {
            val url = URL(trimmed)
            if (!url.protocol.equals("https", ignoreCase = true)) return false
            if (!url.userInfo.isNullOrEmpty()) return false
            if (url.port != -1 && url.port != 443) return false
            val host = url.host?.lowercase(Locale.US).orEmpty()
            if (host.isEmpty()) return false
            host == "api.github.com" ||
                host == "github.com" ||
                (host.endsWith(".githubusercontent.com") &&
                    host.length > ".githubusercontent.com".length &&
                    !host.startsWith("."))
        } catch (_: Exception) {
            false
        }
    }

    private fun openValidatedConnection(
        initialUrl: String,
        acceptHeader: String,
        timeoutMs: Int,
    ): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedGitHubUrl(currentUrl)) {
                throw SecurityException(
                    AppLang.tr(
                        "URL ไม่อยู่ในรายการที่อนุญาต: $currentUrl",
                        "URL is not in the GitHub allowlist: $currentUrl",
                    )
                )
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "p2pecho-android")
            }
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (location.isEmpty()) {
                    throw IllegalStateException(
                        AppLang.tr(
                            "GitHub ส่ง redirect โดยไม่มี Location header",
                            "GitHub returned redirect without Location header",
                        )
                    )
                }
                val nextUrl = try {
                    URL(URL(currentUrl), location).toExternalForm()
                } catch (e: Exception) {
                    throw SecurityException(
                        AppLang.tr(
                            "ไม่สามารถแปลง redirect URL ได้",
                            "Unable to resolve redirect URL",
                        ),
                        e,
                    )
                }
                if (!isAllowedGitHubUrl(nextUrl)) {
                    throw SecurityException(
                        AppLang.tr(
                            "บล็อก redirect ไปยังโฮสต์ที่ไม่อนุญาต",
                            "Blocked redirect to disallowed host",
                        )
                    )
                }
                currentUrl = nextUrl
                continue
            }
            return conn
        }
        throw IllegalStateException(
            AppLang.tr(
                "จำนวน redirect เกินขีดจำกัด ($MAX_REDIRECTS)",
                "Exceeded maximum redirects ($MAX_REDIRECTS)",
            )
        )
    }

    fun parseSemverParts(rawVersion: String?): List<Int> {
        if (rawVersion.isNullOrBlank()) return emptyList()
        val cleaned = rawVersion.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isBlank()) return emptyList()
        return cleaned.split('.').mapNotNull { part ->
            val digits = part.takeWhile { it.isDigit() }
            digits.toIntOrNull()
        }
    }

    fun isRemoteVersionNewer(remoteTag: String?, localVersion: String?): Boolean {
        val rParts = parseSemverParts(remoteTag)
        val lParts = parseSemverParts(localVersion)
        if (rParts.isEmpty() || lParts.isEmpty()) return false
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rVal = rParts.getOrElse(i) { 0 }
            val lVal = lParts.getOrElse(i) { 0 }
            if (rVal > lVal) return true
            if (rVal < lVal) return false
        }
        return false
    }

    fun isAutoCheckEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CHECK_ENABLED, false)

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_CHECK_ENABLED, enabled).apply()
    }

    fun getLastCheckMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_CHECK_MS, 0L)

    fun isCheckDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = getLastCheckMs(context)
        return last <= 0L || (nowMs - last) >= CHECK_INTERVAL_MS
    }

    fun getSkippedTag(context: Context): String =
        prefs(context).getString(KEY_SKIPPED_TAG, "").orEmpty()

    fun skipVersion(context: Context, tag: String) {
        prefs(context).edit().putString(KEY_SKIPPED_TAG, tag.trim()).apply()
    }

    fun clearSkippedVersion(context: Context) {
        prefs(context).edit().remove(KEY_SKIPPED_TAG).apply()
    }

    fun saveCachedRelease(context: Context, info: ReleaseInfo) {
        prefs(context).edit()
            .putString(KEY_CACHED_TAG, info.tagName)
            .putString(KEY_CACHED_HTML_URL, info.htmlUrl)
            .putString(KEY_CACHED_APK_URL, info.apkDownloadUrl.orEmpty())
            .putString(KEY_CACHED_APK_NAME, info.apkAssetName.orEmpty())
            .putLong(KEY_CACHED_APK_SIZE, info.apkSizeBytes)
            .putString(KEY_CACHED_SHA_URL, info.sha256SumsUrl.orEmpty())
            .putString(KEY_CACHED_NOTES, info.releaseNotes)
            .apply()
    }

    fun getCachedRelease(context: Context): ReleaseInfo? {
        val p = prefs(context)
        val tag = p.getString(KEY_CACHED_TAG, "").orEmpty().trim()
        val htmlUrl = p.getString(KEY_CACHED_HTML_URL, "").orEmpty().trim()
        if (tag.isBlank() || !isAllowedGitHubUrl(htmlUrl)) return null
        val apkUrl = p.getString(KEY_CACHED_APK_URL, "").orEmpty().trim()
            .takeIf { it.isNotEmpty() && isAllowedGitHubUrl(it) }
        val apkName = p.getString(KEY_CACHED_APK_NAME, "").orEmpty().trim()
            .takeIf { it.isNotEmpty() && APK_ASSET_REGEX.matches(it) }
        val shaUrl = p.getString(KEY_CACHED_SHA_URL, "").orEmpty().trim()
            .takeIf { it.isNotEmpty() && isAllowedGitHubUrl(it) }
        val size = p.getLong(KEY_CACHED_APK_SIZE, 0L).coerceAtLeast(0L)
        val notes = p.getString(KEY_CACHED_NOTES, "").orEmpty()
        return ReleaseInfo(
            tagName = tag,
            htmlUrl = htmlUrl,
            releaseNotes = notes,
            apkAssetName = apkName,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = size,
            sha256SumsUrl = shaUrl,
        )
    }

    fun getPendingUpdateIfAvailable(context: Context, localVersion: String): ReleaseInfo? {
        val cached = getCachedRelease(context) ?: return null
        if (!isRemoteVersionNewer(cached.tagName, localVersion)) return null
        val skipped = getSkippedTag(context)
        if (skipped.isNotBlank() && cached.tagName.equals(skipped, ignoreCase = true)) {
            return null
        }
        return cached
    }

    fun fetchLatestRelease(context: Context): Result<ReleaseInfo> {
        return try {
            val conn = openValidatedConnection(
                API_LATEST_RELEASE_URL,
                "application/vnd.github+json",
                10_000,
            )
            try {
                val code = conn.responseCode
                val bodyStream = if (code in 200..299) conn.inputStream else conn.errorStream
                val bodyText = bodyStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    return Result.failure(
                        IllegalStateException(
                            AppLang.tr(
                                "GitHub API ตอบกลับ HTTP $code",
                                "GitHub API returned HTTP $code",
                            )
                        )
                    )
                }
                val json = JSONObject(bodyText)
                if (json.optBoolean("draft", false)) {
                    return Result.failure(
                        IllegalStateException(
                            AppLang.tr(
                                "Release ล่าสุดยังเป็นฉบับร่าง (draft)",
                                "Latest release is still a draft",
                            )
                        )
                    )
                }
                if (json.optBoolean("prerelease", false)) {
                    return Result.failure(
                        IllegalStateException(
                            AppLang.tr(
                                "Release ล่าสุดเป็นเวอร์ชันทดสอบ (prerelease)",
                                "Latest release is a prerelease",
                            )
                        )
                    )
                }
                val tagName = json.optString("tag_name", "").trim()
                if (tagName.isBlank()) {
                    return Result.failure(
                        IllegalStateException(
                            AppLang.tr(
                                "GitHub API ไม่ได้ส่งชื่อรุ่น (tag_name)",
                                "GitHub API response did not include tag_name",
                            )
                        )
                    )
                }
                val rawHtmlUrl = json.optString("html_url", FALLBACK_RELEASE_PAGE).trim()
                val htmlUrl = if (isAllowedGitHubUrl(rawHtmlUrl)) rawHtmlUrl else FALLBACK_RELEASE_PAGE
                val rawBody = json.optString("body", "").trim()
                val releaseNotes = if (rawBody.length > MAX_NOTES_CHARS) {
                    rawBody.substring(0, MAX_NOTES_CHARS) + "\n..."
                } else {
                    rawBody
                }

                var apkAssetName: String? = null
                var apkDownloadUrl: String? = null
                var apkSizeBytes = 0L
                var sha256SumsUrl: String? = null

                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "").trim()
                        val dlUrl = asset.optString("browser_download_url", "").trim()
                        if (!isAllowedGitHubUrl(dlUrl)) continue
                        if (name == "SHA256SUMS.txt") {
                            sha256SumsUrl = dlUrl
                        } else if (apkAssetName == null && APK_ASSET_REGEX.matches(name)) {
                            apkAssetName = name
                            apkDownloadUrl = dlUrl
                            apkSizeBytes = asset.optLong("size", 0L).coerceAtLeast(0L)
                        }
                    }
                }

                val info = ReleaseInfo(
                    tagName = tagName,
                    htmlUrl = htmlUrl,
                    releaseNotes = releaseNotes,
                    apkAssetName = apkAssetName,
                    apkDownloadUrl = apkDownloadUrl,
                    apkSizeBytes = apkSizeBytes,
                    sha256SumsUrl = sha256SumsUrl,
                )
                prefs(context).edit()
                    .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
                    .apply()
                saveCachedRelease(context, info)
                Result.success(info)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parseExpectedSha256(shaText: String, targetFilename: String): String? {
        for (rawLine in shaText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val match = SHA_LINE_REGEX.matchEntire(line) ?: continue
            val hash = match.groupValues[1].lowercase(Locale.US)
            val fileToken = match.groupValues[2].removePrefix("./")
            if (fileToken == targetFilename) {
                return hash
            }
        }
        return null
    }

    fun getInstalledVersionInfo(context: Context): Pair<String, Long> {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val verName = pkgInfo.versionName.orEmpty()
            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            Pair(verName, verCode)
        } catch (_: Exception) {
            Pair("", 0L)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return bytesToHex(digest)
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun extractCertSha256List(pkgInfo: PackageInfo): List<String> {
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures
        }
        if (certs.isNullOrEmpty()) return emptyList()
        return certs.map { sig -> sha256Hex(sig.toByteArray()).lowercase(Locale.US) }
    }

    fun getInstalledSigningCertSha256(context: Context): List<String> {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES,
                )
            }
            extractCertSha256List(pkgInfo)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun isOfficialReleaseBuild(context: Context): Boolean {
        val certs = getInstalledSigningCertSha256(context)
        return certs.size == 1 && certs[0].equals(OFFICIAL_RELEASE_CERT_SHA256, ignoreCase = true)
    }

    private fun inspectDownloadedApk(context: Context, apkFile: File): ArchivedApkInfo? {
        return try {
            val pkgInfo = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(
                        (PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA).toLong()
                    ),
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA,
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA,
                )
            }) ?: return null

            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            ArchivedApkInfo(
                packageName = pkgInfo.packageName.orEmpty(),
                versionName = pkgInfo.versionName.orEmpty(),
                versionCode = verCode,
                certSha256s = extractCertSha256List(pkgInfo),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun downloadAndVerifyRelease(
        context: Context,
        release: ReleaseInfo,
        cancelFlag: AtomicBoolean,
        onStage: (DownloadStage) -> Unit,
    ): VerifyInstallResult {
        val apkUrl = release.apkDownloadUrl?.trim().orEmpty()
        val apkAssetName = release.apkAssetName?.trim().orEmpty()
        val shaUrl = release.sha256SumsUrl?.trim().orEmpty()

        if (apkUrl.isEmpty() || apkAssetName.isEmpty() || shaUrl.isEmpty()) {
            return VerifyInstallResult.Failed(
                AppLang.tr(
                    "Release นี้ยังไม่มีไฟล์ APK หรือ SHA256SUMS.txt ครบถ้วน",
                    "This release is missing required APK or SHA256SUMS.txt assets",
                )
            )
        }
        if (apkAssetName.contains("/") || apkAssetName.contains("\\") || apkAssetName.contains("..") ||
            !APK_ASSET_REGEX.matches(apkAssetName)
        ) {
            return VerifyInstallResult.Failed(
                AppLang.tr(
                    "ชื่อไฟล์ APK ไม่ตรงรูปแบบ Release ที่อนุญาต",
                    "APK filename does not match the allowed release pattern",
                )
            )
        }
        if (!isAllowedGitHubUrl(apkUrl) || !isAllowedGitHubUrl(shaUrl)) {
            return VerifyInstallResult.Failed(
                AppLang.tr(
                    "URL ดาวน์โหลดไม่อยู่ในรายการโฮสต์ GitHub ที่อนุญาต",
                    "Download URL is not in the allowed GitHub host list",
                )
            )
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val partFile = File(updatesDir, "$apkAssetName.part")
        val finalFile = File(updatesDir, apkAssetName)

        try {
            if (cancelFlag.get()) return VerifyInstallResult.Cancelled

            // Layer 1: Download SHA256SUMS.txt
            onStage(DownloadStage.DownloadingSha)
            val shaConn = openValidatedConnection(shaUrl, "text/plain", 15_000)
            val shaText = try {
                val code = shaConn.responseCode
                if (code !in 200..299) {
                    return VerifyInstallResult.Failed(
                        AppLang.tr(
                            "ดาวน์โหลด SHA256SUMS.txt ไม่สำเร็จ (HTTP $code)",
                            "Failed to download SHA256SUMS.txt (HTTP $code)",
                        )
                    )
                }
                val baos = ByteArrayOutputStream()
                shaConn.inputStream.use { input ->
                    val buf = ByteArray(4096)
                    var total = 0
                    while (true) {
                        if (cancelFlag.get()) return VerifyInstallResult.Cancelled
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_SHA_FILE_BYTES) {
                            return VerifyInstallResult.Failed(
                                AppLang.tr(
                                    "ไฟล์ SHA256SUMS.txt มีขนาดใหญ่เกินขีดจำกัด",
                                    "SHA256SUMS.txt exceeds maximum allowed size",
                                )
                            )
                        }
                        baos.write(buf, 0, read)
                    }
                }
                baos.toString("UTF-8")
            } finally {
                shaConn.disconnect()
            }

            val expectedSha256 = parseExpectedSha256(shaText, apkAssetName)
                ?: return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ไม่พบค่า SHA-256 ของไฟล์ $apkAssetName ใน SHA256SUMS.txt",
                        "No SHA-256 entry found for $apkAssetName in SHA256SUMS.txt",
                    )
                )

            // Clean old .part files before downloading
            updatesDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part")) f.delete()
            }

            // Layer 2: Stream APK + Incremental SHA-256
            val apkConn = openValidatedConnection(apkUrl, "application/octet-stream", 25_000)
            val actualSha256 = try {
                val code = apkConn.responseCode
                if (code !in 200..299) {
                    return VerifyInstallResult.Failed(
                        AppLang.tr(
                            "ดาวน์โหลด APK ไม่สำเร็จ (HTTP $code)",
                            "Failed to download APK (HTTP $code)",
                        )
                    )
                }
                val contentLengthLong = apkConn.contentLengthLong
                if (contentLengthLong > MAX_APK_BYTES) {
                    return VerifyInstallResult.Failed(
                        AppLang.tr(
                            "ขนาด APK เกินขีดจำกัดความปลอดภัย (100 MiB)",
                            "APK size exceeds safety limit (100 MiB)",
                        )
                    )
                }
                val expectedTotal = if (contentLengthLong > 0L) contentLengthLong else release.apkSizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloadedBytes = 0L
                var lastReportMs = 0L
                var lastReportBytes = 0L

                apkConn.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            if (cancelFlag.get()) {
                                partFile.delete()
                                return VerifyInstallResult.Cancelled
                            }
                            val read = input.read(buf)
                            if (read <= 0) break
                            downloadedBytes += read
                            if (downloadedBytes > MAX_APK_BYTES) {
                                partFile.delete()
                                return VerifyInstallResult.Failed(
                                    AppLang.tr(
                                        "ไฟล์ APK เกินขีดจำกัดความปลอดภัยระหว่างดาวน์โหลด",
                                        "APK exceeded safety size limit during download",
                                    )
                                )
                            }
                            digest.update(buf, 0, read)
                            output.write(buf, 0, read)

                            val now = SystemClock.elapsedRealtime()
                            if (now - lastReportMs >= 80L || downloadedBytes - lastReportBytes >= 64L * 1024L) {
                                lastReportMs = now
                                lastReportBytes = downloadedBytes
                                onStage(DownloadStage.DownloadingApk(downloadedBytes, expectedTotal))
                            }
                        }
                        output.flush()
                    }
                }
                if (contentLengthLong > 0L && downloadedBytes != contentLengthLong) {
                    partFile.delete()
                    return VerifyInstallResult.Failed(
                        AppLang.tr(
                            "ดาวน์โหลดไม่ครบ ($downloadedBytes / $contentLengthLong ไบต์)",
                            "Incomplete download ($downloadedBytes / $contentLengthLong bytes)",
                        )
                    )
                }
                onStage(DownloadStage.Verifying)
                bytesToHex(digest.digest()).lowercase(Locale.US)
            } finally {
                apkConn.disconnect()
            }

            if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                partFile.delete()
                return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ตรวจสอบ SHA-256 ไม่ผ่าน! ไฟล์ถูกยกเลิกและลบทิ้งแล้ว",
                        "SHA-256 verification failed! Downloaded file has been deleted",
                    )
                )
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.delete()
                return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ไม่สามารถบันทึกไฟล์ APK ที่ตรวจสอบแล้วได้",
                        "Failed to finalize verified APK file",
                    )
                )
            }

            // Layer 3: Package Archive, Anti-Downgrade & Signing Certificate Pinning
            val archive = inspectDownloadedApk(context, finalFile)
            if (archive == null) {
                finalFile.delete()
                return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ไม่สามารถอ่านข้อมูลแพ็กเกจจากไฟล์ APK ได้",
                        "Unable to inspect package metadata from downloaded APK",
                    )
                )
            }
            if (archive.packageName != context.packageName) {
                finalFile.delete()
                return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ชื่อแพ็กเกจไม่ตรงกับแอปนี้ (${archive.packageName})",
                        "Package name mismatch (${archive.packageName})",
                    )
                )
            }

            val (installedVerName, installedVerCode) = getInstalledVersionInfo(context)
            val isNewerArchive = archive.versionCode >= installedVerCode &&
                (archive.versionCode > installedVerCode || isRemoteVersionNewer(archive.versionName, installedVerName))
            if (!isNewerArchive) {
                finalFile.delete()
                return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ปฏิเสธการติดตั้ง: เวอร์ชันใน APK ไม่ใหม่กว่าเวอร์ชันที่ติดตั้งอยู่",
                        "Install blocked: downloaded APK is not newer than the installed version",
                    )
                )
            }

            if (archive.certSha256s.size != 1 ||
                !archive.certSha256s[0].equals(OFFICIAL_RELEASE_CERT_SHA256, ignoreCase = true)
            ) {
                finalFile.delete()
                return VerifyInstallResult.Failed(
                    AppLang.tr(
                        "ลายเซ็น APK ไม่ตรงกับกุญแจ Release อย่างเป็นทางการ! ปฏิเสธการติดตั้ง",
                        "APK signing certificate does not match the official release key! Install blocked",
                    )
                )
            }

            val installedCerts = getInstalledSigningCertSha256(context)
            return if (installedCerts == archive.certSha256s) {
                VerifyInstallResult.ReadyToInstall(finalFile, actualSha256, archive.versionName)
            } else {
                finalFile.delete()
                VerifyInstallResult.DebugBuildSignatureMismatch(actualSha256, release.tagName)
            }
        } catch (e: Exception) {
            partFile.delete()
            finalFile.delete()
            if (cancelFlag.get()) {
                return VerifyInstallResult.Cancelled
            }
            return VerifyInstallResult.Failed(
                e.message ?: AppLang.tr("เกิดข้อผิดพลาดระหว่างอัปเดต", "Unexpected updater error")
            )
        }
    }

    fun buildInstallIntent(context: Context, verifiedApk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            verifiedApk,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun cleanupStaleUpdates(context: Context) {
        val updatesDir = File(context.cacheDir, "updates")
        if (!updatesDir.exists() || !updatesDir.isDirectory) return
        val now = System.currentTimeMillis()
        val (_, installedVerCode) = getInstalledVersionInfo(context)
        updatesDir.listFiles()?.forEach { file ->
            try {
                if (file.name.endsWith(".part")) {
                    file.delete()
                } else if (file.name.endsWith(".apk")) {
                    val tooOld = (now - file.lastModified()) > STALE_APK_AGE_MS
                    val archive = inspectDownloadedApk(context, file)
                    val alreadyInstalledOrOlder = archive != null && archive.versionCode <= installedVerCode
                    if (tooOld || alreadyInstalledOrOlder) {
                        file.delete()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
}
