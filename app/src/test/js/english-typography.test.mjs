import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const typographyJsPath = path.resolve(__dirname, '../../main/assets/english/reader/typography.js');
const typographySource = fs.readFileSync(typographyJsPath, 'utf8');

function makeElement(tagName, { className = '', text = '', attrs = {}, parent = null, computedAlign = 'start', children = [] } = {}) {
    const attrMap = new Map(Object.entries(attrs));
    const el = {
        nodeType: 1,
        tagName: tagName.toUpperCase(),
        className,
        textContent: text,
        parentElement: parent,
        computedAlign,
        children: [...children],
        dataset: {},
        get childNodes() {
            const list = [...this.children];
            if (this.textContent) list.unshift({ nodeType: 3, nodeValue: this.textContent });
            return list;
        },
        getAttribute(name) {
            return attrMap.has(name) ? attrMap.get(name) : null;
        },
        setAttribute(name, value) {
            attrMap.set(name, String(value));
            if (name === 'data-belldandy-prose-marked') this.dataset.belldandyProseMarked = String(value);
        },
        removeAttribute(name) {
            attrMap.delete(name);
        },
        closest(selector) {
            const tags = new Set(selector.split(',').map(s => s.trim().toUpperCase()));
            let cur = this;
            while (cur) {
                if (tags.has(cur.tagName)) return cur;
                cur = cur.parentElement;
            }
            return null;
        },
        querySelector(selector) {
            const tags = new Set(selector.split(',').map(s => s.trim().toUpperCase()));
            const stack = [...this.children];
            while (stack.length) {
                const cur = stack.shift();
                if (tags.has(cur.tagName)) return cur;
                if (cur.children?.length) stack.push(...cur.children);
            }
            return null;
        },
    };
    if (parent) parent.children.push(el);
    return el;
}

function runTypography({ bodyLang = null, langNodes = [], candidates = [] }) {
    const root = makeElement('html', { attrs: { lang: 'en', 'data-hoshi-content-language': 'en' } });
    const body = makeElement('body', { attrs: bodyLang !== null ? { lang: bodyLang } : {}, parent: root });
    body.querySelectorAll = (selector) => {
        if (selector === '[lang]') return langNodes;
        if (selector === '[data-belldandy-prose]') return candidates.filter(c => c.getAttribute('data-belldandy-prose') !== null);
        if (selector === 'p, li, blockquote, dd, div') return candidates;
        return [];
    };
    const doc = { documentElement: root, body };
    const win = {
        getComputedStyle(el) {
            return { textAlign: el.computedAlign };
        },
    };
    const sandbox = { window: win, document: doc };
    vm.runInNewContext(typographySource, sandbox);
    return { doc, win, sandbox };
}

