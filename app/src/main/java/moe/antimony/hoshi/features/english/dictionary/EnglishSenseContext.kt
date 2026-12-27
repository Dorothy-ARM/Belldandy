package moe.antimony.hoshi.features.dictionary

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeMessage.EnglishSenseContext
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeMessage.ScrollState

// The Dictionary tab reuses a single popup ID. Keep both gesture gates with the
// displayed result, even while a new lookup is pending or the tab is hidden.
internal data class EnglishRootScroll(val key: String, val atTop: Boolean, val navOpen: Boolean)

internal fun DictionarySearchRootContent.englishRootScroll(message: ScrollState): EnglishRootScroll? {
    if (dictionaryLanguageId != ContentLanguageProfile.EnglishLanguageId ||
        message.popupId != DictionarySearchRootPopupId || message.resultKey != contentKey
    ) return null
    return EnglishRootScroll(contentKey, message.atTop && !message.senseNavOpen, message.senseNavOpen)
}

// Only the root iframe may ask. Its id stays fixed across native term redirects.
internal fun LookupPopupItem?.englishSenseContextJson(request: EnglishSenseContext, processText: Boolean = false): String {
    if (this == null || id != request.popupId || id != request.rootKey || resultKey != request.resultKey ||
        state.contentLanguageProfile.dictionaryLanguageId != ContentLanguageProfile.EnglishLanguageId
    ) return "null"
    val context = state.ankiContext
    // Process Text always starts at zero. Source-strip navigation changes its mining offset.
    return EnglishSenseWindow.json(request.rootKey, context.sentence, if (processText) 0 else context.sentenceOffset)
}

internal fun DictionarySearchRootContent.englishSenseContextJson(request: EnglishSenseContext, query: String): String {
    if (request.popupId != DictionarySearchRootPopupId || senseRootKey != request.rootKey ||
        contentKey != request.resultKey || dictionaryLanguageId != ContentLanguageProfile.EnglishLanguageId
    ) return "null"
    return EnglishSenseWindow.json(request.rootKey, query, 0)
}

/** Built only on directory open. Offsets are UTF-16, even after a supplementary character. */
internal object EnglishSenseWindow {
    private const val Radius = 6
    private const val MaxChars = 256
    private val word = Regex("""[A-Za-z]+(?:['’‘ʼ][A-Za-z]+)*""")
    private val lineBreak = Regex("""\r\n|[\r\n\u2028]""")

    private fun wordPart(cp: Int): Boolean =
        Character.isLetterOrDigit(cp) ||
            Character.getType(cp) in Character.NON_SPACING_MARK.toInt()..Character.COMBINING_SPACING_MARK.toInt()

    // Test the original string at each outer edge, including across the bounded slice.
    // An ASCII match can be only part of a compound, accented word or alphanumeric token.
    private fun wholeWord(text: String, start: Int, end: Int): Boolean {
        val before = text.getOrNull(start - 1)
        val after = text.getOrNull(end)
        val hyphens = "-‐‑\u00ad_"
        val quotes = "'’‘ʼ" + '\u0060'
        if (before != null && (before in hyphens || wordPart(text.codePointBefore(start)) ||
                (before in quotes && start >= 2 && wordPart(text.codePointBefore(start - 1))))) return false
        if (after != null && (after in hyphens || wordPart(text.codePointAt(end)) ||
                (after in quotes && end + 1 < text.length && wordPart(text.codePointAt(end + 1))))) return false
        return true
    }

    fun json(rootKey: String, sentence: String, offset: Int?): String {
        if (offset == null || offset !in sentence.indices) return "null"
        val start = (offset - MaxChars).coerceAtLeast(0)
        val end = offset + minOf(sentence.length - offset, MaxChars)
        val slice = sentence.substring(start, end)
        val tokens = word.findAll(slice).filter {
            wholeWord(sentence, start + it.range.first, start + it.range.last + 1)
        }.toList()
        val hit = tokens.indexOfFirst { it.range.first == offset - start }
        if (hit < 0) return "null"

        // Never turn punctuation, a paragraph break or an omitted token into adjacency.
        fun joined(i: Int): Boolean {
            val gap = slice.substring(tokens[i].range.last + 1, tokens[i + 1].range.first)
            return gap.isNotEmpty() && gap.all { it.isWhitespace() && it != '\u2029' } &&
                lineBreak.findAll(gap).take(2).count() < 2
        }
        var left = hit
        var right = hit
        while (left > 0 && hit - left < Radius && joined(left - 1)) left--
        while (right < tokens.lastIndex && right - hit < Radius && joined(right)) right++
        if (left == right) return "null"
        return buildJsonObject {
            put("rootKey", rootKey)
            put("hit", hit - left)
            putJsonArray("words") {
                for (i in left..right) {
                    val normalized = tokens[i].value.lowercase().replace('’', '\'').replace('‘', '\'').replace('ʼ', '\'')
                    add(JsonPrimitive(normalized))
                }
            }
        }.toString()
    }
}
