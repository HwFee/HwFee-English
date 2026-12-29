import { performance } from 'node:perf_hooks';
import { JSDOM } from 'jsdom';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const day = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date());
const READ_DIR = pathToFileURL(path.resolve(process.env.BENCH_READ_DIR || 'web/read') + path.sep).href;

const HEADWORDS = 5000;
const ONSETS = ['b', 'c', 'd', 'f', 'g', 'h', 'j', 'k', 'l', 'm', 'n', 'p', 'r', 's', 't', 'v', 'w', 'z', 'br', 'cl', 'st', 'tr', 'pl', 'gr', 'sh', 'ch'];
const NUCLEI = ['a', 'e', 'i', 'o', 'u', 'ai', 'ea', 'ou', 'ie', 'au'];
const CODAS = ['', 'n', 'r', 'l', 's', 't', 'm', 'd'];
function letters(index) {
  // Pure-letter syllable words (a-z only) so WORD_RE keeps each token intact.
  const c1 = index % 3 + 1, c2 = Math.floor(index / 3) % 5, c3 = Math.floor(index / 15) % 4;
  void c1;
  const syllable = ONSETS[Math.floor(index / 10) % ONSETS.length] + NUCLEI[index % NUCLEI.length];
  const tail = ONSETS[(Math.floor(index / 40) + c2) % ONSETS.length] + NUCLEI[(index + c3) % NUCLEI.length] + CODAS[Math.floor(index / 200) % CODAS.length];
  return (syllable + tail + index.toString(36).replace(/[0-9]/g, ch => 'abcdefghijklmnopqrstuvwxyz'[Number(ch)])).slice(0, 14);
}
const capitalize = (word) => word.charAt(0).toUpperCase() + word.slice(1);

const VOCAB_ITEMS = Array.from({ length: HEADWORDS }, (_, i) => ({
  vocab: letters(i),
  categories: (i % 4) + 1,
  variants: [`${letters(i)}s`, `${letters(i)}d`, `${letters(i)}g`],
}));
VOCAB_ITEMS.push({ vocab: "reader’s", categories: 3, variants: ["oxygen-starved"] });

function makeArticleText(paragraphs = 50, wordsPerParagraph = 160) {
  const out = [];
  for (let p = 0; p < paragraphs; p++) {
    const words = [];
    for (let w = 0; w < wordsPerParagraph; w++) {
      const index = (p * wordsPerParagraph + w) % (HEADWORDS * 4);
      const kind = index % 4;
      const n = Math.floor(index / 4);
      const stem = letters(n);
      words.push(kind === 0 ? stem : kind === 1 ? `${stem}s` : kind === 2 ? capitalize(stem) : 'commonword');
    }
    out.push(words.join(' ') + '.');
  }
  return out;
}

