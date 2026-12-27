package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TraceCandidate
import de.manhhao.hoshi.TraceSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import moe.antimony.hoshi.dictionary.DictionarySenseExtractor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import moe.antimony.hoshi.content.ContentLanguageProfile
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.anki.EnglishAnkiPopupSettings
import moe.antimony.hoshi.features.anki.AnkiFormatIcon
import moe.antimony.hoshi.features.reader.coerceReaderPopupScale
import java.util.Locale

internal object EnglishPopupHtml {
    fun renderIframeDocument(
        assets: LookupPopupAssets? = null,
        assetVersion: Int = 0,
        dictionaryStyles: Map<String, String> = emptyMap(),
        settings: DictionarySettings = DictionarySettings(),
        swipeToDismiss: Boolean = false,
        swipeThreshold: Int = 40,
        reducedMotionScrolling: Boolean = false,
        reducedMotionScrollPercent: Int = 100,
        reducedMotionSwipeThreshold: Int = 40,
        darkMode: Boolean = false,
        eInkMode: Boolean = false,
        audioSettings: AudioSettings = AudioSettings(),
        noAudioFoundText: String = "No audio found",
        audioLoadingText: String = "Loading...",
        ankiSettings: EnglishAnkiPopupSettings = EnglishAnkiPopupSettings(),
        fontFaceCss: String = "",
        popupScale: Double = 1.0,
        contentLanguageProfile: ContentLanguageProfile = ContentLanguageProfile.Default,
    ): String {
        val normalizedSettings = settings.normalized()
        val collapsedDictionaries = dictionaryNamesJson(normalizedSettings.collapsedDictionaries)
        val effectiveSwipeThreshold = if (swipeToDismiss) swipeThreshold.coerceAtLeast(0) else 0
        val effectiveReducedMotionScrollScale = reducedMotionScrollPercent.coerceIn(40, 100) / 100.0
        val effectiveReducedMotionSwipeThreshold = reducedMotionSwipeThreshold.coerceAtLeast(0)
        val colorScheme = if (darkMode) "dark" else "light"
        val styles = dictionaryStylesJson(dictionaryStyles)
        val popupCss = assets?.let { """<style>${it.popupCss}</style>""" }
            ?: """<link rel="stylesheet" href="$PopupAssetBaseUrl/popup.css">"""
        val coercedPopupScale = popupScale.coerceReaderPopupScale()
        val senseNavZoom = coercedPopupScale.coerceAtMost(1.25) / coercedPopupScale
        val senseNavUnzoom = 1.0 / coercedPopupScale
        val popupTypographyCss = """
            <style>
                ${fontFaceCss.trim()}
                :root { --hoshi-content-font-family: ${contentLanguageProfile.webViewFontFamilyCss}; --hoshi-sense-nav-zoom: ${popupCssNumber(senseNavZoom)}; --hoshi-sense-nav-unzoom: ${popupCssNumber(senseNavUnzoom)}; }
                html { zoom: ${popupCssNumber(coercedPopupScale)}; }
            </style>
        """.trimIndent()
        val customCss = customCssStyle(normalizedSettings.customCSS)
        val fontPrewarmScript = """<script>${popupFontPrewarmScript()}</script>"""
        val themeCss = assets?.let { """<style>${it.popupThemeCss}</style>""" }
            ?: """<link rel="stylesheet" href="$PopupAssetBaseUrl/popup-theme.css">"""
        val selectionSupportJs = assets
            ?.selectionSupportJs(contentLanguageProfile)
            ?.takeIf(String::isNotBlank)
            ?.let { """<script>$it</script>""" }
            ?: if (assets == null) {
                selectionSupportAssetNames(contentLanguageProfile).joinToString("\n") { name ->
                    """<script src="$PopupAssetBaseUrl/$name"></script>"""
                }
            } else {
                ""
            }
        val selectionJs = assets?.let { """<script>${it.selectionJs}</script>""" }
            ?: """<script src="$PopupAssetBaseUrl/selection.js"></script>"""
        val selectionLanguageId = JsonPrimitive(contentLanguageProfile.dictionaryLanguageId)
        val selectionConfigureJs = """<script>window.hoshiSelection?.configure?.({ language: $selectionLanguageId });</script>"""
        val popupJs = assets?.let { """<script>${it.popupJs}</script>""" }
            ?: """<script src="$PopupAssetBaseUrl/popup.js"></script>"""
        val popupGesturesJs = assets
            ?.popupGesturesJs
            ?.takeIf(String::isNotBlank)
            ?.let { """<script>$it</script>""" }
            ?: if (assets == null) {
                """<script src="$PopupAssetBaseUrl/popup-gestures.js"></script>"""
            } else {
                ""
            }
        return """
            <!DOCTYPE html>
            <html lang="${contentLanguageProfile.htmlLang}" data-hoshi-color-scheme="$colorScheme" data-hoshi-eink-mode="$eInkMode">
            <head>
                <meta name="hoshi-popup-asset-version" content="$assetVersion">
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                $popupCss
                $themeCss
                $popupTypographyCss
                $customCss
                $fontPrewarmScript
                <style>
                    html,
                    body {
                        overscroll-behavior: none;
                    }
                </style>
                <script>
                    window.HoshiAndroidPopup = window.HoshiAndroidPopup || (function() {
                        var nextMessageId = 1;
                        var pendingMessages = {};
                        function postMessage(name, body, id) {
                            var popupId = window.popupId;
                            if (!popupId) return;
                            try {
                                window.parent.postMessage({
                                    source: 'hoshi-popup-iframe',
                                    popupId: popupId,
                                    name: name,
                                    id: id || null,
                                    body: body === undefined ? null : body
                                }, 'https://appassets.androidplatform.net');
                            } catch (e) {
                                console.warn('Hoshi reader popup bridge failed', e);
                            }
                        }
                        return {
                            postMessage: postMessage,
                            requestMessage: function(name, body) {
                                if (!window.popupId) return Promise.resolve(null);
                                return new Promise(function(resolve) {
                                    var id = String(nextMessageId++);
                                    pendingMessages[id] = resolve;
                                    postMessage(name, body, id);
                                });
                            },
                            resolveMessage: function(id, result) {
                                var resolve = pendingMessages[id];
                                if (!resolve) return;
                                delete pendingMessages[id];
                                resolve(result);
                            },
                            cancelPendingRequests: function() {
                                var resolvers = Object.values(pendingMessages);
                                pendingMessages = {};
                                resolvers.forEach(resolve => resolve(null));
                            }
                        };
                    })();
                    window.webkit = {
                        messageHandlers: {
                            openLink: { postMessage: function(url) { window.HoshiAndroidPopup.postMessage('openLink', url); } },
                            textSelected: { postMessage: function(selection) { window.HoshiAndroidPopup.postMessage('textSelected', selection); } },
                            tapOutside: { postMessage: function() { window.HoshiAndroidPopup.postMessage('tapOutside'); } },
                            swipeDismiss: { postMessage: function() { window.HoshiAndroidPopup.postMessage('swipeDismiss'); } },
                            playWordAudio: { postMessage: function(content) { window.HoshiAndroidPopup.postMessage('playWordAudio', content); } },
                            contentReady: { postMessage: function() { window.HoshiAndroidPopup.postMessage('contentReady'); } },
                            popupScrolled: { postMessage: function() { window.HoshiAndroidPopup.postMessage('popupScrolled'); } },
                            mineEntry: { postMessage: function(content) { return window.HoshiAndroidPopup.requestMessage('mineEntry', content); } },
                            duplicateCheck: { postMessage: function(values) { return window.HoshiAndroidPopup.requestMessage('duplicateCheck', values); } },
                            showNotes: { postMessage: function(content) { return window.HoshiAndroidPopup.requestMessage('showNotes', content); } },
                            getEntry: { postMessage: function(index, resultKey) { return window.HoshiAndroidPopup.requestMessage('getEntry', { index: index, resultKey: resultKey }); } },
                            lookupRedirect: { postMessage: function(query, resultKey) { return window.HoshiAndroidPopup.requestMessage('lookupRedirect', { query: query, resultKey: resultKey }); } },
                            lookupRedirectCommitted: { postMessage: function(resultKey) { window.HoshiAndroidPopup.postMessage('lookupRedirectCommitted', resultKey); } },
                            historyNavigated: { postMessage: function(state) { window.HoshiAndroidPopup.postMessage('historyNavigated', state); } },
                            sourceHistoryRestored: { postMessage: function(offset, resultKey) { window.HoshiAndroidPopup.postMessage('sourceHistoryRestored', { sentenceOffset: offset, resultKey: resultKey }); } },
                            kanjiRedirect: { postMessage: function(kanji) { return window.HoshiAndroidPopup.requestMessage('kanjiRedirect', kanji); } },
                            kanjiRedirectCommitted: { postMessage: function(resultKey) { window.HoshiAndroidPopup.postMessage('kanjiRedirectCommitted', resultKey); } }
                        }
                    };
                    window.scanNonJapaneseText = ${normalizedSettings.scanNonJapaneseText};
                    window.scanLength = ${normalizedSettings.scanLength};
                    window.collapseMode = "${normalizedSettings.collapseMode.rawValue}";
                    window.expandFirstDictionary = ${normalizedSettings.expandFirstDictionary};
                    window.collapsedDictionaries = $collapsedDictionaries;
                    window.compactGlossaries = ${normalizedSettings.compactGlossaries};
                    window.showExpressionTags = ${normalizedSettings.showExpressionTags};
                    window.harmonicFrequency = ${normalizedSettings.harmonicFrequency};
                    window.deduplicatePitchAccents = ${normalizedSettings.deduplicatePitchAccents};
                    window.compactPitchAccents = ${normalizedSettings.compactPitchAccents};
                    window.audioSources = ${audioSourcesJson(audioSettings)};
                    window.noAudioFoundText = ${JsonPrimitive(noAudioFoundText)};
                    window.audioLoadingText = ${JsonPrimitive(audioLoadingText)};
                    window.audioRequestEndpoint = "https://appassets.androidplatform.net/audio";
                    window.dictionaryMediaRequestEndpoint = "https://appassets.androidplatform.net/image";
                    window.disablePopupImageViewportMaxHeight = true;
                    window.audioEnableAutoplay = ${audioSettings.enableAutoplay};
                    window.audioPlaybackMode = "${audioSettings.playbackMode.rawValue}";
                    window.selectionPreview = "${ankiSettings.selectionPreview}";
                    window.glossaryPreview = "${ankiSettings.glossaryPreview}";
                    window.usesSelectedSense = ${ankiSettings.usesSelectedSense};
                    window.usesSelectedGlossary = ${ankiSettings.usesSelectedGlossary};
                    window.allowDupes = ${ankiSettings.allowDupes};
                    window.preventAccidentalDuplicates = ${ankiSettings.preventAccidentalDuplicates};
                    window.useAnkiConnect = ${ankiSettings.useAnkiConnect};
                    window.compactGlossariesAnki = ${ankiSettings.compactGlossaries};
                    window.excludedDictionaries = ${dictionaryNamesJson(ankiSettings.excludedDictionaries.toSet())};
                    window.ankiFormats = ${ankiFormatsJson(ankiSettings)};
                    window.ankiBackendAvailable = ${ankiSettings.isBackendAvailable};
                    window.disableShowNotes = ${ankiSettings.disableShowNotes};
                    window.customCSS = ${JsonPrimitive(normalizedSettings.customCSS)};
                    window.swipeThreshold = $effectiveSwipeThreshold;
                    window.reducedMotionScrolling = $reducedMotionScrolling;
                    window.reducedMotionScrollScale = $effectiveReducedMotionScrollScale;
                    window.reducedMotionSwipeThreshold = $effectiveReducedMotionSwipeThreshold;
                    window.dictionaryStyles = $styles;
                    window.lookupEntries = [];
                    window.entryCount = 0;
                    window.popupId = null;
                    window.hoshiPostPopupScrollState = function() {
                        var scrollRoot = document.scrollingElement || document.documentElement || document.body;
                        var scrollTop = window.hoshiPopupGeometry?.scrollTop()
                            ?? (scrollRoot ? (scrollRoot.scrollTop || window.scrollY || 0) : 0);
                        var navOpen = Boolean(window.hoshiSenseNavigator?.isOpen?.());
                        window.HoshiAndroidPopup.postMessage('scrollState', {
                            resultKey: window.hoshiSenseNavigator?.resultKey(),
                            atTop: !navOpen && scrollTop <= 1,
                            scrollTop: scrollTop,
                            senseNavOpen: navOpen
                        });
                    };
                    window.addEventListener('scroll', function() {
                        window.hoshiPostPopupScrollState();
                    }, { passive: true });
                </script>
                $selectionSupportJs
                $selectionJs
                $selectionConfigureJs
                $popupJs
            </head>
            <body>
                $popupGesturesJs
                <div id="search-text" hidden style="--hoshi-search-text-size: ${normalizedSettings.searchTextSize}px;"></div>
                <div id="entries-container"></div>
                <div class="overlay">
                    <div class="overlay-close" onclick="closeOverlay()">×</div>
                    <div class="overlay-content"></div>
                </div>
                <script>
                    (function() {
                        var container = document.getElementById('entries-container');
                        var posted = false;
                        var observer = null;
                        function postReady() {
                            if (posted) return;
                            posted = true;
                            webkit.messageHandlers.contentReady.postMessage();
                        }
                        function hasRenderableContent() {
                            if (!container || !window.entryCount) {
                                return true;
                            }
                            return !!container.querySelector('.entry .glossary-content');
                        }
                        function stopObservingContentReady() {
                            observer?.disconnect();
                            observer = null;
                        }
                        window.hoshiPopupObserveContentReady = function() {
                            posted = false;
                            stopObservingContentReady();
                            if (hasRenderableContent()) {
                                postReady();
                                return;
                            }
                            observer = new MutationObserver(function() {
                                if (hasRenderableContent()) {
                                    postReady();
                                    stopObservingContentReady();
                                }
                            });
                            observer.observe(container, { childList: true, subtree: true });
                            if (hasRenderableContent()) {
                                postReady();
                            }
                        };
                        window.addEventListener('message', function(event) {
                            if (event.origin !== 'https://appassets.androidplatform.net' || event.source !== window.parent) return;
                            var message = event.data || {};
                            if (message.type === 'setPopupTheme') {
                                window.setHoshiPopupTheme(message);
                                return;
                            }
                            if (message.type === 'refreshAnkiDuplicates') {
                                if (window.popupId) window.refreshVisibleAnkiDuplicates?.();
                                return;
                            }
                            if (message.type === 'reply') {
                                if (window.popupId && message.popupId === window.popupId) {
                                    window.HoshiAndroidPopup.resolveMessage(message.id, message.body);
                                }
                                return;
                            }
                            if (message.type === 'highlightSelection') {
                                window.hoshiSelection?.highlightSelection(message.count || 0);
                                return;
                            }
                            if (message.type === 'clearSelection') {
                                window.hoshiSelection?.clearSelection();
                                return;
                            }
                            if (message.type === 'popupRevealed') {
                                if (message.popupId === window.popupId) {
                                    window.hoshiPopupRevealed?.();
                                }
                                return;
                            }
                            if (message.type === 'resetPopup') {
                                window.popupId = null;
                                stopObservingContentReady();
                                window.HoshiAndroidPopup.cancelPendingRequests();
                                closeOverlay();
                                window.hoshiSelection?.clearSelection();
                                window.resetPopupResults?.();
                                return;
                            }
                            if (message.type === 'renderPopup') {
                                window.popupId = message.popupId || null;
                                closeOverlay();
                                window.entryCount = message.entriesCount || 0;
                                var initialEntries = [];
                                if (message.initialEntryJson) {
                                    try {
                                        initialEntries[0] = JSON.parse(message.initialEntryJson);
                                    } catch (e) {
                                        initialEntries = [];
                                    }
                                }
                                if (window.replacePopupResults) {
                                    window.replacePopupResults(window.entryCount, initialEntries, message.sourceText, message.sourceSentenceOffset, true, message.resultKey);
                                } else {
                                    window.lookupEntries = initialEntries;
                                    window.hoshiPopupObserveContentReady?.();
                                    window.renderPopup(true);
                                }
                                requestAnimationFrame(window.hoshiPostPopupScrollState);
                                return;
                            }
                            if (message.type === 'navigateBack') {
                                window.navigateBack?.();
                                return;
                            }
                            if (message.type === 'navigateForward') {
                                window.navigateForward?.();
                                return;
                            }
                            if (message.type === 'navigateTerm') {
                                window.navigatePopupTerm?.(message.direction);
                            }
                        });
                    })();
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    private const val EntryJsonCacheMaxItems = 16
    private const val EntryJsonCacheMaxTotalChars = 1_500_000
    private const val EntryJsonCacheMaxSingleChars = 750_000
    private val closingStyleTagRegex = Regex("</style", RegexOption.IGNORE_CASE)

    private class IdentityKey(val value: LookupResult) {
        private val hash = System.identityHashCode(value)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is IdentityKey && other.value === value
    }

    private val entryJsonCacheLock = Any()
    private val entryJsonCache = LinkedHashMap<IdentityKey, String>(EntryJsonCacheMaxItems + 2, 0.75f, true)
    private var entryJsonCacheChars = 0

    internal fun entryJsonString(result: LookupResult): String {
        val key = IdentityKey(result)
        synchronized(entryJsonCacheLock) {
            entryJsonCache[key]?.let { return it }
        }
        val computed = result.toEntryJson(true).toString()
        if (computed.length <= EntryJsonCacheMaxSingleChars) {
            synchronized(entryJsonCacheLock) {
                val previous = entryJsonCache.put(key, computed)
                if (previous != null) {
                    entryJsonCacheChars -= previous.length
                }
                entryJsonCacheChars += computed.length
                val iterator = entryJsonCache.entries.iterator()
                while (iterator.hasNext() &&
                    (entryJsonCache.size > EntryJsonCacheMaxItems || entryJsonCacheChars > EntryJsonCacheMaxTotalChars)
                ) {
                    val eldest = iterator.next()
                    entryJsonCacheChars -= eldest.value.length
                    iterator.remove()
                }
            }
        }
        return computed
    }

    private fun dictionaryStylesJson(styles: Map<String, String>): JsonObject =
        buildJsonObject {
            styles.forEach { (dictionary, css) ->
                put(dictionary, css)
            }
        }

    private fun dictionaryNamesJson(names: Set<String>): String =
        buildJsonArray {
            names.sorted().forEach { add(JsonPrimitive(it)) }
        }.toString()

    private fun audioSourcesJson(settings: AudioSettings): String =
        buildJsonArray {
            settings.audioSources
                .filter { it.isEnabled }
                .forEach { source ->
                    add(
                        buildJsonObject {
                            put("name", source.name)
                            put(
                                "url",
                                if (source == AudioSettings.LocalAudioSource) {
                                    AudioSettings.InternalLocalAudioUrl
                                } else {
                                    source.url
                                },
                            )
                        },
                    )
                }
        }.toString()

    private fun popupCssNumber(value: Double): String {
        val formatted = String.format(Locale.US, "%.2f", value).trimEnd('0')
        return if (formatted.endsWith('.')) "${formatted}0" else formatted
    }

    private fun customCssStyle(css: String): String {
        val content = css.trim()
        if (content.isEmpty()) return ""
        return """<style id="popup-custom-css">${content.styleElementContentEscaped()}</style>"""
    }

    private fun String.styleElementContentEscaped(): String =
        replace(closingStyleTagRegex, "<\\/style")

    private fun popupFontPrewarmScript(): String = """
        (function() {
            var prewarmedFaces = typeof WeakSet === 'function' ? new WeakSet() : null;
            function rememberFace(face) {
                if (!face) return false;
                if (prewarmedFaces) {
                    if (prewarmedFaces.has(face)) return false;
                    prewarmedFaces.add(face);
                }
                return true;
            }
            window.hoshiPopupPrewarmFonts = function() {
                if (!document.fonts) return;
                try {
                    document.fonts.forEach(function(face) {
                        if (!rememberFace(face) || face.status !== 'unloaded' || typeof face.load !== 'function') {
                            return;
                        }
                        try {
                            face.load().catch(function() {});
                        } catch (e) {}
                    });
                } catch (e) {}
            };
            window.hoshiPopupPrewarmFonts();
            setTimeout(window.hoshiPopupPrewarmFonts, 0);
            setTimeout(window.hoshiPopupPrewarmFonts, 100);
        })();
    """.trimIndent()

    private fun LookupResult.toEntryJson(english: Boolean): JsonObject = buildJsonObject {
        put("expression", term.expression)
        put("reading", term.reading)
        put("matched", matched)
        putJsonArray("deinflectionTraceRows") {
            traceCandidates.sortedForDisplay().forEach { candidate ->
                add(
                    buildJsonArray {
                        candidate.trace.reversedArray().forEach { transformGroup ->
                            add(
                                buildJsonObject {
                                    put("name", transformGroup.name)
                                    put("description", transformGroup.description)
                                },
                            )
                        }
                    },
                )
            }
        }
        putJsonArray("glossaries") {
            val totals = if (english) term.glossaries.groupingBy { it.dictName }.eachCount() else emptyMap()
            val nextIndex = if (english) mutableMapOf<String, Int>() else null
            term.glossaries.forEachIndexed { index, glossary ->
                add(
                    buildJsonObject {
                        put("dictionary", glossary.dictName)
                        if (nextIndex != null) {
                            val name = glossary.dictName
                            val first = nextIndex[name] ?: 1
                            val senses = DictionarySenseExtractor.extract(
                                name, term.expression, index, glossary.glossary,
                                totals.getValue(name) > 1, first, glossary.definitionTags,
                            )
                            put("glossaryIndex", index)
                            if (senses.isNotEmpty()) {
                                put("senses", Json.encodeToJsonElement(senses))
                                nextIndex[name] = first + senses.size
                            }
                        }
                        put("content", glossary.glossary)
                        put("definitionTags", glossary.definitionTags)
                        put("termTags", glossary.termTags)
                    },
                )
            }
        }
        putJsonArray("frequencies") {
            term.frequencies.forEach { frequency ->
                add(
                    buildJsonObject {
                        put("dictionary", frequency.dictName)
                        putJsonArray("frequencies") {
                            frequency.frequencies.forEach { tag ->
                                add(
                                    buildJsonObject {
                                        put("value", tag.value)
                                        put("displayValue", tag.displayValue)
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
        putJsonArray("pitches") {
            term.pitches.forEach { pitch ->
                add(
                    buildJsonObject {
                        put("dictionary", pitch.dictName)
                        putJsonArray("pitches") {
                            pitch.pitches
                                .distinctBy { accent -> accent.pattern.takeIf(String::isNotBlank) ?: accent.position.toString() }
                                .forEach { accent ->
                                    add(
                                        buildJsonObject {
                                            if (accent.pattern.isNotBlank()) {
                                                put("position", accent.pattern)
                                            } else {
                                                put("position", accent.position)
                                            }
                                            putJsonArray("nasal") {
                                                accent.nasal.forEach { add(JsonPrimitive(it)) }
                                            }
                                            putJsonArray("devoice") {
                                                accent.devoice.forEach { add(JsonPrimitive(it)) }
                                            }
                                        },
                                    )
                                }
                        }
                        putJsonArray("transcriptions") {
                            pitch.transcriptions.distinct().forEach { add(JsonPrimitive(it)) }
                        }
                    },
                )
            }
        }
        putJsonArray("rules") {
            term.rules.splitToSequence(' ')
                .filter { it.isNotBlank() }
                .forEach { add(JsonPrimitive(it)) }
        }
    }

    private fun Array<TraceCandidate>.sortedForDisplay(): List<TraceCandidate> =
        withIndex()
            .filter { it.value.source != TraceSource.DICTIONARY }
            .sortedWith(
                compareBy<IndexedValue<TraceCandidate>> { it.value.source.displayRank() }
                    .thenBy { it.index },
            )
            .map { it.value }

    private fun TraceSource.displayRank(): Int =
        when (this) {
            TraceSource.ALGORITHM -> 0
            TraceSource.BOTH -> 1
            TraceSource.DICTIONARY -> 2
        }



    private const val PopupAssetBaseUrl = "https://appassets.androidplatform.net/popup/english"
}

private fun ankiFormatsJson(settings: EnglishAnkiPopupSettings) = buildJsonArray {
    settings.formats.forEach { format ->
        add(buildJsonObject {
            put("id", format.id)
            put("icon", format.icon.popupName)
            put("isValid", format.isValid)
            format.definitions?.let { inputs ->
                put("definitions", buildJsonObject {
                    put("aggregate", inputs.aggregate)
                    put("singles", inputs.singles)
                    put("sense", inputs.sense)
                    inputs.directBudget?.let { put("directBudget", it) }
                    inputs.firstDictionary?.let { put("firstDictionary", it) }
                    if (inputs.dictionaryOrder.isNotEmpty()) {
                        putJsonArray("dictionaryOrder") {
                            inputs.dictionaryOrder.forEach { add(JsonPrimitive(it)) }
                        }
                    }
                })
            }
            if (format.needsAudio) put("needsAudio", true)
            if (format.selectionFallbackNeedsAudio) put("selectionFallbackNeedsAudio", true)
            if (format.glossaryFallbackNeedsAudio) put("glossaryFallbackNeedsAudio", true)
        })
    }
}.toString().replace("<", "\\u003c")

private val AnkiFormatIcon.popupName: String
    get() = when (this) {
        AnkiFormatIcon.Square -> "square"
        AnkiFormatIcon.SquareSmall -> "square-small"
        AnkiFormatIcon.Circle -> "circle"
        AnkiFormatIcon.CircleSmall -> "circle-small"
        AnkiFormatIcon.Diamond -> "diamond"
        AnkiFormatIcon.DiamondSmall -> "diamond-small"
    }

private fun selectionSupportAssetNames(contentLanguageProfile: ContentLanguageProfile): List<String> =
    when (contentLanguageProfile.dictionaryLanguageId) {
        ContentLanguageProfile.EnglishLanguageId -> listOf("language-ja.js", "selection-en.js")
        ContentLanguageProfile.ChineseLanguageId -> listOf("language-ja.js", "language-cjk.js", "selection-zh.js")
        ContentLanguageProfile.KoreanLanguageId -> listOf("language-ja.js", "language-cjk.js", "selection-ko.js")
        else -> listOf("language-ja.js", "selection-ja.js")
    }
