package moe.antimony.hoshi.features.anki

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiFieldTemplatesTest {
    @Test
    fun englishManualFetchPreservesItsBinding() {
        val decks = listOf(AnkiDeck(1, "Default"), AnkiDeck(2, "Mining"))
        val models = listOf(AnkiNoteType(3, "Lapis", listOf("Expression")), AnkiNoteType(4, "Basic", listOf("Front")))
        val format = AnkiCardFormat(
            id = "a", name = "Word", selectedDeckId = 1, selectedNoteTypeId = 4,
            fieldMappings = mapOf("Front" to "custom"), tags = "tag",
        )
        val english = format.refreshedEnglish(decks, models, "en")
        assertEquals(1L, english.selectedDeckId)
        assertEquals(format.fieldMappings, english.fieldMappings)
    }

    @Test
    fun englishLapisUsesIpaAndLeavesJapaneseFieldsEmpty() {
        val fields = listOf("Expression", "ExpressionFurigana", "ExpressionReading", "SelectionText", "PitchPosition", "PitchCategories", "ContextNote", "ShortSentence")
        for (name in listOf("Lapis", "Lapis-EN", "Lapis-EN custom")) {
            val model = AnkiNoteType(7, name, fields)
            assertEquals(
                mapOf(
                    "Expression" to "{expression}",
                    "ExpressionReading" to "{phonetic-transcriptions}",
                    "SelectionText" to "{selection-or-sense}",
                    "ShortSentence" to "{short-sentence}",
                ),
                EnglishAnkiFieldTemplates.defaultMappings(model, "en"),
            )
            // Legacy 23-field models without ShortSentence omit ShortSentence automatically.
            val legacyModel = AnkiNoteType(7, name, fields - "ShortSentence")
            assertEquals(
                mapOf(
                    "Expression" to "{expression}",
                    "ExpressionReading" to "{phonetic-transcriptions}",
                    "SelectionText" to "{selection-or-sense}",
                ),
                EnglishAnkiFieldTemplates.defaultMappings(legacyModel, "en"),
            )
            val custom = mapOf("Expression" to "manual")
            assertEquals(custom, EnglishAnkiFieldTemplates.applyDefaultsIfUnmapped(model, custom, "en"))
        }
        run {
            assertEquals("{reading}", AnkiFieldTemplates.defaultMappings(AnkiNoteType(7, "Lapis", fields))["ExpressionReading"])
        }
    }

    @Test
    fun editorPreviewBudgetIncludesHiddenPagesAndKeepsAudioAndCardSwitches() {
        val model = AnkiNoteType(7, "Lapis-EN", listOf(
            "Expression", "SelectionText", "MainDefinition", "Glossary", "IsWordAndSentenceCard", "SentenceAudio",
        ))
        val preset = EnglishAnkiFieldTemplates.defaultMappings(model, "en") +
            mapOf("IsWordAndSentenceCard" to "1", "SentenceAudio" to "{sentence-audio}")
        val focus = mapOf("Expression" to "have", "SelectionText" to "x".repeat(43000),
            "IsWordAndSentenceCard" to "1", "SentenceAudio" to "[sound:voice.mp3]")
        val full = focus + mapOf("MainDefinition" to "y".repeat(278797), "Glossary" to "z".repeat(278800))
        fun fit(fields: Map<String, String>) = fitDirectEnglishNote(fields, emptySet(), model, preset)
        assertEquals(focus, fit(full))
        assertEquals(focus, fit(full + mapOf("MainDefinition" to "x".repeat(66519), "Glossary" to "y".repeat(66522))))
        assertEquals(focus + ("MainDefinition" to "short"), fit(full + ("MainDefinition" to "short")))
        // Multi-dictionary deduplication keeps primary + other dictionaries before dropping Glossary.
        val dedupPrimary = "p".repeat(45_000)
        val dedupOthers = "o".repeat(40_000)
        val smallFocus = focus + ("SelectionText" to "s".repeat(7_000))
        val multiFull = smallFocus + mapOf("MainDefinition" to dedupPrimary, "Glossary" to dedupPrimary + dedupOthers)
        assertEquals(
            smallFocus + mapOf("MainDefinition" to dedupPrimary, "Glossary" to dedupOthers),
            fitDirectEnglishNote(multiFull, emptySet(), model, preset, glossaryWithoutFirst = dedupOthers),
        )
        // Oversized primary dictionary still keeps SelectionText + other dictionaries in Glossary.
        val hugePrimary = smallFocus + mapOf("MainDefinition" to "", "Glossary" to "")
        assertEquals(
            smallFocus + mapOf("MainDefinition" to "", "Glossary" to dedupOthers) - "MainDefinition",
            fitDirectEnglishNote(hugePrimary, emptySet(), model, preset, aggregateOmitted = true, glossaryWithoutFirst = dedupOthers),
        )
        // Even without a selected sense, other dictionaries survive in Glossary when primary is too large.
        val noFocusHugePrimary = hugePrimary - "SelectionText"
        assertEquals(
            noFocusHugePrimary - "MainDefinition" + ("Glossary" to dedupOthers),
            fitDirectEnglishNote(noFocusHugePrimary, emptySet(), model, preset, aggregateOmitted = true, glossaryWithoutFirst = dedupOthers),
        )
        assertFalse(model.hasStandardEnglishPages(preset + ("Glossary" to "my own text")))
        assertFalse(model.hasStandardEnglishPages(preset + ("SentenceAudio" to "{glossary}")))

        // Optional ShortSentence is dropped before Glossary/MainDefinition on borderline budget overflow.
        val modelWithShort = AnkiNoteType(
            7, "Lapis-EN",
            listOf("Expression", "SelectionText", "MainDefinition", "Glossary", "ShortSentence"),
        )
        val presetWithShort = EnglishAnkiFieldTemplates.defaultMappings(modelWithShort, "en")
        val overhead = modelWithShort.fields.size
        val borderlineGlossary = "g".repeat(LapisPreviewCharacterBudget - overhead - "have".length - "focus".length - "main".length)
        val borderline = mapOf(
            "Expression" to "have",
            "SelectionText" to "focus",
            "MainDefinition" to "main",
            "Glossary" to borderlineGlossary,
            "ShortSentence" to "She <b>had</b> a long day.",
        )
        assertEquals(
            borderline - "ShortSentence",
            fitDirectEnglishNote(borderline, emptySet(), modelWithShort, presetWithShort),
        )
    }

    @Test
    fun exactFirstGlossaryDictionaryRefusesNormalizedAliases() {
        val exactPayload = EnglishAnkiMiningPayload(
            expression = "run",
            singleGlossaries = linkedMapOf("LDOCE5++" to "primary", "OALD10" to "second"),
        )
        assertEquals(
            "LDOCE5++",
            EnglishAnkiHandlebarRenderer.exactFirstGlossaryDictionary(
                exactPayload,
                listOf(
                    AnkiTermDictionary("Excluded", moe.antimony.hoshi.dictionary.DictionaryCategory.Exclude),
                    AnkiTermDictionary("LDOCE5++", moe.antimony.hoshi.dictionary.DictionaryCategory.Monolingual),
                ),
            ),
        )
        assertEquals(
            null,
            EnglishAnkiHandlebarRenderer.exactFirstGlossaryDictionary(
                exactPayload,
                listOf(AnkiTermDictionary("LDOCE5++ [2026]", moe.antimony.hoshi.dictionary.DictionaryCategory.Monolingual)),
            ),
        )
    }

    @Test
    fun oversizedEnglishNotesKeepWholePagesAndNeverLoseTheLastDefinition() {
        val model = AnkiNoteType(7, "Lapis-EN", listOf("Expression", "SelectionText", "MainDefinition", "Glossary"))
        val preset = EnglishAnkiFieldTemplates.defaultMappings(model, "en")
        val full = mapOf("Expression" to "run", "SelectionText" to "move", "MainDefinition" to "first", "Glossary" to "all")
        val huge = "英".repeat(DirectNoteCharacterBudget)
        val large = full + ("Glossary" to huge)
        val larger = large + ("MainDefinition" to huge)
        fun fit(fields: Map<String, String>) = fitDirectEnglishNote(fields, setOf("hoshi"), model, preset)
        assertEquals(full, fit(full))
        assertEquals(full - "Glossary", fit(large))
        assertEquals(full - "Glossary" - "MainDefinition", fit(larger))
        assertEquals(full - "Glossary" - "SelectionText", fit(large - "SelectionText"))
        fun rejected(block: () -> Unit) {
            assertTrue(runCatching(block).exceptionOrNull() is AnkiNoteTooLargeException)
        }
        val payload = EnglishAnkiMiningPayload.fromJson("""{"expression":"run","aggregateOmitted":true}""")
        assertTrue(payload.aggregateOmitted)
        val omitted = full + ("Glossary" to "") + ("MainDefinition" to "")
        assertEquals(full - "Glossary" - "MainDefinition",
            fitDirectEnglishNote(omitted, emptySet(), model, preset, aggregateOmitted = true))
        rejected { fitDirectEnglishNote(omitted - "SelectionText", emptySet(), model, preset, aggregateOmitted = true) }
        rejected { fit(larger - "SelectionText") }
        rejected { fit(larger + ("SelectionText" to huge)) }
        rejected { fitDirectEnglishNote(large, emptySet(), model, preset + ("Glossary" to "custom")) }
        rejected { fitDirectEnglishNote(large, emptySet(), model.copy(name = "Lapis"), preset) }
        rejected { fitDirectEnglishNote(full, setOf(huge), model, preset) }
    }

    @Test
    fun definitionInputsIncludeTagsAndReachableFallbacks() {
        val settings = AnkiSettings(
            selectedGlossaryFallback = "{glossary-brief}",
            popupSelectionTextFallback = "{bilingual-definition-fallback}",
        )
        fun inputs(vararg fields: String) = fields.toList().definitionInputs(settings)
        assertEquals(AnkiDefinitionInputs(false, false, false), inputs("{expression}"))
        assertEquals(AnkiDefinitionInputs(false, false, true), inputs("{selection-or-sense}"))
        assertEquals(AnkiDefinitionInputs(true, true, true), inputs("{selected-glossary}", "tag-{selected-sense}"))
        for (field in listOf("{popup-selection-text}", "{glossary-first}", "{single-glossary-Demo-brief}",
            "{monolingual-definition}", "{selected-glossary-no-dictionary-fallback}")) {
            assertEquals(AnkiDefinitionInputs(false, true, false), inputs(field))
        }
        assertEquals(AnkiDefinitionInputs(true, false, false), inputs("{glossary-no-dictionary}"))
    }

    @Test
    fun englishSwitchReplacesOnlyTheCompleteOriginalPreset() {
        val fields = ("Expression ExpressionFurigana ExpressionReading ExpressionAudio SelectionText " +
            "MainDefinition Sentence SentenceAudio Picture Glossary PitchPosition PitchCategories Frequency FreqSort MiscInfo").split(" ")
        val lapis = AnkiNoteType(1, "Lapis", fields)
        val target = AnkiNoteType(2, "Lapis-EN", fields + listOf("ContextNote", "ShortSentence"))
        val old = AnkiFieldTemplates.defaultMappings(lapis)
        val english = EnglishAnkiFieldTemplates.defaultMappings(target, "en")
        val legacyEnglish = english - "ShortSentence"
        assertTrue(target.hasStandardEnglishPages(english))
        assertTrue(target.hasStandardEnglishPages(legacyEnglish))
        assertEquals("{short-sentence}", english["ShortSentence"])
        fun switched(current: Map<String, String>) =
            EnglishAnkiFieldTemplates.applyDefaultsIfUnmapped(target, current, "en")
        assertEquals(english, switched(old))
        // Deliberately clearing ShortSentence on Lapis-EN (removing the key via withTemplate) must NOT be re-filled,
        // even after switching away to another note type (e.g. Lapis) and back to Lapis-EN.
        val format = AnkiCardFormat(
            id = "f1",
            name = "Word",
            selectedNoteTypeId = target.id,
            selectedNoteTypeName = target.name,
            fieldMappings = english,
        )
        val clearedShortSentence = AnkiSettings(cardFormats = listOf(format))
            .withTemplate(format, "ShortSentence", "")
            .cardFormat("f1")!!
            .fieldMappings
        assertEquals(legacyEnglish, clearedShortSentence)
        val afterLapis = EnglishAnkiFieldTemplates.applyDefaultsIfUnmapped(lapis, clearedShortSentence, "en")
        assertEquals(clearedShortSentence, afterLapis)
        assertEquals(clearedShortSentence, switched(afterLapis))
        assertEquals(english, switched(emptyMap()))
        for (custom in listOf(old - "PitchPosition", old + ("Sentence" to "custom"),
            old + ("Inactive" to "custom"), mapOf("Expression" to ""), mapOf("Other" to "custom"))) {
            assertEquals(custom, switched(custom))
        }
        assertEquals(old, AnkiFieldTemplates.applyDefaultsIfUnmapped(target, old))
        assertEquals(old, EnglishAnkiFieldTemplates.applyDefaultsIfUnmapped(lapis, old, "en"))
    }

    @Test
    fun refreshResolvesEachBindingIndependentlyAndKeepsInactiveFields() {
        val decks = listOf(AnkiDeck(2, "Mining"))
        val model = AnkiNoteType(7, "Lapis-EN", listOf("ExpressionReading"))
        val format = AnkiCardFormat(id = "1", name = "Word", selectedDeckId = 88, selectedNoteTypeId = 7,
            selectedNoteTypeName = "Old", fieldMappings = mapOf("Gone" to "custom"))
        val result = format.refreshedEnglish(decks, listOf(model), "en")
        assertEquals(2L, result.selectedDeckId)
        assertEquals("Lapis-EN", result.selectedNoteTypeName)
        assertEquals(format.fieldMappings, result.fieldMappings)
        val replaced = format.copy(selectedNoteTypeId = 99).refreshedEnglish(decks, listOf(model), "en")
        assertEquals(mapOf("ExpressionReading" to "{phonetic-transcriptions}"), replaced.fieldMappings)
        assertEquals(result, result.copy(selectedNoteTypeId = 99).refreshedEnglish(decks, listOf(model), "en"))
    }

    @Test
    fun buildsAndroidLapisDefaultMappingsForExactModelName() {
        val noteType = AnkiNoteType(
            id = 10L,
            name = "Lapis",
            fields = listOf(
                "Expression",
                "ExpressionFurigana",
                "ExpressionReading",
                "ExpressionAudio",
                "SelectionText",
                "MainDefinition",
                "DefinitionPicture",
                "Sentence",
                "SentenceAudio",
                "Picture",
                "Glossary",
                "PitchPosition",
                "PitchCategories",
                "Frequency",
                "FreqSort",
                "MiscInfo",
                "IsWordAndSentenceCard",
            ),
        )

        assertTrue(AnkiFieldTemplates.matches(noteType))
        assertEquals(
            mapOf(
                "Expression" to "{expression}",
                "ExpressionFurigana" to "{furigana-plain}",
                "ExpressionReading" to "{reading}",
                "ExpressionAudio" to "{audio}",
                "SelectionText" to "{popup-selection-text}",
                "MainDefinition" to "{glossary-first}",
                "Sentence" to "{sentence}",
                "SentenceAudio" to "{sasayaki-audio}",
                "Picture" to "{book-cover}",
                "Glossary" to "{glossary}",
                "PitchPosition" to "{pitch-accent-positions}",
                "PitchCategories" to "{pitch-accent-categories}",
                "Frequency" to "{frequencies}",
                "FreqSort" to "{frequency-harmonic-rank}",
                "MiscInfo" to "{document-title}",
            ),
            AnkiFieldTemplates.defaultMappings(noteType),
        )
    }

    @Test
    fun buildsKikuDefaultsForExactModelName() {
        val noteType = AnkiNoteType(
            id = 11L,
            name = "Kiku",
            fields = listOf(
                "Expression",
                "MainDefinition",
                "Sentence",
                "SentenceAudio",
                "Picture",
                "Frequency",
                "IsWordAndSentenceCard",
            ),
        )

        assertTrue(AnkiFieldTemplates.matches(noteType))
        assertEquals(
            mapOf(
                "Expression" to "{expression}",
                "MainDefinition" to "{glossary-first}",
                "Sentence" to "{sentence}",
                "SentenceAudio" to "{sasayaki-audio}",
                "Picture" to "{book-cover}",
                "Frequency" to "{frequencies}",
            ),
            AnkiFieldTemplates.defaultMappings(noteType),
        )
    }

    @Test
    fun buildsSenrenDefaultsForExactModelName() {
        val noteType = AnkiNoteType(
            id = 12L,
            name = "Senren",
            fields = listOf(
                "word",
                "reading",
                "sentence",
                "sentenceFurigana",
                "sentenceTranslation",
                "sentenceCard",
                "audioCard",
                "notes",
                "selectionText",
                "definition",
                "wordAudio",
                "sentenceAudio",
                "picture",
                "glossary",
                "pitchAccents",
                "pitchPositions",
                "pitchCategories",
                "frequencies",
                "freqSort",
                "miscInfo",
                "dictionaryPreference",
            ),
        )

        assertTrue(AnkiFieldTemplates.matches(noteType))
        assertEquals(
            mapOf(
                "word" to "{expression}",
                "reading" to "{reading}",
                "sentence" to "<span class=\"group\">{cloze-prefix}<span class=\"highlight\">{cloze-body}</span>{cloze-suffix}</span>",
                "selectionText" to "{popup-selection-text}",
                "definition" to "{glossary-first}",
                "wordAudio" to "{audio}",
                "sentenceAudio" to "{sasayaki-audio}",
                "picture" to "{book-cover}",
                "glossary" to "{glossary}",
                "pitchPositions" to "{pitch-accent-positions}",
                "pitchCategories" to "{pitch-accent-categories}",
                "frequencies" to "{frequencies}",
                "freqSort" to "{frequency-harmonic-rank}",
                "miscInfo" to "{document-title}",
            ),
            AnkiFieldTemplates.defaultMappings(noteType),
        )
    }

    @Test
    fun doesNotOverwriteSelectedModelMappingsWhenApplyingDefaults() {
        val noteType = AnkiNoteType(
            id = 10L,
            name = "Lapis",
            fields = listOf("Expression", "MainDefinition"),
        )

        val merged = AnkiFieldTemplates.applyDefaultsIfUnmapped(
            noteType = noteType,
            currentMappings = mapOf("MainDefinition" to "{single-glossary-JMdict}"),
        )

        assertEquals(mapOf("MainDefinition" to "{single-glossary-JMdict}"), merged)
    }

    @Test
    fun appliesDefaultsWhenSelectedModelHasNoMappedFields() {
        val noteType = AnkiNoteType(
            id = 10L,
            name = "Lapis",
            fields = listOf("Expression", "MainDefinition"),
        )

        val merged = AnkiFieldTemplates.applyDefaultsIfUnmapped(
            noteType = noteType,
            currentMappings = mapOf("Front" to "{expression}"),
        )

        assertEquals(
            mapOf(
                "Expression" to "{expression}",
                "MainDefinition" to "{glossary-first}",
            ),
            merged,
        )
    }

    @Test
    fun doesNotMatchCustomLapisLikeOrUnrelatedNoteTypes() {
        assertFalse(
            AnkiFieldTemplates.matches(
                AnkiNoteType(id = 10L, name = "Custom Lapis", fields = listOf("Expression", "MainDefinition")),
            ),
        )
        assertFalse(
            AnkiFieldTemplates.matches(
                AnkiNoteType(id = 11L, name = "Basic", fields = listOf("Front", "Back")),
            ),
        )
    }
}
