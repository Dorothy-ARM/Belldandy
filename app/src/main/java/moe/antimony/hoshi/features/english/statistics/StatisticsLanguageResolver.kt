package moe.antimony.hoshi.features.english.statistics

import java.util.Locale
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.epub.BookMetadata

internal const val StatisticsOtherLanguageId = "__other__"
internal const val StatisticsUnknownLanguageId = "__unknown__"

internal enum class StatisticsLanguageSource {
    UserOverride,
    ExplicitProfile,
    BookMetadata,
    TitleInference,
    Unknown,
}

internal data class StatisticsLanguageResolution(
    val languageId: String,
    val source: StatisticsLanguageSource,
)

internal fun isKnownStatisticsLanguageId(languageId: String?): Boolean =
    languageId != null && ContentLanguageProfile.fromDictionaryLanguageId(languageId) != null

internal fun isValidStatisticsOverrideLanguageId(languageId: String): Boolean =
    isKnownStatisticsLanguageId(languageId) || languageId == StatisticsOtherLanguageId

internal fun resolveStatisticsBookLanguage(
    metadata: BookMetadata,
    profileLanguagesById: Map<String, String>,
    manualOverride: StatisticsLanguageOverrideEntry? = null,
): StatisticsLanguageResolution {
    if (manualOverride != null &&
        isValidStatisticsOverrideLanguageId(manualOverride.languageId) &&
        matchesOverride(metadata, manualOverride)
    ) {
        return StatisticsLanguageResolution(
            languageId = manualOverride.languageId,
            source = StatisticsLanguageSource.UserOverride,
        )
    }

    val explicitProfileLanguage = metadata.profileId
        ?.let { profileLanguagesById[it] }
        ?.let { normalizeStatisticsLanguageTag(it) }
    if (explicitProfileLanguage != null) {
        return StatisticsLanguageResolution(
            languageId = explicitProfileLanguage,
            source = StatisticsLanguageSource.ExplicitProfile,
        )
    }

    val normalizedMetadataLanguage = normalizeStatisticsLanguageTag(metadata.bookLanguage)
    if (normalizedMetadataLanguage != null) {
        return StatisticsLanguageResolution(
            languageId = normalizedMetadataLanguage,
            source = StatisticsLanguageSource.BookMetadata,
        )
    }

    val inferredFromTitle = inferLanguageFromTitle(metadata.title)
        ?: inferLanguageFromTitle(metadata.renamedTitle)
    if (inferredFromTitle != null) {
        return StatisticsLanguageResolution(
            languageId = inferredFromTitle,
            source = StatisticsLanguageSource.TitleInference,
        )
    }

    return StatisticsLanguageResolution(
        languageId = StatisticsUnknownLanguageId,
        source = StatisticsLanguageSource.Unknown,
    )
}

internal fun normalizeStatisticsLanguageTag(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val primary = trimmed
        .substringBefore(',')
        .substringBefore(';')
        .trim()
        .substringBefore('-')
        .substringBefore('_')
        .lowercase(Locale.ROOT)
    if (primary.isEmpty() || primary in UnspecifiedLanguageTags) return null

    return when (primary) {
        "ja", "jp", "jpn" -> ContentLanguageProfile.JapaneseLanguageId
        "en", "eng" -> ContentLanguageProfile.EnglishLanguageId
        "zh", "zho", "chi" -> ContentLanguageProfile.ChineseLanguageId
        "ko", "kor" -> ContentLanguageProfile.KoreanLanguageId
        else -> {
            if (primary.length in 2..3 && primary.all { it in 'a'..'z' }) {
                StatisticsOtherLanguageId
            } else {
                null
            }
        }
    }
}

internal fun inferLanguageFromTitle(rawTitle: String?): String? {
    val title = rawTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (looksLikeSyntheticFolderOrId(title)) return null

    var kanaCount = 0
    var hangulCount = 0
    for (ch in title) {
        when {
            isJapaneseKana(ch) -> kanaCount++
            isKoreanHangul(ch) -> hangulCount++
        }
    }
    return when {
        kanaCount > 0 && hangulCount == 0 -> ContentLanguageProfile.JapaneseLanguageId
        hangulCount > 0 && kanaCount == 0 -> ContentLanguageProfile.KoreanLanguageId
        else -> null
    }
}

private fun matchesOverride(metadata: BookMetadata, override: StatisticsLanguageOverrideEntry): Boolean {
    val titleHints = override.effectiveTitleHints()
    if (titleHints.isNotEmpty()) {
        val candidates = listOfNotNull(
            metadata.title?.trim()?.takeIf { it.isNotEmpty() },
            metadata.renamedTitle?.trim()?.takeIf { it.isNotEmpty() },
        )
        // A reused folder with no title must not blindly inherit a titled book's manual override.
        if (candidates.isEmpty()) return false
        return candidates.any { candidate -> titleHints.any { hint -> candidate == hint } }
    }
    val expectedBookId = override.bookId?.trim()?.takeIf { it.isNotEmpty() }
    if (expectedBookId != null) {
        return metadata.id == expectedBookId
    }
    return true
}

private fun isJapaneseKana(ch: Char): Boolean {
    // Hiragana (\u3040..\u309F), Katakana (\u30A0..\u30FF excluding middot '・' and prolonged mark 'ー'),
    // and Halfwidth Katakana (\uFF66..\uFF9D).
    return (ch in '\u3041'..'\u3096') ||
        (ch in '\u30A1'..'\u30FA') ||
        (ch in '\uFF66'..'\uFF9D')
}

private fun isKoreanHangul(ch: Char): Boolean =
    (ch in '\uAC00'..'\uD7A3') || (ch in '\u1100'..'\u11FF') || (ch in '\u3130'..'\u318F')

private fun looksLikeSyntheticFolderOrId(value: String): Boolean {
    if (UuidPattern.matches(value)) return true
    if (HexHashPattern.matches(value)) return true
    if (value.contains('/') || value.contains('\\')) return true
    return false
}

private val UnspecifiedLanguageTags = setOf("und", "mul", "zxx", "mis", "unknown", "none", "null")
private val UuidPattern = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
private val HexHashPattern = Regex("^[0-9a-fA-F]{12,}$")
