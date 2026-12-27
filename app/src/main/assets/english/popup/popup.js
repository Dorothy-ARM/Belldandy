//
//  popup.js
//  Hoshi Reader
//
//  Copyright © 2026 Manhhao.
//  Copyright © 2023-2025 Yomitan Authors.
//  Copyright © 2021-2022 Yomichan Authors.
//  SPDX-License-Identifier: GPL-3.0-or-later
//

const KANJI_RANGE = '\u4E00-\u9FFF\u3400-\u4DBF\uF900-\uFAFF\u3005';
const KANJI_PATTERN = new RegExp(`[${KANJI_RANGE}]`);
const KANJI_SEGMENT_PATTERN = new RegExp(`[${KANJI_RANGE}]+|[^${KANJI_RANGE}]+`, 'g');
const KANA_PATTERN = /[\u3040-\u30FF\uFF66-\uFF9F]/;
const DEFAULT_HARMONIC_RANK = '9999999';
const SMALL_KANA_SET = new Set('ぁぃぅぇぉゃゅょゎァィゥェォャュョヮ');
const NUMERIC_TAG = /^\d+$/;
// this might not cover every tag
const POS_TAGS = new Set(['n', 'adj-i', 'adj-na', 'adj-no', 'v1', 'vk', 'vs', 'vs-i', 'vs-s', 'vz', 'vi', 'vt']);
let audioUrls = {};
let audioLists = {};
let audioSelectionVersions = {};
let audioStateGeneration = 0;
let activeAudioCandidateMenu = null;
let lastSelection = '';
let currentDictionaryMedia = null;
let selectedDictionaries = {};
let selectedSenses = {};
const SENSE_NAV_MIN_SENSES = 8;
const senseSectionStates = new WeakMap();
let activeSenseNav = null;
let activeSenseNavTarget = null;
let senseJumpGeneration = 0;
let dictionaryMediaObserver = null;
let renderGeneration = 0;
const pendingGlossaryIndexes = new WeakMap();
let hostEntrySetVersion = 0;
let activeEntrySetVersion = 0;
let hostResultKey = null;
let senseRootKey = null;
let pendingSenseRedirect = null;
let lookupNavigationGeneration = 0;
let sourceTextContext = null;

window.createPopupGeometry = function({
    documentRef = document,
    windowRef = window,
    computedStyle = getComputedStyle,
} = {}) {
    function scrollRoot() {
        return documentRef.scrollingElement || documentRef.documentElement || documentRef.body;
    }

    function scrollTop() {
        const rootTop = Number(scrollRoot()?.scrollTop);
        if (Number.isFinite(rootTop)) return rootTop;
        const windowTop = Number(windowRef.scrollY);
        return Number.isFinite(windowTop) ? windowTop : 0;
    }

    function setScrollTop(value) {
        const top = Number.isFinite(value) ? value : 0;
        const root = scrollRoot();
        if (root) root.scrollTop = top;
        windowRef.scrollTo?.(0, top);
    }

    function viewportHeight() {
        const candidates = [
            documentRef.documentElement?.clientHeight,
            windowRef.innerHeight,
            scrollRoot()?.clientHeight,
        ];
        return candidates.find(value => Number.isFinite(value) && value > 0) || 0;
    }

    function viewportMinHeightCss() {
        const zoom = Number.parseFloat(computedStyle(documentRef.documentElement).zoom);
        return `${100 / (Number.isFinite(zoom) && zoom > 0 ? zoom : 1)}vh`;
    }

    function scrollByViewport(direction, scale = 1) {
        if (activeSenseNav) return;
        const root = scrollRoot();
        if (!root) return;
        const height = viewportHeight();
        const maxScrollTop = Math.max(0, (root.scrollHeight || 0) - height);
        const rawDelta = height * scale;
        let stickyInset = 0;
        const stickySummaries = documentRef.querySelectorAll?.(
            '.glossary-group[open][data-has-sense-nav="true"] > summary.dict-label',
        );
        if (stickySummaries) {
            for (const summary of stickySummaries) {
                const rect = summary?.getBoundingClientRect?.();
                if (!rect || !Number.isFinite(rect.top) || !Number.isFinite(rect.height) || rect.height <= 0) {
                    continue;
                }
                const bottom = Number.isFinite(rect.bottom) ? rect.bottom : rect.top + rect.height;
                if (direction > 0) {
                    // Account for both already-pinned headers and headers that will pin during this downward page turn.
                    if (rect.top <= rawDelta) {
                        const detailsRect = summary.parentElement?.getBoundingClientRect?.();
                        const detailsBottom = detailsRect && Number.isFinite(detailsRect.bottom) && detailsRect.height > 0
                            ? detailsRect.bottom
                            : Number.POSITIVE_INFINITY;
                        const projectedStep = Math.max(1, height - rect.height) * scale;
                        if (detailsBottom > projectedStep) {
                            stickyInset = Math.max(stickyInset, Math.min(rect.height, detailsBottom - projectedStep));
                        }
                    }
                } else if (rect.top <= 2 && bottom > 0) {
                    stickyInset = Math.max(stickyInset, Math.min(rect.height, bottom));
                }
            }
        }
        const stepHeight = height > 0 ? Math.max(1, height - stickyInset) : 0;
        const target = Math.max(0, Math.min(
            maxScrollTop,
            scrollTop() + stepHeight * scale * direction,
        ));
        setScrollTop(target);
    }

    function elementDocumentTop(element) {
        const top = Number(element?.getBoundingClientRect?.().top);
        return Number.isFinite(top) ? scrollTop() + top : Number.NaN;
    }

    function scrollElementToTop(element) {
        element?.scrollIntoView?.({
            block: 'start',
            inline: 'nearest',
            behavior: 'instant',
        });
    }

    function bridgeRectScale() {
        const zoom = Number.parseFloat(computedStyle(documentRef.documentElement).zoom);
        if (!Number.isFinite(zoom) || zoom === 1) return 1;

        const probe = documentRef.createElement('div');
        probe.style = 'position:absolute;width:100px;visibility:hidden;';
        const parent = documentRef.documentElement || documentRef.body;
        if (!parent?.appendChild) return 1;

        parent.appendChild(probe);
        const width = probe.getBoundingClientRect().width;
        probe.remove();
        if (!Number.isFinite(width) || width <= 0) return 1;

        const scale = 100 * zoom / width;
        return Number.isFinite(scale) && scale > 0 ? scale : 1;
    }

    function selectionCoordinates(clientX, clientY) {
        const scale = bridgeRectScale();
        const scrollX = windowRef.scrollX || 0;
        const scrollY = windowRef.scrollY || 0;
        return {
            rectX: (clientX + scrollX) / scale - scrollX,
            rectY: (clientY + scrollY) / scale - scrollY,
        };
    }

    function bridgeSelectionRect(rect) {
        const scale = bridgeRectScale();
        const scrollX = windowRef.scrollX || 0;
        const scrollY = windowRef.scrollY || 0;
        return {
            x: (rect.x + scrollX) * scale - scrollX,
            y: (rect.y + scrollY) * scale - scrollY,
            width: rect.width * scale,
            height: rect.height * scale,
        };
    }

    function visualViewportPointToLayout(x, y) {
        // Fixed CSS positions use unzoomed layout pixels, even when Chromium
        // already includes HTML zoom in DOM rects and needs no bridge correction.
        const zoom = Number.parseFloat(computedStyle(documentRef.documentElement).zoom);
        const scale = Number.isFinite(zoom) && zoom > 0 ? zoom : 1;
        return {
            x: x / scale,
            y: y / scale,
        };
    }

    return Object.freeze({
        bridgeRectScale,
        bridgeSelectionRect,
        elementDocumentTop,
        scrollByViewport,
        scrollElementToTop,
        scrollTop,
        selectionCoordinates,
        setScrollTop,
        visualViewportPointToLayout,
        viewportHeight,
        viewportMinHeightCss,
    });
};

const popupGeometry = window.createPopupGeometry();
window.hoshiPopupGeometry = popupGeometry;
window.getButtonRectScale = () => popupGeometry.bridgeRectScale();

window.createPopupTermNavigator = function({ entryCount, entries, scrollTop, scrollTo }) {
    const topTolerance = 1;
    let pendingIndex = null;

    function sortedEntries() {
        return entries()
            .filter(entry => Number.isInteger(entry.index) && Number.isFinite(entry.top))
            .sort((a, b) => a.index - b.index);
    }

    function currentEntry(availableEntries, currentScrollTop) {
        if (!availableEntries.length) return null;
        let current = availableEntries[0];
        for (const entry of availableEntries) {
            if (entry.top > currentScrollTop + topTolerance) break;
            current = entry;
        }
        return current;
    }

    function fulfillPending() {
        if (pendingIndex === null) return false;
        const target = sortedEntries().find(entry => entry.index === pendingIndex);
        if (!target) return false;
        pendingIndex = null;
        scrollTo(target);
        return true;
    }

    return {
        navigate(direction) {
            if (direction !== 'previous' && direction !== 'next') return;
            const availableEntries = sortedEntries();
            const count = entryCount(availableEntries.length);
            if (!Number.isInteger(count) || count <= 0) return;
            const currentScrollTop = scrollTop();
            const current = currentEntry(availableEntries, currentScrollTop);
            const baseIndex = pendingIndex ?? current?.index ?? 0;
            let targetIndex;
            let returnsToCurrentHeader = false;
            if (direction === 'next') {
                targetIndex = Math.min(count - 1, baseIndex + 1);
            } else if (
                pendingIndex === null &&
                current &&
                currentScrollTop > current.top + topTolerance
            ) {
                targetIndex = current.index;
                returnsToCurrentHeader = true;
            } else {
                targetIndex = Math.max(0, baseIndex - 1);
            }
            if (pendingIndex === null && targetIndex === baseIndex && !returnsToCurrentHeader) return;
            pendingIndex = targetIndex;
            fulfillPending();
        },
        entryRendered() {
            fulfillPending();
        },
        userScrolled() {
            pendingIndex = null;
        },
        reset() {
            pendingIndex = null;
        },
    };
};

window.installPopupTermNavigationInput = function(navigator, target = document) {
    const cancelPending = () => navigator.userScrolled();
    target.addEventListener('pointerdown', cancelPending, { passive: true });
    target.addEventListener('touchstart', cancelPending, { passive: true });
    target.addEventListener('wheel', cancelPending, { passive: true });
};

const popupTermNavigator = window.createPopupTermNavigator({
    // Terms load incrementally. A kanji redirect renders the character and all dictionaries at once.
    entryCount: renderedCount => window.entryCount || renderedCount,
    entries: () => {
        const targets = document.querySelectorAll(
            '#entries-container > .entry, #entries-container > .kanji-entry > .glossary-group',
        );
        return [...targets].map((entry, index) => ({
            index: Number(entry.dataset.entryIndex ?? index),
            top: popupGeometry.elementDocumentTop(entry),
            element: entry,
        }));
    },
    scrollTop: popupGeometry.scrollTop,
    scrollTo: entry => popupGeometry.scrollElementToTop(entry.element),
});
window.installPopupTermNavigationInput(popupTermNavigator);

window.navigatePopupTerm = direction => {
    if (!activeSenseNav) popupTermNavigator.navigate(direction);
};

function getPopupSelectionText() {
    return window.hoshiSelection?.selection?.text || window.getSelection()?.toString() || '';
}

function el(tag, props = {}, children = []) {
    const element = document.createElement(tag);
    for (const [key, value] of Object.entries(props)) {
        if (key in element) {
            element[key] = value;
        } else {
            element.setAttribute(key, value);
        }
    }

    if (children.length) {
        element.append(...children);
    }

    return element;
}

function wrapKanji(text) {
    const nodes = [];
    for (const character of text || '') {
        if (KANJI_PATTERN.test(character)) {
            nodes.push(el('span', { className: 'kanji-char', textContent: character }));
        } else {
            nodes.push(document.createTextNode(character));
        }
    }
    return nodes;
}

function toHiragana(text) {
    return text.replace(/[\u30A1-\u30F6]/g, ch => String.fromCharCode(ch.charCodeAt(0) - 0x60));
}

function toKebabCase(str) {
    return str.replace(/([A-Z])/g, (_, c, i) => (i ? '-' : '') + c.toLowerCase());
}

// https://github.com/yomidevs/yomitan/blob/c0abb9e98a15aeb6b6f8f6e2d91fe5e54240b54a/ext/js/language/ja/japanese.js#L332
function isStringPartiallyJapanese(str) {
    if (!str) {
        return false;
    }
    const isCodePointJapanese = window.hoshiLanguageUtilities?.ja?.isCodePointJapanese;
    for (const c of str) {
        if (isCodePointJapanese?.(c.codePointAt(0))) {
            return true;
        }
    }
    return false;
}

// https://github.com/yomidevs/yomitan/blob/c0abb9e98a15aeb6b6f8f6e2d91fe5e54240b54a/ext/js/language/zh/chinese.js#L54
function isStringPartiallyChinese(text) {
    if (!text) {
        return false;
    }
    return KANJI_PATTERN.test(text) || /[\u3100-\u312F\u31A0-\u31BF]/.test(text);
}

// https://github.com/yomidevs/yomitan/blob/c0abb9e98a15aeb6b6f8f6e2d91fe5e54240b54a/ext/js/language/text-utilities.js#L28
function getLanguageFromText(text, language) {
    const partiallyJapanese = isStringPartiallyJapanese(text);
    const partiallyChinese = isStringPartiallyChinese(text);
    if (!['zh', 'yue'].includes(language ?? '')) {
        if (partiallyJapanese) {
            return 'ja';
        }
        if (partiallyChinese) {
            return 'zh';
        }
    }
    return language ?? null;
}

function openExternalLink(url) {
    webkit.messageHandlers.openLink.postMessage(url);
}

function showDescription(element) {
    const description = element.getAttribute('data-description');
    if (!description) {
        return;
    }
    const overlay = document.querySelector('.overlay');
    document.querySelector('.overlay-content').textContent = description;
    overlay.style.display = 'block';
}

