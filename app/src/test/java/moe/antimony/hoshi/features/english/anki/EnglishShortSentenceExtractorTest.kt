package moe.antimony.hoshi.features.anki

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishShortSentenceExtractorTest {
    @Test
    fun canonicalAlthoughExampleExtractsCleanIndependentMainClause() {
        val sentence =
            "Although the weather was getting worse and everyone else had already returned home, " +
                "she refused to abandon her search for the missing child."
        val target = "refused"
        val offset = sentence.indexOf(target)

        assertEquals(
            "She <b>refused</b> to abandon her search for the missing child.",
            EnglishShortSentenceExtractor.extractHtml(sentence, target, offset),
        )
    }

    @Test
    fun refusesAUniqueSubstringOfAnotherWordAfterRedirect() {
        val sentence = "Although the weather was getting worse and everyone else had already returned home, " +
            "she refused to abandon her search for the missing child."
        assertEquals("", EnglishShortSentenceExtractor.extractHtml(sentence, "arch", null))
        assertEquals("", EnglishShortSentenceExtractor.extractHtml(sentence, "miss", sentence.indexOf("missing")))
        assertEquals("She refused to abandon her <b>search</b> for the missing child.",
            EnglishShortSentenceExtractor.extractHtml(sentence, "search", null))
    }

    @Test
    fun leavesShortSentencesUnder22WordsEmpty() {
        val shortSentence =
            "Although the weather was getting worse, she refused to abandon her search for the missing child."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(shortSentence, "refused", shortSentence.indexOf("refused")),
        )
    }

    @Test
    fun extractsSemicolonAndQuoteInteriorClausesCleanly() {
        val semicolon =
            "The rain had been falling steadily over the quiet valley since early afternoon; " +
                "she refused to abandon her search for the missing child."
        assertEquals(
            "She <b>refused</b> to abandon her search for the missing child.",
            EnglishShortSentenceExtractor.extractHtml(semicolon, "refused", semicolon.indexOf("refused")),
        )

        val quoted =
            "He leaned forward across the narrow wooden table after checking the corridor twice and whispered quietly, " +
                "“She refused to abandon her search for the missing child.”"
        assertEquals(
            "She <b>refused</b> to abandon her search for the missing child.",
            EnglishShortSentenceExtractor.extractHtml(quoted, "refused", quoted.indexOf("refused")),
        )
    }

    @Test
    fun extractsTrailingNonRestrictiveAndParticipialClausesWhileKeepingPredicate() {
        val nonRestrictive =
            "Harry stared at the heavy parcel on the kitchen table, which had arrived unexpectedly " +
                "during the storm and seemed far too large for an ordinary letter."
        assertEquals(
            "Harry <b>stared</b> at the heavy parcel on the kitchen table.",
            EnglishShortSentenceExtractor.extractHtml(nonRestrictive, "stared", nonRestrictive.indexOf("stared")),
        )

        val participial =
            "She refused to abandon her search for the missing child, glancing nervously toward the " +
                "dark trees beyond the flooded wooden bridge in the freezing rain."
        assertEquals(
            "She <b>refused</b> to abandon her search for the missing child.",
            EnglishShortSentenceExtractor.extractHtml(participial, "refused", participial.indexOf("refused")),
        )
    }

    @Test
    fun extractsCombinedLeadingAndTrailingClausesFromVeryLongSentences() {
        val veryLong =
            "Although the storm was growing fiercer and every lantern along the harbor had already gone dark, " +
                "she refused to abandon her search for the missing child, glancing nervously toward the flooded road " +
                "where the last carriage had disappeared an hour earlier."
        assertEquals(
            "She <b>refused</b> to abandon her search for the missing child.",
            EnglishShortSentenceExtractor.extractHtml(veryLong, "refused", veryLong.indexOf("refused")),
        )
    }

    @Test
    fun protectsExactDuplicateOccurrenceAndRefusesAmbiguousFallbackWithoutOffset() {
        val sentence =
            "Although the watchman kept watch along the northern wall through the long storm, " +
                "the captain kept watch over the narrow harbor entrance until dawn."
        val secondWatch = sentence.lastIndexOf("watch")

        // Valid explicit offset highlights the exact chosen occurrence.
        assertEquals(
            "The captain kept <b>watch</b> over the narrow harbor entrance until dawn.",
            EnglishShortSentenceExtractor.extractHtml(sentence, "watch", secondWatch),
        )
        // Missing offset on duplicate word must fall back cleanly instead of guessing first occurrence.
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(sentence, "watch", null),
        )
        // Mismatched offset must never fall back to indexOf.
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(sentence, "watch", 3),
        )
    }

    @Test
    fun refusesSemanticTrapsAndIncompleteFragments() {
        // 1. Bare subject without predicate before non-restrictive relative clause.
        val bareSubject =
            "The old man, who lived alone in the crumbling stone cottage at the very end of the quiet country lane, " +
                "refused to speak to anyone from the village."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(bareSubject, "old", bareSubject.indexOf("old")),
        )

        // 2. Shared-subject coordinate verb phrase after ", and ".
        val sharedSubject =
            "She opened the heavy oak door at the end of the darkened cellar hallway, " +
                "and walked slowly down the creaking wooden stairs toward the garden."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(sharedSubject, "walked", sharedSubject.indexOf("walked")),
        )

        // 3. Oxford-comma list must not be severed as a clause boundary.
        val listSentence =
            "For the long winter expedition across the frozen northern mountains she carefully packed " +
                "warm blankets, dried apples, salted biscuits, roasted nuts, and bitter dark chocolate."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(listSentence, "biscuits", listSentence.indexOf("biscuits")),
        )

        // 4. Counterfactual/conditional leading "If" must not be stripped into an unqualified fact.
        val conditional =
            "If the exhausted messenger failed to cross the flooded river before midnight, " +
                "the entire garrison on the eastern hill would surrender without another shot."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(conditional, "surrender", conditional.indexOf("surrender")),
        )

        // 5. Negation + causal tail must not drop ", because ..." and flip meaning.
        val negationCausal =
            "She did not leave the dim parlor before midnight, because she was deeply afraid " +
                "of meeting the strange hooded inspector waiting near the courtyard gate."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(negationCausal, "parlor", negationCausal.indexOf("parlor")),
        )

        // 6. Nested commas inside a "that"-complement must not leak a dangling fragment.
        val nestedThat =
            "He knew that, despite the freezing rain and the howling wind along the dark ridge, " +
                "she would still return before the midnight bell rang."
        val nestedResult = EnglishShortSentenceExtractor.extractHtml(nestedThat, "return", nestedThat.indexOf("return"))
        assertTrue(
            "Must either fall back or remain grammatically complete: $nestedResult",
            nestedResult.isEmpty() || nestedResult.startsWith("She "),
        )

        // 7. Detached dialogue tag after a long quote must not lose the quote.
        val detachedTag =
            "“We have searched every single corridor and attic room in the entire castle since sunrise and found nothing at all!” " +
                "she whispered nervously into his ear."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(detachedTag, "whispered", detachedTag.indexOf("whispered")),
        )

        // 8. Real-corpus noun-phrase + relative clause keeps its main clause instead of stripping to a bare NP fragment.
        val relativeFragment =
            "In the moonlight I looked at his pale forehead, his closed eyes, his locks of hair that trembled in the wind, " +
                "and I said to myself: \"What I see here is nothing but a shell."
        assertEquals(
            "In the moonlight I looked at his pale forehead, his closed eyes, his <b>locks</b> of hair that trembled in the wind.",
            EnglishShortSentenceExtractor.extractHtml(relativeFragment, "locks", relativeFragment.indexOf("locks")),
        )

        // Bare subordinate-clause fragment ("When ..., as ...:") must not be extracted without its main clause.
        val bareSubordinateClause =
            "When the Scarecrow had bowed, as prettily as his straw stuffing would let him, " +
                "before this beautiful creature, she looked upon him sweetly, and said:"
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(bareSubordinateClause, "prettily", bareSubordinateClause.indexOf("prettily")),
        )

        // 9. Conditional "As long as ..." and "If ..., ..., and ..." must never strip condition scope.
        val asLongAsConditional =
            "As long as the guards keep their promise to watch the northern gate every night, " +
                "the children can play safely in the courtyard."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(asLongAsConditional, "play", asLongAsConditional.indexOf("play")),
        )
        val ifCoordinateConditional =
            "If the river floods tonight after the dam breaks upstream, the wooden bridge will close, " +
                "and the entire village will remain isolated until dawn."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(ifCoordinateConditional, "isolated", ifCoordinateConditional.indexOf("isolated")),
        )

        // 10. Negation-causal protection applies across dashes and causal ", as" too.
        val dashNegationCausal =
            "She did not leave the old house that night—because her little brother was still asleep upstairs and nobody could watch him."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(dashNegationCausal, "leave", dashNegationCausal.indexOf("leave")),
        )
        val commaAsNegationCausal =
            "He could not open the heavy cellar door that morning, as the iron bolt had rusted completely shut during the long damp winter."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(commaAsNegationCausal, "cellar", commaAsNegationCausal.indexOf("cellar")),
        )

        // 11. Noun homographs ("light") inside determiner NPs and bare "Before + NP" clauses must not pass predicate check.
        val nounHomographLight =
            "The bright red light above the door, which had been flashing for nearly twenty minutes without stopping, " +
                "suddenly went out and left us in darkness."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(nounHomographLight, "light", nounHomographLight.indexOf("light")),
        )
        val bareBeforeSubordinate =
            "Before the old king died in the bitterly cold northern winter, the distant valley remained quiet and peaceful for many long years."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(bareBeforeSubordinate, "winter", bareBeforeSubordinate.indexOf("winter")),
        )

        // 12. Interrupted comma-tag dialogue ("The letter...," she whispered..., "was hidden...") must not extract subjectless second half.
        val interruptedCommaDialogue =
            "“The letter from your older brother,” she whispered quietly to the frightened children, " +
                "“was hidden in the old wooden chest under the stairs.”"
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(interruptedCommaDialogue, "hidden", interruptedCommaDialogue.indexOf("hidden")),
        )

        // 13. ASCII single-quoted sentence must keep balanced delimiters (no dangling leading apostrophe).
        val asciiSingleQuoted =
            "'She refused to abandon her search for the missing child, glancing nervously toward the dark trees beyond the flooded wooden bridge in the freezing rain.'"
        val asciiSingleResult = EnglishShortSentenceExtractor.extractHtml(asciiSingleQuoted, "refused", asciiSingleQuoted.indexOf("refused"))
        assertEquals(
            "She <b>refused</b> to abandon her search for the missing child.",
            asciiSingleResult,
        )

        // 14. Unicode accented words count as a single word (21 words total -> below 22-word threshold).
        val accented21Words =
            "Although the naïve young guard had already locked every door for the night, " +
                "she walked home alone through the silent streets."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(accented21Words, "walked", accented21Words.indexOf("walked")),
        )

        // 15. Time colons (10:30) and numeric ranges (1914–1918) must not be treated as clause splits.
        val timeColon =
            "She finally reached the quiet railway station at 10:30 after walking nearly twenty miles in the pouring rain without stopping for food."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(timeColon, "reached", timeColon.indexOf("reached")),
        )
        val numericRange =
            "The grandfather kept all of his handwritten letters from 1914–1918 inside a battered tin box buried beneath the floorboards of the attic."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(numericRange, "letters", numericRange.indexOf("letters")),
        )

        // 16. Very long pasted multi-clause paragraph stays bounded and produces valid highlighted output.
        val giantParagraph = (1..80).joinToString("; ") { idx ->
            if (idx == 40) "the tired watchman quietly inspected the rusted lantern beside the wooden gate"
            else "clause number $idx continued down the hall"
        }
        val giantResult = EnglishShortSentenceExtractor.extractHtml(
            giantParagraph,
            "inspected",
            giantParagraph.indexOf("inspected"),
        )
        assertEquals(
            "The tired watchman quietly <b>inspected</b> the rusted lantern beside the wooden gate.",
            giantResult,
        )

        // 17. Trailing conditional ("—only if ..."), modified negation-causal ("—precisely because ..."),
        // plural noun homographs ("leaves"), interrupted quote opening half, and mid-quote plural possessives ("boys’").
        val trailingConditionalDash =
            "You may open the gate and let the travelers inside—only if the captain gives you a written order bearing his personal seal."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(trailingConditionalDash, "open", trailingConditionalDash.indexOf("open")),
        )
        val modifiedNegationCausal =
            "She did not leave the old house that night—precisely because her little brother was still asleep upstairs and nobody could watch him."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(modifiedNegationCausal, "leave", modifiedNegationCausal.indexOf("leave")),
        )
        val pluralNounHomograph =
            "The bright autumn leaves on the ground, which had been scattered across the garden by the storm, suddenly rose into the air again."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(pluralNounHomograph, "leaves", pluralNounHomograph.indexOf("leaves")),
        )
        val interruptedOpeningHalf =
            "“I knew that the only way out,” she whispered quietly to the frightened children, " +
                "“was through the tunnel beneath the old church.”"
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(interruptedOpeningHalf, "knew", interruptedOpeningHalf.indexOf("knew")),
        )
        val midQuotePluralPossessive =
            "‘We finally found the missing boys’ uniforms in an old wooden chest under the stairs at the abandoned school across the river.’"
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(midQuotePluralPossessive, "found", midQuotePluralPossessive.indexOf("found")),
        )

        val colonNounList =
            "He liked to complain about things: people at work, Harry, the council, Harry, the bank, and Harry were just a few of his favorite subjects."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(colonNounList, "Harry", colonNounList.indexOf("Harry")),
        )

        val relativeAfterColon =
            "But she did not dial; she felt too listless and ill to want anything: a burden which closed off the future and any possibilities which it might once have contained."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(relativeAfterColon, "burden", relativeAfterColon.indexOf("burden")),
        )

        val prepositionalEdList =
            "A hundred fat, roast turkeys; mountains of roast and boiled potatoes; platters of chipolatas; " +
                "tureens of buttered peas, silver boats of thick, rich gravy and cranberry sauce – and stacks of wizard crackers every few feet along the table."
        assertEquals(
            "",
            EnglishShortSentenceExtractor.extractHtml(prepositionalEdList, "silver", prepositionalEdList.indexOf("silver")),
        )
    }

    @Test
    fun escapesHtmlCharactersAndPreservesSpecialBrandCapitalization() {
        val sentence =
            "Although the older repair shop across town had already closed for the evening, " +
                "iPhone technicians fixed the screen & battery in less than an hour."
        val result = EnglishShortSentenceExtractor.extractHtml(sentence, "fixed", sentence.indexOf("fixed"))
        assertEquals(
            "iPhone technicians <b>fixed</b> the screen &amp; battery in less than an hour.",
            result,
        )
        assertFalse(result.startsWith("IPhone"))
    }

    @Test
    fun handlebarRendererAndPreviewProduceIdenticalShortSentence() {
        val sentence =
            "Although the weather was getting worse and everyone else had already returned home, " +
                "she refused to abandon her search for the missing child."
        val offset = sentence.indexOf("refused")
        val context = AnkiMiningContext(sentence = sentence, sentenceOffset = offset)
        val payload = EnglishAnkiMiningPayload(expression = "refuse", matched = "refused")

        val rendered = EnglishAnkiHandlebarRenderer.render("{short-sentence}", payload, context)
        assertEquals("She <b>refused</b> to abandon her search for the missing child.", rendered)

        // Preview path from Reader/Dictionary passes shared withAnkiMiningContextMetadata values.
        val previewInput = mapOf("{sentence}" to "refused", "{expression}" to "refuse")
            .withAnkiMiningContextMetadata(context)
        val preview = EnglishAnkiHandlebarRenderer.previewValues(previewInput, "") { error("no dictionary read") }
        assertEquals(rendered, EnglishAnkiHandlebarRenderer.previewKey("{short-sentence}", preview))

        // Preview also works when {short-sentence} is configured as popup-selection fallback.
        val fallbackInput = mapOf("{sentence}" to "refused", PopupSelectionToken to "")
            .withAnkiMiningContextMetadata(context)
        val fallbackPreview = EnglishAnkiHandlebarRenderer.previewValues(fallbackInput, "{short-sentence}") {
            error("no dictionary read")
        }
        assertEquals(rendered, EnglishAnkiHandlebarRenderer.previewKey(PopupSelectionToken, fallbackPreview))

        // Duplicate target without sentenceOffset (e.g. Dictionary search) returns empty in BOTH mining and preview.
        val repeatedSentence =
            "Although the old door creaked loudly at midnight, she locked the door before anyone could open the door again."
        val noOffsetCtx = AnkiMiningContext(sentence = repeatedSentence, sentenceOffset = null)
        val repeatedPayload = EnglishAnkiMiningPayload(expression = "door", matched = "door")
        assertEquals("", EnglishAnkiHandlebarRenderer.render("{short-sentence}", repeatedPayload, noOffsetCtx))
        val repeatedPreviewInput = mapOf("{sentence}" to "door", "{expression}" to "door")
            .withAnkiMiningContextMetadata(noOffsetCtx)
        val repeatedPreview = EnglishAnkiHandlebarRenderer.previewValues(repeatedPreviewInput, "") {
            error("no dictionary read")
        }
        assertEquals("", EnglishAnkiHandlebarRenderer.previewKey("{short-sentence}", repeatedPreview))

        // Same repeated sentence WITH explicit first-occurrence offset matches identically in mining and preview.
        val secondOffset = repeatedSentence.indexOf("door", repeatedSentence.indexOf("door") + 1)
        val exactOffsetCtx = AnkiMiningContext(sentence = repeatedSentence, sentenceOffset = secondOffset)
        val exactRendered = EnglishAnkiHandlebarRenderer.render("{short-sentence}", repeatedPayload, exactOffsetCtx)
        val exactPreview = EnglishAnkiHandlebarRenderer.previewValues(
            mapOf("{sentence}" to "door", "{expression}" to "door").withAnkiMiningContextMetadata(exactOffsetCtx),
            "",
        ) { error("no dictionary read") }
        assertEquals(exactRendered, EnglishAnkiHandlebarRenderer.previewKey("{short-sentence}", exactPreview))

        // Lazy opt-out skips short-sentence extraction when first field does not reference {short-sentence}.
        val skippedPreview = EnglishAnkiHandlebarRenderer.previewValues(
            previewInput,
            "",
            includeShortSentence = false,
        ) { error("no dictionary read") }
        assertFalse("{short-sentence}" in skippedPreview)
    }

    @Serializable
    private data class CorpusEntry(
        val book: String,
        val wc: Int,
        val sentence: String,
    )

    private val corpusJson = Json { ignoreUnknownKeys = true }

    @Test
    fun optionalLocalFiveBookCorpusDiagnosticWhenPresent() {
        val corpusPath = System.getenv("BELLDANDY_SHORT_SENTENCE_CORPUS") ?: return
        val file = File(corpusPath)
        if (!file.isFile) return
        val entries = corpusJson.decodeFromString<List<CorpusEntry>>(file.readText())
        val wordRegex = Regex("""[A-Za-z]{5,}""")
        var probes = 0
        var extracted = 0
        var emptyFallback = 0
        var invalidHtml = 0
        val samples = ArrayList<String>()

        for (entry in entries) {
            val words = wordRegex.findAll(entry.sentence).toList()
            if (words.isEmpty()) continue
            // Sample 3 positions per long sentence: early (~20%), middle (~50%), late (~80%)
            val picks = listOf(words.size / 5, words.size / 2, (words.size * 4) / 5).distinct()
            for (idx in picks) {
                val m = words[idx]
                probes++
                val out = EnglishShortSentenceExtractor.extractHtml(entry.sentence, m.value, m.range.first)
                if (out.isEmpty()) {
                    emptyFallback++
                } else {
                    extracted++
                    if (!out.contains("<b>${m.value}</b>", ignoreCase = true)) invalidHtml++
                    if (samples.size < 40 && probes % 55 == 0) {
                        samples += "[${entry.book} ${entry.wc}w target=${m.value}]\n  ORIG : ${entry.sentence}\n  SHORT: $out"
                    }
                }
            }
        }
        println("=== 5-BOOK CORPUS SHORT-SENTENCE AUDIT ===")
        println("Long sentences (>=22w): ${entries.size}, target probes: $probes")
        println("Extracted: $extracted (${"%.1f".format(100.0 * extracted / probes)}%), Fallback to full: $emptyFallback (${"%.1f".format(100.0 * emptyFallback / probes)}%), Missing-highlight errors: $invalidHtml")
        samples.forEach(::println)
        assertEquals(0, invalidHtml)
    }
}
