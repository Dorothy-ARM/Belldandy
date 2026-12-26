package moe.antimony.hoshi.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionarySenseExtractorTest {
    private fun extract(content: String, name: String = "Other", multiple: Boolean = false) =
        DictionarySenseExtractor.extract(name, "run", 2, content, multiple, firstIndex = 4)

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
}
