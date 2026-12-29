// Read tab: 我的精读 home plus the reader, on the on-device Shanbay bridge.
import { loadState, hasSession, cachedState, cachedArticles, cachedArticle, backfillArticleCovers, restoreSentenceGroups } from './bridge.mjs';
import { decorate, initGestures, resetGestures, refineSentenceGroups, loadHighlightVocab, setTodayVocabulary, refreshVocabCounts, vocabCounts, articleLegendCounts } from './gestures.mjs';
import { closePopover, openPopover } from './popover.mjs';
import { prepareTranslation } from './pretranslation.mjs';
import { feedback } from './feedback.mjs';
import { getProgress, setReading, setProgress, markRead, markUnread, describe, lastArticleDate } from './reading-state.mjs';
import { icon, hydrateIcons } from '../icons/icons.mjs';
import { localDate, countWords } from './lib.mjs';

const $ = (id) => document.getElementById(id);
const el = (tag, text, cls) => {
  const node = document.createElement(tag);
  if (text !== undefined && text !== null) node.textContent = text;
  if (cls) node.className = cls;
  return node;
};
const SIZE_KEY = 'cijian-reading-size';
const MAX_RECENT = 10;
const LONG_PRESS_MS = 520;
const READER_TOP = 60; // fixed reader controls
const RING_R = 29;

const view = { status: 'loading', connected: false, today: null, article: null, offline: false, error: null, errorCode: '', syncing: false };
let lastHeroSignature = '';
let lastHeroKind = '';
let lastHomeDateDay = '';
let lastProgressTransform = '';
let recentHydrated = false;
let fontSize = storedSize() || (matchMedia('(max-width:760px)').matches ? 19 : 21);
let homeScroll = 0;
let progressFrame = 0;
let refreshing = false;
let current = null; // the article open in the reader
let renderedSentenceGroups = null;
let saveTimer = 0;
let pendingRatio = 0;
let readerNavigation = 0;
let readerOpening = false;
let restoring = false;
let highlightRequest = null;
let nextHighlightAttempt = 0;
let highlightDay = '';
let highlightError = '';

document.documentElement.style.setProperty('--reading', fontSize + 'px');

function storedSize() {
  try {
    const n = Number(localStorage.getItem(SIZE_KEY));
    return Number.isFinite(n) && n >= 16 && n <= 28 ? n : null;
  } catch { return null; }
}

// ---------------------------------------------------------------------- views

function syncReaderChrome(visible) {
  window.top?.hwfeeSetReaderChrome?.({
    visible: Boolean(visible),
    canShrink: fontSize > 16,
    canGrow: fontSize < 28,
  });
}

function showView(name) {
  const reader = name === 'reader';
  if (!reader) flushProgress();
  $('homeView').hidden = reader;
  $('readerView').hidden = !reader;
  $('chrome').hidden = !reader;
  $('progressBar').hidden = !reader;
  if (!reader) {
    ++readerNavigation;
    readerOpening = false;
    restoring = false;
    window.top?.hwfeeReadView?.(false);
    resetGestures();
    closePopover();
    current = null;
    renderHome();
  }
  syncReaderChrome(reader);
  updateProgress();
}

window.hwfeeSyncReaderChrome = () => syncReaderChrome(!$('readerView').hidden);
window.hwfeeReaderChromeAction = (action) => {
  if (action === 'back') $('backBtn')?.click();
  else if (action === 'smaller') size(-1);
  else if (action === 'larger') size(1);
};

// ----------------------------------------------------------------- home render

function stat(label, value, small, accent) {
  const tile = el('div', undefined, 'stat' + (accent ? ' is-acc' : ''));
  tile.append(el('div', label, 'k'));
  const v = el('div', undefined, 'v');
  v.textContent = value;
  if (small) v.append(el('small', small));
  tile.append(v);
  return tile;
}

