package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.io.File
import java.nio.file.Files
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.SasayakiMatchSource
import moe.antimony.hoshi.features.sasayaki.EnglishSasayakiCueAudioRangeResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishTranscriptStoreAndAlignerTest {
    @Test
    fun transcriptStoreRecoversFromTornCrashTailAndPreservesBackup() {
        val tempDir = Files.createTempDirectory("en-asr-store-test").toFile()
        try {
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val bookRoot = File(tempDir, "book-a").apply { mkdirs() }

            val seg1 = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2000L,
                rawStartMs = 100L,
                rawEndMs = 1800L,
                tokens = listOf(" Hello", " world", "."),
                tokenTimesMs = listOf(120L, 600L, 1100L),
            )
            val seg2 = EnglishTranscribedSegment(
                startMs = 2500L,
                endMs = 5000L,
                rawStartMs = 2600L,
                rawEndMs = 4800L,
                tokens = listOf(" Second", " line", "."),
                tokenTimesMs = listOf(2700L, 3200L, 4000L),
                tokenEndTimesMs = listOf(3120L, 3860L, 4040L),
            )

            val initialBytes = store.prepareLog(bookRoot, null)
            assertEquals(0L, initialBytes)

            val state1 = store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg1),
                previousCommittedBytes = initialBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "model-v1",
                    source = "file:///book.m4b",
                    durationSeconds = 100.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                ),
            )
            assertTrue(state1.committedBytes > 0L)

            // Simulate power loss leaving a torn uncommitted JSON line at EOF.
            val logFile = File(store.bookDirectory(bookRoot), state1.logFileName)
            logFile.appendText("{\"s\":9999,\"e\":12000,\"broken")

            val loaded = store.load(bookRoot)
            assertNotNull(loaded)
            assertEquals(1, loaded!!.segments.size)
            assertEquals(seg1, loaded.segments[0])

            val cleanedBytes = store.prepareLog(bookRoot, loaded.state)
            assertEquals(state1.committedBytes, cleanedBytes)
            assertEquals(state1.committedBytes, logFile.length())

            val state2 = store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg2),
                previousCommittedBytes = cleanedBytes,
                nextStateWithoutBytes = state1.copy(
                    resumeSample = 80_000L,
                    throughSeconds = 5.0,
                    committedSegments = 2,
                    complete = true,
                ),
            )
            val reloaded2 = store.load(bookRoot)
            assertNotNull(reloaded2)
            assertEquals(2, reloaded2!!.segments.size)
            assertTrue(reloaded2.isComplete)
            assertEquals(seg2, reloaded2.segments[1])
            assertEquals(state2.committedBytes, logFile.length())

            // External subtitle backup survives clear() and restores cleanly.
            val backup = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Hello world.", 0, 0, 10)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            store.savePreviousMatchBackup(bookRoot, backup)
            store.clear(bookRoot)
            assertNull(store.load(bookRoot))
            assertEquals(backup, store.loadPreviousMatchBackup(bookRoot))
            store.clearPreviousMatchBackup(bookRoot)
            assertNull(store.loadPreviousMatchBackup(bookRoot))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun transcriptStoreRejectsCheckpointAndBackupWhenEpubFingerprintChanges() {
        val tempDir = Files.createTempDirectory("en-asr-fp-test").toFile()
        try {
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val bookRoot = File(tempDir, "book-fp").apply { mkdirs() }
            val seg = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2000L,
                rawStartMs = 100L,
                rawEndMs = 1800L,
                tokens = listOf(" Hello", "."),
                tokenTimesMs = listOf(120L, 600L),
            )
            val fpV1 = "book-id|v1.epub:1000:10"
            val fpV2 = "book-id|v2.epub:1024:20"
            val initialBytes = store.prepareLog(bookRoot, null)
            store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(seg),
                previousCommittedBytes = initialBytes,
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "model-v1",
                    source = "file:///book.m4b",
                    durationSeconds = 30.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                    epubFingerprint = fpV1,
                    vadNoiseFloorDb = -62.5,
                ),
            )
            val backup = SasayakiMatchData(
                matches = listOf(SasayakiMatch("0", 0.0, 2.0, "Hello.", 0, 0, 6)),
                unmatched = 0,
                source = SasayakiMatchSource.Subtitles,
            )
            store.savePreviousMatchBackup(bookRoot, backup, epubFingerprint = fpV1)

            val loadedV1 = store.load(bookRoot, expectedEpubFingerprint = fpV1)
            assertNotNull(loadedV1)
            assertEquals(-62.5, loadedV1!!.state.vadNoiseFloorDb!!, 1e-6)
            assertEquals(backup, store.loadPreviousMatchBackup(bookRoot, expectedEpubFingerprint = fpV1))

            assertNull(store.loadState(bookRoot, expectedEpubFingerprint = fpV2))
            assertNull(store.load(bookRoot, expectedEpubFingerprint = fpV2))
            assertNull(store.loadPreviousMatchBackup(bookRoot, expectedEpubFingerprint = fpV2))

            store.clearAllBookData(bookRoot)
            assertNull(store.loadState(bookRoot))
            assertNull(store.loadPreviousMatchBackup(bookRoot))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun transcriptStoreUsesGenerationLogsAndSupportsDurationOvershoot() {
        val tempDir = Files.createTempDirectory("en-asr-gen-overshoot-test").toFile()
        try {
            val store = EnglishTranscriptStore(File(tempDir, "transcripts"))
            val bookRoot = File(tempDir, "book-gen").apply { mkdirs() }
            val segA = EnglishTranscribedSegment(
                startMs = 0L,
                endMs = 2_000L,
                rawStartMs = 100L,
                rawEndMs = 1_800L,
                tokens = listOf(" First", "."),
                tokenTimesMs = listOf(120L, 600L),
            )
            // Segment beyond container header duration (100.0s) simulating VBR decoded audio overshoot.
            val segOvershoot = EnglishTranscribedSegment(
                startMs = 101_000L,
                endMs = 104_500L,
                rawStartMs = 101_200L,
                rawEndMs = 104_200L,
                tokens = listOf(" Late", " tail", "."),
                tokenTimesMs = listOf(101_300L, 102_500L, 104_000L),
                tokenEndTimesMs = listOf(102_000L, 103_800L, 104_400L),
            )

            val s1 = store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(segA),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "model-v1",
                    source = "file:///a.m4b",
                    durationSeconds = 100.0,
                    resumeSample = 32_000L,
                    throughSeconds = 2.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = false,
                ),
            )
            assertTrue(s1.logFileName.startsWith("segments-") && s1.logFileName.endsWith(".jsonl"))
            val firstGenFile = File(store.bookDirectory(bookRoot), s1.logFileName)
            assertTrue(firstGenFile.isFile)

            // Replace with a brand-new run containing a segment past the container duration header.
            val s2 = store.commitBatch(
                bookRoot = bookRoot,
                appendedSegments = listOf(segOvershoot),
                previousCommittedBytes = store.prepareLog(bookRoot, null),
                nextStateWithoutBytes = EnglishTranscriptCheckpointState(
                    modelId = "model-v1",
                    source = "file:///b.mp3",
                    durationSeconds = 100.0,
                    resumeSample = 1_672_000L,
                    throughSeconds = 100.0,
                    committedSegments = 1,
                    committedBytes = 0L,
                    complete = true,
                ),
            )
            assertTrue(s2.logFileName != s1.logFileName)
            assertTrue("Superseded generation file must be pruned after state.json commits", !firstGenFile.exists())
            assertEquals(100.0, s2.durationSeconds, 1e-6)
            assertEquals(104.5, s2.effectiveDurationSeconds!!, 1e-6)

            val reloaded = store.load(bookRoot)
            assertNotNull("Checkpoint with decoded duration overshoot must reload cleanly", reloaded)
            assertEquals(listOf(segOvershoot), reloaded!!.segments)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun incrementalAlignerLocksPrefixMatchesFullResultAndSupportsAnkiAudioExpansion() {
        val sentences = listOf(
            "Dorothy lived in the midst of the great Kansas prairies with Uncle Henry.",
            "Uncle Henry was a farmer and Aunt Em was the farmer's wife.",
            "Their house was small because the lumber to build it had to be carried by wagon many miles.",
            "There were four walls a floor and a roof which made one room.",
            "In this room stood a rusty looking cooking stove a cupboard for the dishes and a table.",
            "Uncle Henry and Aunt Em had a big bed in one corner and Dorothy had a little bed in another corner.",
            "There was no garret at all and no cellar except a small hole dug in the ground.",
            "When Dorothy stood in the doorway and looked around she could see nothing but the great gray prairie.",
            "Not a tree nor a house broke the broad sweep of flat country that reached to the edge of the sky.",
            "The sun had baked the plowed land into a gray mass with little cracks running through it.",
        )
        val html = "<html><body>" + sentences.joinToString("") { "<p>$it</p>" } + "</body></html>"
        val book = EpubBook(
            title = "Wizard of Oz Test",
            language = "en",
            chapters = listOf(EpubChapter("ch0", "ch0.xhtml", "application/xhtml+xml", html)),
        )

        val segments = sentences.mapIndexed { idx, sentence ->
            val startMs = idx * 4_000L
            val words = sentence.split(" ").mapIndexed { wi, w -> if (wi == 0) w else " $w" }
            val times = words.indices.map { wi -> startMs + 200L + wi * 200L }
            EnglishTranscribedSegment(
                startMs = startMs,
                endMs = startMs + 3_800L,
                rawStartMs = startMs + 100L,
                rawEndMs = startMs + 3_500L,
                tokens = words,
                tokenTimesMs = times,
            )
        }

        val aligner = EnglishIncrementalAligner(book)
        val partial = aligner.alignIncremental(segments.take(6))
        assertEquals(6, partial.matches.size)
        assertEquals(SasayakiMatchSource.Transcription, partial.source)
        assertTrue(partial.matches.all { it.id == "${it.chapterIndex}-${it.start}" })

        val incrementalFull = aligner.alignIncremental(segments)
        val finalFull = aligner.alignFinal(segments)
        assertEquals(sentences.size, incrementalFull.matches.size)
        assertEquals(sentences.size, finalFull.matches.size)
        assertEquals(finalFull.matches.map { it.start to it.length }, incrementalFull.matches.map { it.start to it.length })

        // Verify Anki audio resolver activates English fuzzy expansion for Transcription cues
        // even when ASR cue text has minor transcription errors ("mist" vs "midst", "M" vs "Em").
        val fuzzyMatches = finalFull.matches.toMutableList()
        fuzzyMatches[0] = fuzzyMatches[0].copy(
            text = "Dorothy lived in the mist of the great Kansas prairies with Uncle Henry",
        )
        fuzzyMatches[1] = fuzzyMatches[1].copy(
            text = "Uncle Henry was a farmer and Aunt M was the farmers wife",
        )
        val fuzzyData = finalFull.copy(matches = fuzzyMatches)
        val combinedSentence = "${sentences[0]} ${sentences[1]}"
        val range = EnglishSasayakiCueAudioRangeResolver.resolve(fuzzyData, fuzzyMatches[0], combinedSentence, delay = 0.0)
        assertEquals(fuzzyMatches[0].startTime, range.startTime, 1e-6)
        assertEquals(fuzzyMatches[1].endTime, range.endTime, 1e-6)
    }

    @Test
    fun incrementalAlignerRecoversAcrossLargeChapterSkip() {
        val ch0Sentences = (1..8).map { i ->
            "Chapter zero narrative line number $i describes the bright morning harbor before departure."
        }
        val skippedPadding = (1..260).joinToString("") { i ->
            "<p>Skipped interlude paragraph $i contains completely unrelated archival maritime inventory records " +
                "cataloging timber, lanterns, compasses, and canvas sails across warehouse aisle $i.</p>"
        }
        assertTrue("Skipped chapter must exceed 16384-char local resync window", skippedPadding.length > 20_000)
        val ch2Sentences = listOf(
            "Elizabeth stepped onto the cobbled stone quay as autumn rain fell across Bristol.",
            "The steamship whistle echoed across the darkened river estuary toward the open channel.",
            "Passengers hurried beneath dripping umbrellas while porters wheeled heavy leather trunks.",
            "Captainalloway checked the brass chronometer beside the lantern on the wooden bridge.",
            "Deckhands coiled wet hemp hawser lines around iron bollards near the bowsprit.",
            "Coal smoke drifted low above the slate roofs and brick chimneys along the waterfront.",
            "A telegraph messenger sprinted up the gangplank clutching a sealed wax envelope.",
            "Inside the warm dining saloon musicians tuned violins beside polished mahogany tables.",
            "The pilot boat cast off smoothly and guided the hull past the outer breakwater lighthouse.",
            "Soon the rolling Atlantic swell lifted the bow steadily into the twilight horizon.",
        )

        val book = EpubBook(
            title = "Chapter Skip Test",
            language = "en",
            chapters = listOf(
                EpubChapter("ch0", "ch0.xhtml", "application/xhtml+xml", "<html><body>" + ch0Sentences.joinToString("") { "<p>$it</p>" } + "</body></html>"),
                EpubChapter("ch1", "ch1.xhtml", "application/xhtml+xml", "<html><body>$skippedPadding</body></html>"),
                EpubChapter("ch2", "ch2.xhtml", "application/xhtml+xml", "<html><body>" + ch2Sentences.joinToString("") { "<p>$it</p>" } + "</body></html>"),
            ),
        )

        fun toSegments(lines: List<String>, startIdx: Int): List<EnglishTranscribedSegment> = lines.mapIndexed { offset, sentence ->
            val idx = startIdx + offset
            val startMs = idx * 4_000L
            val words = sentence.split(" ").mapIndexed { wi, w -> if (wi == 0) w else " $w" }
            val times = words.indices.map { wi -> startMs + 200L + wi * 180L }
            EnglishTranscribedSegment(
                startMs = startMs,
                endMs = startMs + 3_800L,
                rawStartMs = startMs + 100L,
                rawEndMs = startMs + 3_500L,
                tokens = words,
                tokenTimesMs = times,
            )
        }

        val ch0Segs = toSegments(ch0Sentences, 0)
        val ch2Segs = toSegments(ch2Sentences, ch0Sentences.size)
        val aligner = EnglishIncrementalAligner(book)

        val afterCh0 = aligner.alignIncremental(ch0Segs)
        assertEquals(ch0Sentences.size, afterCh0.matches.size)
        assertTrue(afterCh0.matches.all { it.chapterIndex == 0 })

        // Now jump straight over >20,000-character Chapter 1 into Chapter 2.
        val afterSkip = aligner.alignIncremental(ch0Segs + ch2Segs)
        val ch2Matches = afterSkip.matches.filter { it.chapterIndex == 2 }
        assertTrue(
            "Expected incremental aligner to re-anchor in Chapter 2 after >20k skip, got ${ch2Matches.size} matches",
            ch2Matches.size >= 8,
        )
    }

    @Test
    fun tokenAlignerRestoresCleanEpubSpellingSkipsOmittedNarrationAndRejectsWrongBook() {
        val sentences = listOf(
            "Mr. and Mrs. Dursley, of number four, Privet Drive, were proud to say that they were perfectly normal.",
            "\"I have never heard of Voldemort,\" whispered Harry quietly in the dark hallway.",
            "Aunt Petunia snapped sharply and slammed the kitchen door behind her.",
            "Professor McGonagall stared over her square spectacles at the quiet street outside.",
            "\"Are you quite sure about that?\" asked Dumbledore calmly.",
            "Harry looked down at the mysterious emerald ink envelope in his trembling hands.",
        )
        val html = "<html><body>" + sentences.joinToString("") { "<p>$it</p>" } + "</body></html>"
        val book = EpubBook(
            title = "Clean EPUB & Omitted Narration Test",
            language = "en",
            chapters = listOf(EpubChapter("ch0", "ch0.xhtml", "application/xhtml+xml", html)),
        )

        // Simulate Full-Cast audio: ASR misspells "Voldemort" -> "Faldemore", "McGonagall" -> "Macgonigal",
        // AND completely omits sentence #3 ("Aunt Petunia snapped sharply...").
        val spokenLines = listOf(
            "Mr. and Mrs. Dursley of number four Privet Drive were proud to say that they were perfectly normal.",
            "I have never heard of Faldemore whispered Harry quietly in the dark hallway.",
            // Sentence 3 omitted completely by Full-Cast narration!
            "Professor Macgonigal stared over her square spectacles at the quiet street outside.",
            "Are you quite sure about that asked Dumbledore calmly.",
            "Harry looked down at the mysterious emerald ink envelope in his trembling hands.",
        )
        val segments = spokenLines.mapIndexed { idx, line ->
            val startMs = idx * 5_000L
            val words = line.split(" ").mapIndexed { wi, w -> if (wi == 0) w else " $w" }
            val times = words.indices.map { wi -> startMs + 150L + wi * 200L }
            EnglishTranscribedSegment(
                startMs = startMs,
                endMs = startMs + 4_500L,
                rawStartMs = startMs + 100L,
                rawEndMs = startMs + 4_200L,
                tokens = words,
                tokenTimesMs = times,
            )
        }

        val aligner = EnglishTranscriptTokenAligner(book)
        val result = aligner.align(segments, finalPass = true)
        assertEquals(
            "Expected 6 cues (dialogue question split cleanly from tag, omitted Petunia sentence skipped), got: ${result.matches.map { it.text }}",
            6,
            result.matches.size,
        )
        assertTrue(
            "Expected publication spelling 'Voldemort', got: ${result.matches.map { it.text }}",
            result.matches.any { it.text.contains("Voldemort") && !it.text.contains("Faldemore") },
        )
        assertTrue(
            "Expected publication spelling 'McGonagall'",
            result.matches.any { it.text.contains("McGonagall") && !it.text.contains("Macgonigal") },
        )
        assertTrue(
            "Omitted Full-Cast sentence must NOT be hallucinated into matches",
            result.matches.none { it.text.contains("Petunia") },
        )
        assertTrue(
            "Dialogue question should isolate cleanly from trailing tag",
            result.matches.any { it.text == "\"Are you quite sure about that?\"" },
        )

        // Two-word omitted trailing dialogue tag ("said Harry.") and mid-sentence omitted narrator
        // clause must NOT be snapped or bridged back into the emitted subtitles.
        val tagBook = EpubBook(
            title = "Omitted Tag Guard Test",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    "ch0",
                    "ch0.xhtml",
                    "application/xhtml+xml",
                    "<html><body>" +
                        "<p>\"We must leave the corridor right now,\" said Harry.</p>" +
                        "<p>\"Stay back,\" murmured Ron nervously behind the stone pillar, \"the troll is coming.\"</p>" +
                        "<p>Hermione quickly raised her wand toward the massive wooden club.</p>" +
                        "</body></html>",
                ),
            ),
        )
        val tagSpoken = listOf(
            "We must leave the corridor right now",
            "Stay back the troll is coming",
            "Hermione quickly raised her wand toward the massive wooden club",
        ).mapIndexed { idx, line ->
            val startMs = idx * 4_000L
            val words = line.split(" ").mapIndexed { wi, w -> if (wi == 0) w else " $w" }
            val times = words.indices.map { wi -> startMs + 100L + wi * 200L }
            EnglishTranscribedSegment(
                startMs = startMs,
                endMs = startMs + 3_500L,
                rawStartMs = startMs + 50L,
                rawEndMs = startMs + 3_200L,
                tokens = words,
                tokenTimesMs = times,
            )
        }
        val tagResult = EnglishTranscriptTokenAligner(tagBook).align(tagSpoken, finalPass = true)
        assertTrue(
            "Omitted two-word trailing tag 'said Harry' must not be snapped back: ${tagResult.matches.map { it.text }}",
            tagResult.matches.none { it.text.contains("said Harry") },
        )
        assertTrue(
            "Omitted mid-sentence narrator clause must not be bridged back: ${tagResult.matches.map { it.text }}",
            tagResult.matches.none { it.text.contains("murmured Ron") },
        )
        assertTrue(
            "Spoken dialogue before/after omitted clause should both be preserved: ${tagResult.matches.map { it.text }}",
            tagResult.matches.any { it.text.contains("We must leave") } &&
                tagResult.matches.any { it.text.contains("the troll is coming") },
        )

        // Wrong book must be rejected cleanly with zero matches.
        val wrongBook = EpubBook(
            title = "Completely Different Space Novel",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    "ch0",
                    "ch0.xhtml",
                    "application/xhtml+xml",
                    "<html><body><p>Orbital thrusters ignited above Ganymede Station while engineers monitored plasma containment coils across reactor bay seven.</p>" +
                        "<p>Commander Vasquez reviewed telemetry trajectories for the outbound freighter convoy approaching Saturn rings.</p></body></html>",
                ),
            ),
        )
        val wrongResult = EnglishTranscriptTokenAligner(wrongBook).align(segments, finalPass = true)
        assertTrue("Wrong book must yield empty matches, got ${wrongResult.matches.size}", wrongResult.matches.isEmpty())
    }

    private fun speech(ms: Long, phrase: String, step: Long = 250, duration: Long = 180): EnglishTranscribedSegment {
        val tokens = phrase.split(' ').map { " $it" }
        val starts = tokens.indices.map { ms + it * step }
        val ends = starts.map { it + duration }
        return EnglishTranscribedSegment(ms, ends.last(), ms, ends.last(), tokens, starts, ends)
    }

    private fun replay(text: String, vararg rows: EnglishTranscribedSegment): SasayakiMatchData {
        val paragraphs = text.lines().joinToString("") { "<p>$it</p>" }
        val chapter = EpubChapter("x", "x.xhtml", "application/xhtml+xml", "<html><body>$paragraphs</body></html>")
        val book = EpubBook(title = "Fixture", language = "en", chapters = listOf(chapter))
        return EnglishTranscriptTokenAligner(book).align(rows.toList(), finalPass = true)
    }

    @Test
    fun spellingKeysSupplyExactAnchorsAndRetainOriginalTextAndOffsets() {
        val publication = listOf(
            "Mister missus moustache neighbours colours coloured colouring favourites honoured",
            "humour labour favour flavour rumour odour harbour armour parlour behaviour",
            "grey defence offence licence practise centres theatres metres travelling travelled",
            "marvellous pyjamas catalogue dialogue jewellery smouldering realised recognises apologised organise blonde",
        )
        val transcript = listOf(
            "mr mrs mustache neighbors colors colored coloring favorites honored",
            "humor labor favor flavor rumor odor harbor armor parlor behavior",
            "gray defense offense license practice centers theaters meters traveling traveled",
            "marvelous pajamas catalog dialog jewelry smoldering realized recognizes apologized organize blond",
        )
        val rows = transcript.mapIndexed { i, line -> speech(1000L + 4000L * i, line) }
        val cues = replay(publication.joinToString("\n"), *rows.toTypedArray()).matches
        assertEquals(publication, cues.map { it.text })
        var offset = 0
        for ((i, line) in publication.withIndex()) {
            assertEquals(offset, cues[i].start)
            assertEquals(line.count(Char::isLetter), cues[i].length)
            offset += cues[i].length
            assertEquals(line, replay(line, rows[i]).matches.single().text)
        }
        assertTrue(replay("A doctor arrived early.", speech(0, "a dr arrived early")).matches.isEmpty())
    }

    @Test
    fun titlesAfterSilenceKeepSpeechStarts() {
        val cues = replay(
            "Someone painted a fake mustache. Mrs. Dursley bought fresh apples.",
            speech(100800, "someone painted a fake"), speech(101818, "moustache", duration = 640),
            speech(103954, "missus dursley bought fresh apples"),
        ).matches
        assertEquals(2, cues.size)
        assertTrue(cues.first().endTime < 102.7)
        assertEquals(103.874, cues.last().startTime, 0.001)
        val second = replay(
            "They polished brass bells or signs.\nMr. Dursley opened both windows.",
            speech(289000, "they polished brass bells poor si"), speech(292332, "i"),
            speech(294434, "mister dursley opened both windows"),
        ).matches.last()
        assertEquals(294.354, second.startTime, 0.001)
    }

    @Test
    fun unequalReplacementAcrossSentencesKeepsTheSecondNamesOnset() {
        val cues = replay(
            "The red badge belongs to Albus Dumbledore. Albus Dumbledore visited our sunny island today.",
            speech(992500, "the red badge belongs to albus dumbldo"),
            speech(996406, "alberst dumble door visitid our sunny island today"),
        ).matches
        assertEquals(2, cues.size)
        assertTrue(cues.first().endTime < 994.6)
        assertTrue(cues.last().text.startsWith("Albus Dumbledore"))
        assertEquals(996.326, cues.last().startTime, 0.001)
    }

    @Test
    fun singleRecognitionErrorCannotTimeAnUnspokenTag() {
        val cues = replay(
            "Can we sail tomorrow? Harry whispered. Why wait another week?",
            speech(1000, "can we sail tomorrow"), speech(3000, "wy wait another week", step = 140, duration = 100),
        ).matches
        assertEquals(listOf("Can we sail tomorrow?", "Why wait another week?"), cues.map { it.text })
        assertEquals(2.92, cues.last().startTime, 0.001)
    }

    @Test
    fun repeatedPronounStaysWithTheLongerSpokenRun() {
        val cues = replay(
            "Was the route clear? he finished breathlessly. He tried to get past a barricade. " +
                "A year earlier he tried to get past a fence.",
            speech(1000, "was the route clear"), speech(3000, "he tried to get past a barricade", step = 120, duration = 90),
        ).matches
        assertEquals(listOf("Was the route clear?", "He tried to get past a barricade."), cues.map { it.text })
        assertEquals(2.92, cues.last().startTime, 0.001)
    }

    @Test
    fun isolatedArticleAfterLongGapCannotFormACue() {
        val data = replay(
            "Orange lanterns floated away. The old railway bridge disappeared beneath rising water. Six boats came home.",
            speech(1000, "orange lanterns floated away"), speech(17000, "the", duration = 140),
            speech(21000, "six boats came home"),
        )
        assertEquals(listOf("Orange lanterns floated away.", "Six boats came home."), data.matches.map { it.text })
        assertEquals(1, data.unmatched)
    }

    @Test
    fun localRescueSkipsNarrationAndRecoversSplitDialogue() {
        val cues = replay(
            "The courier left yesterday. A quiet woman was saying something in the far corner. Look at the address! Open the blue envelope.",
            speech(1000, "the courier left yesterday"), speech(3000, "her purden"),
            speech(5014, "ooka dres", step = 620, duration = 210), speech(8000, "open the blue envelope"),
        ).matches
        assertEquals(listOf("The courier left yesterday.", "Look at the address!", "Open the blue envelope."), cues.map { it.text })
        assertEquals(4.934, cues[1].startTime, 0.001)
        assertTrue(cues[1].endTime < 6.1)
    }

    @Test
    fun localNamePairBeatsEarlierLookalikeAcrossAnOmission() {
        val cues = replay(
            "Only three entries remain. Dean Thomas carried a stack of faded red folders across the room to another table. " +
                "Turpin, Lisa, please enter the hall.",
            speech(1000, "only three entries remain"), speech(3514, "tarpe", duration = 440),
            speech(4792, "lesa please enter the hall"),
        ).matches
        assertEquals(listOf("Only three entries remain.", "Turpin, Lisa, please enter the hall."), cues.map { it.text })
        assertEquals(3.434, cues.last().startTime, 0.001)
    }

    @Test
    fun rescuesJoinedAndSplitWordsOnlyWithinContinuousSpeech() {
        val text = "Four lamps turned green. Said Professor McGonagall. Moon light! Sunflower! Someone closed the shutters."
        val cues = replay(
            text, speech(1000, "four lamps turned green"), speech(3000, "moonlight", duration = 400),
            speech(5000, "sun flower"), speech(7000, "someone closed the shutters"),
        ).matches
        assertEquals(listOf("Four lamps turned green.", "Moon light!", "Sunflower!", "Someone closed the shutters."), cues.map { it.text })
        assertEquals(2.92, cues[1].startTime, 0.001)
        assertEquals(4.92, cues[2].startTime, 0.001)
        assertEquals(5.55, cues[2].endTime, 0.001)
    }

    @Test
    fun overlapResolutionEnforcesDurationAndSpeedWithoutMovingNextDialogue() {
        val cues = replay(
            "Here come the runners. Wait! Go! The final race begins. Extraordinary circumstances! A bell rings out.",
            speech(1000, "here come the runners"), speech(3000, "wait go", step = 100, duration = 80),
            speech(3200, "the final race begins"), speech(6000, "extraordinary circumstances", step = 170, duration = 200),
            speech(6350, "a bell rings out"),
        ).matches
        assertTrue(cues.any { it.text == "The final race begins." && kotlin.math.abs(it.startTime - 3.12) < 0.001 })
        assertEquals("A bell rings out.", cues.last().text)
        assertTrue(cues.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
        for (cue in cues) {
            val seconds = cue.endTime - cue.startTime
            assertTrue(cue.text, seconds >= 0.28)
            assertTrue(cue.text, cue.text.length / seconds <= 50.0)
        }
    }

    @Test
    fun unmatchedCountsOnlyNonemptyInteriorSegmentsEvenForShortBooks() {
        val credits = speech(0, "audible studios presents")
        val noise = speech(10000, "zzz")
        val silence = speech(11000, "...")
        val closing = speech(800000, "production cast credits")
        val data = replay(
            "Several trains arrived early. Red flags marked exits.",
            closing, speech(2000, "several trains arrived early"), silence, noise,
            speech(20000, "red flags marked exits"), credits,
        )
        assertEquals(2, data.matches.size)
        assertEquals(1, data.unmatched)
        val short = replay("Red blue. Lime gold.", credits, speech(2000, "red blue"), noise, speech(20000, "lime gold"), closing)
        assertEquals(2, short.matches.size)
        assertEquals(1, short.unmatched)
    }

    @Test
    fun joinedWordsRespectExactPauseThresholds() {
        val book = "The clocks stopped ticking. Northbound! Every train departed late."
        fun hasJoinedWord(vararg words: EnglishTranscribedSegment) = replay(
            book, speech(0, "the clocks stopped ticking"), *words, speech(5000, "every train departed late"),
        ).matches.any { it.text == "Northbound!" }

        assertTrue(hasJoinedWord(speech(2000, "north bound", step = 749, duration = 200)))
        assertTrue(!hasJoinedWord(speech(2000, "north bound", step = 750, duration = 200)))
        val north = speech(2000, "north", duration = 200)
        assertTrue(hasJoinedWord(north, speech(2599, "bound")))
        assertTrue(!hasJoinedWord(north, speech(2600, "bound")))
    }

    @Test
    fun twoMisspellingsKeepTheirOwnTimesAcrossAPause() {
        val cues = replay(
            "We ordered fresh peaches. Plums arrived the next morning.",
            speech(1000, "we ordered fresh"), speech(2000, "peachs", duration = 400),
            speech(3900, "plumsz arrived the next morning"),
        ).matches
        assertEquals(2, cues.size)
        assertEquals(2.52, cues.first().endTime, 0.001)
        assertEquals(3.82, cues.last().startTime, 0.001)
    }

    @Test
    fun shortSpokenCueCanUsePaddingWithoutDelayingNextWord() {
        val cues = replay(
            "The gate swung open. Go! Follow the green arrows.",
            speech(1000, "the gate swung open"), speech(3000, "go"), speech(3250, "follow the green arrows"),
        ).matches
        assertEquals(3, cues.size)
        assertEquals("Go!", cues[1].text)
        assertTrue(cues[1].endTime - cues[1].startTime >= 0.28)
        assertTrue(cues[1].endTime <= cues[2].startTime && cues[2].startTime <= 3.25)
    }

    @Test
    fun rapidInterruptionPreservesLongerLineAndSplitsOnlyWhenBothFit() {
        val line = "Bright copper lanterns guided every sailor safely into the harbour."
        val words = speech(1000, line, step = 120, duration = 300)
        val earliestCut = 920L + line.length * 20L
        fun interrupt(at: Long) = replay("$line Stop!", words, speech(at, "stop", duration = 460)).matches

        val both = interrupt(earliestCut - 60)
        assertEquals(listOf(line, "Stop!"), both.map { it.text })
        assertEquals(both.first().endTime, both.last().startTime, 0.0001)
        assertTrue(both.first().endTime - both.first().startTime >= line.length / 50.0)
        assertTrue(both.last().endTime - both.last().startTime >= 0.28)
        assertEquals(line, interrupt(earliestCut - 230).single().text)
    }

    @Test
    fun smallNumbersMatchSpokenFormsWithoutChangingEpubSpellingOrOffsets() {
        val names = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen " +
            "fifteen sixteen seventeen eighteen nineteen twenty"
        for ((number, name) in names.split(' ').withIndex()) {
            val cue = replay("$number wand", speech(1000, "$name wand")).matches.single()
            assertEquals("$number wand", cue.text)
            assertEquals(number.toString().length + 4, cue.length)
        }
        val cues = replay("1 wand. Two more.", speech(1000, "one wand"), speech(3000, "two more")).matches
        assertEquals(5, cues.last().start)
        assertTrue(replay("01 wand", speech(1000, "one wand")).matches.isEmpty())
    }

    @Test
    fun continuousShortSubstitutionsCanSpanSegmentsAndContainReportingVerbs() {
        val cues = replay(
            "We opened the door. Dumbledore sighed. Morning traffic jam! Our new celebrity. Everyone looked around slowly.",
            speech(1000, "we opened the door"), speech(3000, "dumble door"), speech(3650, "sight"),
            speech(5000, "ran jane", step = 390), speech(7000, "anuse librity", step = 400),
            speech(9000, "everyone looked around slowly"),
        ).matches
        assertEquals(
            listOf(
                "We opened the door.", "Dumbledore sighed.", "Morning traffic jam!",
                "Our new celebrity.", "Everyone looked around slowly.",
            ),
            cues.map { it.text },
        )
        assertEquals(2.92, cues[1].startTime, 0.001)
        assertEquals(3.95, cues[1].endTime, 0.001)
    }

    @Test
    fun voicedReplySurvivesWithoutItsUnspokenTag() {
        val cues = replay(
            "Please close the gate. “Sorry,” said Harry. The train moved away.",
            speech(1000, "please close the gate"), speech(3000, "sorry"), speech(5000, "the train moved away"),
        ).matches
        assertEquals(listOf("Please close the gate.", "“Sorry,”", "The train moved away."), cues.map { it.text })
    }

    @Test
    fun fullySubstitutedTagNeedsFourHundredMillisecondsOfActualSpeech() {
        fun lines(duration: Long) = replay(
            "The rain stopped falling. Ronan sighed. The children went outside.",
            speech(0, "the rain stopped falling"), speech(3000, "ronen sight", step = 200, duration = duration),
            speech(5000, "the children went outside"),
        ).matches.map { it.text }
        assertTrue("Ronan sighed." !in lines(199))
        assertTrue("Ronan sighed." in lines(200))
    }

    @Test
    fun largeBookSkipWithTocDecoyRecoversRightChapterOpening() {
        val tocEntries = (1..24).joinToString("") { n -> "<p>Chapter $n. The Wonderful Adventure Number $n in Oz.</p>" }
        val book = EpubBook(
            title = "The Wonderful Wizard of Oz",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    "front",
                    "front.xhtml",
                    "application/xhtml+xml",
                    "<html><body>" +
                        "<h1>The Wonderful Wizard of Oz by L. Frank Baum</h1>" +
                        "<p>This book is dedicated to my good friend and comrade my wife.</p>" +
                        "<p>Contents</p>" +
                        "<p>Introduction</p>" +
                        tocEntries +
                        "</body></html>",
                ),
                EpubChapter(
                    "intro",
                    "intro.xhtml",
                    "application/xhtml+xml",
                    "<html><body>" +
                        "<h2>Introduction</h2>" +
                        "<p>Folklore, legends, myths and fairy tales have followed childhood through the ages, " +
                        "for every healthy youngster has a wholesome and instinctive love for stories.</p>" +
                        "</body></html>",
                ),
            ),
        )
        val segments = listOf(
            speech(1_000, "the wonderful wizard of oz by l frank baum"),
            speech(6_000, "introduction"),
            speech(7_500, "foclor legend smiths and fairy tales have followed childhood through the ages"),
            speech(13_000, "for every healthy youngster has a wholesome and instinctive love for stories"),
        )
        val cues = EnglishTranscriptTokenAligner(book).align(segments, finalPass = true).matches
        val introCues = cues.filter { it.chapterIndex == 1 }
        assertTrue(
            "Opening of chapter 1 should include Introduction and start at Folklore: ${introCues.map { it.text }}",
            introCues.any { it.text == "Introduction" } &&
                introCues.any { it.text.startsWith("Folklore, legends, myths and fairy tales") },
        )
        assertTrue(
            "TOC decoy Introduction in front matter must not receive a cue: ${cues.map { "${it.chapterIndex}:${it.text}" }}",
            cues.none { it.chapterIndex == 0 && it.text.contains("Introduction") },
        )
        assertTrue(cues.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test
    fun largeAudioInterludeRecoversRightEdgeWithoutConsumingAnnouncement() {
        val fillerAnnouncement = (1..90).joinToString(" ") { n -> "librivox recording announcement token$n" }
        val book = EpubBook(
            title = "Interlude Fixture",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    "ch0",
                    "ch0.xhtml",
                    "application/xhtml+xml",
                    "<html><body>" +
                        "<p>Dorothy lived in the midst of the great Kansas prairies with Uncle Henry.</p>" +
                        "<p>Folklore, legends, myths and fairy tales have followed childhood through the ages forever.</p>" +
                        "</body></html>",
                ),
            ),
        )
        val segments = listOf(
            speech(1_000, "dorothy lived in the midst of the great kansas prairies with uncle henry"),
            speech(6_000, fillerAnnouncement, step = 120, duration = 90),
            speech(55_000, "foclor legend smiths and fairy tales have followed childhood through the ages forever"),
        )
        val cues = EnglishTranscriptTokenAligner(book).align(segments, finalPass = true).matches
        assertTrue(
            "Right-edge opening should recover after long audio interlude: ${cues.map { it.text }}",
            cues.any { it.text.startsWith("Folklore, legends, myths and fairy tales") },
        )
        val second = cues.first { it.text.startsWith("Folklore") }
        assertTrue("Second cue must start near 55s, strictly after interlude: ${second.startTime}", second.startTime >= 54.5)
        assertTrue(cues.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test
    fun largeSkipWithSpokenEdgesOnBothSidesRecoversBothWithoutOverlap() {
        val skippedMiddle = (1..120).joinToString(" ") { n -> "omittedword$n" }
        val book = EpubBook(
            title = "Both Sides Fixture",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    "ch0",
                    "ch0.xhtml",
                    "application/xhtml+xml",
                    "<html><body>" +
                        "<p>Silver lanterns glowed beside the quiet harbor pier. Farewell summer breezes.</p>" +
                        "<p>$skippedMiddle</p>" +
                        "<p>Golden autumn leaves drifted across the stone bridge beneath pale clouds.</p>" +
                        "</body></html>",
                ),
            ),
        )
        // Perturb both edge trios so neither edge can form a global 3-gram anchor on its own.
        val segments = listOf(
            speech(1_000, "silver lanterns glowed beside the quiet harbor pier"),
            speech(3_500, "farwell sumer breses"),
            speech(9_000, "goldn autum leavs drifted across the stone bridge beneath pale clouds"),
        )
        val cues = EnglishTranscriptTokenAligner(book).align(segments, finalPass = true).matches
        assertTrue("Left trailing sentence should be recovered: ${cues.map { it.text }}", cues.any { it.text.contains("Farewell summer breezes") })
        assertTrue("Right opening sentence should be recovered: ${cues.map { it.text }}", cues.any { it.text.startsWith("Golden autumn leaves drifted") })
        assertTrue(cues.none { it.text.contains("omittedword") })
        assertTrue(cues.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test
    fun largeSkipRightEdgePreservesSharedJoinedSpeechWordAndPrecedingTitle() {
        val skippedMiddle = (1..120).joinToString(" ") { n -> "frontmatter$n" }
        val book = EpubBook(
            title = "Joined Edge Word Fixture",
            language = "en",
            chapters = listOf(
                EpubChapter(
                    "ch0",
                    "ch0.xhtml",
                    "application/xhtml+xml",
                    "<html><body><p>Opening banner text for the edition.</p><p>$skippedMiddle</p></body></html>",
                ),
                EpubChapter(
                    "ch1",
                    "ch1.xhtml",
                    "application/xhtml+xml",
                    "<html><body>" +
                        "<h2>Introduction</h2>" +
                        "<p>Ice cream melted rapidly under the bright summer afternoon sun.</p>" +
                        "</body></html>",
                ),
            ),
        )
        val segments = listOf(
            speech(1_000, "opening banner text for the edition"),
            speech(6_000, "introduction"),
            speech(7_500, "icecream melted rapidly under the bright summer afternoon sun"),
        )
        val cues = EnglishTranscriptTokenAligner(book).align(segments, finalPass = true).matches
        val ch1Cues = cues.filter { it.chapterIndex == 1 }
        assertTrue(
            "Both Introduction and Ice cream must survive shared speech-word pruning: ${ch1Cues.map { it.text }}",
            ch1Cues.any { it.text == "Introduction" } &&
                ch1Cues.any { it.text.startsWith("Ice cream melted rapidly") },
        )
        assertTrue(cues.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }
}
