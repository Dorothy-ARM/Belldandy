import assert from 'node:assert/strict';
import fs from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const popupSourceUrl = new URL('../../main/assets/english/popup/popup.js', import.meta.url);
const japaneseLanguageUrl = new URL('../../main/assets/hoshi-web/shared/language-ja.js', import.meta.url);
const japaneseSelectionUrl = new URL('../../main/assets/hoshi-web/shared/selection-ja.js', import.meta.url);
const sharedSelectionUrl = new URL('../../main/assets/english/shared/selection.js', import.meta.url);

class FakeContainer {
    constructor() {
        this.listeners = new Map();
        this.clickAttached = false;
    }

    addEventListener(type, listener) {
        const listeners = this.listeners.get(type) ?? [];
        listeners.push(listener);
        this.listeners.set(type, listeners);
    }

    dispatch(type, event) {
        (this.listeners.get(type) ?? []).forEach((listener) => listener(event));
    }
}

class FakeElement {
    constructor(matches = [], tagName = 'div') {
        this.attributes = new Map();
        this.children = [];
        this.className = '';
        this.classList = {
            contains: (name) => this.className.split(' ').includes(name),
            add: (...names) => {
                this.className = [...new Set([...this.className.split(' ').filter(Boolean), ...names])].join(' ');
            },
            toggle: (name, enabled) => {
                const names = new Set(this.className.split(' ').filter(Boolean));
                if (enabled) names.add(name); else names.delete(name);
                this.className = [...names].join(' ');
            },
        };
        this.childProbeWidth = undefined;
        this.dataset = {};
        this.disabled = false;
        this.matches = new Set(matches);
        this.nodeType = 1;
        this.isConnected = true;
        this.parentElement = null;
        this.probeWidth = 100;
        this.textContent = '';
        this.style = {
            properties: new Map(),
            setProperty(name, value) {
                this.properties.set(name, value);
            },
        };
        this.tagName = tagName.toUpperCase();
    }

    setAttribute(name, value) {
        const stringValue = String(value);
        this.attributes.set(name, stringValue);
        if (name.startsWith('data-')) {
            const dataKey = name.slice(5).replace(/-([a-z])/g, (_, letter) => letter.toUpperCase());
            this.dataset[dataKey] = stringValue;
        }
    }

    getAttribute(name) {
        return this.attributes.get(name) ?? null;
    }

    hasAttribute(name) {
        return this.attributes.has(name);
    }

    appendChild(child) {
        child.parentElement = this;
        if (this.childProbeWidth !== undefined) {
            child.probeWidth = this.childProbeWidth;
        }
        this.children.push(child);
        return child;
    }

    append(...children) {
        children.forEach((child) => this.appendChild(child));
    }

    replaceChildren(...children) {
        this.children = [];
        this.append(...children);
    }

    get childNodes() {
        return this.children;
    }

    set innerHTML(value) {
        if (value === '') this.children = [];
    }

    querySelectorAll() {
        return [];
    }

    addEventListener(type, listener) {
        const listeners = this.listeners?.get(type) ?? [];
        listeners.push(listener);
        this.listeners ??= new Map();
        this.listeners.set(type, listeners);
    }

    dispatch(type, event = {}) {
        (this.listeners?.get(type) ?? []).forEach((listener) => listener(event));
    }

    getBoundingClientRect() {
        return {
            x: 0,
            y: 0,
            left: 0,
            top: 0,
            right: this.probeWidth,
            bottom: 0,
            width: this.probeWidth,
            height: 0,
        };
    }

    closest(selector) {
        const selectors = selector.split(',').map((item) => item.trim());
        return selectors.some((item) => this.matches.has(item) || item === this.tagName.toLowerCase()) ? this : null;
    }

    remove() {
        if (this.parentElement?.children) {
            this.parentElement.children = this.parentElement.children.filter((child) => child !== this);
        }
        this.isConnected = false;
    }
}

function popupContext({
    loadJapaneseLanguageAsset = false,
    loadSelectionAssets = false,
    htmlZoom = '1',
    htmlProbeWidth = 100,
    bodyProbeWidth = 100,
    duplicateStates = {},
    kanjiResult = null,
    getEntry = null,
    lookupRedirect = () => null,
    commitLookupRedirect = () => {},
    sourceHistoryRestored = () => {},
    historyNavigated = () => {},
    mine = () => true,
    fetchImpl = async () => ({ json: async () => ({ type: 'audioSourceList', audioSources: [] }) }),
} = {}) {
    const documentElement = new FakeElement();
    documentElement.childProbeWidth = htmlProbeWidth;
    const body = new FakeContainer();
    body.children = [];
    body.appendChild = function(element) {
        element.parentElement = body;
        element.probeWidth = bodyProbeWidth;
        body.children.push(element);
        return element;
    };
    const documentListeners = new Map();
    const entriesContainer = new FakeElement();
    const searchTextContainer = new FakeElement();
    const overlay = new FakeElement();
    const document = {
        body,
        documentElement,
        addEventListener(type, listener) {
            const listeners = documentListeners.get(type) ?? [];
            listeners.push(listener);
            documentListeners.set(type, listeners);
        },
        dispatch(type, event) {
            (documentListeners.get(type) ?? []).forEach((listener) => listener(event));
        },
        createElement(tagName) {
            return new FakeElement([], tagName);
        },
        createTextNode(text) {
            return { nodeType: 3, textContent: text, parentElement: null };
        },
        getElementById(id) {
            return id === 'entries-container' ? entriesContainer : id === 'search-text' ? searchTextContainer : null;
        },
        scrollingElement: { scrollTop: 0, scrollHeight: 0, clientHeight: 0 },
        querySelectorAll() {
            return [];
        },
        querySelector(selector) {
            return selector === '.overlay' ? overlay : null;
        },
    };
    const selectTextCalls = [];
    const tapOutsideMessages = [];
    const mineEntryMessages = [];
    const duplicateCheckMessages = [];
    const showNotesMessages = [];
    const playWordAudioMessages = [];
    const kanjiRedirectMessages = [];
    const kanjiRedirectCommittedMessages = [];
    let currentDuplicateStates = duplicateStates;
    const window = {
        scrollX: 0,
        scrollY: 0,
        scanLength: 24,
        addEventListener() {},
        getSelection() { return { toString: () => '' }; },
        hoshiSelection: {
            selectText(...args) {
                selectTextCalls.push(args);
                return '位置';
            },
        },
    };
    const context = {
        console,
        document,
        URLSearchParams,
        fetch: fetchImpl,
        setTimeout,
        clearTimeout,
        getComputedStyle(target) {
            return { zoom: target === documentElement ? htmlZoom : '1' };
        },
        Node: { TEXT_NODE: 3 },
        webkit: {
            messageHandlers: {
                lookupRedirect: { postMessage: lookupRedirect },
                lookupRedirectCommitted: { postMessage: commitLookupRedirect },
                sourceHistoryRestored: { postMessage: sourceHistoryRestored },
                historyNavigated: { postMessage: historyNavigated },
                tapOutside: {
                    postMessage(message) {
                        tapOutsideMessages.push(message);
                    },
                },
                popupScrolled: {
                    postMessage() {},
                },
                mineEntry: {
                    postMessage(message) {
                        mineEntryMessages.push(message);
                        return mine(message);
                    },
                },
                duplicateCheck: {
                    postMessage(message) {
                        duplicateCheckMessages.push(message);
                        return typeof currentDuplicateStates === 'function' ? currentDuplicateStates(message) : currentDuplicateStates;
                    },
                },
                showNotes: {
                    postMessage(message) {
                        showNotesMessages.push(message);
                        return true;
                    },
                },
                playWordAudio: {
                    postMessage(message) {
                        playWordAudioMessages.push(message);
                    },
                },
                kanjiRedirect: {
                    postMessage(message) {
                        kanjiRedirectMessages.push(message);
                        return typeof kanjiResult === 'function' ? kanjiResult(message) : kanjiResult;
                    },
                },
                kanjiRedirectCommitted: {
                    postMessage(message) {
                        kanjiRedirectCommittedMessages.push(message);
                    },
                },
                getEntry: {
                    postMessage(index, resultKey) {
                        return getEntry?.(index, resultKey) ?? null;
                    },
                },
            },
        },
        window,
        requestAnimationFrame(callback) {
            callback();
            return 1;
        },
    };
    window.webkit = context.webkit;
    if (loadJapaneseLanguageAsset) {
        vm.runInNewContext(fs.readFileSync(japaneseLanguageUrl, 'utf8'), context);
    }
    if (loadSelectionAssets) {
        vm.runInNewContext(fs.readFileSync(japaneseSelectionUrl, 'utf8'), context);
        vm.runInNewContext(fs.readFileSync(sharedSelectionUrl, 'utf8'), context);
    }
    vm.runInNewContext(fs.readFileSync(popupSourceUrl, 'utf8'), context);
    return {
        context,
        body,
        document,
        selectTextCalls,
        tapOutsideMessages,
        mineEntryMessages,
        duplicateCheckMessages,
        showNotesMessages,
        playWordAudioMessages,
        kanjiRedirectMessages,
        kanjiRedirectCommittedMessages,
        entriesContainer,
        searchTextContainer,
        setDuplicateStates(value) { currentDuplicateStates = value; },
    };
}

test('English exports render each full body and scope each stylesheet once per request', async () => {
    const { context, mineEntryMessages } = popupContext();
    const { window } = context;
    const create = context.document.createElement;
    context.document.createElement = tag => {
        const element = create(tag);
        Object.defineProperty(element, 'innerHTML', {
            get() { return this.children.map(child => child.textContent).join(''); },
        });
        return element;
    };
    const glossaries = ['A', 'B'].map(dictionary => ({ dictionary, content: '"body"', definitionTags: 'n' }));
    window.lookupEntries = [{ glossaries }];
    window.dictionaryStyles = { A: '.a { color: red }', B: '.b { color: blue }' };
    window.excludedDictionaries = ['B'];
    const original = context.ankiGlossaries(0);
    const calls = [];
    for (const name of ['constructDictCss', 'renderStructuredContent']) {
        const real = context[name];
        context[name] = (...args) => { calls.push(name); return real(...args); };
    }
    async function mine(aggregate, singles, sense) {
        window.ankiFormats = [{ id: 'en', definitions: { aggregate, singles, sense } }];
        await context.mineEntry('run', '', [], [], [], 'run', 0, '', 'en');
        return mineEntryMessages.at(-1).payload;
    }
    const full = await mine(true, true, true);
    for (const key of Object.keys(original)) assert.equal(full[key], original[key]);
    assert.equal(calls.filter(name => name === 'constructDictCss').length, 2);
    assert.equal(calls.filter(name => name === 'renderStructuredContent').length, 2);
    calls.length = 0;
    const minimal = await mine(false, false, true);
    assert.equal(minimal.glossary, '');
    assert.equal(minimal.singleGlossaries, '{}');
    assert.equal(minimal.dictionaryMedia, '[]');
    assert.equal(calls.length, 0);
    window.dictionaryStyles.A = '.changed { color: green }';
    const aggregate = await mine(true, false, false);
    assert.match(aggregate.glossary, /changed/);
    assert.equal(aggregate.singleGlossaries, '{}');
    const singles = await mine(false, true, false);
    assert.equal(singles.glossary, '');
    assert.match(singles.singleGlossaries, /changed/);
    window.dictionaryStyles.A = '.big { color: blue; }'.repeat(100);
    const bounded = context.ankiGlossaries(0, null, false, { directBudget: 500 });
    assert.equal(bounded.aggregateOmitted, true);
    assert.equal(bounded.glossary, '');
    assert.equal(bounded.glossaryFirst, '');
    assert.equal(JSON.parse(bounded.singleGlossaries).A, '');
    assert.match(JSON.parse(bounded.singleGlossaries).B, /blue/);
    const first = firstDictionary => context.ankiGlossaries(0, null, false, { directBudget: 500, firstDictionary });
    assert.deepEqual(JSON.parse(first('A').singleGlossaries), { A: '' });
    assert.equal(first('missing').singleGlossaries, bounded.singleGlossaries);
    assert.ok(context.ankiGlossaries(0).glossary.length > 500);
});

test('Anki aggregate glossary excludes categorized dictionaries while explicit glossaries retain them', () => {
    const { context } = popupContext();
    // Render plain glossary text with a minimal DOM; exercise both real glossary builders.
    context.document.createElement = () => ({
        children: [],
        hasAttribute: () => false,
        setAttribute() {},
        appendChild(child) { this.children.push(child); },
        get innerHTML() { return this.children.map(child => child.textContent).join(''); },
    });
    context.window.lookupEntries = [{ glossaries: [
        { dictionary: 'Excluded [2026]', content: 'hidden from aggregate', definitionTags: 'n' },
        { dictionary: 'Included', content: 'included definition', definitionTags: 'n' },
    ] }];
    context.window.excludedDictionaries = ['Excluded [2026]'];
    context.window.dictionaryStyles = {
        'Excluded [2026]': '.excluded { color: red; }',
        Included: '.included { color: blue; }',
    };

    const aggregate = context.constructGlossaryHtml(0);
    assert.doesNotMatch(aggregate, /Excluded|hidden from aggregate|\.excluded/);
    assert.match(aggregate, /\(1, n, Included\)/);
    assert.match(aggregate, /included definition/);
    assert.match(aggregate, /\.included/);
    const single = context.constructSingleGlossaryHtml(0);
    assert.match(single['Excluded [2026]'], /hidden from aggregate/);
    assert.match(single.Included, /included definition/);

    const entry = context.window.lookupEntries[0];
    assert.equal(context.duplicateValuesForEntry(entry, 0).selectionDetails, undefined);
    context.window.selectionPreview = 'Glossaries';
    const details = JSON.parse(context.duplicateValuesForEntry(entry, 0).selectionDetails);
    assert.equal(details.glossary, aggregate);
    assert.deepEqual(JSON.parse(details.singleGlossaries), { ...single });
    context.window.hoshiSelection = { selection: { text: 'chosen' } };
    const selected = context.duplicateValuesForEntry(entry, 0);
    assert.equal(selected['{popup-selection-text}'], 'chosen');
    assert.equal(selected.selectionDetails, undefined);
    context.window.usesSelectedGlossary = true;
    context.window.glossaryPreview = 'Glossaries';
    const fallback = context.duplicateValuesForEntry(entry, 0);
    assert.equal(fallback['{selected-glossary}'], '');
    assert.equal(JSON.parse(fallback.selectionDetails).glossary, aggregate);
    vm.runInContext("selectedDictionaries[0] = { name: 'Included' };", context);
    const selectedDetails = JSON.parse(context.duplicateValuesForEntry(entry, 0).selectionDetails);
    assert.equal(selectedDetails.selectedDictionary, 'Included');
    assert.equal(selectedDetails.glossary, undefined);
    assert.deepEqual(JSON.parse(selectedDetails.singleGlossaries), { Included: single.Included });

    context.window.excludedDictionaries = ['Excluded [2026]', 'Included'];
    assert.doesNotMatch(context.constructGlossaryHtml(0), /<li|<style>/);
    context.window.excludedDictionaries = [];
    assert.match(context.constructGlossaryHtml(0), /hidden from aggregate/);
    assert.equal(context.window.lookupEntries[0].glossaries.length, 2);
});

function redirectReply(firstEntry, resultKey = 'redirect-1') {
    return { resultKey, count: 1, firstEntry };
}

test('source text renders code points and redirects exact suffix with matched highlight and scroll preservation', async () => {
    const requests = [];
    const entry = { expression: '𠮟る', reading: 'しかる', matched: '𠮟る', glossaries: [], frequencies: [], pitches: [] };
    const setup = popupContext({
        htmlZoom: '2',
        lookupRedirect: (query, resultKey) => { requests.push([query, resultKey]); return redirectReply(entry); },
    });
    setup.context.window.replacePopupResults(0, [], '前𠮟る 後', null, false, 'initial-source');
    const source = setup.searchTextContainer;
    assert.equal(source.hidden, false);
    assert.deepEqual(source.children.map(span => span.textContent), ['前', '𠮟', 'る', ' ', '後']);
    setup.document.scrollingElement.scrollTop = 147;
    await source.onclick({ target: source.children[1], stopPropagation() {} });
    await flushAsyncWork();
    assert.deepEqual(requests, [['𠮟る 後', 'initial-source']]);
    assert.deepEqual(source.children.map(span => span.classList.contains('matched')), [false, true, true, false, false]);
    assert.equal(setup.document.scrollingElement.scrollTop, 147);
    assert.equal(setup.entriesContainer.children[0].dataset.entryIndex, '0');
    setup.context.redirect(1);
    assert.equal(setup.document.scrollingElement.scrollTop, 0);
});

test('source text touch target bypasses generic selection and outside dismissal', () => {
    const setup = popupContext();
    const target = new FakeElement(['#search-text']);
    assert.equal(setup.context.handlePopupTap(target, 10, 10), false);
    assert.deepEqual(setup.tapOutsideMessages, []);
    assert.deepEqual(setup.selectTextCalls, []);
});

for (const popupScale of [0.8, 1, 2]) test(`source redirect retains visual scroll at scale ${popupScale} while later results load`, async () => {
    const entry = { expression: '猫', reading: 'ねこ', matched: '猫', glossaries: [], frequencies: [], pitches: [] };
    let entryRequests = 0;
    let finishRenderingEntry;
    const setup = popupContext({
        htmlZoom: String(popupScale),
        lookupRedirect: () => ({ resultKey: 'redirect-1', count: 2, firstEntry: entry }),
        getEntry: (index, resultKey) => {
            assert.equal(index, 1);
            assert.equal(resultKey, 'redirect-1');
            entryRequests++;
            return new Promise(resolve => { finishRenderingEntry = resolve; });
        },
    });
    const viewportHeight = 600;
    const sourceHeight = 240;
    const entries = setup.entriesContainer;
    const source = setup.searchTextContainer;
    let top = 0;
    function clamp(value) {
        // Model browser scroll bounds from visible source and current/minimum entry height.
        const minimumHeight = (parseFloat(entries.style.minHeight) || 0) / 100 * viewportHeight * popupScale;
        const entriesHeight = Math.max(entries.children.length ? 900 : 0, minimumHeight);
        const contentHeight = (source.hidden ? 0 : sourceHeight) + entriesHeight;
        return Math.max(0, Math.min(value, contentHeight - viewportHeight));
    }
    Object.defineProperty(setup.document.scrollingElement, 'scrollTop', {
        get: () => top = clamp(top),
        set: value => { top = clamp(value); },
    });
    Object.defineProperty(entries, 'innerHTML', {
        set(value) {
            if (value === '') entries.children = [];
            top = clamp(top);
        },
    });

    setup.context.window.replacePopupResults(0, [], '猫後');
    entries.appendChild(new FakeElement());
    setup.document.scrollingElement.scrollTop = 180;
    await source.onclick({ target: source.children[0], stopPropagation() {} });
    assert.equal(entryRequests, 1);
    assert.equal(entries.children.length, 1);
    assert.equal(setup.document.scrollingElement.scrollTop, 180);

    finishRenderingEntry(entry);
    await flushAsyncWork();
    assert.equal(entries.children[0].dataset.entryIndex, '0');
    assert.equal(setup.document.scrollingElement.scrollTop, 180);

    setup.context.window.replacePopupResults(0, []);
    setup.document.scrollingElement.scrollTop = 180;
    assert.equal(setup.document.scrollingElement.scrollTop, 0);
    assert.equal(entries.style.minHeight, '');
});

for (const [text, firstIndex, secondIndex, offsets] of [
    ['猫と猫', 0, 2, [0, 2]],
    ['𠮟猫と猫', 1, 3, [2, 4]],
]) test(`source history restores repeated-word highlights and UTF-16 mining offsets for ${text}`, async () => {
    const entry = { expression: '猫', reading: 'ねこ', matched: '猫', glossaries: [], frequencies: [], pitches: [] };
    const restored = [];
    const histories = [];
    let redirects = 0;
    const setup = popupContext({
        lookupRedirect: () => redirectReply(entry, `lookup-${++redirects}`),
        sourceHistoryRestored: (offset, resultKey) => restored.push([offset, resultKey]),
        historyNavigated: state => histories.push({ ...state }),
    });
    setup.context.window.replacePopupResults(0, [], text, null, false, 'initial');
    const source = setup.searchTextContainer;
    const highlighted = () => source.children.flatMap((span, index) => span.classList.contains('matched') ? [index] : []);
    await source.onclick({ target: source.children[firstIndex], stopPropagation() {} });
    await flushAsyncWork();
    await source.onclick({ target: source.children[secondIndex], stopPropagation() {} });
    await flushAsyncWork();
    assert.deepEqual(highlighted(), [secondIndex]);
    setup.context.window.navigateBack();
    assert.deepEqual(highlighted(), [firstIndex]);
    assert.deepEqual(restored, [[offsets[0], 'lookup-2']]);
    setup.context.window.navigateForward();
    assert.deepEqual(highlighted(), [secondIndex]);
    assert.deepEqual(restored, offsets.map(offset => [offset, 'lookup-2']));
    assert.deepEqual(histories, [
        { resultKey: 'lookup-2', backCount: 1, forwardCount: 1 },
        { resultKey: 'lookup-2', backCount: 2, forwardCount: 0 },
    ]);
});

test('ordinary popup history does not emit source restoration messages', () => {
    const restored = [];
    const setup = popupContext({ sourceHistoryRestored: offset => restored.push(offset) });
    setup.context.window.replacePopupResults(0, []);
    setup.context.redirect(0);
    setup.context.window.navigateBack();
    assert.deepEqual(restored, []);
});

test('source history restores initial mining offset and null after a non-suffix glossary redirect', async () => {
    const entry = { expression: '猫', reading: 'ねこ', matched: '猫', glossaries: [], frequencies: [], pitches: [] };
    const restored = [];
    const setup = popupContext({ lookupRedirect: () => redirectReply(entry), sourceHistoryRestored: offset => restored.push(offset) });
    setup.context.window.replacePopupResults(0, [], '猫と猫', 0);
    const source = setup.searchTextContainer;
    await source.onclick({ target: source.children[2], stopPropagation() {} });
    await flushAsyncWork();
    setup.context.window.navigateBack();
    assert.deepEqual(restored, [0]);
    setup.context.window.navigateForward();
    setup.context.redirect(0);
    assert.equal(source.children.some(span => span.classList.contains('matched')), false);
    setup.context.window.navigateBack();
    setup.context.window.navigateForward();
    assert.deepEqual(restored, [0, 2, 2, null]);
    setup.context.redirect(0, 0, '猫');
    setup.context.redirect(0, 0, '犬');
    setup.context.window.navigateBack();
    assert.equal(restored.at(-1), 2);
});

test('reset or replacement discards pending source redirect replies', async () => {
    for (const reset of [true, false]) {
        let resolveLookup;
        const commits = [];
        const setup = popupContext({
            lookupRedirect: () => new Promise(resolve => { resolveLookup = resolve; }),
            commitLookupRedirect: id => commits.push(id),
        });
        setup.context.window.replacePopupResults(0, [], '猫後');
        const pending = setup.searchTextContainer.onclick({ target: setup.searchTextContainer.children[0], stopPropagation() {} });
        if (reset) setup.context.window.resetPopupResults();
        setup.context.window.replacePopupResults(0, [], '新しい文');
        resolveLookup(redirectReply({ matched: '猫' }));
        await pending;
        assert.deepEqual(commits, []);
        assert.equal(setup.context.window.entryCount, 0);
        assert.equal(setup.searchTextContainer.children.map(span => span.textContent).join(''), '新しい文');
        assert.equal(setup.searchTextContainer.children.some(span => span.classList.contains('matched')), false);
    }
});

