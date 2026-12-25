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
    const CombiningMarkPattern = /\p{M}/u;
    const HonorificTitlePattern = /\b(?:Mr|Mrs|Ms|Mx|Dr|Prof|Rev|Capt|Lt|Gen|Col|Sgt|Hon|St)$/;
    const HonorificFollowPattern = /^(?:\s+(?:(?:and|or|&)\s+)?[A-Z]|,\s+(?:(?:and|or|&)\s+)?[A-Z])/;
    const NeverSentenceEndAbbrevPattern = /\b(?:e\.g|i\.e)$/i;
    const TimeMeridiemAbbrevPattern = /\b(?:a\.m|p\.m)$/i;
    const TimeContinuationWordPattern = /^(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday|Mon|Tue|Tues|Wed|Thu|Thur|Thurs|Fri|Sat|Sun|January|February|March|April|May|June|July|August|September|October|November|December|Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec|Eastern|Central|Mountain|Pacific|Atlantic|Alaska|Hawaii|Greenwich|British|London|Tokyo|Beijing|Local|Standard|Daylight|EST|EDT|CST|CDT|MST|MDT|PST|PDT|GMT|UTC|BST|CET|CEST|JST|ET|CT|MT|PT)\b/;
    const DottedAbbrevContinuationPattern = /^(?:Army|Navy|Marines?|Air|Coast|Space|Forces?|Military|President|Vice|Senate|Senator|Congress|House|Supreme|Court|Department|Dept|Government|Federal|State|Treasury|Postal|Embassy|Consulate|Customs|Border|Marshals?|Attorney|Ambassador|Secretary|Cabinet|Parliament|Security|General|Council|Dollar|Dollars|Bank|Mint|Census|Bureau|Agency|Office|Commission|Committee|National|History|Constitution|Law|Code|Open|Cup|Team|Chamber|Trade|Market|Citizenship|District|Circuit|Steel|Airways|News|Route|Highway|Interstate)\b/;
    const LabelNounBeforeInitialPattern = /\b(?:plan|option|grade|part|type|section|class|group|phase|step|tier|level|item|choice|case|exhibit|appendix|annex|figure|table|vitamin|category|schedule|model|version|form|route|gate|track|platform|terminal|building|block|wing|zone|sector|room|ward|suite|deck|floor|team|squad|unit|plot|lot)\s+[A-Z]$/i;
    const SentenceStarterWordPattern = /^(?:The|This|That|These|Those|There|Here|He|She|It|They|We|You|I|But|And|Or|So|Yet|Then|Now|Still|Soon|Later|Finally|However|Meanwhile|Suddenly|After|Before|When|While|If|Although|Though|Because|Since|Once|Until|Unless|Every|All|Some|Most|Many|Few|No|Not|None|Neither|Both|Each|One|Two|Three|Yes|Well|Perhaps|Maybe|My|His|Her|Our|Their|Your|Its|In|On|At|For|From|With|Without|By|As|To|Of)\b/;
    const TrailingSentencePunctuation = '。、！？」』）)】〉》〕｝}］].!?…‥”’»›)]}';
    const LeadingSentenceQuoteOpeners = /^[“"‘'\(\[]*/;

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

    function readBeforeText(text, offset, selection, context, maxChars) {
        let out = '';
        let curText = text;
        let curOffset = offset;
        let curNode = context?.node ?? null;
        while (out.length < maxChars) {
            const prev = prevContext(curText, curOffset, selection, curNode ? { node: curNode, container: context?.container } : null);
            if (!prev) break;
            out = prev.char + out;
            curNode = prev.node;
            curText = prev.node?.textContent ?? curText;
            curOffset = prev.offset;
        }
        return out;
    }

    function readAfterText(text, offset, selection, context, maxChars) {
        let out = '';
        let curText = text;
        let curOffset = offset;
        let curNode = context?.node ?? null;
        while (out.length < maxChars) {
            const next = nextContext(curText, curOffset, selection, curNode ? { node: curNode, container: context?.container } : null);
            if (!next) break;
            out += next.char;
            curNode = next.node;
            curText = next.node?.textContent ?? curText;
            curOffset = next.offset;
        }
        return out;
    }

    function isCombiningMark(char) {
        return !!char && CombiningMarkPattern.test(char);
    }

    function isWordInternalDelimiter(text, offset, char, selection, context) {
        if (!EnglishWordInternalDelimiters.includes(char)) return false;
        let prev = prevContext(text, offset, selection, context);
        while (prev && isCombiningMark(prev.char)) {
            prev = prevContext(prev.node?.textContent ?? text, prev.offset, selection, prev.node ? { node: prev.node, container: context?.container } : null);
        }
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

        respectSentenceBlocks: true,

        normalizeSentence(text) {
            return text.replace(/[ \t\r\n]+/g, ' ');
        },

        isSentenceBoundaryAt(text, offset, selection, char, context) {
            if (char === '\n' || char === '\r') {
                // Gutenberg wraps source lines inside a single paragraph. Keep blank lines
                // and explicitly preserved breaks, including verse, as hard boundaries.
                const element = context?.node?.parentElement;
                const whitespace = element && window.getComputedStyle?.(element)?.whiteSpace;
                if (whitespace?.startsWith('pre') || whitespace === 'break-spaces') return true;
                const hasAdjacentLineBreak = (stepFn, startOffset, startNode, startText) => {
                    let curNode = startNode;
                    let curText = startText;
                    let curOffset = startOffset;
                    while (true) {
                        const adjacent = stepFn(
                            curText,
                            curOffset,
                            selection,
                            curNode ? { node: curNode, container: context?.container } : null,
                        );
                        if (!adjacent) return false;
                        if (adjacent.char === '\n' || adjacent.char === '\r') return true;
                        if (adjacent.char !== ' ' && adjacent.char !== '\t') return false;
                        curNode = adjacent.node;
                        curText = adjacent.node?.textContent ?? curText;
                        curOffset = adjacent.offset;
                    }
                };
                let leftOffset = offset;
                let leftNode = context?.node ?? null;
                let leftText = text;
                if (char === '\n') {
                    const immediateLeft = prevContext(
                        leftText,
                        leftOffset,
                        selection,
                        leftNode ? { node: leftNode, container: context?.container } : null,
                    );
                    if (immediateLeft?.char === '\r') {
                        leftNode = immediateLeft.node;
                        leftText = immediateLeft.node?.textContent ?? leftText;
                        leftOffset = immediateLeft.offset;
                    }
                }
                let rightOffset = offset;
                let rightNode = context?.node ?? null;
                let rightText = text;
                if (char === '\r') {
                    const immediateRight = nextContext(
                        rightText,
                        rightOffset,
                        selection,
                        rightNode ? { node: rightNode, container: context?.container } : null,
                    );
                    if (immediateRight?.char === '\n') {
                        rightNode = immediateRight.node;
                        rightText = immediateRight.node?.textContent ?? rightText;
                        rightOffset = immediateRight.offset;
                    }
                }
                return hasAdjacentLineBreak(prevContext, leftOffset, leftNode, leftText) ||
                    hasAdjacentLineBreak(nextContext, rightOffset, rightNode, rightText);
            }
            if (char === '.') {
                const prev = prevContext(text, offset, selection, context);
                const next = nextContext(text, offset, selection, context);
                if (/\d/.test(prev?.char || '') && /\d/.test(next?.char || '')) return false;
                // Keep consecutive ellipsis dots atomic; decide sentence end on the final dot.
                if (next?.char === '.') return false;
                const before = readBeforeText(text, offset, selection, context, 24);
                const after = readAfterText(text, offset, selection, context, 32);
                if (prev?.char === '.') {
                    const afterTrailing = after.replace(/^[”’"'»›)\]}]+/, '');
                    if (/^\s+[a-z]/.test(afterTrailing)) return false;
                    return true;
                }
                if (HonorificTitlePattern.test(before) && HonorificFollowPattern.test(after)) return false;
                if (isAbbreviationPeriod(text, offset, char, selection, context)) {
                    if (isEnglishLetter(next?.char)) return false;
                    if (NeverSentenceEndAbbrevPattern.test(before)) return false;
                    const afterQuoteOrSpace = after.replace(/^[”’"'»›)\]}]+/, '');
                    const followingStart = afterQuoteOrSpace.replace(/^\s+/, '');
                    if (!followingStart) return true;
                    if (!/^\s+/.test(afterQuoteOrSpace)) return false;
                    const starterCandidate = followingStart.replace(LeadingSentenceQuoteOpeners, '');
                    if (!/^[A-Z]/.test(starterCandidate)) return false;
                    if (TimeMeridiemAbbrevPattern.test(before)) {
                        return !TimeContinuationWordPattern.test(starterCandidate);
                    }
                    return !DottedAbbrevContinuationPattern.test(starterCandidate);
                }
                if (/\b[A-Z]$/.test(before) && /^\s+[A-Z]/.test(after)) {
                    if (/^\s+[A-Z]\./.test(after)) return false;
                    const followingWord = after.trimStart();
                    if (!LabelNounBeforeInitialPattern.test(before) && !SentenceStarterWordPattern.test(followingWord)) return false;
                }
            }
            return true;
        },

        isTrailingSentenceCharAt(text, offset, selection, char, context) {
            if (TrailingSentencePunctuation.includes(char)) return true;
            if (char === '"' || char === '\'') {
                const next = nextContext(text, offset, selection, context);
                return !isEnglishWordChar(next?.char);
            }
            return false;
        },

        trimTruncatedSelection(text, nextChar) {
            if (!text || !nextChar) return text;
            const chars = Array.from(text);
            const lastChar = chars[chars.length - 1];
            const lastIsWord = isEnglishWordChar(lastChar) || isCombiningMark(lastChar);
            const nextIsWord = isEnglishWordChar(nextChar) || isCombiningMark(nextChar);
            const cutMidWord =
                (lastIsWord && (nextIsWord || EnglishWordInternalDelimiters.includes(nextChar))) ||
                (EnglishWordInternalDelimiters.includes(lastChar) && nextIsWord);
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
