import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';

const todayDate = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date());
const shiftDay = (days) => new Date(Date.parse(todayDate() + 'T00:00:00Z') + days * 86400000).toISOString().slice(0, 10);

test('bridge prunes stale articles from storage and never serves stale or invalid memo entries', async () => {
  const store = new Map();
  globalThis.localStorage = {
    get length() { return store.size; },
    key: (i) => [...store.keys()][i] ?? null,
    getItem: (k) => store.get(k) ?? null,
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
  };
  globalThis.window = { top: { Capacitor: { Plugins: { Shanbay: {
    hasCookie: async () => ({ has: true, sessionScope: 's1' }),
    request: async ({ path }) => {
      if (path === '/wordsapp/user_material_books/current') {
        return { body: JSON.stringify({ materialbook_id: 7, materialbook: { name: 'CET4' } }) };
      }
      if (path.endsWith('/statuses')) {
        return { body: JSON.stringify({ date: todayDate(), is_finished: false, a_finished_count: 0, a_count: 10, c_finished_count: 0, c_count: 10 }) };
      }
      if (path.endsWith('/items/sync')) return { body: JSON.stringify({ date: todayDate(), a_not_finished_items: [], c_not_finished_items: [] }) };
      if (path.includes('today_learning_items')) return { body: JSON.stringify({ objects: [], total: 0 }) };
      if (path === '/abc/applets/cross_learning/article') return { body: JSON.stringify({ id: 'article-1' }) };
      if (path === '/news/articles/article-1?source=1') {
        return { body: JSON.stringify({
          id: 'article-1', title_en: 'Online article', title_cn: '标题', date: todayDate(),
          content: '<para><sent>First paragraph.</sent></para>',
        }) };
      }
      throw new Error('Unexpected path ' + path);
    },
  } } } } };

  const expiredDate = shiftDay(-75);
  const expiredRaw = JSON.stringify({
    date: expiredDate, title: 'Expired', subtitle: '', paragraphs: ['Old text.'],
  });
  store.set('hwfee:article:' + expiredDate, expiredRaw);

  const bridge = await import(`../web/read/bridge.mjs?bounds=${Date.now()}-${Math.random()}`);
  assert.equal(bridge.cachedArticle(expiredDate), null, 'expired article is never served');
  await bridge.loadState();
  assert.equal(store.has('hwfee:article:' + expiredDate), false, 'pruneCache removes expired archive keys');
  assert.equal(bridge.cachedArticle(expiredDate), null);

  const freshDates = [];
  for (let i = 0; i < 61; i++) {
    const date = shiftDay(-i);
    freshDates.push(date);
    store.set('hwfee:article:' + date, JSON.stringify({
      date, title: `Fresh ${i}`, subtitle: '', paragraphs: ['One two three.'],
    }));
    assert.equal(bridge.cachedArticle(date).title, `Fresh ${i}`);
  }

  const origParse = JSON.parse;
  let parses = 0;
  JSON.parse = function (...args) { parses++; return origParse.apply(this, args); };
  try {
    for (const date of freshDates) bridge.cachedArticle(date);
    assert.equal(parses, 0, 'all 61 fresh dates remain memoized without eviction churn');
  } finally {
    JSON.parse = origParse;
  }
});

test('library filter switch drops stale renderProgress so card counts match fresh localStorage', async () => {
  const code = await readFile(new URL('../web/listen/library-shim.js', import.meta.url), 'utf8');
  const lessons = [
    { id: 'active', dir: '/lessons/active', title: 'Active course', podcast: 'Podcast', segments: 3, duration: 180 },
    { id: 'fresh', dir: '/lessons/fresh', title: 'Fresh course', podcast: 'Podcast', segments: 2, duration: 120 },
  ];
  const cards = lessons.map(lesson => `<div class="card" data-course="${lesson.id}"><div class="top"><div class="cover"></div><div><div class="tt">${lesson.title}</div></div></div><div class="pg"><i></i></div><div class="pgt"></div><div class="links"><a class="pri" href="${lesson.dir}/player.html#seg=1">精听</a></div></div>`).join('');
  const dom = new JSDOM(`<script id="data" type="application/json">${JSON.stringify({ lessons })}</script><div id="stats"></div><a id="hero"></a><h2 id="hSaved"></h2><div id="saved"></div><h2 id="hLib"></h2><div id="grid">${cards}</div>`, {
    url: 'https://localhost/listen/library.html', runScripts: 'outside-only', pretendToBeVisual: true,
  });
  const w = dom.window;
  try {
    w.localStorage.setItem('cherina-lesson:active', JSON.stringify({ steps: { 1: 4 }, seg: 1 }));
    w.localStorage.setItem('cherina-lesson:fresh', JSON.stringify({ steps: { 1: 4, 2: 4 }, seg: 2 }));
    w.hwfeeRefreshSaved = () => {};
    w.eval(code);

    const activeCard = w.document.querySelector('[data-course="active"]');
    const freshCard = w.document.querySelector('[data-course="fresh"]');
    // Prime renderProgress during initial render(), then change stored progress in this page
    // (same-document writes fire no `storage` event), then switch filter.
    assert.equal(freshCard.querySelector('.pri').textContent, '精听');
    assert.equal(w.document.querySelector('#courseFilter [data-filter="active"]').textContent, '练习中 1');

    w.localStorage.setItem('cherina-lesson:fresh', JSON.stringify({ steps: { 1: 4 }, seg: 0 }));
    w.document.querySelector('#courseFilter [data-filter="active"]').click();

    assert.equal(freshCard.hidden, false, 'filter click sees freshly practiced course via renderCourseFilter');
    assert.equal(freshCard.querySelector('.pri').textContent, '继续第 2 段', 'filter click reads fresh progress for primary CTA label, not last render cache');
    assert.equal(w.document.querySelector('#courseFilter [data-filter="active"]').textContent, '练习中 2');
  } finally {
    dom.window.close();
  }
});