test('later source tap invalidates an earlier lookup awaiting redirect', async () => {
    let resolveFirstLookup;
    const commits = [];
    const entry = { expression: '犬', reading: 'いぬ', matched: '犬', glossaries: [], frequencies: [], pitches: [] };
    const setup = popupContext({
        lookupRedirect: query => query === '猫犬'
            ? new Promise(resolve => { resolveFirstLookup = resolve; })
            : redirectReply(entry, 'second'),
        commitLookupRedirect: id => commits.push(id),
    });
    setup.context.window.replacePopupResults(0, [], '猫犬');
    const source = setup.searchTextContainer;
    const first = source.onclick({ target: source.children[0], stopPropagation() {} });
    await flushAsyncWork();
    const second = source.onclick({ target: source.children[1], stopPropagation() {} });
    await second;
    assert.deepEqual(source.children.map(span => span.classList.contains('matched')), [false, true]);

    resolveFirstLookup(redirectReply(entry, 'first'));
    await first;
    assert.deepEqual(commits, ['second']);
    assert.deepEqual(source.children.map(span => span.classList.contains('matched')), [false, true]);
});

test('glossary redirect supersedes a pending source redirect and seeds its result', async () => {
    let resolveSource;
    const commits = [];
    const entry = { expression: '犬', reading: 'いぬ', matched: '犬', glossaries: [] };
    const setup = popupContext({
        lookupRedirect: query => query === '猫犬'
            ? new Promise(resolve => { resolveSource = resolve; })
            : redirectReply(entry, 'glossary'),
        commitLookupRedirect: id => commits.push(id),
    });
    setup.context.window.replacePopupResults(0, [], '猫犬');
    const source = setup.searchTextContainer;
    const pending = source.onclick({ target: source.children[0], stopPropagation() {} });
    await flushAsyncWork();
    const glossary = new FakeElement();
    setup.context.renderStructuredContent(glossary, { tag: 'a', href: '?query=%E7%8A%AC', content: '犬' });
    await glossary.children[0].onclick({ preventDefault() {}, stopPropagation() {} });
    resolveSource(redirectReply(entry, 'source'));
    await pending;
    assert.deepEqual(commits, ['glossary']);
    assert.equal(setup.context.window.lookupEntries[0], entry);
    assert.equal(source.children.some(span => span.classList.contains('matched')), false);
});

test('Kanji redirect invalidates a source lookup awaiting redirect', async () => {
    let resolveLookup;
    const entry = { expression: '猫', reading: 'ねこ', matched: '猫', glossaries: [], frequencies: [], pitches: [] };
    const setup = popupContext({
        lookupRedirect: () => new Promise(resolve => { resolveLookup = resolve; }),
        getEntry: () => entry,
    });
    setup.context.window.replacePopupResults(0, [], '猫犬');
    const pending = setup.searchTextContainer.onclick({
        target: setup.searchTextContainer.children[0],
        stopPropagation() {},
    });
    await flushAsyncWork();

    setup.context.redirectKanji({ character: '犬', entries: [] });
    resolveLookup(redirectReply(entry));
    await pending;

    assert.equal(setup.entriesContainer.children[0].classList.contains('kanji-entry'), true);
});

test('source zero-result lookup preserves results highlight and scroll; replacement and reset clear source', async () => {
    let found = true;
    let calls = 0;
    const entry = { expression: '猫', reading: 'ねこ', matched: '猫', glossaries: [], frequencies: [], pitches: [] };
    const setup = popupContext({ lookupRedirect: () => { calls++; return found ? redirectReply(entry) : null; } });
    setup.context.window.replacePopupResults(0, [], '猫後');
    setup.context.window.replacePopupResults(0, [], '猫後');
    const source = setup.searchTextContainer;
    assert.equal(source.children.length, 2);
    await source.onclick({ target: source.children[0], stopPropagation() {} });
    await flushAsyncWork();
    const rendered = setup.entriesContainer.children.slice();
    found = false;
    setup.document.scrollingElement.scrollTop = 89;
    await source.onclick({ target: source.children[1], stopPropagation() {} });
    assert.equal(calls, 2);
    assert.deepEqual(setup.entriesContainer.children, rendered);
    assert.deepEqual(source.children.map(span => span.classList.contains('matched')), [true, false]);
    assert.equal(setup.document.scrollingElement.scrollTop, 89);
    setup.context.window.replacePopupResults(0, []);
    assert.equal(source.hidden, true);
    assert.equal(source.children.length, 0);
    setup.context.window.replacePopupResults(0, [], '猫');
    setup.context.window.resetPopupResults();
    assert.equal(source.hidden, true);
    assert.equal(source.children.length, 0);
});

async function flushAsyncWork(turns = 8) {
    for (let turn = 0; turn < turns; turn++) {
        await Promise.resolve();
    }
}

function touchEvent(target, x, y, cancelable = false) {
    return {
        target,
        touches: [{ clientX: x, clientY: y }],
        changedTouches: [{ clientX: x, clientY: y }],
        cancelable,
        defaultPrevented: false,
        preventDefault() {
            this.defaultPrevented = true;
        },
    };
}

function clickEvent(target, x, y) {
    return {
        target,
        clientX: x,
        clientY: y,
        defaultPrevented: false,
        preventDefault() {
            this.defaultPrevented = true;
        },
    };
}

function descendants(element) {
    const out = [];
    for (const child of element.children ?? []) {
        out.push(child);
        out.push(...descendants(child));
    }
    return out;
}

test('popup touch tap selects text even when WebView suppresses the follow-up click', () => {
    const { context, selectTextCalls, tapOutsideMessages } = popupContext();
    const container = new FakeContainer();
    const target = new FakeElement(['.glossary-content']);

    context.installPopupTapHandlers(container);
    container.dispatch('touchstart', touchEvent(target, 48, 148));
    const end = touchEvent(target, 48, 148, true);
    container.dispatch('touchend', end);

    assert.equal(selectTextCalls.length, 1);
    assert.deepEqual(selectTextCalls[0], [48, 148, 24, 48, 148]);
    assert.equal(tapOutsideMessages.length, 0);
    assert.equal(end.defaultPrevented, true);
});

test('popup tap coordinates ignore user body zoom when popup scale is active', () => {
    const { context, selectTextCalls } = popupContext({
        htmlZoom: '0.95',
        htmlProbeWidth: 95,
        bodyProbeWidth: 104.5,
    });
    const container = new FakeContainer();
    const target = new FakeElement(['.glossary-content']);

    context.installPopupTapHandlers(container);
    container.dispatch('click', clickEvent(target, 45.35555648803711, 233.93334197998047));

    assert.equal(selectTextCalls.length, 1);
    assert.deepEqual(
        selectTextCalls[0],
        [45.35555648803711, 233.93334197998047, 24, 45.35555648803711, 233.93334197998047],
    );
});

test('popup geometry keeps scaled visual positions in the scroll coordinate space', () => {
    const { context, document } = popupContext({ htmlZoom: '1.5' });
    document.scrollingElement = { scrollTop: 615 };
    context.window.scrollX = 10;
    context.window.scrollY = 20;
    const entry = new FakeElement();
    entry.offsetTop = 615;
    entry.getBoundingClientRect = () => ({ top: 307 });
    const scrollCalls = [];
    entry.scrollIntoView = (options) => scrollCalls.push(options);

    assert.equal(context.window.hoshiPopupGeometry.elementDocumentTop(entry), 922);
    context.window.hoshiPopupGeometry.scrollElementToTop(entry);
    assert.equal(scrollCalls.length, 1);
    assert.equal(scrollCalls[0].block, 'start');
    assert.equal(scrollCalls[0].inline, 'nearest');
    assert.equal(scrollCalls[0].behavior, 'instant');
    assert.deepEqual(
        JSON.parse(JSON.stringify(context.window.hoshiPopupGeometry.bridgeSelectionRect({
            x: 100,
            y: 200,
            width: 40,
            height: 20,
        }))),
        { x: 155, y: 310, width: 60, height: 30 },
    );
    assert.deepEqual(
        JSON.parse(JSON.stringify(context.window.hoshiPopupGeometry.visualViewportPointToLayout(300, 150))),
        { x: 200, y: 100 },
    );
});

test('popup fixed layout coordinates use CSS zoom even when DOM rects already include zoom', () => {
    const { context } = popupContext({ htmlZoom: '1.6', htmlProbeWidth: 160 });
    const geometry = context.window.hoshiPopupGeometry;

    assert.equal(geometry.bridgeRectScale(), 1, 'Chromium DOM rects need no native bridge correction');
    assert.deepEqual(
        JSON.parse(JSON.stringify(geometry.visualViewportPointToLayout(320, 160))),
        { x: 200, y: 100 },
    );
});

test('popup touch tap suppresses the duplicate click generated for the same tap', () => {
    const { context, selectTextCalls } = popupContext();
    const container = new FakeContainer();
    const target = new FakeElement(['.glossary-content']);

    context.installPopupTapHandlers(container);
    container.dispatch('touchstart', touchEvent(target, 48, 148));
    container.dispatch('touchend', touchEvent(target, 48, 148, true));
    const duplicateClick = clickEvent(target, 49, 149);
    container.dispatch('click', duplicateClick);

    assert.equal(selectTextCalls.length, 1);
    assert.equal(duplicateClick.defaultPrevented, true);
});

test('popup touch tap lets interactive controls keep their click behavior', () => {
    const { context, selectTextCalls, tapOutsideMessages } = popupContext();
    const container = new FakeContainer();
    const target = new FakeElement(['summary']);

    context.installPopupTapHandlers(container);
    container.dispatch('touchstart', touchEvent(target, 48, 148));
    const end = touchEvent(target, 48, 148, true);
    container.dispatch('touchend', end);
    const click = clickEvent(target, 48, 148);
    container.dispatch('click', click);

    assert.equal(selectTextCalls.length, 0);
    assert.equal(tapOutsideMessages.length, 0);
    assert.equal(end.defaultPrevented, false);
    assert.equal(click.defaultPrevented, false);
});

test('popup click still selects text when there was no touch fallback', () => {
    const { context, selectTextCalls } = popupContext();
    const container = new FakeContainer();
    const target = new FakeElement(['.glossary-content']);

    context.installPopupTapHandlers(container);
    container.dispatch('click', clickEvent(target, 48, 148));

    assert.equal(selectTextCalls.length, 1);
});

test('popup content blank area click posts tapOutside through the document handler', () => {
    const { document, tapOutsideMessages } = popupContext();
    const target = new FakeElement();

    document.dispatch('click', clickEvent(target, 48, 480));

    assert.deepEqual(tapOutsideMessages, [null]);
});

test('popup viewport blank area click posts tapOutside when it misses body content', () => {
    const { document, tapOutsideMessages } = popupContext();

    document.dispatch('click', clickEvent(document.documentElement, 48, 640));

    assert.deepEqual(tapOutsideMessages, [null]);
});

test('popup action controls remain DOM buttons even if a legacy native button flag is present', () => {
    const { context } = popupContext();

    context.window.nativePopupButtons = true;
    const audioSlot = context.createButtonSlot('audio', 0);
    const mineSlot = context.createButtonSlot('mine', 1, false);
    const circleSlot = context.createButtonSlot('mine', 2, true, 'format-circle', 'circle-small');

    assert.equal(audioSlot.tagName, 'BUTTON');
    assert.equal(audioSlot.type, 'button');
    assert.equal(audioSlot.getAttribute('aria-label'), 'Play audio');
    assert.equal(audioSlot.children.length, 1);
    assert.equal(audioSlot.children[0].className, 'button-slot-icon');
    assert.equal(mineSlot.tagName, 'BUTTON');
    assert.equal(mineSlot.disabled, true);
    assert.equal(circleSlot.dataset.formatId, 'format-circle');
    assert.match(circleSlot.style.properties.get('--button-icon-url'), /add_circle\.svg/);
});

test('popup renders ordered format buttons with independent icon and disabled state', () => {
    const { context } = popupContext();
    context.window.ankiBackendAvailable = true;
    context.window.ankiFormats = [
        { id: 'word', icon: 'square', isValid: true },
        { id: 'sentence', icon: 'circle-small', isValid: false },
        { id: 'listening', icon: 'diamond', isValid: true },
    ];
    const container = new FakeElement();

    const formats = context.appendAnkiFormatButtons(container, 4);
    const mineButtons = descendants(container).filter((button) => button.dataset.kind === 'mine');

    assert.equal(formats.length, 3);
    assert.deepEqual(container.children.map((button) => button.dataset.formatId), ['word', 'sentence', 'listening']);
    assert.equal(mineButtons[0].disabled, false);
    assert.equal(mineButtons[1].disabled, true);
    assert.match(mineButtons[1].style.properties.get('--button-icon-url'), /add_circle\.svg/);
    assert.match(mineButtons[2].style.properties.get('--button-icon-url'), /diamond\.svg/);
});

test('popup places Anki formats before audio and keeps each notes action with its format', async () => {
    const { context } = popupContext({
        duplicateStates: { word: true, sentence: true },
    });
    context.window.audioSources = ['https://example.com/audio'];
    context.window.ankiBackendAvailable = true;
    context.window.allowDupes = false;
    context.window.disableShowNotes = false;
    context.window.ankiFormats = [
        { id: 'word', icon: 'square', isValid: true },
        { id: 'sentence', icon: 'circle', isValid: true },
    ];
    context.window.lookupEntries = [{ expression: '猫', reading: '猫' }];

    const header = context.createEntryHeader({ expression: '猫', reading: '猫' }, 0);
    await Promise.resolve();
    const buttons = header.children.find((child) => child.className === 'header-buttons');

    assert.deepEqual(
        buttons.children.map((child) => child.dataset.formatId || child.dataset.kind),
        ['word', 'sentence', 'audio'],
    );
    const [wordActions, sentenceActions, audioButton] = buttons.children;
    assert.equal(wordActions.className, 'anki-format-actions');
    assert.deepEqual(wordActions.children.map((child) => child.dataset.kind), ['notes', 'mine']);
    assert.equal(wordActions.children[0].hidden, false);
    assert.equal(sentenceActions.className, 'anki-format-actions');
    assert.deepEqual(sentenceActions.children.map((child) => child.dataset.kind), ['mine', 'notes']);
    assert.equal(sentenceActions.children[1].dataset.placement, 'above');
    assert.equal(sentenceActions.children[1].hidden, false);
    assert.equal(audioButton.dataset.kind, 'audio');
});

test('audio candidate menu preserves source order, numbers duplicate names, and shares selection with mining', async () => {
    const requestedTargets = [];
    const setup = popupContext({
        fetchImpl: async (requestUrl) => {
            const target = decodeURIComponent(requestUrl.split('url=')[1]);
            requestedTargets.push(target);
            const audioSources = target.startsWith('local://')
                ? [{ name: 'NHK16 1', url: 'local-exact.opus' }]
                : [
                    { name: 'Voice', url: 'remote-a.mp3' },
                    { name: 'Voice', url: 'remote-b.mp3' },
                ];
            return { json: async () => ({ type: 'audioSourceList', audioSources }) };
        },
    });
    const { context, mineEntryMessages, playWordAudioMessages } = setup;
    context.window.audioSources = [
        { name: 'Local', url: 'local://?term={term}&reading={reading}' },
        { name: 'Remote', url: 'remote://?term={term}&reading={reading}' },
    ];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];

    const initialMenu = await context.getAudioMenu(0);

    assert.deepEqual([...initialMenu.names], ['Local: NHK16 1', 'Remote: Voice', 'Remote: Voice 2']);
    assert.equal(initialMenu.selected, -1);
    assert.deepEqual(requestedTargets, ['local://?term=%E7%8C%AB&reading=%E3%81%AD%E3%81%93', 'remote://?term=%E7%8C%AB&reading=%E3%81%AD%E3%81%93']);

    await context.playEntryAudio(0, 1);
    assert.equal(playWordAudioMessages.at(-1).url, 'remote-a.mp3');
    assert.equal((await context.getAudioMenu(0)).selected, 1);

    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
    assert.equal(mineEntryMessages.at(-1).payload.audio, 'remote-a.mp3');
    assert.equal(requestedTargets.length, 2);
});

test('audio candidate loading continues after an enabled source fails', async () => {
    const requestedTargets = [];
    const { context } = popupContext({
        fetchImpl: async (requestUrl) => {
            const target = decodeURIComponent(requestUrl.split('url=')[1]);
            requestedTargets.push(target);
            if (target.startsWith('broken://')) {
                throw new Error('source unavailable');
            }
            return {
                json: async () => ({
                    type: 'audioSourceList',
                    audioSources: [{ name: 'Voice', url: 'working.mp3' }],
                }),
            };
        },
    });
    context.window.audioSources = [
        { name: 'Broken', url: 'broken://?term={term}&reading={reading}' },
        { name: 'Working', url: 'working://?term={term}&reading={reading}' },
    ];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];

    const menu = await context.getAudioMenu(0);

    assert.deepEqual([...menu.names], ['Working: Voice']);
    assert.deepEqual(requestedTargets, [
        'broken://?term=%E7%8C%AB&reading=%E3%81%AD%E3%81%93',
        'working://?term=%E7%8C%AB&reading=%E3%81%AD%E3%81%93',
    ]);
});

test('audio candidate cache is cleared when popup results reset', async () => {
    let requestCount = 0;
    const { context } = popupContext({
        fetchImpl: async () => ({
            json: async () => ({
                type: 'audioSourceList',
                audioSources: [{ name: 'Voice', url: `audio-${++requestCount}.mp3` }],
            }),
        }),
    });
    context.window.audioSources = [{ name: 'Remote', url: 'remote://?term={term}&reading={reading}' }];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];

    assert.deepEqual([...(await context.getAudioMenu(0)).names], ['Remote: Voice']);
    assert.equal(requestCount, 1);

    context.window.resetPopupResults();
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
    assert.deepEqual([...(await context.getAudioMenu(0)).names], ['Remote: Voice']);
    assert.equal(requestCount, 2);
});

test('pending audio selection cannot leak across popup reset', async () => {
    let requestCount = 0;
    let resolveFirstRequest;
    const { context, playWordAudioMessages } = popupContext({
        fetchImpl: async () => {
            requestCount += 1;
            if (requestCount === 1) {
                return await new Promise((resolve) => {
                    resolveFirstRequest = () => resolve({
                        json: async () => ({
                            type: 'audioSourceList',
                            audioSources: [{ name: 'Old', url: 'old.mp3' }],
                        }),
                    });
                });
            }
            return {
                json: async () => ({
                    type: 'audioSourceList',
                    audioSources: [{ name: 'New', url: 'new.mp3' }],
                }),
            };
        },
    });
    context.window.audioSources = [{ name: 'Remote', url: 'remote://?term={term}&reading={reading}' }];
    context.window.lookupEntries = [{ expression: '旧', reading: 'きゅう' }];

    const pendingPlayback = context.playEntryAudio(0);
    context.window.resetPopupResults();
    context.window.lookupEntries = [{ expression: '新', reading: 'しん' }];
    resolveFirstRequest();
    await pendingPlayback;

    assert.deepEqual(playWordAudioMessages, []);
    await context.playEntryAudio(0);
    assert.equal(playWordAudioMessages.at(-1).url, 'new.mp3');
});

test('long pressing audio opens the candidate menu without also playing the default', async () => {
    const setup = popupContext({
        fetchImpl: async () => ({
            json: async () => ({ type: 'audioSourceList', audioSources: [{ name: 'Voice', url: 'voice.mp3' }] }),
        }),
    });
    const { body, context, playWordAudioMessages } = setup;
    context.window.audioSources = [{ name: 'Remote', url: 'remote://?term={term}&reading={reading}' }];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
    const audioSlot = context.createButtonSlot('audio', 0);
    const event = {
        clientX: 12,
        clientY: 16,
        preventDefault() {},
        stopPropagation() {},
    };

    audioSlot.dispatch('pointerdown', event);
    await new Promise((resolve) => setTimeout(resolve, 425));
    await flushAsyncWork();
    audioSlot.dispatch('pointerup', event);
    audioSlot.dispatch('click', event);

    assert.equal(body.children.some((child) => child.className === 'audio-candidate-menu'), true);
    assert.deepEqual(playWordAudioMessages, []);
});

test('audio candidate menu renders localized disabled empty state', async () => {
    const { body, context } = popupContext();
    context.window.audioSources = [{ name: 'Remote', url: 'remote://?term={term}&reading={reading}' }];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
    context.window.noAudioFoundText = '未找到音频';
    const anchor = new FakeElement();

    await context.showAudioCandidateMenu(0, anchor);

    const menu = body.children.find((child) => child.className === 'audio-candidate-menu');
    assert.equal(menu.children.length, 1);
    assert.equal(menu.children[0].textContent, '未找到音频');
    assert.equal(menu.children[0].disabled, true);
});

test('duplicate refresh updates every format and creates or removes show-notes buttons', async () => {
    const setup = popupContext({
        duplicateStates: {
            word: { isDuplicate: true, hasRemoteNote: false },
            sentence: { isDuplicate: false, hasRemoteNote: false },
            listening: { isDuplicate: true, hasRemoteNote: true },
        },
    });
    const { context } = setup;
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', matched: '猫' }];
    context.window.ankiBackendAvailable = true;
    context.window.allowDupes = false;
    context.window.disableShowNotes = false;
    context.window.ankiFormats = [
        { id: 'word', icon: 'square', isValid: true },
        { id: 'sentence', icon: 'circle', isValid: true },
        { id: 'listening', icon: 'diamond', isValid: true },
    ];
    const container = new FakeElement();
    context.appendAnkiFormatButtons(container, 0);
    const notesButtons = descendants(container).filter((button) => button.dataset.kind === 'notes');

    assert.deepEqual(notesButtons.map((button) => button.style.display), ['none', 'none', 'none']);

    await context.refreshAnkiDuplicateStates(0, container);

    const mineButtons = descendants(container).filter((button) => button.dataset.kind === 'mine');
    assert.deepEqual(mineButtons.map((button) => button.dataset.state), ['duplicate', 'default', 'duplicate']);
    assert.deepEqual(mineButtons.map((button) => button.disabled), [true, false, true]);
    assert.equal(descendants(container).filter((button) => button.dataset.kind === 'notes' && !button.hidden).length, 1);
    assert.deepEqual(notesButtons.map((button) => button.style.display), ['none', 'none', '']);
    assert.match(mineButtons[2].style.properties.get('--button-icon-url'), /diamond_fill\.svg/);

    setup.setDuplicateStates({ word: false, sentence: false, listening: false });
    await context.refreshAnkiDuplicateStates(0, container);
    assert.equal(descendants(container).filter((button) => button.dataset.kind === 'notes' && !button.hidden).length, 0);
    assert.deepEqual(notesButtons.map((button) => button.style.display), ['none', 'none', 'none']);
    assert.deepEqual(mineButtons.map((button) => button.disabled), [false, false, false]);
});

function miningPopup(options = {}) {
    const setup = popupContext({ duplicateStates: { word: false, sentence: false }, ...options });
    Object.assign(setup.context.window, {
        allowDupes: true,
        preventAccidentalDuplicates: true,
        useAnkiConnect: true,
        ankiBackendAvailable: true,
        ankiFormats: [
            { id: 'word', icon: 'square', isValid: true },
            { id: 'sentence', icon: 'circle', isValid: true },
        ],
    });
    mountMiningEntries(setup);
    return setup;
}

function mountMiningEntries(setup, expressions = ['猫', '犬']) {
    const { context, entriesContainer } = setup;
    context.window.lookupEntries = expressions.map(expression => ({
        expression, reading: expression, matched: expression,
        frequencies: [], pitches: [], rules: [], glossaries: [],
    }));
    context.window.entryCount = expressions.length;
    setup.containers = expressions.map((_, index) => {
        const container = new FakeElement();
        container.dataset.entryIndex = String(index);
        context.appendAnkiFormatButtons(container, index);
        entriesContainer.appendChild(container);
        return container;
    });
    setup.mineButton = (index = 0, formatId = 'word') => descendants(setup.containers[index])
        .find(button => button.dataset.kind === 'mine' && button.dataset.formatId === formatId);
}

