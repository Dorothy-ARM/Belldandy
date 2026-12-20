package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.SasayakiMatchData
import java.util.Locale

internal fun SasayakiMatchData.englishCoverageText(characterCount: Int): String {
    val matched = matches.sumOf { it.length.toLong() }.coerceAtMost(characterCount.toLong().coerceAtLeast(0L))
    val percentage = if (characterCount > 0) (matched.toDouble() / characterCount * 100.0).coerceIn(0.0, 100.0) else 0.0
    return "$matched/$characterCount (${String.format(java.util.Locale.US, "%.1f%%", percentage)})"
}

internal fun SasayakiMatchData.subtitleCueMatchText(): String? {
    val matched = matches.size
    val total = matched + unmatched
    if (total <= 0) return null
    val percentage = matched.toDouble() / total * 100.0
    return "$matched/$total (${String.format(java.util.Locale.US, "%.1f%%", percentage)})"
}
