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
    private val pos = Regex("""\b(?:phrasal\s+verb|phrasal-v|noun|verb|adjective|adverb|preposition|conjunction|pronoun|interjection|determiner|idiom|adj|adv|vb|vt|vi|n|v)\b""", RegexOption.IGNORE_CASE)

    private enum class Rule { Longman, Collins, Oxford, Phrasal, MerriamWebster, Lighthouse, Kenkyusha, Generic }

    private fun rule(name: String) = when {
        name.startsWith("LDOCE5++", true) -> Rule.Longman
        "柯林斯高阶" in name || name.contains("COBUILD", true) || name.contains("Collins", true) -> Rule.Collins
        name.replace(" ", "").startsWith("OALD10", true) -> Rule.Oxford
        name.startsWith("Oxford Phrasal Verbs", true) -> Rule.Phrasal
        name.contains("MWALD", true) || name.contains("Merriam-Webster", true) || "韦氏" in name -> Rule.MerriamWebster
        "ライトハウス英和" in name -> Rule.Lighthouse
        "新英和大辞典" in name -> Rule.Kenkyusha
        else -> Rule.Generic
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()
    private val JsonObject.data get() = get("data") as? JsonObject
    private val JsonObject.classes get() = data?.string("class").orEmpty()
    private val excludedClasses = setOf(
        "mw-vi", "mw-vis", "mw-vis_w", "mw-ex-sent",
        "ld-exlist", "ld-ex", "ld-excn",
        "exmplgrp", "exmplunit", "exmpl",
        "opv-example", "opv-derivatives", "opv-note",
        "oald-ex-en", "oald-ex-zh", "oald-panel",
    )

    private fun JsonObject.excluded(): Boolean {
        val tag = string("tag")
        if (tag == "style" || tag == "script" || tag == "summary") return true
        val d = data ?: return false
        val cls = classes
        if (cls.isNotEmpty() && cls.split(spaces).any { it in excludedClasses || it.startsWith("ld-panel-") }) return true
        return nonDefinition.containsMatchIn(cls) || nonDefinition.containsMatchIn(d.string("content")) ||
            d.keys.any(nonDefinition::matches) || "ColumnG" in d || "example" in d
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
        var matchedDedicatedStructure = false
        fun add(summary: String, activeRule: Rule = rule) {
            if (summary.none(Char::isLetter) || redirect.containsMatchIn(summary)) return
            if (activeRule == Rule.Generic && (pos.matches(summary.trimEnd('.')) || label.matches(summary))) return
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
        fun visit(node: JsonElement, activeRule: Rule, listItem: Boolean = false): String {
            if (path.size > 80) return ""
            if (node is JsonPrimitive) return ""
            fun child(index: Int, value: JsonElement, item: Boolean = false): String {
                path.add(index)
                val result = visit(value, activeRule, item)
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
            val tag = node.string("tag")
            val data = node.data
            if (activeRule == Rule.Generic) {
                if (listItem && tag == "li") {
                    add(text(node, skipLinks = true), activeRule)
                    return ""
                }
                if (tag == "a" || tag == "details" || tag == "table") return ""
                val list = tag == "ol" || tag == "ul"
                if (listItem || (list && path.size > 7)) return ""
                return child(-1, body, list)
            }
            val classes = node.classes
            val cls = if (classes in structuralClasses || classes.isEmpty()) classes
                else classes.split(spaces).firstOrNull { it in structuralClasses }.orEmpty()
            val isRuleStructure = when (activeRule) {
                Rule.Collins -> cls == "sensecat" || cls == "gramcat" || cls == "posp" || cls == "def"
                Rule.MerriamWebster -> cls == "mw-sense" || cls == "mw-entry" || cls == "mw-fl" || cls == "mw-def_text" || cls == "mw-dt"
                else -> false
            }
            if (isRuleStructure) matchedDedicatedStructure = true
            if (cls == "ld-pos" || cls == "posp" || cls == "mw-fl" || cls == "oald-pos") {
                currentPos = text(body).take(48).ifBlank { defaultPos }
                return ""
            }
            if (cls in definitionClasses) return text(body)
            if (data?.containsKey("details") == true) return ""
            val candidate = when (activeRule) {
                Rule.Longman -> cls == "ld-sense" || cls == "ld-subsense"
                Rule.Collins -> cls == "sensecat"
                Rule.Oxford -> cls == "oald-sense"
                Rule.Phrasal -> cls == "opv-sense" || cls == "opv-idiom-entry" || cls == "opv-phrase-entry"
                Rule.MerriamWebster -> cls == "mw-sense"
                Rule.Lighthouse -> data != null && "MG" in data
                Rule.Kenkyusha -> data != null && "meaning" in data && "pos" !in data
                Rule.Generic -> false
            }
            val resetsPosScope = cls == "ld-entry" || cls == "gramcat" || cls == "mw-entry" || cls == "oald-entry"
            val savedPos = currentPos
            if (resetsPosScope) currentPos = defaultPos
            val before = senses.size
            val definition = child(-1, body)
            if (candidate && senses.size == before) {
                when (activeRule) {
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
            if (resetsPosScope || candidate) currentPos = savedPos
            return definition
        }
        visit(root, rule)
        // Third-party Yomitan builds whose title mentions Collins/Merriam-Webster may use generic ol/li markup;
        // only fall back to Rule.Generic when the dedicated rule recognized no dictionary-specific structure.
        val genericFallback = rule == Rule.Generic ||
            ((rule == Rule.Collins || rule == Rule.MerriamWebster) && senses.isEmpty() && !matchedDedicatedStructure)
        if (rule != Rule.Generic && genericFallback) {
            currentPos = defaultPos
            visit(root, Rule.Generic)
        }
        if (genericFallback && multipleEntries && senses.isEmpty()) {
            val redirects = root is JsonArray && root.any { it is JsonArray && it.lastOrNull() is JsonArray }
            if (!redirects) add(text(root, skipLinks = true), Rule.Generic)
        }
        return senses
    }

    private val definitionClasses = setOf("ld-def", "def", "oald-eng", "opv-definition", "mw-def_text", "mw-dt")
    private val structuralClasses = definitionClasses + setOf(
        "ld-entry", "ld-pos", "ld-sense", "ld-subsense", "gramcat", "posp", "sensecat",
        "mw-entry", "mw-fl", "mw-sense", "oald-entry", "oald-pos", "oald-sense",
        "opv-sense", "opv-idiom-entry", "opv-phrase-entry",
    )
}