for (const existingNote of [false, true]) {
    test(`mining guard locks a successful format immediately with existing note=${existingNote}`, async () => {
        const setup = miningPopup({ duplicateStates: { word: existingNote, sentence: false } });
        const { context, containers, mineButton, mineEntryMessages } = setup;
        await context.refreshAnkiDuplicateStates(0, containers[0]);
        assert.equal(mineButton().disabled, false);

        await context.mineEntryAtIndex(0, 'word', containers[0]);

        assert.equal(mineButton().disabled, true);
        assert.match(mineButton().style.properties.get('--button-icon-url'), /check_box\.svg/);
        assert.equal(mineButton(0, 'sentence').disabled, false);
        assert.equal(mineButton(1).disabled, false);
        await context.refreshAnkiDuplicateStates(0, containers[0]);
        await context.mineEntryAtIndex(0, 'word', containers[0]);
        assert.equal(mineEntryMessages.length, 1);
        await context.mineEntryAtIndex(0, 'sentence', containers[0]);
        await context.mineEntryAtIndex(1, 'word', containers[1]);
        assert.deepEqual(mineEntryMessages.map(message => message.formatId), ['word', 'sentence', 'word']);
    });
}

test('mining guard survives a duplicate response arriving during an in-flight request', async () => {
    let finishMining, finishDuplicateCheck;
    const setup = miningPopup({ mine: () => new Promise(resolve => { finishMining = resolve; }) });
    const { context, containers, mineButton, mineEntryMessages } = setup;
    setup.setDuplicateStates(() => new Promise(resolve => { finishDuplicateCheck = resolve; }));
    const staleRefresh = context.refreshAnkiDuplicateStates(0, containers[0]);
    const mining = context.mineEntryAtIndex(0, 'word', containers[0]);
    const repeated = context.mineEntryAtIndex(0, 'word', containers[0]);
    assert.equal(mineEntryMessages.length, 1);

    finishDuplicateCheck({ word: false, sentence: false });
    await staleRefresh;
    assert.equal(mineButton().disabled, true);
    assert.equal(mineButton(0, 'sentence').disabled, true);
    setup.setDuplicateStates({ word: false, sentence: false });
    finishMining(true);
    await mining;
    await repeated;
    assert.equal(mineButton().disabled, true);
    assert.equal(mineButton(0, 'sentence').disabled, false);
});

for (const failure of ['false', 'exception']) {
    test(`mining guard permits retry after ${failure}`, async () => {
        let calls = 0;
        const setup = miningPopup({ mine: () => {
            if (++calls > 1) return true;
            if (failure === 'exception') throw new Error('backend unavailable');
            return false;
        } });
        const { context, containers, mineButton, mineEntryMessages } = setup;
        await context.mineEntryAtIndex(0, 'word', containers[0]);
        assert.equal(mineButton().disabled, false);
        assert.equal(mineButton(0, 'sentence').disabled, false);
        await context.mineEntryAtIndex(0, 'word', containers[0]);
        assert.equal(mineEntryMessages.length, 2);
        assert.equal(mineButton().disabled, true);
    });
}

test('mining guard restores retryable buttons when the backend and duplicate lookup are unavailable', async () => {
    let offline = false;
    const setup = miningPopup({
        duplicateStates: { word: true, sentence: false },
        mine: () => !offline,
    });
    const { context, containers, mineButton, mineEntryMessages } = setup;
    await context.refreshAnkiDuplicateStates(0, containers[0]);
    await context.mineEntryAtIndex(0, 'sentence', containers[0]);
    offline = true;
    setup.setDuplicateStates({});

    await context.mineEntryAtIndex(0, 'word', containers[0]);

    assert.equal(mineButton().disabled, false);
    assert.match(mineButton().style.properties.get('--button-icon-url'), /check_box\.svg/);
    assert.equal(mineButton(0, 'sentence').disabled, true);
    offline = false;
    setup.setDuplicateStates({ word: true, sentence: true });
    await context.mineEntryAtIndex(0, 'word', containers[0]);
    assert.equal(mineEntryMessages.length, 3);
    assert.equal(mineButton().disabled, true);
});

test('mining guard shows success before the delayed AnkiDroid duplicate check', async () => {
    const setup = miningPopup();
    const { context, containers, mineButton } = setup;
    context.window.useAnkiConnect = false;
    const timers = [];
    context.setTimeout = callback => { timers.push(callback); };
    await context.mineEntryAtIndex(0, 'word', containers[0]);
    assert.equal(mineButton().disabled, true);
    assert.match(mineButton().style.properties.get('--button-icon-url'), /check_box\.svg/);
    assert.equal(timers.length, 1);
    await timers[0]();
    assert.equal(mineButton().disabled, true);
    assert.equal(mineButton(0, 'sentence').disabled, false);
});

test('mining guard keeps successful buttons through history and ignores glossary or audio changes', async () => {
    const setup = miningPopup();
    const { context, containers, mineButton, mineEntryMessages } = setup;
    await context.mineEntryAtIndex(0, 'word', containers[0]);
    context.redirectKanji({ character: '猫', entries: [] });
    context.window.navigateBack();
    context.window.getSelection = () => ({ toString: () => 'different selection' });
    vm.runInContext("selectedDictionaries[0] = { name: 'Other' }; audioUrls[0] = 'other.mp3';", context);
    await context.mineEntryAtIndex(0, 'word', containers[0]);
    assert.equal(mineEntryMessages.length, 1);
    assert.equal(mineButton().disabled, true);
});

test('mining guard records success while its history result is detached', async () => {
    let finishMining;
    const setup = miningPopup({ mine: () => new Promise(resolve => { finishMining = resolve; }) });
    const { context, containers, mineButton } = setup;
    const mining = context.mineEntryAtIndex(0, 'word', containers[0]);
    context.redirectKanji({ character: '猫', entries: [] });
    descendants(containers[0]).forEach(node => { node.isConnected = false; });
    finishMining(true);
    await mining;
    context.window.navigateBack();
    descendants(containers[0]).forEach(node => { node.isConnected = true; });
    assert.equal(mineButton().disabled, true);
    assert.match(mineButton().style.properties.get('--button-icon-url'), /check_box\.svg/);
    assert.equal(mineButton(0, 'sentence').disabled, false);
});

test('mining guard scopes late completion to old results and allows a newly opened popup', async () => {
    let finishMining;
    const setup = miningPopup({ mine: () => new Promise(resolve => { finishMining = resolve; }) });
    const { context, mineEntryMessages, duplicateCheckMessages } = setup;
    const oldContainer = setup.containers[0];
    const mining = context.mineEntryAtIndex(0, 'word', oldContainer);
    context.window.resetPopupResults();
    descendants(oldContainer).forEach(node => { node.isConnected = false; });
    mountMiningEntries(setup, ['犬']);
    finishMining(true);
    await mining;
    assert.equal(setup.mineButton().disabled, false);
    assert.equal(duplicateCheckMessages.at(-1)['{expression}'], '猫');
    const newMining = context.mineEntryAtIndex(0, 'word', setup.containers[0]);
    finishMining(true);
    await newMining;
    assert.equal(mineEntryMessages.length, 2);
    assert.equal(setup.mineButton().disabled, true);

    const child = miningPopup();
    await child.context.mineEntryAtIndex(0, 'word', child.containers[0]);
    assert.equal(child.mineEntryMessages.length, 1);
});

for (const setting of ['allowDupes', 'preventAccidentalDuplicates']) {
    test(`mining guard does not apply when ${setting} is off`, async () => {
        const setup = miningPopup();
        const { context, containers, mineButton, mineEntryMessages } = setup;
        context.window[setting] = false;
        await context.mineEntryAtIndex(0, 'word', containers[0]);
        assert.equal(mineButton().disabled, false);
        await context.mineEntryAtIndex(0, 'word', containers[0]);
        assert.equal(mineEntryMessages.length, 2);
    });
}

test('popup language detection works with split selection policy assets', () => {
    const { context } = popupContext({
        loadJapaneseLanguageAsset: true,
        loadSelectionAssets: true,
    });

    assert.doesNotThrow(() => context.getLanguageFromText('plain English glossary', 'en'));
    assert.equal(context.getLanguageFromText('plain English glossary', 'en'), 'en');
    assert.equal(context.getLanguageFromText('猫 glossary', 'en'), 'ja');
});

test('popup language detection does not depend on the selection object', () => {
    const { context } = popupContext({ loadJapaneseLanguageAsset: true });
    delete context.window.hoshiSelection;

    assert.equal(context.getLanguageFromText('猫 glossary', 'en'), 'ja');
});

test('popup renders each deinflection trace candidate as its own tag row', () => {
    const { context } = popupContext();

    const tags = context.createTags({
        expression: '食べる',
        reading: 'たべる',
        deinflectionTraceRows: [
            [
                { name: 'polite', description: 'Polite form' },
                { name: 'past', description: 'Past tense' },
            ],
            [
                { name: 'redirect', description: 'Dictionary redirect' },
            ],
        ],
        frequencies: [],
        pitches: [],
    });

    assert.ok(tags);
    const rows = tags.children.filter((node) => String(node.className).split(' ').includes('tag-row'));
    assert.equal(rows.length, 2);
    assert.deepEqual(rows[0].children.map((node) => node.textContent), ['polite', 'past']);
    assert.deepEqual(rows[1].children.map((node) => node.textContent), ['redirect']);
});

test('popup transcription entries do not render as Japanese pitch accents', () => {
    const { context } = popupContext();

    const tags = context.createTags({
        expression: 'read',
        reading: 'read',
        deinflectionTraceRows: [],
        frequencies: [],
        pitches: [
            {
                dictionary: 'English',
                pitches: [],
                transcriptions: ['/riːd/', '/rɛd/'],
            },
        ],
    });
    const nodes = descendants(tags);

    assert.ok(tags);
    assert.equal(nodes.some((node) => String(node.className).split(' ').includes('transcription-list')), true);
    assert.equal(nodes.some((node) => String(node.className).split(' ').includes('pitch-group')), false);
    assert.equal(nodes.some((node) => node.textContent === '/riːd/'), true);
});

test('popup preserves IPA dictionary transcription delimiters', () => {
    const { context } = popupContext();

    const tags = context.createTags({
        expression: 'read',
        reading: 'read',
        deinflectionTraceRows: [],
        frequencies: [],
        pitches: [
            {
                dictionary: 'seth-oald-ipa',
                pitches: [],
                transcriptions: ['/riːd/'],
            },
        ],
    });
    const nodes = descendants(tags);

    assert.equal(nodes.some((node) => node.textContent === '/riːd/'), true);
    assert.equal(nodes.some((node) => node.textContent === '//riːd//'), false);
});

function popupTermNavigator(entryCount = 3) {
    const { context, document } = popupContext();
    const entries = [];
    const scrollTargets = [];
    let scrollTop = 0;
    const navigator = context.window.createPopupTermNavigator({
        entryCount: () => entryCount,
        entries: () => entries,
        scrollTop: () => scrollTop,
        scrollTo: (entry) => {
            scrollTop = entry.top;
            scrollTargets.push(entry.top);
        },
    });
    return {
        entries,
        context,
        document,
        navigator,
        scrollTargets,
        setScrollTop(value) { scrollTop = value; },
    };
}

test('popup term navigation moves between rendered entry headers without wrapping', () => {
    const setup = popupTermNavigator();
    setup.entries.push(
        { index: 0, top: 0 },
        { index: 1, top: 120 },
        { index: 2, top: 300 },
    );

    setup.navigator.navigate('next');
    setup.navigator.navigate('next');
    setup.navigator.navigate('next');
    setup.navigator.navigate('previous');

    assert.deepEqual(setup.scrollTargets, [120, 300, 120]);
});

test('popup previous term first returns to the current entry header after manual scrolling', () => {
    const setup = popupTermNavigator();
    setup.entries.push(
        { index: 0, top: 0 },
        { index: 1, top: 120 },
        { index: 2, top: 300 },
    );
    setup.setScrollTop(180);

    setup.navigator.navigate('previous');
    setup.navigator.navigate('previous');

    assert.deepEqual(setup.scrollTargets, [120, 0]);
});

test('popup term navigation queues repeated moves until the target entry renders', () => {
    const setup = popupTermNavigator();
    setup.entries.push({ index: 0, top: 0 });

    setup.navigator.navigate('next');
    setup.navigator.navigate('next');
    setup.entries.push({ index: 1, top: 120 });
    setup.navigator.entryRendered();
    setup.entries.push({ index: 2, top: 300 });
    setup.navigator.entryRendered();

    assert.deepEqual(setup.scrollTargets, [300]);
});

test('a delayed programmatic scroll does not cancel a newer pending term move', () => {
    const setup = popupTermNavigator();
    setup.entries.push(
        { index: 0, top: 0 },
        { index: 1, top: 120 },
    );
    setup.context.window.installPopupTermNavigationInput(setup.navigator, setup.document);

    setup.navigator.navigate('next');
    setup.navigator.navigate('next');
    setup.document.dispatch('scroll', {});
    setup.entries.push({ index: 2, top: 300 });
    setup.navigator.entryRendered();

    assert.deepEqual(setup.scrollTargets, [120, 300]);
});

test('manual scrolling and reset cancel pending popup term navigation', () => {
    const setup = popupTermNavigator();
    setup.entries.push({ index: 0, top: 0 });
    setup.context.window.installPopupTermNavigationInput(setup.navigator, setup.document);

    setup.navigator.navigate('next');
    setup.document.dispatch('pointerdown', {});
    setup.entries.push({ index: 1, top: 120 });
    setup.navigator.entryRendered();
    setup.setScrollTop(120);
    setup.navigator.navigate('next');
    setup.navigator.reset();
    setup.entries.push({ index: 2, top: 300 });
    setup.navigator.entryRendered();

    assert.deepEqual(setup.scrollTargets, []);
});

test('popup builds Yomitan-compatible phonetic transcriptions Anki HTML', () => {
    const { context } = popupContext();

    const html = context.constructPhoneticTranscriptionsHtml([
        {
            dictionary: 'seth-oald-ipa',
            pitches: [],
            transcriptions: ['/riːd/', '/rɛd/'],
        },
    ]);

    assert.equal(
        html,
        '<ul><li class="pronunciation" data-pronunciation-type="phonetic-transcription">/riːd/</li><li class="pronunciation" data-pronunciation-type="phonetic-transcription">/rɛd/</li></ul>',
    );
});

test('mining, duplicate checks and show notes share escaped ruby and preserve plain furigana', async () => {
    const { context, mineEntryMessages, showNotesMessages } = popupContext();
    for (const [expression, reading, ruby, plain] of [
        ['食べ物', 'たべもの', '<ruby>食<rt>た</rt></ruby>べ<ruby>物<rt>もの</rt></ruby>', '食[た]べ 物[もの]'],
        ['食べる', 'たべる', '<ruby>食<rt>た</rt></ruby>べる', '食[た]べる '],
        ['<猫&>', '', '&lt;猫&amp;&gt;', '<猫&> '],
        ['<猫&>', '<ね&こ>', '<ruby>&lt;猫&amp;&gt;<rt>&lt;ね&amp;こ&gt;</rt></ruby>', '<猫&>[<ね&こ>]'],
    ]) {
        const entry = { expression, reading, glossaries: [] };
        context.window.lookupEntries = [entry];
        await context.mineEntry(expression, reading, [], [], [], expression, 0, '', 'word');
        const payload = mineEntryMessages.at(-1).payload;
        assert.equal(payload.furigana, ruby);
        assert.equal(payload.furiganaPlain, plain);
        await context.showNotesAtIndex(0, 'word');
        for (const values of [context.duplicateValuesForEntry(entry, 0), showNotesMessages.at(-1).values]) {
            assert.equal(values['{furigana}'], ruby);
            assert.equal(values['{furigana-plain}'], plain);
        }
    }
});

test('only the chosen format can request default audio for an unselected dictionary', async () => {
    const requested = [];
    const { context, mineEntryMessages } = popupContext({
        fetchImpl: async url => {
            requested.push(url);
            return { json: async () => ({ type: 'audioSourceList', audioSources: [{ url: 'cat.mp3' }] }) };
        },
    });
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];
    context.window.audioSources = [{ name: 'Local', url: 'local://audio' }];
    context.window.ankiFormats = [{ id: 'text' }, { id: 'glossary', glossaryFallbackNeedsAudio: true }];
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'text');
    assert.equal(requested.length, 0);
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, 'selected text', 'glossary');
    assert.equal(requested.length, 1);
    assert.equal(mineEntryMessages.at(-1).payload.audio, 'cat.mp3');
});

test('a real selection skips fallback term details and audio resolution', async () => {
    const requested = [];
    const { context, mineEntryMessages } = popupContext({
        fetchImpl: async (url) => {
            requested.push(url);
            return { json: async () => ({ type: 'audioSourceList', audioSources: [{ url: 'cat.mp3' }] }) };
        },
    });
    const entry = {
        expression: '猫', reading: 'ねこ', glossaries: [], frequencies: [], rules: [],
        pitches: [{ dictionary: 'IPA', pitches: [], transcriptions: ['/neko/'] }],
    };
    context.window.lookupEntries = [entry];
    context.window.selectionPreview = 'TermDetails';
    const preview = JSON.parse(context.duplicateValuesForEntry(entry, 0).selectionDetails);
    assert.match(preview.phoneticTranscriptions, /neko/);
    context.window.hoshiSelection = { selection: { text: 'chosen' } };
    assert.equal(context.duplicateValuesForEntry(entry, 0).selectionDetails, undefined);

    context.window.selectionPreview = 'None';
    context.window.audioSources = [{ name: 'Local', url: 'local://audio' }];
    context.window.ankiFormats = [
        { id: 'word', selectionFallbackNeedsAudio: true },
        { id: 'glossary', glossaryFallbackNeedsAudio: true },
        { id: 'always', needsAudio: true },
    ];
    vm.runInContext("selectedDictionaries[0] = { name: 'Included' };", context);
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'glossary');
    assert.equal(requested.length, 0);
    vm.runInContext("delete selectedDictionaries[0];", context);
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, 'chosen', 'word');
    assert.equal(requested.length, 0);
    assert.equal(mineEntryMessages.at(-1).payload.popupSelectionText, 'chosen');
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'word');
    assert.equal(requested.length, 1);
    assert.equal(mineEntryMessages.at(-1).payload.audio, 'cat.mp3');
});

test('mineEntry posts phonetic transcriptions for Anki handlebar rendering', async () => {
    const { context, mineEntryMessages } = popupContext();
    context.window.lookupEntries = [{ glossaries: [] }];

    await context.mineEntry(
        'read',
        'read',
        [],
        [{ dictionary: 'seth-oald-ipa', pitches: [], transcriptions: ['/riːd/'] }],
        [],
        'read',
        0,
        'read',
        'format-a',
    );

    assert.equal(mineEntryMessages.length, 1);
    assert.equal(mineEntryMessages[0].formatId, 'format-a');
    assert.equal(
        mineEntryMessages[0].payload.phoneticTranscriptions,
        '<ul><li class="pronunciation" data-pronunciation-type="phonetic-transcription">/riːd/</li></ul>',
    );
});

test('show-notes and duplicate payloads use stable format ids and handlebar values', async () => {
    const { context, showNotesMessages } = popupContext();
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', matched: '猫' }];

    const values = context.duplicateValuesForEntry(context.window.lookupEntries[0]);
    const shown = await context.showNotesAtIndex(0, 'format-cat');

    assert.equal(values['{expression}'], '猫');
    assert.equal(values['{reading}'], 'ねこ');
    assert.equal(context.duplicateStateForFormat({ 'format-cat': true }, 'format-cat'), true);
    assert.equal(context.duplicateStateForFormat({}, 'deleted-format'), null);
    assert.equal(shown, true);
    assert.deepEqual(JSON.parse(JSON.stringify(showNotesMessages[0])), {
        formatId: 'format-cat',
        values: JSON.parse(JSON.stringify(values)),
    });
});

test('pitch graph handlebars receive deduplicated SVGs and first graph selection', () => {
    const { context } = popupContext();
    context.window.deduplicatePitchAccents = true;
    const pitches = [
        { dictionary: 'A', pitches: [{ position: 0 }, { position: 2 }] },
        { dictionary: 'B', pitches: [{ position: 2 }, { position: 1 }] },
    ];

    const all = context.constructPitchAccentGraphsHtml(pitches, 'ねこ');
    const first = context.constructPitchAccentGraphsHtml(pitches, 'ねこ', true);

    assert.equal((all.match(/<svg/g) || []).length, 3);
    assert.equal((first.match(/<svg/g) || []).length, 1);
    assert.match(first, /data-downstep="0"/);
    assert.match(all, /stroke-dasharray:5 5/);
});

test('pitch graph output keeps duplicates when disabled and omits list for one graph', () => {
    const { context } = popupContext();
    context.window.deduplicatePitchAccents = false;

    const multiple = context.constructPitchAccentGraphsHtml([
        { pitches: [{ position: 1 }] },
        { pitches: [{ position: 1 }] },
    ], 'ねこ');
    const single = context.constructPitchAccentGraphsHtml([{ pitches: [{ position: 1 }] }], 'ねこ');

    assert.equal((multiple.match(/<svg/g) || []).length, 2);
    assert.match(multiple, /^<ol>/);
    assert.match(single, /^<svg/);
    assert.doesNotMatch(single, /<ol>/);
});

test('complete pitch renders string patterns with 1-based nasal and devoice mora markers', () => {
    const { context } = popupContext();
    const group = context.createPitchGroup({
        dictionary: 'Accent',
        pitches: [{ position: 'LHL', nasal: [1], devoice: [2] }],
    }, 'ねこ');
    const morae = descendants(group).filter((node) => node.className === 'pronunciation-mora');

    assert.equal(morae.length, 2);
    assert.equal(morae[0].dataset.pitch, 'low');
    assert.equal(morae[0].dataset.nasal, 'true');
    assert.equal(morae[1].dataset.pitch, 'high');
    assert.equal(morae[1].dataset.devoice, 'true');
    assert.match(context.constructPitchPositionHtml([{ pitches: [{ position: 'LHL' }] }]), />2</);
});

test('nasal pitch renders the base kana for voiced and semi-voiced morae', () => {
    const { context } = popupContext();
    const cases = [
        { reading: 'かぎ', nasalPosition: 2, expected: 'き' },
        { reading: 'ぱく', nasalPosition: 1, expected: 'は' },
    ];

    for (const { reading, nasalPosition, expected } of cases) {
        const group = context.createPitchGroup({
            dictionary: 'NHK+',
            pitches: [{ position: 'LHL', nasal: [nasalPosition], devoice: [] }],
        }, reading);
        const nasalMora = descendants(group)
            .filter((node) => node.className === 'pronunciation-mora')
            .find((node) => node.dataset.nasal === 'true');
        const characterGroup = descendants(nasalMora)
            .find((node) => node.className === 'pronunciation-character-group');

        assert.equal(characterGroup.children[0].textContent, expected);
    }
});

test('nasal pitch keeps the small kana tail outside the marked character group', () => {
    const { context } = popupContext();
    const group = context.createPitchGroup({
        dictionary: 'NHK+',
        pitches: [{ position: 'HLL', nasal: [1], devoice: [] }],
    }, 'ぎゃく');
    const nasalMora = descendants(group)
        .filter((node) => node.className === 'pronunciation-mora')
        .find((node) => node.dataset.nasal === 'true');
    const characterGroup = descendants(nasalMora)
        .find((node) => node.className === 'pronunciation-character-group');

    assert.equal(characterGroup.children[0].textContent, 'き');
    assert.equal(nasalMora.children[1].textContent, 'ゃ');
});

