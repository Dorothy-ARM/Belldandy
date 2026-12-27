package moe.antimony.hoshi.features.anki

import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.dictionary.DictionaryCategory

data class EnglishAnkiPopupFormat(
    val id: String,
    val icon: AnkiFormatIcon,
    val isValid: Boolean,
    val needsAudio: Boolean = false,
    val selectionFallbackNeedsAudio: Boolean = false,
    val glossaryFallbackNeedsAudio: Boolean = false,
    val definitions: AnkiDefinitionInputs? = null,
)

data class AnkiDefinitionInputs(
    val aggregate: Boolean,
    val singles: Boolean,
    val sense: Boolean,
    val directBudget: Int? = null,
    val firstDictionary: String? = null,
    val dictionaryOrder: List<String> = emptyList(),
)

internal fun Collection<String>.definitionInputs(settings: AnkiSettings): AnkiDefinitionInputs {
    // Include tags and both reachable fallbacks. First/category mappings need the
    // repository's ordered dictionaries, which can differ from popup order.
    val inputs = toMutableList()
    if (any { PopupSelectionToken in it }) inputs.add(settings.popupSelectionTextFallback)
    if (any { it.referencesSelectedGlossary() }) inputs.add(settings.selectedGlossaryFallback)
    return AnkiDefinitionInputs(
        aggregate = inputs.any { "{glossary}" in it || "{glossary-brief}" in it || "{glossary-no-dictionary}" in it },
        singles = inputs.any {
            "{glossary-first" in it || "{selected-glossary" in it || "{single-glossary-" in it ||
                "{monolingual-definition" in it || "{bilingual-definition" in it
        },
        sense = inputs.any { it.referencesSelectedSense() },
    )
}

data class EnglishAnkiPopupSettings(
    val formats: List<EnglishAnkiPopupFormat> = emptyList(),
    val isBackendAvailable: Boolean = false,
    val useAnkiConnect: Boolean = false,
    val selectionPreview: AnkiPreviewInput = AnkiPreviewInput.None,
    val glossaryPreview: AnkiPreviewInput = AnkiPreviewInput.None,
    val usesSelectedGlossary: Boolean = false,
    val usesSelectedSense: Boolean = false,
    val allowDupes: Boolean = false,
    val preventAccidentalDuplicates: Boolean = false,
    val compactGlossaries: Boolean = false,
    val disableShowNotes: Boolean = false,
    val excludedDictionaries: List<String> = emptyList(),
)

private val senseTokens = listOf("selected-sense", "selection-or-sense").flatMap { name ->
    listOf("{$name}", "{$name-brief}", "{$name-no-dictionary}")
}.toSet()

internal fun String.referencesSelectedSense(): Boolean = senseTokens.any { it in this }

private val selectedGlossaryTokens = setOf("{selected-glossary}", "{selected-glossary-brief}", "{selected-glossary-no-dictionary}")

@Serializable
data class EnglishAnkiMiningPayload(
    val expression: String,
    val reading: String = "",
    val matched: String = "",
    val furigana: String = "",
    val furiganaPlain: String = "",
    val frequenciesHtml: String = "",
    val freqHarmonicRank: String = "",
    val glossary: String = "",
    val glossaryFirst: String = "",
    val singleGlossaries: Map<String, String> = emptyMap(),
    val pitchPositions: String = "",
    val pitchCategories: String = "",
    val pitchAccentGraphs: String = "",
    val phoneticTranscriptions: String = "",
    val popupSelectionText: String = "",
    val selectedSenseHtml: String = "",
    val audio: String = "",
    val selectedDictionary: String = "",
    val dictionaryMedia: List<DictionaryMedia> = emptyList(),
    val aggregateOmitted: Boolean = false,
    val glossaryWithoutFirst: String = "",
    val deduplicatedDictionary: String = "",
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(rawJson: String): EnglishAnkiMiningPayload {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val singleGlossaries = root.string("singleGlossaries")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() }
                .orEmpty()
            val dictionaryMedia = root.string("dictionaryMedia")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { json.decodeFromString<List<DictionaryMedia>>(it) }.getOrNull() }
                .orEmpty()
            return EnglishAnkiMiningPayload(
                expression = root.string("expression"),
                reading = root.string("reading"),
                matched = root.string("matched"),
                furigana = root.string("furigana"),
                furiganaPlain = root.string("furiganaPlain"),
                frequenciesHtml = root.string("frequenciesHtml"),
                freqHarmonicRank = root.string("freqHarmonicRank"),
                glossary = root.string("glossary"),
                glossaryFirst = root.string("glossaryFirst"),
                singleGlossaries = singleGlossaries,
                pitchPositions = root.string("pitchPositions"),
                pitchCategories = root.string("pitchCategories"),
                pitchAccentGraphs = root.string("pitchAccentGraphs"),
                phoneticTranscriptions = root.string("phoneticTranscriptions"),
                popupSelectionText = root.string("popupSelectionText"),
                selectedSenseHtml = root.string("selectedSenseHtml"),
                audio = root.string("audio"),
                selectedDictionary = root.string("selectedDictionary"),
                dictionaryMedia = dictionaryMedia,
                aggregateOmitted = root.string("aggregateOmitted") == "true",
                glossaryWithoutFirst = root.string("glossaryWithoutFirst"),
                deduplicatedDictionary = root.string("deduplicatedDictionary"),
            )
        }

        private fun JsonObject.string(key: String): String =
            this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    }
}

