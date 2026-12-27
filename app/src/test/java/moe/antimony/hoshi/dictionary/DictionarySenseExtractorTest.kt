package moe.antimony.hoshi.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionarySenseExtractorTest {
    private fun extract(content: String, name: String = "Other", multiple: Boolean = false) =
        DictionarySenseExtractor.extract(name, "run", 2, content, multiple, firstIndex = 4)

    @Test
    fun senseLocalPosDoesNotOverrideTheNextSiblingAndClassOrderDoesNotHideSenses() {
        val json = """{"data":{"class":"oald-entry"},"content":[
            {"data":{"class":"oald-pos"},"content":"noun"},
            {"data":{"class":"oald-sense"},"content":[
                {"data":{"class":"oald-pos"},"content":"verb"},
                {"data":{"class":"oald-eng"},"content":"to move rapidly"}]},
            {"data":{"class":"oald-sense"},"content":{"data":{"class":"oald-eng"},"content":"a journey"}},
            {"data":{"class":"extra oald-sense"},"content":{"data":{"class":"extra oald-eng"},"content":"a sequence"}}
        ]}"""
        val senses = extract(json, "OALD10")
        assertEquals(listOf("verb", "noun", "noun"), senses.map { it.partOfSpeech })
        assertEquals(listOf(-1, 3), senses.last().nodePath)
    }

    @Test
    fun numberedListsIgnoreExamplesAndLinksAndKeepPathsStable() {
        val content = """[{"type":"structured-content","content":{"tag":"ol","content":[
            {"tag":"li","content":"move quickly"},{"tag":"li","data":{"class":"examples"},"content":"run!"},
            {"tag":"li","content":{"tag":"a","content":"see run"}},{"tag":"li","content":"manage"}
        ]}}]"""
        val results = extract(content)
        assertEquals(listOf(4, 5), results.map { it.displayIndex })
        assertEquals(listOf("move quickly", "manage"), results.map { it.summaryText })
        assertEquals(listOf(0, -1, -1, 3), results.last().nodePath)
        assertEquals("g2:p0.-1.-1.3", results.last().sessionSenseId)
        assertEquals(results.first().stableFingerprint, extract(content.replace("move quickly", "move   quickly")).first().stableFingerprint)
    }

    @Test
    fun flatOrAmbiguousContentDoesNotInventNumbers() {
        for (item in listOf("plain", "[bad", """{"tag":"ul","data":{"class":"forms"},"content":[{"tag":"li","content":"runs"}]}""")) {
            assertTrue(extract(item).isEmpty())
        }
        assertTrue(extract("→ elsewhere", multiple = true).isEmpty())
        assertTrue(extract("noun", multiple = true).isEmpty())
        assertEquals(emptyList<Int>(), extract("a definition", multiple = true).single().nodePath)
    }

    @Test
    fun dictionarySpecificContainersOnlyYieldTheirDefinition() {
        val rules = mapOf(
            "LDOCE5++" to ("ld-sense ld-sense-n" to "ld-def"),
            "LDOCE5++ EN" to ("ld-subsense" to "ld-def"),
            "柯林斯高阶双解" to ("sensecat" to "def"),
            "OALD 10" to ("oald-sense" to "oald-eng"),
            "Oxford Phrasal Verbs" to ("opv-sense" to "opv-definition"),
        )
        for ((name, pair) in rules) {
            val (block, definition) = pair
            val content = """{"data":{"class":"$block"},"content":[{"data":{"class":"$definition"},"content":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},{"data":{"class":"examples"},"content":"ignore"}]}"""
            assertEquals("a".repeat(160), extract(content, name).single().summaryText)
        }
        val meaning = """{"data":{"meaning":""},"content":[{"data":{"MN":""},"content":"1"},"走る"]}"""
        assertEquals(1, extract("""{"data":{"MG":""},"content":[$meaning]}""", "ライトハウス英和7").size)
        assertEquals(1, extract(meaning.replace("MN", "num3"), "新英和大辞典6").size)
        assertTrue(extract(meaning.replace("MN", "num").replace("走る", ""), "新英和大辞典6").isEmpty())
    }

    @Test
    fun stableFingerprintMatchesExactSha256HexAcrossUtf8AndRepeats() {
        val content = """[{"type":"structured-content","content":{"tag":"ol","content":[
            {"tag":"li","content":"café résumé — 🏃 move quickly"}
        ]}}]"""
        val first = extract(content).single()
        val second = extract(content).single()
        assertEquals(64, first.stableFingerprint.length)
        assertTrue(first.stableFingerprint.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(first.stableFingerprint, second.stableFingerprint)
        val expectedIdentity = "1\u0000Other\u0000run\u0000${first.summaryText.lowercase()}"
        val expectedHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(expectedIdentity.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        assertEquals(expectedHash, first.stableFingerprint)
    }

    @Test
    fun extractsMonolingualCollinsAndMerriamWebsterSensesAndRestoresScopedPos() {
        val collins2024 = """{"data":{"class":"entry"},"content":[
            {"data":{"class":"gramcat"},"content":[
                {"data":{"class":"posp"},"content":"vb"},
                {"data":{"class":"sensecat"},"content":[
                    {"data":{"class":"def"},"content":"to move on foot at a rapid pace"},
                    {"data":{"class":"exmplgrp"},"content":"ignore example"}
                ]},
                {"data":{"class":"gramcat"},"content":[
                    {"data":{"class":"posp"},"content":"n"},
                    {"data":{"class":"sensecat"},"content":[{"data":{"class":"def"},"content":"a short trip"}]}
                ]},
                {"data":{"class":"sensecat"},"content":[{"data":{"class":"def"},"content":"to manage a business"}]}
            ]}
        ]}"""
        val collinsSenses = DictionarySenseExtractor.extract("Collins English Dictionary 2024", "run", 0, collins2024)
        assertEquals(3, collinsSenses.size)
        assertEquals(listOf("vb", "n", "vb"), collinsSenses.map { it.partOfSpeech })
        assertEquals("to move on foot at a rapid pace", collinsSenses[0].summaryText)

        val mwald = """{"data":{"class":"mw-entry"},"content":[
            {"data":{"class":"mw-fl"},"content":"verb"},
            {"data":{"class":"mw-sense"},"content":[
                {"data":{"class":"mw-def_text"},"content":"to move with your legs"},
                {"data":{"class":"mw-vi"},"content":"How fast can you run?"}
            ]}
        ]}"""
        val mwaldSenses = DictionarySenseExtractor.extract("韦氏高阶英汉双解 (MWALD EN-ZH)", "run", 1, mwald)
        assertEquals(1, mwaldSenses.size)
        assertEquals("verb", mwaldSenses[0].partOfSpeech)
        assertEquals("to move with your legs", mwaldSenses[0].summaryText)

        val mwUnabridged = """{"data":{"class":"mw-entry"},"content":[
            {"data":{"class":"mw-fl"},"content":"noun"},
            {"data":{"class":"mw-sense"},"content":[
                {"data":{"class":"mw-dt"},"content":": an act of running"},
                {"data":{"class":"mw-ex-sent"},"content":"went for a run"}
            ]}
        ]}"""
        val unabridgedSenses = DictionarySenseExtractor.extract("Merriam-Webster Unabridged (2024)", "run", 2, mwUnabridged)
        assertEquals(1, unabridgedSenses.size)
        assertEquals("noun", unabridgedSenses[0].partOfSpeech)
        assertEquals(": an act of running", unabridgedSenses[0].summaryText)
    }

    @Test
    fun excludesNestedExampleBlocksScopesOaldEntryPosAndFallsBackToGenericLists() {
        // Nested mw-vi / mw-ex-sent inside mw-def_text / mw-dt must never enter summaryText or fingerprint.
        val nestedMw = """{"data":{"class":"mw-entry"},"content":[
            {"data":{"class":"mw-fl"},"content":"verb"},
            {"data":{"class":"mw-sense"},"content":[
                {"data":{"class":"mw-dt"},"content":[
                    ": to move rapidly",
                    {"data":{"class":"mw-vis"},"content":[{"data":{"class":"mw-vi"},"content":"she ran home"}]},
                    {"data":{"class":"mw-ex-sent"},"content":"running fast"}
                ]}
            ]}
        ]}"""
        val cleanMw = """{"data":{"class":"mw-entry"},"content":[
            {"data":{"class":"mw-fl"},"content":"verb"},
            {"data":{"class":"mw-sense"},"content":[
                {"data":{"class":"mw-dt"},"content":": to move rapidly"}
            ]}
        ]}"""
        val nestedSense = DictionarySenseExtractor.extract("Merriam-Webster Unabridged", "run", 0, nestedMw).single()
        val cleanSense = DictionarySenseExtractor.extract("Merriam-Webster Unabridged", "run", 0, cleanMw).single()
        assertEquals(": to move rapidly", nestedSense.summaryText)
        assertEquals(cleanSense.stableFingerprint, nestedSense.stableFingerprint)

        // Nested oald-entry resets and restores partOfSpeech scope cleanly.
        val scopedOald = """{"data":{"class":"oald-root"},"content":[
            {"data":{"class":"oald-pos"},"content":"verb"},
            {"data":{"class":"oald-sense"},"content":[{"data":{"class":"oald-eng"},"content":"move quickly"}]},
            {"data":{"class":"oald-entry"},"content":[
                {"data":{"class":"oald-pos"},"content":"noun"},
                {"data":{"class":"oald-sense"},"content":[{"data":{"class":"oald-eng"},"content":"a journey"}]}
            ]},
            {"data":{"class":"oald-sense"},"content":[{"data":{"class":"oald-eng"},"content":"operate a machine"}]}
        ]}"""
        val oaldSenses = DictionarySenseExtractor.extract("OALD 10", "run", 1, scopedOald)
        assertEquals(listOf("verb", "noun", "verb"), oaldSenses.map { it.partOfSpeech })

        // Third-party Collins / Merriam-Webster dictionaries using generic ol/li markup fall back to Rule.Generic
        // and still skip bare POS labels / non-definition list items.
        val genericList = """[{"type":"structured-content","content":{"tag":"ol","content":[
            {"tag":"li","content":"noun"},
            {"tag":"li","content":"to go fast on foot"},
            {"tag":"li","content":"to manage an enterprise"}
        ]}}]"""
        for (dictName in listOf("Collins Pocket Edition", "Merriam-Webster Collegiate (ol)", "韦氏简明")) {
            val fallback = DictionarySenseExtractor.extract(dictName, "run", 2, genericList, definitionTags = "verb")
            assertEquals(listOf("to go fast on foot", "to manage an enterprise"), fallback.map { it.summaryText })
            assertEquals(listOf("verb", "verb"), fallback.map { it.partOfSpeech })
        }

        // Dedicated Collins / Merriam-Webster entries whose senses were intentionally filtered as redirects
        // must NOT trigger Rule.Generic fallback and fabricate bogus entries even when multipleEntries=true.
        val cobuildRedirect = """{"data":{"class":"gramcat"},"content":[
            {"data":{"class":"posp"},"content":"verb"},
            {"data":{"class":"sensecat"},"content":[{"data":{"class":"def"},"content":"see also run away"}]}
        ]}"""
        assertTrue(
            DictionarySenseExtractor.extract("COBUILD EN-ZH", "run", 3, cobuildRedirect, multipleEntries = true).isEmpty(),
        )
        val mwRedirect = """{"data":{"class":"mw-entry"},"content":[
            {"data":{"class":"mw-fl"},"content":"verb"},
            {"data":{"class":"mw-sense"},"content":[{"data":{"class":"mw-dt"},"content":"see also running"}]}
        ]}"""
        assertTrue(
            DictionarySenseExtractor.extract("Merriam-Webster Unabridged", "run", 4, mwRedirect, multipleEntries = true).isEmpty(),
        )
    }
}
