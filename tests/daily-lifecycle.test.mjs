import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';

const html = await readFile(new URL('../web/read/index.html', import.meta.url), 'utf8');
const script = (await readFile(new URL('../web/read/app.js', import.meta.url), 'utf8')).replace(/^import .+;\r?$/gm, '');
const settle = async () => { for (let i = 0; i < 40; i++) await Promise.resolve(); };

function fixture({ sessionFails = false, saved = null, pendingState = false, pendingSession = false, sessionResult = true } = {}) {
  const dom = new JSDOM(html, { url: 'https://localhost/read/index.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window;
  let now = Date.parse('2026-11-03T12:00:00+08:00');
  let calls = 0, sessions = 0;
  let resolveSession = null, resolveState = null;
  const highlightCalls = [], dailyWords = [];
  const preparations = [];
  const notices = [];
  let failure = null, offline = false, vocabFailure = null;
  let counts = null;
  const RealDate = w.Date;
  w.Date = class extends RealDate {
    constructor(...args) { super(...(args.length ? args : [now])); }
    static now() { return now; }
  };
  const date = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(now);
  Object.assign(w, {
    matchMedia: () => ({ matches: false }), scrollTo() {}, hydrateIcons() {}, initGestures() {}, resetGestures() {}, decorate() {},
    setTodayVocabulary: (words, date) => dailyWords.push({ words, date }),
    IntersectionObserver: class { observe() {} unobserve() {} disconnect() {} },
    loadHighlightVocab: async options => { highlightCalls.push(options); if (vocabFailure) throw new Error(vocabFailure); },
    feedback: (message, options) => { notices.push({ message, ...options }); },
    refreshVocabCounts: async () => {}, vocabCounts: () => counts,
    articleLegendCounts: () => ({}), cachedArticles: () => [], cachedArticle: () => null,
    cachedState: () => saved,
    backfillArticleCovers: async () => false, restoreSentenceGroups: async () => null, refineSentenceGroups() {},
    closePopover() {}, openPopover() {},
    getProgress: () => null, lastArticleDate: () => null, setReading() {}, setProgress() {}, markRead() {}, markUnread() {},
    describe: () => ({ label: '待读' }), icon: () => w.document.createElement('span'),
    localDate: date,
    countWords: (paragraphs) => (Array.isArray(paragraphs)
      ? paragraphs.join(' ').match(/[A-Za-z]+(?:[-‐‑’‘ʼ'][A-Za-z]+)*/g)?.length || 0 : 0),
    hasSession: async () => {
      sessions++;
      if (pendingSession) return new Promise(resolve => { resolveSession = resolve; });
      if (sessionFails) throw new Error('offline');
      return sessionResult;
    },
    loadState: async () => {
      calls++;
      if (pendingState) return new Promise(resolve => { resolveState = resolve; });
      if (failure) throw new Error(failure);
      return { today: { date: date(), status: { a_count: 1, a_finished_count: 0, c_count: 0, c_finished_count: 0 } },
        article: { date: date(), title: 'Daily article', subtitle: '每日文章', paragraphs: ['Birds fly.'] }, offline,
        offlineReason: offline ? '网络请求超时' : undefined };
    },
    prepareTranslation: async (article) => { preparations.push(article.date); },
  });
  w.eval(script);
  return { dom, w, preparations, notices, highlightCalls, dailyWords, calls: () => calls, sessions: () => sessions,
    fail(message) { failure = message; }, offline(value) { offline = value; }, failVocab(message) { vocabFailure = message; },
    tomorrow() { now += 86400000; }, minute() { now += 60001; }, restoreSession() { sessionFails = false; },
    setCounts(value) { counts = value; w.document.dispatchEvent(new w.CustomEvent('hwfee:vocab')); },
    finishSession(val = true) { resolveSession?.(val); },
    finishState(val) { resolveState?.(val); } };
}

test('only changed totals transition and stat nodes survive refreshes', async () => {
  const f = fixture();
  const animations = [];
  f.w.HTMLElement.prototype.animate = function(frames, options) { animations.push({ node: this, frames, options }); };
  try {
    await settle();
    f.setCounts({ wordbook: 364, learned: 79 });
    const tiles = [...f.w.document.querySelectorAll('#stats .stat')];
    const wordbook = tiles[2].querySelector('.v');
    assert.equal(wordbook.textContent, '364词');
    animations.length = 0;
    f.setCounts({ wordbook: 364, learned: 79 });
    assert.equal(animations.length, 0, 'rechecking the same totals causes no flashing');
    f.setCounts({ wordbook: 365, learned: 79 });
    assert.equal(tiles[2].querySelector('.v'), wordbook);
    assert.deepEqual([...f.w.document.querySelectorAll('#stats .stat')], tiles);
    assert.equal(wordbook.textContent, '365词');
    assert.equal(animations.length, 1);
    assert.equal(animations[0].node, wordbook);
    f.w.matchMedia = () => ({ matches: true });
    f.setCounts({ wordbook: 366, learned: 79 });
    assert.equal(animations.length, 1, 'reduced motion updates without animation');
  } finally { f.dom.window.close(); }
});

test('startup prepares today before reading; repeated foreground events reuse that day and a new day loads once', async () => {
  const f = fixture();
  try {
    await settle();
    assert.equal(f.calls(), 1);
    assert.deepEqual(f.preparations, ['2026-11-03']);
    await Promise.all([f.w.hwfeePrepareDaily(), f.w.hwfeePrepareDaily()]);
    assert.equal(f.calls(), 1, 'same-day resume must not refetch the article');
    f.tomorrow();
    f.w.dispatchEvent(new f.w.Event('focus'));
    await Promise.all([f.w.hwfeePrepareDaily(), f.w.hwfeePrepareDaily()]);
    await settle();
    assert.equal(f.calls(), 2, 'all new-day triggers must share one fetch');
    assert.ok(f.preparations.includes('2026-11-04'));
  } finally { f.dom.window.close(); }
});

test('a saved article renders and prepares before the startup network request resolves', async () => {
  const f = fixture({ pendingState: true, saved: {
    today: { date: '2026-11-03', status: { a_count: 45, a_finished_count: 3 }, book: 'CET4' },
    article: { date: '2026-11-03', title: 'Saved today', subtitle: '本地文章', paragraphs: ['Saved text.'] },
  } });
  try {
    await settle();
    assert.equal(f.calls(), 1, 'the study records still synchronize in the background');
    assert.match(f.w.document.getElementById('heroSlot').textContent, /Saved today/);
    assert.deepEqual(f.preparations, ['2026-11-03']);
    assert.doesNotMatch(f.w.document.getElementById('heroSlot').textContent, /正在读取/);
  } finally { f.dom.window.close(); }
});

test('yesterday’s cached reading keeps its real date on both home cards', async () => {
  const article = { date: '2026-11-02', title: 'Yesterday', subtitle: '旧文章', paragraphs: ['Birds fly.'] };
  const f = fixture({ pendingState: true, saved: { today: { date: article.date, status: {} }, article } });
  try {
    f.w.cachedArticles = () => [{ ...article, words: 2, paragraphs: 1 }];
    await settle();
    assert.match(f.w.document.getElementById('heroSlot').textContent, /11月2日/);
    assert.equal(f.w.document.querySelector('#recentList .rd').textContent, '11/02');
  } finally { f.dom.window.close(); }
});

test('reading a recent article keeps its preparation selected during daily checks and Settings retries', async () => {
  const f = fixture();
  try {
    const old = { date: '2026-11-02', title: 'Recent article', paragraphs: ['Still reading.'] };
    f.w.cachedArticles = () => [{ ...old, words: 2, paragraphs: 1 }];
    f.w.cachedArticle = () => old;
    await settle();
    f.w.document.querySelector('.rcard').click(); await settle();
    f.preparations.length = 0;
    await f.w.hwfeePrepareDaily();
    await f.w.hwfeePrepareDaily({ forceTranslation: true });
    await settle();
    assert.deepEqual(f.preparations, [old.date, old.date]);
  } finally { f.dom.window.close(); }
});

test('restoring connectivity refreshes a same-day offline reading once', async () => {
  const f = fixture();
  try {
    f.offline(true); await settle();
    assert.match(f.w.document.getElementById('heroSlot').textContent, /离线缓存/);
    f.offline(false);
    f.w.dispatchEvent(new f.w.Event('online')); await settle();
    assert.equal(f.calls(), 2);
    assert.doesNotMatch(f.w.document.getElementById('heroSlot').textContent, /离线缓存/);
    f.w.dispatchEvent(new f.w.Event('focus')); await settle();
    assert.equal(f.calls(), 2);
  } finally { f.dom.window.close(); }
});

test('returning to the app recovers when the initial session check had no network', async () => {
  const f = fixture({ sessionFails: true });
  try {
    await settle();
    assert.equal(f.calls(), 0);
    f.restoreSession();
    await f.w.hwfeePrepareDaily();
    await settle();
    assert.equal(f.sessions(), 2);
    assert.equal(f.calls(), 1);
    assert.ok(f.preparations.includes('2026-11-03'));
  } finally { f.dom.window.close(); }
});

test('manual refresh reports success, partial failures, offline fallback and errors using the shared feedback', async () => {
  const f = fixture();
  try {
    await settle();
    await Promise.all([f.w.hwfeeRefreshRead(), f.w.hwfeeRefreshRead()]);
    assert.equal(f.calls(), 2, 'a repeated refresh tap must not duplicate network work');
    assert.equal(f.notices.at(-1).kind, 'success');
    assert.match(f.notices.at(-1).message, /已刷新/);
    f.failVocab('词表接口超时');
    await f.w.hwfeeRefreshRead();
    assert.match(f.notices.at(-1).message, /词表同步失败/);
    assert.match(f.notices.at(-1).detail, /词表接口超时/);
    f.offline(true);
    await f.w.hwfeeRefreshRead();
    assert.match(f.notices.at(-1).message, /离线缓存/);
    assert.match(f.notices.at(-1).detail, /网络请求超时/);
    f.fail('登录已失效');
    await f.w.hwfeeRefreshRead();
    assert.equal(f.notices.at(-1).message, '刷新失败');
    assert.equal(f.notices.at(-1).detail, '登录已失效');
    assert.match(f.w.document.getElementById('heroSlot').textContent, /Daily article/);
    assert.equal(f.w.document.getElementById('refreshBtn').disabled, false);
  } finally { f.dom.window.close(); }
});

test('entry revalidates highlights independently of the offline cache, shares repeated triggers and retries after a minute', async () => {
  const f = fixture();
  try {
    await settle();
    const forced = () => f.highlightCalls.filter(options => options?.force).length;
    assert.equal(forced(), 1, 'startup does not trust a six-hour snapshot as a live vocabulary');
    assert.equal(f.dailyWords.at(-1).date, '2026-11-03');
    await Promise.all([f.w.hwfeePrepareDaily(), f.w.hwfeePrepareDaily()]); await settle();
    assert.equal(forced(), 1);
    f.minute(); await f.w.hwfeePrepareDaily(); await settle();
    assert.equal(forced(), 2);
    f.tomorrow(); await f.w.hwfeePrepareDaily(); await settle();
    assert.equal(forced(), 3);
  } finally { f.dom.window.close(); }
});

test('the reader shows highlight failure and an explicit retry without leaving the article', async () => {
  const f = fixture();
  try {
    await settle();
    f.w.document.querySelector('.hero').click(); await settle();
    assert.match(f.w.document.querySelector('.reader-gesture-hint').textContent, /长按句子.*卡片外收起/);
    f.failVocab('分类暂不可用');
    const button = f.w.document.getElementById('readerHighlightRefresh');
    for (let i = 0; i < 20; i++) button.click();
    await settle();
    assert.match(f.w.document.getElementById('readerHighlightState').textContent, /部分单词可能未高亮/);
    assert.match(f.notices.at(-1).detail, /刷新高亮/);
    assert.equal(button.disabled, false);
    const before = f.highlightCalls.length;
    f.failVocab(null); button.click(); await settle();
    assert.equal(f.highlightCalls.length, before + 1);
    assert.match(f.w.document.getElementById('readerHighlightState').textContent, /今日学习下划线/);
    assert.equal(f.w.document.getElementById('readerView').hidden, false);
  } finally { f.dom.window.close(); }
});

test('frame-0 hydration renders cached hero before hasSession resolves and clears cleanly if disconnected', async () => {
  const f = fixture({
    pendingSession: true,
    saved: {
      today: { date: '2026-11-03', status: { a_count: 20, a_finished_count: 5, c_count: 10, c_finished_count: 2 }, book: 'CET4' },
      article: { date: '2026-11-03', title: 'Instant Frame 0', subtitle: '秒开缓存', paragraphs: ['Cached body.'] },
    },
  });
  try {
    assert.match(f.w.document.getElementById('heroSlot').textContent, /Instant Frame 0/);
    assert.equal(f.w.document.getElementById('syncPill').hidden, false);
    f.finishSession(false);
    await settle();
    assert.match(f.w.document.getElementById('heroSlot').textContent, /还没有连接扇贝/);
    assert.equal(f.w.document.getElementById('syncPill').hidden, true);
  } finally { f.dom.window.close(); }
});

test('cache miss renders height-matched skeleton hero and transitions cleanly preserving stat nodes', async () => {
  const f = fixture({ pendingState: true });
  try {
    const tilesBefore = [...f.w.document.querySelectorAll('#stats .stat')];
    const heroSlot = f.w.document.getElementById('heroSlot');
    assert.ok(heroSlot.querySelector('.hero.is-skeleton'));
    assert.doesNotMatch(heroSlot.textContent, /正在读取/);
    assert.equal(f.w.document.getElementById('syncPill').hidden, true);
    assert.ok(tilesBefore[0].querySelector('.skel-val'));
    await settle();
    assert.ok(heroSlot.querySelector('.hero.is-skeleton'), 'stays on skeleton until loadState resolves');
    f.finishState({
      today: { date: '2026-11-03', status: { a_count: 10, a_finished_count: 4, c_count: 5, c_finished_count: 1 } },
      article: { date: '2026-11-03', title: 'Loaded Fresh', subtitle: '新文章', paragraphs: ['Fresh words.'] },
      offline: false,
    });
    await settle();
    assert.equal(heroSlot.querySelector('.hero.is-skeleton'), null);
    assert.match(heroSlot.textContent, /Loaded Fresh/);
    assert.deepEqual([...f.w.document.querySelectorAll('#stats .stat')], tilesBefore);
    assert.equal(tilesBefore[0].querySelector('.v').textContent, '4/10');
  } finally { f.dom.window.close(); }
});

test('repeated home renders reuse existing recent cards and cover img elements', async () => {
  const f = fixture();
  try {
    const item = { date: '2026-11-03', title: 'Cover Stable', words: 12, paragraphs: 2, cover: 'https://example.invalid/cover.jpg' };
    f.w.cachedArticles = () => [item];
    await settle();
    const card = f.w.document.querySelector('#recentList .rcard');
    const img = card.querySelector('img');
    assert.ok(card && img);
    f.setCounts({ wordbook: 12, learned: 34 });
    f.w.cachedArticles = () => [{ ...item, title: 'Cover Stable Updated' }];
    f.w.document.dispatchEvent(new f.w.CustomEvent('hwfee:vocab'));
    await f.w.hwfeeRefreshRead();
    await settle();
    const afterCard = f.w.document.querySelector('#recentList .rcard');
    assert.equal(afterCard, card);
    assert.equal(afterCard.querySelector('img'), img);
    assert.equal(afterCard.querySelector('.rt').textContent, 'Cover Stable Updated');
  } finally { f.dom.window.close(); }
});

test('stale-day cached stats show skeleton shimmer while syncing and resolve to today numbers', async () => {
  const f = fixture({
    pendingState: true,
    saved: {
      today: { date: '2026-11-01', status: { a_count: 30, a_finished_count: 30, c_count: 20, c_finished_count: 20 }, book: 'CET4' },
      article: { date: '2026-11-01', title: 'Old Day Article', subtitle: '前天文章', paragraphs: ['Old text.'] },
    },
  });
  try {
    await settle();
    const tiles = [...f.w.document.querySelectorAll('#stats .stat')];
    assert.ok(tiles[0].querySelector('.skel-val'), 'stale day should show skeleton while syncing');
    assert.ok(tiles[1].querySelector('.skel-val'), 'stale day should show skeleton while syncing');
    assert.equal(tiles[0].getAttribute('aria-busy'), 'true');
    assert.equal(f.w.document.getElementById('syncPill').hidden, false);
    f.finishState({
      today: { date: '2026-11-03', status: { a_count: 15, a_finished_count: 2, c_count: 8, c_finished_count: 0 } },
      article: { date: '2026-11-03', title: 'Today Article', subtitle: '今日文章', paragraphs: ['New text.'] },
      offline: false,
    });
    await settle();
    assert.equal(tiles[0].querySelector('.v').textContent, '2/15');
    assert.equal(tiles[0].hasAttribute('aria-busy'), false);
    assert.equal(f.w.document.getElementById('syncPill').hidden, true);
  } finally { f.dom.window.close(); }
});
