import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';

const day = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date());
const VOCAB_KEY = 'hwfee:vocab';

async function highlightFixture(t, { entries, text }) {
  const dom = new JSDOM('<article id="article"><div class="para"><p></p></div></article>',
    { url: 'https://localhost/read/', pretendToBeVisual: true });
  const w = dom.window;
  w.document.querySelector('p').textContent = text;
  Object.assign(globalThis, {
    window: w, document: w.document, localStorage: w.localStorage,
    CustomEvent: w.CustomEvent, getComputedStyle: w.getComputedStyle.bind(w), IntersectionObserver: undefined,
  });
  const state = { feedCalls: 0, vocabs: entries, events: 0 };
  w.document.addEventListener('hwfee:vocab', () => { state.events++; });
  w.Capacitor = { Plugins: { Shanbay: { request: async ({ path }) => {
    if (path.includes('user_vocabs')) {
      state.feedCalls++;
      return { body: JSON.stringify({ total: entries.length, vocabs: entries, covered_categories: 15, date: day() }) };
    }
    return { body: JSON.stringify({ total: 0, objects: [], vocabs: [] }) };
  } } } };
  const api = await import(`../web/read/gestures.mjs?perf=${Date.now()}-${Math.random()}`);
  const root = w.document.getElementById('article');
  t.after(() => w.close());
  return { w, root, api, state, words: () => [...root.querySelectorAll('.w')].map(el => el.className) };
}

test('unchanged highlight triggers skip DOM class writes and vocabulary normalization, still publishing vocab events', async (t) => {
  const f = await highlightFixture(t, {
    entries: [{ vocab: 'bird', categories: 2, variants: ['birds'] }, { vocab: 'tree', categories: 1 }],
    text: "Birds tree wing oxygen‑starved reader’s.",
  });
  await f.api.loadHighlightVocab({ force: true });
  f.api.setTodayVocabulary([{ word: 'tree' }], day());
  f.api.decorate(f.root);

  assert.ok(f.root.querySelectorAll('.w.hl-wordbook').length > 0, 'fixture actually highlights words');
  const proto = f.w.DOMTokenList.prototype;
  const origToggle = proto.toggle;
  const origNormalize = String.prototype.normalize;
  let toggles = 0, normalizes = 0;
  proto.toggle = function (...args) { toggles++; return origToggle.apply(this, args); };
  String.prototype.normalize = function (...args) { normalizes++; return origNormalize.apply(this, args); };
  try {
    const eventsBefore = f.state.events;
    for (let i = 0; i < 20; i++) {
      f.api.setTodayVocabulary([{ word: 'tree' }], day());
      await f.api.loadHighlightVocab();
    }
    assert.equal(toggles, 0, 're-applying unchanged vocabulary performs zero classList.toggle calls');
    assert.equal(normalizes, 0, 're-applying unchanged vocabulary performs zero NFC normalization calls');
    assert.equal(f.state.events - eventsBefore, 40,
      'each of the 20 setTodayVocabulary and 20 loadHighlightVocab calls still publishes hwfee:vocab once');
  } finally {
    proto.toggle = origToggle;
    String.prototype.normalize = origNormalize;
  }
});

test('category filtering toggles only the classes that actually change', async (t) => {
  const f = await highlightFixture(t, {
    entries: [{ vocab: 'bird', categories: 2, variants: ['birds'] }, { vocab: 'tree', categories: 1 }],
    text: 'Birds tree wing.',
  });
  f.api.setTodayVocabulary([], day());
  await f.api.loadHighlightVocab({ force: true });
  f.api.decorate(f.root);
  assert.deepEqual(f.words(), ['w is-known hl-wordbook', 'w is-known hl-today', 'w']);

  const proto = f.w.DOMTokenList.prototype;
  const origToggle = proto.toggle;
  const calls = [];
  proto.toggle = function (token, force) { calls.push([this.ownerElement?.className, token, force]); return origToggle.call(this, token, force); };
  try {
    f.api.setHighlightCategories(['today']);
  } finally {
    proto.toggle = origToggle;
  }
  assert.equal(calls.length, 1, 'only the single hl-wordbook class on Birds changes');
  assert.deepEqual(f.words(), ['w is-known', 'w is-known hl-today', 'w']);
});

