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
    var NON_PROSE_ANCESTOR_TAGS = {
        H1: true, H2: true, H3: true, H4: true, H5: true, H6: true,
        PRE: true, CODE: true, KBD: true, SAMP: true,
        RUBY: true, RT: true, RP: true,
        FIGCAPTION: true, FIGURE: true, SUMMARY: true,
        TABLE: true, NAV: true, HEADER: true, FOOTER: true
    };
    var CHILD_BLOCK_TAGS = {
        P: true, DIV: true, SECTION: true, ARTICLE: true, BLOCKQUOTE: true,
        UL: true, OL: true, LI: true, DL: true, DD: true, TABLE: true, PRE: true,
        H1: true, H2: true, H3: true, H4: true, H5: true, H6: true,
        FIGURE: true, NAV: true, HEADER: true, FOOTER: true,
        'HOSHI-HTML': true, 'HOSHI-BODY': true
    };
    var CHILD_BLOCK_SELECTOR = 'p,div,section,article,blockquote,ul,ol,li,dl,dd,table,pre,h1,h2,h3,h4,h5,h6,figure,nav,header,footer,hoshi-html,hoshi-body';
    var NON_PROSE_CLASS_RE = /(?:^|[\s_-])(poem|poetry|verse|stanza|lyric|epigraph|dedication|titlepage|copyright|colophon|toc|centered|signature|signoff)(?:$|[\s_-])/i;
    var NON_LATIN_LANG_RE = /^(ja|jp|jpn|zh|zho|chi|ko|kor)(?:[-_]|$)/i;

    function memoizedBool(cache, el, compute) {
        if (cache && cache.has(el)) return cache.get(el);
        var value = compute();
        if (cache) cache.set(el, value);
        return value;
    }

    function hasNonProseAncestor(el, cache) {
        var cur = el;
        var chain = [];
        var result = false;
        while (cur && cur.nodeType === 1) {
            if (cache && cache.has(cur)) {
                result = cache.get(cur);
                break;
            }
            if (NON_PROSE_ANCESTOR_TAGS[cur.tagName]) {
                result = true;
                break;
            }
            chain.push(cur);
            cur = cur.parentElement;
        }
        if (cache) {
            for (var i = 0; i < chain.length; i++) cache.set(chain[i], result);
        }
        return result;
    }

    function isNonLatinLang(el, cache) {
        var cur = el;
        var chain = [];
        var result = false;
        while (cur && cur.nodeType === 1) {
            if (cache && cache.has(cur)) {
                result = cache.get(cur);
                break;
            }
            var lang = cur.getAttribute && cur.getAttribute('lang');
            if (lang) {
                var trimmed = lang.trim();
                if (trimmed && !UNSPECIFIED_LANGS[trimmed.toLowerCase()]) {
                    result = NON_LATIN_LANG_RE.test(trimmed);
                    chain.push(cur);
                    break;
                }
            }
            chain.push(cur);
            cur = cur.parentElement;
        }
        if (cache) {
            for (var i = 0; i < chain.length; i++) cache.set(chain[i], result);
        }
        return result;
    }

    function hasNonProseClass(el, cache) {
        var cur = el;
        var chain = [];
        var result = false;
        while (cur && cur.nodeType === 1) {
            var tag = cur.tagName;
            if (tag === 'BODY' || tag === 'HOSHI-BODY' || tag === 'HTML') break;
            if (cache && cache.has(cur)) {
                result = cache.get(cur);
                break;
            }
            var cls = typeof cur.className === 'string' ? cur.className : '';
            if (cls && NON_PROSE_CLASS_RE.test(cls)) {
                result = true;
                chain.push(cur);
                break;
            }
            chain.push(cur);
            cur = cur.parentElement;
        }
        if (cache) {
            for (var i = 0; i < chain.length; i++) cache.set(chain[i], result);
        }
        return result;
    }

    function hasChildBlock(el, cache) {
        return memoizedBool(cache, el, function () {
            var children = el.children;
            if (children && typeof children.length === 'number') {
                for (var i = 0; i < children.length; i++) {
                    var child = children[i];
                    if (!child || child.nodeType !== 1) continue;
                    if (CHILD_BLOCK_TAGS[child.tagName] || hasChildBlock(child, cache)) return true;
                }
                return false;
            }
            return !!(el.querySelector && el.querySelector(CHILD_BLOCK_SELECTOR));
        });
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

        // 2. Single pure-read pass with per-pass ancestor/subtree memoization (zero layout thrash).
        var candidates = body.querySelectorAll('p, li, blockquote, dd, div');
        var targets = [];
        var getStyle = typeof win.getComputedStyle === 'function' ? win.getComputedStyle.bind(win) : null;
        var ancestorCache = typeof WeakMap === 'function' ? new WeakMap() : null;
        var classCache = typeof WeakMap === 'function' ? new WeakMap() : null;
        var langCache = typeof WeakMap === 'function' ? new WeakMap() : null;
        var childBlockCache = typeof WeakMap === 'function' ? new WeakMap() : null;

        for (var i = 0; i < candidates.length; i++) {
            var el = candidates[i];
            if (hasNonProseAncestor(el, ancestorCache)) continue;
            // Never mark container elements that wrap nested block children (e.g. <blockquote><p class="verse"> or wrapper <div>).
            if (el.tagName !== 'P' && hasChildBlock(el, childBlockCache)) continue;
            if (hasNonProseClass(el, classCache)) continue;
            if (isNonLatinLang(el, langCache)) continue;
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