internal const val ShortSentenceSourceKey = "shortSentenceSource"
internal const val ShortSentenceMatchedKey = "shortSentenceMatched"
internal const val ShortSentenceOffsetKey = "shortSentenceOffset"

internal fun Map<String, String>.withAnkiMiningContextMetadata(context: AnkiMiningContext): Map<String, String> =
    this.withAnkiMiningContext(context) + mapOf(
        ShortSentenceSourceKey to context.sentence,
        ShortSentenceMatchedKey to get("{sentence}").orEmpty(),
        ShortSentenceOffsetKey to (context.sentenceOffset?.toString().orEmpty()),
    )

internal object EnglishAnkiHandlebarRenderer {
    private val handlebarRegex = Regex("\\{[^}]*\\}")
    private val tagValueWhitespaceRegex = Regex("[\\p{Z}\\u0009-\\u000D\\u0085]+")
    private val glossaryHeaderRegex = Regex("""(<li data-dictionary="[^"]*">)<i>[^<]*</i> """)
    private val dictionaryLabelRegex = Regex("""<li data-dictionary="([^"]+)"><i>([^<]*)</i> """)
    private val trailingBracketTagRegex = Regex("""\s*\[[^]]+]\s*$""")
    private val svgTagRegex = Regex("""<svg\b[\s\S]*?</svg>""")
    private const val SingleGlossaryPrefix = "{single-glossary-"
    private const val BriefSuffix = "-brief"
    private const val NoDictionarySuffix = "-no-dictionary"

    fun contextValues(matched: String, context: AnkiMiningContext): Map<String, String> {
        val parts = clozeParts(matched, context)
        return mapOf(
            "{sentence}" to parts.sentence,
            "{short-sentence}" to EnglishShortSentenceExtractor.extractHtml(
                context.sentence,
                matched,
                context.sentenceOffset,
            ),
            "{document-title}" to context.documentTitle.orEmpty(),
            "{cloze-prefix}" to parts.prefix,
            "{cloze-body}" to parts.body,
            "{cloze-suffix}" to parts.suffix,
        )
    }

