package moe.antimony.hoshi.features.english.sasayaki.transcription

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * SentencePiece BPE token table (`tokens.txt`) with `<0xNN>` UTF-8 byte-fallback assembly.
 *
 * LibriHeavy's 756-token vocabulary represents most English uppercase letters, digits, and
 * rare symbols as `<0xNN>` byte-fallback tokens; consecutive byte tokens are merged into a
 * single UTF-8 text piece stamped with the first byte's emission time.
 */
internal class EnglishTokenTable private constructor(
    private val tokens: Array<String>,
    private val byteValues: IntArray,
    val blankId: Int,
    val unkId: Int,
    val eosId: Int,
    val isSentencePiece: Boolean,
) {
    val size: Int get() = tokens.size

    fun tokenAt(id: Int): String = if (id in tokens.indices) tokens[id] else ""

    fun isSpecial(id: Int): Boolean = id == blankId || id == unkId || id == eosId

    fun byteValueOf(id: Int): Int = if (id in byteValues.indices) byteValues[id] else -1

    fun materialize(ids: IntArray, timesMs: LongArray): EnglishDecodedSegment {
        require(ids.size == timesMs.size) {
            "Token ID count (${ids.size}) must match timestamp count (${timesMs.size})"
        }
        if (ids.isEmpty()) return EnglishDecodedSegment.Empty

        val outTokens = ArrayList<String>(ids.size)
        val outTimes = LongArray(ids.size)
        var outCount = 0

        var pendingBytes = ByteArray(16)
        var pendingLen = 0
        var pendingTime = 0L

        fun flushBytes() {
            if (pendingLen == 0) return
            val decoded = decodeUtf8Permissive(pendingBytes, pendingLen)
            outTokens.add(decoded)
            outTimes[outCount++] = pendingTime
            pendingLen = 0
        }

        for (i in ids.indices) {
            val id = ids[i]
            if (isSentencePiece) {
                val byteVal = byteValueOf(id)
                if (byteVal >= 0) {
                    if (pendingLen == 0) pendingTime = timesMs[i]
                    if (pendingLen == pendingBytes.size) {
                        pendingBytes = pendingBytes.copyOf(pendingBytes.size * 2)
                    }
                    pendingBytes[pendingLen++] = byteVal.toByte()
                    continue
                }
            }
            flushBytes()
            val raw = tokenAt(id)
            outTokens.add(if (isSentencePiece) materializeSentencePiece(raw) else raw)
            outTimes[outCount++] = timesMs[i]
        }
        flushBytes()

        return EnglishDecodedSegment(
            tokens = outTokens,
            tokenOffsetsMs = outTimes.copyOf(outCount),
        )
    }

    companion object {
        private const val SENTENCE_PIECE_SPACE = '\u2581'
        private val byteTokenRegex = Regex("^<0x([0-9A-Fa-f]{2})>$")
        private val punctuationOnlyRegex = Regex("^[^\\p{L}\\p{N}\\p{M}]+$")

        fun parse(text: String, blankToken: String = "<blk>"): EnglishTokenTable {
            val byId = HashMap<Int, String>(1024)
            var maxId = -1
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trimEnd('\r')
                if (line.isEmpty()) continue
                val tab = line.lastIndexOf('\t')
                val sep = if (tab >= 0) tab else line.lastIndexOf(' ')
                if (sep <= 0) continue
                val id = line.substring(sep + 1).toIntOrNull() ?: continue
                if (id < 0) continue
                byId[id] = line.substring(0, sep)
                if (id > maxId) maxId = id
            }
            require(maxId >= 0) { "Token table is empty" }
            val tokens = Array(maxId + 1) { idx -> byId[idx] ?: "" }
            val byteValues = IntArray(tokens.size) { idx ->
                val match = byteTokenRegex.matchEntire(tokens[idx])
                match?.groupValues?.get(1)?.toInt(16) ?: -1
            }
            val blankId = tokens.indexOf(blankToken)
            require(blankId >= 0) { "Token table is missing blank token '$blankToken'" }
            val unkId = tokens.indexOf("<unk>")
            val eosId = tokens.indexOf("<sos/eos>").let { if (it >= 0) it else tokens.indexOf("</s>") }
            val isSentencePiece = tokens.any { it.startsWith(SENTENCE_PIECE_SPACE) }
            return EnglishTokenTable(
                tokens = tokens,
                byteValues = byteValues,
                blankId = blankId,
                unkId = unkId,
                eosId = eosId,
                isSentencePiece = isSentencePiece,
            )
        }

        private fun materializeSentencePiece(raw: String): String {
            if (!raw.startsWith(SENTENCE_PIECE_SPACE)) {
                return raw.replace(SENTENCE_PIECE_SPACE, ' ')
            }
            val body = raw.substring(1).replace(SENTENCE_PIECE_SPACE, ' ')
            if (body.isEmpty()) return " "
            if (punctuationOnlyRegex.matches(body)) return body
            return " $body"
        }

        private fun decodeUtf8Permissive(bytes: ByteArray, length: Int): String {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            return decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString()
        }
    }
}
