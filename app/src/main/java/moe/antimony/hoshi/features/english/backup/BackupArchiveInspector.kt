package moe.antimony.hoshi.features.english.backup

import androidx.annotation.StringRes
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R

internal enum class BackupArchive(@param:StringRes val mismatch: Int) {
    Books(R.string.backup_books_wrong_archive),
    Dictionaries(R.string.backup_dictionaries_wrong_archive),
}

internal class BackupArchiveException(@param:StringRes val reason: Int, detail: String) : IOException(detail)

private val dictionaryTypeFolders = setOf("Term", "Kanji", "Pitch", "Frequency")
private val bookFiles = setOf(
    "metadata.json", "bookmark.json", "bookinfo.json", "statistics.json",
    "highlights.json", "sasayaki_playback.json", "sasayaki_match.json",
)
private val ttuFile = Regex("(bookdata_.*[.]zip|(progress|statistics)_.*[.]json)")

// Keep the temp file inside the try even if returning from IO loses a race with cancellation.
internal suspend fun withInspectedBackup(
    cacheDir: File,
    ioDispatcher: CoroutineDispatcher,
    expected: BackupArchive,
    open: () -> InputStream,
    restore: suspend (File) -> Unit,
) {
    var staged: File? = null
    try {
        val archive = withContext(ioDispatcher) {
            cacheDir.mkdirs()
            val file = File.createTempFile("restore-", ".hoshi", cacheDir)
            staged = file
            open().use { input -> file.outputStream().use { input.copyTo(it) } }
            inspectBackup(file, expected)
            file
        }
        restore(archive)
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) { staged?.delete() }
    }
}

private suspend fun inspectBackup(file: File, expected: BackupArchive) {
    val owner = currentCoroutineContext()
    var books = false
    var dictionaries = false
    var ttu = false
    var empty = true
    ZipFile(file).use { zip ->
        val buffer = ByteArray(64 * 1024)
        for (entry in zip.entries()) {
            owner.ensureActive()
            if (entry.isDirectory) continue
            empty = false
            val path = entry.name
            require('\\' !in path && '\u0000' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
                "Invalid archive path: $path"
            }
            val folder = path.substringBefore('/', "")
            val child = path.substringAfter('/', "")
            val secondLevel = child.isNotEmpty() && '/' !in child
            if (path == "config.json" ||
                folder == ".hoshi-profiles" ||
                (folder in dictionaryTypeFolders && path.count { it == '/' } == 2 && path.endsWith("/index.json"))
            ) dictionaries = true
            if (path == "shelves.json" || path == "series_names.json" ||
                entry.comment == "moe.antimony.hoshi.bookshelf.series.v1" || folder == "statistics_archive" ||
                secondLevel && (child in bookFiles || child.endsWith(".epub", ignoreCase = true))
            ) books = true
            if (secondLevel && ttuFile.matches(child)) ttu = true

            // ZipFile can open a damaged payload with an intact central directory.
            val crc = CRC32()
            var size = 0L
            zip.getInputStream(entry).use { input ->
                while (true) {
                    owner.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    crc.update(buffer, 0, count)
                    size += count
                }
            }
            if ((entry.size >= 0L && size != entry.size) || (entry.crc >= 0L && crc.value != entry.crc)) {
                throw IOException("Corrupt ZIP entry: $path")
            }
        }
    }
    if (empty) throw BackupArchiveException(R.string.backup_archive_empty, "No files in ZIP")
    if (ttu || books == dictionaries || books != (expected == BackupArchive.Books)) {
        throw BackupArchiveException(expected.mismatch, "Books=$books, Dictionaries=$dictionaries, TTU=$ttu")
    }
}
