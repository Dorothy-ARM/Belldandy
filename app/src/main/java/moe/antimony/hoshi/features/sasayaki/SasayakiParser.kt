package moe.antimony.hoshi.features.sasayaki

import java.nio.charset.StandardCharsets

object SasayakiParser {
    private val blockSeparatorRegex = Regex("""\n(?:[ \t]*\n)+""")

    fun parseCues(data: ByteArray): List<SasayakiCue> =
        String(data, StandardCharsets.UTF_8)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .split("\n\n")
            .mapIndexedNotNull { index, block ->
                val lines = block.lines()
                if (lines.size < 3 || !lines[1].contains("-->")) return@mapIndexedNotNull null
                val times = lines[1].split("-->", limit = 2)
                if (times.size != 2) return@mapIndexedNotNull null
                SasayakiCue(
                    id = index.toString(),
                    startTime = parseTimestamp(times[0]),
                    endTime = parseTimestamp(times[1]),
                    text = lines.drop(2).joinToString("\n").trim(),
                )
            }

    private fun parseTimestamp(timestamp: String): Double {
        val parts = timestamp.trim().replace(',', '.').split(':')
        require(parts.size == 3) { "Invalid SRT timestamp: $timestamp" }
        return parts[0].toDouble() * 3600.0 + parts[1].toDouble() * 60.0 + parts[2].toDouble()
    }

    fun parseEnglishCues(data: ByteArray): List<SasayakiCue> {
        val normalized = String(data, StandardCharsets.UTF_8)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (normalized.isEmpty()) return emptyList()

        return normalized
            .split(blockSeparatorRegex)
            .mapIndexedNotNull { index, rawBlock ->
                parseBlock(index = index, block = rawBlock)
            }
    }

    private fun parseBlock(index: Int, block: String): SasayakiCue? {
        val lines = block.lines().dropWhile { it.isBlank() }
        if (lines.size < 2) return null

        val timingLineIndex = when {
            lines[0].contains("-->") -> 0
            lines.size >= 3 && lines[1].contains("-->") -> 1
            else -> return null
        }
        val textStartIndex = timingLineIndex + 1
        if (textStartIndex >= lines.size) return null

        val timingLine = lines[timingLineIndex]
        val arrowIndex = timingLine.indexOf("-->")
        if (arrowIndex < 0) return null
        val startToken = timingLine.substring(0, arrowIndex).trim()
        val endRaw = timingLine.substring(arrowIndex + 3).trim()
        // Reject extra '-->' in timing line, while allowing trailing positioning settings after whitespace.
        if (endRaw.contains("-->")) return null
        val endToken = endRaw.takeWhile { !it.isWhitespace() }

        val startTime = parseTimestampOrNull(startToken) ?: return null
        val endTime = parseTimestampOrNull(endToken) ?: return null
        if (!startTime.isFinite() || !endTime.isFinite() || startTime < 0.0 || endTime <= startTime) {
            return null
        }

        val text = lines.drop(textStartIndex).joinToString("\n").trim()
        if (text.isEmpty()) return null
        return SasayakiCue(
            id = index.toString(),
            startTime = startTime,
            endTime = endTime,
            text = text,
        )
    }

    private fun parseTimestampOrNull(timestamp: String): Double? {
        if (timestamp.isEmpty()) return null
        val parts = timestamp.replace(',', '.').split(':')
        if (parts.any { it.isEmpty() || !it[0].isDigit() }) return null
        return when (parts.size) {
            3 -> {
                val hours = parseUnsignedInt(parts[0]) ?: return null
                val minutes = parseUnsignedInt(parts[1]) ?: return null
                val seconds = parseUnsignedSeconds(parts[2]) ?: return null
                if (minutes >= 60 || seconds >= 60.0) return null
                hours * 3600.0 + minutes * 60.0 + seconds
            }
            2 -> {
                val minutes = parseUnsignedInt(parts[0]) ?: return null
                val seconds = parseUnsignedSeconds(parts[1]) ?: return null
                if (seconds >= 60.0) return null
                minutes * 60.0 + seconds
            }
            else -> null
        }
    }

    private fun parseUnsignedInt(token: String): Int? {
        if (token.isEmpty() || token.any { !it.isDigit() }) return null
        return token.toIntOrNull()
    }

    private fun parseUnsignedSeconds(token: String): Double? {
        if (token.isEmpty()) return null
        var dots = 0
        for (ch in token) {
            when {
                ch.isDigit() -> Unit
                ch == '.' -> {
                    dots += 1
                    if (dots > 1) return null
                }
                else -> return null
            }
        }
        return token.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    }
}
