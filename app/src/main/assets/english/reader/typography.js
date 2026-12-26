(function () {
    'use strict';

    var UNSPECIFIED_LANGS = {
        '': true,
        'und': true,
        'mul': true,
        'zxx': true,
        'mis': true,
        'unknown': true
    };
    var NON_PROSE_ANCESTORS = 'h1,h2,h3,h4,h5,h6,pre,code,kbd,samp,ruby,rt,rp,figcaption,figure,summary,table,nav,header,footer';
    var CHILD_BLOCK_SELECTOR = 'p,div,section,article,blockquote,ul,ol,li,dl,dd,table,pre,h1,h2,h3,h4,h5,h6,figure,nav,header,footer,hoshi-html,hoshi-body';
    var NON_PROSE_CLASS_RE = /(?:^|[\s_-])(poem|poetry|verse|stanza|lyric|epigraph|dedication|titlepage|copyright|colophon|toc|centered|signature|signoff)(?:$|[\s_-])/i;
    var NON_LATIN_LANG_RE = /^(ja|jp|jpn|zh|zho|chi|ko|kor)(?:[-_]|$)/i;

    function isNonLatinLang(el) {
        var cur = el;
        while (cur && cur.nodeType === 1) {
            var lang = cur.getAttribute && cur.getAttribute('lang');
            if (lang) {
                var trimmed = lang.trim();
                if (trimmed && !UNSPECIFIED_LANGS[trimmed.toLowerCase()]) {
                    return NON_LATIN_LANG_RE.test(trimmed);
                }
            }
            cur = cur.parentElement;
        }
        return false;
    }

    function hasNonProseClass(el) {
        var cur = el;
        while (cur && cur.nodeType === 1) {
            var tag = cur.tagName;
            if (tag === 'BODY' || tag === 'HOSHI-BODY' || tag === 'HTML') break;
            var cls = typeof cur.className === 'string' ? cur.className : '';
            if (cls && NON_PROSE_CLASS_RE.test(cls)) return true;
            cur = cur.parentElement;
        }
        return false;
    }

    function hasChildBlock(el) {
        return !!(el.querySelector && el.querySelector(CHILD_BLOCK_SELECTOR));
    }

    function hasDirectText(el) {
        var nodes = el.childNodes;
        if (!nodes || !nodes.length) {
            return !!(el.textContent && el.textContent.trim());
        }
        for (var i = 0; i < nodes.length; i++) {
            var n = nodes[i];
            if (n && n.nodeType === 3 && n.nodeValue && n.nodeValue.trim()) return true;
            if (n && n.nodeType === 1 && n.textContent && n.textContent.trim()) return true;
        }
        return false;
    }

    function isProseAlign(align) {
        if (!align) return true;
        var a = String(align).toLowerCase();
        return a === 'justify' || a === 'start' || a === 'left' || a === '-webkit-auto' || a === 'auto';
    }

    function applyEnglishTypography(doc, win, force) {
        doc = doc || document;
        win = win || window;
        var root = doc.documentElement;
        var body = doc.body;
        if (!root || !body) return 0;
        var alreadyMarked = root.dataset
            ? root.dataset.belldandyProseMarked === '1'
            : root.getAttribute('data-belldandy-prose-marked') === '1';
        if (alreadyMarked && !force) return 0;

        if (force) {
            var previous = body.querySelectorAll('[data-belldandy-prose]');
            for (var p = 0; p < previous.length; p++) {
                previous[p].removeAttribute('data-belldandy-prose');
            }
        }

        // 1. Clean blank/unspecified chapter lang attributes so Chromium hyphens:auto inherits <html lang="en">.
        var bodyLang = body.getAttribute && body.getAttribute('lang');
        if (bodyLang !== null && UNSPECIFIED_LANGS[String(bodyLang).trim().toLowerCase()]) {
            body.removeAttribute('lang');
        }
        var langNodes = body.querySelectorAll('[lang]');
        var langsToRemove = [];
        for (var l = 0; l < langNodes.length; l++) {
            var rawLang = (langNodes[l].getAttribute('lang') || '').trim().toLowerCase();
            if (UNSPECIFIED_LANGS[rawLang]) {
                langsToRemove.push(langNodes[l]);
            }
        }
        for (var r = 0; r < langsToRemove.length; r++) {
            langsToRemove[r].removeAttribute('lang');
        }

        // 2. Single pure-read pass: inspect computed text-align BEFORE mutating any attribute (zero layout thrash).
        var candidates = body.querySelectorAll('p, li, blockquote, dd, div');
        var targets = [];
        var getStyle = typeof win.getComputedStyle === 'function' ? win.getComputedStyle.bind(win) : null;

        for (var i = 0; i < candidates.length; i++) {
            var el = candidates[i];
            if (el.closest && el.closest(NON_PROSE_ANCESTORS)) continue;
            // Never mark container elements that wrap nested block children (e.g. <blockquote><p class="verse"> or wrapper <div>).
            if (el.tagName !== 'P' && hasChildBlock(el)) continue;
            if (hasNonProseClass(el)) continue;
            if (isNonLatinLang(el)) continue;
            if (el.tagName === 'DIV' ? !hasDirectText(el) : (!el.textContent || !el.textContent.trim())) continue;
            if (getStyle) {
                var style = getStyle(el);
                if (style && !isProseAlign(style.textAlign)) continue;
            }
            targets.push(el);
        }

        // 3. Single pure-write pass: stamp data-belldandy-prose without altering any text nodes.
        for (var j = 0; j < targets.length; j++) {
            targets[j].setAttribute('data-belldandy-prose', '1');
        }
        if (root.dataset) {
            root.dataset.belldandyProseMarked = '1';
        } else {
            root.setAttribute('data-belldandy-prose-marked', '1');
        }
        return targets.length;
    }

    if (typeof window !== 'undefined') {
        window.belldandyApplyEnglishTypography = applyEnglishTypography;
        if (typeof document !== 'undefined' && document.body) {
            applyEnglishTypography(document, window, false);
        }
    }
    if (typeof module !== 'undefined' && module.exports) {
        module.exports = { applyEnglishTypography: applyEnglishTypography };
    }
})();
