package moe.antimony.hoshi.features.reader

import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import moe.antimony.hoshi.features.anki.AnkiUiState
import moe.antimony.hoshi.features.english.reader.forProfile
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.features.dictionary.ProfilePopup
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Generated reader/popup documents only. Does not access books, dictionaries or saved settings. */
class ProfileIsolationWebViewTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun readerAndRecursivePopupUseTheSelectedLanguagePolicy() {
        val context = instrumentation.targetContext
        lateinit var web: WebView
        compose.setContent {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { viewContext ->
                WebView(viewContext).apply { settings.javaScriptEnabled = true; web = this }
            })
        }
        compose.waitForIdle()
        try {
            for (profile in ContentLanguageProfile.Supported + ContentLanguageProfile.English + ContentLanguageProfile.Japanese) {
                val reader = ReaderWebAssets.load(context).forProfile(context, profile)
                val popup = LookupPopupAssets.load(context).forProfile(context, profile)
                val english = profile == ContentLanguageProfile.English
                assertEquals(!english, reader === ReaderWebAssets.load(context))
                assertEquals(!english, popup === LookupPopupAssets.load(context))
                assertEquals(reader.selectionJs, popup.selectionJs)
                assertEquals(english, popup.popupJs.contains("constructSelectedSenseHtml"))
                for (inPopup in listOf(false, true)) {
                    val html = if (inPopup) {
                        val popupHtml = ProfilePopup.renderIframeDocument(
                            ankiState = AnkiUiState(dictionaryLanguageId = profile.dictionaryLanguageId),
                            contentLanguageProfile = profile,
                            settings = DictionarySettings(scanNonJapaneseText = false),
                        )
                        assertEquals(english, popupHtml.contains("window.usesSelectedSense"))
                        val srcdoc = popupHtml.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
                        """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width, initial-scale=1"></head><body style="margin:0"><iframe id="fixture-popup" style="border:0;width:100%;height:400px" srcdoc="$srcdoc"></iframe></body></html>"""
                    } else {
                        """<html lang="${profile.htmlLang}"><body><script>
                            window.scanNonJapaneseText = false;
                            ${reader.selectionSupportJs(profile)}
                            ${reader.selectionJs}
                            window.hoshiSelection.configure({language: '${profile.id}'});
                        </script></body></html>"""
                    }
                    load(web, html, popup)
                    val (text, expected) = when (profile) {
                        ContentLanguageProfile.Chinese -> "学习汉语。" to "汉语"
                        ContentLanguageProfile.Korean -> "읽었어요 다음" to "어요"
                        ContentLanguageProfile.English -> "reading." to "reading"
                        else -> "食べました。" to "ました"
                    }
                    val result = evaluate(web, """
                        (() => {
                            const target = document.getElementById('fixture-popup')?.contentWindow || window;
                            const doc = target.document;
                            const p = doc.createElement('p');
                            p.id = 'fixture'; p.style.cssText = 'font:32px sans-serif;margin:20px';
                            p.textContent = ${JSONObject.quote(text)};
                            doc.body.prepend(p);
                            // Capture the production selection payload without calling any native repository.
                            target.hoshiSelection.postTextSelected = value => target.fixtureSelection = value;
                            const range = doc.createRange();
                            range.setStart(p.firstChild, 2); range.setEnd(p.firstChild, 3);
                            const rect = range.getBoundingClientRect();
                            const x = rect.x + rect.width / 2, y = rect.y + rect.height / 2;
                            const selected = target.hoshiSelection.selectText(x, y, 32);
                            return {selected, language: doc.documentElement.lang, sentence: target.fixtureSelection?.sentence};
                        })()
                    """)
                    val label = "${profile.id} popup=$inPopup $result"
                    assertEquals(label, expected, result.getString("selected"))
                    assertEquals(label, profile.htmlLang, result.getString("language"))
                    assertTrue(label, result.getString("sentence").contains(expected))
                }
            }
        } finally {
            compose.runOnIdle { (web.parent as? android.view.ViewGroup)?.removeView(web); web.destroy() }
        }
    }

    private fun load(web: WebView, html: String, popup: LookupPopupAssets, readyFrameId: String = "fixture-popup") {
        val loaded = CountDownLatch(1)
        instrumentation.runOnMainSync {
            web.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    lookupPopupAssetResponse(request.url.lastPathSegment.orEmpty(), popup)?.let { asset ->
                        WebResourceResponse(asset.mimeType, "UTF-8", asset.content.byteInputStream())
                    }

                override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
            }
            web.loadDataWithBaseURL("https://appassets.androidplatform.net/fixture/", html, "text/html", "UTF-8", null)
        }
        assertTrue("Page loaded", loaded.await(10, TimeUnit.SECONDS))
        compose.waitForIdle()
        compose.waitUntil(10_000) {
            evaluate(web, """
                (() => {
                    const target = document.getElementById(${JSONObject.quote(readyFrameId)})?.contentWindow || window;
                    return {ready: target.innerHeight > 0 && !!target.hoshiSelection};
                })()
            """).getBoolean("ready")
        }
    }

    private fun evaluate(web: WebView, script: String): JSONObject {
        val completed = CountDownLatch(1)
        var result = "null"
        instrumentation.runOnMainSync { web.evaluateJavascript(script) { result = it; completed.countDown() } }
        assertTrue("JavaScript completed", completed.await(10, TimeUnit.SECONDS))
        return JSONObject(result)
    }
}