    // Resolve both selections from the same rich payload. Never synthesize an empty
    // media value in a duplicate key when the actual export only happens at mining.
    fun previewValues(
        values: Map<String, String>,
        fallback: String,
        selectedGlossaryFallback: String = "",
        includeShortSentence: Boolean = true,
        loadTermDictionaries: () -> List<AnkiTermDictionary>,
    ): Map<String, String> {
        val enrichedValues = if (includeShortSentence && "{short-sentence}" !in values) {
            val shortSentence = when {
                ShortSentenceSourceKey in values -> EnglishShortSentenceExtractor.extractHtml(
                    sentence = values[ShortSentenceSourceKey].orEmpty(),
                    matched = values[ShortSentenceMatchedKey].orEmpty(),
                    sentenceOffset = values[ShortSentenceOffsetKey]?.toIntOrNull(),
                )
                "{cloze-prefix}" in values && "{cloze-body}" in values && "{cloze-suffix}" in values -> {
                    val prefix = values["{cloze-prefix}"].orEmpty()
                    val body = values["{cloze-body}"].orEmpty()
                    val suffix = values["{cloze-suffix}"].orEmpty()
                    // Without explicit offset metadata, refuse ambiguous first-occurrence guesses so preview
                    // stays consistent with mining's strict duplicate-match guard.
                    if (body.isEmpty() || (!prefix.contains(body) && suffix.contains(body))) {
                        ""
                    } else {
                        EnglishShortSentenceExtractor.extractHtmlFromRange(
                            sentence = prefix + body + suffix,
                            matchStart = prefix.length,
                            matchEnd = prefix.length + body.length,
                        )
                    }
                }
                else -> null
            }
            if (shortSentence != null) values + ("{short-sentence}" to shortSentence) else values
        } else {
            values
        }
        val previewGlossary = "{selected-glossary}" in enrichedValues
        val previewSense = "{selected-sense}" in enrichedValues || PopupSelectionToken in enrichedValues
        if (!previewSense && !previewGlossary && (!enrichedValues[PopupSelectionToken].isNullOrEmpty() || !isFallback(fallback))) {
            return enrichedValues
        }
        val payload = enrichedValues["selectionDetails"]?.let { runCatching { EnglishAnkiMiningPayload.fromJson(it) }.getOrNull() }
        val dictionaries by lazy { loadTermDictionaries() }
        fun resolve(token: String): String? {
            if (!isFallback(token)) return ""
            enrichedValues[token]?.let { return it }
            if (payload == null || token.previewInput() == AnkiPreviewInput.None) return null
            val order = if (payload.singleGlossaries.isEmpty() || !token.needsDictionaryOrder()) emptyList() else dictionaries
            return directValue(token, payload, AnkiMiningContext(""), order)
        }
        return enrichedValues.toMutableMap().apply {
            if (enrichedValues[PopupSelectionToken].isNullOrEmpty() && isFallback(fallback)) {
                val value = resolve(fallback)
                if (value == null) remove(PopupSelectionToken) else put(PopupSelectionToken, value)
            }
            if (previewSense) {
                // Read the original selection, never a value resolved through the popup fallback.
                for (token in senseTokens) {
                    put(token, senseValue(token, enrichedValues[PopupSelectionToken].orEmpty(), payload?.selectedSenseHtml.orEmpty()))
                }
            }
            if (previewGlossary) {
                val html = payload?.selectedGlossary() ?: resolve(selectedGlossaryFallback)
                for (token in selectedGlossaryTokens) {
                    if (html == null) remove(token) else put(token, formatSelectedGlossary(token, html))
                }
            }
        }
    }

    private fun String.needsDictionaryOrder(): Boolean =
        startsWith("{glossary-first") || startsWith("{monolingual-definition") || startsWith("{bilingual-definition")

    private fun EnglishAnkiMiningPayload.selectedGlossary(): String? = singleGlossaryForDictionaryOrNull(selectedDictionary)

    fun hasSelectedGlossary(payload: EnglishAnkiMiningPayload): Boolean = payload.selectedGlossary() != null

    private fun senseValue(token: String, selection: String, html: String): String =
        if (token.startsWith("{selection-or-sense") && selection.isNotBlank()) selection
        else formatSelectedGlossary(token, html)

    private fun formatSelectedGlossary(token: String, html: String): String = when {
        token.endsWith("-brief}") -> stripGlossaryHeaders(html)
        token.endsWith("-no-dictionary}") -> stripDictionaryName(html)
        else -> html
    }

    fun previewKey(template: String, values: Map<String, String>): String {
        if ('{' !in template) return ""
        values[template]?.let { return normalizeAnkiDictionaryHtml(it) }
        // Never query a partial key when a field also references unavailable media.
        val matches = handlebarRegex.findAll(template)
        if (matches.none() || matches.any { it.value !in values }) return ""
        return normalizeAnkiDictionaryHtml(handlebarRegex.replace(template) { match -> values.getValue(match.value) })
    }

    fun isFallback(token: String): Boolean =
        token !in NonFallbackHandlebars && singleHandlebar.matches(token)