test('kanji touch redirect renders in place and suppresses its duplicate click', async () => {
    const result = {
        character: '星',
        entries: [{ dictName: 'KANJIDIC', onyomi: 'セイ', kunyomi: 'ほし', meanings: ['star'] }],
    };
    const setup = popupContext({ kanjiResult: result });
    setup.context.window.replacePopupResults(0, [], null, null, false, 'term-result');
    const container = new FakeContainer();
    const target = new FakeElement(['.kanji-char']);
    target.textContent = '星';
    setup.context.installPopupTapHandlers(container);

    container.dispatch('touchstart', touchEvent(target, 20, 30));
    container.dispatch('touchend', touchEvent(target, 20, 30, true));
    const duplicateClick = clickEvent(target, 20, 30);
    container.dispatch('click', duplicateClick);
    await Promise.resolve();

    assert.deepEqual(setup.kanjiRedirectMessages, ['星']);
    assert.deepEqual(setup.kanjiRedirectCommittedMessages, ['term-result']);
    assert.equal(duplicateClick.defaultPrevented, true);
    assert.equal(setup.selectTextCalls.length, 0);
    assert.equal(setup.entriesContainer.children[0].className, 'entry kanji-entry');

    setup.context.window.navigateBack();
    assert.equal(setup.entriesContainer.children.length, 0);
    setup.context.window.navigateForward();
    assert.equal(setup.entriesContainer.children[0].className, 'entry kanji-entry');
});

test('entering a kanji page positions it before the first navigation and preserves that move', () => {
    const { context, document } = popupContext();
    const frames = [];
    context.requestAnimationFrame = callback => frames.push(callback);
    const root = document.scrollingElement;
    root.scrollTop = 180;
    context.redirectKanji({ character: '星', entries: [{ dictName: 'First', meanings: ['star'] }] });
    assert.equal(root.scrollTop, 0);
    root.scrollTop = 130;
    frames.splice(0).forEach(callback => callback());
    assert.equal(root.scrollTop, 130);

    context.window.navigateBack();
    frames.splice(0).forEach(callback => callback());
    assert.equal(root.scrollTop, 180);
    context.window.navigateForward();
    assert.equal(root.scrollTop, 130);
    root.scrollTop = 0;
    frames.splice(0).forEach(callback => callback());
    assert.equal(root.scrollTop, 0);
});

test('kanji history resumes entries that were still loading when redirect started', async () => {
    let resolveSecondEntry;
    const secondEntry = new Promise((resolve) => { resolveSecondEntry = resolve; });
    const entries = [
        { expression: '星空', reading: 'ほしぞら', glossaries: [] },
        { expression: '星', reading: 'ほし', glossaries: [] },
    ];
    const setup = popupContext({
        kanjiResult: {
            character: '星',
            entries: [{ dictName: 'KANJIDIC', onyomi: 'セイ', kunyomi: 'ほし', meanings: ['star'] }],
        },
        getEntry(index) {
            return index === 0 ? entries[0] : secondEntry;
        },
    });
    setup.context.window.entryCount = entries.length;
    setup.context.window.renderPopup();
    await flushAsyncWork();
    assert.equal(setup.entriesContainer.children.filter((node) => node.dataset?.entryIndex !== undefined).length, 1);

    const target = new FakeElement(['.kanji-char']);
    target.textContent = '星';
    setup.context.handlePopupTap(target, 10, 10);
    await flushAsyncWork();
    setup.context.window.navigateBack();
    resolveSecondEntry(entries[1]);
    await flushAsyncWork(16);

    assert.equal(setup.entriesContainer.children.filter((node) => node.dataset?.entryIndex !== undefined).length, 2);
});

test('a hosted popup keeps its first glossary in place while deferring the remaining glossary', async () => {
    const { context, entriesContainer } = popupContext();
    const entry = {
        expression: '猫',
        reading: '',
        glossaries: [
            { dictionary: 'First', content: 'cat' },
            { dictionary: 'Second', content: 'feline' },
        ],
    };
    const glossaries = () => entriesContainer.children[0].children.filter(node => node.className === 'glossary-group');

    context.window.replacePopupResults(1, [entry], null, null, true);
    await flushAsyncWork();

    const [first] = glossaries();
    assert.equal(glossaries().length, 1);
    first.open = false;

    context.window.hoshiPopupRevealed();
    await flushAsyncWork();

    assert.equal(glossaries().length, 2);
    assert.equal(glossaries()[0], first);
    assert.equal(first.open, false);
});

test('going back from a kanji redirect resumes a partially rendered entry', async () => {
    const { context, entriesContainer } = popupContext();
    context.window.replacePopupResults(1, [{
        expression: '猫',
        reading: '',
        glossaries: [
            { dictionary: 'First', content: 'cat' },
            { dictionary: 'Second', content: 'feline' },
        ],
    }], null, null, true);
    await flushAsyncWork();

    const entry = entriesContainer.children[0];
    const glossaries = () => entry.children.filter(node => node.className === 'glossary-group');
    const [first] = glossaries();
    assert.equal(glossaries().length, 1);
    context.redirectKanji({ character: '猫', entries: [] });
    context.window.navigateBack();
    await flushAsyncWork();

    assert.equal(entriesContainer.children[0], entry);
    assert.equal(glossaries().length, 2);
    assert.equal(glossaries()[0], first);
});

test('term redirect history never resumes old DOM from the replacement host result set', async () => {
    let resolveOldSecondEntry;
    const oldSecondEntry = new Promise((resolve) => { resolveOldSecondEntry = resolve; });
    const oldEntries = [
        { expression: '古い一', reading: '', glossaries: [] },
        { expression: '古い二', reading: '', glossaries: [] },
    ];
    const newEntries = [
        { expression: '新しい一', reading: '', glossaries: [] },
        { expression: '新しい二', reading: '', glossaries: [] },
    ];
    let hostEntries = oldEntries;
    const setup = popupContext({
        getEntry(index) {
            if (hostEntries === oldEntries && index === 1) return oldSecondEntry;
            return hostEntries[index];
        },
    });
    setup.context.window.entryCount = oldEntries.length;
    setup.context.window.renderPopup();
    await flushAsyncWork();
    assert.equal(setup.entriesContainer.children.filter((node) => node.dataset?.entryIndex !== undefined).length, 1);

    hostEntries = newEntries;
    setup.context.redirect(newEntries.length);
    await flushAsyncWork(16);
    setup.context.window.navigateBack();
    await flushAsyncWork(16);

    assert.equal(setup.entriesContainer.children.filter((node) => node.dataset?.entryIndex !== undefined).length, 1);
    resolveOldSecondEntry(oldEntries[1]);
    await flushAsyncWork();
    assert.equal(setup.entriesContainer.children.filter((node) => node.dataset?.entryIndex !== undefined).length, 1);
});

test('a delayed source redirect keeps the previous entries together and seeds the new first entry', async () => {
    const entry = (expression, glossaries = []) => ({ expression, reading: '', matched: expression, glossaries });
    const previous = [entry('古い一', [{ dictionary: 'Fixture', content: 'first' }]), entry('古い二')];
    const next = [entry('新しい一'), entry('新しい二')];
    let activeResultKey = 'initial';
    let finishLookup;
    const entryRequests = [];
    const setup = popupContext({
        lookupRedirect: (query, resultKey) => {
            assert.equal(query, '新しい一');
            assert.equal(resultKey, 'initial');
            return new Promise(resolve => { finishLookup = resolve; });
        },
        commitLookupRedirect: resultKey => {
            assert.equal(resultKey, 'redirect-1');
            activeResultKey = resultKey;
        },
        getEntry: (index, resultKey) => {
            entryRequests.push([resultKey, index]);
            if (resultKey !== activeResultKey) return null;
            return (resultKey === 'initial' ? previous : next)[index];
        },
    });
    const { context, searchTextContainer: source } = setup;
    context.window.replacePopupResults(2, [previous[0]], '新しい一', null, true, 'initial');
    await flushAsyncWork();
    const redirect = source.onclick({ target: source.children[0], stopPropagation() {} });
    context.window.hoshiPopupRevealed();
    await flushAsyncWork(16);
    assert.deepEqual(entryRequests, [['initial', 1]]);

    finishLookup({ resultKey: 'redirect-1', count: 2, firstEntry: next[0] });
    await redirect;
    await flushAsyncWork(16);
    assert.deepEqual(Array.from(context.window.lookupEntries, entry => entry.expression), ['新しい一', '新しい二']);
    assert.deepEqual(entryRequests, [['initial', 1], ['redirect-1', 1]]);

    context.window.navigateBack();
    await flushAsyncWork(16);
    assert.deepEqual(Array.from(context.window.lookupEntries, entry => entry.expression), ['古い一', '古い二']);
    context.window.navigateForward();
    assert.deepEqual(Array.from(context.window.lookupEntries, entry => entry.expression), ['新しい一', '新しい二']);
    assert.deepEqual(entryRequests, [['initial', 1], ['redirect-1', 1]]);
});

test('only the latest Kanji response may replace popup state or commit native history', async () => {
    const resolvers = new Map();
    const setup = popupContext({
        kanjiResult(kanji) {
            return new Promise((resolve) => resolvers.set(kanji, resolve));
        },
    });
    const star = new FakeElement(['.kanji-char']);
    star.textContent = '星';
    const sun = new FakeElement(['.kanji-char']);
    sun.textContent = '日';

    setup.context.handlePopupTap(star, 10, 10);
    setup.context.handlePopupTap(sun, 10, 10);
    resolvers.get('日')({
        character: '日',
        entries: [{ dictName: 'KANJIDIC', onyomi: 'ニチ', kunyomi: 'ひ', meanings: ['sun'] }],
    });
    await flushAsyncWork();
    resolvers.get('星')({
        character: '星',
        entries: [{ dictName: 'KANJIDIC', onyomi: 'セイ', kunyomi: 'ほし', meanings: ['star'] }],
    });
    await flushAsyncWork();

    const renderedCharacter = descendants(setup.entriesContainer.children[0])
        .find((node) => node.className === 'kanji')?.textContent;
    assert.equal(renderedCharacter, '日');
    assert.equal(setup.kanjiRedirectCommittedMessages.length, 1);

    const late = new FakeElement(['.kanji-char']);
    late.textContent = '月';
    setup.context.handlePopupTap(late, 10, 10);
    setup.context.window.replacePopupResults(0, []);
    resolvers.get('月')({
        character: '月',
        entries: [{ dictName: 'KANJIDIC', onyomi: 'ゲツ', kunyomi: 'つき', meanings: ['moon'] }],
    });
    await flushAsyncWork();

    assert.equal(setup.entriesContainer.children.length, 0);
    assert.equal(setup.kanjiRedirectCommittedMessages.length, 1);
});

for (const path of ['images/glyph.svg', 'images/illustration.png']) {
    test(`AnkiDroid exports dictionary media without an embed setting: ${path}`, () => {
        const { context } = popupContext();
        vm.runInNewContext('currentDictionaryMedia = new Map()', context);
        const node = context.createDefinitionImage({path, width: 24, height: 16, data: {alt: 'Illustration'}}, 'Dictionary', true);
        const image = node.children[0].children.at(-1);
        assert.equal(image.tagName, 'IMG');
        assert.equal(image.src, `hoshi_dict_0.${path.split('.').pop()}`);
        assert.equal(image.alt, 'Illustration');
        const media = vm.runInNewContext('Array.from(currentDictionaryMedia.values())', context);
        assert.equal(media.length, 1);
        assert.equal(media[0].dictionary, 'Dictionary');
        assert.equal(media[0].path, path);
        assert.equal(media[0].filename, image.src);
    });
}

test('Yomitan sources skip an empty primary and share the chosen fallback with mining', async () => {
    const requestedTargets = [];
    const { context, playWordAudioMessages, mineEntryMessages } = popupContext({
        fetchImpl: async (requestUrl) => {
            const target = new URL(decodeURIComponent(requestUrl.split('url=')[1]));
            requestedTargets.push(target.hostname);
            const audioSources = target.hostname === 'jpod101' ? [] : [
                { name: '', url: `https://example.com/${target.hostname}.mp3` },
            ];
            return { json: async () => ({ type: 'audioSourceList', audioSources }) };
        },
    });
    context.window.audioSources = [
        { name: 'JapanesePod101', url: 'hoshi-builtin-audio-source://jpod101/?term={term}&reading={reading}' },
        { name: 'LanguagePod101', url: 'hoshi-builtin-audio-source://language-pod-101/?term={term}&reading={reading}' },
        { name: 'Jisho', url: 'hoshi-builtin-audio-source://jisho/?term={term}&reading={reading}' },
    ];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];
    await context.playEntryAudio(0);
    assert.equal(playWordAudioMessages.at(-1).url, 'https://example.com/language-pod-101.mp3');
    assert.deepEqual(requestedTargets, ['jpod101', 'language-pod-101']);
    assert.deepEqual([...(await context.getAudioMenu(0)).names], ['LanguagePod101', 'Jisho']);
    await context.playEntryAudio(0, 1);
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
    assert.equal(mineEntryMessages.at(-1).payload.audio, 'https://example.com/jisho.mp3');
    assert.deepEqual(requestedTargets, ['jpod101', 'language-pod-101', 'jisho']);
});

for (const primary of ['local://audio', 'hoshi-builtin-audio-source://jpod101/']) {
    for (const action of ['play', 'mine']) {
        test(`default ${action} stops after ${primary} without requesting later slow sources`, async () => {
            const requested = [];
            const { context, playWordAudioMessages, mineEntryMessages } = popupContext({
                fetchImpl: async (url) => {
                    const target = decodeURIComponent(url.split('url=')[1]);
                    requested.push(target);
                    if (target !== primary) return new Promise(() => {});
                    return { json: async () => ({ type: 'audioSourceList', audioSources: [{ url: 'first.mp3' }] }) };
                },
            });
            context.window.audioSources = [
                { name: 'Primary', url: primary },
                { name: 'LanguagePod101', url: 'hoshi-builtin-audio-source://language-pod-101/' },
                { name: 'Jisho', url: 'hoshi-builtin-audio-source://jisho/' },
            ];
            context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];
            context.window.ankiFormats = [{ id: 'format-a', needsAudio: true }];
            const pending = action === 'play' ? context.playEntryAudio(0)
                : context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
            await flushAsyncWork();
            assert.equal(action === 'play' ? playWordAudioMessages.at(-1)?.url : mineEntryMessages.at(-1)?.payload.audio, 'first.mp3');
            assert.deepEqual(requested, [primary]);
            await pending;
        });
    }
}

test('default playback reuses local candidates while the full menu waits for a remote source', async () => {
    const requested = [];
    let finishRemote;
    const { context, playWordAudioMessages } = popupContext({
        fetchImpl: async (url) => {
            const target = decodeURIComponent(url.split('url=')[1]);
            requested.push(target);
            const response = (audioUrl) => ({ json: async () => ({ type: 'audioSourceList', audioSources: [{ url: audioUrl }] }) });
            if (target.startsWith('local://')) return response('local.opus');
            return new Promise(resolve => { finishRemote = () => resolve(response('remote.mp3')); });
        },
    });
    context.window.audioSources = [{ name: 'Local', url: 'local://audio' }, { name: 'Remote', url: 'https://remote.example/audio' }];
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
    const menu = context.getAudioMenu(0);
    await flushAsyncWork();
    const playback = context.playEntryAudio(0);
    await flushAsyncWork();
    assert.equal(playWordAudioMessages.at(-1)?.url, 'local.opus');
    finishRemote();
    await playback;
    assert.deepEqual([...(await menu).names], ['Local', 'Remote']);
    assert.deepEqual(requested, ['local://audio', 'https://remote.example/audio']);
});

test('audio menu appears immediately and lets a faster later source play before earlier sources finish', async () => {
    const responses = new Map();
    const { context, body, playWordAudioMessages, mineEntryMessages } = popupContext({
        fetchImpl: (url) => new Promise(resolve => {
            const target = decodeURIComponent(url.split('url=')[1]);
            responses.set(target, audioSources => resolve({ json: async () => ({ type: 'audioSourceList', audioSources }) }));
        }),
    });
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];
    context.window.audioSources = [{ name: 'Slow', url: 'slow://' }, { name: 'Fast', url: 'fast://' }];
    context.window.audioLoadingText = '加载中…';
    const pending = context.showAudioCandidateMenu(0, new FakeElement());
    const menu = body.children.find(child => child.className === 'audio-candidate-menu');
    assert.ok(menu, 'menu must exist before any request finishes');
    assert.match(menu.children[0].children[0].textContent, /加载中/);
    assert.equal(responses.size, 2, 'menu sources load concurrently');
    responses.get('fast://')([{ url: 'fast.mp3' }]);
    await flushAsyncWork();
    const fastButton = menu.children[1].children[0];
    assert.equal(fastButton.textContent, 'Fast');
    assert.equal(fastButton.disabled, false);
    fastButton.dispatch('click', { preventDefault() {}, stopPropagation() {} });
    await flushAsyncWork();
    assert.equal(playWordAudioMessages.at(-1)?.url, 'fast.mp3');
    await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
    assert.equal(mineEntryMessages.at(-1)?.payload.audio, 'fast.mp3');
    responses.get('slow://')([{ url: 'slow.mp3' }]);
    await pending;
    assert.equal(body.children.some(child => child.className === 'audio-candidate-menu'), false, 'late results must not reopen a dismissed menu');
});

test('incremental audio menu preserves source order and existing buttons as other results arrive', async () => {
    const responses = new Map();
    const { context, body } = popupContext({
        fetchImpl: (url) => new Promise(resolve => responses.set(decodeURIComponent(url.split('url=')[1]),
            audioSources => resolve({ json: async () => ({ type: 'audioSourceList', audioSources }) }))),
    });
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
    context.window.audioSources = [{ name: 'First', url: 'first://' }, { name: 'Second', url: 'second://' }];
    const pending = context.showAudioCandidateMenu(0, new FakeElement());
    assert.equal(responses.size, 2);
    responses.get('second://')([{ url: 'second.mp3' }]);
    await flushAsyncWork();
    const menu = body.children.find(child => child.className === 'audio-candidate-menu');
    const second = menu.children[1].children[0];
    responses.get('first://')([{ url: 'first.mp3' }]);
    await pending;
    assert.deepEqual(menu.children.map(group => group.children[0].textContent), ['First', 'Second']);
    assert.equal(menu.children[1].children[0], second, 'do not replace a button the user may be pressing');
});

test('closing or resetting a loading audio menu prevents late results from changing a new menu', async () => {
    let finishOld;
    let count = 0;
    const { context, body } = popupContext({
        fetchImpl: async () => {
            count++;
            if (count === 1) return new Promise(resolve => { finishOld = () => resolve({ json: async () => ({ type: 'audioSourceList', audioSources: [{ url: 'old.mp3' }] }) }); });
            return { json: async () => ({ type: 'audioSourceList', audioSources: [] }) };
        },
    });
    context.window.audioSources = [{ name: 'Remote', url: 'remote://' }];
    context.window.lookupEntries = [{ expression: '旧', reading: 'きゅう' }];
    const old = context.showAudioCandidateMenu(0, new FakeElement());
    context.window.resetPopupResults();
    context.window.lookupEntries = [{ expression: '新', reading: 'しん' }];
    await context.showAudioCandidateMenu(0, new FakeElement());
    const current = body.children.find(child => child.className === 'audio-candidate-menu');
    finishOld();
    await old;
    assert.deepEqual(body.children.filter(child => child.className === 'audio-candidate-menu'), [current]);
    assert.equal(current.children[0].textContent, 'No audio found');
    assert.equal(current.children[0].disabled, true);
});

for (const action of ['play', 'mine']) {
    test(`pending default ${action} preserves a newer explicit menu selection`, async () => {
        let finishSlow;
        const { context, body, playWordAudioMessages, mineEntryMessages } = popupContext({
            fetchImpl: async (url) => {
                const response = audioUrl => ({ json: async () => ({ type: 'audioSourceList', audioSources: [{ url: audioUrl }] }) });
                if (decodeURIComponent(url.split('url=')[1]) === 'slow://') return new Promise(resolve => { finishSlow = () => resolve(response('slow.mp3')); });
                return response('fast.mp3');
            },
        });
        context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];
        context.window.audioSources = [{ name: 'Slow', url: 'slow://' }, { name: 'Fast', url: 'fast://' }];
        context.window.ankiFormats = [{ id: 'format-a', needsAudio: true }];
        const pending = action === 'play' ? context.playEntryAudio(0)
            : context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
        const menuTask = context.showAudioCandidateMenu(0, new FakeElement());
        await flushAsyncWork();
        const menu = body.children.find(child => child.className === 'audio-candidate-menu');
        menu.children[1].children[0].dispatch('click', { preventDefault() {}, stopPropagation() {} });
        finishSlow();
        await Promise.all([pending, menuTask]);
        assert.deepEqual(playWordAudioMessages.map(message => message.url), ['fast.mp3']);
        if (action === 'play') await context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
        assert.equal(mineEntryMessages.at(-1).payload.audio, 'fast.mp3');
    });
}

test('default mining completion does not cancel concurrent requested playback', async () => {
    let finish;
    const { context, playWordAudioMessages, mineEntryMessages } = popupContext({
        fetchImpl: () => new Promise(resolve => { finish = () => resolve({ json: async () => ({ type: 'audioSourceList', audioSources: [{ url: 'audio.mp3' }] }) }); }),
    });
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ', glossaries: [] }];
    context.window.audioSources = [{ name: 'Remote', url: 'remote://' }];
    context.window.ankiFormats = [{ id: 'format-a', needsAudio: true }];
    const mining = context.mineEntry('猫', 'ねこ', [], [], [], '猫', 0, '', 'format-a');
    const playback = context.playEntryAudio(0);
    finish();
    await Promise.all([mining, playback]);
    assert.equal(mineEntryMessages.at(-1).payload.audio, 'audio.mp3');
    assert.deepEqual(playWordAudioMessages.map(message => message.url), ['audio.mp3']);
});

for (const zoom of [0.8, 1, 2]) {
    for (const side of ['below', 'above']) {
        test(`long audio menu stays ${side} its anchor in a short viewport at zoom ${zoom}`, async () => {
            const { context, body, document } = popupContext({ htmlZoom: String(zoom), htmlProbeWidth: 100 * zoom });
            context.window.innerWidth = 320 * zoom;
            context.window.innerHeight = 200 * zoom;
            const createElement = document.createElement.bind(document);
            document.createElement = tag => {
                const element = createElement(tag);
                Object.defineProperty(element, 'offsetHeight', { get: () => Math.min(600, parseFloat(element.style.maxHeight) || 600) });
                element.offsetWidth = 220;
                return element;
            };
            const top = side === 'below' ? 20 : 150;
            const bottom = top + 30;
            const anchor = new FakeElement();
            anchor.getBoundingClientRect = () => ({ top: top * zoom, bottom: bottom * zoom, right: 300 * zoom });
            context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
            context.window.audioSources = [{ name: 'Slow', url: 'slow://' }];
            await context.showAudioCandidateMenu(0, anchor);
            const menu = body.children.find(child => child.className === 'audio-candidate-menu');
            const menuTop = parseFloat(menu.style.top);
            const menuBottom = menuTop + menu.offsetHeight;
            assert.ok(menuTop >= 8 && menuBottom <= 192, 'menu fits the popup viewport');
            assert.ok(side === 'below' ? menuTop >= bottom + 4 : menuBottom <= top - 4, 'menu must not cover the trigger');
            assert.equal(parseFloat(menu.style.maxHeight), 138);
        });
    }
}