test('reading-state save failure resets memo so later reads match durable storage', async () => {
  const values = new Map();
  let failWrites = true;
  globalThis.localStorage = {
    getItem: (k) => values.get(k) ?? null,
    setItem: (k, v) => {
      if (failWrites && k === 'hwfee:read:progress') throw new Error('QuotaExceededError');
      values.set(String(k), String(v));
    },
    removeItem: (k) => values.delete(k),
  };
  const rs = await import(`../web/read/reading-state.mjs?quota=${Date.now()}-${Math.random()}`);

  rs.setReading('2026-12-01');
  assert.equal(rs.getProgress('2026-12-01'), null, 'failed write does not leave optimistic memo visible as persisted');

  failWrites = false;
  rs.setProgress('2026-12-01', { ratio: 0.25, para: 1, offset: 2 });
  assert.equal(rs.getProgress('2026-12-01').ratio, 0.25);
  assert.equal(JSON.parse(values.get('hwfee:read:progress'))['2026-12-01'].ratio, 0.25);

  failWrites = true;
  rs.markRead('2026-12-01');
  assert.equal(rs.getProgress('2026-12-01').state, 'reading', 'failed markRead reverts memo to durable stored map');
  failWrites = false;
  assert.equal(rs.getProgress('2026-12-01').state, 'reading');
});

test('reading-state tolerates non-object JSON and failed prune writes without poisoning memo', async () => {
  const values = new Map();
  let failWrites = false;
  globalThis.localStorage = {
    getItem: (k) => values.get(k) ?? null,
    setItem: (k, v) => {
      if (failWrites && k === 'hwfee:read:progress') throw new Error('QuotaExceededError');
      values.set(String(k), String(v));
    },
    removeItem: (k) => values.delete(k),
  };
  const rs = await import(`../web/read/reading-state.mjs?shape=${Date.now()}-${Math.random()}`);

  for (const raw of ['123', '"abc"', 'true', '[1,2,3]', 'null']) {
    values.set('hwfee:read:progress', raw);
    rs.setReading('2026-12-29');
    assert.equal(rs.getProgress('2026-12-29').state, 'reading', 'non-object JSON ' + raw + ' recovers cleanly');
    values.set('hwfee:read:progress', raw);
    rs.markUnread('2026-12-29');
  }

  // Prime lastMap before entry expires, then advance clock past TTL with failing storage:
  // lastRaw still equals storage JSON, so an in-place prune mutation desyncs lastMap from lastRaw.
  const now = Date.now();
  const entryAt = now - 50 * 86400000;
  const storedJson = JSON.stringify({
    '2020-01-01': { state: 'read', ratio: 1, para: 0, offset: 0, at: entryAt },
    '2026-12-28': { state: 'reading', ratio: 0.5, para: 1, offset: 0, at: now },
  });
  values.set('hwfee:read:progress', storedJson);
  const origNow = Date.now;
  Date.now = () => now;
  rs.getProgress('2026-12-28'); // primes lastMap while entry (50d old < 60d TTL) is still fresh
  Date.now = () => now + 20 * 86400000; // now 70d old > 60d TTL
  failWrites = true;
  try {
    assert.equal(rs.getProgress('2020-01-01'), null, 'expired key pruned from returned map');
  } finally {
    Date.now = origNow;
    failWrites = false;
  }
  assert.equal(values.get('hwfee:read:progress'), storedJson, 'failed save left storage JSON untouched');
  assert.equal(rs.getProgress('2026-12-28').ratio, 0.5);
});
