package moe.antimony.hoshi.features.dictionary

import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.anki.AnkiMiningContext
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeMessage
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeMessage.EnglishSenseContext
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnglishSenseContextTest {
    @Test
    fun rootGestureGatesRejectStaleChildAndUnkeyedScrollMessages() {
        val root = DictionarySearchRootContent(emptyList(), "run", dictionaryLanguageId = "en")
        val replacement = DictionarySearchRootContent(emptyList(), "run", dictionaryLanguageId = "en")
        val open = ReaderLookupPopupBridgeMessage.ScrollState(
            DictionarySearchRootPopupId, null, true, 0.0, senseNavOpen = true, resultKey = root.contentKey,
        )
        assertEquals(EnglishRootScroll(root.contentKey, false, true), root.englishRootScroll(open))
        assertEquals(EnglishRootScroll(root.contentKey, true, false), root.englishRootScroll(open.copy(senseNavOpen = false)))
        assertNull(root.englishRootScroll(open.copy(popupId = "child")))
        assertNull(root.englishRootScroll(open.copy(resultKey = null)))
        assertNull(replacement.englishRootScroll(open))
        assertNull(replacement.englishRootScroll(open.copy(senseNavOpen = false)))
    }

    @Test
    fun dedicatedRequestNeedsBothKeysAndReplyId() {
        val message = """{"name":"englishSenseContext","popupId":"root","id":"1","body":{"resultKey":"latest","rootKey":"root"}}"""
        assertEquals(EnglishSenseContext("root", "1", "latest", "root"), ReaderLookupPopupBridgeMessage.fromJson(message))
        for (missing in listOf("resultKey", "rootKey", "id")) {
            assertNull(ReaderLookupPopupBridgeMessage.fromJson(message.replace("\"$missing\"", "\"missing\"")))
        }
    }

    @Test
    fun windowIsBoundedAndUsesOnlyExactUtf16Occurrence() {
        val sentence = "😀 run a b c d e f RUN g h i j k l m n"
        assertEquals(
            """{"rootKey":"r","hit":6,"words":["a","b","c","d","e","f","run","g","h","i","j","k","l"]}""",
            EnglishSenseWindow.json("r", sentence, sentence.indexOf("RUN")),
        )
        for (bad in listOf(null, -1, 0, 2, sentence.indexOf("RUN") + 1, sentence.length)) {
            assertEquals("null", EnglishSenseWindow.json("r", sentence, bad))
        }
        for (boundary in listOf(",", ";", ":", ".", "!", "?", "—", "\n\n", "…")) {
            assertEquals("null", EnglishSenseWindow.json("r", "Run$boundary off", 0))
        }
        assertEquals("null", EnglishSenseWindow.json("r", "Run!", 0))
        assertEquals(
            """{"rootKey":"r","hit":1,"words":["they'll","run","away"]}""",
            EnglishSenseWindow.json("r", "Stop. They’ll run\naway, now.", 14),
        )
    }

    @Test
    fun partialWordsAndHardBreaksNeverBecomeNeighbors() {
        for (text in listOf("pick up-to-date", "pick up2", "pick upé", "pick up\u0301", "pick up𐐀",
            "pick up\u00adstairs", "pick up‑market", "pick\r\roff", "pick\r\n \roff", "pick\u2029off")) {
            assertEquals(text, "null", EnglishSenseWindow.json("r", text, 0))
        }
        for (prefix in listOf("re-", "𐐀", "café", "x\u0301", "aʼ")) {
            assertEquals(prefix, "null", EnglishSenseWindow.json("r", prefix + "run off", prefix.length))
        }
        assertEquals("null", EnglishSenseWindow.json("r", "tin-can run", 8))
        assertEquals(
            """{"rootKey":"r","hit":0,"words":["pick","it","up","at","the"]}""",
            EnglishSenseWindow.json("r", "pick it up at the café", 0),
        )
    }

    @Test
    fun quotesAndSoftLineWrapsKeepTheWholeTappedToken() {
        for (text in listOf("'on the run'", "“on the run”", "«on the run»", "‘on the run’", "on\r\nthe run—now")) {
            assertEquals(text, """{"rootKey":"r","hit":2,"words":["on","the","run"]}""",
                EnglishSenseWindow.json("r", text, text.indexOf("run")))
        }
    }

    @Test
    fun rootOnlyAcrossRedirectAndProcessTextMiningOffsetChanges() {
        val sentence = "Run into town"
        val state = LookupPopupState(
            selection = ReaderSelectionData("Run", sentence, ReaderSelectionRect(0.0, 0.0, 1.0, 1.0), null),
            results = emptyList(),
            ankiContext = AnkiMiningContext(sentence = sentence, sentenceOffset = 0),
            contentLanguageProfile = ContentLanguageProfile.English,
        )
        val popup = LookupPopupItem(id = "root", state = state)
        val request = EnglishSenseContext("root", "1", "root", "root")
        val expected = """{"rootKey":"root","hit":0,"words":["run","into","town"]}"""
        assertEquals(expected, popup.englishSenseContextJson(request))
        assertEquals("null", popup.englishSenseContextJson(request.copy(popupId = "child")))
        assertEquals("null", popup.englishSenseContextJson(request.copy(rootKey = "other")))
        for (profile in listOf(ContentLanguageProfile.Japanese, ContentLanguageProfile.Chinese, ContentLanguageProfile.Korean)) {
            assertEquals("null", popup.copy(state = state.copy(contentLanguageProfile = profile)).englishSenseContextJson(request))
        }
        val redirected = popup.copy(resultKey = "latest")
        assertEquals("null", redirected.englishSenseContextJson(request))
        val back = request.copy(resultKey = "latest")
        assertEquals("null", redirected.englishSenseContextJson(back.copy(rootKey = "latest")))
        assertEquals(expected, redirected.englishSenseContextJson(back))
        val moved = processTextRestoreSourceHistory(redirected, 9, isRoot = true)
        assertEquals(expected, moved.englishSenseContextJson(back, processText = true))
        assertEquals(9, moved.state.ankiContext.sentenceOffset)
    }
}