async function benchmarkHighlights() {
  const dom = new JSDOM('<article id="article"></article>', { url: 'https://localhost/read/', pretendToBeVisual: true });
  const w = dom.window;
  globalThis.window = w;
  globalThis.document = w.document;
  globalThis.localStorage = w.localStorage;
  globalThis.CustomEvent = w.CustomEvent;
  globalThis.getComputedStyle = w.getComputedStyle.bind(w);
  globalThis.IntersectionObserver = undefined;

  const feed = { total: VOCAB_ITEMS.length, vocabs: VOCAB_ITEMS, covered_categories: 15, date: day() };
  w.Capacitor = { Plugins: { Shanbay: { request: async ({ path }) => {
    if (path.includes('user_vocabs')) {
      const page = Number(/[?&]page=(\d+)/.exec(path)?.[1] || 1);
      const vocabs = VOCAB_ITEMS.slice((page - 1) * 1000, page * 1000);
      return { body: JSON.stringify({ ...feed, total: VOCAB_ITEMS.length, vocabs }) };
    }
    if (path.includes('words?')) return { body: JSON.stringify({ total: 100, objects: [] }) };
    if (path.includes('current')) return { body: JSON.stringify({ materialbook_id: 'b1' }) };
    if (path.includes('simple_learned')) return { body: JSON.stringify({ total: 50, vocabs: [{ categories: 4 }] }) };
    return { body: JSON.stringify({ total: 100, vocabs: [{ categories: 1 }] }) };
  } } } };

  const api = await import(`${READ_DIR}gestures.mjs?bench=${Date.now()}`);
  const root = document.getElementById('article');
  const paragraphs = makeArticleText(50, 160);
  for (const text of paragraphs) {
    const div = document.createElement('div');
    div.className = 'para';
    const p = document.createElement('p');
    p.textContent = text;
    div.append(p);
    root.append(div);
  }

  await api.loadHighlightVocab({ force: true });
  // Warm up JIT on a throwaway tree so timings reflect steady state, not first-parse compilation.
  const makeBlocks = (texts) => {
    const box = document.createElement('div');
    for (const text of texts) {
      const div = document.createElement('div');
      div.className = 'para';
      const p = document.createElement('p');
      p.textContent = text;
      div.append(p);
      box.append(div);
    }
    return box;
  };
  api.decorate(makeBlocks(paragraphs.slice(0, 5)));
  api.decorate(root);
  const decorateSamples = [];
  for (let s = 0; s < 5; s++) {
    const empty = makeBlocks(paragraphs);
    const t0 = performance.now();
    api.decorate(empty);
    decorateSamples.push(performance.now() - t0);
  }
  decorateSamples.sort((a, b) => a - b);
  const decorateMedianMs = decorateSamples[2];
  api.decorate(root);

  const proto = w.DOMTokenList.prototype;
  const origToggle = proto.toggle;
  let toggles = 0;
  proto.toggle = function (...args) { toggles++; return origToggle.apply(this, args); };
  const origNormalize = String.prototype.normalize;
  let normalizes = 0;
  String.prototype.normalize = function (...args) { normalizes++; return origNormalize.apply(this, args); };

  const daily = [{ word: letters(0) }, { word: letters(5) }];
  for (let i = 0; i < 3; i++) api.setTodayVocabulary(daily, day());
  toggles = 0; normalizes = 0;
  const t1 = performance.now();
  for (let i = 0; i < 10; i++) api.setTodayVocabulary(daily, day());
  const repeatHighlightMs = performance.now() - t1;
  const repeatToggles = toggles;
  const repeatNormalizes = normalizes;

  toggles = 0; normalizes = 0;
  const t2 = performance.now();
  api.setHighlightCategories(['today']);
  const categorySwitchMs = performance.now() - t2;
  const categoryToggles = toggles;
  const categoryNormalizes = normalizes;

  proto.toggle = origToggle;
  String.prototype.normalize = origNormalize;

  // Re-applying a freshly read cached vocabulary over the same article forces the full diff pass.
  proto.toggle = function (...args) { toggles++; return origToggle.apply(this, args); };
  String.prototype.normalize = function (...args) { normalizes++; return origNormalize.apply(this, args); };
  toggles = 0; normalizes = 0;
  const cachedPassSamples = [];
  const cachedToggleSamples = [];
  const cachedNormalizeSamples = [];
  for (let s = 0; s < 5; s++) {
    toggles = 0; normalizes = 0;
    const t1 = performance.now();
    for (let i = 0; i < 10; i++) await api.loadHighlightVocab();
    cachedPassSamples.push(performance.now() - t1);
    cachedToggleSamples.push(toggles);
    cachedNormalizeSamples.push(normalizes);
  }
  cachedPassSamples.sort((a, b) => a - b);
  proto.toggle = origToggle;
  String.prototype.normalize = origNormalize;

  dom.window.close();
  return { decorateMedianMs, repeatHighlightMs, repeatToggles, repeatNormalizes,
    categorySwitchMs, categoryToggles, categoryNormalizes,
    cachedLoadReapply10xMedianMs: cachedPassSamples[2],
    cachedLoadReapplyTogglesPer10x: Math.max(...cachedToggleSamples),
    cachedLoadReapplyNormalizesPer10x: Math.max(...cachedNormalizeSamples) };
}