test('memoized vocabulary cache respects exact TTL expiry and external storage rewrites', async (t) => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.parse('2026-11-12T10:00:00+08:00') });
  const ttlMs = 6 * 60 * 60 * 1000;
  const seed = (at, word = 'alpha') => localStorage.setItem(VOCAB_KEY, JSON.stringify({
    at, entries: [[word, 2]], families: [[word]], counts: { today: 1, wordbook: 1, learned: 0, unlearned: 0 },
    countsAt: at, countsVersion: 2,
  }));
  seed(Date.now() - ttlMs + 1000, 'early');
  const f = await highlightFixture(t, {
    entries: [{ vocab: 'late', categories: 2 }],
    text: 'Early late.',
  });
  f.api.decorate(f.root);
  localStorage.setItem(VOCAB_KEY, JSON.stringify({
    at: Date.now() - ttlMs + 1000, entries: [['early', 2]],
  }));
  await f.api.loadHighlightVocab();
  assert.equal(f.state.feedCalls, 0, 'fresh cache is served from memory');

  t.mock.timers.tick(2000);
  await f.api.loadHighlightVocab();
  assert.equal(f.state.feedCalls, 1, 'cache past its 6-hour TTL is refetched even though raw string is unchanged');

  const custom = JSON.stringify({ at: Date.now(), entries: [['external', 2]] });
  localStorage.setItem(VOCAB_KEY, custom);
  await f.api.loadHighlightVocab();
  assert.equal(f.state.feedCalls, 1);
  assert.ok(f.root.querySelectorAll('.w')[0].classList.contains('hl-wordbook') === false);
});

test('bridge cachedArticles limit, date order and memo invalidation stay exact under external writes', async () => {
  const dom = new JSDOM('', { url: 'https://localhost/read/' });
  const storage = dom.window.localStorage;
  globalThis.window = { top: { Capacitor: { Plugins: { Shanbay: {} } } } };
  globalThis.localStorage = storage;
  const today = day();
  const dates = [];
  for (let i = 0; i < 15; i++) {
    const date = new Date(Date.parse(today + 'T00:00:00Z') - i * 86400000).toISOString().slice(0, 10);
    dates.push(date);
    storage.setItem('hwfee:article:' + date, JSON.stringify({
      date, title: `Title ${i}`, subtitle: '', paragraphs: ['One two three.'],
    }));
  }
  const bridge = await import(`../web/read/bridge.mjs?perf=${Date.now()}`);
  assert.equal(bridge.cachedArticles().length, 15, 'default returns the full archive');
  const top = bridge.cachedArticles(10);
  assert.equal(top.length, 10);
  assert.equal(top[0].date, dates[0]);
  assert.equal(top[9].date, dates[9]);

  const origParse = JSON.parse;
  let parses = 0;
  JSON.parse = function (...args) { parses++; return origParse.apply(this, args); };
  try {
    for (let i = 0; i < 10; i++) bridge.cachedArticles(10);
    assert.equal(parses, 0, 'unchanged archive strings are never re-parsed');
  } finally { JSON.parse = origParse; }

  const key = 'hwfee:article:' + dates[0];
  const replacement = { date: dates[0], title: 'External edit', subtitle: '', paragraphs: ['Four five.'] };
  storage.setItem(key, JSON.stringify(replacement));
  const updated = bridge.cachedArticles(10);
  assert.equal(updated[0].title, 'External edit');
  assert.equal(updated[0].words, 2);
  dom.window.close();
});

test('articleSentences memoization invalidates when paragraphs or sentenceGroups references change', async () => {
  globalThis.window = { top: {} };
  const mod = await import(`../web/read/pretranslation.mjs?perf=${Date.now()}`);
  const article = { date: '2026-11-12', source: 'https://example.test', paragraphs: ['One. Two.'] };
  assert.deepEqual(mod.articleSentences(article), ['One.', 'Two.']);
  article.paragraphs = ['Three. Four.', 'Five.'];
  assert.deepEqual(mod.articleSentences(article), ['Three.', 'Four.', 'Five.'], 'replaced paragraphs array is re-segmented');
  article.sentenceGroups = [['Three.', 'Four.'], ['Five.']];
  assert.deepEqual(mod.articleSentences(article, 1), ['Five.', 'Three.', 'Four.'], 'rotated start paragraph uses fresh groups');
});

test('reading progress memo still observes external localStorage updates and prunes expired entries', async () => {
  const store = new Map();
  globalThis.localStorage = {
    getItem: k => store.get(k) ?? null, setItem: (k, v) => store.set(k, String(v)), removeItem: k => store.delete(k),
  };
  const rs = await import(`../web/read/reading-state.mjs?perf=${Date.now()}`);
  rs.setProgress('2026-11-12', { ratio: 0.3, para: 1, offset: 0.1 });
  assert.equal(rs.getProgress('2026-11-12').ratio, 0.3);
  store.set('hwfee:read:progress', JSON.stringify({
    '2026-11-12': { state: 'read', ratio: 1, para: 0, offset: 0, at: Date.now() },
    '2020-01-01': { state: 'reading', ratio: 0.5, para: 1, offset: 0.5, at: Date.now() - 90 * 86400000 },
  }));
  assert.equal(rs.getProgress('2026-11-12').state, 'read');
  assert.equal(rs.getProgress('2020-01-01'), null);
});
