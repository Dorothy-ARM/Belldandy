package moe.antimony.hoshi.features.english.sasayaki.transcription

import android.content.Context
import android.os.Build
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.sasayaki.transcription.HttpSasayakiModelTransport
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelFile
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelStore

@Serializable
internal data class EnglishAsrModelManifest(
    val modelId: String,
    val displayName: String,
    val sourceUrl: String,
    val license: String,
    val packFile: String,
    val frameShiftMs: Long = 20L,
    val timeOffsetMs: Long = 30L,
    val files: List<SasayakiModelFile>,
)

/**
 * Manages pinned Verdandi English ASR model descriptors and private storage under
 * `noBackupFilesDir/BelldandyEnglishAsr/models/`, completely isolated from upstream
 * `Nakuru/` and `SasayakiRuntime/` cleanup paths.
 */
@Singleton
internal class EnglishTranscriptionResources @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val json = Json { ignoreUnknownKeys = true }
    val root: File = File(context.noBackupFilesDir, ROOT_DIR)
    val modelsRoot: File = File(root, "models")
    val transcriptsRoot: File = File(root, "transcripts")

    @Volatile
    private var cachedManifest: EnglishAsrModelManifest? = null

    fun isAbiSupported(): Boolean =
        Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" || it == "x86_64" }

    fun loadManifest(): EnglishAsrModelManifest {
        cachedManifest?.let { return it }
        val parsed = context.assets.open(MANIFEST_ASSET).bufferedReader(Charsets.UTF_8).use {
            json.decodeFromString<EnglishAsrModelManifest>(it.readText())
        }
        cachedManifest = parsed
        return parsed
    }

    fun modelDirectory(manifest: EnglishAsrModelManifest = loadManifest()): File =
        File(modelsRoot, manifest.modelId)

    fun modelStore(manifest: EnglishAsrModelManifest = loadManifest()): SasayakiModelStore {
        if (!isAbiSupported()) {
            throw EnglishTranscriptionException(
                EnglishTranscriptionFailureKind.UnsupportedAbi,
                IOException("English on-device transcription requires a 64-bit Android device."),
            )
        }
        return SasayakiModelStore(
            directory = modelDirectory(manifest),
            transport = HttpSasayakiModelTransport(),
            ioDispatcher = ioDispatcher,
            files = manifest.files,
            readOnly = false,
        )
    }

    /** Reclaims storage from superseded English ASR model directories (such as legacy LibriHeavy ONNX). */
    suspend fun pruneObsoleteModels(activeManifest: EnglishAsrModelManifest = loadManifest()) = withContext(ioDispatcher) {
        if (!modelsRoot.isDirectory) return@withContext
        val activeName = activeManifest.modelId
        modelsRoot.listFiles()?.forEach { child ->
            if (child.name != activeName) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    suspend fun downloadedModelBytes(): Long = withContext(ioDispatcher) {
        if (!modelsRoot.isDirectory) return@withContext 0L
        modelsRoot.walkTopDown().filter(File::isFile).sumOf(File::length)
    }

    suspend fun deleteDownloadedModels(): Boolean = withContext(ioDispatcher) {
        if (!modelsRoot.exists()) return@withContext true
        modelsRoot.deleteRecursively()
    }

    companion object {
        const val ROOT_DIR = "BelldandyEnglishAsr"
        const val DEFAULT_MODEL_ID = "verdandi-en-zipfa-v1-q8"
        const val MANIFEST_ASSET = "english/transcription/verdandi-en-v1-q8.json"
    }
}