function renderTiles() {
  const s = view.today?.status;
  const counts = vocabCounts();
  const stats = $('stats');
  const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)').matches;
  const todayStr = localDate();
  const dailyPending = Boolean(view.syncing && (!view.today || view.today.date !== todayStr));
  const tiles = [
    { k: '今日新词', d: s?.a_finished_count, t: s?.a_count },
    { k: '复习', d: s?.c_finished_count, t: s?.c_count },
  ];
  const values = tiles.map(tile => {
    const known = Number.isFinite(tile.d) && Number.isFinite(tile.t);
    const showSkel = dailyPending;
    return [tile.k, known ? tile.d : '—', known ? `/${tile.t}` : '', false, showSkel];
  });
  values.push(
    ['生词本', counts?.wordbook ?? '—', counts?.wordbook != null ? '词' : '', true, counts == null && view.syncing],
    ['已掌握', counts?.learned ?? '—', counts?.learned != null ? '词' : '', false, counts == null && view.syncing]);
  values.forEach(([label, value, suffix, accent, showSkel], index) => {
    let tile = stats.children[index];
    if (!tile) {
      tile = stat(label, '', '', accent);
      stats.append(tile);
    }
    const current = tile.querySelector('.v');
    if (showSkel) {
      tile.setAttribute('aria-busy', 'true');
      if (!current.querySelector('.skel-val')) {
        const bar = el('span', undefined, 'skel-val');
        bar.setAttribute('aria-hidden', 'true');
        current.replaceChildren(bar);
      }
      return;
    }
    tile.removeAttribute('aria-busy');
    const hadSkel = Boolean(current.querySelector('.skel-val'));
    const next = String(value) + (suffix || '');
    if (!hadSkel && current.textContent === next) return;
    current.textContent = String(value);
    if (suffix) current.append(el('small', suffix));
    if (!hadSkel && !reduceMotion) {
      current.getAnimations?.().forEach(animation => animation.cancel());
      current.animate?.([{ opacity: .35 }, { opacity: 1 }], { duration: 220, easing: 'ease-out' });
    }
  });
}

function wireCoverImage(cover, src, letter, { lazy = false } = {}) {
  cover.classList.add('has-img');
  const img = document.createElement('img');
  if (lazy) img.loading = 'lazy';
  img.decoding = 'async';
  img.alt = '';
  img.addEventListener('load', () => img.classList.add('is-loaded'), { once: true });
  img.onerror = () => {
    img.remove();
    cover.classList.remove('has-img');
    cover.replaceChildren(letter());
  };
  img.src = src;
  if (img.complete && img.naturalWidth > 0) img.classList.add('is-loaded');
  cover.replaceChildren(img);
}

function updateCover(cover, item, coverSrc) {
  if (!cover || cover.dataset.cover === coverSrc) return;
  cover.dataset.cover = coverSrc;
  const letter = () => el('span', (item.title || '?').trim().charAt(0).toUpperCase());
  if (coverSrc) wireCoverImage(cover, coverSrc, letter);
  else {
    cover.classList.remove('has-img');
    cover.replaceChildren(letter());
  }
}

function coverFor(article, opts) {
  const cover = el('div', undefined, 'cover');
  const letter = () => el('span', (article.title || '?').trim().charAt(0).toUpperCase());
  cover.dataset.cover = article.cover || '';
  if (article.cover) wireCoverImage(cover, article.cover, letter, opts);
  else cover.append(letter());
  return cover;
}

function emptyCard(message, buttonLabel, onClick, secondary = null) {
  const card = el('div', undefined, 'empty');
  card.append(el('p', message));
  if (buttonLabel && secondary) {
    const actions = el('div', undefined, 'empty-actions');
    const btn = el('button', buttonLabel, 'btn is-primary');
    btn.onclick = onClick;
    const alt = el('button', secondary.label, 'btn');
    alt.onclick = secondary.onClick;
    actions.append(btn, alt);
    card.append(actions);
  } else if (buttonLabel) {
    const btn = el('button', buttonLabel, 'btn is-primary');
    btn.onclick = onClick;
    card.append(btn);
  }
  return card;
}

function heroSkeleton() {
  const card = el('div', undefined, 'hero is-skeleton');
  card.setAttribute('aria-busy', 'true');
  card.setAttribute('aria-label', '正在加载今日精读');
  const row = el('div', undefined, 'hrow');
  const cover = el('div', undefined, 'skel-cover');
  const m = el('div', undefined, 'm');
  m.append(
    el('span', undefined, 'skel-bar is-kicker'),
    el('span', undefined, 'skel-bar is-title'),
    el('span', undefined, 'skel-bar is-title-short'),
    el('span', undefined, 'skel-bar is-meta'));
  row.append(cover, m);
  const act = el('div', undefined, 'hact');
  act.append(el('span', undefined, 'skel-bar is-status'), el('span', undefined, 'skel-circle'));
  card.append(row, act);
  return card;
}

