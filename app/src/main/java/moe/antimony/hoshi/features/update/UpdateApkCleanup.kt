package moe.antimony.hoshi.features.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import moe.antimony.hoshi.BuildConfig

internal data class UpdateApkArchiveInfo(
    val packageName: String?,
    val versionName: String?,
)

internal fun shouldDeleteUpdateApk(
    archiveInfo: UpdateApkArchiveInfo?,
    currentPackageName: String,
    currentVersionName: String,
): Boolean =
    archiveInfo?.packageName == currentPackageName &&
        archiveInfo.versionName == currentVersionName

internal fun Context.isInstalledUpdate(file: File): Boolean =
    shouldDeleteUpdateApk(
        archiveInfo = packageManager.archiveInfo(file.absolutePath),
        currentPackageName = packageName,
        currentVersionName = BuildConfig.VERSION_NAME,
    )

internal suspend fun UpdateDownloadStore.removeInstalledApks(
    files: List<File>,
    isInstalled: (File) -> Boolean,
): UpdateDownloadRecord? {
    val original = load()
    for (file in files) {
        val matches = original?.fileName == file.name
        if (matches && original.status == UpdateDownloadRecordStatus.Downloading) continue
        if (!isInstalled(file) || !file.delete()) continue
        // Available and Skipped also use the fixed APK file name. They do not own this file.
        if (matches && original.status == UpdateDownloadRecordStatus.Downloaded) {
            clear(expected = original)
        }
    }
    return original
}

private fun PackageManager.archiveInfo(path: String): UpdateApkArchiveInfo? {
    val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        getPackageArchiveInfo(path, 0)
    } ?: return null
    return UpdateApkArchiveInfo(
        packageName = packageInfo.packageName,
        versionName = packageInfo.versionName,
    )
}

/** Verify the archive before showing an install prompt, including downloads retried through a mirror. */
@Suppress("DEPRECATION")
internal fun Context.verifyBelldandyArchive(file: File, expectedVersion: String) {
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val apk = requireNotNull(packageManager.getPackageArchiveInfo(file.absolutePath, flags)) { "Invalid APK" }
    val installed = packageManager.getPackageInfo(packageName, flags)
    fun android.content.pm.PackageInfo.signers() =
        if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
    val signer = requireNotNull(installed.signers()?.singleOrNull()) { "Missing installed signer" }
    val newer = if (Build.VERSION.SDK_INT >= 28) apk.longVersionCode > installed.longVersionCode
        else apk.versionCode > installed.versionCode
    require(apk.packageName == packageName && apk.versionName == expectedVersion && newer &&
        apk.signers()?.singleOrNull() == signer) { "Incompatible Belldandy update" }
}
