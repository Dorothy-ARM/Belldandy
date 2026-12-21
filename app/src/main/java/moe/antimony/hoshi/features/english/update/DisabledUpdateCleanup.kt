package moe.antimony.hoshi.features.english.update

import android.app.DownloadManager
import android.content.Context
import android.os.Environment
import java.io.File
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.features.update.UpdateDownloadStore
import moe.antimony.hoshi.features.update.previewDownloadStore
import moe.antimony.hoshi.features.update.updateDownloadStore

internal suspend fun cleanDisabledUpdateState(context: Context) {
    val appContext = context.applicationContext
    val downloadManager = runCatching { appContext.getSystemService(DownloadManager::class.java) }.getOrNull()
    clearStore(appContext.updateDownloadStore(), downloadManager)
    clearStore(appContext.previewDownloadStore(), downloadManager)
    val roots = listOfNotNull(
        runCatching { appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
        File(appContext.filesDir, "downloads"),
    ).distinct()
    for (root in roots) {
        deleteApkFiles(root)
        deleteApkFiles(File(root, "previews"))
    }
}

private suspend fun clearStore(store: UpdateDownloadStore, downloadManager: DownloadManager?) {
    try {
        val record = store.load() ?: return
        val id = record.downloadId
        if (id != null) {
            if (downloadManager == null) return
            downloadManager.remove(id)
        }
        store.clear()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Best-effort cleanup for upgrades from builds that had in-app updates enabled.
    }
}

private fun deleteApkFiles(directory: File) {
    if (!directory.isDirectory) return
    directory.listFiles { file -> file.isFile && file.extension.equals("apk", ignoreCase = true) }
        ?.forEach { file -> runCatching { file.delete() } }
}
