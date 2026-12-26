package moe.antimony.hoshi.dictionary

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class ExtractedSense(
    val sessionSenseId: String,
    val stableFingerprint: String,
    val glossaryIndex: Int,
    val displayIndex: Int,
    val nodePath: List<Int>,
    val partOfSpeech: String?,
    val summaryText: String,
)

/** Array indices are non-negative. -1 means an object's content property. An empty path selects the root. */
internal object DictionarySenseExtractor {
    private const val Version = "1"
    private val hexChars = "0123456789abcdef".toCharArray()
    private val sha256ThreadLocal = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }
    private val spaces = Regex("\\s+")
    private val nonDefinition = Regex(
        """(?:^|[\s_-])(?:examples?|example-sentence|xref|forms|attribution|synonyms|collocations|inflection|label|tags?|redirect)(?:$|[\s_-])""",
        RegexOption.IGNORE_CASE,
    )
    private val redirect = Regex("""^(?:[→⇒↪]|see(?: also)?\s|@@@LINK=)""", RegexOption.IGNORE_CASE)
    private val label = Regex("""\[[^]]+]""")
    private val pos = Regex("""\b(?:noun|verb|adjective|adverb|preposition|phrasal verb|adj|adv|n|v)\b""", RegexOption.IGNORE_CASE)

    private enum class Rule { Longman, Collins, Oxford, Phrasal, Lighthouse, Kenkyusha, Generic }

    private fun rule(name: String) = when {
        name.startsWith("LDOCE5++", true) -> Rule.Longman
        "柯林斯高阶" in name || name.contains("COBUILD", true) -> Rule.Collins
        name.replace(" ", "").startsWith("OALD10", true) -> Rule.Oxford
        name.startsWith("Oxford Phrasal Verbs", true) -> Rule.Phrasal
        "ライトハウス英和" in name -> Rule.Lighthouse
        "新英和大辞典" in name -> Rule.Kenkyusha
        else -> Rule.Generic
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()
    private val JsonObject.data get() = get("data") as? JsonObject
    private val JsonObject.classes get() = data?.string("class").orEmpty()
    private fun JsonObject.excluded(): Boolean {
        val tag = string("tag")
        return tag == "style" || tag == "script" || tag == "summary" ||
            data?.let { nonDefinition.containsMatchIn(classes) || nonDefinition.containsMatchIn(it.string("content")) ||
                it.keys.any(nonDefinition::matches) || "ColumnG" in it || "example" in it
            } == true
    }

    private fun text(node: JsonElement, skipLinks: Boolean = false): String {
        val out = StringBuilder()
        fun append(value: JsonElement?, depth: Int) {
            if (depth > 80 || out.length > 640) return
            when (value) {
                is JsonPrimitive -> if (value.isString) out.append(value.content.take(640)).append(' ')
                is JsonArray -> value.forEach { append(it, depth + 1) }
                is JsonObject -> if (!value.excluded() && !(skipLinks && value.string("tag") == "a")) {
                    append(value["content"], depth + 1)
                }
                else -> Unit
            }
        }
        append(node, 0)
        return spaces.replace(out, " ").trim()
    }

    fun extract(
        dictionary: String,
        headword: String,
        glossaryIndex: Int,
        content: String,
        multipleEntries: Boolean = false,
        firstIndex: Int = 1,
        definitionTags: String = "",
    ): List<ExtractedSense> {
        val rule = rule(dictionary)
        val raw = content.trim()
        val root = if (raw.startsWith("[") || raw.startsWith("{") || raw.startsWith('"')) {
            try {
                Json.parseToJsonElement(raw)
            } catch (_: IllegalArgumentException) {
                return emptyList()
            }
        } else JsonPrimitive(raw)
        val senses = mutableListOf<ExtractedSense>()
        val path = mutableListOf<Int>()
        val defaultPos = pos.find(definitionTags)?.value ?: if (rule == Rule.Phrasal) "phrasal verb" else null
        var currentPos = defaultPos
        fun add(summary: String) {
            if (summary.none(Char::isLetter) || redirect.containsMatchIn(summary)) return
            if (rule == Rule.Generic && (pos.matches(summary.trimEnd('.')) || label.matches(summary))) return
            val prefix = summary.take(160).dropLastWhile(Char::isHighSurrogate)
            val identity = buildString(dictionary.length + headword.length + prefix.length + 4) {
                append(Version).append('\u0000')
                append(dictionary).append('\u0000')
                append(headword).append('\u0000')
                append(prefix.lowercase())
            }
            val digest = sha256ThreadLocal.get() ?: MessageDigest.getInstance("SHA-256")
            digest.reset()
            val bytes = digest.digest(identity.toByteArray(Charsets.UTF_8))
            val hex = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                hex[i * 2] = hexChars[b ushr 4]
                hex[i * 2 + 1] = hexChars[b and 0x0F]
            }
            senses += ExtractedSense(
                "g$glossaryIndex:p" + path.joinToString("."), String(hex), glossaryIndex,
                firstIndex + senses.size, path.toList(), currentPos, prefix,
            )
        }

        // Return only the definition text to a containing sense. Examples remain in its original export subtree.
        fun visit(node: JsonElement, listItem: Boolean = false): String {
            if (path.size > 80) return ""
            if (node is JsonPrimitive) return ""
            fun child(index: Int, value: JsonElement, item: Boolean = false): String {
                path.add(index)
                val result = visit(value, item)
                path.removeAt(path.lastIndex)
                return result
            }
            if (node is JsonArray) {
                var first = ""
                node.forEachIndexed { i, value ->
                    val result = child(i, value, listItem)
                    if (first.isEmpty()) first = result
                }
                return first
            }
            if (node !is JsonObject || node.excluded()) return ""
            val body = node["content"] ?: return ""
            val cls = node.classes.substringBefore(' ')
            val tag = node.string("tag")
            val data = node.data
            if (rule == Rule.Generic) {
                if (listItem && tag == "li") {
                    add(text(node, skipLinks = true))
                    return ""
                }
                if (tag == "a" || tag == "details" || tag == "table") return ""
                val list = tag == "ol" || tag == "ul"
                if (listItem || (list && path.size > 7)) return ""
                return child(-1, body, list)
            }
            if (cls == "ld-pos" || cls == "posp") {
                currentPos = text(body).take(48).ifBlank { defaultPos }
                return ""
            }
            if (cls == "ld-entry" || cls == "gramcat") currentPos = defaultPos
            if (cls in definitionClasses) return text(body)
            if (cls == "opv-derivatives" || cls == "opv-note" || cls == "ld-exlist" || cls == "exmplgrp" ||
                cls == "oald-panel" || cls.startsWith("ld-panel-") || data?.containsKey("details") == true
            ) return ""
            val candidate = when (rule) {
                Rule.Longman -> cls == "ld-sense" || cls == "ld-subsense"
                Rule.Collins -> cls == "sensecat"
                Rule.Oxford -> cls == "oald-sense"
                Rule.Phrasal -> cls == "opv-sense" || cls == "opv-idiom-entry" || cls == "opv-phrase-entry"
                Rule.Lighthouse -> data != null && "MG" in data
                Rule.Kenkyusha -> data != null && "meaning" in data && "pos" !in data
                Rule.Generic -> false
            }
            val before = senses.size
            val definition = child(-1, body)
            if (candidate && senses.size == before) {
                when (rule) {
                    Rule.Lighthouse -> {
                        val meaning = (body as? JsonArray)?.filterIsInstance<JsonObject>()
                            ?.firstOrNull { it.data?.containsKey("meaning") == true }
                        if ((meaning?.get("content") as? JsonArray)?.any {
                            it is JsonObject && it.data?.containsKey("MN") == true
                        } == true) add(text(requireNotNull(meaning)))
                    }
                    Rule.Kenkyusha -> if ((body as? JsonArray)?.any {
                        it is JsonObject && (it.data?.containsKey("num") == true || it.data?.containsKey("num3") == true)
                    } == true) add(text(body))
                    else -> add(definition)
                }
            }
            return definition
        }
        visit(root)
        if (rule == Rule.Generic && multipleEntries && senses.isEmpty()) {
            val redirects = root is JsonArray && root.any { it is JsonArray && it.lastOrNull() is JsonArray }
            if (!redirects) add(text(root, skipLinks = true))
        }
        return senses
    }

    private val definitionClasses = setOf("ld-def", "def", "oald-eng", "opv-definition")
}
