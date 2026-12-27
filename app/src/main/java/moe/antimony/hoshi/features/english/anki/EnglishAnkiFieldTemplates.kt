package moe.antimony.hoshi.features.anki

object EnglishAnkiFieldTemplates {
    private val templates = mapOf(
        "Lapis" to mapOf(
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
        "Kiku" to mapOf(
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
        "Senren" to mapOf(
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
    )

    private val englishLapis = templates.getValue("Lapis")
        .minus(listOf("ExpressionFurigana", "PitchPosition", "PitchCategories"))
        .plus("ExpressionReading" to "{phonetic-transcriptions}")
        .plus("SelectionText" to "{selection-or-sense}")
        .plus("ShortSentence" to "{short-sentence}")

    private fun defaults(name: String, dictionaryLanguageId: String) =
        if (dictionaryLanguageId == "en" && (name == "Lapis" || name.startsWith("Lapis-EN"))) {
            englishLapis
        } else {
            templates[name]
        }

    fun matches(noteType: AnkiNoteType, dictionaryLanguageId: String = "ja"): Boolean =
        defaults(noteType.name, dictionaryLanguageId) != null

    fun defaultMappings(noteType: AnkiNoteType, dictionaryLanguageId: String = "ja"): Map<String, String> {
        val defaults = defaults(noteType.name, dictionaryLanguageId).orEmpty()
        return noteType.fields.mapNotNull { field ->
            defaults[field]?.let { field to it }
        }.toMap()
    }

    fun applyDefaultsIfUnmapped(
        noteType: AnkiNoteType,
        currentMappings: Map<String, String>,
        dictionaryLanguageId: String = "ja",
    ): Map<String, String> {
        if (!matches(noteType, dictionaryLanguageId)) return currentMappings
        if (dictionaryLanguageId == "en" && noteType.name.startsWith("Lapis-EN")) {
            // Compare the whole preset, including any inactive or deliberately cleared fields.
            if (currentMappings.isNotEmpty() && currentMappings !in templates.values) return currentMappings
        } else if (noteType.fields.any { field -> currentMappings[field] != null }) {
            return currentMappings
        }
        return defaultMappings(noteType, dictionaryLanguageId)
    }
}

internal fun AnkiCardFormat.refreshedEnglish(
    decks: List<AnkiDeck>,
    noteTypes: List<AnkiNoteType>,
    dictionaryLanguageId: String,
): AnkiCardFormat {
    require(dictionaryLanguageId == "en")
    val deck = deckIn(decks)
        ?: decks.firstOrNull { !it.name.equals("Default", ignoreCase = true) } ?: decks.first()
    val existing = noteTypeIn(noteTypes)
    val model = existing ?: noteTypes.first()
    return copy(
        selectedDeckId = deck.id,
        selectedDeckName = deck.name,
        selectedNoteTypeId = model.id,
        selectedNoteTypeName = model.name,
        fieldMappings = if (existing != null) fieldMappings else EnglishAnkiFieldTemplates.defaultMappings(model, dictionaryLanguageId),
    )
}

// Budget the joined UTF-16 fields and tags conservatively before dictionary uploads.
// Leave room for media names, the provider request and other transactions.
internal const val DirectNoteCharacterBudget = 400 * 1024
// The editor passes every field to its preview Activity, including hidden pages.
// Reserve additional headroom for the editor state, HTML conversion and other IPC.
internal const val LapisPreviewCharacterBudget = 96 * 1024
internal class AnkiNoteTooLargeException : IllegalArgumentException()

internal fun AnkiNoteType.hasStandardEnglishPages(mappings: Map<String, String>): Boolean {
    if (name != "Lapis-EN" || fields.firstOrNull() != "Expression") return false
    val defaults = EnglishAnkiFieldTemplates.defaultMappings(this, "en")
    // A card switch or alternate audio source does not change the dictionary pages.
    // Never drop a customized page or elide inputs used by another field.
    val required = setOf("Expression", "SelectionText", "MainDefinition", "Glossary")
    if (required.any { it !in defaults || mappings[it] != defaults[it] }) return false
    return mappings.all { (field, value) ->
        value == defaults[field] || value.isBlank() ||
            field in setOf("IsWordAndSentenceCard", "IsClickCard", "IsSentenceCard", "IsAudioCard") && '{' !in value ||
            field == "SentenceAudio" && value == "{sentence-audio}"
    }
}

internal fun fitDirectEnglishNote(
    fields: Map<String, String>,
    tags: Set<String>,
    noteType: AnkiNoteType,
    mappings: Map<String, String>,
    aggregateOmitted: Boolean = false,
    glossaryWithoutFirst: String = "",
): Map<String, String> {
    val overhead = tags.sumOf { it.length.toLong() + 1 } + noteType.fields.size
    val standardPages = noteType.hasStandardEnglishPages(mappings)
    val limit = if (standardPages) LapisPreviewCharacterBudget else DirectNoteCharacterBudget
    fun fits(values: Map<String, String>) =
        overhead + values.values.sumOf { it.length.toLong() } <= limit
    if (!aggregateOmitted && fits(fields)) return fields
    if (!standardPages) throw AnkiNoteTooLargeException()

    fun fitOrDropShortSentence(candidate: Map<String, String>): Map<String, String>? {
        if (fits(candidate)) return candidate
        if (!candidate["ShortSentence"].isNullOrBlank()) {
            val withoutShort = candidate - "ShortSentence"
            if (fits(withoutShort)) return withoutShort
        }
        return null
    }

    if (!aggregateOmitted) {
        fitOrDropShortSentence(fields)?.let { return it }
    }

    val hasPrimary = !fields["MainDefinition"].isNullOrBlank()
    val hasOthers = glossaryWithoutFirst.isNotBlank()
    val hasFocus = !fields["SelectionText"].isNullOrBlank()

    if (hasPrimary && hasOthers) {
        val deduplicated = fields + ("Glossary" to glossaryWithoutFirst)
        fitOrDropShortSentence(deduplicated)?.let { return it }
    }
    val primary = fields - "Glossary"
    if (hasPrimary) {
        fitOrDropShortSentence(primary)?.let { return it }
    }
    if (hasOthers) {
        val focusedAndOthers = (fields - "MainDefinition") + ("Glossary" to glossaryWithoutFirst)
        fitOrDropShortSentence(focusedAndOthers)?.let { return it }
    }
    val focused = primary - "MainDefinition"
    if (hasFocus) {
        fitOrDropShortSentence(focused)?.let { return it }
    }
    throw AnkiNoteTooLargeException()
}