function buildHeroMeta(a, words, hits, offline) {
  const m = el('div', undefined, 'm');
  m.append(el('div', a.date === localDate() ? '今日短文' : '继续精读', 'kk'), el('div', a.title, 'tt'));
  const day = a.date === localDate() ? '今天'
    : `${Number(a.date.slice(5, 7))}月${Number(a.date.slice(8))}日`;
  const dayLine = el('div', undefined, 'ss');
  dayLine.append(day);
  if (hits) dayLine.append(' · ', el('span', `命中今日 ${hits} 词`, 'hit-words'));
  const ss = el('div', undefined, 'ss');
  ss.append(`${words} 词 · 约 ${Math.ceil(words / 60)} 分钟`);
  if (offline) ss.append(' ', el('span', '离线缓存', 'chip'));
  m.append(dayLine, ss);
  return m;
}

function renderHero() {
  const slot = $('heroSlot');

  if (view.status === 'loading') {
    if (lastHeroKind === 'skeleton' && slot.querySelector('.hero.is-skeleton')) return;
    lastHeroKind = 'skeleton';
    lastHeroSignature = 'skeleton';
    slot.replaceChildren(heroSkeleton());
    return;
  }
  if (view.error) {
    const sig = JSON.stringify(['error', view.error, view.errorCode]);
    if (sig === lastHeroSignature) return;
    lastHeroKind = 'error';
    lastHeroSignature = sig;
    const secondary = view.errorCode === 'UNAUTHORIZED'
      ? { label: '去设置连接', onClick: () => window.top?.hwfeeShowTab?.('settings') }
      : null;
    slot.replaceChildren(emptyCard('读取失败：' + view.error, '重试', () => refresh(), secondary));
    return;
  }
  if (!view.connected) {
    if (lastHeroSignature === 'disconnected') return;
    lastHeroKind = 'disconnected';
    lastHeroSignature = 'disconnected';
    slot.replaceChildren(emptyCard(
      '还没有连接扇贝。连接以后，今天的词表和短文会自动取回来。',
      '去设置连接',
      () => window.top?.hwfeeShowTab?.('settings')));
    return;
  }
  const recentDate = lastArticleDate();
  const a = (recentDate === view.article?.date ? view.article : cachedArticle(recentDate)) || view.article;
  if (!a) {
    if (lastHeroSignature === 'empty') return;
    lastHeroKind = 'empty';
    lastHeroSignature = 'empty';
    slot.replaceChildren(emptyCard('今天还没有文章。'));
    return;
  }

  const words = countWords(a.paragraphs);
  const status = describe(getProgress(a.date));
  const hits = Array.isArray(a.matchedTodayWords) ? a.matchedTodayWords.length : 0;
  const coverSrc = a.cover || '';
  const signature = JSON.stringify(['article', a.date, localDate(), a.title, coverSrc, words, hits, view.offline, status.state, status.pct]);
  if (signature === lastHeroSignature) return;

  const existing = slot.firstElementChild;
  const canReuse = existing?.classList.contains('hero') && !existing.classList.contains('is-skeleton')
    && existing.dataset.date === a.date;
  const stText = status.state === 'reading' ? `继续阅读 · ${status.label}` : status.label;

  if (canReuse) {
    const oldRow = existing.querySelector('.hrow');
    updateCover(oldRow?.querySelector('.cover'), a, coverSrc);
    const oldMeta = oldRow?.querySelector('.m');
    if (oldMeta) oldMeta.replaceWith(buildHeroMeta(a, words, hits, view.offline));
    const oldAct = existing.querySelector('.hact');
    if (oldAct) oldAct.replaceChildren(el('div', stText, 'st is-' + status.state), goButton(status));
    lastHeroKind = 'article';
    lastHeroSignature = signature;
    return;
  }

  const wasEmptyOrSkel = lastHeroKind === 'skeleton' || lastHeroKind === 'error' || lastHeroKind === 'empty';
  const hero = el('a', undefined, 'hero' + (wasEmptyOrSkel && !matchMedia('(prefers-reduced-motion: reduce)').matches ? ' is-enter' : ''));
  hero.href = '#a=' + a.date;
  hero.dataset.date = a.date;
  const row = el('div', undefined, 'hrow');
  row.append(coverFor(a), buildHeroMeta(a, words, hits, view.offline));
  const act = el('div', undefined, 'hact');
  act.append(el('div', stText, 'st is-' + status.state), goButton(status));
  hero.append(row, act);
  bindCard(hero, a.date, () => openArticle(a));
  slot.replaceChildren(hero);
  lastHeroKind = 'article';
  lastHeroSignature = signature;
}