    fun render(
        template: String,
        payload: EnglishAnkiMiningPayload,
        context: AnkiMiningContext,
        selectedGlossaryFallback: String = "",
        termDictionaries: List<AnkiTermDictionary> = emptyList(),
        popupSelectionTextFallback: String = "",
    ): String = handlebarRegex.replace(template) { match ->
        handlebarToValue(match.value, payload, context, selectedGlossaryFallback, popupSelectionTextFallback, termDictionaries)
    }

    fun renderTags(
        template: String,
        payload: EnglishAnkiMiningPayload,
        context: AnkiMiningContext,
        selectedGlossaryFallback: String = "",
        termDictionaries: List<AnkiTermDictionary> = emptyList(),
        popupSelectionTextFallback: String = "",
    ): String = handlebarRegex.replace(template) { match ->
        handlebarToValue(match.value, payload, context, selectedGlossaryFallback, popupSelectionTextFallback, termDictionaries)
            .split(tagValueWhitespaceRegex)
            .filter { it.isNotEmpty() }
            .joinToString("_")
    }

    private fun handlebarToValue(
        handlebar: String,
        payload: EnglishAnkiMiningPayload,
        context: AnkiMiningContext,
        selectedGlossaryFallback: String,
        popupSelectionTextFallback: String,
        termDictionaries: List<AnkiTermDictionary>,
    ): String {
        // Resolve exactly one fallback token. Neither selection can delegate to the other or itself.
        fun fallback(token: String): String =
            if (isFallback(token)) directValue(token, payload, context, termDictionaries) else ""

        return when (handlebar) {
            PopupSelectionToken -> payload.popupSelectionText.ifEmpty { fallback(popupSelectionTextFallback) }
            in senseTokens -> senseValue(handlebar, payload.popupSelectionText, payload.selectedSenseHtml)
            in selectedGlossaryTokens -> formatSelectedGlossary(
                handlebar,
                payload.selectedGlossary() ?: fallback(selectedGlossaryFallback),
            )
            else -> directValue(handlebar, payload, context, termDictionaries)
        }
    }