test('marks justified .tx and leaf div prose while preserving .txc centered, .exts right, deep poetry, wrapper blockquotes, tables, CJK, and force re-eval', () => {
    const chapter = makeElement('section', { attrs: { 'data-hoshi-chapter': '0' } });
    const hoshiHtml = makeElement('hoshi-html', { attrs: { lang: 'und' }, parent: chapter });
    const hoshiBody = makeElement('hoshi-body', { parent: hoshiHtml });
    const heading = makeElement('h2', { className: 'fmh', text: 'Chapter 1', parent: hoshiBody, computedAlign: 'center' });
    const poemDiv = makeElement('div', { className: 'poetry', parent: hoshiBody });
    const poemInner1 = makeElement('div', { parent: poemDiv });
    const poemInner2 = makeElement('div', { parent: poemInner1 });
    const poemLine = makeElement('p', { text: 'Roses are red', parent: poemInner2, computedAlign: 'left' });

    const quoteWrapper = makeElement('blockquote', { text: '', parent: hoshiBody, computedAlign: 'justify' });
    const verseInQuote = makeElement('p', { className: 'verse', text: 'Deep verse line', parent: quoteWrapper, computedAlign: 'left' });
    const leafQuote = makeElement('blockquote', { text: 'Direct letter paragraph.', parent: hoshiBody, computedAlign: 'justify' });

    const leafDivProse = makeElement('div', { className: 'tx', text: 'Calibre div prose paragraph.', parent: hoshiBody, computedAlign: 'justify' });
    const wrapperDiv = makeElement('div', { className: 'chapter-wrap', parent: hoshiBody, computedAlign: 'justify' });
    const tx = makeElement('p', { className: 'tx', text: 'Pityingly, Barbour said, "Deckard..."', parent: wrapperDiv, computedAlign: 'justify' });
    const txc = makeElement('p', { className: 'txc', text: '* * *', parent: hoshiBody, computedAlign: 'center' });
    const exts = makeElement('p', { className: 'exts', text: '— L. Frank Baum', parent: hoshiBody, computedAlign: 'right' });
    const plainP = makeElement('p', { text: 'Plain body paragraph.', parent: hoshiBody, computedAlign: 'start' });
    const tableEl = makeElement('table', { parent: hoshiBody });
    const inTable = makeElement('p', { text: 'Cell text', parent: tableEl, computedAlign: 'left' });
    const inHeading = makeElement('p', { text: 'Subheading', parent: heading, computedAlign: 'left' });
    const jpPara = makeElement('p', { text: '日本語の文章', attrs: { lang: 'ja' }, parent: hoshiBody, computedAlign: 'justify' });
    const emptyPara = makeElement('p', { text: '   ', parent: hoshiBody, computedAlign: 'justify' });

    const candidates = [
        poemDiv, poemInner1, poemInner2, poemLine,
        quoteWrapper, verseInQuote, leafQuote,
        leafDivProse, wrapperDiv, tx, txc, exts, plainP,
        inTable, inHeading, jpPara, emptyPara,
    ];
    const { doc, win } = runTypography({
        bodyLang: '',
        langNodes: [hoshiHtml, jpPara],
        candidates,
    });

    assert.equal(tx.getAttribute('data-belldandy-prose'), '1');
    assert.equal(plainP.getAttribute('data-belldandy-prose'), '1');
    assert.equal(leafDivProse.getAttribute('data-belldandy-prose'), '1');
    assert.equal(leafQuote.getAttribute('data-belldandy-prose'), '1');

    // Protected non-prose and wrapper elements remain unmarked.
    assert.equal(txc.getAttribute('data-belldandy-prose'), null);
    assert.equal(exts.getAttribute('data-belldandy-prose'), null);
    assert.equal(poemLine.getAttribute('data-belldandy-prose'), null);
    assert.equal(quoteWrapper.getAttribute('data-belldandy-prose'), null);
    assert.equal(verseInQuote.getAttribute('data-belldandy-prose'), null);
    assert.equal(wrapperDiv.getAttribute('data-belldandy-prose'), null);
    assert.equal(inTable.getAttribute('data-belldandy-prose'), null);
    assert.equal(inHeading.getAttribute('data-belldandy-prose'), null);
    assert.equal(jpPara.getAttribute('data-belldandy-prose'), null);
    assert.equal(emptyPara.getAttribute('data-belldandy-prose'), null);

    // Unspecified lang removed while valid ja lang preserved.
    assert.equal(doc.body.getAttribute('lang'), null);
    assert.equal(hoshiHtml.getAttribute('lang'), null);
    assert.equal(jpPara.getAttribute('lang'), 'ja');
    assert.equal(tx.textContent, 'Pityingly, Barbour said, "Deckard..."');

    // Normal repeat call is a fast idempotent no-op.
    assert.equal(win.belldandyApplyEnglishTypography(doc, win, false), 0);

    // Viewport/media-query change with force=true re-evaluates alignment cleanly.
    plainP.computedAlign = 'center';
    assert.equal(win.belldandyApplyEnglishTypography(doc, win, true), 3);
    assert.equal(plainP.getAttribute('data-belldandy-prose'), null);
    assert.equal(tx.getAttribute('data-belldandy-prose'), '1');
});

test('preserves nested lang="en" recovery inside lang="ja" containers', () => {
    const chapter = makeElement('section', { attrs: { 'data-hoshi-chapter': '0' } });
    const jpContainer = makeElement('div', { attrs: { lang: 'ja' }, parent: chapter });
    const jpPara = makeElement('p', { text: '日本語の解説。', parent: jpContainer, computedAlign: 'justify' });
    const nestedEnPara = makeElement('p', { text: 'Quoted English prose inside Japanese note.', attrs: { lang: 'en' }, parent: jpContainer, computedAlign: 'justify' });

    const { doc, win } = runTypography({
        bodyLang: '',
        langNodes: [jpContainer, nestedEnPara],
        candidates: [jpContainer, jpPara, nestedEnPara],
    });

    assert.equal(jpContainer.getAttribute('data-belldandy-prose'), null);
    assert.equal(jpPara.getAttribute('data-belldandy-prose'), null);
    assert.equal(nestedEnPara.getAttribute('data-belldandy-prose'), '1');
    assert.equal(win.belldandyApplyEnglishTypography(doc, win, true), 1);
    assert.equal(nestedEnPara.getAttribute('data-belldandy-prose'), '1');
});