function renderRecent() {
  const list = cachedArticles(MAX_RECENT).slice(0, MAX_RECENT);
  $('recentHead').hidden = !list.length;
  const box = $('recentList');
  const today = localDate();
  const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)').matches;
  const existing = new Map();
  for (const child of [...box.children]) {
    if (child.dataset?.date) existing.set(child.dataset.date, child);
  }
  const desired = [];
  for (const item of list) {
    const isToday = item.date === today;
    const status = describe(getProgress(item.date));
    const coverSrc = item.cover || '';
    const sig = JSON.stringify([item.title, item.words, item.paragraphs, coverSrc, isToday, status.state, status.pct]);
    let row = existing.get(item.date);
    if (row) {
      existing.delete(item.date);
      if (row.dataset.sig !== sig) {
        row.dataset.sig = sig;
        updateCover(row.querySelector('.cover'), item, coverSrc);
        const rt = row.querySelector('.rt');
        if (rt) rt.textContent = item.title;
        const rp = row.querySelector('.rp');
        if (rp) rp.textContent = `${item.words} 词 · ${item.paragraphs} 段`;
        const side = row.querySelector('.rside');
        if (side) side.replaceChildren(
          el('span', isToday ? '今天' : item.date.slice(5).replace('-', '/'), 'rd' + (isToday ? ' is-today' : '')),
          statePill(status));
      }
    } else {
      row = el('a', undefined, 'rcard' + (recentHydrated && !reduceMotion ? ' is-enter' : ''));
      row.href = '#a=' + item.date;
      row.dataset.date = item.date;
      row.dataset.sig = sig;
      bindCard(row, item.date, () => {
        const article = cachedArticle(item.date);
        if (article) openArticle(article);
      });
      const body = el('div', undefined, 'rbody');
      body.append(el('div', item.title, 'rt'), el('div', `${item.words} 词 · ${item.paragraphs} 段`, 'rp'));
      const side = el('div', undefined, 'rside');
      side.append(
        el('span', isToday ? '今天' : item.date.slice(5).replace('-', '/'), 'rd' + (isToday ? ' is-today' : '')),
        statePill(status));
      row.append(coverFor(item, { lazy: true }), body, side);
    }
    desired.push(row);
  }
  for (const stale of existing.values()) stale.remove();
  desired.forEach((node, index) => {
    if (box.children[index] !== node) box.insertBefore(node, box.children[index] ?? null);
  });
  recentHydrated = true;
}

function goButton(status) {
  const go = el('span', undefined, 'go' + (status.state === 'read' ? ' is-read' : ''));
  go.append(icon(status.state === 'read' ? 'check' : 'arrow-right', 22));
  if (status.state === 'reading') {
    const length = 2 * Math.PI * RING_R;
    go.insertAdjacentHTML('afterbegin', `<svg class="ring" viewBox="0 0 62 62" aria-hidden="true">`
      + `<circle class="track" cx="31" cy="31" r="${RING_R}"/>`
      + `<circle class="fill" cx="31" cy="31" r="${RING_R}" stroke-dasharray="${(length * status.pct / 100).toFixed(1)} ${length.toFixed(1)}"/></svg>`);
  }
  return go;
}

function statePill(status) {
  const pill = el('span', undefined, 'rpill is-' + status.state);
  if (status.state === 'read') pill.append(icon('check', 12));
  pill.append(status.label);
  return pill;
}

/** Tap opens the article; a long press offers 标为已读 / 标为未读 instead. */
function bindCard(card, date, open) {
  let timer = 0;
  let pressed = false;
  const cancel = () => { clearTimeout(timer); timer = 0; };
  card.addEventListener('pointerdown', () => {
    pressed = false;
    cancel();
    timer = setTimeout(() => { timer = 0; pressed = true; markMenu(card, date); }, LONG_PRESS_MS);
  });
  for (const type of ['pointerup', 'pointercancel', 'pointerleave', 'pointermove']) card.addEventListener(type, cancel);
  card.addEventListener('contextmenu', (event) => event.preventDefault());
  card.addEventListener('click', (event) => {
    event.preventDefault();
    if (pressed) { pressed = false; return; }
    open();
  });
}

function markMenu(card, date) {
  const read = getProgress(date)?.state === 'read';
  const pop = openPopover({ anchor: card, kind: 'action', label: read ? '标为未读' : '标为已读' });
  if (!pop) return;
  const action = el('button', undefined, 'pop-btn');
  action.append(icon(read ? 'arrow-clockwise' : 'check', 16), read ? '标为未读' : '标为已读');
  action.onclick = () => {
    if (read) markUnread(date);
    else markRead(date);
    closePopover();
    renderHome();
  };
  pop.setBody(action);
}