    private fun directValue(
        handlebar: String,
        payload: EnglishAnkiMiningPayload,
        context: AnkiMiningContext,
        termDictionaries: List<AnkiTermDictionary>,
    ): String {
        if (handlebar.startsWith(SingleGlossaryPrefix) && handlebar.endsWith('}')) {
            return payload.singleGlossaryHandlebarValue(handlebar)
        }
        return when (handlebar) {
            "{expression}" -> payload.expression
            "{reading}" -> payload.reading
            "{furigana}" -> payload.furigana
            "{furigana-plain}" -> payload.furiganaPlain
            "{audio}" -> payload.audio
            "{glossary}" -> payload.glossary
            "{glossary-brief}" -> stripGlossaryHeaders(payload.glossary)
            "{glossary-no-dictionary}" -> stripDictionaryName(payload.glossary)
            "{glossary-first}" -> payload.firstGlossary(termDictionaries)
            "{glossary-first-brief}" -> stripGlossaryHeaders(payload.firstGlossary(termDictionaries))
            "{glossary-first-no-dictionary}" -> stripDictionaryName(payload.firstGlossary(termDictionaries))
            "{monolingual-definition}" -> payload.firstGlossary(
                termDictionaries,
                DictionaryCategory.Monolingual,
            )
            "{monolingual-definition-brief}" -> stripGlossaryHeaders(
                payload.firstGlossary(termDictionaries, DictionaryCategory.Monolingual),
            )
            "{monolingual-definition-no-dictionary}" -> stripDictionaryName(
                payload.firstGlossary(termDictionaries, DictionaryCategory.Monolingual),
            )
            "{bilingual-definition}" -> payload.firstGlossary(
                termDictionaries,
                DictionaryCategory.Bilingual,
            )
            "{bilingual-definition-brief}" -> stripGlossaryHeaders(
                payload.firstGlossary(termDictionaries, DictionaryCategory.Bilingual),
            )
            "{bilingual-definition-no-dictionary}" -> stripDictionaryName(
                payload.firstGlossary(termDictionaries, DictionaryCategory.Bilingual),
            )
            "{monolingual-definition-fallback}" -> payload.firstGlossaryWithFallback(
                termDictionaries,
                DictionaryCategory.Monolingual,
                DictionaryCategory.Bilingual,
            )
            "{monolingual-definition-fallback-brief}" -> stripGlossaryHeaders(
                payload.firstGlossaryWithFallback(
                    termDictionaries,
                    DictionaryCategory.Monolingual,
                    DictionaryCategory.Bilingual,
                ),
            )
            "{monolingual-definition-fallback-no-dictionary}" -> stripDictionaryName(
                payload.firstGlossaryWithFallback(
                    termDictionaries,
                    DictionaryCategory.Monolingual,
                    DictionaryCategory.Bilingual,
                ),
            )
            "{bilingual-definition-fallback}" -> payload.firstGlossaryWithFallback(
                termDictionaries,
                DictionaryCategory.Bilingual,
                DictionaryCategory.Monolingual,
            )
            "{bilingual-definition-fallback-brief}" -> stripGlossaryHeaders(
                payload.firstGlossaryWithFallback(
                    termDictionaries,
                    DictionaryCategory.Bilingual,
                    DictionaryCategory.Monolingual,
                ),
            )
            "{bilingual-definition-fallback-no-dictionary}" -> stripDictionaryName(
                payload.firstGlossaryWithFallback(
                    termDictionaries,
                    DictionaryCategory.Bilingual,
                    DictionaryCategory.Monolingual,
                ),
            )
            "{selected-glossary-fallback}" -> payload.selectedGlossaryOrFallback()
            "{selected-glossary-brief-fallback}" -> stripGlossaryHeaders(payload.selectedGlossaryOrFallback())
            "{selected-glossary-no-dictionary-fallback}" -> stripDictionaryName(payload.selectedGlossaryOrFallback())
            "{sentence}" -> clozeParts(payload.matched, context).sentence
            "{short-sentence}" -> EnglishShortSentenceExtractor.extractHtml(
                context.sentence,
                payload.matched,
                context.sentenceOffset,
            )
            "{cloze-prefix}" -> clozeParts(payload.matched, context).prefix
            "{cloze-body}" -> clozeParts(payload.matched, context).body
            "{cloze-suffix}" -> clozeParts(payload.matched, context).suffix
            "{frequencies}" -> payload.frequenciesHtml
            "{frequency-harmonic-rank}" -> payload.freqHarmonicRank
            "{pitch-accent-positions}" -> payload.pitchPositions
            "{pitch-accent-categories}" -> payload.pitchCategories
            "{pitch-accent-graphs}" -> payload.pitchAccentGraphs
            "{pitch-accent-graphs-first}" -> firstPitchAccentGraph(payload.pitchAccentGraphs)
            "{phonetic-transcriptions}" -> payload.phoneticTranscriptions
            "{document-title}" -> context.documentTitle.orEmpty()
            "{book-cover}" -> context.coverPath.orEmpty()
            "{sasayaki-audio}" -> context.sasayakiAudioPath.orEmpty()
            "{sentence-audio}" -> context.sentenceAudioPath.orEmpty()
            else -> ""
        }
    }

    private fun EnglishAnkiMiningPayload.singleGlossaryHandlebarValue(handlebar: String): String {
        val dictionary = handlebar.removePrefix(SingleGlossaryPrefix).removeSuffix("}")
        return when {
            dictionary.endsWith(BriefSuffix) -> {
                val baseDictionary = dictionary.removeSuffix(BriefSuffix)
                stripGlossaryHeaders(singleGlossaryForDictionary(baseDictionary))
            }
            dictionary.endsWith(NoDictionarySuffix) -> {
                val baseDictionary = dictionary.removeSuffix(NoDictionarySuffix)
                stripDictionaryName(singleGlossaryForDictionary(baseDictionary))
            }
            else -> singleGlossaryForDictionary(dictionary)
        }
    }

    private fun EnglishAnkiMiningPayload.selectedGlossaryOrFallback(): String =
        singleGlossaryForDictionary(selectedDictionary).ifBlank { glossaryFirst }