async function benchmarkVocabCache() {
  const storage = new Map();
  globalThis.localStorage = {
    getItem: (k) => storage.get(k) ?? null,
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k),
    get length() { return storage.size; },
    key: (i) => [...storage.keys()][i] ?? null,
  };
  globalThis.document = { dispatchEvent() {} };
  globalThis.CustomEvent = class { constructor(type, init) { this.type = type; this.detail = init?.detail; } };
  globalThis.window = { top: { Capacitor: { Plugins: { Shanbay: {
    request: async () => ({ body: JSON.stringify({ total: 0, objects: [] }) }),
  } } } } };
  const entries = [];
  const families = [];
  for (let i = 0; i < 15000; i++) {
    entries.push([`word${i}`, (i % 4) + 1], [`word${i}s`, (i % 4) + 1]);
    families.push([`word${i}`, `word${i}s`]);
  }
  storage.set('hwfee:vocab', JSON.stringify({ at: Date.now() - 10000, entries, families,
    counts: { today: 10, wordbook: 20, learned: 30, unlearned: 40 }, countsAt: Date.now(), countsVersion: 2 }));
  const api = await import(`${READ_DIR}gestures.mjs?cachebench=${Date.now()}`);
  await api.loadHighlightVocab();
  const origParse = JSON.parse;
  const origNormalize = String.prototype.normalize;
  let parses = 0, normalizes = 0;
  JSON.parse = function (...args) { parses++; return origParse.apply(this, args); };
  String.prototype.normalize = function (...args) { normalizes++; return origNormalize.apply(this, args); };
  const t0 = performance.now();
  for (let i = 0; i < 20; i++) await api.loadHighlightVocab();
  const elapsedMs = performance.now() - t0;
  JSON.parse = origParse;
  String.prototype.normalize = origNormalize;
  return { cacheEntries: 30000, iterations: 20, elapsedMs, jsonParses: parses, normalizes };
}

async function benchmarkBridgeHome() {
  const dom = new JSDOM('', { url: 'https://localhost/read/' });
  const w = dom.window;
  globalThis.window = { top: { Capacitor: { Plugins: { Shanbay: {
    hasCookie: async () => ({ has: true }),
    request: async () => ({ body: '{}' }),
  } } } } };
  globalThis.localStorage = w.localStorage;
  for (let i = 0; i < 60; i++) {
    const realDate = new Date(Date.now() - i * 86400000).toISOString().slice(0, 10);
    const article = { date: realDate, title: `Title ${i}`, subtitle: 'sub',
      paragraphs: makeArticleText(30, 100), source: 'https://web.shanbay.com/reading/web-news/articles/a' + i };
    w.localStorage.setItem('hwfee:article:' + realDate, JSON.stringify(article));
  }
  w.localStorage.setItem('hwfee:reader:last-successful', JSON.stringify({
    today: { date: day(), book: 'CET4', status: { date: day() } },
    article: { date: day(), title: 'Today', subtitle: '', paragraphs: makeArticleText(30, 100) },
  }));
  const bridge = await import(`${READ_DIR}bridge.mjs?homebench=${Date.now()}`);
  bridge.cachedArticles(10);
  bridge.cachedState();
  const origParse = JSON.parse;
  let parses = 0;
  JSON.parse = function (...args) { parses++; return origParse.apply(this, args); };
  const t0 = performance.now();
  for (let i = 0; i < 20; i++) {
    bridge.cachedArticles(10);
    bridge.cachedState();
  }
  const elapsedMs = performance.now() - t0;
  JSON.parse = origParse;
  w.close();
  return { cachedArticlesSeeded: 60, topRequested: 10, iterations: 20, elapsedMs, jsonParses: parses };
}