function renderHome() {
  const today = localDate();
  if (lastHomeDateDay !== today) {
    lastHomeDateDay = today;
    $('homeDate').textContent = new Date().toLocaleDateString('zh-CN', {
      month: 'long', day: 'numeric', weekday: 'long',
    });
  }
  const syncPill = $('syncPill');
  if (syncPill) syncPill.hidden = !view.syncing || view.status === 'loading';
  renderTiles();
  // Restore the last totals immediately, then recheck page metadata independently
  // of the six-hour highlight cache.
  void refreshVocabCounts().catch(() => {});
  renderHero();
  renderRecent();
}

// --------------------------------------------------------------- reader render

function renderReader(a) {
  const header = $('articleHeader');
  const headerFrag = document.createDocumentFragment();
  headerFrag.append(el('h2', a.title), el('p', a.subtitle, 'subtitle'));
  const words = countWords(a.paragraphs);
  const chips = el('div', undefined, 'chips');
  chips.append(
    el('span', `${words} 词`, 'chip'),
    el('span', `${a.paragraphs.length} 段`, 'chip'),
    el('span', `约 ${Math.ceil(words / 60)} 分钟`, 'chip'));
  const legend = el('div', undefined, 'legend');
  headerFrag.append(chips, legend, el('p', '点单词查词 · 长按句子分析 / 翻译 · 点卡片外收起', 'reader-gesture-hint'));
  const highlightStatus = el('div', undefined, 'reader-highlight-status');
  const highlightCopy = el('span');
  highlightCopy.id = 'readerHighlightState';
  highlightCopy.setAttribute('role', 'status');
  const retryHighlight = el('button', '刷新高亮', 'reader-highlight-refresh');
  retryHighlight.id = 'readerHighlightRefresh';
  retryHighlight.type = 'button';
  retryHighlight.onclick = () => void syncHighlights({ force: true });
  highlightStatus.append(highlightCopy, retryHighlight);
  headerFrag.append(highlightStatus);
  header.replaceChildren(headerFrag);
  renderHighlightStatus();

  const article = $('article');
  const articleFrag = document.createDocumentFragment();
  a.paragraphs.forEach((text) => {
    const block = el('div', undefined, 'para');
    block.append(el('p', text));
    articleFrag.append(block);
  });
  article.replaceChildren(articleFrag);

  $('endMark').hidden = false;
  decorate(article, a.sentenceGroups);
  renderedSentenceGroups = a.sentenceGroups;
  updateLegend();
  updateProgress();
  document.dispatchEvent(new CustomEvent('hwfee:article', { detail: a }));
}

// One line under the chips: styled samples + distinct-word counts for this
// article. An entry whose count is 0 is skipped; the line hides when both are 0.
function updateLegend() {
  const legend = document.querySelector('.article-header .legend');
  if (!legend) return;
  const { wordbook, today } = articleLegendCounts($('article'));
  const signature = `${wordbook}:${today}`;
  if (legend.dataset.sig === signature) return;
  legend.dataset.sig = signature;
  legend.replaceChildren();
  if (wordbook) legend.append(el('span', `生词本 ${wordbook}`, 'lg lg-wb'));
  if (today) legend.append(el('span', `今日学习 ${today}`, 'lg lg-today'));
  legend.hidden = !wordbook && !today;
}
document.addEventListener('hwfee:vocab', updateLegend);

async function openArticle(article, { push = true } = {}) {
  const revision = ++readerNavigation;
  readerOpening = true;
  flushProgress();
  if (push && $('readerView').hidden) homeScroll = window.scrollY;
  restoring = true;
  current = article;
  const saved = getProgress(article.date);
  setReading(article.date);
  renderReader(article);
  void syncHighlights();
  prepareOpenOrDailyArticle();
  await window.top?.hwfeeReadView?.(true);
  if (revision !== readerNavigation) return;
  readerOpening = false;
  if (push) history.pushState({ article: article.date }, '', '#a=' + article.date);
  showView('reader');
  resume(saved);
  restoring = false;
  updateProgress();
}

