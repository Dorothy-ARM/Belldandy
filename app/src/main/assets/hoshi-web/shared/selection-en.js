//
//  selection-en.js
//  Hoshi Reader
//
//  Copyright © 2026 Antimony.
//  SPDX-License-Identifier: GPL-3.0-or-later
//

(function() {
    const EnglishScanDelimiters = '"“”„‟\'‘’ʼ‚‛«»‹›!?—–-‐‑‒/\\|@#$%^&*_+=~`<>';
    const EnglishWordInternalDelimiters = '\'’‘ʼ`-‐‑';
    const EnglishLetterPattern = /[A-Za-z\u00AA\u00B5\u00BA\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u02AF\u1E00-\u1EFF]/;
    const EnglishWordCharPattern = /[A-Za-z0-9\u00AA\u00B5\u00BA\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u02AF\u1E00-\u1EFF]/;

    function isEnglishLetter(char) {
        return !!char && EnglishLetterPattern.test(char);
    }

    function isEnglishWordChar(char) {
        return !!char && EnglishWordCharPattern.test(char);
    }

    function prevContext(text, offset, selection, context) {
        if (context?.node && typeof selection?.previousCodePointContext === 'function') {
            return selection.previousCodePointContext(context.node, offset, context.container);
        }
        if (offset <= 0) return null;
        const prevOffset = selection?.previousCodePointStartOffset?.(text, offset) ?? (offset - 1);
        return { node: null, offset: prevOffset, char: selection?.codePointAt?.(text, prevOffset) ?? text[prevOffset] };
    }

    function nextContext(text, offset, selection, context) {
        if (context?.node && typeof selection?.nextCodePointContext === 'function') {
            return selection.nextCodePointContext(context.node, offset, context.container);
        }
        const nextOffset = selection?.nextCodePointOffset?.(text, offset) ?? (offset + 1);
        if (nextOffset >= text.length) return null;
        return { node: null, offset: nextOffset, char: selection?.codePointAt?.(text, nextOffset) ?? text[nextOffset] };
    }

    function isWordInternalDelimiter(text, offset, char, selection, context) {
        if (!EnglishWordInternalDelimiters.includes(char)) return false;
        const prev = prevContext(text, offset, selection, context);
        const next = nextContext(text, offset, selection, context);
        return isEnglishWordChar(prev?.char) && isEnglishWordChar(next?.char);
    }

    function isAbbreviationPeriod(text, offset, char, selection, context) {
        if (char !== '.') return false;
        const prev = prevContext(text, offset, selection, context);
        if (!isEnglishLetter(prev?.char)) return false;
        const next = nextContext(text, offset, selection, context);
        if (isEnglishLetter(next?.char)) return true;
        // Keep trailing dot of dotted abbreviations like "Ph.D.", "U.S.", "e.g." without swallowing sentence periods.
        const beforePrev = prev ? prevContext(prev.node?.textContent ?? text, prev.offset, selection, prev.node ? { node: prev.node, container: context?.container } : null) : null;
        if (beforePrev?.char !== '.') return false;
        const beforeDot = prevContext(beforePrev.node?.textContent ?? text, beforePrev.offset, selection, beforePrev.node ? { node: beforePrev.node, container: context?.container } : null);
        return isEnglishLetter(beforeDot?.char);
    }

    function isEnglishScanBoundary(text, offset, selection, char = selection.codePointAt(text, offset), context = null) {
        if (char === '.') {
            return !isAbbreviationPeriod(text, offset, char, selection, context);
        }
        return selection.scanDelimiters.includes(char) ||
            (EnglishScanDelimiters.includes(char) && !isWordInternalDelimiter(text, offset, char, selection, context));
    }

    const EnglishSelectionLanguage = {
        isScanBoundary(char, selection) {
            return selection.scanDelimiters.includes(char) || EnglishScanDelimiters.includes(char);
        },

        isScanBoundaryAt(text, offset, selection, char, context) {
            return isEnglishScanBoundary(text, offset, selection, char, context);
        },

        isHitBoundary(char, selection) {
            return /^[\s\u3000]$/.test(char) || this.isScanBoundary(char, selection);
        },

        isHitBoundaryAt(text, offset, selection, char, context) {
            const resolvedChar = char ?? selection.codePointAt?.(text, offset) ?? text[offset];
            return /^[\s\u3000]$/.test(resolvedChar) || isEnglishScanBoundary(text, offset, selection, resolvedChar, context);
        },

        isWordStartBoundary(char, selection) {
            return this.isHitBoundary(char, selection);
        },

        isWordStartBoundaryAt(text, offset, selection, char, context) {
            return this.isHitBoundaryAt(text, offset, selection, char, context);
        },

        selectionStartForHit(hit, selection) {
            return selection.findWordStart(hit);
        },

        isSentenceBoundaryAt(text, offset, selection, char, context) {
            if (char === '.' && isAbbreviationPeriod(text, offset, char, selection, context)) {
                return false;
            }
            return true;
        },

        trimTruncatedSelection(text, nextChar) {
            if (!text || !nextChar) return text;
            const chars = Array.from(text);
            const lastChar = chars[chars.length - 1];
            const cutMidWord =
                (isEnglishWordChar(lastChar) && (isEnglishWordChar(nextChar) || EnglishWordInternalDelimiters.includes(nextChar))) ||
                (EnglishWordInternalDelimiters.includes(lastChar) && isEnglishWordChar(nextChar));
            if (!cutMidWord) return text;
            const trimmed = text.replace(/\s+\S+$/, '');
            return trimmed.length > 0 && trimmed.length < text.length ? trimmed : text;
        },
    };

    window.hoshiSelectionLanguagePolicies = {
        ...window.hoshiSelectionLanguagePolicies,
        en: EnglishSelectionLanguage,
    };
})();