async function benchmarkPretranslation() {
  const store = new Map();
  globalThis.localStorage = { getItem: k => store.get(k) ?? null, setItem: (k, v) => store.set(k, String(v)), removeItem: k => store.delete(k) };
  const groups = makeArticleText(40, 120).map(text => [text.slice(0, -1), 'Continued here.']);
  const article = {
    date: day(), source: 'https://example.test/a',
    paragraphs: groups.map(g => g.join(' ')),
    sentenceGroups: groups,
  };
  globalThis.window = { top: { Capacitor: { Plugins: { Llm: {
    getConfig: async () => ({ has: true, autoTranslate: true, baseUrl: 'https://llm.invalid', model: 'm' }),
    pretranslate: async ({ sentences }) => ({ total: sentences.length, completed: sentences.length, expiresAt: Date.now() + 86400000, stopped: false }),
  } } } }, hwfeePretranslationStatus() {} };
  const mod = await import(`${READ_DIR}pretranslation.mjs?ptbench=${Date.now()}`);
  await mod.prepareTranslation(article, { now: Date.now() });
  const origStringify = JSON.stringify;
  let stringifyChars = 0, stringifyCalls = 0;
  JSON.stringify = function (...args) {
    const out = origStringify.apply(this, args);
    stringifyCalls++;
    stringifyChars += out?.length || 0;
    return out;
  };
  const t0 = performance.now();
  for (let i = 0; i < 50; i++) await mod.prepareTranslation(article, { now: Date.now() });
  const elapsedMs = performance.now() - t0;
  JSON.stringify = origStringify;
  return { sentences: groups.length * 2, completedChecks: 50, elapsedMs, stringifyCalls, stringifyChars };
}

async function benchmarkPopover() {
  const dom = new JSDOM('<span id="anchor">Birds fly.</span>', { url: 'https://localhost', pretendToBeVisual: true });
  const w = dom.window;
  globalThis.window = w;
  globalThis.document = w.document;
  globalThis.getComputedStyle = w.getComputedStyle.bind(w);
  globalThis.IntersectionObserver = undefined;
  Object.defineProperty(w, 'innerHeight', { value: 844 });
  Object.defineProperty(w.HTMLElement.prototype, 'offsetHeight', { get: () => 120 });
  Object.defineProperty(w.HTMLElement.prototype, 'offsetWidth', { get: () => 300 });
  const anchor = w.document.getElementById('anchor');
  anchor.getClientRects = () => [{ left: 20, right: 180, top: 140, bottom: 165 }];
  anchor.getBoundingClientRect = () => anchor.getClientRects()[0];

  const mod = await import(`${READ_DIR}popover.mjs?popbench=${Date.now()}`);
  const pop = mod.openPopover({ anchor });
  const content = w.document.createElement('div');
  const label = w.document.createElement('p');
  content.append(label);
  pop.setBody(content);

  let replaceCalls = 0;
  const popBody = pop.body;
  const origReplace = popBody.replaceChildren.bind(popBody);
  popBody.replaceChildren = (...args) => { replaceCalls++; return origReplace(...args); };

  const styleProto = Object.getPrototypeOf(pop.el.style);
  const props = ['maxWidth', 'maxHeight', 'visibility', 'left', 'top'];
  const descs = new Map();
  let styleWrites = 0;
  for (const prop of props) {
    const d = Object.getOwnPropertyDescriptor(styleProto, prop);
    if (!d?.set) continue;
    descs.set(prop, d);
    Object.defineProperty(styleProto, prop, {
      configurable: true, enumerable: d.enumerable,
      get: d.get, set(value) { styleWrites++; return d.set.call(this, value); },
    });
  }
  const cssTextDesc = Object.getOwnPropertyDescriptor(styleProto, 'cssText');
  let cssTextWrites = 0;
  Object.defineProperty(styleProto, 'cssText', {
    configurable: true, enumerable: cssTextDesc.enumerable,
    get: cssTextDesc.get, set(value) { cssTextWrites++; return cssTextDesc.set.call(this, value); },
  });

  const t0 = performance.now();
  for (let i = 0; i < 20; i++) {
    label.textContent = `Result update ${i}`;
    pop.setBody(content);
  }
  const elapsedMs = performance.now() - t0;
  for (const [prop, d] of descs) Object.defineProperty(styleProto, prop, d);
  Object.defineProperty(styleProto, 'cssText', cssTextDesc);
  mod.closePopover();
  dom.window.close();
  return { updates: 20, bodyReplaceChildrenCalls: replaceCalls, individualStyleWrites: styleWrites,
    cssTextWrites, elapsedMs };
}

const result = {
  environment: 'Node ' + process.version + ' + jsdom (CPU/DOM/serialization counts; no native layout engine)',
  highlights: await benchmarkHighlights(),
  vocabCache: await benchmarkVocabCache(),
  bridgeHome: await benchmarkBridgeHome(),
  pretranslation: await benchmarkPretranslation(),
  popover: await benchmarkPopover(),
};
console.log(JSON.stringify(result, null, 2));