test('audio menu fits a narrow zoomed viewport even when its preferred minimum width is too large', async () => {
    const zoom = 2;
    const { context, body, document } = popupContext({ htmlZoom: String(zoom), htmlProbeWidth: 100 * zoom });
    context.window.innerWidth = 320;
    context.window.innerHeight = 240;
    const createElement = document.createElement.bind(document);
    document.createElement = tag => {
        const element = createElement(tag);
        Object.defineProperty(element, 'offsetWidth', {
            get: () => Math.max(parseFloat(element.style.minWidth) || 180,
                Math.min(280, parseFloat(element.style.maxWidth) || 280)),
        });
        Object.defineProperty(element, 'offsetHeight', {
            get: () => Math.min(600, parseFloat(element.style.maxHeight) || 600),
        });
        return element;
    };
    const anchor = new FakeElement();
    anchor.getBoundingClientRect = () => ({ left: 260, right: 304, top: 20, bottom: 64 });
    context.window.lookupEntries = [{ expression: '猫', reading: 'ねこ' }];
    context.window.audioSources = [{ name: 'Remote', url: 'remote://' }];
    await context.showAudioCandidateMenu(0, anchor);

    const menu = body.children.find(child => child.className === 'audio-candidate-menu');
    const left = parseFloat(menu.style.left) * zoom;
    const right = left + menu.offsetWidth * zoom;
    const top = parseFloat(menu.style.top) * zoom;
    const bottom = top + menu.offsetHeight * zoom;
    assert.ok(left >= 8 * zoom && right <= 320 - 8 * zoom, 'menu fits horizontally with scaled margins');
    assert.ok(top >= 64 + 4 * zoom && bottom <= 240 - 8 * zoom, 'menu fits below the trigger');
});

for (const language of ['zh', 'ko']) {
    test(`${language} profile preserves glossary language detection across multiple lines`, () => {
        const { context, document } = popupContext({ loadJapaneseLanguageAsset: true });
        document.documentElement.lang = language;
        const glossary = new FakeElement();
        context.renderStructuredContent(glossary, 'English definition');
        assert.equal(glossary.getAttribute('lang'), null);
        const example = new FakeElement();
        context.renderStructuredContent(example, 'English definition\n日本語です');
        assert.equal(example.getAttribute('lang'), 'ja');
        const explicitLanguage = new FakeElement();
        context.renderStructuredContent(explicitLanguage, {
            tag: 'span', lang: language, content: 'English definition\n日本語です',
        });
        assert.equal(explicitLanguage.children[0].getAttribute('lang'), language);
    });
}

test('English sense selection clears stale text, exports only the original subtree and follows history', async () => {
    const { context, entriesContainer } = popupContext();
    const { window, document } = context;
    let cleared = 0;
    window.hoshiSelection = { selection: { text: 'stale' }, clearSelection() { this.selection = null; cleared++; } };
    window.getSelection = () => ({ toString: () => '', removeAllRanges() { cleared++; } });
    window.usesSelectedSense = true;
    window.dictionaryStyles = { Demo: '.entry { color: red; }' };
    window.compactGlossariesAnki = true;
    const item = {
        dictionary: 'Demo', glossaryIndex: 0, definitionTags: 'v',
        content: JSON.stringify([{ type: 'structured-content', content: [
            { tag: 'div', content: ['move', { tag: 'img', path: 'a.png', title: 'A' }] },
            { tag: 'div', content: 'manage' },
        ] }]),
        senses: [0, 1].map(i => ({ nodePath: [0, -1, i], sessionSenseId: 'g0:p0.-1.' + i, displayIndex: i + 1 })),
    };
    const entry = { expression: 'run', matched: 'run', frequencies: [], pitches: [], rules: [], glossaries: [item] };
    window.lookupEntries = [entry];
    window.entryCount = 1;
    const create = document.createElement;
    document.createElement = tag => {
        const element = create(tag);
        Object.defineProperty(element, 'innerHTML', {
            get() { return this.children.map(c => c.src || c.textContent || c.innerHTML).join(''); },
        });
        return element;
    };
    const group = context.createGlossarySection('Demo', [item], true, 0);
    entriesContainer.appendChild(group);
    const find = node => [node, ...(node.children ?? []).flatMap(find)];
    const buttons = find(group).filter(node => node.className === 'sense-select-btn');
    assert.deepEqual(buttons.map(b => b.textContent), ['1', '2']);
    const click = i => buttons[i].dispatch('click', { preventDefault() {}, stopPropagation() {} });
    click(0);
    assert.equal(cleared, 2);
    const selected = context.ankiGlossaries(0);
    assert.match(selected.selectedSenseHtml, /data-hoshi-single-sense="true"><ol><li data-dictionary="Demo"><i>\(v, Demo\)<\/i> <span>movehoshi_dict_0.png/);
    assert.match(selected.selectedSenseHtml, /\.entry/);
    assert.doesNotMatch(selected.selectedSenseHtml, /manage|sense-select-btn/);
    assert.equal(JSON.parse(selected.dictionaryMedia).length, 1);
    assert.equal(JSON.parse(context.duplicateValuesForEntry(entry, 0).selectionDetails).selectedSenseHtml, selected.selectedSenseHtml);
    const snapshot = context.snapshot();
    window.resetPopupResults();
    context.restore(snapshot);
    assert.equal(context.ankiGlossaries(0).selectedSenseHtml, selected.selectedSenseHtml);
    assert.equal(buttons[0].getAttribute('aria-pressed'), 'true');
    click(1);
    assert.equal(buttons[0].getAttribute('aria-pressed'), 'false');
    assert.match(context.ankiGlossaries(0).selectedSenseHtml, /manage/);
    click(1);
    assert.equal(context.ankiGlossaries(0).selectedSenseHtml, '');
    assert.equal(buttons[1].getAttribute('aria-pressed'), 'false');
});

test('flat multi-entry sense uses its original index and never falls through to a different dictionary', () => {
    const { context } = popupContext();
    context.document.createElement = () => ({
        children: [], hasAttribute: () => false, setAttribute() {},
        appendChild(child) { this.children.push(child); },
        get innerHTML() { return this.children.map(child => child.textContent).join(''); },
    });
    const item = { dictionary: 'B', glossaryIndex: 1, content: 'definition', senses: [{ sessionSenseId: 'g1:p', nodePath: [] }] };
    context.window.lookupEntries = [{ glossaries: [{ dictionary: 'A' }, item] }];
    const selected = { dictName: 'B', glossaryIndex: 1, senseId: 'g1:p' };
    assert.match(context.constructSelectedSenseHtml(0, selected), /data-dictionary="B"/);
    assert.equal(context.constructSelectedSenseHtml(0, { ...selected, glossaryIndex: 0 }), '');
    assert.equal(context.constructSelectedSenseHtml(0, { ...selected, senseId: 'wrong' }), '');
});

test('sense-only duplicate previews skip unrelated dictionaries without media', () => {
    const { context } = popupContext();
    const item = { dictionary: 'Demo', glossaryIndex: 0, content: 'chosen', senses: [{ sessionSenseId: 'g0:p', nodePath: [] }] };
    const other = { dictionary: 'Other', get content() { throw Error('unrelated glossary rendered'); } };
    const entry = { expression: 'run', glossaries: [item, other] };
    context.window.lookupEntries = [entry];
    context.window.usesSelectedSense = true;
    vm.runInContext("selectedSenses[0] = { dictName: 'Demo', glossaryIndex: 0, senseId: 'g0:p' }", context);
    context.document.createElement = () => ({
        children: [], hasAttribute: () => false, setAttribute() {},
        appendChild(child) { this.children.push(child); },
        get innerHTML() { return this.children.map(child => child.textContent).join(''); },
    });
    const preview = JSON.parse(context.duplicateValuesForEntry(entry, 0).selectionDetails);
    assert.match(preview.selectedSenseHtml, /chosen/);
    assert.equal(preview.glossary, undefined);
});

test('Japanese popup history clears dictionary selection and omits English mining fields', () => {
    const { context } = popupContext();
    context.window.hoshiSelection = { options: { language: 'ja' } };
    context.window.lookupEntries = [{ expression: '本', glossaries: [] }];
    vm.runInContext("selectedDictionaries[0] = { name: '辞典' };", context);
    const snapshot = context.snapshot();
    context.restore(snapshot);
    assert.equal(vm.runInContext('selectedDictionaries[0]', context), undefined);
    assert.equal('selectedSenseHtml' in context.ankiGlossaries(0), false);
});

