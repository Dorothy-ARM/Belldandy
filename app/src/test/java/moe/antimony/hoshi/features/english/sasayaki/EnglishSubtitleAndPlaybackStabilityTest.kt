package moe.antimony.hoshi.features.english.sasayaki

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.features.sasayaki.SasayakiAudioRestoreCallbacks
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackController
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackEngine
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackPreparer
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackRepository
import moe.antimony.hoshi.features.sasayaki.SasayakiPlaybackSource
import moe.antimony.hoshi.features.sasayaki.SasayakiPreparedPlayback
import moe.antimony.hoshi.features.sasayaki.SasayakiTickScheduler
import moe.antimony.hoshi.features.sasayaki.commitSubtitleMatch
import moe.antimony.hoshi.ui.ErrorDiagnosticEvents
import moe.antimony.hoshi.ui.UiText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnglishSubtitleAndPlaybackStabilityTest {
    private val diagnostics = ErrorDiagnosticEvents.buffer

    @Before
    @After
    fun clearDiagnostics() {
        diagnostics.drain()
    }

    @Test
    fun playbackPersistenceFailureDoesNotCrashAndRecoversOnNextSave() = runTest {
        val dir = Files.createTempDirectory("sasayaki-save-fail").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var uncaught: Throwable? = null
            val persistenceScope = CoroutineScope(
                SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, error -> uncaught = error },
            )
            var shouldFail = true
            val savedPositions = mutableListOf<Double>()
            val repo = object : SasayakiPlaybackRepository {
                override suspend fun load(): SasayakiPlaybackData? = null
                override suspend fun saveVolumeGainDb(value: Int) = Unit
                override suspend fun save(playback: SasayakiPlaybackData) {
                    if (shouldFail) throw IOException("disk full")
                    savedPositions += playback.lastPosition
                }
            }
            val controller = createController(dir, repo, persistenceScope, dispatcher)

            controller.setDelay(0.5)
            controller.saveDelay()
            runCurrent()

            assertNull("Save IOException must not escape as uncaught exception", uncaught)
            val err = controller.errorMessage as? UiText.Joined
            assertNotNull("Save failure must surface via errorMessage", err)
            assertEquals(UiText.Resource(R.string.sasayaki_playback_save_failed), err!!.parts.first())
            assertEquals(1, diagnostics.drain().size)

            shouldFail = false
            controller.setRate(1.25f)
            controller.saveRate()
            runCurrent()

            assertNull("Subsequent successful save must clear save error", controller.errorMessage)
            assertEquals(1, savedPositions.size)
            controller.release()
            runCurrent()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun flushReleasedSavesWaitsForInFlightSaveAfterControllerRelease() = runTest {
        val dir = Files.createTempDirectory("sasayaki-flush-release").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val persistenceScope = CoroutineScope(SupervisorJob() + dispatcher)
            val saveStarted = CompletableDeferred<Unit>()
            val allowSaveFinish = CompletableDeferred<Unit>()
            var saveFinished = false
            val repo = object : SasayakiPlaybackRepository {
                override suspend fun load(): SasayakiPlaybackData? = null
                override suspend fun saveVolumeGainDb(value: Int) = Unit
                override suspend fun save(playback: SasayakiPlaybackData) {
                    saveStarted.complete(Unit)
                    allowSaveFinish.await()
                    saveFinished = true
                }
            }
            val controller = createController(dir, repo, persistenceScope, dispatcher)
            controller.setDelay(0.5)
            controller.saveDelay()
            runCurrent()
            assertTrue(saveStarted.isCompleted)

            controller.release()
            val flushJob = launch { SasayakiPlaybackController.flushReleasedSaves() }
            runCurrent()
            assertFalse(flushJob.isCompleted)

            allowSaveFinish.complete(Unit)
            runCurrent()
            assertTrue(saveFinished)
            assertTrue(flushJob.isCompleted)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun commitSubtitleMatchDeliversNotificationEvenIfCallerIsCancelledDuringSave() = runTest {
        val mainDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        try {
            val saveStarted = CompletableDeferred<Unit>()
            val allowSaveFinish = CompletableDeferred<Unit>()
            var saved = false
            var notified = false

            val job = launch {
                commitSubtitleMatch(
                    save = {
                        saveStarted.complete(Unit)
                        allowSaveFinish.await()
                        saved = true
                    },
                    notify = { notified = true },
                )
            }
            saveStarted.await()
            job.cancel()
            allowSaveFinish.complete(Unit)
            job.join()

            assertTrue(saved)
            assertTrue("Notification must run after disk commit even if panel dismissed", notified)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun commitSubtitleMatchSkipsSaveWhenCancelledBeforeStarting() = runTest {
        var saved = false
        var notified = false
        val job = launch {
            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.cancel()
            commitSubtitleMatch(
                save = { saved = true },
                notify = { notified = true },
            )
        }
        job.join()
        assertFalse(saved)
        assertFalse(notified)
    }

    private fun createController(
        bookRoot: File,
        repo: SasayakiPlaybackRepository,
        persistenceScope: CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): SasayakiPlaybackController {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = bookRoot
        }
        val engine = object : SasayakiPlaybackEngine {
            override var currentPositionMs: Int = 0
            override val durationMs: Int = 60_000
            override val volumeGainError: UiText? = null
            override fun start(rate: Float) = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Int) { currentPositionMs = positionMs }
            override fun setRate(rate: Float) = Unit
            override fun setVolumeGainDb(gainDb: Int) = Unit
            override fun release() = Unit
        }
        val preparer = object : SasayakiPlaybackPreparer {
            override fun prepare(
                source: SasayakiPlaybackSource,
                startPositionMs: Int,
                title: String,
                artworkFile: File?,
                callbacks: SasayakiAudioRestoreCallbacks,
            ): SasayakiPreparedPlayback = SasayakiPreparedPlayback(engine, engine.durationMs)
        }
        val scheduler = object : SasayakiTickScheduler {
            override fun postTick() = Unit
            override fun stopTicking() = Unit
        }
        return SasayakiPlaybackController(
            context = context,
            bookRoot = bookRoot,
            playbackRepository = repo,
            bookTitle = "Test Book",
            bookCoverFile = null,
            matchData = null,
            initialPlayback = SasayakiPlaybackData(lastPosition = 1.0),
            persistenceScope = persistenceScope,
            getCurrentChapterIndex = { 0 },
            onCue = { _, _, _ -> },
            onClearCue = {},
            playbackPreparer = preparer,
            persistenceDispatcher = dispatcher,
            restoreAudioOnCreate = false,
            tickScheduler = scheduler,
        )
    }
}