function closeOverlay() {
    const overlay = document.querySelector?.('.overlay');
    if (overlay) overlay.style.display = 'none';
    closeSenseNavigator();
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L171
function createFuriganaSegment(text, reading) {
    return {text, reading};
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L242
function getFuriganaKanaSegments(text, reading) {
    const textLength = text.length;
    const newSegments = [];
    let start = 0;
    let state = (reading[0] === text[0]);
    for (let i = 1; i < textLength; ++i) {
        const newState = (reading[i] === text[i]);
        if (state === newState) { continue; }
        newSegments.push(createFuriganaSegment(text.substring(start, i), state ? '' : reading.substring(start, i)));
        state = newState;
        start = i;
    }
    newSegments.push(createFuriganaSegment(text.substring(start, textLength), state ? '' : reading.substring(start, textLength)));
    return newSegments;
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L182
function segmentizeFurigana(reading, readingNormalized, groups, groupsStart) {
    const groupCount = groups.length - groupsStart;
    if (groupCount <= 0) {
        return reading.length === 0 ? [] : null;
    }

    const group = groups[groupsStart];
    const {isKana, text} = group;
    const textLength = text.length;
    if (isKana) {
        const {textNormalized} = group;
        if (textNormalized !== null && readingNormalized.startsWith(textNormalized)) {
            const segments = segmentizeFurigana(
                                                reading.substring(textLength),
                                                readingNormalized.substring(textLength),
                                                groups,
                                                groupsStart + 1,
                                                );
            if (segments !== null) {
                if (reading.startsWith(text)) {
                    segments.unshift(createFuriganaSegment(text, ''));
                } else {
                    segments.unshift(...getFuriganaKanaSegments(text, reading));
                }
                return segments;
            }
        }
        return null;
    } else {
        let result = null;
        for (let i = reading.length; i >= textLength; --i) {
            const segments = segmentizeFurigana(
                                                reading.substring(i),
                                                readingNormalized.substring(i),
                                                groups,
                                                groupsStart + 1,
                                                );
            if (segments !== null) {
                if (result !== null) {
                    // More than one way to segmentize the tail; mark as ambiguous
                    return null;
                }
                const segmentReading = reading.substring(0, i);
                segments.unshift(createFuriganaSegment(text, segmentReading));
                result = segments;
            }
            // There is only one way to segmentize the last non-kana group
            if (groupCount === 1) {
                break;
            }
        }
        return result;
    }
}

function segmentFurigana(expression, reading) {
    if (!reading || reading === expression) {
        return [[expression, '']];
    }

    const groups = [];
    const segmentMatches = expression.match(KANJI_SEGMENT_PATTERN) || [];
    for (const text of segmentMatches) {
        const isKana = !KANJI_PATTERN.test(text[0]);
        const textNormalized = isKana ? toHiragana(text) : null;
        groups.push({isKana, text, textNormalized});
    }

    const readingNormalized = toHiragana(reading);
    const segments = segmentizeFurigana(reading, readingNormalized, groups, 0);

    if (segments !== null) {
        return segments.map(seg => [seg.text, seg.reading]);
    }

    return [[expression, reading]];
}

function buildFuriganaEl(parent, expression, reading) {
    const segments = segmentFurigana(expression, reading);
    for (const [text, furigana] of segments) {
        if (furigana) {
            const ruby = el('ruby', {}, wrapKanji(text));
            ruby.appendChild(el('rt', { textContent: furigana }));
            parent.appendChild(ruby);
        } else {
            parent.append(...wrapKanji(text));
        }
    }
    return segments.length === 1 && segments[0][1];
}

function ankiFurigana(expression, reading) {
    let furigana = '';
    let furiganaPlain = '';
    for (const [text, annotation] of segmentFurigana(expression, reading)) {
        const base = escapeHtml(text);
        furigana += annotation ? `<ruby>${base}<rt>${escapeHtml(annotation)}</rt></ruby>` : base;
        // Keep the existing Anki bracket notation, including the separator after kana.
        furiganaPlain += annotation ? `${text}[${annotation}]` : `${text} `;
    }
    return { furigana, furiganaPlain };
}

function escapeCssString(value) {
    return String(value ?? '')
        .replace(/\\/g, '\\\\')
        .replace(/"/g, '\\"')
        .replace(/\r?\n/g, '\\a ');
}

function escapeStyleContent(css) {
    return String(css ?? '').replace(/<\/style/gi, '<\\/style');
}

function decodeHtmlEntities(str) {
    if (!str || !str.includes('&')) return str;
    return str.replace(/&(?:#x([0-9a-fA-F]+)|#([0-9]+)|(amp|lt|gt|quot|apos|nbsp));/g, (_, hex, dec, named) => {
        if (hex) return String.fromCodePoint(parseInt(hex, 16));
        if (dec) return String.fromCodePoint(parseInt(dec, 10));
        if (named === 'amp') return '&';
        if (named === 'lt') return '<';
        if (named === 'gt') return '>';
        if (named === 'quot') return '"';
        if (named === 'nbsp') return '\u00A0';
        return "'";
    });
}

function isCssWordChar(ch) {
    return Boolean(ch) && /[A-Za-z0-9_$-]|[^\x00-\x7F]/.test(ch);
}

function stripCssComments(css) {
    let out = '';
    let i = 0;
    let quote = null;
    while (i < css.length) {
        const ch = css[i];
        if (quote) {
            out += ch;
            if (ch === '\\' && i + 1 < css.length) {
                out += css[++i];
            } else if (ch === quote) {
                quote = null;
            }
            i++;
            continue;
        }
        if (ch === '"' || ch === "'") {
            quote = ch;
            out += ch;
            i++;
            continue;
        }
        if (ch === '/' && css[i + 1] === '*') {
            const end = css.indexOf('*/', i + 2);
            const nextIndex = end === -1 ? css.length : end + 2;
            const prev = out[out.length - 1] || '';
            const next = css[nextIndex] || '';
            const needsSpace =
                (isCssWordChar(prev) && isCssWordChar(next)) ||
                (prev === '%' && /[A-Za-z0-9_.+-]/.test(next)) ||
                (prev === '/' && next === '*') ||
                prev === '\\';
            if (needsSpace) {
                out += ' ';
            }
            i = nextIndex;
            continue;
        }
        out += ch;
        i++;
    }
    return out;
}

function collapseCssWhitespace(text) {
    let out = '';
    let quote = null;
    let pendingSpace = false;
    for (let i = 0; i < text.length; i++) {
        const ch = text[i];
        if (quote) {
            out += ch;
            if (ch === '\\' && i + 1 < text.length) out += text[++i];
            else if (ch === quote) quote = null;
            continue;
        }
        if (ch === '"' || ch === "'") {
            if (pendingSpace && out) out += ' ';
            pendingSpace = false;
            quote = ch;
            out += ch;
            continue;
        }
        if (/\s/.test(ch)) {
            pendingSpace = true;
            continue;
        }
        if (pendingSpace && out) out += ' ';
        pendingSpace = false;
        out += ch;
    }
    return out.trim();
}

function findMatchingBrace(css, openIndex) {
    let i = openIndex + 1;
    let depth = 1;
    let quote = null;
    while (i < css.length && depth > 0) {
        const ch = css[i];
        if (quote) {
            if (ch === '\\' && i + 1 < css.length) {
                i += 2;
                continue;
            }
            if (ch === quote) quote = null;
            i++;
            continue;
        }
        if (ch === '"' || ch === "'") quote = ch;
        else if (ch === '{') depth++;
        else if (ch === '}') depth--;
        i++;
    }
    return depth === 0 ? i - 1 : -1;
}

function splitCssSelectors(selectorText) {
    const selectors = [];
    let current = '';
    let quote = null;
    let parenDepth = 0;
    let bracketDepth = 0;
    for (let i = 0; i < selectorText.length; i++) {
        const ch = selectorText[i];
        if (quote) {
            current += ch;
            if (ch === '\\' && i + 1 < selectorText.length) current += selectorText[++i];
            else if (ch === quote) quote = null;
            continue;
        }
        if (ch === '"' || ch === "'") {
            quote = ch;
            current += ch;
        } else if (ch === '(') {
            parenDepth++;
            current += ch;
        } else if (ch === ')') {
            parenDepth = Math.max(0, parenDepth - 1);
            current += ch;
        } else if (ch === '[') {
            bracketDepth++;
            current += ch;
        } else if (ch === ']') {
            bracketDepth = Math.max(0, bracketDepth - 1);
            current += ch;
        } else if (ch === ',' && parenDepth === 0 && bracketDepth === 0) {
            if (current.trim()) selectors.push(current.trim());
            current = '';
        } else {
            current += ch;
        }
    }
    if (current.trim()) selectors.push(current.trim());
    return selectors;
}

function minifyCssFragment(text, isSelector = false) {
    let out = '';
    let quote = null;
    let parenDepth = 0;
    let bracketDepth = 0;
    let pendingSpace = false;
    const flushSpace = (nextChar) => {
        if (!pendingSpace) return;
        pendingSpace = false;
        if (!out) return;
        const prev = out[out.length - 1];
        if (isSelector) {
            if (/[>+~,]/.test(prev) || /[>+~,]/.test(nextChar)) return;
        } else if (parenDepth === 0 && bracketDepth === 0) {
            if (/[;:,{}]/.test(prev) || /[;:,{}]/.test(nextChar)) return;
        }
        out += ' ';
    };
    for (let i = 0; i < text.length; i++) {
        const ch = text[i];
        if (quote) {
            out += ch;
            if (ch === '\\' && i + 1 < text.length) out += text[++i];
            else if (ch === quote) quote = null;
            continue;
        }
        if (ch === '"' || ch === "'") {
            flushSpace(ch);
            quote = ch;
            out += ch;
            continue;
        }
        if (/\s/.test(ch)) {
            if (parenDepth > 0 || bracketDepth > 0) {
                if (out && !/\s/.test(out[out.length - 1])) out += ' ';
            } else {
                pendingSpace = true;
            }
            continue;
        }
        flushSpace(ch);
        if (ch === '(') parenDepth++;
        else if (ch === ')') parenDepth = Math.max(0, parenDepth - 1);
        else if (ch === '[') bracketDepth++;
        else if (ch === ']') bracketDepth = Math.max(0, bracketDepth - 1);
        out += ch;
    }
    out = out.trim();
    if (!isSelector && out.endsWith(';')) out = out.slice(0, -1).trim();
    return out;
}

function extractTopLevelScClassRequirements(selector) {
    const reqs = [];
    let quote = null;
    let parenDepth = 0;
    for (let i = 0; i < selector.length; i++) {
        const ch = selector[i];
        if (quote) {
            if (ch === '\\' && i + 1 < selector.length) i++;
            else if (ch === quote) quote = null;
            continue;
        }
        if (ch === '"' || ch === "'") {
            quote = ch;
        } else if (ch === '(') {
            parenDepth++;
        } else if (ch === ')') {
            parenDepth = Math.max(0, parenDepth - 1);
        } else if (ch === '[' && parenDepth === 0) {
            let j = i + 1;
            let attrQuote = null;
            while (j < selector.length) {
                const c = selector[j];
                if (attrQuote) {
                    if (c === '\\' && j + 1 < selector.length) j += 2;
                    else {
                        if (c === attrQuote) attrQuote = null;
                        j++;
                    }
                } else {
                    if (c === '\\' && j + 1 < selector.length) {
                        j += 2;
                        continue;
                    }
                    if (c === '"' || c === "'") attrQuote = c;
                    else if (c === ']') break;
                    j++;
                }
            }
            if (j < selector.length && selector[j] === ']') {
                const expr = selector.slice(i, j + 1);
                const match = /^\[data-sc-class(~?)=\s*(?:"([^"\\]+)"|'([^'\\]+)'|([^\s\]"'=<>`\\]+))\s*\]$/.exec(expr);
                if (match) {
                    const value = match[2] ?? match[3] ?? match[4] ?? '';
                    if (value) reqs.push(match[1] === '~' ? { token: value } : { exact: value });
                }
                i = j;
            }
        }
    }
    return reqs;
}

function replaceAmpersandOutsideQuotes(selector, replacement) {
    let out = '';
    let quote = null;
    let replaced = false;
    for (let i = 0; i < selector.length; i++) {
        const ch = selector[i];
        if (quote) {
            out += ch;
            if (ch === '\\' && i + 1 < selector.length) out += selector[++i];
            else if (ch === quote) quote = null;
            continue;
        }
        if (ch === '\\' && i + 1 < selector.length) {
            out += ch + selector[++i];
        } else if (ch === '"' || ch === "'") {
            quote = ch;
            out += ch;
        } else if (ch === '&') {
            out += replacement;
            replaced = true;
        } else {
            out += ch;
        }
    }
    return { text: out, replaced };
}

function scopeLeadingRootSelector(selector, prefix) {
    if (!selector.startsWith(':root')) return null;
    const afterRoot = selector[5] || '';
    if (afterRoot && /[A-Za-z0-9_-]/.test(afterRoot)) return null;
    if (!afterRoot) return prefix;
    if (/[\s>+~]/.test(afterRoot)) return prefix + selector.slice(5);
    let i = 5;
    let quote = null;
    let parenDepth = 0;
    let bracketDepth = 0;
    while (i < selector.length) {
        const ch = selector[i];
        if (quote) {
            if (ch === '\\' && i + 1 < selector.length) i += 2;
            else {
                if (ch === quote) quote = null;
                i++;
            }
            continue;
        }
        if (ch === '"' || ch === "'") quote = ch;
        else if (ch === '(') parenDepth++;
        else if (ch === ')') parenDepth = Math.max(0, parenDepth - 1);
        else if (ch === '[') bracketDepth++;
        else if (ch === ']') bracketDepth = Math.max(0, bracketDepth - 1);
        else if (parenDepth === 0 && bracketDepth === 0 && /[\s>+~]/.test(ch)) break;
        i++;
    }
    return `${selector.slice(0, i)} ${prefix}${selector.slice(i)}`;
}

function scopeSingleSelector(selector, prefix, inRule = false) {
    const trimmed = minifyCssFragment(selector, true);
    if (!trimmed) return '';
    if (!prefix || inRule) return trimmed;
    const amp = replaceAmpersandOutsideQuotes(trimmed, prefix);
    if (amp.replaced) return amp.text;
    const rooted = scopeLeadingRootSelector(trimmed, prefix);
    if (rooted !== null) return rooted;
    return `${prefix} ${trimmed}`;
}

function parseScopedCssNodes(css, prefix = null, inRule = false) {
    const nodes = [];
    let i = 0;
    while (i < css.length) {
        while (i < css.length && /\s/.test(css[i])) i++;
        if (i >= css.length) break;
        let scan = i;
        let quote = null;
        let parenDepth = 0;
        let bracketDepth = 0;
        let bracePos = -1;
        let semiPos = -1;
        while (scan < css.length) {
            const ch = css[scan];
            if (quote) {
                if (ch === '\\' && scan + 1 < css.length) scan += 2;
                else {
                    if (ch === quote) quote = null;
                    scan++;
                }
                continue;
            }
            if (ch === '"' || ch === "'") quote = ch;
            else if (ch === '(') parenDepth++;
            else if (ch === ')') parenDepth = Math.max(0, parenDepth - 1);
            else if (ch === '[') bracketDepth++;
            else if (ch === ']') bracketDepth = Math.max(0, bracketDepth - 1);
            else if (parenDepth === 0 && bracketDepth === 0) {
                if (ch === '{') {
                    bracePos = scan;
                    break;
                }
                if (ch === ';') {
                    semiPos = scan;
                    break;
                }
            }
            scan++;
        }
        if (semiPos !== -1) {
            const statement = minifyCssFragment(css.slice(i, semiPos), false);
            if (statement) {
                nodes.push(inRule ? { kind: 'decl', text: statement } : { kind: 'raw', text: `${statement};` });
            }
            i = semiPos + 1;
            continue;
        }
        if (bracePos === -1) {
            if (inRule) {
                const trailing = minifyCssFragment(css.slice(i), false);
                if (trailing) nodes.push({ kind: 'decl', text: trailing });
            }
            break;
        }
        const header = css.slice(i, bracePos).trim();
        const closePos = findMatchingBrace(css, bracePos);
        if (closePos === -1) break;
        const blockContent = css.slice(bracePos + 1, closePos);
        i = closePos + 1;
        if (!header) continue;
        if (header.startsWith('@')) {
            const cleanHeader = collapseCssWhitespace(header);
            if (/^@(?:media|supports|container|document|layer)\b/i.test(cleanHeader)) {
                nodes.push({ kind: 'at-group', header: cleanHeader, children: parseScopedCssNodes(blockContent, prefix, inRule) });
            } else {
                const body = minifyCssFragment(blockContent, false);
                nodes.push({ kind: 'raw', text: `${cleanHeader}{${body}}` });
            }
            continue;
        }
        const selectors = splitCssSelectors(header)
            .map(sel => scopeSingleSelector(sel, prefix, inRule))
            .filter(Boolean)
            .map(text => ({ text, reqs: extractTopLevelScClassRequirements(text) }));
        if (!selectors.length) continue;
        const children = parseScopedCssNodes(blockContent, prefix, true);
        if (children.length) {
            nodes.push({ kind: 'rule', selectors, children });
        }
    }
    return nodes;
}

function selectorMatchesClasses(selector, usedClasses) {
    if (!usedClasses || !selector.reqs.length) return true;
    for (const req of selector.reqs) {
        if (req.exact !== undefined && !usedClasses.exact.has(req.exact)) return false;
        if (req.token !== undefined && !usedClasses.tokens.has(req.token)) return false;
    }
    return true;
}

function serializeScopedCssNodes(nodes, usedClasses = null) {
    const parts = [];
    for (const node of nodes) {
        if (node.kind === 'decl') {
            parts.push({ kind: 'decl', text: node.text });
        } else if (node.kind === 'raw') {
            parts.push({ kind: 'block', text: node.text });
        } else if (node.kind === 'at-group') {
            const inner = serializeScopedCssNodes(node.children, usedClasses);
            if (inner) parts.push({ kind: 'block', text: `${node.header}{${inner}}` });
        } else if (node.kind === 'rule') {
            const kept = usedClasses
                ? node.selectors.filter(sel => selectorMatchesClasses(sel, usedClasses))
                : node.selectors;
            if (!kept.length) continue;
            const inner = serializeScopedCssNodes(node.children, usedClasses);
            if (!inner) continue;
            parts.push({ kind: 'block', text: `${kept.map(sel => sel.text).join(',')}{${inner}}` });
        }
    }
    let out = '';
    for (let idx = 0; idx < parts.length; idx++) {
        out += parts[idx].text;
        if (parts[idx].kind === 'decl' && idx + 1 < parts.length) {
            out += ';';
        }
    }
    return out;
}

function collectScClassesFromHtml(html) {
    const exact = new Set();
    const tokens = new Set();
    const pattern = /\bdata-sc-class=(?:"([^"]*)"|'([^']*)')/g;
    let match;
    while ((match = pattern.exec(html)) !== null) {
        const raw = decodeHtmlEntities(match[1] ?? match[2] ?? '');
        exact.add(raw);
        for (const token of raw.split(/\s+/)) {
            if (token) tokens.add(token);
        }
    }
    return { exact, tokens };
}

const parsedDictCssCache = new Map();
const referencedGlossScCache = new Map();

function cachedParsedDictCss(css, dictName) {
    if (!css) return null;
    const hit = parsedDictCssCache.get(dictName);
    if (hit && hit.rawCss === css) return hit;
    const entry = { rawCss: css, nodes: parseDictCss(css, dictName), serialized: null };
    if (parsedDictCssCache.size >= 32) parsedDictCssCache.clear();
    parsedDictCssCache.set(dictName, entry);
    return entry;
}

function parseDictCss(css, dictName) {
    if (!css) return [];
    const prefix = `.yomitan-glossary [data-dictionary="${escapeCssString(dictName)}"]`;
    return parseScopedCssNodes(stripCssComments(css), prefix, false);
}

function constructDictCss(css, dictName) {
    if (!css) {
        return '';
    }
    const entry = cachedParsedDictCss(css, dictName);
    if (entry.serialized === null) {
        entry.serialized = serializeScopedCssNodes(entry.nodes);
    }
    return entry.serialized;
}

function applyTableStyles(html) {
    const tableStyle = 'table-layout:auto;border-collapse:collapse;';
    const cellStyle = 'border-style:solid;padding:0.25em;vertical-align:top;border-width:1px;border-color:currentColor;';
    const thStyle = 'font-weight:bold;' + cellStyle;

    return html
    .replace(/<table(?=[>\s])/g, `<table style="${tableStyle}"`)
    .replace(/<th(?=[>\s])/g, `<th style="${thStyle}"`)
    .replace(/<td(?=[>\s])/g, `<td style="${cellStyle}"`);
}

function escapeHtml(value) {
    return String(value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function applyImageStyles(node, imageContainer, aspectRatioSizer, imageBackground, image, filename, appearance, useEmUnits) {
    // .gloss-image-link
    node.style.cssText += 'display:inline-block;position:relative;line-height:1;max-width:100%;';
    // .gloss-image-container
    imageContainer.style.cssText += `display:inline-block;white-space:nowrap;max-width:100%;max-height:100vh;position:relative;vertical-align:top;line-height:0;overflow:hidden;font-size:${useEmUnits ? '1em' : '1px'};`;
    // .gloss-image-link[data-has-aspect-ratio=true] .gloss-image-sizer
    aspectRatioSizer.style.cssText += 'display:inline-block;width:0;vertical-align:top;font-size:0;';
    // .gloss-image-link[data-has-aspect-ratio=true] .gloss-image
    image.style.cssText += 'display:inline-block;vertical-align:top;object-fit:contain;border:none;outline:none;position:absolute;left:0;top:0;width:100%;height:100%;';
    // .gloss-image-background, set image url directly
    if (appearance === 'monochrome') {
        imageBackground.style.cssText += `--image:url("${filename}");position:absolute;left:0;top:0;width:100%;height:100%;-webkit-mask-repeat:no-repeat;-webkit-mask-position:center center;-webkit-mask-mode:alpha;-webkit-mask-size:contain;-webkit-mask-image:var(--image);mask-repeat:no-repeat;mask-position:center center;mask-mode:alpha;mask-size:contain;mask-image:var(--image);background-color:currentColor;`;
        image.style.opacity = '0';
    }
}

function getMediaFilename(dictionary, path) {
    const key = `${dictionary}\n${path}`;
    if (!currentDictionaryMedia.has(key)) {
        const extension = path.split('.').pop();
        currentDictionaryMedia.set(key, {
            dictionary,
            path,
            filename: `hoshi_dict_${currentDictionaryMedia.size}.${extension}`,
        });
    }
    return currentDictionaryMedia.get(key).filename;
}

function getDictionaryMediaUrl(dictionary, path) {
    if (window.dictionaryMediaRequestEndpoint) {
        return `${window.dictionaryMediaRequestEndpoint}?dictionary=${encodeURIComponent(dictionary)}&path=${encodeURIComponent(path)}`;
    }
    return `image://?dictionary=${encodeURIComponent(dictionary)}&path=${encodeURIComponent(path)}`;
}

function observeDictionaryMedia(target, load) {
    if (typeof IntersectionObserver !== 'function') {
        load();
        return;
    }
    if (!dictionaryMediaObserver) {
        dictionaryMediaObserver = new IntersectionObserver((entries, observer) => {
            for (const entry of entries) {
                if (!entry.isIntersecting) continue;
                observer.unobserve(entry.target);
                const fn = entry.target._loadDictionaryMedia;
                delete entry.target._loadDictionaryMedia;
                fn?.();
            }
        }, { root: null, rootMargin: '200px' });
    }
    target._loadDictionaryMedia = load;
    dictionaryMediaObserver.observe(target);
}

function resetDictionaryMediaObserver() {
    dictionaryMediaObserver?.disconnect();
    dictionaryMediaObserver = null;
}

function observePendingDictionaryMedia(root) {
    root.querySelectorAll?.('.gloss-image-container').forEach(target => {
        const fn = target._loadDictionaryMedia;
        if (fn) {
            observeDictionaryMedia(target, fn);
        }
    });
}

function applyDictionaryImageContainerFixes(imageContainer) {
    if (window.disablePopupImageViewportMaxHeight) {
        imageContainer.style.maxHeight = 'none';
    }
}

function setStructuredContentElementStyle(element, style) {
    for (const [property, value] of Object.entries(style)) {
        if ((property === 'marginTop' || property === 'marginLeft' || property === 'marginRight' || property === 'marginBottom') && typeof value === 'number') {
            element.style[property] = `${value}em`;
        } else {
            element.style[property] = value;
        }
    }
}

const COMPACT_GLOSSARIES_ANKI = `.yomitan-glossary ul[data-sc-content="glossary"] > li:not(:first-child)::before, .yomitan-glossary .glossary-list > li:not(:first-child)::before { white-space: pre-wrap; content: " | "; display: inline; color: rgb(119, 119, 119); }
.yomitan-glossary ul[data-sc-content="glossary"] > li, .yomitan-glossary .glossary-list > li { display: inline; }
.yomitan-glossary ul[data-sc-content="glossary"], .yomitan-glossary .glossary-list { display: inline; list-style: none; padding-left: 0px; }`;

// the following two should roughly match the glossary format of yomitan and keep compatibility with notetypes like lapis
// 23.01.2026: this still has some differences
// 24.01.2026: should be a bit closer now
// 25.01.2026: fixed jmdict
// 19.02.2026: fixed jmdict legacy
// 24.03.2026: fixed compact glossaries for jmdict legacy
// Media filenames are assigned during rendering. Cache only for this export.
const COMPACT_EXPORT_KEEP_GLOSS_SC_TAGS = new Set(['table', 'thead', 'tfoot', 'th', 'td']);

function dictionaryReferencedGlossScClasses(dictName, cache) {
    if (cache?.glossScClasses?.has(dictName)) return cache.glossScClasses.get(dictName);
    const css = window.dictionaryStyles?.[dictName] ?? '';
    const cached = referencedGlossScCache.get(dictName);
    if (cached && cached.rawCss === css) {
        cache?.glossScClasses?.set(dictName, cached.classes);
        return cached.classes;
    }
    const classes = new Set();
    const pattern = /\.gloss-sc-([a-z0-9-]+)/gi;
    let match;
    while ((match = pattern.exec(css)) !== null) {
        classes.add(match[1].toLowerCase());
    }
    if (referencedGlossScCache.size >= 32) referencedGlossScCache.clear();
    referencedGlossScCache.set(dictName, { rawCss: css, classes });
    cache?.glossScClasses?.set(dictName, classes);
    return classes;
}

function ankiDefinitionBody(g, cache, exportOptions = null) {
    if (cache?.bodies.has(g)) return cache.bodies.get(g);
    const temp = document.createElement('div');
    const options = exportOptions?.compact
        ? { compact: true, referencedGlossSc: dictionaryReferencedGlossScClasses(g.dictionary, cache) }
        : null;
    try {
        renderStructuredContent(temp, JSON.parse(g.content), null, g.dictionary, true, null, options);
    } catch {
        renderStructuredContent(temp, g.content, null, g.dictionary, true, null, options);
    }
    const html = applyTableStyles(temp.innerHTML);
    cache?.bodies.set(g, html);
    return html;
}

function ankiScopedCss(css, dictionary, cache) {
    if (cache?.styles.has(dictionary)) return cache.styles.get(dictionary);
    const scoped = constructDictCss(css, dictionary);
    cache?.styles.set(dictionary, scoped);
    return scoped;
}

function ankiParsedScopedCss(css, dictionary, cache) {
    if (cache?.parsedStyles?.has(dictionary)) return cache.parsedStyles.get(dictionary);
    const scoped = ankiScopedCss(css, dictionary, cache);
    if (!scoped) {
        cache?.parsedStyles?.set(dictionary, []);
        return [];
    }
    const cached = parsedDictCssCache.get(dictionary);
    const parsed = (cached && cached.rawCss === css && cached.serialized === scoped)
        ? cached.nodes
        : parseScopedCssNodes(scoped, null, false);
    cache?.parsedStyles?.set(dictionary, parsed);
    return parsed;
}

function ankiDefinitionCss(css, dictionary, cache, fragmentHtml = null) {
    if (!css) return '';
    if (fragmentHtml != null) {
        const parsed = ankiParsedScopedCss(css, dictionary, cache);
        return serializeScopedCssNodes(parsed, collectScClassesFromHtml(fragmentHtml));
    }
    if (cache?.formatted.has(dictionary)) return cache.formatted.get(dictionary);
    const formatted = ankiScopedCss(css, dictionary, cache);
    cache?.formatted.set(dictionary, formatted);
    return formatted;
}

function constructSingleGlossaryHtml(entryIndex, onlyDictionary = null, cache = null, exportOptions = null) {
    if (!window.lookupEntries || entryIndex >= window.lookupEntries.length) {
        return {};
    }

    const entry = window.lookupEntries[entryIndex];
    const buckets = new Map();

    entry.glossaries.forEach(g => {
        const dictName = g.dictionary;
        if (onlyDictionary && dictName !== onlyDictionary) return;
        let bucket = buckets.get(dictName);
        const isFirstForDict = !bucket;
        if (!bucket) {
            bucket = { items: '', prevTags: null };
            buckets.set(dictName, bucket);
        }

        const content = ankiDefinitionBody(g, cache, exportOptions);
        const parsedTags = parseTags(g.definitionTags).filter(tag => !NUMERIC_TAG.test(tag));
        const posTags = [...new Set(parsedTags.filter(isPartOfSpeech))].sort();
        const currentTags = JSON.stringify(posTags);
        const filteredTags = parsedTags.filter(tag => !isPartOfSpeech(tag) || !(bucket.prevTags !== null && bucket.prevTags === currentTags));
        const tags = filteredTags.length > 0 ? filteredTags.join(', ') : '';
        let label = '';
        if (isFirstForDict) {
            label = tags ? `(${tags}, ${dictName})` : `(${dictName})`;
        } else {
            label = tags ? `(${tags})` : '';
        }
        bucket.items += `<li data-dictionary="${escapeHtml(dictName)}"><i>${escapeHtml(label)}</i> <span>${content}</span></li>`;
        bucket.prevTags = currentTags;
    });

    const glossaries = Object.create(null);
    for (const [dictName, bucket] of buckets.entries()) {
        let html = `<div style="text-align: left;" class="yomitan-glossary"><ol>${bucket.items}</ol>`;
        const css = window.dictionaryStyles?.[dictName] ?? '';
        if (css) {
            const formatted = ankiDefinitionCss(css, dictName, cache, bucket.items);
            if (formatted) html += `<style>${escapeStyleContent(formatted)}</style>`;
        }
        if (window.compactGlossariesAnki) {
            html += `<style>${COMPACT_GLOSSARIES_ANKI}</style>`;
        }
        html += `</div>`;
        glossaries[dictName] = html;
    }
    return glossaries;
}

function constructGlossaryHtml(entryIndex, cache = null, exportOptions = null, excludeDictionary = null) {
    if (!window.lookupEntries || entryIndex >= window.lookupEntries.length) {
        return null;
    }

    const entry = window.lookupEntries[entryIndex];
    let glossaryItems = '';
    const styles = {};
    const htmlByDict = {};
    let lastDict = '';
    let prevTags = null;
    let index = 0;

    entry.glossaries.forEach(g => {
        const dictName = g.dictionary;
        if (window.excludedDictionaries?.includes(dictName) || (excludeDictionary && dictName === excludeDictionary)) {
            return;
        }

        const content = ankiDefinitionBody(g, cache, exportOptions);
        index++;
        let label = '';
        const parsedTags = parseTags(g.definitionTags).filter(tag => !NUMERIC_TAG.test(tag));
        const posTags = [...new Set(parsedTags.filter(isPartOfSpeech))].sort();
        const currentTags = JSON.stringify(posTags);
        const filteredTags = parsedTags.filter(tag => !isPartOfSpeech(tag) || !(prevTags !== null && prevTags === currentTags));
        const tags = filteredTags.length > 0 ? filteredTags.join(', ') : '';
        if (dictName !== lastDict) {
            index = 1;
            lastDict = dictName;
            label = tags ? `(${index}, ${tags}, ${dictName})` : `(${index}, ${dictName})`
        }
        else {
            label = tags ? `(${index}, ${tags})` : `(${index})`
        }

        const itemHtml = `<li data-dictionary="${escapeHtml(dictName)}"><i>${escapeHtml(label)}</i> <span>${content}</span></li>`;
        glossaryItems += itemHtml;
        htmlByDict[dictName] = (htmlByDict[dictName] || '') + itemHtml;
        prevTags = currentTags;

        const css = window.dictionaryStyles?.[dictName];
        if (css && !styles[dictName]) {
            styles[dictName] = css;
        }
    });

    if (excludeDictionary && !glossaryItems) {
        return '';
    }

    let result = '<div style="text-align: left;" class="yomitan-glossary"><ol>';
    result += glossaryItems;
    result += '</ol>';

    for (const [dictName, css] of Object.entries(styles)) {
        const formatted = ankiDefinitionCss(css, dictName, cache, htmlByDict[dictName]);
        if (formatted) result += `<style>${escapeStyleContent(formatted)}</style>`;
    }
    if (window.compactGlossariesAnki) {
        result += `<style>${COMPACT_GLOSSARIES_ANKI}</style>`;
    }
    result += '</div>';
    return result;
}

function constructFrequencyHtml(frequencies) {
    if (!frequencies || frequencies.length === 0) {
        return '';
    }

    let result = '<ul style="text-align: left;">';
    frequencies.forEach(freqGroup => {
        if (!freqGroup?.frequencies?.length) {
            return;
        }
        const dictName = freqGroup.dictionary || '';
        freqGroup.frequencies.forEach(freq => {
            result += `<li>${dictName}: ${freq.displayValue || freq.value}</li>`;
        });
    });
    result += '</ul>';
    return result;
}

function constructPitchPositionHtml(pitches) {
    if (!pitches?.length) {
        return '';
    }

    let result = '<ol>';
    pitches.forEach(pitchGroup => {
        (pitchGroup.pitches || []).forEach(accent => {
            const downsteps = typeof accent.position === 'string'
                ? getDownstepPositions(accent.position)
                : accent.position;
            result += `<li><span style="display:inline;"><span>[</span><span>${downsteps}</span><span>]</span></span></li>`;
        });
    });
    result += '</ol>';
    return result;
}

function constructPitchCategories(pitches, reading, rules) {
    if (!pitches?.length) {
        return '';
    }

    const verbOrAdj = isVerbOrAdjective(rules);
    const categories = [];
    pitches.forEach(pitchGroup => {
        (pitchGroup.pitches || []).forEach(accent => {
            const category = getPitchCategory(reading, accent.position, verbOrAdj);
            if (category && !categories.includes(category)) {
                categories.push(category);
            }
        });
    });
    return categories.join(',');
}

function constructPhoneticTranscriptionsHtml(pitches) {
    if (!pitches?.length) {
        return '';
    }

    const items = [];
    pitches.forEach(pitchGroup => {
        pitchGroup.transcriptions?.forEach(transcription => {
            if (!transcription) return;
            items.push(`<li class="pronunciation" data-pronunciation-type="phonetic-transcription">${escapeHtml(transcription)}</li>`);
        });
    });

    if (!items.length) {
        return '';
    }
    return `<ul>${items.join('')}</ul>`;
}

function constructPitchAccentGraphsHtml(pitches, reading, firstOnly = false) {
    const positions = [];
    const seen = new Set();
    const morae = getKanaMorae(reading || '');
    (pitches || []).forEach((group) => (group?.pitches || []).forEach((accent) => {
        const position = accent?.position;
        if (typeof position !== 'string' && (!Number.isInteger(position) || position < 0)) return;
        if (typeof position === 'string' && !/^[HL]+$/.test(position)) return;
        const pattern = pitchPattern(position, morae.length);
        if (window.deduplicatePitchAccents && seen.has(pattern)) return;
        seen.add(pattern);
        positions.push(position);
    }));
    const selected = firstOnly ? positions.slice(0, 1) : positions;
    if (!morae.length || !selected.length) return '';
    const graphs = selected.map((downstep) => createPronunciationGraphHtml(morae, downstep));
    if (graphs.length === 1) return graphs[0];
    return `<ol>${graphs.map((graph) => `<li>${graph}</li>`).join('')}</ol>`;
}

function createPronunciationGraphHtml(morae, downstep) {
    const points = [];
    const dots = [];
    morae.forEach((_, index) => {
        const high = isMoraPitchHigh(index, downstep);
        const highNext = isMoraPitchHigh(index + 1, downstep);
        const x = index * 50 + 25;
        const y = high ? 25 : 75;
        points.push(`${x} ${y}`);
        dots.push(high && !highNext
            ? `<circle style="fill:none;stroke-width:5;stroke:currentColor;" cx="${x}" cy="${y}" r="15"/><circle style="fill:currentColor;" cx="${x}" cy="${y}" r="5"/>`
            : `<circle style="stroke-width:5;fill:currentColor;stroke:currentColor;" cx="${x}" cy="${y}" r="15"/>`);
    });
    const tailX = morae.length * 50 + 25;
    const tailY = isMoraPitchHigh(morae.length, downstep) ? 25 : 75;
    const last = points[points.length - 1];
    return `<svg xmlns="http://www.w3.org/2000/svg" style="display:inline-block;vertical-align:middle;height:1.5em;" focusable="false" viewBox="0 0 ${50 * (morae.length + 1)} 100" data-downstep="${downstep}"><path style="fill:none;stroke-width:5;stroke:currentColor;" d="M${points.join(' L')}"/><path style="fill:none;stroke-width:5;stroke:currentColor;stroke-dasharray:5 5;" d="M${last} L${tailX} ${tailY}"/>${dots.join('')}<path style="fill:none;stroke-width:5;stroke:currentColor;" d="M0 13 L15 -13 L-15 -13 Z" transform="translate(${tailX},${tailY})"/></svg>`;
}

// https://github.com/yomidevs/yomitan/blob/d810b2f0842536d24ab82b6cd75d00841710e57b/ext/js/display/structured-content-generator.js#L64
function createDefinitionImage(data, dictionary, exporting = false) {
    const {
        path,
        width = 100,
        height = 100,
        preferredWidth,
        preferredHeight,
        title,
        pixelated,
        imageRendering,
        appearance,
        background,
        collapsed,
        collapsible,
        verticalAlign,
        border,
        borderRadius,
        sizeUnits,
        data: nodeData,
    } = data;

    const hasPreferredWidth = (typeof preferredWidth === 'number');
    const hasPreferredHeight = (typeof preferredHeight === 'number');
    const hasDimensions = (hasPreferredWidth || hasPreferredHeight || typeof data.width === 'number' || typeof data.height === 'number');
    const invAspectRatio = (
                            hasPreferredWidth && hasPreferredHeight ?
                            preferredHeight / preferredWidth :
                            height / width
                            );
    const usedWidth = (
                       hasPreferredWidth ?
                       preferredWidth :
                       (hasPreferredHeight ? preferredHeight / invAspectRatio : width)
                       );

    const node = document.createElement(exporting ? 'span' : 'a');
    node.classList.add('gloss-image-link');
    if (!exporting) {
        node.target = '_blank';
        node.rel = 'noreferrer noopener';
    }

    const imageContainer = document.createElement('span');
    imageContainer.classList.add('gloss-image-container');
    node.appendChild(imageContainer);

    const aspectRatioSizer = document.createElement('span');
    aspectRatioSizer.classList.add('gloss-image-sizer');
    imageContainer.appendChild(aspectRatioSizer);

    const imageBackground = document.createElement('span');
    imageBackground.classList.add('gloss-image-background');
    imageContainer.appendChild(imageBackground);

    const overlay = document.createElement('span');
    overlay.classList.add('gloss-image-container-overlay');
    imageContainer.appendChild(overlay);

    node.dataset.path = path;
    node.dataset.dictionary = dictionary;
    node.dataset.hasAspectRatio = 'true';
    node.dataset.imageRendering = typeof imageRendering === 'string' ? imageRendering : (pixelated ? 'pixelated' : 'auto');
    node.dataset.appearance = typeof appearance === 'string' ? appearance : 'auto';
    node.dataset.background = typeof background === 'boolean' ? `${background}` : 'true';
    node.dataset.collapsed = typeof collapsed === 'boolean' ? `${collapsed}` : 'false';
    node.dataset.collapsible = typeof collapsible === 'boolean' ? `${collapsible}` : 'true';
    if (typeof verticalAlign === 'string') {
        node.dataset.verticalAlign = verticalAlign;
    }
    if (typeof sizeUnits === 'string') {
        node.dataset.sizeUnits = sizeUnits;
    }

    aspectRatioSizer.style.paddingTop = `${invAspectRatio * 100}%`;

    if (typeof border === 'string') { imageContainer.style.border = border; }
    if (typeof borderRadius === 'string') { imageContainer.style.borderRadius = borderRadius; }
    imageContainer.style.width = `${usedWidth}em`;
    applyDictionaryImageContainerFixes(imageContainer);
    if (typeof title === 'string') {
        imageContainer.title = title;
    }

    if (!exporting) {
        const imageUrl = getDictionaryMediaUrl(dictionary, path);
        if (shouldRenderDefinitionImageToCanvas(path, appearance, usedWidth, invAspectRatio)) {
            const canvas = createDefinitionImageCanvas(imageUrl, nodeData?.alt || title || '', (canvas, sourceImage) => {
                renderDefinitionImageToCanvas(canvas, sourceImage, usedWidth, invAspectRatio, appearance);
            });
            imageContainer.appendChild(canvas);
            observeDictionaryMedia(imageContainer, () => canvas.loadDictionaryMedia?.());
        } else {
            const img = document.createElement('img');
            img.classList.add('gloss-image');
            img.alt = nodeData?.alt || title || '';
            if (!hasDimensions) {
                img.addEventListener('load', () => {
                    const imageWidth = Math.min(img.naturalWidth, window.innerWidth - 20);
                    imageContainer.style.width = `${imageWidth}px`;
                    aspectRatioSizer.style.paddingTop = `${(img.naturalHeight / img.naturalWidth) * 100}%`;
                    applyDictionaryImageContainerFixes(imageContainer);
                }, {once: true});
            } else if (!hasPreferredWidth && !hasPreferredHeight && sizeUnits === 'em') {
                img.addEventListener('load', () => {
                    const aspectRatio = img.naturalHeight / img.naturalWidth;
                    const widthEm = typeof data.width === 'number' ? data.width : data.height / aspectRatio;
                    imageContainer.style.width = `${widthEm}em`;
                    aspectRatioSizer.style.paddingTop = `${aspectRatio * 100}%`;
                    applyDictionaryImageContainerFixes(imageContainer);
                }, {once: true});
            }
            imageContainer.appendChild(img);
            observeDictionaryMedia(imageContainer, () => {
                img.src = imageUrl;
            });
        }
    } else {
        const alt = nodeData?.alt || title || '';
        const filename = getMediaFilename(dictionary, path);
        const image = document.createElement('img');
        image.classList.add('gloss-image');
        image.alt = alt;
        image.src = filename;
        if (sizeUnits === 'em') {
            const emSize = 14;
            const scaleFactor = 2 * window.devicePixelRatio;
            image.width = usedWidth * emSize * scaleFactor;
        } else {
            image.width = usedWidth;
        }
        image.height = image.width * invAspectRatio;
        applyImageStyles(node, imageContainer, aspectRatioSizer, imageBackground, image, filename, appearance, sizeUnits === 'em');
        imageContainer.appendChild(image);
    }
    return node;
}

// ai slop
function shouldRenderDefinitionImageToCanvas(path, appearance, usedWidth, invAspectRatio) {
    return /\.svg$/i.test(path) && appearance === 'monochrome' && usedWidth <= 4 && (usedWidth * invAspectRatio) <= 4;
}

function createDefinitionImageCanvas(imageUrl, alt, onLoad) {
    const canvas = document.createElement('canvas');
    canvas.classList.add('gloss-image');
    canvas.setAttribute('role', 'img');
    canvas.setAttribute('aria-label', alt);

    const sourceImage = new Image();
    sourceImage.addEventListener('load', () => {
        onLoad(canvas, sourceImage);
    }, {once: true});
    canvas.loadDictionaryMedia = () => {
        sourceImage.src = imageUrl;
    };

    return canvas;
}

function renderDefinitionImageToCanvas(canvas, image, usedWidth, invAspectRatio, appearance) {
    canvas.hoshiRedraw = () => renderDefinitionImageToCanvas(canvas, image, usedWidth, invAspectRatio, appearance);
    const emSize = Number.parseFloat(getComputedStyle(document.documentElement).fontSize);
    const scaleFactor = Math.ceil(window.devicePixelRatio * 2);
    const pixelWidth = Math.round(usedWidth * emSize * scaleFactor);
    const pixelHeight = Math.round(usedWidth * emSize * invAspectRatio * scaleFactor);
    const maxCanvasSize = 128;
    const scale = Math.min(
                           1,
                           maxCanvasSize / Math.max(pixelWidth, pixelHeight),
                           Math.sqrt((maxCanvasSize * maxCanvasSize) / (pixelWidth * pixelHeight))
                           );

    canvas.style.width = '100%';
    canvas.style.height = '100%';
    canvas.width = Math.round(pixelWidth * scale);
    canvas.height = Math.round(pixelHeight * scale);

    const context = canvas.getContext('2d');
    if (!context) {
        return;
    }

    context.clearRect(0, 0, canvas.width, canvas.height);
    context.drawImage(image, 0, 0, canvas.width, canvas.height);

    if (appearance === 'monochrome') {
        context.globalCompositeOperation = 'source-in';
        context.fillStyle = getComputedStyle(canvas).getPropertyValue('--text-color').trim()
            || getComputedStyle(document.body).getPropertyValue('--text-color').trim() || '#000000';
        context.fillRect(0, 0, canvas.width, canvas.height);
        context.globalCompositeOperation = 'source-over';
    }
}

// https://github.com/yomidevs/yomitan/blob/c0abb9e98a15aeb6b6f8f6e2d91fe5e54240b54a/ext/js/data/anki-note-data-creator.js#L177-L221
function getFrequencyHarmonicRank(frequencies) {
    if (!frequencies || frequencies.length === 0) {
        return DEFAULT_HARMONIC_RANK;
    }

    const values = [];
    const seenDictionaries = new Set();
    frequencies.forEach(freqGroup => {
        const dictionary = freqGroup?.dictionary;
        if (dictionary && seenDictionaries.has(dictionary)) {
            return;
        }
        if (dictionary) {
            seenDictionaries.add(dictionary);
        }

        const firstFreq = freqGroup?.frequencies?.[0];
        if (!firstFreq) {
            return;
        }

        const displayValue = firstFreq.displayValue;
        if (displayValue != null) {
            const match = String(displayValue).match(/^\d+/);
            if (match) {
                const parsed = Number.parseInt(match[0], 10);
                if (parsed > 0) {
                    values.push(parsed);
                    return;
                }
            }
        }

        const val = firstFreq.value;
        if (val && val > 0) {
            values.push(val);
        }
    });

    if (values.length === 0) {
        return DEFAULT_HARMONIC_RANK;
    }

    const sumOfReciprocals = values.reduce((sum, val) => sum + (1 / val), 0);
    return String(Math.floor(values.length / sumOfReciprocals));
}

function parseGlossaryContent(content) {
    try { return JSON.parse(content); } catch { return content; }
}

function senseNode(root, path) {
    let node = root;
    for (const index of path) {
        node = index === -1 ? node?.content : Array.isArray(node) ? node[index] : undefined;
        if (node == null) break;
    }
    return node;
}

function attachSenseButton(container, sense, context) {
    const { entryIdx, item } = context;
    const senseId = sense.sessionSenseId;
    container.dataset.senseId = senseId;
    const button = el('button', { type: 'button', className: 'sense-select-btn', textContent: String(sense.displayIndex) });
    button.dataset.entryIndex = String(entryIdx);
    button.dataset.senseId = senseId;
    button.setAttribute('aria-pressed', 'false');
    button.addEventListener('click', event => {
        event.preventDefault();
        event.stopPropagation();
        const previous = selectedSenses[entryIdx];
        previous?.container.classList.toggle('sense-selected', false);
        previous?.button.setAttribute('aria-pressed', 'false');
        if (previous?.senseId === senseId) {
            delete selectedSenses[entryIdx];
        } else {
            window.hoshiSelection?.clearSelection?.();
            window.getSelection?.()?.removeAllRanges?.();
            selectedSenses[entryIdx] = {
                dictName: item.dictionary, glossaryIndex: item.glossaryIndex, definitionTags: item.definitionTags,
                senseId, nodePath: sense.nodePath, container, button,
            };
            container.classList.add('sense-selected');
            button.setAttribute('aria-pressed', 'true');
        }
        if (window.usesSelectedSense) {
            const buttons = container.closest('.glossary-group')?.parentElement?.querySelector('.header-buttons');
            if (buttons) refreshAnkiDuplicateStates(entryIdx, buttons);
        }
    });
    container.appendChild(button);
    if (context.sectionState) {
        context.sectionState.anchors.push({
            entryIdx,
            glossaryIndex: item.glossaryIndex,
            sessionSenseId: senseId,
            displayIndex: sense.displayIndex,
            container,
            button,
            partOfSpeech: sense.partOfSpeech ?? null,
            summaryText: sense.summaryText ?? '',
            definitionTags: item.definitionTags ?? '',
        });
    }
}

const SENSE_NAV_EXCLUDED_CLASSES = new Set([
    'ld-exlist', 'ld-ex', 'ld-excn', 'ld-corpexa-corpus', 'ld-crossref', 'ld-thesref', 'ld-phrventry',
    'exmplgrp', 'exmplunit', 'exmpl', 'exmpl-start',
    'opv-example', 'opv-derivatives', 'opv-note', 'opv-sense-meta',
    'oald-ex-en', 'oald-ex-zh', 'oald-panel', 'oald-def-num',
    'mw-vi', 'mw-vis', 'mw-vis_w', 'mw-ex-sent',
    'examples', 'example-sentence', 'xref', 'synonyms', 'collocations', 'forms', 'attribution',
    'sense-select-btn',
]);
const SENSE_NAV_CJK_RE = /[\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]/;

function senseNavScClasses(element) {
    if (!element || element.nodeType !== 1) return [];
    const sc = element.getAttribute?.('data-sc-class') || element.dataset?.scClass || '';
    const raw = sc ? sc.split(/\s+/).filter(Boolean) : [];
    const cls = typeof element.className === 'string' && element.className
        ? element.className.split(/\s+/).filter(Boolean)
        : [];
    return cls.length ? raw.concat(cls) : raw;
}

function senseNavHasAnyClass(element, targets) {
    const classes = senseNavScClasses(element);
    for (const c of classes) {
        if (targets.has(c)) return true;
    }
    return false;
}

function senseNavCleanText(raw) {
    return String(raw || '')
        .replace(/[\u00A0\s]+/g, ' ')
        .replace(/^[♦◆•·:\-—–\s]+/, '')
        .replace(/\s+([,.;:!?）)】」』])/g, '$1')
        .trim();
}

function senseNavTextOf(node, extraExcluded = null) {
    if (!node) return '';
    if (node.nodeType === 3) return node.textContent || '';
    if (node.nodeType !== 1) return '';
    const classes = senseNavScClasses(node);
    for (const c of classes) {
        if (SENSE_NAV_EXCLUDED_CLASSES.has(c) || c.startsWith('ld-panel-') || extraExcluded?.has(c)) {
            return '';
        }
    }
    if (!node.childNodes?.length) return node.textContent || '';
    let out = '';
    for (const child of node.childNodes) {
        const piece = senseNavTextOf(child, extraExcluded);
        if (piece) out += (out && !/\s$/.test(out) && !/^\s/.test(piece) ? ' ' : '') + piece;
    }
    return out;
}

function senseNavFindFirst(root, targetSet, extraExcluded = null, maxDepth = 16) {
    if (!root || maxDepth < 0) return null;
    const queue = [{ node: root, depth: 0 }];
    while (queue.length) {
        const { node, depth } = queue.shift();
        if (!node || node.nodeType !== 1 || depth > maxDepth) continue;
        if (node !== root) {
            const classes = senseNavScClasses(node);
            let skip = false;
            for (const c of classes) {
                if (SENSE_NAV_EXCLUDED_CLASSES.has(c) || c.startsWith('ld-panel-') || extraExcluded?.has(c)) {
                    skip = true;
                    break;
                }
            }
            if (skip) continue;
            for (const c of classes) {
                if (targetSet.has(c)) return node;
            }
        }
        const children = node.children || node.childNodes || [];
        for (const child of children) {
            if (child?.nodeType === 1) queue.push({ node: child, depth: depth + 1 });
        }
    }
    return null;
}

function senseNavFindDirectOrShallow(root, targetSet, stopClasses, maxDepth = 4) {
    if (!root) return null;
    const queue = [{ node: root, depth: 0 }];
    while (queue.length) {
        const { node, depth } = queue.shift();
        if (!node || node.nodeType !== 1 || depth > maxDepth) continue;
        if (node !== root) {
            const classes = senseNavScClasses(node);
            for (const c of classes) {
                if (targetSet.has(c)) return node;
            }
            let stop = false;
            for (const c of classes) {
                if (stopClasses.has(c) || SENSE_NAV_EXCLUDED_CLASSES.has(c)) {
                    stop = true;
                    break;
                }
            }
            if (stop) continue;
        }
        const children = node.children || node.childNodes || [];
        for (const child of children) {
            if (child?.nodeType === 1) queue.push({ node: child, depth: depth + 1 });
        }
    }
    return null;
}

function senseNavSplitSignpost(raw) {
    const cleaned = senseNavCleanText(raw);
    if (!cleaned) return { en: '', zh: '' };
    const cjkIdx = cleaned.search(SENSE_NAV_CJK_RE);
    if (cjkIdx < 0) return { en: cleaned, zh: '' };
    const enPart = senseNavCleanText(cleaned.slice(0, cjkIdx));
    const zhPart = senseNavCleanText(cleaned.slice(cjkIdx));
    return { en: enPart, zh: zhPart };
}

function senseNavTrimEnglish(raw) {
    const text = senseNavCleanText(raw).replace(/^:\s*/, '');
    if (!text) return '';
    return text.length > 140 ? `${text.slice(0, 139).trimEnd()}…` : text;
}

function senseNavNormalizeGroup(rawPos, flags = {}) {
    if (flags.isIdiom) return { key: 'idiom', label: 'idiom' };
    if (flags.isPhrasal) return { key: 'phrasal', label: 'phr.v.' };
    const text = senseNavCleanText(rawPos);
    if (!text) return null;
    if (/\b(?:phrasal[\s-]*v(?:erb)?|v_phr|phr\.?\s*v)\b/i.test(text)) return { key: 'phrasal', label: 'phr.v.' };
    if (/\b(?:idiom|idm|phrase)\b/i.test(text)) return { key: 'idiom', label: 'idiom' };
    if (/\b(?:verb|vb|vt|vi|v-t|v-i|v-erg|v-recip|v-link|v)\b/i.test(text)) return { key: 'verb', label: 'v.' };
    if (/\b(?:noun|n-count|n-uncount|n-var|n-sing|n-plural|n-mass|n-in-names|n-proper|n)\b/i.test(text)) return { key: 'noun', label: 'n.' };
    if (/\b(?:adjective|adj-graded|adj)\b/i.test(text)) return { key: 'adj', label: 'adj.' };
    if (/\b(?:adverb|adv)\b/i.test(text)) return { key: 'adv', label: 'adv.' };
    if (/\b(?:preposition|prep|conjunction|conj|pronoun|pron|determiner|det|interjection|interj|excl|exclamation|auxiliary|modal)\b/i.test(text)) {
        return { key: 'other', label: 'other' };
    }
    return null;
}

function senseNavExtractAncestorMeta(container, boundary, fallbackPos = '', boundaryPosCache = null) {
    let posText = '';
    let posScopeSealed = false;
    let inheritedSignpost = '';
    let phraseTitle = '';
    let isIdiom = false;
    let isPhrasal = false;
    const ownClasses = new Set(senseNavScClasses(container));
    if (ownClasses.has('idmgrp') || ownClasses.has('opv-idiom-entry') || ownClasses.has('oald-idiom')) {
        isIdiom = true;
    }
    if (ownClasses.has('ld-phrvb')) {
        isPhrasal = true;
    }
    const stopWithinScope = new Set([
        'ld-sense', 'ld-subsense', 'ld-entry', 'sensecat', 'gramcat',
        'mw-sense', 'mw-entry', 'oald-entry', 'oald-sense', 'datablk', 'ol', 'ul', 'li',
    ]);
    let branch = container;
    let node = container?.parentElement || null;
    let steps = 0;
    while (node && node !== boundary && steps < 20) {
        steps++;
        const classes = senseNavScClasses(node);
        const classSet = new Set(classes);
        if (!phraseTitle && classSet.has('mw-dro')) {
            // Unabridged alternates mw-drp headings and definition blocks. MWALD
            // nests mw-dre inside mw-dro_line. Never borrow the next heading.
            for (const sibling of node.children) {
                if (sibling === branch) break;
                const tags = senseNavScClasses(sibling);
                if (tags.includes('mw-drp') || tags.includes('mw-dre')) {
                    phraseTitle = senseNavCleanText(senseNavTextOf(sibling));
                } else if (tags.includes('mw-dro_line')) {
                    const title = senseNavFindFirst(sibling, new Set(['mw-dre']), null, 2);
                    phraseTitle = senseNavCleanText(senseNavTextOf(title));
                }
            }
        }
        if (!phraseTitle && classSet.has('ld-entry')) {
            const title = senseNavFindDirectOrShallow(node, new Set(['ld-hwd']), stopWithinScope, 3);
            const text = senseNavCleanText(senseNavTextOf(title));
            if (text.includes(' ')) phraseTitle = text;
        }
        if (classSet.has('ld-sense')) {
            if (!inheritedSignpost) {
                const sp = senseNavFindDirectOrShallow(node, new Set(['ld-signpost']), new Set(['ld-subsense']), 2);
                if (sp) inheritedSignpost = senseNavCleanText(senseNavTextOf(sp));
            }
            if (!phraseTitle) {
                const hwd = senseNavFindDirectOrShallow(node, new Set(['ld-refhwd', 'ld-phr', 'ld-lexunit']), new Set(['ld-subsense', 'ld-senselist']), 2);
                if (hwd) phraseTitle = senseNavCleanText(senseNavTextOf(hwd));
            }
            if (!posText) {
                const sensePos = senseNavFindDirectOrShallow(node, new Set(['ld-pos']), new Set(['ld-subsense', 'ld-senselist']), 2);
                if (sensePos) posText = senseNavCleanText(senseNavTextOf(sensePos));
            }
        }
        if (classSet.has('idmgrp') || classSet.has('opv-idiom-entry') || classSet.has('oald-idiom')) {
            isIdiom = true;
            if (!phraseTitle) {
                const hw = senseNavFindDirectOrShallow(node, new Set(['idm', 'hw', 'hwblk', 'oald-idiom-title', 'opv-phrase']), stopWithinScope, 3);
                if (hw) phraseTitle = senseNavCleanText(senseNavTextOf(hw));
            }
        }
        if (classSet.has('subentry') || classSet.has('ld-phrvb') || classSet.has('ld-phrase') || classSet.has('opv-phrase-entry')) {
            if (!phraseTitle) {
                const hw = senseNavFindDirectOrShallow(node, new Set(['hwblk', 'hw', 'ld-refhwd', 'ld-phr', 'ld-phrvb-head', 'ld-lexunit', 'opv-phrase']), stopWithinScope, 3);
                if (hw) phraseTitle = senseNavCleanText(senseNavTextOf(hw));
            }
            if (classSet.has('ld-phrvb')) isPhrasal = true;
        }
        if (!posText && !posScopeSealed && (classSet.has('ld-entry') || classSet.has('gramcat') || classSet.has('mw-entry') || classSet.has('oald-entry'))) {
            const posEl = senseNavFindDirectOrShallow(node, new Set(['ld-pos', 'posp', 'mw-fl', 'oald-pos']), stopWithinScope, 4);
            if (posEl) posText = senseNavCleanText(senseNavTextOf(posEl));
            posScopeSealed = true;
        }
        if (!posText && !posScopeSealed && !fallbackPos && node.parentElement === boundary) {
            if (boundaryPosCache?.has(node)) {
                posText = boundaryPosCache.get(node);
            } else {
                const posEl = senseNavFindDirectOrShallow(node, new Set(['mw-fl', 'ld-pos', 'posp', 'oald-pos']), stopWithinScope, 4);
                const resolved = posEl ? senseNavCleanText(senseNavTextOf(posEl)) : '';
                boundaryPosCache?.set(node, resolved);
                if (resolved) posText = resolved;
            }
        }
        branch = node;
        node = node.parentElement;
    }
    return { posText, inheritedSignpost, phraseTitle, isIdiom, isPhrasal };
}

function buildSenseNavEntry(anchor, dictWrapper, boundaryPosCache = null) {
    const container = anchor.container;
    const ancestorMeta = senseNavExtractAncestorMeta(container, dictWrapper, anchor.partOfSpeech || '', boundaryPosCache);
    let phraseTitle = ancestorMeta.phraseTitle;
    let isIdiom = ancestorMeta.isIdiom;
    let isPhrasal = ancestorMeta.isPhrasal;

    // 1. Phrase / idiom title inside sense container (OALD idioms, OPV phrases, LDOCE phrases).
    const idiomEl = senseNavFindFirst(container, new Set(['oald-idiom-title', 'idm']), null, 6);
    if (idiomEl) {
        isIdiom = true;
        phraseTitle = senseNavCleanText(senseNavTextOf(idiomEl));
    }
    if (!phraseTitle) {
        const phrEl = senseNavFindFirst(container, new Set(['opv-phrase', 'ld-refhwd', 'ld-phr', 'ld-phrvb-head', 'ld-lexunit']), new Set(['ld-subsense']), 5);
        if (phrEl) phraseTitle = senseNavCleanText(senseNavTextOf(phrEl));
    }
    const localPosEl = senseNavFindDirectOrShallow(container, new Set(['ld-pos', 'posp', 'mw-fl', 'oald-pos']), new Set(['ld-subsense']), 3);
    const localPosText = localPosEl ? senseNavCleanText(senseNavTextOf(localPosEl)) : '';

    // 2. Semantic signpost / guideword (OALD shortcut, LDOCE signpost).
    const signpostEl = senseNavFindFirst(container, new Set(['oald-shortcut', 'ld-signpost']), new Set(['ld-subsense']), 5);
    const rawSignpost = signpostEl ? senseNavCleanText(senseNavTextOf(signpostEl)) : ancestorMeta.inheritedSignpost;
    const signpost = senseNavSplitSignpost(rawSignpost);

    // 3. Concise Chinese & English definitions (strictly scoped away from examples).
    let zh = '';
    let en = '';

    // OALD10
    const oaldChn = senseNavFindFirst(container, new Set(['oald-chn']), null, 6);
    const oaldEng = senseNavFindFirst(container, new Set(['oald-eng']), null, 6);
    if (oaldChn) zh = senseNavCleanText(senseNavTextOf(oaldChn));
    if (oaldEng) en = senseNavTrimEnglish(senseNavTextOf(oaldEng));

    // LDOCE5++ (bilingual + pure EN)
    if (!zh) {
        const ldZh = senseNavFindFirst(container, new Set(['ld-defcn']), new Set(['ld-subsense']), 6);
        if (ldZh) zh = senseNavCleanText(senseNavTextOf(ldZh));
    }
    if (!en) {
        const ldEn = senseNavFindFirst(container, new Set(['ld-def']), new Set(['ld-subsense']), 6);
        if (ldEn) en = senseNavTrimEnglish(senseNavTextOf(ldEn));
    }

    // COBUILD & Collins 2024: ONLY inspect defgrp/defunit so example translations are never picked up.
    if (!zh || !en) {
        const defGrp = senseNavFindFirst(container, new Set(['defgrp', 'defunit']), null, 5);
        if (defGrp) {
            if (!zh) {
                const tran = senseNavFindFirst(defGrp, new Set(['tran']), null, 4);
                if (tran) zh = senseNavCleanText(senseNavTextOf(tran));
            }
            if (!en) {
                const def = senseNavFindFirst(defGrp, new Set(['def']), null, 4);
                if (def) en = senseNavTrimEnglish(senseNavTextOf(def));
            }
        } else if (!en) {
            const def = senseNavFindFirst(container, new Set(['def']), null, 5);
            if (def) en = senseNavTrimEnglish(senseNavTextOf(def));
        }
    }

    // Oxford Phrasal Verbs: opv-definition embeds English + opv-translation; ignore sibling opv-example.
    if (!zh || !en) {
        const opvDef = senseNavFindFirst(container, new Set(['opv-definition']), null, 5);
        if (opvDef) {
            if (!zh) {
                const opvZh = senseNavFindFirst(opvDef, new Set(['opv-translation']), null, 3);
                if (opvZh) zh = senseNavCleanText(senseNavTextOf(opvZh));
            }
            if (!en) {
                en = senseNavTrimEnglish(senseNavTextOf(opvDef, new Set(['opv-translation'])));
            }
        }
    }

    // MWALD & Merriam-Webster Unabridged: mw-def_text / mw-dt, excluding mw-vi / mw-ex-sent.
    if (!zh || !en) {
        const mwDef = senseNavFindFirst(container, new Set(['mw-def_text', 'mw-dt']), null, 6);
        if (mwDef) {
            if (!zh) {
                const mwZh = senseNavFindFirst(mwDef, new Set(['mw-mw_zh']), null, 4)
                    || senseNavFindDirectOrShallow(container, new Set(['mw-mw_zh']), new Set(['mw-vi', 'mw-vis']), 3);
                if (mwZh) zh = senseNavCleanText(senseNavTextOf(mwZh));
            }
            if (!en) {
                en = senseNavTrimEnglish(senseNavTextOf(mwDef, new Set(['mw-mw_zh'])));
            }
        }
    }

    if (!zh && signpost.zh) zh = signpost.zh;
    if (!en && !zh && anchor.summaryText) {
        const fallback = senseNavCleanText(anchor.summaryText);
        if (SENSE_NAV_CJK_RE.test(fallback) && !/^[A-Za-z]{2,}/.test(fallback)) {
            zh = fallback;
        } else {
            en = senseNavTrimEnglish(fallback);
        }
    }

    // Determine normalized POS / entry-type group.
    // The extractor tracks successive POS headings in document order. A broad
    // ancestor search can only provide a fallback when the path has no label.
    const rawPos = localPosText || anchor.partOfSpeech || ancestorMeta.posText || anchor.definitionTags || '';
    if (!isPhrasal && /\b(?:phrasal[\s-]*v(?:erb)?|v_phr|phr\.?\s*v)\b/i.test(rawPos)) {
        isPhrasal = true;
    }
    const group = senseNavNormalizeGroup(rawPos, { isIdiom, isPhrasal });
    if (!phraseTitle && (group?.key === 'idiom' || group?.key === 'phrasal')) {
        // COBUILD marks the expression inside the definition, not in the examples.
        const def = senseNavFindFirst(container, new Set(['def']), null, 5);
        const rf = senseNavFindFirst(def, new Set(['rf']), null, 3);
        const text = senseNavCleanText(senseNavTextOf(rf));
        if (text.includes(' ')) phraseTitle = text;
    }

    // Format primary + badge + secondary for both bilingual and monolingual workflows.
    let primary = '';
    let badge = '';
    let secondary = '';
    let monolingual = false;

    if (phraseTitle) {
        if (zh && en) {
            badge = phraseTitle;
            primary = zh;
            secondary = en;
        } else if (zh) {
            primary = phraseTitle;
            secondary = zh;
        } else {
            primary = phraseTitle;
            secondary = en || senseNavCleanText(anchor.summaryText);
            monolingual = true;
        }
    } else if (zh) {
        primary = zh;
        if (signpost.en && signpost.en.toLowerCase() !== zh.toLowerCase()) {
            badge = signpost.en;
        }
        secondary = en && en.toLowerCase() !== signpost.en.toLowerCase() ? en : '';
    } else {
        monolingual = true;
        if (signpost.en) {
            primary = signpost.en;
            secondary = en && en.toLowerCase() !== signpost.en.toLowerCase() ? en : '';
        } else {
            primary = en || senseNavCleanText(anchor.summaryText) || `#${anchor.displayIndex}`;
        }
    }

    const searchBlob = [
        String(anchor.displayIndex),
        phraseTitle,
        signpost.en,
        signpost.zh,
        zh,
        en,
        (!zh && !en) ? anchor.summaryText : '',
        group?.label || '',
        rawPos,
    ].filter(Boolean).join(' ').toLowerCase();

    return {
        anchor,
        sessionSenseId: anchor.sessionSenseId,
        displayIndex: anchor.displayIndex,
        groupKey: group?.key || 'other',
        groupLabel: group?.label || 'other',
        hasExplicitGroup: Boolean(group),
        phraseTitle,
        primary,
        badge,
        secondary,
        monolingual,
        searchBlob,
    };
}

function ensureSenseNavItems(sectionState) {
    if (!sectionState.items) {
        const boundaryPosCache = new Map();
        sectionState.items = sectionState.anchors
            .filter(a => a.container)
            .map(a => buildSenseNavEntry(a, sectionState.dictWrapper, boundaryPosCache));
    }
    return sectionState.items;
}

function clearActiveSenseNavTarget() {
    activeSenseNavTarget?.classList?.toggle('sense-nav-target', false);
    activeSenseNavTarget = null;
}

function closeSenseNavigator() {
    if (!activeSenseNav) return;
    const {
        overlay,
        searchInput,
        scrollEl,
        sectionState,
        keydownHandler,
        prevHtmlOverflow,
        prevBodyOverflow,
    } = activeSenseNav;
    if (sectionState && scrollEl && Number.isFinite(scrollEl.scrollTop)) {
        sectionState.lastListScrollTop = scrollEl.scrollTop;
    }
    searchInput?.blur?.();
    if (keydownHandler) document.removeEventListener?.('keydown', keydownHandler);
    overlay?.remove?.();
    if (document.documentElement?.style && prevHtmlOverflow !== undefined) {
        document.documentElement.style.overflow = prevHtmlOverflow;
    }
    if (document.body?.style && prevBodyOverflow !== undefined) {
        document.body.style.overflow = prevBodyOverflow;
    }
    activeSenseNav = null;
    window.hoshiPostPopupScrollState?.();
}

function openEnclosingDetails(element, stopAt) {
    let cur = element?.parentElement || null;
    while (cur && cur !== stopAt) {
        if (cur.tagName === 'DETAILS' && !cur.open) {
            cur.open = true;
        }
        cur = cur.parentElement;
    }
}

function jumpToSenseAnchor(sectionState, item) {
    const targetContainer = item?.anchor?.container;
    const jumpGen = ++senseJumpGeneration;
    const expectedVersion = activeEntrySetVersion;
    const expectedRenderGen = renderGeneration;
    closeSenseNavigator();
    if (!targetContainer || targetContainer.isConnected === false) return;
    if (expectedVersion !== activeEntrySetVersion || expectedRenderGen !== renderGeneration) return;

    if (sectionState.details && !sectionState.details.open) {
        sectionState.details.open = true;
    }
    openEnclosingDetails(targetContainer, document.getElementById('entries-container'));

    clearActiveSenseNavTarget();
    targetContainer.classList?.add('sense-nav-target');
    activeSenseNavTarget = targetContainer;
    sectionState.lastViewedSenseId = item.sessionSenseId;

    const scrollToTarget = () => {
        const stickyHeight = Number(sectionState.summary?.getBoundingClientRect?.().height) || 0;
        const docTop = popupGeometry.elementDocumentTop(targetContainer);
        if (!Number.isFinite(docTop)) return null;
        const desired = Math.max(0, docTop - stickyHeight - 8);
        popupGeometry.setScrollTop(desired);
        return desired;
    };

    const initialTarget = scrollToTarget();
    if (initialTarget == null || typeof requestAnimationFrame !== 'function') return;
    requestAnimationFrame(() => {
        if (
            jumpGen !== senseJumpGeneration ||
            expectedVersion !== activeEntrySetVersion ||
            expectedRenderGen !== renderGeneration ||
            targetContainer.isConnected === false
        ) {
            return;
        }
        const stickyHeight = Number(sectionState.summary?.getBoundingClientRect?.().height) || 0;
        const nextTop = popupGeometry.elementDocumentTop(targetContainer);
        if (!Number.isFinite(nextTop)) return;
        const corrected = Math.max(0, nextTop - stickyHeight - 8);
        if (Math.abs(corrected - popupGeometry.scrollTop()) > 6) {
            popupGeometry.setScrollTop(corrected);
        }
    });
}

// Match dictionary headings only. The tapped literal must participate in every
// alignment, including when the same word occurs twice in the local window.
function senseSentenceHints(entry, items, context) {
    const none = { phrases: [], pos: null };
    const { words, hit } = context || {};
    if (!Array.isArray(words) || words.length < 2 || words.length > 13 ||
        !Number.isInteger(hit) || hit < 0 || hit >= words.length || hit > 6 || words.length - hit > 7 ||
        words.some(w => typeof w !== 'string' || !/^[a-z]+(?:'[a-z]+)*$/.test(w))) return none;
    const surface = words[hit];
    const prev = words[hit - 1];
    const before = words[hit - 2];
    const next = words[hit + 1];
    const matched = entry?.matched?.toLowerCase().replace(/[’‘ʼ]/g, "'").trim().split(/\s+/);
    if (!matched?.length || matched.some((w, i) => words[hit + i] !== w)) return none;
    const expression = entry.expression?.toLowerCase().trim() || '';
    const base = expression.split(/[\s-]/)[0];
    if (!/^[a-z]+$/.test(base)) return none;

    // Traces belong to this result. Keep a small fallback for direct dictionary
    // redirects with no trace, distinguishing "has taken" from "has took".
    const traces = (entry.deinflectionTraceRows || []).flat().map(step => step.name);
    const tracedParticiple = traces.some(name => /^(?:irregular )?past[ /]participle$/.test(name));
    const pastOnly = {
        ran: 'run', took: 'take', went: 'go', came: 'come', gave: 'give', broke: 'break',
        fell: 'fall', drew: 'draw', did: 'do', saw: 'see', threw: 'throw', drove: 'drive', wrote: 'write',
    };
    const participles = {
        taken: 'take', kept: 'keep', made: 'make', gone: 'go', got: 'get', gotten: 'get',
        given: 'give', found: 'find', brought: 'bring', stood: 'stand', held: 'hold',
        broken: 'break', fallen: 'fall', drawn: 'draw', done: 'do', left: 'leave',
        had: 'have', said: 'say', seen: 'see', thrown: 'throw', lost: 'lose',
        caught: 'catch', driven: 'drive', written: 'write', led: 'lead', sent: 'send',
        paid: 'pay', laid: 'lay', sat: 'sit', met: 'meet',
    };
    const stem = base.replace(/e$/, '');
    const doubled = /[^aeiou][aeiou][bdgmnprt]$/.test(base) ? base + base.slice(-1) : '';
    const progressive = surface === stem + 'ing' || surface === base + 'ing' ||
        (doubled && surface === doubled + 'ing') || (traces.includes('ing') && surface.endsWith('ing'));
    const past = surface === stem + 'ed' || (doubled && surface === doubled + 'ed') ||
        (base.endsWith('y') && surface === base.slice(0, -1) + 'ied');
    const inflected = pastOnly[surface] === base || participles[surface] === base || progressive || past ||
        tracedParticiple || traces.includes('irregular past') ||
        surface === base + 's' || surface === base + 'es' || (base.endsWith('y') && surface === base.slice(0, -1) + 'ies');
    if (surface !== base && !inflected) return none;

    const boundary = /^(?:and|but|or|nor|yet|so|for|if|then|because|although|though|unless|until|while|as|since|before|after|that|who|whom|whose|which|what|where|when|why|how|whether|whereas|whoever|whatever|whichever|whenever|wherever)$/;
    const determiner = /^(?:a|an|the|my|your|his|her|its|our|their|this|that|these|those)$/;
    const modal = /^(?:can|could|will|would|shall|should|may|might|must)$/;
    const be = /^(?:am|is|are|was|were|be|been|being)$/;
    const have = /^(?:has|have|had)$/;
    const subject = /^(?:i|you|he|she|it|we|they)$/;
    const demonstrative = /^(?:this|that|these|those)$/;
    const objectPronoun = /^(?:me|you|him|her|it|us|them|somebody|someone|something|anyone|anybody|anything|everyone|everybody|everything)$/;
    // Do not assume that every verb/particle pair permits an object between them.
    const separable = {
        turn: 'on off up down over around', pick: 'up out', take: 'off out up down away back over',
        put: 'on off out away down up back', switch: 'on off', make: 'up out', give: 'up back away',
        bring: 'up back out', throw: 'out away', cut: 'off up down', look: 'up over', break: 'up down',
        call: 'back off', set: 'up down aside', hold: 'up out back', hand: 'in out over', pull: 'out off up',
        send: 'back away', try: 'on out', work: 'out', figure: 'out', fill: 'in out', wake: 'up',
        write: 'down off', carry: 'out', shut: 'off down', clean: 'up', move: 'away aside', pay: 'back off',
    };
    const particles = typeof separable[base] === 'string' ? separable[base].split(' ') : [];
    const slot = /^(?:sb|sth|somebody|something|someone)$/;
    const possessive = /^(?:one|sb|somebody|someone)'s$/;
    const reflexive = /^(?:myself|yourself|himself|herself|itself|ourselves|yourselves|themselves|oneself)$/;
    const blockedObject = w => boundary.test(w) || modal.test(w) || be.test(w) || have.test(w) ||
        /^(?:i|he|she|we|they|do|did|does|to|of|with|by|at|from|into|out|on|in|off|up|down|over|not|never|just|also|very|too|there|here|now|again|away|back|all|right|straight|well|fast|hard|more|much|.*ly)$/.test(w);

    function objectFits(at, size, implicit) {
        const part = words.slice(at, at + size);
        if (part.length !== size || part.some((w, i) => !(i === 0 && demonstrative.test(w)) && blockedObject(w))) return false;
        if (size === 1 && (objectPronoun.test(part[0]) || reflexive.test(part[0]) || demonstrative.test(part[0]))) return true;
        if (part[0] === 'left' || (part[0] === 'that' && size === 2 && /(?:s|ed)$/.test(part[1]))) return false;
        const rest = determiner.test(part[0]) ? part.slice(1) : part;
        if (!rest.length || rest.some(w => determiner.test(w) || objectPronoun.test(w) || w.includes("'"))) return false;
        return rest.length === 1 ? !implicit || size > 1 || rest[0].endsWith('s') : size === 3 && rest.length === 2;
    }

    function align(pattern, start) {
        function visit(p, i, anchored) {
            if (p === pattern.length) return anchored;
            const w = words[i];
            const token = pattern[p];
            if (!w) return false;
            if (slot.test(token)) {
                for (let n = 1; n <= 3; n++) {
                    if (objectFits(i, n, false) && visit(p + 1, i + n, anchored)) return true;
                }
                return false;
            }
            if (boundary.test(w)) {
                if (w !== token || !/^(?:for|after)$/.test(w)) return false;
                // "go after them" vs "go after they finish".
                if (subject.test(words[i + 1]) && !objectPronoun.test(words[i + 1])) return false;
            }
            if (possessive.test(token)) {
                return /^(?:my|your|his|her|its|our|their|one's|[a-z]+'s)$/.test(w) && visit(p + 1, i + 1, anchored);
            }
            if (token === 'oneself') return reflexive.test(w) && visit(p + 1, i + 1, anchored);
            if (token !== w && !(i === hit && token === base)) return false;
            // A second object after "put it on the table" makes "on" a
            // preposition. Do not treat it as the particle in "put it on".
            if (anchored && i > hit + 1 && p === pattern.length - 1 &&
                (p === 1 || slot.test(pattern[p - 1])) && /^(?:in|on|by|off|over|through|around)$/.test(w) &&
                (determiner.test(words[i + 1]) || objectPronoun.test(words[i + 1]))) return false;
            if (visit(p + 1, i + 1, anchored || i === hit)) return true;
            // Only a verb followed by a particle can license an unwritten object.
            if (p === 0 && i === hit && particles.includes(pattern[1]) && !determiner.test(prev)) {
                for (let n = 1; n <= 3; n++) {
                    if (words[i + n + 1] === pattern[1] && objectFits(i + 1, n, true) && visit(1, i + n + 1, true)) return true;
                }
            }
            return false;
        }
        return visit(0, start, false);
    }

    function phraseScore(title) {
        if (!title || title.length > 128) return 0;
        const text = title.toLowerCase().replace(/’/g, "'").replace(/↔/g, ' ')
            .replace(/\b(?:sb|sth|somebody|someone|something)(?:\s*\/\s*(?:sb|sth|somebody|someone|something))+\b/g, 'sb');
        if (/[^a-z\s'()]/.test(text)) return 0;
        // Bound optional expansion independently of third-party dictionary input.
        let variants = [text];
        for (let n = 0; n < 2; n++) {
            const optional = /\(([^()]+)\)/;
            if (!optional.test(variants[0])) break;
            variants = variants.flatMap(s => {
                const expanded = s.replace(optional, ' $1 ');
                // Dropping an entire modifier can turn an idiom into a different phrase.
                return /\s/.test(s.match(optional)?.[1].trim() || '') ? [expanded] : [expanded, s.replace(optional, ' ')];
            });
        }
        let best = 0;
        for (const variant of variants) {
            if (/[()]/.test(variant)) continue;
            const pattern = variant.trim().split(/\s+/);
            const literals = pattern.filter(w => !slot.test(w) && !possessive.test(w) && w !== 'oneself');
            if (literals.length < 2 || literals.length <= best || pattern.length > words.length ||
                !literals.some(w => w === base || w === surface)) continue;
            // "to go", "you get", "give me" and "going to <verb>" are often
            // fragments of an ordinary clause, even when listed as idioms.
            const verbFirst = literals[0] === base || literals[0] === surface;
            if (literals.length === 2 && (verbFirst
                ? /^(?:to|of|me|you|it|us|him|her|them|this|that|there)$/.test(literals[1])
                : /^(?:to|i|you|he|she|we|they|a|an|the)$/.test(literals[0]))) continue;
            if (literals.length === 2 && literals.some(w => modal.test(w))) continue;
            if (verbFirst && determiner.test(prev) && prev !== 'that' && prev !== 'her') continue;
            if (verbFirst && literals[literals.length - 1] === 'to') {
                const following = words[hit + literals.length];
                if (!determiner.test(following) && !objectPronoun.test(following) && !following?.endsWith('ing')) continue;
                if (pattern[pattern.length - 1] === 'somebody' && determiner.test(following) && !objectPronoun.test(following)) continue;
            }
            const directHeading = matched.length > 1 && expression === variant.trim();
            if (!directHeading && verbFirst && literals.length === 2 && next === literals[1]) {
                // Direction + a noun phrase is often just a location ("stood by
                // the door", "looked in the mirror"). Prefer silence here.
                const object = words[hit + 2];
                if (next === 'at' && /^(?:once|last|first|least|all|night)$/.test(object)) continue;
                if (next === 'for' && (be.test(prev) || words[hit + 3] === 'to')) continue;
                if (next === 'about' && object && !boundary.test(object)) continue;
                if (/^(?:go|come|run|walk|fall)$/.test(base) && /^(?:up|down)$/.test(next)) continue;
                if (base === 'look' && /^(?:up|down|over)$/.test(next) &&
                    !determiner.test(object) && !objectPronoun.test(object)) continue;
                if (base === 'look' && next === 'forward' && object === 'to') continue;
                if (base === 'get' && /^(?:on|into)$/.test(next) && object && !boundary.test(object)) continue;
                if (/^(?:stand|walk|go|come|look|fall|run|hold)$/.test(base) &&
                    /^(?:in|by|through|around|into|over|on|round)$/.test(next) &&
                    !(base === 'run' && next === 'into') && object && !boundary.test(object) &&
                    !/^(?:here|there|now|again|out|back|.*ly)$/.test(object)) continue;
            }
            // Some dictionaries file both word orders under only one heading.
            if (verbFirst && pattern.length === 3 &&
                ((slot.test(pattern[2]) && particles.includes(pattern[1]) && next !== pattern[1]) ||
                 (slot.test(pattern[1]) && particles.includes(pattern[2]) && next === pattern[2]))) {
                [pattern[1], pattern[2]] = [pattern[2], pattern[1]];
            }
            for (let start = hit; start >= 0; start--) {
                if (align(pattern, start)) {
                    best = literals.length;
                    break;
                }
            }
        }
        return best;
    }

    const scores = new Map();
    let best = 0;
    for (const { phraseTitle } of items) {
        if (!phraseTitle || scores.has(phraseTitle)) continue;
        const score = phraseScore(phraseTitle);
        scores.set(phraseTitle, score);
        best = Math.max(best, score);
    }
    if (best) return { phrases: items.filter(item => scores.get(item.phraseTitle) === best), pos: null };

    // Deliberately narrow frames. A suffix, deinflection tag or bare "to" alone is insufficient.
    if (!prev || expression !== base || matched.length !== 1) return none;
    const isBase = surface === base;
    if (traces.some(name => /^(?:plural|possessive|comparative|superlative)$/.test(name))) return none;
    const isParticiple = past || participles[surface] === base || tracedParticiple ||
        (isBase && /^(run|come|put|set|cut|hit|let|read|hurt|cost|shut|become)$/.test(base));
    const infinitive = prev === 'to' && /^(?:want|wants|wanted|need|needs|needed|try|tries|tried|hope|hopes|hoped|decide|decides|decided|plan|plans|planned|seem|seems|seemed|able|have|has|had)$/.test(before);
    let pos = null;
    // A leading modal can introduce an inverted question ("can fish swim?").
    // A bare noun after a participle can instead be its head ("have broken windows").
    const modalFrame = modal.test(prev) && (subject.test(before) || (!before && !next));
    const auxiliaryFrame = subject.test(before) &&
        (!next || determiner.test(next) || objectPronoun.test(next) || reflexive.test(next));
    if (isBase && (infinitive || modalFrame)) pos = 'verb';
    if (auxiliaryFrame && ((have.test(prev) && isParticiple) ||
        (be.test(prev) && progressive && !items.some(item => item.groupKey === 'adj')))) pos = 'verb';
    if (determiner.test(prev) && isBase && (!next || /^(?:is|was|has|had|of)$/.test(next)) &&
        (!/^(?:that|her|this|these|those)$/.test(prev) || /^(?:is|was|has|had)$/.test(next)) &&
        !/(?:ing|ed)$/.test(surface)) pos = 'noun';
    return { phrases: [], pos };
}

async function showSentenceHints(nav, items, banner, chipButtons) {
    const { sectionState, scrollEl } = nav;
    const entry = window.lookupEntries?.[0];
    const rootKey = senseRootKey;
    const generation = lookupNavigationGeneration;
    if (!rootKey || pendingSenseRedirect === generation || sectionState.entryIdx !== 0 ||
        sectionState.entryVersion !== activeEntrySetVersion || entry?.expression !== sectionState.headword ||
        window.hoshiSelection?.options?.language !== 'en' || !window.HoshiAndroidPopup?.requestMessage) return;
    const context = await window.HoshiAndroidPopup.requestMessage('englishSenseContext', {
        resultKey: hostResultKey, rootKey,
    });
    if (activeSenseNav !== nav || generation !== lookupNavigationGeneration || rootKey !== senseRootKey ||
        context?.rootKey !== rootKey || entry !== window.lookupEntries?.[0]) return;
    const { phrases, pos } = senseSentenceHints(entry, items, context);
    const chip = chipButtons.get(pos);
    if (chip) {
        chip.dataset.suggested = 'true';
        chip.setAttribute('title', 'Suggested by sentence');
        chip.setAttribute('aria-label', chip.textContent + ' · Suggested by sentence');
    }
    if (!phrases.length || scrollEl.scrollTop > 0) return;
    banner.appendChild(el('span', { className: 'sense-nav-context-label', textContent: 'In this sentence' }));
    // One heading can cover dozens of definitions. Keep every destination
    // reachable without pushing the filters off the first screen.
    const byTitle = new Map();
    for (const item of phrases) {
        if (!byTitle.has(item.phraseTitle)) byTitle.set(item.phraseTitle, []);
        byTitle.get(item.phraseTitle).push(item);
    }
    const addJump = (item, label) => {
        const button = el('button', {
            type: 'button', className: 'sense-nav-phrase', textContent: label,
            title: item.primary === item.phraseTitle ? item.secondary : item.primary,
        });
        button.dataset.senseId = item.sessionSenseId;
        button.addEventListener('click', e => {
            e.preventDefault();
            e.stopPropagation();
            if (activeSenseNav === nav && generation === lookupNavigationGeneration) jumpToSenseAnchor(sectionState, item);
        });
        banner.appendChild(button);
    };
    for (const [title, matches] of byTitle) {
        const add = (item, i) => addJump(item, (i === 0 ? title + ' ' : '') + '#' + item.displayIndex);
        matches.slice(0, 3).forEach(add);
        if (matches.length <= 3) continue;
        const more = el('button', {
            type: 'button', className: 'sense-nav-phrase', textContent: '+' + (matches.length - 3),
            title: 'Show all matching senses',
        });
        more.addEventListener('click', e => {
            e.preventDefault();
            e.stopPropagation();
            more.remove();
            for (const item of matches.slice(3)) addJump(item, title + ' #' + item.displayIndex);
        });
        banner.appendChild(more);
    }
    banner.hidden = !!sectionState.lastQuery || sectionState.lastFilterGroup !== 'all';
}

function openSenseNavigator(sectionState) {
    if (!sectionState || sectionState.anchors.length < SENSE_NAV_MIN_SENSES) return;
    closeSenseNavigator();
    const items = ensureSenseNavItems(sectionState);
    if (!items.length) return;
    popupTermNavigator.reset();
    senseJumpGeneration++;

    const overlay = el('div', { className: 'sense-nav-overlay', role: 'dialog' });
    const stopGesture = (e) => { e.stopPropagation(); };
    overlay.addEventListener('pointerdown', stopGesture);
    overlay.addEventListener('touchstart', stopGesture, { passive: true });
    overlay.addEventListener('touchmove', stopGesture, { passive: true });
    overlay.addEventListener('touchend', stopGesture, { passive: true });
    overlay.addEventListener('click', stopGesture);
    overlay.addEventListener('wheel', stopGesture, { passive: true });

    const titleText = sectionState.headword
        ? `${sectionState.headword} · ${sectionState.dictName}`
        : sectionState.dictName;
    const header = el('div', { className: 'sense-nav-header' });
    const blockHeaderScroll = (e) => {
        e.preventDefault?.();
        e.stopPropagation?.();
    };
    header.addEventListener('wheel', blockHeaderScroll, { passive: false });
    header.addEventListener('touchmove', blockHeaderScroll, { passive: false });
    header.appendChild(el('span', { className: 'sense-nav-title', textContent: titleText }));

    const searchBtn = el('button', {
        type: 'button',
        className: 'sense-nav-icon-btn',
        textContent: '⌕',
        title: 'Filter senses',
    });
    searchBtn.setAttribute('aria-label', 'Filter senses');
    searchBtn.setAttribute('aria-pressed', sectionState.lastQuery ? 'true' : 'false');

    const closeBtn = el('button', {
        type: 'button',
        className: 'sense-nav-icon-btn',
        textContent: '×',
        title: 'Close',
    });
    closeBtn.setAttribute('aria-label', 'Close');
    closeBtn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        closeSenseNavigator();
    });
    header.appendChild(searchBtn);
    header.appendChild(closeBtn);
    overlay.appendChild(header);

    const scrollEl = el('div', { className: 'sense-nav-scroll' });
    const searchRow = el('div', { className: 'sense-nav-search-row' });
    searchRow.hidden = !sectionState.lastQuery;
    const searchInput = el('input', {
        type: 'search',
        className: 'sense-nav-search-input',
        placeholder: 'Filter meaning, signpost, phrase…',
        value: sectionState.lastQuery || '',
    });
    const clearSearchBtn = el('button', {
        type: 'button',
        className: 'sense-nav-icon-btn',
        textContent: '×',
    });
    clearSearchBtn.setAttribute('aria-label', 'Clear filter');
    searchRow.appendChild(searchInput);
    searchRow.appendChild(clearSearchBtn);
    scrollEl.appendChild(searchRow);
    const banner = el('div', { className: 'sense-nav-context' });
    banner.hidden = true;
    scrollEl.appendChild(banner);

    // Build normalized group chips (only when >= 2 distinct groups exist).
    const groupCounts = new Map();
    const groupLabels = new Map();
    let explicitCount = 0;
    for (const item of items) {
        if (item.hasExplicitGroup) explicitCount++;
        groupCounts.set(item.groupKey, (groupCounts.get(item.groupKey) || 0) + 1);
        groupLabels.set(item.groupKey, item.groupLabel);
    }
    const orderedKeys = [...groupCounts.keys()];
    const showChips = explicitCount > 0 && orderedKeys.length >= 2;
    if (!showChips || (sectionState.lastFilterGroup !== 'all' && !groupCounts.has(sectionState.lastFilterGroup))) {
        sectionState.lastFilterGroup = 'all';
    }

    const chipsRow = el('div', { className: 'sense-nav-chips' });
    chipsRow.hidden = !showChips;
    const chipButtons = new Map();
    const setFilterGroup = (key) => {
        sectionState.lastFilterGroup = key;
        for (const [k, btn] of chipButtons.entries()) {
            btn.setAttribute('aria-pressed', String(k === key));
        }
        renderList();
    };
    if (showChips) {
        const makeChip = (key, text) => {
            const btn = el('button', { type: 'button', className: 'sense-nav-chip', textContent: text });
            btn.dataset.group = key;
            btn.setAttribute('aria-pressed', String(sectionState.lastFilterGroup === key));
            btn.addEventListener('click', (e) => {
                e.preventDefault();
                e.stopPropagation();
                setFilterGroup(key);
            });
            chipButtons.set(key, btn);
            chipsRow.appendChild(btn);
        };
        makeChip('all', `All ${items.length}`);
        for (const key of orderedKeys) {
            makeChip(key, `${groupLabels.get(key)} ${groupCounts.get(key)}`);
        }
    }
    scrollEl.appendChild(chipsRow);

    const listEl = el('div', { className: 'sense-nav-list' });
    scrollEl.appendChild(listEl);
    overlay.appendChild(scrollEl);

    const renderList = () => {
        const query = (sectionState.lastQuery || '').trim().toLowerCase();
        const terms = query ? query.split(/\s+/).filter(Boolean) : [];
        const activeGroup = sectionState.lastFilterGroup || 'all';
        banner.hidden = !banner.childNodes.length || !!query || activeGroup !== 'all';
        const selectedSenseId = selectedSenses[sectionState.entryIdx]?.senseId || null;

        const filtered = items.filter((item) => {
            if (activeGroup !== 'all' && item.groupKey !== activeGroup) return false;
            for (const term of terms) {
                if (!item.searchBlob.includes(term)) return false;
            }
            return true;
        });

        listEl.replaceChildren();
        if (!filtered.length) {
            const empty = el('div', { className: 'sense-nav-empty' });
            empty.appendChild(el('div', { textContent: 'No matching senses in this dictionary.' }));
            const resetBtn = el('button', {
                type: 'button',
                className: 'sense-nav-empty-reset',
                textContent: 'Show all senses',
            });
            resetBtn.addEventListener('click', (e) => {
                e.preventDefault();
                e.stopPropagation();
                sectionState.lastQuery = '';
                searchInput.value = '';
                setFilterGroup('all');
            });
            empty.appendChild(resetBtn);
            listEl.appendChild(empty);
            return;
        }

        for (const item of filtered) {
            const row = el('button', { type: 'button', className: 'sense-nav-row' });
            row.dataset.senseId = item.sessionSenseId;
            if (item.monolingual) row.dataset.monolingual = 'true';
            const isViewed = sectionState.lastViewedSenseId === item.sessionSenseId;
            const isSelected = selectedSenseId === item.sessionSenseId;
            if (isViewed) row.dataset.viewed = 'true';
            if (isSelected) row.dataset.selected = 'true';

            row.appendChild(el('span', { className: 'sense-nav-num', textContent: String(item.displayIndex) }));
            const body = el('span', { className: 'sense-nav-body' });
            const primaryEl = el('span', { className: 'sense-nav-primary' });
            if (item.badge) {
                primaryEl.appendChild(el('span', { className: 'sense-nav-badge', textContent: item.badge }));
            }
            primaryEl.appendChild(document.createTextNode(item.primary));
            body.appendChild(primaryEl);
            if (item.secondary) {
                body.appendChild(el('span', { className: 'sense-nav-secondary', textContent: item.secondary }));
            }
            row.appendChild(body);

            if (isSelected || isViewed) {
                const marks = el('span', { className: 'sense-nav-marks' });
                if (isSelected) marks.appendChild(el('span', { textContent: '✓' }));
                if (isViewed) marks.appendChild(el('span', { textContent: '←' }));
                row.appendChild(marks);
            }

            row.addEventListener('click', (e) => {
                e.preventDefault();
                e.stopPropagation();
                jumpToSenseAnchor(sectionState, item);
            });
            listEl.appendChild(row);
        }
    };

    searchBtn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        const opening = searchRow.hidden;
        searchRow.hidden = !opening;
        searchBtn.setAttribute('aria-pressed', String(opening));
        if (opening) {
            scrollEl.scrollTop = 0;
            searchInput.focus?.();
        } else {
            searchInput.blur?.();
            if (sectionState.lastQuery) {
                sectionState.lastQuery = '';
                searchInput.value = '';
                renderList();
            }
        }
    });

    searchInput.addEventListener('input', () => {
        sectionState.lastQuery = searchInput.value;
        renderList();
    });

    clearSearchBtn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        sectionState.lastQuery = '';
        searchInput.value = '';
        renderList();
        searchInput.focus?.();
    });

    const keydownHandler = (e) => {
        if (e.key === 'Escape') {
            e.preventDefault?.();
            closeSenseNavigator();
        }
    };
    document.addEventListener?.('keydown', keydownHandler);

    const prevHtmlOverflow = document.documentElement?.style
        ? (document.documentElement.style.overflow ?? '')
        : undefined;
    const prevBodyOverflow = document.body?.style
        ? (document.body.style.overflow ?? '')
        : undefined;
    if (document.documentElement?.style) {
        document.documentElement.style.overflow = 'hidden';
    }
    if (document.body?.style) {
        document.body.style.overflow = 'hidden';
    }

    renderList();
    document.body?.appendChild?.(overlay);
    if (Number.isFinite(sectionState.lastListScrollTop) && sectionState.lastListScrollTop > 0) {
        scrollEl.scrollTop = sectionState.lastListScrollTop;
    }
    activeSenseNav = {
        overlay,
        searchInput,
        scrollEl,
        sectionState,
        keydownHandler,
        prevHtmlOverflow,
        prevBodyOverflow,
    };
    void showSentenceHints(activeSenseNav, items, banner, chipButtons);
    window.hoshiPostPopupScrollState?.();
}

window.hoshiSenseNavigator = {
    close: closeSenseNavigator,
    buildEntry: buildSenseNavEntry,
    normalizeGroup: senseNavNormalizeGroup,
    stateFor: (details) => senseSectionStates.get(details) ?? null,
    openFor: (details) => {
        const state = senseSectionStates.get(details);
        if (state) openSenseNavigator(state);
    },
    isOpen: () => Boolean(activeSenseNav),
    resultKey: () => hostResultKey,
};

const cancelSenseJumpOnUserInput = () => { senseJumpGeneration++; };
document.addEventListener?.('pointerdown', cancelSenseJumpOnUserInput, { passive: true });
document.addEventListener?.('touchstart', cancelSenseJumpOnUserInput, { passive: true });
document.addEventListener?.('wheel', cancelSenseJumpOnUserInput, { passive: true });

const SENSE_ANCESTOR_WRAPPER_TAGS = new Set(['div', 'span', 'ol', 'ul', 'li', 'section', 'article']);

function senseAncestorsAndNode(root, path) {
    const ancestors = [];
    let node = root;
    for (const index of path) {
        if (index === -1) {
            if (node && typeof node === 'object' && !Array.isArray(node) && node.type !== 'structured-content') {
                ancestors.push(node);
            }
            node = node?.content;
        } else {
            node = Array.isArray(node) ? node[index] : undefined;
        }
        if (node == null) break;
    }
    return { ancestors, node };
}

function selectKeptSenseAncestors(ancestors, subtreeTag, options) {
    const kept = ancestors.map(ancestor => {
        const tagName = (ancestor.tag || 'span').toLowerCase();
        if (!SENSE_ANCESTOR_WRAPPER_TAGS.has(tagName)) return false;
        return Boolean(
            ancestor.data ||
            ancestor.style ||
            ancestor.lang ||
            ancestor.dir ||
            options?.referencedGlossSc?.has(tagName)
        );
    });
    let nextKeptTag = (subtreeTag || '').toLowerCase();
    for (let i = ancestors.length - 1; i >= 0; i--) {
        const tagName = (ancestors[i].tag || 'span').toLowerCase();
        if ((tagName === 'ol' || tagName === 'ul') && nextKeptTag === 'li') {
            kept[i] = true;
        }
        if (kept[i]) nextKeptTag = tagName;
    }
    let prevKeptTag = '';
    for (let i = 0; i < ancestors.length; i++) {
        const tagName = (ancestors[i].tag || 'span').toLowerCase();
        if (tagName === 'li' && (prevKeptTag === 'ol' || prevKeptTag === 'ul')) {
            kept[i] = true;
        }
        if (kept[i]) prevKeptTag = tagName;
    }
    return kept;
}

function createSenseAncestorWrapper(ancestor, options) {
    const tagName = (ancestor.tag || 'span').toLowerCase();
    const element = document.createElement(tagName);
    if (!options?.compact || COMPACT_EXPORT_KEEP_GLOSS_SC_TAGS.has(tagName) || options.referencedGlossSc?.has(tagName)) {
        element.classList.add(`gloss-sc-${tagName}`);
    }
    if (ancestor.lang) element.setAttribute('lang', ancestor.lang);
    if (ancestor.dir) element.setAttribute('dir', ancestor.dir);
    if (ancestor.data) {
        for (const [k, v] of Object.entries(ancestor.data)) {
            const isCJK = /^[\u3000-\u9FFF\uF900-\uFAFF]/.test(k);
            element.setAttribute(`data-sc${isCJK ? '' : '-'}${toKebabCase(k)}`, v);
        }
    }
    if (ancestor.style) {
        setStructuredContentElementStyle(element, ancestor.style);
    }
    return element;
}

function constructSelectedSenseHtml(idx, selected, cache = null, exportOptions = null) {
    if (!selected) return '';
    const item = window.lookupEntries?.[idx]?.glossaries?.[selected.glossaryIndex];
    if (item?.dictionary !== selected.dictName) return '';
    const sense = item.senses?.find(s => s.sessionSenseId === selected.senseId);
    if (!sense) return '';
    const { ancestors, node: subtree } = senseAncestorsAndNode(parseGlossaryContent(item.content), sense.nodePath);
    if (subtree == null) return '';
    const options = exportOptions?.compact
        ? { compact: true, referencedGlossSc: dictionaryReferencedGlossScClasses(item.dictionary, cache) }
        : { compact: false, referencedGlossSc: dictionaryReferencedGlossScClasses(item.dictionary, cache) };
    const keptAncestors = selectKeptSenseAncestors(ancestors, subtree?.tag, options);
    const temp = document.createElement('div');
    let targetParent = temp;
    let innermostTag = '';
    let inheritedLang = null;
    for (let i = 0; i < ancestors.length; i++) {
        const ancestor = ancestors[i];
        if (ancestor.lang) inheritedLang = ancestor.lang;
        if (!keptAncestors[i]) continue;
        const wrapper = createSenseAncestorWrapper(ancestor, options);
        targetParent.appendChild(wrapper);
        targetParent = wrapper;
        innermostTag = wrapper.tagName;
    }
    const needsFallbackList = (subtree?.tag || '').toLowerCase() === 'li' && innermostTag !== 'OL' && innermostTag !== 'UL';
    if (needsFallbackList) {
        const list = document.createElement('ol');
        targetParent.appendChild(list);
        targetParent = list;
    }
    renderStructuredContent(targetParent, subtree, inheritedLang, item.dictionary, true, null, exportOptions?.compact ? options : null);
    const tags = parseTags(item.definitionTags).filter(tag => !NUMERIC_TAG.test(tag));
    const name = escapeHtml(item.dictionary);
    const label = escapeHtml([...tags, item.dictionary].join(', '));
    const body = applyTableStyles(temp.innerHTML);
    const content = body;
    const itemHtml = `<li data-dictionary="${name}"><i>(${label})</i> <span>${content}</span></li>`;
    const css = ankiDefinitionCss(window.dictionaryStyles?.[item.dictionary], item.dictionary, cache, itemHtml);
    return `<div style="text-align: left;" class="yomitan-glossary" data-hoshi-single-sense="true"><ol>` +
        `${itemHtml}</ol>` +
        (css ? `<style>${escapeStyleContent(css)}</style>` : '') +
        (window.compactGlossariesAnki ? `<style>${COMPACT_GLOSSARIES_ANKI}</style>` : '') + '</div>';
}

function normalizeDictionaryName(name) {
    return String(name ?? '').trim().replace(/\s*\[[^\]]+\]\s*$/, '');
}

function resolveFirstDictionary(entry, inputs) {
    const glossaries = entry?.glossaries || [];
    const excluded = new Set(window.excludedDictionaries || []);
    const activeDicts = glossaries.map(g => g.dictionary).filter(name => !excluded.has(name));
    if (!activeDicts.length) return { dictionary: null, contiguous: false };
    const candidates = inputs?.dictionaryOrder?.length
        ? inputs.dictionaryOrder
        : (inputs?.firstDictionary ? [inputs.firstDictionary] : []);
    let match = null;
    for (const name of candidates) {
        if (excluded.has(name)) continue;
        if (activeDicts.includes(name)) {
            match = name;
            break;
        }
        const normalized = normalizeDictionaryName(name);
        if (activeDicts.some(active => normalizeDictionaryName(active) === normalized)) {
            // A higher-priority entry resolves via a normalized alias; keep full candidate set for Kotlin.
            return { dictionary: null, contiguous: false };
        }
    }
    if (!match) return { dictionary: null, contiguous: false };
    // Track whether the dictionary forms one contiguous run in entry.glossaries
    // so deduplication only runs when unfiltered singleGlossaries[match] includes every item for it.
    let state = 0;
    let contiguous = true;
    for (const g of glossaries) {
        if (g.dictionary === match) {
            if (state === 2) {
                contiguous = false;
                break;
            }
            state = 1;
        } else if (state === 1) {
            state = 2;
        }
    }
    return { dictionary: match, contiguous };
}

function ankiGlossaries(idx, onlyDictionary = null, senseOnly = false, inputs = null) {
    currentDictionaryMedia = new Map();
    try {
        if (senseOnly) {
            const selectedSenseHtml = constructSelectedSenseHtml(idx, selectedSenses[idx]);
            // Images require the same filename order as mining, including media from earlier entries.
            if (!currentDictionaryMedia.size) return { selectedSenseHtml };
            currentDictionaryMedia.clear();
        }
        const budget = inputs?.directBudget;
        const exportOptions = budget > 0 ? { compact: true } : null;
        const cache = inputs ? { bodies: new Map(), styles: new Map(), parsedStyles: new Map(), formatted: new Map(), glossScClasses: new Map() } : null;
        const glossary = onlyDictionary || inputs?.aggregate === false ? '' : constructGlossaryHtml(idx, cache, exportOptions);
        const omit = budget > 0 && glossary.length > budget;
        const entry = window.lookupEntries?.[idx];
        const firstInfo = budget > 0 && !onlyDictionary ? resolveFirstDictionary(entry, inputs) : { dictionary: null, contiguous: false };
        const dedupDict = firstInfo.contiguous ? firstInfo.dictionary : null;
        // Only narrow the list on an exact, unambiguous hit for the highest-priority dictionary.
        // Otherwise Kotlin still resolves exclusions, missing entries and aliases.
        const first = omit && firstInfo.dictionary;
        const filter = first && entry?.glossaries?.some(g => g.dictionary === first)
            ? first : onlyDictionary;
        const singleGlossaries = inputs?.singles === false ? {} : constructSingleGlossaryHtml(idx, filter, cache, exportOptions);
        if (omit) {
            // Empty values preserve dictionary precedence. Never promote dictionary #2
            // if the repository's first choice is itself too large to transfer.
            for (const name of Object.keys(singleGlossaries)) {
                if (singleGlossaries[name].length > budget) singleGlossaries[name] = '';
            }
        }
        const includeSense = Boolean(inputs || window.usesSelectedSense || selectedSenses[idx]);
        const selectedSenseHtml = includeSense
            ? (inputs?.sense === false ? '' : constructSelectedSenseHtml(idx, selectedSenses[idx], cache, exportOptions))
            : undefined;
        let glossaryWithoutFirst = '';
        let deduplicatedDictionary = '';
        const hasOtherDictionaries = Boolean(dedupDict && entry?.glossaries?.some(g =>
            g.dictionary !== dedupDict && !window.excludedDictionaries?.includes(g.dictionary)
        ));
        if (budget > 0 && dedupDict && hasOtherDictionaries && inputs?.aggregate !== false) {
            const candidate = constructGlossaryHtml(idx, cache, exportOptions, dedupDict);
            if (candidate && candidate.length <= budget) {
                glossaryWithoutFirst = candidate;
                deduplicatedDictionary = dedupDict;
            }
        }
        const firstSingleDictName = filter
            ? (entry?.glossaries?.some(g => g.dictionary === filter) ? filter : null)
            : (entry?.glossaries?.[0]?.dictionary ?? null);
        const glossaryFirst = firstSingleDictName !== null &&
            Object.prototype.hasOwnProperty.call(singleGlossaries, firstSingleDictName)
            ? singleGlossaries[firstSingleDictName]
            : (Object.values(singleGlossaries)[0] || '');
        return {
            ...(omit ? { aggregateOmitted: true, glossary: '' } : { glossary }),
            ...(glossaryWithoutFirst ? { glossaryWithoutFirst, deduplicatedDictionary } : {}),
            glossaryFirst,
            singleGlossaries: JSON.stringify(singleGlossaries),
            ...(includeSense ? { selectedSenseHtml } : {}),
            dictionaryMedia: JSON.stringify([...currentDictionaryMedia.values()]),
        };
    } finally {
        currentDictionaryMedia = null;
    }
}

function ankiTermDetails(expression, reading, frequencies, pitches, rules) {
    return {
        frequenciesHtml: constructFrequencyHtml(frequencies),
        freqHarmonicRank: getFrequencyHarmonicRank(frequencies),
        pitchPositions: constructPitchPositionHtml(pitches),
        pitchCategories: constructPitchCategories(pitches, reading, rules),
        phoneticTranscriptions: constructPhoneticTranscriptionsHtml(pitches),
        pitchAccentGraphs: constructPitchAccentGraphsHtml(pitches, reading || expression),
    };
}

async function mineEntry(expression, reading, frequencies, pitches, rules, matched, entryIndex, popupSelectionText, formatId = null) {
    const idx = entryIndex || 0;
    const format = window.ankiFormats?.find(item => item.id === formatId);
    const glossaries = ankiGlossaries(idx, null, false, format?.definitions);
    const selectedDictionary = selectedDictionaries[idx]?.name || '';
    const needsAudio = format?.needsAudio ||
        (!popupSelectionText && format?.selectionFallbackNeedsAudio) ||
        (!selectedDictionary && format?.glossaryFallbackNeedsAudio);
    if (!audioUrls[idx] && window.audioSources?.length && needsAudio) {
        const selection = audioUrls;
        const defaultUrl = (await fetchAudioList(idx, true))[0]?.url || null;
        if (selection !== audioUrls) return;
        // A menu choice made during resolution takes priority over the default.
        selection[idx] ||= defaultUrl;
    }

    const audio = audioUrls[idx] || '';

    const payload = {
        expression,
        reading,
        matched,
        ...ankiFurigana(expression, reading),
        ...ankiTermDetails(expression, reading, frequencies, pitches, rules),
        ...glossaries,
        popupSelectionText,
        audio,
        selectedDictionary,
    };
    return await webkit.messageHandlers.mineEntry.postMessage({ formatId, payload });
}

function renderStructuredContent(parent, node, language = null, dictName = null, exporting = false, senses = null, exportOptions = null) {
    if (typeof node === 'string') {
        node.split(/\r?\n/).forEach((line, i) => {
            if (i > 0) {
                parent.appendChild(document.createElement('br'));
            }
            if (line) {
                if (!language && !parent.hasAttribute('lang')) {
                    const detected = getLanguageFromText(line, language);
                    if (detected) {
                        parent.setAttribute('lang', detected);
                    }
                }
                parent.appendChild(document.createTextNode(line));
            }
        });
        return;
    }

    if (Array.isArray(node)) {
        const isStringArray = node.every(item => typeof item === 'string');
        const insideSpan = parent.tagName === 'SPAN';
        if (isStringArray && node.length > 1 && !insideSpan) {
            const ul = document.createElement('ul');
            ul.classList.add('glossary-list');
            node.forEach(child => {
                const li = document.createElement('li');
                li.appendChild(document.createTextNode(child));
                ul.appendChild(li);
            });
            parent.appendChild(ul);
            return;
        }

        const items = node.map(item =>
                               item?.type === 'structured-content' ? item.content : item
                               );
        const isLinkArray = items.every(item => item?.tag === 'a');
        if (isLinkArray && node.length > 1) {
            const ul = document.createElement('ul');
            ul.classList.add('glossary-list');
            node.forEach(child => {
                const li = document.createElement('li');
                renderStructuredContent(li, child, language, dictName, exporting, senses, exportOptions);
                ul.appendChild(li);
            });
            parent.appendChild(ul);
            return;
        }

        node.forEach(child => renderStructuredContent(parent, child, language, dictName, exporting, senses, exportOptions));
        return;
    }

    if (!node || typeof node !== 'object') {
        return;
    }

    if (node.type === 'structured-content') {
        const container = document.createElement('span');
        container.classList.add('structured-content');
        parent.appendChild(container);
        renderStructuredContent(container, node.content, language, dictName, exporting, senses, exportOptions);
        return;
    }

    if (node.tag === 'img') {
        parent.appendChild(createDefinitionImage(node, dictName, exporting));
        return;
    }

    const tagName = node.tag || 'span';
    const element = document.createElement(tagName);
    const keepGlossScClass = !exporting || !exportOptions?.compact ||
        COMPACT_EXPORT_KEEP_GLOSS_SC_TAGS.has(tagName.toLowerCase()) ||
        exportOptions.referencedGlossSc?.has(tagName.toLowerCase());
    if (keepGlossScClass) {
        element.classList.add(`gloss-sc-${tagName}`);
    }
    let nextLanguage = language;

    if (node.href) {
        const dropInternalLookupHref = exporting && exportOptions?.compact &&
            typeof node.href === 'string' && node.href.startsWith('?query=');
        if (!dropInternalLookupHref) {
            element.setAttribute('href', node.href);
        }
        if (!exporting) {
            const isExternal = /^https?:\/\//i.test(node.href);
            element.onclick = async (e) => {
                e.preventDefault();
                e.stopPropagation();
                if (isExternal) {
                    openExternalLink(node.href);
                } else {
                    const i = node.href.indexOf('?');
                    const query = i < 0 ? null : new URLSearchParams(node.href.slice(i + 1)).get('query');
                    if (query) await lookupRedirect(query, result => redirect(result.count, 0, query, result.firstEntry, result.resultKey));
                }
            };
        }
    }

    if (node.title) {
        element.setAttribute('title', node.title);
    }

    if (node.lang) {
        element.setAttribute('lang', node.lang);
        nextLanguage = node.lang;
    }

    if (node.data) {
        // this is necessary to fix formatting in dicts like daijisen
        for (const [k, v] of Object.entries(node.data)) {
            const isCJK = /^[\u3000-\u9FFF\uF900-\uFAFF]/.test(k);
            element.setAttribute(`data-sc${isCJK ? '' : '-'}${toKebabCase(k)}`, v);
        }
    }

    if (node.style) {
        setStructuredContentElementStyle(element, node.style);
    }

    const sense = senses?.nodes.get(node);
    if (sense) attachSenseButton(element, sense, senses);
    if (node.content) {
        renderStructuredContent(element, node.content, nextLanguage, dictName, exporting, senses, exportOptions);
    }

    if (node.colSpan) {
        element.setAttribute('colspan', node.colSpan);
    }

    if (node.rowSpan) {
        element.setAttribute('rowspan', node.rowSpan);
    }

    if (tagName === 'table') {
        const container = document.createElement('div');
        container.classList.add('gloss-sc-table-container');
        container.appendChild(element);
        parent.appendChild(container);
        return;
    }

    parent.appendChild(element);
}

function isPartOfSpeech(tag) {
    return POS_TAGS.has(tag) || tag.startsWith('v5');
}

function parseTags(raw) {
    return (raw || '').split(' ').filter(Boolean);
}

function createGlossaryTags(tags, className = 'glossary-tags') {
    if (!tags?.length) {
        return null;
    }
    return el('div', { className }, tags.map(tag => el('span', { className: 'glossary-tag', textContent: tag })));
}

function createDeinflectionTag(tag) {
    return el('span', {
        className: 'deinflection-tag',
        textContent: tag.name,
        'data-description': tag.description,
        onclick() {
            showDescription(this);
        }
    });
}

function createFrequencyGroup(freqGroup) {
    const values = freqGroup.frequencies.map(f => f.displayValue || f.value).join(', ');
    return el('span', { className: 'frequency-group', 'data-details': freqGroup.dictionary }, [
        el('span', { className: 'frequency-dict-label', textContent: freqGroup.dictionary }),
        el('span', { className: 'frequency-values', textContent: values })
    ]);
}

function createHarmonicFrequencyTag(frequencies) {
    const rank = getFrequencyHarmonicRank(frequencies);
    return el('span', { className: 'frequency-group harmonic-frequency' }, [
        el('span', { className: 'frequency-dict-label', textContent: 'Average' }),
        el('span', { className: 'frequency-values', textContent: rank })
    ]);
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L350
function isMoraPitchHigh(moraIndex, pitchAccentValue) {
    if (typeof pitchAccentValue === 'string') {
        return pitchAccentValue[moraIndex] === 'H';
    }
    switch (pitchAccentValue) {
        case 0: return (moraIndex > 0);
        case 1: return (moraIndex < 1);
        default: return (moraIndex > 0 && moraIndex < pitchAccentValue);
    }
}

function getDownstepPositions(pitchString) {
    const downsteps = [];
    for (let index = 1; index < pitchString.length; index++) {
        if (pitchString[index - 1] === 'H' && pitchString[index] === 'L') {
            downsteps.push(index);
        }
    }
    if (!downsteps.length) {
        downsteps.push(pitchString.startsWith('L') ? 0 : -1);
    }
    return downsteps;
}

function pitchPattern(position, moraCount) {
    if (typeof position === 'string') return position;
    let pattern = '';
    for (let index = 0; index <= moraCount; index++) {
        pattern += isMoraPitchHigh(index, position) ? 'H' : 'L';
    }
    return pattern;
}

// https://github.com/yomidevs/yomitan/blob/c0c3702963c22e0f39fdd2f03deef6b15558a7f5/ext/js/language/ja/japanese.js#L138
const DIACRITIC_MAPPING = (() => {
    const kana = 'うゔ-かが-きぎ-くぐ-けげ-こご-さざ-しじ-すず-せぜ-そぞ-ただ-ちぢ-つづ-てで-とど-はばぱひびぴふぶぷへべぺほぼぽワヷ-ヰヸ-ウヴ-ヱヹ-ヲヺ-カガ-キギ-クグ-ケゲ-コゴ-サザ-シジ-スズ-セゼ-ソゾ-タダ-チヂ-ツヅ-テデ-トド-ハバパヒビピフブプヘベペホボポ';
    const mapping = new Map();
    for (let i = 0; i < kana.length; i += 3) {
        const character = kana[i];
        const dakuten = kana[i + 1];
        const handakuten = kana[i + 2];
        mapping.set(dakuten, { character, type: 'dakuten' });
        if (handakuten !== '-') {
            mapping.set(handakuten, { character, type: 'handakuten' });
        }
    }
    return mapping;
})();

// https://github.com/yomidevs/yomitan/blob/c0c3702963c22e0f39fdd2f03deef6b15558a7f5/ext/js/language/ja/japanese.js#L573
function getKanaDiacriticInfo(character) {
    const info = DIACRITIC_MAPPING.get(character);
    return typeof info !== 'undefined' ? { character: info.character, type: info.type } : null;
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L406
function getKanaMorae(text) {
    const morae = [];
    let i;
    for (const c of text) {
        if (SMALL_KANA_SET.has(c) && (i = morae.length) > 0) {
            morae[i - 1] += c;
        } else {
            morae.push(c);
        }
    }
    return morae;
}

// this might be unreliable
function isVerbOrAdjective(rules) {
    return rules?.some(tag => tag.startsWith('v') || tag.startsWith('adj-i')) ?? false;
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L366
function getPitchCategory(reading, pitchAccentValue, verbOrAdjective = false) {
    const downstep = typeof pitchAccentValue === 'string'
        ? getDownstepPositions(pitchAccentValue)[0]
        : pitchAccentValue;
    if (downstep === 0) {
        return 'heiban';
    }
    if (verbOrAdjective) {
        return downstep > 0 ? 'kifuku' : null;
    }
    if (downstep === 1) {
        return 'atamadaka';
    }
    if (downstep > 1) {
        const moraCount = getKanaMorae(reading).length;
        return downstep >= moraCount ? 'odaka' : 'nakadaka';
    }
    return null;
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/display/pronunciation-generator.js#L38
function createPitchHtml(reading, pitchValue, nasalPositions = [], devoicePositions = []) {
    const morae = getKanaMorae(reading);
    const nasalSet = new Set(nasalPositions);
    const devoiceSet = new Set(devoicePositions);
    const container = el('span', { className: 'pronunciation-text' });

    for (let i = 0; i < morae.length; i++) {
        const mora = morae[i];
        const isHigh = isMoraPitchHigh(i, pitchValue);
        const isHighNext = isMoraPitchHigh(i + 1, pitchValue);

        const moraSpan = el('span', {
            className: 'pronunciation-mora',
            'data-pitch': isHigh ? 'high' : 'low',
            'data-pitch-next': isHighNext ? 'high' : 'low'
        });

        if (nasalSet.has(i + 1)) {
            moraSpan.dataset.nasal = 'true';
            const characterInfo = getKanaDiacriticInfo(mora[0]);
            if (characterInfo !== null) {
                moraSpan.dataset.originalText = mora;
            }
            const group = el('span', { className: 'pronunciation-character-group' }, [
                el('span', { textContent: characterInfo !== null ? characterInfo.character : mora[0] }),
                el('span', { className: 'pronunciation-nasal-diacritic', textContent: '\u309a' }),
                el('span', { className: 'pronunciation-nasal-indicator' }),
            ]);
            moraSpan.appendChild(group);
            if (mora.length > 1) {
                moraSpan.appendChild(document.createTextNode(mora.slice(1)));
            }
        } else {
            moraSpan.appendChild(document.createTextNode(mora));
        }

        if (devoiceSet.has(i + 1)) {
            moraSpan.dataset.devoice = 'true';
            moraSpan.appendChild(el('span', { className: 'pronunciation-devoice-indicator' }));
        }

        moraSpan.appendChild(el('span', { className: 'pronunciation-mora-line' }));
        container.appendChild(moraSpan);
    }

    return container;
}

function createPitchGroup(pitchData, reading) {
    const container = el('div', { className: 'pitch-group', 'data-details': pitchData.dictionary });
    container.appendChild(el('span', { className: 'pitch-dict-label', textContent: pitchData.dictionary }));

    const list = el('ul', { className: 'pitch-entries' });
    pitchData.pitches?.forEach((accent) => {
        const li = el('li');
        const downsteps = typeof accent.position === 'string'
            ? getDownstepPositions(accent.position)
            : accent.position;
        li.appendChild(createPitchHtml(reading, accent.position, accent.nasal, accent.devoice));
        li.appendChild(document.createTextNode(` [${downsteps}]`));
        list.appendChild(li);
    });
    container.appendChild(list);

    return container;
}

function createTranscriptionGroup(transcriptionData) {
    const container = el('div', { className: 'transcription-group', 'data-details': transcriptionData.dictionary });
    container.appendChild(el('span', { className: 'pitch-dict-label', textContent: transcriptionData.dictionary }));

    const list = el('ul', { className: 'pitch-entries transcription-entries' });
    transcriptionData.transcriptions?.forEach((transcription) => {
        if (!transcription) return;
        const li = el('li');
        li.appendChild(el('span', { className: 'transcription-text', textContent: transcription }));
        list.appendChild(li);
    });
    container.appendChild(list);

    return container;
}

function createTags(entry) {
    const { deinflectionTraceRows, frequencies, pitches, reading, expression } = entry;
    const traceRows = (deinflectionTraceRows || []).filter(row => row?.length);
    const hasDeinflection = traceRows.length;
    const hasFrequencies = frequencies?.length;
    const pitchGroups = (pitches || []).filter(pitch => pitch?.pitches?.length);
    const transcriptionGroups = (pitches || []).filter(pitch => pitch?.transcriptions?.length);
    const hasPitches = pitchGroups.length;
    const hasTranscriptions = transcriptionGroups.length;

    if (!hasDeinflection && !hasFrequencies && !hasPitches && !hasTranscriptions && !window.showExpressionTags) {
        return null;
    }

    const container = el('div', { className: 'entry-tags' });

    if (window.showExpressionTags) {
        const exprRow = el('div', { className: 'tag-row expr-tag-row' });
        exprRow.appendChild(el('span', { className: 'expr-tag', textContent: expression }));
        if (reading && reading !== expression) {
            exprRow.appendChild(el('span', { className: 'expr-tag', textContent: reading }));
        }
        container.appendChild(exprRow);
    }

    if (hasDeinflection) {
        traceRows.forEach(row => {
            const deinflectionDiv = el('div', { className: 'tag-row' });
            row.forEach(tag => deinflectionDiv.appendChild(createDeinflectionTag(tag)));
            container.appendChild(deinflectionDiv);
        });
    }

    if (hasFrequencies) {
        if (window.harmonicFrequency) {
            const normalRow = el('div', { className: 'tag-row', style: 'display:none' });
            frequencies.forEach(freq => normalRow.appendChild(createFrequencyGroup(freq)));

            const harmonicRow = el('div', { className: 'tag-row' });
            harmonicRow.appendChild(createHarmonicFrequencyTag(frequencies));

            const toggle = () => {
                const swap = harmonicRow.style.display !== 'none';
                harmonicRow.style.display = swap ? 'none' : '';
                normalRow.style.display = swap ? '' : 'none';
            };

            normalRow.addEventListener('click', toggle);
            harmonicRow.addEventListener('click', toggle);
            container.appendChild(harmonicRow);
            container.appendChild(normalRow);
        } else {
            const freqContainer = el('div', { className: 'tag-row' });
            frequencies.forEach(freq => freqContainer.appendChild(createFrequencyGroup(freq)));
            container.appendChild(freqContainer);
        }
    }

    if (hasPitches) {
        const pitchContainer = el('div', { className: 'pitch-list' });
        if (window.deduplicatePitchAccents) {
            const seen = new Set();
            pitchGroups.forEach(pitch => {
                const moraCount = getKanaMorae(reading || '').length;
                const unique = pitch.pitches.filter(accent => {
                    const pattern = pitchPattern(accent.position, moraCount);
                    if (seen.has(pattern)) return false;
                    seen.add(pattern);
                    return true;
                });
                if (unique.length > 0) {
                    pitchContainer.appendChild(createPitchGroup({ dictionary: pitch.dictionary, pitches: unique }, reading));
                }
            });
        } else {
            pitchGroups.forEach(pitch => pitchContainer.appendChild(createPitchGroup(pitch, reading)));
        }
        container.appendChild(pitchContainer);
    }

    if (hasTranscriptions) {
        const transcriptionContainer = el('div', { className: 'pitch-list transcription-list' });
        transcriptionGroups.forEach(transcription => transcriptionContainer.appendChild(createTranscriptionGroup(transcription)));
        container.appendChild(transcriptionContainer);
    }

    return container;
}

async function fetchAudioSources(source, expression, reading) {
    const template = typeof source === 'string' ? source : source?.url;
    if (!template) {
        return [];
    }
    const url = template
        .replace('{term}', encodeURIComponent(expression))
        .replace('{reading}', encodeURIComponent(reading));
    try {
        const audioRequestUrl = window.audioRequestEndpoint
            ? `${window.audioRequestEndpoint}?url=${encodeURIComponent(url)}`
            : `audio://?url=${encodeURIComponent(url)}`;
        const response = await fetch(audioRequestUrl);
        const data = await response.json();
        if (data.type !== 'audioSourceList') {
            return [];
        }
        return (data.audioSources || []).filter(candidate => candidate?.url);
    } catch {
        return [];
    }
}

async function fetchAudioList(entryIndex, firstMatchOnly = false) {
    const entry = window.lookupEntries?.[entryIndex];
    const sources = window.audioSources;
    if (!entry || !sources?.length) {
        return [];
    }

    // Share each source request, not a promise for the complete menu: default
    // playback/mining must not wait for lower-priority sources after a hit.
    const requests = audioLists[entryIndex] ||= [];
    const list = [];
    for (let index = 0; index < sources.length; index++) {
        const source = sources[index];
        requests[index] ||= fetchAudioSources(source, entry.expression, entry.reading);
        const candidates = await requests[index];
        const sourceName = typeof source === 'string' ? 'Audio' : (source.name || 'Audio');
        candidates.forEach(candidate => list.push({
            name: candidate.name ? `${sourceName}: ${candidate.name}` : sourceName,
            url: candidate.url,
        }));
        if (firstMatchOnly && list.length) {
            break;
        }
    }
    return list;
}

async function getAudioMenu(entryIndex) {
    const list = await fetchAudioList(entryIndex);
    const counts = {};
    return {
        names: list.map(candidate => {
            counts[candidate.name] = (counts[candidate.name] || 0) + 1;
            return counts[candidate.name] > 1
                ? `${candidate.name} ${counts[candidate.name]}`
                : candidate.name;
        }),
        selected: list.findIndex(candidate => candidate.url === audioUrls[entryIndex]),
    };
}

function closeAudioCandidateMenu() {
    activeAudioCandidateMenu?.menu?.remove();
    activeAudioCandidateMenu?.scrim?.remove();
    activeAudioCandidateMenu = null;
}

async function showAudioCandidateMenu(entryIndex, anchor) {
    if (!anchor?.isConnected) return;
    closeAudioCandidateMenu();
    const generation = audioStateGeneration;
    const entry = window.lookupEntries?.[entryIndex];
    const sources = entry ? (window.audioSources || []) : [];
    const requests = audioLists[entryIndex] ||= [];
    const scrim = el('div', { className: 'audio-candidate-menu-scrim' });
    const menu = el('div', { className: 'audio-candidate-menu' });
    const groups = sources.map(source => {
        const name = typeof source === 'string' ? 'Audio' : (source.name || 'Audio');
        const container = el('div');
        container.appendChild(el('button', {
            className: 'audio-candidate-menu-item',
            textContent: `${name}: ${window.audioLoadingText || 'Loading...'}`,
            disabled: true,
        }));
        menu.appendChild(container);
        return { name, container, candidates: null, buttons: [] };
    });
    const stopMenuEvent = event => event.stopPropagation();
    menu.addEventListener('pointerdown', stopMenuEvent);
    menu.addEventListener('click', stopMenuEvent);
    scrim.addEventListener('pointerdown', event => {
        event.preventDefault();
        event.stopPropagation();
        closeAudioCandidateMenu();
    });
    document.body.appendChild(scrim);
    document.body.appendChild(menu);
    activeAudioCandidateMenu = { menu, scrim };

    const isCurrent = () => generation === audioStateGeneration &&
        activeAudioCandidateMenu?.menu === menu && anchor.isConnected;
    const updateMenu = () => {
        if (!isCurrent()) return;
        const counts = {};
        groups.forEach(group => group.candidates?.forEach((candidate, index) => {
            const name = candidate.name ? `${group.name}: ${candidate.name}` : group.name;
            counts[name] = (counts[name] || 0) + 1;
            group.buttons[index].textContent = counts[name] > 1 ? `${name} ${counts[name]}` : name;
            group.buttons[index].setAttribute('data-selected', String(candidate.url === audioUrls[entryIndex]));
        }));
        if (groups.every(group => group.candidates?.length === 0)) {
            menu.replaceChildren(el('button', {
                className: 'audio-candidate-menu-item',
                textContent: window.noAudioFoundText || 'No audio found',
                disabled: true,
            }));
        }
        requestAnimationFrame(() => {
            if (!isCurrent()) return;
            const anchorRect = anchor.getBoundingClientRect();
            const visualViewportWidth = window.innerWidth || document.documentElement.clientWidth || 320;
            const visualViewportHeight = window.innerHeight || document.documentElement.clientHeight || 480;
            const anchorPoint = popupGeometry.visualViewportPointToLayout(anchorRect.right, anchorRect.bottom);
            const anchorTop = popupGeometry.visualViewportPointToLayout(anchorRect.left, anchorRect.top).y;
            const viewport = popupGeometry.visualViewportPointToLayout(visualViewportWidth, visualViewportHeight);
            const spaceAbove = Math.max(0, anchorTop - 4 - 8);
            const spaceBelow = Math.max(0, viewport.y - 8 - anchorPoint.y - 4);
            const openBelow = spaceBelow >= spaceAbove;
            const availableHeight = openBelow ? spaceBelow : spaceAbove;
            // Keep the trigger uncovered as asynchronous candidates grow the menu.
            menu.style.maxHeight = `${availableHeight}px`;
            const availableWidth = Math.max(0, viewport.x - 16);
            menu.style.minWidth = `${Math.min(180, availableWidth)}px`;
            menu.style.maxWidth = `${Math.min(280, availableWidth)}px`;
            const menuWidth = menu.offsetWidth || 220;
            const menuHeight = menu.offsetHeight || Math.min(Math.max(1, sources.length) * 40, availableHeight);
            menu.style.left = `${Math.max(8, Math.min(anchorPoint.x - menuWidth, viewport.x - menuWidth - 8))}px`;
            menu.style.top = `${openBelow ? anchorPoint.y + 4 : anchorTop - 4 - menuHeight}px`;
        });
    };
    updateMenu();
    await Promise.all(sources.map(async (source, index) => {
        requests[index] ||= fetchAudioSources(source, entry.expression, entry.reading);
        const candidates = await requests[index];
        if (!isCurrent()) return;
        const group = groups[index];
        group.candidates = candidates;
        group.buttons = candidates.map(candidate => {
            const item = el('button', { className: 'audio-candidate-menu-item' });
            item.addEventListener('click', event => {
                event.preventDefault();
                event.stopPropagation();
                if (!isCurrent()) return;
                // Bind the URL, not a list index that can shift as sources finish.
                audioSelectionVersions[entryIndex] = (audioSelectionVersions[entryIndex] || 0) + 1;
                audioUrls[entryIndex] = candidate.url;
                closeAudioCandidateMenu();
                playEntryAudio(entryIndex);
            });
            return item;
        });
        group.container.replaceChildren(...group.buttons);
        updateMenu();
    }));
}

function resetAudioCandidateState() {
    audioUrls = {};
    audioLists = {};
    audioSelectionVersions = {};
    audioStateGeneration++;
    closeAudioCandidateMenu();
}

function playWordAudio(audioUrl) {
    const playHandler = window.webkit?.messageHandlers?.playWordAudio;
    if (!playHandler) {
        return false;
    }

    try {
        playHandler.postMessage({
            url: audioUrl,
            mode: window.audioPlaybackMode || 'interrupt'
        });
        return true;
    } catch {
        return false;
    }
}

function createButtonSlot(kind, entryIndex, enabled = true, formatId = null, formatIcon = 'square') {
    const slot = el('button', {
        className: 'button-slot',
        'data-kind': kind,
        'data-entry-index': entryIndex,
        'data-enabled': String(enabled),
        'data-format-id': formatId || '',
        'data-format-icon': formatIcon
    });
    slot.type = 'button';
    slot.setAttribute('aria-label', kind === 'audio' ? 'Play audio' : kind === 'notes' ? 'Show Anki notes' : 'Add to Anki');
    let audioLongPressTimer = null;
    let audioLongPressed = false;
    let audioPointerStart = null;
    const cancelAudioLongPress = () => {
        clearTimeout(audioLongPressTimer);
        audioLongPressTimer = null;
        audioPointerStart = null;
    };
    if (kind === 'audio') {
        slot.addEventListener('pointerdown', event => {
            if (slot.dataset.enabled === 'false') return;
            audioLongPressed = false;
            audioPointerStart = { x: event.clientX, y: event.clientY };
            audioLongPressTimer = setTimeout(() => {
                audioLongPressTimer = null;
                audioLongPressed = true;
                showAudioCandidateMenu(entryIndex, slot);
            }, 400);
        });
        slot.addEventListener('pointermove', event => {
            if (!audioPointerStart) return;
            if (Math.abs(event.clientX - audioPointerStart.x) > 10 || Math.abs(event.clientY - audioPointerStart.y) > 10) {
                cancelAudioLongPress();
            }
        });
        slot.addEventListener('pointerup', cancelAudioLongPress);
        slot.addEventListener('pointercancel', cancelAudioLongPress);
        slot.addEventListener('contextmenu', event => {
            event.preventDefault();
            event.stopPropagation();
            if (!audioLongPressed) {
                audioLongPressed = true;
                showAudioCandidateMenu(entryIndex, slot);
            }
        });
    }
    slot.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        if (slot.dataset.enabled === 'false') { return; }
        if (kind === 'audio') {
            if (audioLongPressed) {
                audioLongPressed = false;
                return;
            }
            playEntryAudio(entryIndex);
        } else if (kind === 'mine') {
            const parent = slot.parentElement;
            const buttonsContainer = parent?.className === 'anki-format-actions'
                ? parent.parentElement
                : parent;
            mineEntryAtIndex(entryIndex, formatId, buttonsContainer);
        } else if (kind === 'notes') {
            showNotesAtIndex(entryIndex, formatId);
        }
    });
    slot.appendChild(el('span', { className: 'button-slot-icon' }));
    applyButtonSlotVisualState(slot);
    return slot;
}

function getButtonSlot(kind, entryIndex, formatId = null) {
    const formatSelector = formatId ? `[data-format-id="${formatId}"]` : '';
    return document.querySelector(`.button-slot[data-kind="${kind}"][data-entry-index="${entryIndex}"]${formatSelector}`);
}

function updateButtonSlot(slot, changes) {
    // History retains detached result nodes, including completed Anki actions.
    if (!slot) { return; }
    if ('state' in changes) { slot.dataset.state = changes.state; }
    if ('enabled' in changes) { slot.dataset.enabled = String(changes.enabled); }
    applyButtonSlotVisualState(slot);
}

function setButtonSlotHidden(slot, hidden) {
    if (!slot) { return; }
    slot.hidden = hidden;
    slot.style.display = hidden ? 'none' : '';
}

function applyButtonSlotVisualState(slot) {
    if (!slot) { return; }
    const kind = slot.dataset.kind;
    const mined = kind === 'mine' && window.allowDupes && window.preventAccidentalDuplicates && slot.dataset.mined === 'true';
    const state = mined ? 'duplicate' : (slot.dataset.state || 'default');
    const baseEnabled = slot.dataset.enabled !== 'false' && !mined;
    const enabled = baseEnabled && slot.dataset.mining !== 'true';
    slot.dataset.state = state;
    slot.dataset.enabled = String(baseEnabled);
    const formatIcon = (slot.dataset.formatIcon || 'square').replace('-small', '');
    const iconName = kind === 'audio'
        ? (state === 'error' ? 'volume_off' : 'volume_up')
        : kind === 'notes' ? 'search'
        : formatIcon === 'circle' ? (state === 'duplicate' ? 'check_circle' : 'add_circle')
        : formatIcon === 'diamond' ? (state === 'duplicate' ? 'diamond_fill' : 'diamond')
        : (state === 'duplicate' ? 'check_box' : 'add_box');
    slot.disabled = !enabled;
    slot.classList?.toggle?.('button-slot-small', slot.dataset.formatIcon?.endsWith('-small'));
    slot.style.setProperty('--button-icon-url', `url("https://appassets.androidplatform.net/popup/icons/${iconName}.svg")`);
}

async function playEntryAudio(entryIndex, sourceIndex = null) {
    const entry = window.lookupEntries?.[entryIndex];
    if (!entry) { return; }
    const audioSlot = getButtonSlot('audio', entryIndex);

    if (sourceIndex !== null) {
        audioSelectionVersions[entryIndex] = (audioSelectionVersions[entryIndex] || 0) + 1;
    }
    if (sourceIndex !== null || !audioUrls[entryIndex]) {
        const selection = audioUrls;
        const selectionVersion = audioSelectionVersions[entryIndex] || 0;
        const list = await fetchAudioList(entryIndex, sourceIndex === null);
        if (selection !== audioUrls || selectionVersion !== (audioSelectionVersions[entryIndex] || 0)) return;
        selection[entryIndex] = list[sourceIndex ?? 0]?.url || null;
    }
    if (!audioUrls[entryIndex] || !playWordAudio(audioUrls[entryIndex])) {
        updateButtonSlot(audioSlot, { state: 'error' });
        setTimeout(() => updateButtonSlot(audioSlot, { state: 'default' }), 1500);
    }
}

function duplicateValuesForEntry(entry, entryIndex) {
    const { furigana, furiganaPlain } = ankiFurigana(entry?.expression || '', entry?.reading || '');
    const selection = getPopupSelectionText();
    const values = {
        '{expression}': entry?.expression || '',
        '{reading}': entry?.reading || '',
        '{furigana}': furigana,
        '{furigana-plain}': furiganaPlain,
        '{popup-selection-text}': selection,
        '{sentence}': entry?.matched || ''
    };
    // The two independent selections may require different inputs for the same first field.
    const selectedDictionary = window.usesSelectedGlossary ? selectedDictionaries[entryIndex]?.name || '' : '';
    if (window.usesSelectedGlossary) values['{selected-glossary}'] = '';
    if (window.usesSelectedSense) values['{selected-sense}'] = '';
    const needs = input => (!selection && window.selectionPreview === input) ||
        (!selectedDictionary && window.glossaryPreview === input);
    const details = {};
    if (entry && window.lookupEntries?.[entryIndex] === entry) {
        const previewSense = window.usesSelectedSense && selectedSenses[entryIndex];
        if (needs('Glossaries') || previewSense) {
            const senseOnly = !needs('Glossaries') && !selectedDictionary;
            const { glossary, glossaryFirst, singleGlossaries, selectedSenseHtml } = ankiGlossaries(entryIndex, null, senseOnly);
            if (previewSense) details.selectedSenseHtml = selectedSenseHtml;
            if (needs('Glossaries')) Object.assign(details, { glossary, glossaryFirst, singleGlossaries, selectedDictionary });
            else if (selectedDictionary) Object.assign(details, { singleGlossaries, selectedDictionary });
        } else if (selectedDictionary) {
            details.selectedDictionary = selectedDictionary;
            details.singleGlossaries = ankiGlossaries(entryIndex, selectedDictionary).singleGlossaries;
        }
    }
    if (entry && needs('TermDetails')) {
        const { expression, reading, frequencies, pitches, rules } = entry;
        Object.assign(details, ankiTermDetails(expression, reading, frequencies, pitches, rules));
    }
    if (Object.keys(details).length) values.selectionDetails = JSON.stringify(details);
    return values;
}

function duplicateStateForFormat(states, formatId) {
    const state = states?.[formatId];
    if (typeof state === 'boolean') return state;
    return typeof state?.isDuplicate === 'boolean' ? state.isDuplicate : null;
}

async function mineEntryAtIndex(entryIndex, formatId, buttonsContainer = null) {
    const entry = window.lookupEntries?.[entryIndex];
    if (!entry) { return; }
    const { expression, reading, frequencies, pitches, rules, matched } = entry;
    const formats = Array.isArray(window.ankiFormats) ? window.ankiFormats : [];
    const mineSlot = buttonSlotInContainer(buttonsContainer, 'mine', entryIndex, formatId);
    if (!mineSlot || mineSlot.disabled) return;
    buttonsContainer ??= mineSlot.parentElement?.parentElement;
    const preventAccidentalDuplicates = window.allowDupes && window.preventAccidentalDuplicates;
    const mineSlots = formats.map(format => buttonSlotInContainer(buttonsContainer, 'mine', entryIndex, format.id)).filter(Boolean);

    lastSelection = getPopupSelectionText();
    const minedDuplicateValues = duplicateValuesForEntry(entry, entryIndex);
    mineSlots.forEach(slot => {
        slot.dataset.mining = 'true';
        applyButtonSlotVisualState(slot);
    });

    let mined = false;
    try {
        mined = await mineEntry(expression, reading, frequencies, pitches, rules, matched, entryIndex, lastSelection, formatId);
    } catch {
        mined = false;
    }
    mineSlots.forEach(slot => { delete slot.dataset.mining; });
    if (mined && preventAccidentalDuplicates) {
        mineSlot.dataset.mined = 'true';
        updateButtonSlot(mineSlot, { state: 'duplicate', enabled: false });
    }
    if (!mined) {
        if (preventAccidentalDuplicates) {
            // Re-apply each slot's latest underlying state (including any fresh duplicate check that
            // arrived while mining was in flight) without needing a second request to a failing backend.
            mineSlots.forEach(slot => applyButtonSlotVisualState(slot));
        } else {
            // Re-apply sibling buttons' latest state (honoring any fresh duplicate check during mining)
            // so a failure on one format never locks out other formats or clobbers fresh duplicate states.
            mineSlots.forEach(slot => {
                if (slot !== mineSlot) {
                    applyButtonSlotVisualState(slot);
                }
            });
            updateButtonSlot(mineSlot, { state: 'error', enabled: false });
        }
        return;
    }
    const checkDuplicate = () => {
        const values = window.lookupEntries?.[entryIndex] === entry
            ? duplicateValuesForEntry(entry, entryIndex)
            : minedDuplicateValues;
        return refreshAnkiDuplicateStates(entryIndex, buttonsContainer, entry, values);
    };

    if (window.useAnkiConnect) {
        await checkDuplicate();
    } else {
        setTimeout(checkDuplicate, 1000);
    }
}

async function showNotesAtIndex(entryIndex, formatId) {
    const entry = window.lookupEntries?.[entryIndex];
    if (!entry || !formatId) return false;
    return await webkit.messageHandlers.showNotes.postMessage({
        formatId,
        values: duplicateValuesForEntry(entry, entryIndex)
    });
}

function appendAnkiFormatButtons(container, entryIndex) {
    const formats = Array.isArray(window.ankiFormats) ? window.ankiFormats : [];
    formats.forEach((format, index) => {
        const placement = index === 0 ? 'leading' : 'above';
        const actions = el('span', {
            className: 'anki-format-actions',
            'data-format-id': format.id,
            'data-notes-placement': placement,
        });
        const mineButton = createButtonSlot(
            'mine',
            entryIndex,
            Boolean(window.ankiBackendAvailable && format.isValid),
            format.id,
            format.icon,
        );
        const notesButton = createButtonSlot('notes', entryIndex, true, format.id, format.icon);
        setButtonSlotHidden(notesButton, true);
        if (placement === 'leading') {
            actions.appendChild(notesButton);
            actions.appendChild(mineButton);
        } else {
            notesButton.dataset.placement = 'above';
            actions.appendChild(mineButton);
            actions.appendChild(notesButton);
        }
        container.appendChild(actions);
    });
    return formats;
}

function buttonSlotInContainer(container, kind, entryIndex, formatId) {
    const pending = Array.from(container?.children || []);
    let local = null;
    while (pending.length && !local) {
        const child = pending.shift();
        if (
            child?.dataset?.kind === kind &&
            child.dataset.entryIndex === String(entryIndex) &&
            child.dataset.formatId === (formatId || '')
        ) {
            local = child;
        } else {
            pending.push(...Array.from(child?.children || []));
        }
    }
    return container ? (local || null) : getButtonSlot(kind, entryIndex, formatId);
}

function syncShowNotesButton(container, entryIndex, format, visible) {
    const existing = buttonSlotInContainer(container, 'notes', entryIndex, format.id);
    setButtonSlotHidden(existing, !visible);
}

async function refreshAnkiDuplicateStates(
    entryIndex,
    buttonsContainer,
    entry = window.lookupEntries?.[entryIndex],
    precomputedValues = null,
) {
    const formats = Array.isArray(window.ankiFormats) ? window.ankiFormats : [];
    if (!entry) return false;
    if (formats.length === 0) return false;
    const request = {};
    ankiDuplicateRequests.set(buttonsContainer, request);
    let states;
    try {
        const values = precomputedValues ?? duplicateValuesForEntry(entry, entryIndex);
        states = await webkit.messageHandlers.duplicateCheck.postMessage(values);
    } catch {
        states = null;
    }
    if (ankiDuplicateRequests.get(buttonsContainer) !== request) return false;
    formats.forEach((format) => {
        const mineSlot = buttonSlotInContainer(buttonsContainer, 'mine', entryIndex, format.id);
        const isDuplicate = duplicateStateForFormat(states, format.id);
        if (isDuplicate === null) {
            updateButtonSlot(mineSlot, { state: 'error', enabled: false });
            syncShowNotesButton(buttonsContainer, entryIndex, format, false);
            return;
        }
        updateButtonSlot(mineSlot, {
            state: isDuplicate ? 'duplicate' : 'default',
            enabled: Boolean(
                window.ankiBackendAvailable &&
                format.isValid &&
                !(isDuplicate && !window.allowDupes)
            ),
        });
        syncShowNotesButton(
            buttonsContainer,
            entryIndex,
            format,
            Boolean(isDuplicate && (states[format.id]?.hasRemoteNote ?? isDuplicate) && !window.disableShowNotes),
        );
    });
    return states !== null;
}

const ankiDuplicateRequests = new WeakMap();

function refreshVisibleAnkiDuplicates() {
    for (const container of document.querySelectorAll('.header-buttons')) {
        const button = container.querySelector('.button-slot[data-kind="mine"]');
        if (button) refreshAnkiDuplicateStates(Number(button.dataset.entryIndex), container);
    }
}

function createEntryHeader(entry, idx) {
    const { expression, reading } = entry;
    const header = el('div', { className: 'entry-header' });

    const expressionSpan = el('span', { className: 'expression' });
    let needsScroll = false;
    if (reading && reading !== expression) {
        needsScroll = buildFuriganaEl(expressionSpan, expression, reading);
    } else {
        expressionSpan.append(...wrapKanji(expression));
    }
    if (needsScroll) {
        const expressionScroll = el('div', { className: 'expression-scroll' });
        expressionScroll.appendChild(expressionSpan);
        header.appendChild(expressionScroll);
        // WebView stops checking touch-action at this nested scroll container,
        // even when the whole word fits. Fonts and header buttons can resize either side.
        const popupTouchAction = document.documentElement.style.touchAction;
        if (popupTouchAction && typeof ResizeObserver === 'function') {
            const observer = new ResizeObserver(() => {
                const overflows = expressionScroll.scrollWidth > expressionScroll.clientWidth;
                expressionScroll.style.touchAction = overflows ? '' : popupTouchAction;
            });
            observer.observe(expressionScroll);
            observer.observe(expressionSpan);
        }
    } else {
        header.appendChild(expressionSpan);
    }

    const buttonsContainer = el('div', { className: 'header-buttons' });

    appendAnkiFormatButtons(buttonsContainer, idx);
    refreshAnkiDuplicateStates(idx, buttonsContainer);

    if (window.audioSources?.length) {
        buttonsContainer.appendChild(createButtonSlot('audio', idx));
    }

    header.appendChild(buttonsContainer);

    return header;
}

function createGlossarySection(dictName, contents, isFirst, entryIdx, headword = '') {
    const details = el('details', { className: 'glossary-group' });
    const collapsed = window.collapseMode === 'Collapse All'
        || (window.collapseMode === 'Custom' && window.collapsedDictionaries.includes(dictName));
    details.open = !collapsed || (window.expandFirstDictionary && isFirst);

    const summary = el('summary', { className: 'dict-label' });
    summary.appendChild(el('span', { className: 'dict-name', textContent: dictName }));
    let timer = null, longPressed = false;
    const toggleSelection = () => {
        longPressed = true;
        const selected = selectedDictionaries[entryIdx];
        selected?.label.classList.remove('selected');
        if (selected?.name === dictName) {
            delete selectedDictionaries[entryIdx];
        } else {
            selectedDictionaries[entryIdx] = { name: dictName, label: summary };
            summary.classList.add('selected');
        }
        if (window.usesSelectedGlossary) {
            const buttons = details.parentElement?.querySelector('.header-buttons');
            if (buttons) refreshAnkiDuplicateStates(entryIdx, buttons);
        }
    };
    summary.addEventListener('pointerdown', () => {
        longPressed = false;
        clearTimeout(timer);
        const generation = renderGeneration;
        timer = setTimeout(() => {
            if (generation === renderGeneration && summary.isConnected !== false) toggleSelection();
        }, 400);
    });
    const cancel = () => { clearTimeout(timer); };
    summary.addEventListener('pointerup', cancel);
    summary.addEventListener('pointercancel', cancel);
    summary.addEventListener('click', (e) => {
        e.preventDefault();
        if (longPressed) {
            return;
        }
        details.open = !details.open;
    });
    details.appendChild(summary);

    const dictWrapper = document.createElement('div');
    dictWrapper.setAttribute('data-dictionary', dictName);

    const sectionState = {
        dictName,
        entryIdx,
        entryVersion: activeEntrySetVersion,
        headword: headword || window.lookupEntries?.[entryIdx]?.expression || '',
        details,
        summary,
        dictWrapper,
        anchors: [],
        items: null,
        lastViewedSenseId: null,
        lastFilterGroup: 'all',
        lastListScrollTop: 0,
        lastQuery: '',
    };
    senseSectionStates.set(details, sectionState);

    const dictStyle = window.dictionaryStyles?.[dictName] ?? '';
    dictWrapper.appendChild(el('style', {
        textContent: `
            :where(div)[data-dictionary="${dictName}"] {
                color: var(--text-color);
                ${dictStyle}
            }
        `.trim()
    }));
    window.hoshiPopupPrewarmFonts?.();

    const termTags = [...new Set(parseTags(contents[0]?.termTags))];
    const renderContent = (parent, item) => {
        if (!item.senses?.length) {
            try {
                renderStructuredContent(parent, JSON.parse(item.content), null, dictName);
            } catch {
                renderStructuredContent(parent, item.content, null, dictName);
            }
            return;
        }
        const root = parseGlossaryContent(item.content);
        // Resolve only the supplied paths, without allocating a path per rendered node.
        const context = { nodes: new Map(), item, entryIdx, sectionState };
        for (const sense of item.senses) {
            if (!sense.nodePath.length) attachSenseButton(parent, sense, context);
            else {
                const node = senseNode(root, sense.nodePath);
                if (node && typeof node === 'object') context.nodes.set(node, sense);
            }
        }
        renderStructuredContent(parent, root, null, dictName, false, context);
    };

    const termTagsRow = createGlossaryTags(termTags);
    if (termTagsRow) {
        dictWrapper.appendChild(termTagsRow);
    }

    if (contents.length > 1) {
        const ol = el('ol');
        let prevTags = null;
        contents.forEach((item) => {
            const li = el('li');
            const parsedTags = parseTags(item.definitionTags).filter(tag => !NUMERIC_TAG.test(tag));
            const posTags = [...new Set(parsedTags.filter(isPartOfSpeech))].sort();
            const currentTags = JSON.stringify(posTags);
            const filteredTags = parsedTags.filter(tag => !isPartOfSpeech(tag) || !(prevTags !== null && prevTags === currentTags));
            const tags = createGlossaryTags(filteredTags);
            if (tags) {
                li.appendChild(tags);
            }
            const content = el('div', { className: 'glossary-content' });
            renderContent(content, item);
            li.appendChild(content);
            ol.appendChild(li);
            prevTags = currentTags;
        });
        dictWrapper.appendChild(ol);
    } else {
        contents.forEach((item) => {
            const wrapper = el('div');
            const tags = createGlossaryTags(parseTags(item.definitionTags).filter(tag => !NUMERIC_TAG.test(tag)));
            if (tags) {
                wrapper.appendChild(tags);
            }
            const content = el('div', { className: 'glossary-content' });
            renderContent(content, item);
            wrapper.appendChild(content);
            dictWrapper.appendChild(wrapper);
        });
    }

    details.appendChild(dictWrapper);
    if (sectionState.anchors.length >= SENSE_NAV_MIN_SENSES) {
        details.dataset.hasSenseNav = 'true';
        const navBtn = el('button', {
            type: 'button',
            className: 'sense-nav-btn',
            textContent: `≡ ${sectionState.anchors.length}`,
        });
        navBtn.setAttribute('aria-label', `Sense directory (${sectionState.anchors.length})`);
        const stopSummaryGesture = (e) => { e.stopPropagation(); };
        const cancelAndStopSummaryGesture = (e) => {
            cancel();
            e.stopPropagation();
        };
        navBtn.addEventListener('pointerdown', stopSummaryGesture);
        navBtn.addEventListener('pointerup', cancelAndStopSummaryGesture);
        navBtn.addEventListener('pointercancel', cancelAndStopSummaryGesture);
        navBtn.addEventListener('touchstart', stopSummaryGesture, { passive: true });
        navBtn.addEventListener('touchend', stopSummaryGesture, { passive: true });
        navBtn.addEventListener('click', (e) => {
            e.preventDefault();
            e.stopPropagation();
            openSenseNavigator(sectionState);
        });
        summary.appendChild(navBtn);
    }
    return details;
}

const backStack = [];
const forwardStack = [];
let pendingHistoryRestore = null;

function replaceHostEntrySet(resultKey = null) {
    senseRootKey = null;
    pendingSenseRedirect = null;
    hostEntrySetVersion++;
    activeEntrySetVersion = hostEntrySetVersion;
    hostResultKey = resultKey;
}

window.resetPopupResults = function() {
    closeSenseNavigator();
    clearActiveSenseNavTarget();
    senseJumpGeneration++;
    renderSourceText(null);
    renderGeneration++;
    finishPopupReveal?.();
    replaceHostEntrySet();
    popupTermNavigator.reset();
    flushPendingHistoryRestore();
    backStack.length = 0;
    forwardStack.length = 0;
    pendingHistoryRestore = null;
    pendingScrollTarget = null;
    window.lookupEntries = undefined;
    window.entryCount = 0;
    resetAudioCandidateState();
    selectedDictionaries = {};
    selectedSenses = {};
    resetDictionaryMediaObserver();
    document.getElementById('entries-container')?.replaceChildren();
    popupGeometry.setScrollTop(0);
    window.hoshiPostPopupScrollState?.();
};

function appendPendingHistoryRestore(flush = false) {
    const pending = pendingHistoryRestore;
    if (!pending) {
        return;
    }
    const count = flush ? pending.nodes.length : Math.min(2, pending.nodes.length);
    const chunk = pending.nodes.splice(0, count);
    if (chunk.length) {
        pending.container.append(...chunk);
        observePendingDictionaryMedia(pending.container);
        applyHoshiPopupThemeOverrides(pending.container);
        popupTermNavigator.entryRendered();
    }
    if (!pending.nodes.length) {
        pendingHistoryRestore = null;
        return;
    }
    if (!flush) {
        setTimeout(() => appendPendingHistoryRestore(), 16);
    }
}

function flushPendingHistoryRestore() {
    appendPendingHistoryRestore(true);
}

async function lookupRedirect(query, apply) {
    const generation = ++lookupNavigationGeneration;
    closeSenseNavigator();
    pendingSenseRedirect = generation;
    let result;
    try {
        result = await webkit.messageHandlers.lookupRedirect.postMessage(query, hostResultKey);
    } finally {
        if (pendingSenseRedirect === generation) pendingSenseRedirect = null;
    }
    if (!result?.firstEntry || generation !== lookupNavigationGeneration) return;

    // Keep serving the previous result set until the iframe accepts the redirect.
    // The commit reaches the native bridge before this render requests later entries.
    webkit.messageHandlers.lookupRedirectCommitted.postMessage(result.resultKey);
    apply(result);
}

function redirect(count, scrollTop = 0, query = null, firstEntry = null, resultKey = null) {
    closeSenseNavigator();
    clearActiveSenseNavTarget();
    senseJumpGeneration++;
    lookupNavigationGeneration++;
    popupTermNavigator.reset();
    flushPendingHistoryRestore();
    resetDictionaryMediaObserver();
    backStack.push(snapshot());
    if (sourceTextContext) {
        applySourceTextContext({
            ...sourceTextContext,
            matchStart: null,
            matchLength: 0,
            sentenceOffset: query && sourceTextContext.text.endsWith(query) ? sourceTextContext.text.length - query.length : null,
        });
    }
    forwardStack.length = 0;
    replaceHostEntrySet(resultKey);
    window.lookupEntries = firstEntry ? [firstEntry] : undefined;
    window.entryCount = count;
    resetAudioCandidateState();
    selectedDictionaries = {};
    selectedSenses = {};
    document.getElementById('entries-container').innerHTML = '';
    window.renderPopup();
    const navGen = lookupNavigationGeneration;
    pendingScrollTarget = { navGen, scrollTop };
    requestAnimationFrame(() => {
        if (navGen !== lookupNavigationGeneration) return;
        popupGeometry.setScrollTop(scrollTop);
        requestAnimationFrame(() => {
            if (navGen !== lookupNavigationGeneration) return;
            popupGeometry.setScrollTop(scrollTop);
            // A source-strip redirect may keep the same scroll position and fire no scroll event.
            window.hoshiPostPopupScrollState?.();
            if (pendingScrollTarget?.navGen === navGen) pendingScrollTarget = null;
        });
    });
}

function buildKanjiEntry(data) {
    const entry = el('div', { className: 'entry kanji-entry' });
    const header = el('div', { className: 'entry-header' });
    header.appendChild(el('span', { className: 'kanji', textContent: data.character }));
    entry.appendChild(header);

    (data.entries || []).forEach((kanjiDictionary) => {
        const details = el('details', { className: 'glossary-group', open: true });
        const summary = el('summary', { className: 'dict-label' });
        summary.appendChild(el('span', { className: 'dict-name', textContent: kanjiDictionary.dictName }));
        details.appendChild(summary);

        const dictionary = el('div', { 'data-dictionary': kanjiDictionary.dictName });
        const content = el('div', { className: 'glossary-content' });
        if (kanjiDictionary.onyomi) {
            content.appendChild(el('div', {}, [
                el('span', { className: 'kanji-reading-label', textContent: '音' }),
                document.createTextNode(kanjiDictionary.onyomi),
            ]));
        }
        if (kanjiDictionary.kunyomi) {
            content.appendChild(el('div', {}, [
                el('span', { className: 'kanji-reading-label', textContent: '訓' }),
                document.createTextNode(kanjiDictionary.kunyomi),
            ]));
        }
        if (kanjiDictionary.meanings?.length) {
            if (kanjiDictionary.onyomi || kanjiDictionary.kunyomi) {
                content.appendChild(el('hr', { className: 'kanji-separator' }));
            }
            content.appendChild(el('ul', {}, kanjiDictionary.meanings.map((meaning) =>
                el('li', { textContent: meaning })
            )));
        }
        dictionary.appendChild(content);
        details.appendChild(dictionary);
        entry.appendChild(details);
    });
    return entry;
}

function redirectKanji(data) {
    closeSenseNavigator();
    clearActiveSenseNavTarget();
    senseJumpGeneration++;
    lookupNavigationGeneration++;
    popupTermNavigator.reset();
    flushPendingHistoryRestore();
    resetDictionaryMediaObserver();
    renderGeneration++;
    backStack.push(snapshot());
    senseRootKey = null;
    forwardStack.length = 0;
    window.lookupEntries = undefined;
    window.entryCount = 0;
    resetAudioCandidateState();
    selectedDictionaries = {};
    selectedSenses = {};
    const container = document.getElementById('entries-container');
    container.replaceChildren(buildKanjiEntry(data));
    applyHoshiPopupThemeOverrides(container);
    pendingScrollTarget = null;
    popupGeometry.setScrollTop(0);
    window.hoshiPostPopupScrollState?.();
}

function applySourceTextContext(context) {
    sourceTextContext = context;
    const container = document.getElementById('search-text');
    if (!container) return;
    [...container.children].forEach((span, index) => {
        span.classList.toggle('matched', context?.matchStart != null
            && index >= context.matchStart && index < context.matchStart + context.matchLength);
    });
}

function renderSourceText(sourceText, sentenceOffset = null) {
    lookupNavigationGeneration++;
    const container = document.getElementById('search-text');
    if (!container) return;
    const entriesContainer = document.getElementById('entries-container');
    if (entriesContainer) entriesContainer.style.minHeight = sourceText == null ? '' : popupGeometry.viewportMinHeightCss();
    sourceTextContext = sourceText == null ? null : { text: sourceText, matchStart: null, matchLength: 0, sentenceOffset };
    container.replaceChildren();
    container.hidden = sourceText == null;
    container.onclick = null;
    if (sourceText == null) return;
    const chars = [...sourceText];
    container.append(...chars.map((char, index) => {
        const span = document.createElement('span');
        span.textContent = char;
        span.dataset.index = String(index);
        return span;
    }));
    container.onclick = async (event) => {
        event.stopPropagation();
        const index = event.target.dataset.index;
        if (index === undefined) return;
        const start = Number(index);
        const query = chars.slice(start).join('');
        await lookupRedirect(query, ({ count, firstEntry, resultKey }) => {
            redirect(count, popupGeometry.scrollTop(), null, firstEntry, resultKey);
            applySourceTextContext({
                ...sourceTextContext,
                matchStart: start,
                matchLength: [...(firstEntry.matched || '')].length,
                sentenceOffset: sourceText.length - query.length,
            });
        });
    };
}

window.replacePopupResults = function(count, initialEntries, sourceText = null, sentenceOffset = null, waitForHostReveal = false, resultKey = null) {
    renderSourceText(sourceText, sentenceOffset);
    closeOverlay();
    clearActiveSenseNavTarget();
    senseJumpGeneration++;
    popupTermNavigator.reset();
    flushPendingHistoryRestore();
    renderGeneration++;
    replaceHostEntrySet(resultKey);
    senseRootKey = resultKey;
    backStack.length = 0;
    forwardStack.length = 0;
    window.lookupEntries = Array.isArray(initialEntries) && initialEntries.length ? initialEntries : undefined;
    window.entryCount = count;
    resetAudioCandidateState();
    selectedDictionaries = {};
    selectedSenses = {};
    resetDictionaryMediaObserver();
    const container = document.getElementById('entries-container');
    if (container) {
        container.innerHTML = '';
    }
    window.hoshiPopupObserveContentReady?.();
    window.renderPopup(waitForHostReveal);
    const navGen = lookupNavigationGeneration;
    pendingScrollTarget = { navGen, scrollTop: 0 };
    requestAnimationFrame(() => {
        if (navGen !== lookupNavigationGeneration) return;
        popupGeometry.setScrollTop(0);
        if (pendingScrollTarget?.navGen === navGen) pendingScrollTarget = null;
    });
};

let pendingScrollTarget = null;

function snapshot() {
    flushPendingHistoryRestore();
    const container = document.getElementById('entries-container');
    const scrollTop = pendingScrollTarget?.navGen === lookupNavigationGeneration
        ? pendingScrollTarget.scrollTop
        : popupGeometry.scrollTop();
    return {
        nodes: [...container.childNodes],
        selectedDictionaries,
        selectedSenses,
        scrollTop,
        lookupEntries: window.lookupEntries?.slice(),
        entryCount: window.entryCount,
        entrySetVersion: activeEntrySetVersion,
        senseRootKey,
        sourceTextContext,
    };
}

function renderedEntryCount(nodes) {
    return nodes.filter((node) => node?.dataset?.entryIndex !== undefined).length;
}

function renderedEntry(container, index) {
    return [...container.childNodes].find((node) => node?.dataset?.entryIndex === String(index));
}

function restore(snapshot) {
    closeSenseNavigator();
    clearActiveSenseNavTarget();
    senseJumpGeneration++;
    lookupNavigationGeneration++;
    applySourceTextContext(snapshot.sourceTextContext);
    if (sourceTextContext) {
        webkit.messageHandlers.sourceHistoryRestored.postMessage(sourceTextContext.sentenceOffset, hostResultKey);
    }
    renderGeneration++;
    popupTermNavigator.reset();
    flushPendingHistoryRestore();
    const container = document.getElementById('entries-container');
    const nodes = [...snapshot.nodes];
    activeEntrySetVersion = snapshot.entrySetVersion;
    senseRootKey = snapshot.senseRootKey;
    const shouldResumeRender = nodes.some(node => pendingGlossaryIndexes.has(node))
        || (snapshot.entrySetVersion === hostEntrySetVersion && snapshot.entryCount > renderedEntryCount(nodes));
    const shouldDeferOffscreenNodes = !shouldResumeRender && snapshot.scrollTop === 0 && nodes.length > 6;
    if (shouldDeferOffscreenNodes) {
        container.replaceChildren(...nodes.splice(0, 4));
        observePendingDictionaryMedia(container);
        pendingHistoryRestore = { container, nodes };
        setTimeout(() => appendPendingHistoryRestore(), 50);
    } else {
        container.replaceChildren(...nodes);
        observePendingDictionaryMedia(container);
    }
    window.lookupEntries = snapshot.lookupEntries;
    window.entryCount = snapshot.entryCount;
    resetAudioCandidateState();
    selectedDictionaries = window.hoshiSelection?.options?.language === 'en' ? snapshot.selectedDictionaries ?? {} : {};
    selectedSenses = snapshot.selectedSenses ?? {};
    applyHoshiPopupThemeOverrides(container);
    // Kanji content is complete. A delayed restore could undo the first volume-key move.
    const navGen = lookupNavigationGeneration;
    if (container.children[0]?.classList.contains('kanji-entry')) {
        pendingScrollTarget = null;
        popupGeometry.setScrollTop(snapshot.scrollTop);
        window.hoshiPostPopupScrollState?.();
    } else {
        pendingScrollTarget = { navGen, scrollTop: snapshot.scrollTop };
        requestAnimationFrame(() => {
            if (navGen !== lookupNavigationGeneration) return;
            popupGeometry.setScrollTop(snapshot.scrollTop);
            window.hoshiPostPopupScrollState?.();
            if (pendingScrollTarget?.navGen === navGen) pendingScrollTarget = null;
        });
    }
    if (shouldResumeRender) {
        window.renderPopup();
    }
}

function navigate(origin, destination) {
    if (origin.length) {
        destination.push(snapshot());
        restore(origin.pop());
    }
    // Publish the iframe's counts in the same message stream as redirects.
    webkit.messageHandlers.historyNavigated.postMessage({
        resultKey: hostResultKey,
        backCount: backStack.length,
        forwardCount: forwardStack.length,
    });
}

window.navigateBack = () => navigate(backStack, forwardStack);
window.navigateForward = () => navigate(forwardStack, backStack);

window.setHoshiPopupTheme = ({darkMode, eInkMode}) => {
    const root = document.documentElement;
    root.dataset.hoshiColorScheme = darkMode ? 'dark' : 'light';
    root.dataset.hoshiEinkMode = String(!!eInkMode);
    applyHoshiPopupThemeOverrides();
};

function applyHoshiPopupThemeOverrides(root = document) {
    root.querySelectorAll('canvas.gloss-image').forEach(canvas => canvas.hoshiRedraw?.());
}

function popupEventTarget(event) {
    return event.target?.nodeType === Node.TEXT_NODE ? event.target.parentElement : event.target;
}

function isPopupInteractiveTapTarget(target) {
    if (target?.closest('#search-text, summary, a, button, .button-slot, .deinflection-tag, .frequency-group, .pitch-group, .overlay, .overlay-close, .overlay-content, .sense-nav-btn, .sense-nav-overlay')) {
        return true;
    }
    const tagRow = target?.closest('.tag-row');
    return Boolean(tagRow && !tagRow.closest('.expr-tag-row'));
}

function handlePopupTap(target, clientX, clientY) {
    const kanjiTarget = target?.closest('.kanji-char');
    if (kanjiTarget) {
        const navigation = ++lookupNavigationGeneration;
        closeSenseNavigator();
        pendingSenseRedirect = navigation;
        const generation = renderGeneration;
        Promise.resolve(webkit.messageHandlers.kanjiRedirect.postMessage(kanjiTarget.textContent))
            .then((data) => {
                if (!data || navigation !== lookupNavigationGeneration || generation !== renderGeneration) return;
                redirectKanji(data);
                webkit.messageHandlers.kanjiRedirectCommitted.postMessage(hostResultKey);
            }).finally(() => {
                if (pendingSenseRedirect === navigation) pendingSenseRedirect = null;
            });
        return true;
    }
    if (isPopupInteractiveTapTarget(target)) {
        return false;
    }
    if (!target?.closest('.glossary-content') && !target?.closest('.expr-tag')) {
        webkit.messageHandlers.tapOutside.postMessage(null);
        return true;
    }
    const { rectX, rectY } = popupGeometry.selectionCoordinates(clientX, clientY);
    const selected = window.hoshiSelection?.selectText(clientX, clientY, window.scanLength, rectX, rectY);
    if (!selected) {
        webkit.messageHandlers.tapOutside.postMessage(null);
    }
    return true;
}

function installPopupTapHandlers(container) {
    if (container.clickAttached) {
        return;
    }
    container.clickAttached = true;
    let touchStart = null;
    let handledTouchTap = null;
    const tapSlop = 10;
    const duplicateClickSlop = 6;
    const duplicateClickWindowMs = 700;

    container.addEventListener('touchstart', (event) => {
        if (event.touches.length !== 1) {
            touchStart = null;
            return;
        }
        const touch = event.touches[0];
        touchStart = {
            x: touch.clientX,
            y: touch.clientY,
        };
    }, { passive: true });

    container.addEventListener('touchend', (event) => {
        if (!touchStart || event.changedTouches.length !== 1) {
            touchStart = null;
            return;
        }
        const touch = event.changedTouches[0];
        const dx = touch.clientX - touchStart.x;
        const dy = touch.clientY - touchStart.y;
        touchStart = null;
        if (Math.abs(dx) > tapSlop || Math.abs(dy) > tapSlop) {
            return;
        }
        const target = popupEventTarget(event);
        const handled = handlePopupTap(target, touch.clientX, touch.clientY);
        if (!handled) {
            return;
        }
        handledTouchTap = {
            x: touch.clientX,
            y: touch.clientY,
            time: Date.now(),
        };
        if (event.cancelable) {
            event.preventDefault();
        }
    });

    container.addEventListener('click', (event) => {
        if (handledTouchTap) {
            const dx = event.clientX - handledTouchTap.x;
            const dy = event.clientY - handledTouchTap.y;
            const ageMs = Date.now() - handledTouchTap.time;
            if (
                ageMs >= 0 &&
                ageMs <= duplicateClickWindowMs &&
                Math.abs(dx) <= duplicateClickSlop &&
                Math.abs(dy) <= duplicateClickSlop
            ) {
                event.preventDefault();
                return;
            }
        }
        handlePopupTap(popupEventTarget(event), event.clientX, event.clientY);
    });
}

function installPopupDocumentTapHandlers() {
    installPopupTapHandlers(document);
}

installPopupDocumentTapHandlers();

let finishPopupReveal = null;
const POPUP_REVEAL_TIMEOUT_MS = 500;

window.hoshiPopupRevealed = () => finishPopupReveal?.();

function afterFirstPopupFrame() {
    return new Promise(resolve => {
        const finish = () => {
            clearTimeout(timeout);
            finishPopupReveal = null;
            resolve();
        };
        const timeout = setTimeout(finish, POPUP_REVEAL_TIMEOUT_MS);
        finishPopupReveal = finish;
    }).then(() => new Promise(resolve => {
        // Give the host a frame to paint before building more glossary DOM.
        requestAnimationFrame(() => requestAnimationFrame(resolve));
    }));
}

window.renderPopup = function(waitForHostReveal = false) {
    finishPopupReveal?.();
    const container = document.getElementById('entries-container');
    if (!window.entryCount) {
        return;
    }
    const generation = ++renderGeneration;

    (async () => {
        for (let idx = 0; idx < window.entryCount; idx++) {
            let entryDiv = renderedEntry(container, idx);
            if (entryDiv && !pendingGlossaryIndexes.has(entryDiv)) continue;
            // A restored history entry can finish rendering from its cached data. Only the
            // current host result set may fetch entries across the bridge.
            const entry = window.lookupEntries?.[idx] ?? (activeEntrySetVersion === hostEntrySetVersion
                ? await webkit.messageHandlers.getEntry.postMessage(idx, hostResultKey)
                : null);
            if (generation !== renderGeneration) return;
            if (!entry) continue;

            window.lookupEntries ??= [];
            window.lookupEntries[idx] = entry;

            const initialHostedEntry = waitForHostReveal && idx === 0 && !entryDiv;
            if (!entryDiv) {
                if (idx > 0) {
                    container.appendChild(document.createElement('hr'));
                }

                entryDiv = el('div', {
                    className: 'entry',
                    'data-entry-index': idx,
                });
                entryDiv.appendChild(createEntryHeader(entry, idx));

                if (window.audioEnableAutoplay && window.audioSources?.length && idx === 0) {
                    playEntryAudio(idx);
                }

                const tags = createTags(entry);
                if (tags) {
                    entryDiv.appendChild(tags);
                }

                pendingGlossaryIndexes.set(entryDiv, 0);
                container.appendChild(entryDiv);
                popupTermNavigator.entryRendered();
                if (!initialHostedEntry) {
                    await new Promise(r => requestAnimationFrame(r));
                    if (generation !== renderGeneration) return;
                }
            }

            const grouped = Object.create(null);
            entry.glossaries.forEach(g => {
                (grouped[g.dictionary] ??= []).push(g);
            });

            const dictNames = Object.keys(grouped);
            for (let dictIdx = pendingGlossaryIndexes.get(entryDiv); dictIdx < dictNames.length; dictIdx++) {
                entryDiv.appendChild(createGlossarySection(dictNames[dictIdx], grouped[dictNames[dictIdx]], dictIdx === 0, idx, entry.expression));
                pendingGlossaryIndexes.set(entryDiv, dictIdx + 1);
                applyHoshiPopupThemeOverrides(entryDiv);
                await (initialHostedEntry && dictIdx === 0
                    ? afterFirstPopupFrame()
                    : new Promise(r => requestAnimationFrame(r)));
                if (generation !== renderGeneration) return;
            }
            pendingGlossaryIndexes.delete(entryDiv);
        }
        if (generation !== renderGeneration) return;

        container.querySelectorAll('.glossary-content ruby').forEach(ruby => {
            ruby.childNodes.forEach(node => {
                if (node.nodeType === Node.TEXT_NODE && node.textContent.trim()) {
                    const span = document.createElement('span');
                    span.textContent = node.textContent;
                    node.replaceWith(span);
                }
            });
        });
        applyHoshiPopupThemeOverrides(container);
    })();

    if (window.compactGlossaries && !document.getElementById('popup-compact-glossaries')) {
        const glossaryStyle = document.createElement('style');
        glossaryStyle.id = 'popup-compact-glossaries';
        glossaryStyle.textContent = `
            ul[data-sc-content="glossary"],
            ol[data-sc-content="glossary"],
            .glossary-list {
                list-style: none;
                padding-left: 0;
                margin: 0;
            }
            ul[data-sc-content="glossary"] > li,
            ol[data-sc-content="glossary"] > li,
            .glossary-list > li {
                display: inline;
            }
            ul[data-sc-content="glossary"] > li:not(:last-child)::after,
            ol[data-sc-content="glossary"] > li:not(:last-child)::after,
            .glossary-list > li:not(:last-child)::after {
                content: " | ";
                opacity: 0.6;
            }
        `;
        document.body.appendChild(glossaryStyle);
    }

    if (window.compactPitchAccents && !document.getElementById('popup-compact-pitch-accents')) {
        const pitchStyle = document.createElement('style');
        pitchStyle.id = 'popup-compact-pitch-accents';
        pitchStyle.textContent = `
            .pitch-entries, .pitch-entries > li { display: inline; }
            .pitch-entries > li { white-space: nowrap; }
            .pitch-entries > li:not(:last-child)::after { content: " | "; opacity: 0.6; white-space: normal; }
            .pitch-dict-label { margin-right: 4px; }
        `;
        document.body.appendChild(pitchStyle);
    }

    if (window.customCSS && !document.getElementById('popup-custom-css')) {
        const customStyle = document.createElement('style');
        customStyle.id = 'popup-custom-css';
        customStyle.textContent = window.customCSS;
        document.head.appendChild(customStyle);
        window.hoshiPopupPrewarmFonts?.();
    }
};

document.addEventListener('scroll', () => {
    webkit.messageHandlers.popupScrolled.postMessage(null);
}, { passive: true });