test('English CSS scoping preserves @supports/@media/@container/:root/:is and prunes only provably unused data-sc-class rules', () => {
    const { context } = popupContext();
    const css = [
        '/* Long comment with { braces } and :root */',
        ':root { --accent: #123; }',
        '@media (prefers-color-scheme: dark) { :root { --accent: #456; } }',
        '@container (max-width: 460px) { [data-sc-class="used"] { display: block; } }',
        '@supports (color: color-mix(in srgb, red 50%, blue 50%)) {',
        '  [data-sc-class="ld"] { --c: color-mix(in srgb, #3b8ee0 68%, var(--text-color, currentColor) 32%); }',
        '}',
        '[data-sc-class="used"] { color: var(--accent); margin: calc(10px + 2px); }',
        '[data-sc-class="unused"] { color: green; }',
        '[data-sc-class="a b"] { font-weight: 700; }',
        '[data-sc-class~="b"] { font-style: italic; }',
        ':not([data-sc-class="unused"]) { opacity: 1; }',
        'div:is(:lang(ja), :lang(zh)) { line-height: 1.5; }',
    ].join('\n');

    const scoped = context.constructDictCss(css, 'OALD "10"');
    assert.doesNotMatch(scoped, /Long comment/);
    assert.match(scoped, /^\.yomitan-glossary \[data-dictionary="OALD \\"10\\""\]\{--accent:#123\}/);
    assert.match(scoped, /@media \(prefers-color-scheme: dark\)\{\.yomitan-glossary \[data-dictionary="OALD \\"10\\""\]\{--accent:#456\}\}/);
    assert.match(scoped, /@container \(max-width: 460px\)\{\.yomitan-glossary \[data-dictionary="OALD \\"10\\""\] \[data-sc-class="used"\]\{display:block\}\}/);
    assert.match(scoped, /@supports \(color: color-mix\(in srgb, red 50%, blue 50%\)\)\{\.yomitan-glossary \[data-dictionary="OALD \\"10\\""\] \[data-sc-class="ld"\]\{--c:color-mix\(in srgb, #3b8ee0 68%, var\(--text-color, currentColor\) 32%\)\}\}/);
    assert.match(scoped, /calc\(10px \+ 2px\)/);
    assert.match(scoped, /div:is\(:lang\(ja\), :lang\(zh\)\)/);

    const parsed = context.parseScopedCssNodes(scoped, null, false);
    const pruned = context.serializeScopedCssNodes(parsed, context.collectScClassesFromHtml('<div data-sc-class="ld"><span data-sc-class="used"></span><span data-sc-class="a b"></span></div>'));
    assert.match(pruned, /\[data-sc-class="used"\]/);
    assert.match(pruned, /\[data-sc-class="a b"\]/);
    assert.match(pruned, /\[data-sc-class~="b"\]/);
    assert.match(pruned, /:not\(\[data-sc-class="unused"\]\)/);
    assert.doesNotMatch(pruned, /\[data-sc-class="unused"\]\{color:green\}/);

    // Nested CSS rules, nested conditional @media with bare declaration, top-level & and compound :root,
    // comment token boundaries, quoted whitespace in @supports, HTML-encoded data-sc-class, and </style escaping.
    const nestedCss = [
        '.entry/**/.definition { color: red; .child { font-weight: bold } color: blue; }',
        '.entry { @media (max-width: 500px) { color: orange } }',
        '& { --scope: 1; &:hover { color: green } }',
        ':root[data-theme="dark"] { --bg: black; }',
        ':root[data-theme="dark"] .leaf { color: white; }',
        '@supports (content: "a   b") { [data-sc-class="A&B"] { content: "</style>"; } }',
        '[data-sc-class=foo\\ bar] { opacity: 0.5; }',
        '[data-sc-class=R\\&D] { color: teal; }',
    ].join('\n');
    const nestedScoped = context.constructDictCss(nestedCss, 'A&B');
    const prefix = '.yomitan-glossary [data-dictionary="A&B"]';
    assert.ok(nestedScoped.includes(`${prefix} .entry.definition{color:red;.child{font-weight:bold}color:blue}`));
    assert.ok(nestedScoped.includes(`${prefix} .entry{@media (max-width: 500px){color:orange}}`));
    assert.ok(nestedScoped.includes(`${prefix}{--scope:1;&:hover{color:green}}`));
    assert.ok(nestedScoped.includes(`:root[data-theme="dark"] ${prefix}{--bg:black}`));
    assert.ok(nestedScoped.includes(`:root[data-theme="dark"] ${prefix} .leaf{color:white}`));
    assert.ok(nestedScoped.includes(`@supports (content: "a   b"){${prefix} [data-sc-class="A&B"]{content:"</style>"}}`));
    assert.ok(nestedScoped.includes(`${prefix} [data-sc-class=R\\&D]{color:teal}`));
    assert.equal(context.escapeStyleContent('<style>x</STYLE>'), '<style>x<\\/style>');

    const nestedPruned = context.serializeScopedCssNodes(
        context.parseScopedCssNodes(nestedScoped, null, false),
        context.collectScClassesFromHtml('<span data-sc-class="A&amp;B"></span>'),
    );
    assert.ok(nestedPruned.includes('[data-sc-class="A&B"]'));
    assert.ok(nestedPruned.includes('[data-sc-class=foo\\ bar]'));
    assert.ok(nestedPruned.includes('[data-sc-class=R\\&D]'));
});

test('English compact direct export strips only unreferenced gloss-sc-* and ?query= links while reconstructing nested sense ancestors', () => {
    const { context, document } = popupContext();
    const { window } = context;
    const create = document.createElement;
    document.createElement = tag => {
        const element = create(tag);
        Object.defineProperty(element, 'innerHTML', {
            get() {
                const serialize = node => {
                    if (node.nodeType === 3) return node.textContent;
                    const t = node.tagName.toLowerCase();
                    const attrs = [];
                    if (node.className) attrs.push(`class="${node.className}"`);
                    for (const [k, v] of node.attributes.entries()) attrs.push(`${k}="${v}"`);
                    const st = [...node.style.properties.entries()].map(([k, v]) => `${k}:${v}`).join(';');
                    if (st) attrs.push(`style="${st}"`);
                    const head = attrs.length ? `<${t} ${attrs.join(' ')}>` : `<${t}>`;
                    return `${head}${node.children.map(serialize).join('')}</${t}>`;
                };
                return this.children.map(serialize).join('');
            },
        });
        return element;
    };

    const structured = {
        type: 'structured-content',
        content: {
            tag: 'div',
            lang: 'en-GB',
            dir: 'ltr',
            data: { class: 'ld' },
            content: {
                tag: 'ol',
                data: { class: 'ld-senselist' },
                style: { listStyleType: 'none' },
                content: [
                    {
                        tag: 'li',
                        data: { class: 'ld-sense ld-sense-n' },
                        content: [
                            { tag: 'span', data: { class: 'ld-def' }, content: 'primary meaning' },
                            { tag: 'a', href: '?query=other', content: 'internal' },
                            { tag: 'a', href: 'https://example.com', content: 'external' },
                            { tag: 'a', href: '09328-D002', content: 'ref' },
                            { tag: 'details', content: 'extra' },
                            {
                                tag: 'ol',
                                data: { class: 'ld-sublist' },
                                content: [
                                    {
                                        tag: 'li',
                                        data: { class: 'ld-subsense' },
                                        content: [{ tag: 'span', content: 'nested meaning' }],
                                    },
                                ],
                            },
                        ],
                    },
                ],
            },
        },
    };
    window.dictionaryStyles = {
        'LD&Co': '.gloss-sc-details { display: block; } [data-sc-class="ld"] { --c: red; content: "</style>"; } [data-sc-class="unused"] { color: pink; }',
    };
    window.lookupEntries = [{
        expression: 'test',
        glossaries: [{
            dictionary: 'LD&Co',
            glossaryIndex: 0,
            definitionTags: 'n',
            content: JSON.stringify(structured),
            senses: [
                { sessionSenseId: 's1', nodePath: [-1, -1, -1, 0] },
                { sessionSenseId: 's2', nodePath: [-1, -1, -1, 0, -1, 5, -1, 0] },
            ],
        }],
    }];
    vm.runInContext("selectedSenses[0] = { dictName: 'LD&Co', glossaryIndex: 0, senseId: 's1' };", context);

    const standard = context.ankiGlossaries(0, null, false, { aggregate: true, singles: true, sense: true });
    assert.match(standard.glossaryFirst, /class="gloss-sc-span"/);
    assert.match(standard.glossaryFirst, /href="\?query=other"/);
    assert.match(standard.glossaryFirst, /data-dictionary="LD&amp;Co"><i>\(n, LD&amp;Co\)<\/i>/);
    assert.match(standard.glossary, /data-dictionary="LD&amp;Co"><i>\(1, n, LD&amp;Co\)<\/i>/);
    assert.doesNotMatch(standard.glossaryFirst, /<\/style>"/);
    assert.match(standard.glossaryFirst, /<\\\/style>"/);

    const compact = context.ankiGlossaries(0, null, false, {
        aggregate: true, singles: true, sense: true, directBudget: 98304, firstDictionary: 'LD&Co', dictionaryOrder: ['LD&Co'],
    });
    assert.doesNotMatch(compact.glossaryFirst, /class="gloss-sc-span"/);
    assert.match(compact.glossaryFirst, /class="gloss-sc-details"/);
    assert.doesNotMatch(compact.glossaryFirst, /href="\?query=other"/);
    assert.match(compact.glossaryFirst, /href="https:\/\/example\.com"/);
    assert.match(compact.glossaryFirst, /href="09328-D002"/);
    assert.match(compact.selectedSenseHtml, /data-sc-class="ld"/);
    assert.match(compact.selectedSenseHtml, /dir="ltr"/);
    assert.match(compact.selectedSenseHtml, /lang="en-GB"/);
    assert.match(compact.selectedSenseHtml, /data-sc-class="ld-senselist"/);
    assert.match(compact.selectedSenseHtml, /<ol[^>]*data-sc-class="ld-senselist"[^>]*><li[^>]*data-sc-class="ld-sense ld-sense-n"/);
    assert.equal((compact.selectedSenseHtml.match(/<ol\b/g) || []).length, 3);
    assert.doesNotMatch(compact.selectedSenseHtml, /\[data-sc-class="unused"\]/);
    assert.doesNotMatch(compact.selectedSenseHtml, /<\/style>"/);

    // Nested subsense preserves parent li.ld-sense between outer and inner <ol> (valid ol -> li -> ol -> li).
    vm.runInContext("selectedSenses[0] = { dictName: 'LD&Co', glossaryIndex: 0, senseId: 's2' };", context);
    const nestedSense = context.ankiGlossaries(0, null, false, {
        aggregate: false, singles: false, sense: true, directBudget: 98304, firstDictionary: 'LD&Co', dictionaryOrder: ['LD&Co'],
    });
    assert.match(nestedSense.selectedSenseHtml, /<ol[^>]*data-sc-class="ld-senselist"[^>]*><li[^>]*data-sc-class="ld-sense ld-sense-n"[^>]*><ol[^>]*data-sc-class="ld-sublist"[^>]*><li[^>]*data-sc-class="ld-subsense"/);
});

test('English multi-dictionary deduplication preserves media numbering, refuses non-contiguous and alias-ambiguous orders, and provides candidate under budget', () => {
    const { context, document } = popupContext();
    const { window } = context;
    const create = document.createElement;
    document.createElement = tag => {
        const element = create(tag);
        Object.defineProperty(element, 'innerHTML', {
            get() { return this.children.map(c => c.src || c.textContent || c.innerHTML).join(''); },
        });
        return element;
    };

    window.dictionaryStyles = { A: '.a { color: red; }', B: '.b { color: blue; }' };
    const bigText = 'x'.repeat(400);
    window.lookupEntries = [{
        expression: 'have',
        glossaries: [
            { dictionary: 'A', content: JSON.stringify([{ tag: 'img', path: 'a.png' }, bigText]), definitionTags: 'v' },
            { dictionary: 'B', content: JSON.stringify([{ tag: 'img', path: 'b.png' }, 'second dict']), definitionTags: 'v' },
        ],
    }];

    const dedup = context.ankiGlossaries(0, null, false, {
        aggregate: true, singles: true, sense: true, directBudget: 450, firstDictionary: 'A', dictionaryOrder: ['A', 'B'],
    });
    assert.equal(dedup.aggregateOmitted, true);
    assert.equal(dedup.deduplicatedDictionary, 'A');
    assert.match(dedup.glossaryWithoutFirst, /second dict/);
    assert.doesNotMatch(dedup.glossaryWithoutFirst, /xxxx/);
    assert.match(dedup.glossaryWithoutFirst, /hoshi_dict_1\.png/);
    assert.equal(JSON.parse(dedup.dictionaryMedia).length, 2);

    // Even when under budget on JS side, candidate is still prepared in case sentence/tags/media push Kotlin over budget.
    const underBudget = context.ankiGlossaries(0, null, false, {
        aggregate: true, singles: true, sense: true, directBudget: 5000, firstDictionary: 'A', dictionaryOrder: ['A', 'B'],
    });
    assert.equal(underBudget.aggregateOmitted, undefined);
    assert.equal(underBudget.deduplicatedDictionary, 'A');
    assert.match(underBudget.glossaryWithoutFirst, /second dict/);

    // Alias ambiguity: A [2026] precedes B and A in dictionaryOrder -> must NOT narrow singleGlossaries to B or deduplicate B.
    const aliasAmbiguous = context.ankiGlossaries(0, null, false, {
        aggregate: true, singles: true, sense: true, directBudget: 450, firstDictionary: 'A [2026]', dictionaryOrder: ['A [2026]', 'B', 'A'],
    });
    assert.equal(aliasAmbiguous.deduplicatedDictionary, undefined);
    assert.equal(aliasAmbiguous.glossaryWithoutFirst, undefined);
    const aliasSingles = JSON.parse(aliasAmbiguous.singleGlossaries);
    assert.ok('A' in aliasSingles && 'B' in aliasSingles);

    // Non-contiguous A, B, A must NOT deduplicate A, yet narrowing on omit still retains BOTH A blocks.
    window.lookupEntries = [{
        expression: 'have',
        glossaries: [
            { dictionary: 'A', content: JSON.stringify('first A block ' + 'x'.repeat(120)), definitionTags: 'v' },
            { dictionary: 'B', content: JSON.stringify('second dict ' + 'y'.repeat(300)), definitionTags: 'v' },
            { dictionary: 'A', content: JSON.stringify('extra A block'), definitionTags: 'n' },
        ],
    }];
    const nonContiguous = context.ankiGlossaries(0, null, false, {
        aggregate: true, singles: true, sense: true, directBudget: 650, firstDictionary: 'A', dictionaryOrder: ['A', 'B'],
    });
    assert.equal(nonContiguous.aggregateOmitted, true);
    assert.equal(nonContiguous.glossaryWithoutFirst, undefined);
    assert.equal(nonContiguous.deduplicatedDictionary, undefined);
    const mergedA = JSON.parse(nonContiguous.singleGlossaries).A;
    assert.match(mergedA, /first A block/);
    assert.match(mergedA, /extra A block/);

    // Under budget and without a direct budget, non-contiguous A, B, A must STILL retain both A blocks in singleGlossaries.A
    // and preserve sequential media numbering across dictionaries.
    window.lookupEntries = [{
        expression: 'have',
        glossaries: [
            { dictionary: 'A', content: JSON.stringify({ tag: 'div', content: ['first A block ', { tag: 'img', path: 'a1.png' }] }), definitionTags: 'v' },
            { dictionary: 'B', content: JSON.stringify({ tag: 'div', content: ['middle B ', { tag: 'img', path: 'b.png' }] }), definitionTags: 'v' },
            { dictionary: 'A', content: JSON.stringify({ tag: 'div', content: ['extra A block ', { tag: 'img', path: 'a2.png' }] }), definitionTags: 'n' },
        ],
    }];
    for (const inputs of [
        { aggregate: true, singles: true, sense: true, directBudget: 98304, firstDictionary: 'A', dictionaryOrder: ['A', 'B'] },
        { aggregate: true, singles: true, sense: true },
        null,
    ]) {
        const res = context.ankiGlossaries(0, null, false, inputs);
        const singles = JSON.parse(res.singleGlossaries);
        assert.match(singles.A, /first A block/);
        assert.match(singles.A, /extra A block/);
        assert.match(singles.A, /hoshi_dict_0\.png/);
        assert.match(singles.A, /hoshi_dict_2\.png/);
        assert.match(singles.B, /middle B/);
        assert.match(singles.B, /hoshi_dict_1\.png/);
        assert.equal(JSON.parse(res.dictionaryMedia).length, 3);
    }

    // Integer-like dictionary names ("123") and "__proto__" must preserve first-bucket glossaryFirst order and content.
    window.lookupEntries = [{
        expression: 'have',
        glossaries: [
            { dictionary: 'A', content: JSON.stringify('alpha first'), definitionTags: 'v' },
            { dictionary: '123', content: JSON.stringify('numeric second'), definitionTags: 'v' },
            { dictionary: '__proto__', content: JSON.stringify('proto third'), definitionTags: 'n' },
            { dictionary: 'A', content: JSON.stringify('alpha extra'), definitionTags: 'n' },
        ],
    }];
    const specialNames = context.ankiGlossaries(0, null, false, { aggregate: true, singles: true, sense: true });
    assert.match(specialNames.glossaryFirst, /alpha first/);
    assert.match(specialNames.glossaryFirst, /alpha extra/);
    const parsedSpecial = JSON.parse(specialNames.singleGlossaries);
    assert.match(parsedSpecial['123'], /numeric second/);
    assert.ok(Object.prototype.hasOwnProperty.call(parsedSpecial, '__proto__'));
    assert.match(parsedSpecial['__proto__'], /proto third/);
});

test('mining failure on one format restores sibling format buttons when preventAccidentalDuplicates is false', async () => {
    const setup = miningPopup({
        mine: ({ formatId }) => formatId === 'sentence',
    });
    const { context, containers, mineButton, mineEntryMessages } = setup;
    context.window.allowDupes = false;
    context.window.preventAccidentalDuplicates = false;
    await context.refreshAnkiDuplicateStates(0, containers[0]);

    const wordBtn = mineButton(0, 'word');
    const sentenceBtn = mineButton(0, 'sentence');
    assert.ok(wordBtn && sentenceBtn);
    assert.equal(wordBtn.disabled, false);
    assert.equal(sentenceBtn.disabled, false);

    // Mining with 'word' fails: word button shows error, sibling 'sentence' button must be restored & clickable!
    await context.mineEntryAtIndex(0, 'word', containers[0]);
    assert.equal(wordBtn.dataset.state, 'error');
    assert.equal(wordBtn.disabled, true);
    assert.equal(sentenceBtn.disabled, false);
    assert.notEqual(sentenceBtn.dataset.state, 'error');

    await context.mineEntryAtIndex(0, 'sentence', containers[0]);
    assert.deepEqual(mineEntryMessages.map(m => m.formatId), ['word', 'sentence']);
});

test('fast navigateBack after redirect ignores stale double-rAF scroll reset', () => {
    const rafQueue = [];
    const { context, document } = popupContext();
    const { window } = context;
    context.requestAnimationFrame = (fn) => {
        rafQueue.push(fn);
        return rafQueue.length;
    };
    window.requestAnimationFrame = context.requestAnimationFrame;

    const entryA = {
        expression: 'alpha',
        reading: '',
        matched: 'alpha',
        glossaries: [{ dictionary: 'A', content: '"first"', definitionTags: 'n' }],
        frequencies: [],
        pitches: [],
        rules: [],
    };
    const entryB = {
        expression: 'beta',
        reading: '',
        matched: 'beta',
        glossaries: [{ dictionary: 'A', content: '"second"', definitionTags: 'n' }],
        frequencies: [],
        pitches: [],
        rules: [],
    };
    window.lookupEntries = [entryA];
    window.entryCount = 1;
    window.renderPopup();
    window.hoshiPopupGeometry.setScrollTop(180);
    assert.equal(window.hoshiPopupGeometry.scrollTop(), 180);

    // Redirect schedules rAF #1 (which will schedule rAF #2 to scrollTop = 0).
    context.redirect(1, 0, 'beta', entryB, 'key-b');
    // Immediately go back before redirect's rAF callbacks finish.
    window.navigateBack();

    // Drain ALL queued frames (including any nested frames queued during drain).
    while (rafQueue.length) {
        const cb = rafQueue.shift();
        cb();
    }
    assert.equal(window.hoshiPopupGeometry.scrollTop(), 180);
    assert.equal(document.scrollingElement.scrollTop, 180);
});

test('concurrent duplicate refresh during in-flight mining is preserved when mining fails', async () => {
    for (const preventAccidentalDuplicates of [false, true]) {
        let resolveMine;
        const setup = miningPopup({
            mine: () => new Promise(resolve => { resolveMine = resolve; }),
        });
        const { context, containers, mineButton } = setup;
        context.window.allowDupes = preventAccidentalDuplicates;
        context.window.preventAccidentalDuplicates = preventAccidentalDuplicates;
        setup.setDuplicateStates({ word: false, sentence: false });
        await context.refreshAnkiDuplicateStates(0, containers[0]);

        const wordBtn = mineButton(0, 'word');
        const sentenceBtn = mineButton(0, 'sentence');
        assert.equal(wordBtn.disabled, false);
        assert.equal(sentenceBtn.disabled, false);

        const miningPromise = context.mineEntryAtIndex(0, 'word', containers[0]);
        assert.equal(wordBtn.disabled, true);
        assert.equal(sentenceBtn.disabled, true);

        // Fresh duplicate check completes while mining is still in flight: sentence is now a duplicate.
        setup.setDuplicateStates({ word: false, sentence: true });
        await context.refreshAnkiDuplicateStates(0, containers[0]);
        // Still locked while mining is active, even though underlying state updated.
        assert.equal(sentenceBtn.disabled, true);
        assert.equal(sentenceBtn.dataset.state, 'duplicate');

        resolveMine(false);
        await miningPromise;

        assert.equal(sentenceBtn.dataset.state, 'duplicate');
        assert.equal(sentenceBtn.disabled, !preventAccidentalDuplicates);
        if (preventAccidentalDuplicates) {
            assert.equal(wordBtn.dataset.state, 'default');
            assert.equal(wordBtn.disabled, false);
        } else {
            assert.equal(wordBtn.dataset.state, 'error');
            assert.equal(wordBtn.disabled, true);
        }
    }
});

test('rapid back-back-forward navigation before rAF drains preserves intermediate scrollTop', () => {
    const rafQueue = [];
    const { context, document } = popupContext();
    const { window } = context;
    context.requestAnimationFrame = (fn) => {
        rafQueue.push(fn);
        return rafQueue.length;
    };
    window.requestAnimationFrame = context.requestAnimationFrame;

    const makeEntry = (word) => ({
        expression: word,
        reading: '',
        matched: word,
        glossaries: [{ dictionary: 'A', content: `"${word}"`, definitionTags: 'n' }],
        frequencies: [],
        pitches: [],
        rules: [],
    });

    // Page A scrolled to 100
    window.lookupEntries = [makeEntry('alpha')];
    window.entryCount = 1;
    window.renderPopup();
    window.hoshiPopupGeometry.setScrollTop(100);

    // Redirect to B, drain rAF, then scroll B to 260
    context.redirect(1, 0, 'beta', makeEntry('beta'), 'key-b');
    while (rafQueue.length) rafQueue.shift()();
    window.hoshiPopupGeometry.setScrollTop(260);

    // Redirect to C, drain rAF, then scroll C to 40
    context.redirect(1, 0, 'gamma', makeEntry('gamma'), 'key-c');
    while (rafQueue.length) rafQueue.shift()();
    window.hoshiPopupGeometry.setScrollTop(40);

    // Rapid C -> B -> A -> B BEFORE any rAF callback runs!
    window.navigateBack();    // C -> B (schedules rAF scrollTop = 260; DOM still 40)
    window.navigateBack();    // B -> A (must snapshot B at 260, NOT stale DOM 40!)
    window.navigateForward(); // A -> B (must restore B at 260!)

    while (rafQueue.length) rafQueue.shift()();
    assert.equal(window.hoshiPopupGeometry.scrollTop(), 260);
    assert.equal(document.scrollingElement.scrollTop, 260);
});

test('delayed AnkiDroid duplicate check keeps selected-sense snapshot across fast redirect and back navigation', async () => {
    const timers = [];
    const duplicatePayloads = [];
    const setup = popupContext({
        duplicateStates: (payload) => {
            duplicatePayloads.push(payload);
            const hasSense = Boolean(payload?.selectionDetails && JSON.parse(payload.selectionDetails).selectedSenseHtml);
            return { word: { isDuplicate: hasSense, hasRemoteNote: hasSense } };
        },
        mineEntry: () => true,
    });
    const { context } = setup;
    const { window, document } = context;
    const create = document.createElement;
    document.createElement = tag => {
        const element = create(tag);
        Object.defineProperty(element, 'innerHTML', {
            get() { return this.children.map(c => c.src || c.textContent || c.innerHTML).join(''); },
        });
        return element;
    };
    context.setTimeout = (fn, delay) => {
        timers.push({ fn, delay });
        return timers.length;
    };
    window.setTimeout = context.setTimeout;
    window.hoshiSelection = { options: { language: 'en' } };
    window.useAnkiConnect = false;
    window.allowDupes = false;
    window.preventAccidentalDuplicates = false;
    window.ankiBackendAvailable = true;
    window.usesSelectedSense = true;
    window.ankiFormats = [{ id: 'word', icon: 'square', isValid: true }];

    const entryA = {
        expression: 'run',
        reading: '',
        matched: 'run',
        glossaries: [{
            dictionary: 'Demo',
            glossaryIndex: 0,
            definitionTags: 'v',
            content: JSON.stringify([{
                type: 'structured-content',
                content: [
                    { tag: 'div', content: 'move swiftly' },
                    { tag: 'div', content: 'manage a business' },
                ],
            }]),
            senses: [
                { nodePath: [0, -1, 0], sessionSenseId: 'g0:p0.-1.0', displayIndex: 1 },
                { nodePath: [0, -1, 1], sessionSenseId: 'g0:p0.-1.1', displayIndex: 2 },
            ],
        }],
        frequencies: [],
        pitches: [],
        rules: [],
    };
    const entryB = {
        expression: 'walk',
        reading: '',
        matched: 'walk',
        glossaries: [{ dictionary: 'Demo', glossaryIndex: 0, definitionTags: 'v', content: '"move on foot"' }],
        frequencies: [],
        pitches: [],
        rules: [],
    };

    window.lookupEntries = [entryA];
    window.entryCount = 1;
    window.renderPopup();
    await flushAsyncWork();

    // Select sense 1 on entry A.
    vm.runInContext("selectedSenses[0] = { dictName: 'Demo', glossaryIndex: 0, senseId: 'g0:p0.-1.0' }", context);
    const buttonsContainerA = descendants(setup.entriesContainer).find(el => el.className === 'header-buttons');
    const mineBtnA = descendants(buttonsContainerA).find(el => el.dataset?.kind === 'mine' && el.dataset?.formatId === 'word');
    assert.ok(buttonsContainerA);
    assert.ok(mineBtnA);

    duplicatePayloads.length = 0;
    await context.mineEntryAtIndex(0, 'word', buttonsContainerA);

    // Navigate away to entry B BEFORE the 1000ms delayed AnkiDroid duplicate check runs.
    context.redirect(1, 0, 'walk', entryB, 'key-b');
    await flushAsyncWork();

    // Now fire the 1000ms timer from entry A while entry B is currently displayed.
    duplicatePayloads.length = 0;
    const delayed = timers.filter(t => t.delay === 1000);
    assert.equal(delayed.length, 1);
    await delayed[0].fn();
    await flushAsyncWork();

    assert.equal(duplicatePayloads.length, 1);
    const details = JSON.parse(duplicatePayloads[0].selectionDetails);
    assert.match(details.selectedSenseHtml, /move swiftly/);

    // Navigate back to entry A: mine button must reflect duplicate and remain disabled.
    window.navigateBack();
    await flushAsyncWork();
    const restoredBtnA = descendants(setup.entriesContainer).find(el => el.dataset?.kind === 'mine' && el.dataset?.formatId === 'word');
    assert.equal(restoredBtnA.dataset.state, 'duplicate');
    assert.equal(restoredBtnA.disabled, true);
});

test('English sense quick-jump directory stays hidden on short entries, isolates gestures, formats bilingual/monolingual labels, and jumps without touching Anki selection or exports', async () => {
    let duplicateCalls = 0;
    const timers = [];
    const scrollStateReports = [];
    const setup = popupContext({
        duplicateStates: () => {
            duplicateCalls++;
            return { word: { isDuplicate: false, hasRemoteNote: false } };
        },
        mineEntry: () => true,
    });
    const { context } = setup;
    const { window, document } = context;
    const baseCreate = document.createElement;
    document.createElement = (tag) => {
        const node = baseCreate(tag);
        node.remove = function() {
            if (!this.parentElement) return;
            const idx = this.parentElement.children.indexOf(this);
            if (idx >= 0) this.parentElement.children.splice(idx, 1);
            this.parentElement = null;
        };
        node.hasAttribute = function(name) { return this.attributes.has(name); };
        Object.defineProperty(node, 'innerHTML', {
            get() { return this.children.map(c => c.src || c.textContent || c.innerHTML).join(''); },
            set(value) { if (value === '') this.children = []; },
        });
        return node;
    };
    const baseText = document.createTextNode;
    document.createTextNode = (text) => {
        const node = baseText ? baseText(text) : { nodeType: 3, textContent: String(text) };
        return node;
    };
    context.setTimeout = (fn, delay = 0) => {
        const entry = { fn, delay, cleared: false };
        timers.push(entry);
        return entry;
    };
    context.clearTimeout = (id) => { if (id) id.cleared = true; };
    window.setTimeout = context.setTimeout;
    window.clearTimeout = context.clearTimeout;
    window.hoshiSelection = { options: { language: 'en' } };
    window.usesSelectedSense = true;
    window.usesSelectedGlossary = true;
    window.ankiBackendAvailable = true;
    window.ankiFormats = [{ id: 'word', icon: 'square', isValid: true, definitions: { aggregate: true, singles: false, sense: true } }];
    // Ensure document.body exists for overlay mount and element geometry tracks y positions.
    const body = document.createElement('body');
    document.body = body;
    let currentScrollTop = 0;
    window.scrollTo = (_x, y) => { currentScrollTop = y; };
    document.scrollingElement = {
        get scrollTop() { return currentScrollTop; },
        set scrollTop(v) { currentScrollTop = v; },
        clientHeight: 400,
        scrollHeight: 3000,
    };
    window.hoshiPostPopupScrollState = () => {
        const navOpen = Boolean(window.hoshiSenseNavigator?.isOpen?.());
        scrollStateReports.push({ atTop: !navOpen && currentScrollTop <= 1, scrollTop: currentScrollTop });
    };

    const dispatchBubbling = (target, type, init = {}) => {
        let stopped = false;
        let defaultPrevented = false;
        const event = {
            ...init,
            target,
            stopPropagation() { stopped = true; },
            preventDefault() { defaultPrevented = true; },
            get defaultPrevented() { return defaultPrevented; },
            get propagationStopped() { return stopped; },
        };
        let cur = target;
        while (cur && !stopped) {
            cur.dispatch?.(type, event);
            cur = cur.parentElement || null;
        }
        if (!stopped) document.dispatch(type, event);
        return event;
    };

    const makeOaldSense = (num, shortcut, eng, chn, idiom = null) => ({
        tag: 'div',
        data: { class: 'oald-sense' },
        content: [
            ...(idiom ? [{ tag: 'div', data: { class: 'oald-idiom-title' }, content: `♦ ${idiom}` }] : []),
            ...(shortcut ? [{ tag: 'span', data: { class: 'oald-shortcut' }, content: shortcut }] : []),
            { tag: 'span', data: { class: 'oald-eng' }, content: eng },
            ...(chn ? [{ tag: 'span', data: { class: 'oald-chn' }, content: chn }] : []),
            { tag: 'div', data: { class: 'oald-ex-zh' }, content: `例句翻译不应泄露${num}` },
        ],
    });

    const verbSenses = Array.from({ length: 5 }, (_, i) =>
        makeOaldSense(i + 1, i === 0 ? 'manage 管理' : null, `verb definition ${i + 1}`, `动词释义${i + 1}`)
    );
    const nounSenses = [
        makeOaldSense(6, 'trip 旅程', 'noun definition 6', '名词释义6'),
        makeOaldSense(7, null, 'noun definition 7', '名词释义7'),
        makeOaldSense(8, null, 'avoid capture', '躲避', 'on the run'),
    ];
    const shortSenses = [makeOaldSense(1, 'move', 'short definition', '简短释义')];

    const entry = {
        expression: 'run',
        reading: '',
        matched: 'run',
        glossaries: [
            {
                dictionary: 'OALD 10',
                glossaryIndex: 0,
                definitionTags: 'verb Oxford3000 A1',
                content: JSON.stringify([{ type: 'structured-content', content: verbSenses }]),
                senses: verbSenses.map((_, i) => ({
                    sessionSenseId: `g0:p0.-1.${i}`,
                    displayIndex: i + 1,
                    nodePath: [0, -1, i],
                    partOfSpeech: 'verb',
                    summaryText: `verb definition ${i + 1}`,
                })),
            },
            {
                dictionary: 'OALD 10',
                glossaryIndex: 1,
                definitionTags: 'noun Oxford3000 A2',
                content: JSON.stringify([{ type: 'structured-content', content: nounSenses }]),
                senses: nounSenses.map((_, i) => ({
                    sessionSenseId: `g1:p0.-1.${i}`,
                    displayIndex: i + 6,
                    nodePath: [0, -1, i],
                    partOfSpeech: 'noun',
                    summaryText: `noun definition ${i + 6}`,
                })),
            },
            {
                dictionary: 'ShortDict',
                glossaryIndex: 2,
                definitionTags: 'verb',
                content: JSON.stringify([{ type: 'structured-content', content: shortSenses }]),
                senses: [{
                    sessionSenseId: 'g2:p0.-1.0',
                    displayIndex: 1,
                    nodePath: [0, -1, 0],
                    partOfSpeech: 'verb',
                    summaryText: 'short definition',
                }],
            },
        ],
        frequencies: [],
        pitches: [],
        rules: [],
    };

    window.lookupEntries = [entry];
    window.entryCount = 1;
    window.renderPopup();
    await flushAsyncWork();

    const hasClass = (el, name) => Boolean(el?.className?.split(' ').includes(name));
    const allText = (el) => {
        if (!el) return '';
        if (el.nodeType === 3) return el.textContent || '';
        return (el.textContent || '') + (el.children || []).map(allText).join('');
    };

    const groups = descendants(setup.entriesContainer).filter(el => hasClass(el, 'glossary-group'));
    assert.equal(groups.length, 2);
    const oaldGroup = groups[0];
    const shortGroup = groups[1];

    // Short dictionary (<8 senses) must NOT show a sense-nav button.
    assert.notEqual(shortGroup.dataset.hasSenseNav, 'true');
    assert.equal(descendants(shortGroup).filter(el => hasClass(el, 'sense-nav-btn')).length, 0);

    // Long dictionary (>=8 senses) shows ≡ 8 button and isolates summary click / long-press.
    assert.equal(oaldGroup.dataset.hasSenseNav, 'true');
    const navBtn = descendants(oaldGroup).find(el => hasClass(el, 'sense-nav-btn'));
    assert.ok(navBtn);
    assert.equal(navBtn.textContent, '≡ 8');

    // Select sense #1 for Anki first, then verify directory navigation never alters it.
    const sense1Btn = descendants(oaldGroup).find(el => hasClass(el, 'sense-select-btn') && el.dataset.senseId === 'g0:p0.-1.0');
    assert.ok(sense1Btn);
    dispatchBubbling(sense1Btn, 'click');
    const selectedBefore = vm.runInContext('selectedSenses[0]?.senseId', context);
    assert.equal(selectedBefore, 'g0:p0.-1.0');
    const exportedSenseBefore = context.constructSelectedSenseHtml(0, vm.runInContext('selectedSenses[0]', context));
    duplicateCalls = 0;

    // Assign realistic y positions for jump calculation and collapse dictionary to verify auto-expand.
    const senseContainers = descendants(oaldGroup).filter(el => el?.dataset?.senseId && !hasClass(el, 'sense-select-btn'));
    senseContainers.forEach((c, idx) => {
        c.getBoundingClientRect = () => ({ top: 200 + idx * 140 - currentScrollTop, width: 300, height: 100 });
    });
    const summaryEl = descendants(oaldGroup).find(el => hasClass(el, 'dict-label'));
    summaryEl.getBoundingClientRect = () => ({ top: 0, bottom: 28, width: 300, height: 28 });
    oaldGroup.open = false;

    // Mouse press on <summary> + release on ≡ 8 MUST cancel summary's 400ms dictionary-selection timer.
    dispatchBubbling(summaryEl, 'pointerdown');
    const armedTimer = timers.find(t => t.delay === 400 && !t.cleared);
    assert.ok(armedTimer, 'pointerdown on summary should arm 400ms timer');
    dispatchBubbling(navBtn, 'pointerup');
    assert.equal(armedTimer.cleared, true, 'pointerup on navBtn must cancel summary long-press timer');

    // Direct press + click on ≡ 8 stops propagation (never arms timer or toggles <details>).
    const downEvt = dispatchBubbling(navBtn, 'pointerdown');
    assert.equal(downEvt.propagationStopped, true);
    assert.equal(timers.filter(t => t.delay === 400 && !t.cleared).length, 0);
    dispatchBubbling(navBtn, 'click');

    const overlay = descendants(body).find(el => hasClass(el, 'sense-nav-overlay'));
    assert.ok(overlay, 'directory overlay should open');
    assert.equal(window.hoshiSenseNavigator.isOpen(), true);

    // Background scroll must be locked and native scrollState must report atTop=false while open,
    // and closing at scrollTop=0 immediately restores atTop=true.
    assert.equal(document.documentElement.style.overflow, 'hidden');
    assert.equal(document.body.style.overflow, 'hidden');
    assert.equal(scrollStateReports.at(-1)?.atTop, false);
    const closeBtn = descendants(overlay).find(el => el.getAttribute('aria-label') === 'Close');
    dispatchBubbling(closeBtn, 'click');
    assert.equal(window.hoshiSenseNavigator.isOpen(), false);
    assert.equal(document.documentElement.style.overflow, '');
    assert.equal(scrollStateReports.at(-1)?.atTop, true);

    // Reopen directory for the rest of the interaction assertions.
    dispatchBubbling(navBtn, 'click');
    const activeOverlay = descendants(body).find(el => hasClass(el, 'sense-nav-overlay'));
    assert.ok(activeOverlay);
    assert.equal(document.documentElement.style.overflow, 'hidden');
    assert.equal(scrollStateReports.at(-1)?.atTop, false);

    // Single scroll container holds searchRow + chipsRow + listEl under the fixed header.
    const header = descendants(activeOverlay).find(el => hasClass(el, 'sense-nav-header'));
    const scrollEl = descendants(activeOverlay).find(el => hasClass(el, 'sense-nav-scroll'));
    assert.ok(header && scrollEl);
    const headerWheel = dispatchBubbling(header, 'wheel', { deltaY: 20 });
    assert.equal(headerWheel.defaultPrevented, true);
    const headerTouchMove = dispatchBubbling(header, 'touchmove');
    assert.equal(headerTouchMove.defaultPrevented, true);

    // Search row stays hidden by default; opening it resets scrollEl.scrollTop to 0 so input is visible.
    const searchRow = descendants(scrollEl).find(el => hasClass(el, 'sense-nav-search-row'));
    const searchBtn = descendants(header).find(el => el.getAttribute('aria-label') === 'Filter senses');
    assert.equal(searchRow.hidden, true);
    scrollEl.scrollTop = 240;
    dispatchBubbling(searchBtn, 'click');
    assert.equal(searchRow.hidden, false);
    assert.equal(scrollEl.scrollTop, 0);
    dispatchBubbling(searchBtn, 'click');
    assert.equal(searchRow.hidden, true);

    // Filter chips: All 8, v. 5, n. 2, idiom 1.
    const chips = descendants(scrollEl).filter(el => hasClass(el, 'sense-nav-chip'));
    assert.deepEqual(chips.map(c => c.textContent), ['All 8', 'v. 5', 'n. 2', 'idiom 1']);

    // Verify bilingual label formatting: phrase/idiom puts phrase in badge, Chinese in primary, and keeps English on its own secondary line.
    const rows = descendants(scrollEl).filter(el => hasClass(el, 'sense-nav-row'));
    assert.equal(rows.length, 8);
    assert.match(allText(rows[0]), /manage/);
    assert.match(allText(rows[0]), /动词释义1/);
    assert.doesNotMatch(allText(rows[0]), /例句翻译不应泄露/);
    assert.equal(rows[0].dataset.selected, 'true');
    const idiomBadge = descendants(rows[7]).find(el => hasClass(el, 'sense-nav-badge'));
    const idiomPrimary = descendants(rows[7]).find(el => hasClass(el, 'sense-nav-primary'));
    const idiomSecondary = descendants(rows[7]).find(el => hasClass(el, 'sense-nav-secondary'));
    assert.equal(idiomBadge?.textContent, 'on the run');
    assert.match(allText(idiomPrimary), /躲避/);
    assert.equal(idiomSecondary?.textContent, 'avoid capture');

    // Filter to idiom chip -> 1 row.
    scrollEl.scrollTop = 96;
    dispatchBubbling(chips[3], 'click');
    const idiomRows = descendants(scrollEl).filter(el => hasClass(el, 'sense-nav-row'));
    assert.equal(idiomRows.length, 1);
    assert.equal(idiomRows[0].dataset.senseId, 'g1:p0.-1.2');

    // Click idiom row -> closes overlay, restores overflow, opens collapsed dict, scrolls to sense #8, marks .sense-nav-target,
    // and keeps Anki selectedSenses + export untouched with 0 duplicate checks.
    dispatchBubbling(idiomRows[0], 'click');
    assert.equal(window.hoshiSenseNavigator.isOpen(), false);
    assert.equal(document.documentElement.style.overflow, '');
    assert.equal(document.body.style.overflow, '');
    assert.equal(oaldGroup.open, true);
    assert.equal(currentScrollTop, 200 + 7 * 140 - 28 - 8);
    assert.equal(senseContainers[7].classList.contains('sense-nav-target'), true);
    assert.equal(vm.runInContext('selectedSenses[0]?.senseId', context), 'g0:p0.-1.0');
    assert.equal(duplicateCalls, 0);
    assert.equal(
        context.constructSelectedSenseHtml(0, vm.runInContext('selectedSenses[0]', context)),
        exportedSenseBefore,
    );

    // Re-open directory: remembers scrollEl.scrollTop and active chip; switching back to 'All 8' verifies BOTH ✓ and ← markers!
    dispatchBubbling(navBtn, 'click');
    assert.equal(window.hoshiSenseNavigator.isOpen(), true);
    const reopenedOverlay = descendants(body).find(el => hasClass(el, 'sense-nav-overlay'));
    const reopenedScrollEl = descendants(reopenedOverlay).find(el => hasClass(el, 'sense-nav-scroll'));
    assert.equal(reopenedScrollEl.scrollTop, 96);
    const reopenedChips = descendants(reopenedScrollEl).filter(el => hasClass(el, 'sense-nav-chip'));
    const reopenedIdiomRows = descendants(reopenedScrollEl).filter(el => hasClass(el, 'sense-nav-row'));
    assert.equal(reopenedIdiomRows.length, 1);
    assert.equal(reopenedIdiomRows[0].dataset.viewed, 'true');

    dispatchBubbling(reopenedChips[0], 'click'); // 'All 8'
    const allReopenedRows = descendants(reopenedScrollEl).filter(el => hasClass(el, 'sense-nav-row'));
    assert.equal(allReopenedRows.length, 8);
    assert.equal(allReopenedRows[0].dataset.selected, 'true');
    assert.match(allText(allReopenedRows[0]), /✓/);
    assert.equal(allReopenedRows[7].dataset.viewed, 'true');
    assert.match(allText(allReopenedRows[7]), /←/);

    window.resetPopupResults();
    assert.equal(window.hoshiSenseNavigator.isOpen(), false);
    assert.equal(document.documentElement.style.overflow, '');
    assert.equal(scrollStateReports.at(-1)?.atTop, true);
});

test('English sense directory supports monolingual 2-line display, standalone opv-idiom-entry, sticky reduced-motion paging, and real popup-gestures isolation', async () => {
    const popupGesturesUrl = new URL('../../main/assets/hoshi-web/popup/popup-gestures.js', import.meta.url);
    const setup = popupContext();
    const { context } = setup;
    const { window, document } = context;

    // Enhance document listener storage to separate capture vs bubble so real popup-gestures.js executes faithfully.
    const docListeners = new Map();
    document.addEventListener = (type, listener, options) => {
        const list = docListeners.get(type) ?? [];
        list.push({ listener, capture: Boolean(options?.capture) });
        docListeners.set(type, list);
    };
    document.removeEventListener = (type, listener) => {
        const list = docListeners.get(type);
        if (!list) return;
        docListeners.set(type, list.filter(item => item.listener !== listener));
    };
    const dispatchWithCaptureAndBubble = (target, type, init = {}) => {
        let stopped = false;
        let defaultPrevented = false;
        const event = {
            ...init,
            target,
            stopPropagation() { stopped = true; },
            preventDefault() { defaultPrevented = true; },
            get defaultPrevented() { return defaultPrevented; },
            get propagationStopped() { return stopped; },
        };
        for (const row of (docListeners.get(type) ?? []).filter(r => r.capture)) {
            row.listener(event);
        }
        let cur = target;
        while (cur && !stopped) {
            cur.dispatch?.(type, event);
            cur = cur.parentElement || null;
        }
        if (!stopped) {
            for (const row of (docListeners.get(type) ?? []).filter(r => !r.capture)) {
                row.listener(event);
            }
        }
        return event;
    };

    const baseCreate = document.createElement;
    document.createElement = (tag) => {
        const node = baseCreate(tag);
        node.remove = function() {
            if (!this.parentElement) return;
            const idx = this.parentElement.children.indexOf(this);
            if (idx >= 0) this.parentElement.children.splice(idx, 1);
            this.parentElement = null;
        };
        node.hasAttribute = function(name) { return this.attributes.has(name); };
        return node;
    };
    const body = document.createElement('body');
    document.body = body;
    let currentScrollTop = 0;
    let swipeDismissCount = 0;
    context.webkit.messageHandlers.swipeDismiss = { postMessage() { swipeDismissCount++; } };
    window.scrollTo = (_x, y) => { currentScrollTop = y; };
    document.documentElement.clientHeight = 400;
    document.scrollingElement = {
        get scrollTop() { return currentScrollTop; },
        set scrollTop(v) { currentScrollTop = v; },
        clientHeight: 400,
        scrollHeight: 3000,
    };
    window.reducedMotionScrolling = true;
    window.reducedMotionScrollScale = 1.0;
    window.reducedMotionSwipeThreshold = 40;
    window.swipeThreshold = 30;
    window.frameElement = { style: {} };

    // Load real popup-gestures.js in the same context.
    vm.runInContext(fs.readFileSync(popupGesturesUrl, 'utf8'), context);

    // Build a monolingual dictionary (8 senses) + standalone opv-idiom-entry + generic 20-sense list.
    const monoSenses = Array.from({ length: 8 }, (_, i) => ({
        tag: 'div',
        data: { class: 'oald-sense' },
        content: [
            { tag: 'span', data: { class: 'oald-shortcut' }, content: `guideword ${i + 1}` },
            { tag: 'span', data: { class: 'oald-eng' }, content: `concise English meaning number ${i + 1}` },
        ],
    }));
    const opvStandalone = [
        ...Array.from({ length: 7 }, (_, i) => ({
            tag: 'div',
            data: { class: 'opv-sense' },
            content: [
                { tag: 'span', data: { class: 'opv-phrase' }, content: `run over ${i + 1}` },
                {
                    tag: 'div',
                    data: { class: 'opv-definition' },
                    content: [
                        `hit with a vehicle ${i + 1} `,
                        { tag: 'span', data: { class: 'opv-translation' }, content: `碾过${i + 1}` },
                    ],
                },
            ],
        })),
        {
            tag: 'div',
            data: { class: 'opv-idiom-entry' },
            content: [
                { tag: 'span', data: { class: 'opv-phrase' }, content: 'run the gauntlet' },
                {
                    tag: 'div',
                    data: { class: 'opv-definition' },
                    content: [
                        'face harsh criticism ',
                        { tag: 'span', data: { class: 'opv-translation' }, content: '遭受夹击' },
                    ],
                },
            ],
        },
    ];
    const genericItems = Array.from({ length: 20 }, (_, i) => ({
        tag: 'li',
        content: `generic meaning ${i + 1}`,
    }));

    window.lookupEntries = [{
        expression: 'run',
        reading: '',
        matched: 'run',
        glossaries: [
            {
                dictionary: 'OALD 10 Immersion',
                glossaryIndex: 0,
                definitionTags: 'verb',
                content: JSON.stringify([{ type: 'structured-content', content: monoSenses }]),
                senses: monoSenses.map((_, i) => ({
                    sessionSenseId: `g0:p0.-1.${i}`,
                    displayIndex: i + 1,
                    nodePath: [0, -1, i],
                    partOfSpeech: 'verb',
                    summaryText: `LEAKED_SUMMARY_TOKEN ${i + 1}`,
                })),
            },
            {
                dictionary: 'Oxford Phrasal Verbs',
                glossaryIndex: 1,
                definitionTags: '',
                content: JSON.stringify([{ type: 'structured-content', content: opvStandalone }]),
                senses: opvStandalone.map((_, i) => ({
                    sessionSenseId: `g1:p0.-1.${i}`,
                    displayIndex: i + 1,
                    nodePath: [0, -1, i],
                    partOfSpeech: 'phrasal verb',
                    summaryText: `opv summary ${i + 1}`,
                })),
            },
            {
                dictionary: 'Generic EN',
                glossaryIndex: 2,
                definitionTags: '',
                content: JSON.stringify([{ type: 'structured-content', content: { tag: 'ol', content: genericItems } }]),
                senses: genericItems.map((_, i) => ({
                    sessionSenseId: `g2:p0.-1.${i}`,
                    displayIndex: i + 1,
                    nodePath: [0, -1, -1, i],
                    partOfSpeech: null,
                    summaryText: `generic meaning ${i + 1}`,
                })),
            },
        ],
        frequencies: [],
        pitches: [],
        rules: [],
    }];
    window.entryCount = 1;
    window.renderPopup();
    await flushAsyncWork();

    const hasClass = (el, name) => Boolean(el?.className?.split(' ').includes(name));
    const groups = descendants(setup.entriesContainer).filter(el => hasClass(el, 'glossary-group'));
    assert.equal(groups.length, 3);
    const [oaldMonoGroup, opvGroup, genericGroup] = groups;

    // 1. Sticky header overlap deduction in scrollByViewport (reduced-motion paging):
    //    - already pinned at top=0 (scrolling down or up)
    //    - newly pinning during a downward page turn (top=80 inside a tall <details>)
    //    - below viewport (top=450) or ending before the new viewport top (details.bottom=200) -> full step.
    const stickySummary = descendants(oaldMonoGroup).find(el => hasClass(el, 'dict-label'));
    let stickyTop = 0;
    let detailsBottom = 1200;
    stickySummary.getBoundingClientRect = () => ({ top: stickyTop, bottom: stickyTop + 28, height: 28, width: 300 });
    oaldMonoGroup.getBoundingClientRect = () => ({ top: Math.min(stickyTop, 0), bottom: detailsBottom, height: Math.max(0, detailsBottom - Math.min(stickyTop, 0)), width: 300 });
    document.querySelectorAll = (sel) => (sel.includes('data-has-sense-nav') ? [stickySummary] : []);
    currentScrollTop = 0;
    window.hoshiPopupGeometry.scrollByViewport(1, 1);
    assert.equal(currentScrollTop, 400 - 28, 'pinned sticky summary height must be deducted from downward page step');
    stickyTop = 80; // will pin during downward scroll
    currentScrollTop = 0;
    window.hoshiPopupGeometry.scrollByViewport(1, 1);
    assert.equal(currentScrollTop, 400 - 28, 'header pinning during downward scroll must also be deducted');
    // Upward scroll when summary is NOT pinned at top (top=80) scrolls full viewport.
    currentScrollTop = 500;
    window.hoshiPopupGeometry.scrollByViewport(-1, 1);
    assert.equal(currentScrollTop, 100, 'non-pinned summary must not shrink upward page step');
    // Summary below viewport (top=450) does not pin during a 400px downward turn.
    stickyTop = 450;
    detailsBottom = 1600;
    currentScrollTop = 0;
    window.hoshiPopupGeometry.scrollByViewport(1, 1);
    assert.equal(currentScrollTop, 400, 'summary below viewport must not shrink downward page step');
    // Dictionary ending before new viewport top (detailsBottom=200) will not remain pinned at destination.
    stickyTop = 0;
    detailsBottom = 200;
    currentScrollTop = 0;
    window.hoshiPopupGeometry.scrollByViewport(1, 1);
    assert.equal(currentScrollTop, 400, 'dict ending before destination top must not shrink downward page step');
    document.documentElement.clientHeight = 63;
    detailsBottom = 1200;
    stickySummary.getBoundingClientRect = () => ({ top: 0, bottom: 35, height: 35 });
    currentScrollTop = 50;
    window.hoshiPopupGeometry.scrollByViewport(1);
    assert.equal(currentScrollTop, 78, 'even a header taller than 40% must not hide a strip of text');
    window.hoshiPopupGeometry.scrollByViewport(-1);
    assert.equal(currentScrollTop, 50);
    document.documentElement.clientHeight = 400;

    // 2. Monolingual 2-line display, clean searchBlob (no LEAKED_SUMMARY_TOKEN), and real popup-gestures.js isolation.
    const monoNavBtn = descendants(oaldMonoGroup).find(el => hasClass(el, 'sense-nav-btn'));
    dispatchWithCaptureAndBubble(monoNavBtn, 'click');
    const overlay = descendants(body).find(el => hasClass(el, 'sense-nav-overlay'));
    const scrollEl = descendants(overlay).find(el => hasClass(el, 'sense-nav-scroll'));
    const allText = (el) => {
        if (!el) return '';
        if (el.nodeType === 3) return el.textContent || '';
        return (el.textContent || '') + (el.children || []).map(allText).join('');
    };
    const monoRows = descendants(scrollEl).filter(el => hasClass(el, 'sense-nav-row'));
    assert.equal(monoRows.length, 8);
    assert.equal(monoRows[0].dataset.monolingual, 'true');
    assert.equal(allText(descendants(monoRows[0]).find(el => hasClass(el, 'sense-nav-primary'))), 'guideword 1');
    assert.equal(descendants(monoRows[0]).find(el => hasClass(el, 'sense-nav-secondary'))?.textContent, 'concise English meaning number 1');

    // Search for leaked summaryText token -> 0 matches & empty reset button restores all 8.
    const searchInput = descendants(scrollEl).find(el => hasClass(el, 'sense-nav-search-input'));
    searchInput.value = 'leaked_summary_token';
    searchInput.dispatch('input');
    assert.equal(descendants(scrollEl).filter(el => hasClass(el, 'sense-nav-row')).length, 0);
    const resetBtn = descendants(scrollEl).find(el => hasClass(el, 'sense-nav-empty-reset'));
    assert.ok(resetBtn);
    dispatchWithCaptureAndBubble(resetBtn, 'click');
    assert.equal(descendants(scrollEl).filter(el => hasClass(el, 'sense-nav-row')).length, 8);

    // Real popup-gestures.js MUST NOT swipe-dismiss or reduced-motion scroll background while overlay is open.
    const firstRow = descendants(scrollEl).find(el => hasClass(el, 'sense-nav-row'));
    currentScrollTop = 50;
    swipeDismissCount = 0;
    dispatchWithCaptureAndBubble(firstRow, 'pointerdown', { pointerType: 'touch', pointerId: 11, clientX: 20, clientY: 200 });
    dispatchWithCaptureAndBubble(firstRow, 'pointerup', { pointerType: 'touch', pointerId: 11, clientX: 160, clientY: 195 });
    assert.equal(swipeDismissCount, 0, 'horizontal drag inside directory must not dismiss popup');
    dispatchWithCaptureAndBubble(firstRow, 'pointerdown', { pointerType: 'touch', pointerId: 12, clientX: 50, clientY: 220 });
    dispatchWithCaptureAndBubble(firstRow, 'pointerup', { pointerType: 'touch', pointerId: 12, clientX: 50, clientY: 80 });
    dispatchWithCaptureAndBubble(scrollEl, 'wheel', { deltaY: 100 });
    assert.equal(currentScrollTop, 50, 'touch swipe and wheel inside directory must not scroll background popup');
    window.hoshiPopupGeometry.scrollByViewport(1);
    assert.equal(currentScrollTop, 50, 'programmatic paging must also respect the overlay');

    // After closing directory, real popup-gestures.js still works normally on the main popup!
    window.hoshiSenseNavigator.close();
    assert.equal(docListeners.get('keydown').length, 0);
    for (let i = 0; i < 12; i++) {
        dispatchWithCaptureAndBubble(monoNavBtn, 'click');
        assert.equal(docListeners.get('keydown').length, 1);
        window.hoshiSenseNavigator.close();
        assert.equal(docListeners.get('keydown').length, 0);
        assert.equal(descendants(body).filter(el => hasClass(el, 'sense-nav-overlay')).length, 0);
    }
    dispatchWithCaptureAndBubble(oaldMonoGroup, 'pointerdown', { pointerType: 'touch', pointerId: 13, clientX: 20, clientY: 200 });
    dispatchWithCaptureAndBubble(oaldMonoGroup, 'pointerup', { pointerType: 'touch', pointerId: 13, clientX: 160, clientY: 195 });
    assert.equal(swipeDismissCount, 1);

    // 3. Standalone opv-idiom-entry container is classified as idiom (not phr.v.) with badge + Chinese + dedicated English line.
    const opvNavBtn = descendants(opvGroup).find(el => hasClass(el, 'sense-nav-btn'));
    dispatchWithCaptureAndBubble(opvNavBtn, 'click');
    const opvOverlay = descendants(body).find(el => hasClass(el, 'sense-nav-overlay'));
    const opvChips = descendants(opvOverlay).filter(el => hasClass(el, 'sense-nav-chip'));
    assert.deepEqual(opvChips.map(c => c.textContent), ['All 8', 'phr.v. 7', 'idiom 1']);
    const opvRows = descendants(opvOverlay).filter(el => hasClass(el, 'sense-nav-row'));
    assert.equal(descendants(opvRows[7]).find(el => hasClass(el, 'sense-nav-badge'))?.textContent, 'run the gauntlet');
    assert.equal(descendants(opvRows[7]).find(el => hasClass(el, 'sense-nav-secondary'))?.textContent, 'face harsh criticism');
    window.hoshiSenseNavigator.close();

    // 4. Generic 20-sense ol/li dictionary with null partOfSpeech builds all 20 entries cleanly and hides single-group chips.
    const genericNavBtn = descendants(genericGroup).find(el => hasClass(el, 'sense-nav-btn'));
    assert.equal(genericNavBtn?.textContent, '≡ 20');
    dispatchWithCaptureAndBubble(genericNavBtn, 'click');
    const genericOverlay = descendants(body).find(el => hasClass(el, 'sense-nav-overlay'));
    const genericChipsRow = descendants(genericOverlay).find(el => hasClass(el, 'sense-nav-chips'));
    assert.equal(genericChipsRow.hidden, true);
    assert.equal(descendants(genericOverlay).filter(el => hasClass(el, 'sense-nav-row')).length, 20);
    window.hoshiSenseNavigator.close();

    // 5. Nested POS scope sealing: inner mw-entry without mw-fl must NOT inherit outer mw-entry's noun POS
    //    and must respect Kotlin-extracted partOfSpeech ('verb').
    const outerWrapper = document.createElement('div');
    const outerMw = document.createElement('div');
    outerMw.setAttribute('data-sc-class', 'mw-entry');
    const outerFl = document.createElement('span');
    outerFl.setAttribute('data-sc-class', 'mw-fl');
    outerFl.textContent = 'noun';
    const innerMw = document.createElement('div');
    innerMw.setAttribute('data-sc-class', 'mw-entry');
    const innerSense = document.createElement('div');
    innerSense.setAttribute('data-sc-class', 'mw-sense');
    const innerDt = document.createElement('span');
    innerDt.setAttribute('data-sc-class', 'mw-dt');
    innerDt.textContent = ': to act quickly';
    innerSense.appendChild(innerDt);
    innerMw.appendChild(innerSense);
    outerMw.appendChild(outerFl);
    outerMw.appendChild(innerMw);
    outerWrapper.appendChild(outerMw);
    const scopedEntry = window.hoshiSenseNavigator.buildEntry(
        {
            container: innerSense,
            sessionSenseId: 'g0:p0',
            displayIndex: 1,
            partOfSpeech: 'verb',
            summaryText: ': to act quickly',
            definitionTags: 'verb',
        },
        outerWrapper,
    );
    assert.equal(scopedEntry.groupKey, 'verb', 'inner mw-entry without mw-fl must not cross into outer noun scope');
});

function sentenceCase(context, expression, text, hit, titles = [], extra = {}) {
    const words = text.split(' ');
    const entry = { expression, matched: words[hit], ...extra };
    return context.senseSentenceHints(entry, titles.map(phraseTitle => ({ phraseTitle })), { words, hit });
}

test('separable objects, explicit slots and clause edges cannot manufacture a heading', () => {
    const { context } = popupContext();
    for (const [head, text, hit, title] of [
        ['turn', 'turn this off', 0, 'turn off'],
        ['pick', 'pick those up', 0, 'pick sth up'],
        ['turn', 'he turned that off', 1, 'turn sb/sth off'],
        ['take', 'take that book back', 0, 'take back'],
        ['turn', 'turn that red light off', 0, 'turn sth off'],
        ['look', 'we looked up to her', 1, 'look up to somebody'],
        ['get', 'they got rid of it', 1, 'get rid of sth'],
        ['stand', 'he stood up to them', 1, 'stand up to sb'],
    ]) assert.equal(sentenceCase(context, head, text, hit, [title]).phrases.length, 1, text);
    for (const [head, text, hit, title] of [
        ['turn', 'turn left off broadway', 0, 'turn sth off'],
        ['go', 'we go after they finish', 1, 'go after'],
        ['look', 'look for she will come', 0, 'look for'],
        ['take', 'take that he put back', 0, 'take back'],
        ['turn', 'next turn that leads off broadway', 1, 'turn off'],
        ['pick', 'pick it and go up', 0, 'pick sb/sth up'],
        ['turn', 'she turned it off', 1, 'turn it off sth'],
    ]) assert.equal(sentenceCase(context, head, text, hit, [title]).phrases.length, 0, text);
});

test('ambiguous inversion, attributive participles and lexical have do not get POS cues', () => {
    const { context } = popupContext();
    for (const [head, text, hit] of [
        ['fish', 'can fish swim', 1],
        ['light', 'can light travel faster', 1],
        ['work', 'will work ever end', 1],
        ['break', 'they have broken windows', 2],
        ['set', 'we have set menus', 2],
        ['run', 'there is running water', 2],
        ['swim', 'his hobby is swimming', 3],
        ['run', 'the can run', 2],
    ]) assert.equal(sentenceCase(context, head, text, hit).pos, null, text);
});

test('sentence headings require the tapped occurrence, support inflections and favor the longest literal phrase', () => {
    const { context } = popupContext();
    for (const [head, text, hit, title] of [
        ['run', 'she ran into him', 1, 'run into'],
        ['take', 'he took off', 1, 'take off'],
        ['keep', 'he kept up with us', 1, 'keep up with'],
        ['make', 'making up excuses', 0, 'make up'],
        ['run', 'on the run', 2, 'on the run'],
        ['run', 'in the long run', 3, 'in the long run'],
        ['run', 'she runs away from home', 1, 'run (away) from'],
        ['run', 'running from the law', 0, 'run (away) from'],
        ['lose', 'she lost her way', 1, 'lose one’s way'],
        ['make', 'he made himself at home', 1, 'make oneself at home'],
        ['run', 'i ran into a friend', 1, 'run into sb/sth'],
        ['look', 'we looked after him', 1, 'look after somebody'],
        ['pick', 'they picked her up', 1, 'pick (sb) up'],
        ['pick', 'they picked up', 1, 'pick (sb) up'],
        ['turn', 'turn the light off', 0, 'turn off'],
        ['turn', 'turned the red light off', 0, 'turn sth off'],
        ['turn', 'turn the light off', 0, 'turn off something'],
        ['pick', 'picked up the phone', 0, 'pick sth up'],
        ['pick', 'pick him up', 0, 'pick up'],
        ['pick', 'pick him up', 0, 'pick someone up'],
        ['put', 'put it on', 0, 'put somebody/something ↔ on'],
    ]) {
        const result = sentenceCase(context, head, text, hit, ['unrelated word', title]);
        assert.deepEqual(Array.from(result.phrases, p => p.phraseTitle), [title], text + ' → ' + title);
        assert.equal(result.pos, null);
    }
    const kept = sentenceCase(context, 'keep up with', 'we kept up with them', 1,
        ['keep up', 'keep up with', 'keep up with'], { matched: 'Kept up with' });
    assert.deepEqual(Array.from(kept.phrases, p => p.phraseTitle), ['keep up with', 'keep up with']);
    const direct = sentenceCase(context, 'go down', 'prices went down', 1, ['go down'], { matched: 'went down' });
    assert.equal(direct.phrases.length, 1, 'an explicit phrase lookup can confirm a directional heading');
    for (const [head, text, hit, title] of [
        ['run', 'run fast then run into him', 0, 'run into'],
        ['run', 'run into him then run', 4, 'run into'],
        ['pick', 'pick the big red box up', 0, 'pick up'],
        ['pick', 'pick the big red box up', 0, 'pick sb/sth up'],
        ['pick', 'pick very quickly up', 0, 'pick up'],
        ['run', 'they ran', 1, 'run (away)'],
        ['make', 'make it at home', 0, 'make oneself at home'],
        ['lose', 'lose a way', 0, "lose one's way"],
        ['go', 'going to kill', 0, 'go to somebody/something'],
        ['get', 'got a good signal in', 0, 'get in'],
        ['put', 'put it on the table', 0, 'put on'],
        ['put', 'put it on the table', 0, 'put something on'],
        ['stand', 'stood by the window', 0, 'stand by'],
        ['look', 'they looked in the mirror', 1, 'look in'],
        ['keep', 'you can keep it', 2, 'somebody can keep something'],
        ['stand', 'stood up to shake hands', 0, 'stand up to somebody'],
        ['come', 'came at once', 0, 'come at'],
        ['go', 'went up the stairs', 0, 'go up'],
        ['get', 'got about a hundred', 0, 'get about'],
        ['go', 'what was going on', 2, 'go on (with you)'],
        ['look', 'he looked up at her', 1, 'look up'],
        ['take', 'take his eyes off the stage', 0, 'take off'],
        ['come', 'time came for him to go', 1, 'come for somebody'],
        ['get', 'you get a car', 1, 'you get'],
        ['go', 'to go home', 1, 'to go'],
    ]) assert.equal(sentenceCase(context, head, text, hit, [title]).phrases.length, 0, text);
    for (const separator of [',', ';', ':', '.', '!', '?', 'and', 'but', 'or', 'who', 'whom', 'whose', 'which', 'that', 'when', 'because', 'while', 'if']) {
        const result = sentenceCase(context, 'pick', 'pick him ' + separator + ' up', 0, ['pick up', 'pick sb/sth up']);
        assert.equal(result.phrases.length, 0, separator);
    }
});

test('sentence POS suggestion requires a consistent frame, and is silent for weak or missing evidence', () => {
    const { context } = popupContext();
    for (const [head, text, hit, expected] of [
        ['run', 'they can run', 2, 'verb'],
        ['run', 'we want to run', 3, 'verb'],
        ['take', 'she has taken it', 2, 'verb'],
        ['keep', 'he had kept it', 2, 'verb'],
        ['make', 'he was making it', 2, 'verb'],
        ['run', 'she is running', 2, 'verb'],
        ['run', 'for a run', 2, 'noun'],
        ['work', 'their work is done', 1, 'noun'],
        ['run', 'run', 0, null],
        ['run', 'to run', 1, null],
        ['run', 'we object to run', 3, null],
        ['work', 'going to work', 2, null],
        ['run', 'the run time', 1, null],
        ['run', 'the run goes on', 1, null],
        ['light', 'the light blue sky', 1, null],
        ['light', 'her light jacket', 1, null],
        ['run', 'will running work', 1, null],
        ['take', 'he has took', 2, null],
        ['run', 'he has ran', 2, null],
        ['run', 'the can run', 2, null],
        ['run', 'the running water', 1, null],
        ['work', 'i saw her work', 3, null],
        ['run', 'they ran yesterday', 1, null],
    ]) assert.equal(sentenceCase(context, head, text, hit).pos, expected, text);
    const trace = { deinflectionTraceRows: [[{ name: 'irregular past participle' }]] };
    assert.equal(sentenceCase(context, 'fly', 'they have flown', 2, [], trace).pos, 'verb');
    assert.equal(sentenceCase(context, 'fly', 'flown yesterday', 0, [], trace).pos, null);
    trace.deinflectionTraceRows.push([{ name: 'plural' }]);
    assert.equal(sentenceCase(context, 'fly', 'they have flown', 2, [], trace).pos, null);
    const entry = { expression: 'run', matched: 'run', deinflectionTraceRows: [[{ name: 'past' }]] };
    for (const data of [null, {}, { words: ['run'], hit: 0 }, { words: ['can', 'run'], hit: -1 },
        { words: ['can', 'run'], hit: 0 }, { words: ['can', 'jump'], hit: 1 }, { words: ['can', 'run!'], hit: 1 },
        { words: ['run', ...Array(7).fill('up')], hit: 0 }]) {
        const result = context.senseSentenceHints(entry, [], data);
        assert.equal(result.pos, null);
        assert.equal(result.phrases.length, 0);
    }
});

test('headings stay within MW sibling blocks, COBUILD definitions, OPV, Collins and Longman scopes', () => {
    const { context, document } = popupContext();
    function tag(cls, ...children) {
        const node = document.createElement('div');
        node.setAttribute('data-sc-class', cls);
        for (const child of children) node.appendChild(typeof child === 'string' ? document.createTextNode(child) : child);
        return node;
    }
    const entry = (container, partOfSpeech = 'verb') => context.buildSenseNavEntry({ container, partOfSpeech }, null);
    const independent = tag('oald-sense');
    tag('oald-entry', tag('oald-sense', tag('oald-pos', 'noun')), independent);
    assert.equal(entry(independent).groupKey, 'verb', 'a sibling cannot supply the POS');
    const later = tag('mw-sense');
    tag('mw-entry', tag('mw-fl', 'noun'), tag('mw-sense'), tag('mw-fl', 'verb'), later);
    assert.equal(entry(later).groupKey, 'verb', 'respect the active POS, not the first label in the entry');
    const first = tag('mw-sense'), second = tag('mw-sense');
    tag('mw-dro', tag('mw-drp', 'go up'), tag('mw-vg', first), tag('mw-drp', 'go down'), tag('mw-vg', second));
    assert.equal(entry(first).phraseTitle, 'go up');
    assert.equal(entry(second).phraseTitle, 'go down');
    const learner = tag('mw-sense', tag('mw-vi', tag('mw-dre', 'wrong example')));
    tag('mw-dro', tag('mw-dro_line', tag('mw-dre', 'take off')), tag('mw-sblocks', learner));
    assert.equal(entry(learner).phraseTitle, 'take off');
    const phrase = tag('sensecat', tag('defgrp', tag('def', tag('rf', 'on the run'))));
    assert.equal(entry(phrase, 'PHRASE').phraseTitle, 'on the run');
    assert.equal(entry(phrase, 'verb').phraseTitle, '');
    assert.equal(entry(tag('sensecat', tag('idmgrp', tag('idm', 'run for it')))).phraseTitle, 'run for it');
    const opv = tag('opv-sense');
    tag('opv-phrase-entry', tag('opv-phrase-heading', tag('opv-phrase', 'pick sb up')), opv);
    assert.equal(entry(opv).phraseTitle, 'pick sb up');
    const ld = tag('ld-sense', tag('ld-thesref', tag('ld-refhwd', 'wrong redirect')));
    assert.equal(entry(ld).phraseTitle, '');
    tag('ld-entry', tag('ld-head', tag('ld-hwd-wrap', tag('ld-hwd', 'look after'))), ld);
    assert.equal(entry(ld).phraseTitle, 'look after');
});

function hintEntry(expression = 'run') {
    const senses = Array.from({ length: 8 }, (_, i) => ({
        sessionSenseId: 'g0:' + i, nodePath: [i], displayIndex: i + 1, partOfSpeech: i < 4 ? 'verb' : 'noun',
    }));
    const content = JSON.stringify(senses.map((_, i) => ({
        tag: 'div', data: { class: 'oald-sense' }, content: [
            ...(i >= 6 ? [{ tag: 'span', data: { class: 'oald-idiom-title' }, content: '♦ on the run' }] : []),
            { tag: 'span', data: { class: 'oald-eng' }, content: 'meaning ' + i },
        ],
    })));
    return {
        expression, matched: expression, frequencies: [], pitches: [], rules: [],
        glossaries: [{ dictionary: 'OALD', glossaryIndex: 0, definitionTags: 'v', senses, content }],
    };
}

function hintPopup(request, options) {
    const setup = popupContext(options);
    const { context, document } = setup;
    const { window } = context;
    window.hoshiSelection.options = { language: 'en' };
    window.HoshiAndroidPopup = { requestMessage: request };
    window.usesSelectedSense = true;
    window.dictionaryStyles = {};
    const create = document.createElement;
    document.createElement = tag => {
        const node = create(tag);
        Object.defineProperty(node, 'innerHTML', {
            get() { return this.children.map(c => c.textContent || c.innerHTML).join(''); },
            set(value) { if (value === '') this.children = []; },
        });
        return node;
    };
    const all = (node, cls) => descendants(node).filter(el => el.classList?.contains(cls));
    const groups = () => all(setup.entriesContainer, 'glossary-group');
    const controls = cls => all(document.body, 'sense-nav-' + cls);
    const open = async (index = 0) => {
        await flushAsyncWork();
        window.hoshiSenseNavigator.openFor(groups()[index]);
        await flushAsyncWork();
    };
    const click = node => node.dispatch('click', { preventDefault() {}, stopPropagation() {} });
    return { ...setup, window, groups, controls, open, click, all };
}

test('context is lazy and dictionary-local, phrase jumps preserve All, scroll, duplicate previews and both exports', async () => {
    const calls = [];
    const setup = hintPopup((name, body) => {
        calls.push([name, body.rootKey, body.resultKey]);
        return { rootKey: 'root', words: ['on', 'the', 'run'], hit: 2 };
    }, { htmlZoom: '2' });
    const { window, context, groups, controls, click, open, all, document } = setup;
    const entry = hintEntry();
    const other = hintEntry().glossaries[0];
    other.dictionary = 'Different';
    other.glossaryIndex = 1;
    other.content = other.content.replaceAll('on the run', 'in the long run');
    entry.glossaries.push(other);
    window.replacePopupResults(2, [entry, hintEntry()], null, null, false, 'root');
    await flushAsyncWork(16);
    assert.equal(calls.length, 0);
    assert.equal(setup.searchTextContainer.hidden, true);
    assert.equal(window.hoshiSenseNavigator.stateFor(groups()[0]).items, null);
    click(all(groups()[0], 'sense-select-btn')[0]);
    const getExport = () => JSON.stringify(context.ankiGlossaries(0));
    const getPreview = () => JSON.stringify(context.duplicateValuesForEntry(entry, 0));
    const before = getExport(), preview = getPreview();
    assert.match(before, /meaning 0/);
    const duplicates = setup.duplicateCheckMessages.length;
    document.scrollingElement.scrollTop = 80;
    await open();
    assert.deepEqual(calls, [['englishSenseContext', 'root', 'root']]);
    assert.equal(document.scrollingElement.scrollTop, 80);
    assert.equal(controls('context')[0].hidden, false);
    assert.equal(controls('context-label')[0].textContent, 'In this sentence');
    assert.deepEqual(controls('phrase').map(b => b.textContent), ['on the run #7', '#8']);
    assert.equal(controls('chip')[0].getAttribute('aria-pressed'), 'true');
    assert.equal(controls('row').length, 8);
    click(controls('phrase')[1]);
    assert.equal(window.hoshiSenseNavigator.stateFor(groups()[0]).lastViewedSenseId, 'g0:7');
    assert.equal(vm.runInContext('selectedSenses[0].senseId', context), 'g0:0');
    assert.equal(getExport(), before);
    assert.equal(getPreview(), preview);
    assert.equal(setup.duplicateCheckMessages.length, duplicates);
    assert.equal(setup.showNotesMessages.length, 0);
    assert.equal(setup.mineEntryMessages.length, 0);
    await context.showNotesAtIndex(0, 'format-sense');
    assert.equal(JSON.stringify(setup.showNotesMessages[0].values), preview);
    await open(1);
    assert.equal(controls('phrase').length, 0);
    await open(2);
    assert.equal(calls.length, 2);
    assert.equal(controls('phrase').length, 0);
});

test('deferred first entry keeps hints in the scroll area across theme changes and manual filtering', async () => {
    let calls = 0;
    const { window, document, controls, click, open } = hintPopup(() => {
        calls++;
        return { rootKey: 'root', words: ['on', 'the', 'run'], hit: 2 };
    }, { htmlZoom: '2', getEntry: () => hintEntry() });
    window.innerWidth = 100;
    window.innerHeight = 63;
    const css = fs.readFileSync(new URL('popup.css', popupSourceUrl), 'utf8');
    const tiny = css.slice(css.indexOf('@media (max-height: 140px), (max-width: 180px)'));
    assert.match(tiny, /summary\.dict-label\s*\{[^}]*zoom:\s*var\(--hoshi-sense-nav-unzoom/);
    assert.match(tiny, /\.sense-nav-btn\s*\{[^}]*max-width:\s*100%/);
    window.replacePopupResults(1, [], null, null, false, 'root');
    await flushAsyncWork();
    assert.equal(calls, 0);
    await open();
    const banner = controls('context')[0];
    const scroll = controls('scroll')[0];
    assert.equal(banner.parentElement, scroll);
    assert.ok(scroll.children.indexOf(banner) < scroll.children.indexOf(controls('chips')[0]));
    for (const [darkMode, eInkMode] of [[true, false], [false, true], [false, false]]) {
        window.setHoshiPopupTheme({ darkMode, eInkMode });
        assert.equal(document.documentElement.dataset.hoshiEinkMode, String(eInkMode));
        assert.equal(controls('context')[0], banner);
        assert.equal(banner.hidden, false);
        assert.equal(controls('row').length, 8);
    }
    click(controls('chip').find(button => button.dataset.group === 'verb'));
    assert.equal(banner.hidden, true);
    click(controls('chip')[0]);
    assert.equal(banner.hidden, false);
    assert.equal(calls, 1);
});

test('a long phrasal entry starts compact and exposes every sense on demand', async () => {
    const { window, controls, open, click, groups } = hintPopup(
        () => ({ rootKey: 'r', words: ['on', 'the', 'run'], hit: 2 }),
    );
    const entry = hintEntry();
    const item = entry.glossaries[0];
    const nodes = JSON.parse(item.content);
    item.content = JSON.stringify(nodes.map(() => nodes[7]));
    window.replacePopupResults(1, [entry], null, null, false, 'r');
    await open();
    assert.equal(controls('phrase')[3].textContent, '+5');
    click(controls('phrase')[3]);
    assert.equal(controls('phrase').length, 8);
    click(controls('phrase')[7]);
    assert.equal(window.hoshiSenseNavigator.stateFor(groups()[0]).lastViewedSenseId, 'g0:7');
});

test('suggestion is a chip cue only and vanishes with a bare, mismatched or non-English lookup', async () => {
    let reply = { rootKey: 'r', words: ['can', 'run'], hit: 1 };
    const { window, controls, open, click, context } = hintPopup(() => reply);
    window.replacePopupResults(1, [hintEntry()], null, null, false, 'r');
    await open();
    const suggested = controls('chip').filter(b => b.dataset.suggested);
    assert.equal(suggested.length, 1);
    assert.equal(suggested[0].dataset.group, 'verb');
    assert.equal(suggested[0].getAttribute('aria-pressed'), 'false');
    assert.match(suggested[0].getAttribute('aria-label'), /Suggested by sentence/);
    assert.equal(controls('row').length, 8);
    assert.equal(vm.runInContext('selectedSenses[0]', context), undefined);
    click(suggested[0]);
    assert.equal(controls('row').length, 4);
    for (const value of [null, { rootKey: 'other', words: ['can', 'run'], hit: 1 },
        { rootKey: 'r', words: ['can', 'jump'], hit: 1 }, { rootKey: 'r', words: ['run'], hit: 0 }]) {
        reply = value;
        window.replacePopupResults(1, [hintEntry()], null, null, false, 'r');
        await open();
        assert.ok(controls('chip').every(b => !b.dataset.suggested));
        assert.equal(controls('context')[0].hidden, true);
        assert.equal(controls('row').length, 8);
    }
    window.hoshiSelection.options.language = 'ja';
    reply = { rootKey: 'r', words: ['can', 'run'], hit: 1 };
    await open();
    assert.ok(controls('chip').every(b => !b.dataset.suggested));
});

test('only the original root requests hints through back/forward, same-headword redirects and kanji', async () => {
    const requests = [];
    let finish;
    const { context, window, controls, open } = hintPopup((name, body) => {
        requests.push([body.rootKey, body.resultKey]);
        return { rootKey: 'r', words: ['on', 'the', 'run'], hit: 2 };
    }, { lookupRedirect: () => new Promise(resolve => { finish = resolve; }) });
    window.replacePopupResults(1, [hintEntry()], null, null, false, 'r');
    const redirect = context.lookupRedirect('run', result => context.redirect(1, 0, null, result.firstEntry, result.resultKey));
    await open();
    assert.equal(requests.length, 0, 'no hint while a redirect is outstanding');
    finish(redirectReply(hintEntry(), 'next'));
    await redirect;
    await open();
    assert.equal(requests.length, 0);
    assert.equal(controls('phrase').length, 0);
    window.navigateBack();
    await open();
    assert.equal(window.hoshiSenseNavigator.resultKey(), 'next', 'scroll state always identifies the native result');
    assert.deepEqual(requests, [['r', 'next']]);
    assert.equal(controls('phrase').length, 2);
    window.navigateForward();
    await open();
    assert.equal(controls('phrase').length, 0);
    assert.equal(requests.length, 1);
    window.navigateBack();
    context.redirectKanji({ character: '星', entries: [] });
    assert.equal(context.snapshot().senseRootKey, null);
    window.navigateBack();
    await open();
    assert.equal(controls('phrase').length, 2);
    window.navigateForward();
    assert.equal(context.snapshot().senseRootKey, null);
    window.resetPopupResults();
    assert.equal(context.snapshot().senseRootKey, null);
    window.navigateBack();
    assert.equal(window.entryCount, 0);
});

test('term keys and pending term moves cannot scroll behind a directory', async () => {
    const { context, window, open } = hintPopup(() => null);
    window.replacePopupResults(2, [hintEntry(), hintEntry('other')], null, null, false, 'r');
    const moves = [];
    context.recordMove = direction => moves.push(direction);
    vm.runInContext('popupTermNavigator.navigate = recordMove', context);
    await open();
    window.navigatePopupTerm('next');
    assert.deepEqual(moves, []);
    window.hoshiSenseNavigator.close();
    window.navigatePopupTerm('next');
    assert.deepEqual(moves, ['next']);
});

test('a redirect with unchanged scroll offset reports the new result key without a DOM scroll event', () => {
    const { context, window, document } = hintPopup(() => null);
    const reports = [];
    window.replacePopupResults(1, [hintEntry()], 'run into town', 0, false, 'root');
    document.scrollingElement.scrollTop = 30;
    window.hoshiPostPopupScrollState = () => reports.push([window.hoshiSenseNavigator.resultKey(), document.scrollingElement.scrollTop]);
    context.redirect(1, 30, null, hintEntry('town'), 'town');
    assert.deepEqual(reports.at(-1), ['town', 30]);
    reports.length = 0;
    window.navigateBack();
    assert.deepEqual(reports.at(-1), ['town', 30]);
});

test('a detached summary long press cannot select a glossary on replacement or history restore', async () => {
    const { context, window, groups, all } = hintPopup(() => null);
    window.replacePopupResults(1, [hintEntry()], null, null, false, 'root');
    await flushAsyncWork();
    let finish;
    context.setTimeout = callback => { finish = callback; };
    const summary = all(groups()[0], 'dict-label')[0];
    summary.dispatch('pointerdown');
    context.redirect(1, 0, null, hintEntry('jump'), 'next');
    finish();
    assert.equal(vm.runInContext('selectedDictionaries[0]', context), undefined);
    window.navigateBack();
    assert.equal(vm.runInContext('selectedDictionaries[0]', context), undefined);
});

test('pending kanji and failed term redirects suspend hints without losing the original result', async () => {
    let resolveKanji;
    const { context, window, open, controls } = hintPopup(
        () => ({ rootKey: 'r', words: ['on', 'the', 'run'], hit: 2 }),
        { kanjiResult: () => new Promise(resolve => { resolveKanji = resolve; }) },
    );
    window.replacePopupResults(1, [hintEntry()], null, null, false, 'r');
    await open();
    const target = new FakeElement(['.kanji-char']);
    target.textContent = '星';
    context.handlePopupTap(target, 0, 0);
    assert.equal(window.hoshiSenseNavigator.isOpen(), false);
    await open();
    assert.equal(controls('phrase').length, 0);
    resolveKanji(null);
    await flushAsyncWork();
    await open();
    assert.equal(controls('phrase').length, 2);
    await context.lookupRedirect('unlisted', () => assert.fail('no term result'));
    await open();
    assert.equal(controls('phrase').length, 2);
});

test('late bridge replies cannot decorate detached or superseded directories', async () => {
    for (const action of ['replace', 'reset', 'redirect', 'kanji', 'reopen']) {
        const replies = [];
        const { context, window, controls, open } = hintPopup(() => new Promise(resolve => replies.push(resolve)));
        window.replacePopupResults(1, [hintEntry()], null, null, false, 'r');
        await open();
        const previous = controls('context')[0];
        if (action === 'replace') window.replacePopupResults(1, [hintEntry()], null, null, false, 'new');
        if (action === 'reset') window.resetPopupResults();
        if (action === 'redirect') context.redirect(1, 0, null, hintEntry('jump'), 'latest');
        if (action === 'kanji') context.redirectKanji({ character: '星', entries: [] });
        if (action !== 'kanji' && action !== 'reset') await open();
        replies[0]({ rootKey: 'r', words: ['on', 'the', 'run'], hit: 2 });
        await flushAsyncWork();
        assert.equal(previous.children.length, 0, action);
        assert.equal(controls('phrase').length, 0, action);
    }
});
