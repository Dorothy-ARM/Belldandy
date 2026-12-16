package moe.antimony.hoshi.features.sasayaki

import java.util.Locale
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.epub.SasayakiMatchData
import moe.antimony.hoshi.epub.filteredReaderText
import kotlin.math.max

internal data class SasayakiCueAudioRange(
    val startTime: Double,
    val endTime: Double,
)

internal object SasayakiCueAudioRangeResolver {
    fun resolve(
        matchData: SasayakiMatchData?,
        cue: SasayakiMatch,
        sentence: String,
        delay: Double,
    ): SasayakiCueAudioRange {
        val expanded = expandCue(matchData = matchData, cue = cue, sentence = sentence)
        val start = max(0.0, expanded.startTime + delay)
        val end = max(start, expanded.endTime + delay)
        return SasayakiCueAudioRange(startTime = start, endTime = end)
    }

    private fun expandCue(
        matchData: SasayakiMatchData?,
        cue: SasayakiMatch,
        sentence: String,
    ): SasayakiCueAudioRange {
        val cues = matchData
            ?.matches
            ?.filter { it.chapterIndex == cue.chapterIndex }
            ?: return cue.audioRange()
        val index = cues.indexOfFirst { it.id == cue.id }
        if (index < 0) return cue.audioRange()

        val filteredSentence = sentence.filteredReaderText().lowercase(Locale.ROOT)
        val targetText = cues[index].text.filteredReaderText().lowercase(Locale.ROOT)
        if (filteredSentence.isEmpty() || targetText.isEmpty()) {
            return cue.audioRange()
        }

        val occurrences = buildList {
            var searchFrom = 0
            while (searchFrom <= filteredSentence.length - targetText.length) {
                val found = filteredSentence.indexOf(targetText, searchFrom)
                if (found < 0) break
                add(found)
                searchFrom = found + 1
            }
        }
        if (occurrences.isEmpty()) {
            return cue.audioRange()
        }

        var bestStart = index
        var bestEnd = index
        var bestScore = -1
        for (targetStart in occurrences) {
            var start = index
            var end = index
            var sentenceStart = targetStart
            var sentenceEnd = targetStart + targetText.length
            var matchedChars = targetText.length

            while (start > cues.indices.first) {
                val previousText = cues[start - 1].text.filteredReaderText().lowercase(Locale.ROOT)
                if (previousText.isEmpty() || sentenceStart < previousText.length) break
                val found = filteredSentence.lastIndexOf(previousText, sentenceStart - previousText.length)
                if (found < 0) break
                sentenceStart = found
                matchedChars += previousText.length
                start -= 1
            }
            while (end < cues.indices.last) {
                val nextText = cues[end + 1].text.filteredReaderText().lowercase(Locale.ROOT)
                if (nextText.isEmpty() || sentenceEnd > filteredSentence.length - nextText.length) break
                val found = filteredSentence.indexOf(nextText, sentenceEnd)
                if (found < 0) break
                sentenceEnd = found + nextText.length
                matchedChars += nextText.length
                end += 1
            }
            if (matchedChars > bestScore) {
                bestScore = matchedChars
                bestStart = start
                bestEnd = end
            }
        }
        return SasayakiCueAudioRange(startTime = cues[bestStart].startTime, endTime = cues[bestEnd].endTime)
    }

    private fun SasayakiMatch.audioRange(): SasayakiCueAudioRange =
        SasayakiCueAudioRange(startTime = startTime, endTime = endTime)
}