/** Back to where the reader stopped: paragraph index plus the fraction of it already scrolled past. */
function resume(saved) {
  const para = saved?.state === 'reading' ? $('article').children[saved.para] : null;
  if (!para) { window.scrollTo({ top: 0, behavior: 'instant' }); return; }
  const rect = para.getBoundingClientRect();
  const top = window.scrollY + rect.top + rect.height * (saved.offset || 0) - READER_TOP;
  window.scrollTo({ top: Math.max(0, top), behavior: 'instant' });
}

function readingPosition() {
  const paras = $('article').children;
  for (let i = 0; i < paras.length; i++) {
    const rect = paras[i].getBoundingClientRect();
    if (rect.bottom > READER_TOP) {
      return { para: i, offset: Math.max(0, Math.min(1, (READER_TOP - rect.top) / (rect.height || 1))) };
    }
  }
  return { para: Math.max(0, paras.length - 1), offset: 1 };
}

function saveProgress(ratio) {
  if (!current || restoring) return;
  pendingRatio = ratio;
  if (saveTimer) return;
  saveTimer = setTimeout(() => {
    saveTimer = 0;
    flushProgress();
  }, 500);
}

function flushProgress() {
  clearTimeout(saveTimer);
  saveTimer = 0;
  if (!current || restoring || $('readerView').hidden) return;
  pendingRatio = readingRatio();
  if (pendingRatio >= 0.98) markRead(current.date);
  else setProgress(current.date, { ratio: pendingRatio, ...readingPosition() });
}

const endObserver = new IntersectionObserver((entries) => {
  if (current && !restoring && !$('readerView').hidden
      && entries.some((entry) => entry.isIntersecting)) markRead(current.date);
});
endObserver.observe($('endMark'));