    fun exactFirstGlossaryDictionary(
        payload: EnglishAnkiMiningPayload,
        termDictionaries: List<AnkiTermDictionary>,
    ): String? {
        if (termDictionaries.isEmpty()) {
            return payload.singleGlossaries.keys.firstOrNull()
        }
        for (dictionary in termDictionaries) {
            if (dictionary.category == DictionaryCategory.Exclude) continue
            if (dictionary.name in payload.singleGlossaries) return dictionary.name
            val normalizedDictionary = dictionary.name.normalizedDictionaryName()
            if (payload.singleGlossaries.keys.any { it.normalizedDictionaryName() == normalizedDictionary }) {
                // Resolved via normalized alias; refuse to match by name for deduplication.
                return null
            }
        }
        return null
    }

    private fun EnglishAnkiMiningPayload.firstGlossary(
        termDictionaries: List<AnkiTermDictionary>,
        category: DictionaryCategory? = null,
    ): String {
        if (termDictionaries.isEmpty()) {
            return if (category == null) glossaryFirst else ""
        }
        return termDictionaries.firstNotNullOfOrNull { dictionary ->
            if (
                dictionary.category == DictionaryCategory.Exclude ||
                category != null && dictionary.category != category
            ) {
                null
            } else {
                singleGlossaryForDictionaryOrNull(dictionary.name)
            }
        }.orEmpty()
    }

    private fun EnglishAnkiMiningPayload.firstGlossaryWithFallback(
        termDictionaries: List<AnkiTermDictionary>,
        preferredCategory: DictionaryCategory,
        fallbackCategory: DictionaryCategory,
    ): String = firstGlossary(termDictionaries, preferredCategory).ifEmpty {
        firstGlossary(termDictionaries, fallbackCategory)
    }

    private fun EnglishAnkiMiningPayload.singleGlossaryForDictionary(dictionary: String): String {
        return singleGlossaryForDictionaryOrNull(dictionary).orEmpty()
    }

    private fun EnglishAnkiMiningPayload.singleGlossaryForDictionaryOrNull(dictionary: String): String? {
        if (dictionary.isBlank()) return null
        singleGlossaries[dictionary]?.let { return it }
        val normalizedDictionary = dictionary.normalizedDictionaryName()
        return singleGlossaries.entries.firstOrNull { (name, _) ->
            name.normalizedDictionaryName() == normalizedDictionary
        }?.value
    }

    private fun stripGlossaryHeaders(html: String): String =
        glossaryHeaderRegex.replace(html) { match -> match.groupValues[1] }

    private fun stripDictionaryName(html: String): String =
        dictionaryLabelRegex.replace(html) { match ->
            val dict = match.groupValues[1]
            val label = match.groupValues[2]
            val stripped = label.replace(", $dict)", ")")
            if (stripped == "($dict)") {
                """<li data-dictionary="$dict">"""
            } else {
                """<li data-dictionary="$dict"><i>$stripped</i> """
            }
        }

    private fun String.normalizedDictionaryName(): String =
        trim().replace(trailingBracketTagRegex, "")

    private fun clozeParts(matched: String, context: AnkiMiningContext): ClozeParts {
        if (matched.isBlank()) return ClozeParts(context.sentence, "", "")
        val offset = context.sentenceOffset
        val start = if (
            offset != null &&
            offset >= 0 &&
            offset + matched.length <= context.sentence.length &&
            context.sentence.regionMatches(offset, matched, 0, matched.length)
        ) {
            offset
        } else {
            context.sentence.indexOf(matched).takeIf { it >= 0 }
                ?: return ClozeParts(context.sentence, "", "")
        }
        return ClozeParts(
            prefix = context.sentence.substring(0, start),
            body = context.sentence.substring(start, start + matched.length),
            suffix = context.sentence.substring(start + matched.length),
        )
    }

    private fun firstPitchAccentGraph(html: String): String =
        svgTagRegex.find(html)?.value.orEmpty()

    private data class ClozeParts(
        val prefix: String,
        val body: String,
        val suffix: String,
    ) {
        val sentence: String get() = if (body.isEmpty()) prefix else "${prefix}<b>${body}</b>${suffix}"
    }

    private val NonFallbackHandlebars = selectedGlossaryTokens + senseTokens + setOf(
        PopupSelectionToken,
        "{selected-glossary-fallback}",
        "{selected-glossary-brief-fallback}",
        "{selected-glossary-no-dictionary-fallback}",
    )
}
