package com.incognitums.p2pecho

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdater {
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

    fun cleanupStaleUpdates(context: Context) {
        // No-op in Google Play flavor.
    }

    fun getCachedRelease(context: Context): ReleaseInfo? = null

    fun skipVersion(context: Context, tag: String) {
        // No-op in Google Play flavor.
    }

    fun clearSkippedVersion(context: Context) {
        // No-op in Google Play flavor.
    }

    fun isAutoCheckEnabled(context: Context): Boolean = false

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        // No-op in Google Play flavor.
    }

    fun isCheckDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean = false

    fun getLastCheckMs(context: Context): Long = 0L

    fun getPendingUpdateIfAvailable(context: Context, localVersion: String): ReleaseInfo? = null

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

    fun isRemoteVersionNewer(remoteTag: String?, localVersion: String?): Boolean = false

    fun isOfficialReleaseBuild(context: Context): Boolean = true

    fun fetchLatestRelease(context: Context): Result<ReleaseInfo> =
        Result.failure(
            UnsupportedOperationException(
                AppLang.tr(
                    "อัปเดตผ่าน Google Play Store",
                    "Updates are delivered via Google Play Store",
                )
            )
        )

    fun downloadAndVerifyRelease(
        context: Context,
        release: ReleaseInfo,
        cancelFlag: AtomicBoolean,
        onStage: (DownloadStage) -> Unit,
    ): VerifyInstallResult = VerifyInstallResult.Cancelled

    fun buildInstallIntent(context: Context, verifiedApk: File): Intent = Intent()
}