window.addEventListener('popstate', (event) => {
  const date = event.state?.article || (/^#a=(\d{4}-\d{2}-\d{2})$/.exec(location.hash) || [])[1];
  if (date) {
    const article = view.article?.date === date ? view.article : cachedArticle(date);
    if (article) { openArticle(article, { push: false }); return; }
  }
  showView('home');
  requestAnimationFrame(() => window.scrollTo(0, homeScroll));
});

const goBack = () => {
  if (history.state?.article) history.back();
  else showView('home');
};
$('backBtn').addEventListener('click', goBack);
$('endBack').addEventListener('click', goBack);

// -------------------------------------------------------------------- progress

function updateProgress() {
  const bar = $('progress'), article = $('article');
  if (!bar || $('readerView').hidden || !article || !article.children.length) {
    if (bar && lastProgressTransform !== 'scaleX(0)') {
      lastProgressTransform = 'scaleX(0)';
      bar.style.transform = lastProgressTransform;
    }
    return;
  }
  const ratio = readingRatio();
  const transform = 'scaleX(' + ratio.toFixed(4) + ')';
  if (transform !== lastProgressTransform) {
    lastProgressTransform = transform;
    bar.style.transform = transform;
  }
  saveProgress(ratio);
}

function readingRatio() {
  const rect = $('article').getBoundingClientRect();
  const start = window.scrollY + rect.top - 160;
  const end = window.scrollY + rect.bottom - window.innerHeight * 0.55;
  return Math.min(1, Math.max(0, end <= start ? 0 : (window.scrollY - start) / (end - start)));
}

function scheduleProgress() {
  if (progressFrame) return;
  progressFrame = requestAnimationFrame(() => { progressFrame = 0; updateProgress(); });
}
window.addEventListener('scroll', scheduleProgress, { passive: true });
window.addEventListener('resize', scheduleProgress);

function size(delta) {
  fontSize = Math.max(16, Math.min(28, fontSize + delta));
  document.documentElement.style.setProperty('--reading', fontSize + 'px');
  try { localStorage.setItem(SIZE_KEY, String(fontSize)); } catch {}
  closePopover();
  if (!$('readerView').hidden) syncReaderChrome(true);
  updateProgress();
}
$('smaller').onclick = () => size(-1);
$('larger').onclick = () => size(1);

// ------------------------------------------------------------------------ data

function renderHighlightStatus() {
  const status = $('readerHighlightState'), button = $('readerHighlightRefresh');
  if (!status || !button) return;
  status.textContent = highlightRequest ? '正在同步词表…' : highlightError
    ? '词表未同步完整，部分单词可能未高亮' : '今日学习下划线 · 生词本底色';
  button.disabled = Boolean(highlightRequest);
}

/** Recheck on entry/resume, not just when the six-hour offline snapshot expires. */
function syncHighlights({ force = false, notify = true } = {}) {
  if (!view.connected) return Promise.resolve(false);
  if (highlightDay !== localDate()) { highlightDay = localDate(); nextHighlightAttempt = 0; }
  if (highlightRequest) return highlightRequest;
  if (!force && Date.now() < nextHighlightAttempt) return Promise.resolve(!highlightError);
  nextHighlightAttempt = Date.now() + 60000;
  highlightRequest = loadHighlightVocab({ force: true }).then(() => {
    highlightError = '';
    return true;
  }).catch(error => {
    const changed = highlightError !== error.message;
    highlightError = error.message;
    if (notify && changed) feedback('词表同步失败，部分单词可能未高亮', { kind: 'error',
      detail: error.message + '；可在正文点“刷新高亮”重试' });
    return false;
  }).finally(() => { highlightRequest = null; renderHighlightStatus(); });
  renderHighlightStatus();
  return highlightRequest;
}

function preparationTarget() {
  return current || (view.article?.date === localDate() ? view.article : null);
}

async function prepareOpenOrDailyArticle(force = false) {
  const article = preparationTarget();
  if (!article || document.hidden) return;
  const groups = await restoreSentenceGroups(article);
  if (article !== preparationTarget() || document.hidden) return;
  if (current === article && groups && groups !== renderedSentenceGroups && refineSentenceGroups($('article'), groups)) {
    renderedSentenceGroups = groups;
  }
  const saved = getProgress(article.date);
  void prepareTranslation(article, { force, startParagraph: saved?.state === 'reading' ? saved.para : 0 });
}

function applyState(next) {
  view.status = 'ready';
  view.connected = true;
  view.error = null;
  view.errorCode = '';
  view.today = next.today;
  view.article = next.article;
  view.offline = Boolean(next.offline);
  setTodayVocabulary(next.today?.words, next.today?.date);
  if (!view.offline) { refreshCovers(); void syncHighlights(); }
  prepareOpenOrDailyArticle();
}

async function refreshCovers() {
  try {
    if (!await backfillArticleCovers()) return;
    const article = cachedArticle(view.article?.date);
    if (article && article.source === view.article?.source) view.article = article;
    renderHero();
    renderRecent();
  } catch { /* Cover repair must not interrupt reading. */ }
}

async function refresh() {
  if (refreshing) return;
  refreshing = true;
  const btn = $('refreshBtn');
  window.top?.hwfeeReadBusy?.(true);
  btn.classList.add('is-busy');
  btn.disabled = true;
  closePopover();
  feedback('正在刷新今日文章', { kind: 'progress', detail: '同时同步今日学习记录和词表' });
  try {
    // A foreground date check may already be loading this article. Finish it before forcing a new fetch.
    if (dailyRequest) await dailyRequest;
    const next = await loadState({ force: true });
    applyState(next);
    if (next.offline) {
      feedback('未能刷新，显示离线缓存', { kind: 'error', detail: next.offlineReason || '无法连接扇贝，请检查网络后重试' });
    } else {
      try {
        if (!await syncHighlights({ force: true, notify: false })) throw new Error(highlightError || '词表暂不可用');
        await refreshVocabCounts({ force: true });
        feedback('今日文章已刷新', { kind: 'success', detail: next.article.title });
      } catch (error) {
        feedback('文章已更新，词表同步失败', { kind: 'error', detail: error.message + '，可稍后重试刷新' });
      }
    }
  } catch (error) {
    if (!view.article) { view.status = 'error'; view.error = error.message; view.errorCode = error?.code || ''; }
    feedback('刷新失败', { kind: 'error', detail: error.message });
  } finally {
    refreshing = false;
    view.syncing = false;
    btn.classList.remove('is-busy');
    btn.disabled = false;
    window.top?.hwfeeReadBusy?.(false);
    renderHome();
  }
}

$('refreshBtn').addEventListener('click', refresh);
window.hwfeeRefreshRead = refresh;
document.addEventListener('hwfee:vocab', renderTiles);

// Re-entering the app is another moment the tile is read after the wordbook moved
// on elsewhere; the call is throttled, and a failure keeps the cached number.
const recheckCounts = () => { void refreshVocabCounts().catch(() => {}); };
document.addEventListener('visibilitychange', () => { if (!document.hidden) recheckCounts(); });
window.addEventListener('focus', recheckCounts);
let initialized = false;
let dailyRequest = null;
let nextDailyAttempt = 0;
let lastDailyError = '';

// The shell also calls this on tab entry and Android resume: hidden iframes do not
// reliably receive visibility events when the native activity returns to the foreground.
async function prepareDaily({ forceTranslation = false } = {}) {
  // The open article can be read from the archive while today's sync is still pending.
  // A retry from Settings must select the same article that produced the status.
  if (current || forceTranslation) prepareOpenOrDailyArticle(forceTranslation);
  if (!initialized || refreshing) return;
  recheckCounts();
  void syncHighlights();
  if (dailyRequest) return dailyRequest;
  dailyRequest = (async () => {
    if (!view.connected) {
      if (view.status !== 'error' || Date.now() < nextDailyAttempt) return;
      nextDailyAttempt = Date.now() + 2 * 60000;
      try {
        if (!await hasSession()) return;
        view.connected = true;
        nextDailyAttempt = 0;
      } catch { return; }
    }
    if ((view.offline || view.article?.date !== localDate()) && Date.now() >= nextDailyAttempt) {
      nextDailyAttempt = Date.now() + 2 * 60000;
      try {
        const next = await loadState();
        applyState(next); renderHome();
        if (next.offline) throw new Error(next.offlineReason || '当前网络不可用');
        lastDailyError = '';
      } catch (error) {
        const identity = localDate() + ':' + error.message;
        if (identity !== lastDailyError) {
          lastDailyError = identity;
          feedback('今日文章暂未更新', { kind: 'error', detail: error.message + '，可点击刷新重试' });
        }
      }
    }
    if (!current && !forceTranslation) prepareOpenOrDailyArticle();
  })().finally(() => { dailyRequest = null; });
  return dailyRequest;
}
window.hwfeePrepareDaily = prepareDaily;
window.addEventListener('focus', () => { void prepareDaily(); });
window.addEventListener('online', () => { void prepareDaily(); });
document.addEventListener('visibilitychange', () => { if (!document.hidden) void prepareDaily(); });
setInterval(() => { if (!document.hidden) void prepareDaily(); }, 60000);
window.addEventListener('pagehide', flushProgress);
document.addEventListener('visibilitychange', () => { if (document.hidden) flushProgress(); });

async function init() {
  hydrateIcons();
  initGestures($('article'));

  const preSaved = cachedState();
  if (preSaved) {
    view.status = 'ready';
    view.connected = true;
    view.today = preSaved.today;
    view.article = preSaved.article;
    view.offline = false;
    view.syncing = true;
    setTodayVocabulary(preSaved.today?.words, preSaved.today?.date);
  } else {
    view.status = 'loading';
    view.syncing = true;
  }
  renderHome();
  window.top?.hwfeeReadReady?.(window);

  let session;
  try {
    session = await hasSession();
  } catch (error) {
    view.syncing = false;
    view.status = 'error';
    view.connected = false;
    view.today = null;
    view.article = null;
    view.error = error.message;
    view.errorCode = error?.code || '';
    renderHome();
    return;
  }
  if (!session) {
    view.syncing = false;
    view.status = 'ready';
    view.connected = false;
    view.today = null;
    view.article = null;
    view.error = null;
    view.errorCode = '';
    renderHome();
    return;
  }
  view.connected = true;
  const saved = cachedState();
  if (saved) {
    applyState(saved);
    renderHome();
    void loadHighlightVocab().catch(() => {});
  } else if (preSaved) {
    view.status = 'loading';
    view.today = null;
    view.article = null;
    renderHome();
  }
  try {
    const next = await loadState();
    view.syncing = false;
    applyState(next);
    if (!saved) void loadHighlightVocab().catch(() => {});
  } catch (error) {
    view.syncing = false;
    view.status = 'error';
    view.error = error.message;
    view.errorCode = error?.code || '';
  }
  renderHome();

  const hashDate = (/^#a=(\d{4}-\d{2}-\d{2})$/.exec(location.hash) || [])[1];
  if (hashDate) {
    const article = view.article?.date === hashDate ? view.article : cachedArticle(hashDate);
    if (article) openArticle(article, { push: false });
  }
}

// Android back delegates to the shell: close an open popover, then leave the
// reader for the home view. Anything else is the shell's job.
window.hwfeeDismissPopover = () => { resetGestures(); closePopover(); };
window.hwfeeReadBack = () => {
  if (readerOpening) { showView('home'); return true; }
  if (document.querySelector('.popover')) { window.hwfeeDismissPopover(); return true; }
  if (!$('readerView').hidden) { history.back(); return true; }
  return false;
};

init().finally(() => { initialized = true; });
