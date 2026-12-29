// Shell: the three tabs, lesson import, and the settings pane.
import { getUsage, getDeepSeekBalance, getShanbayQuota } from './read/llm.mjs';
import { hydrateIcons, setIcon, icon } from './icons/icons.mjs';
import { createUpdateController } from './app-update.mjs';

hydrateIcons();

const TAB_KEY = 'hwfee:lastTab';
const FONT_KEY = 'hwfee:font';
const READER_CACHE_KEYS = ['hwfee:vocab', 'hwfee:reader:last-successful', 'hwfee:reader:session-scope'];
const state = { tab: 'listen' };
const $ = (id) => document.getElementById(id);
const setHidden = (el, hidden) => { if (el && el.hidden !== hidden) el.hidden = hidden; };
const setClass = (el, cls, on) => { if (el && el.classList.contains(cls) !== on) el.classList.toggle(cls, on); };
const setBadge = (el, text, ok = false) => { el.textContent = text; el.className = ok ? 'state is-ok' : 'state'; };
const errMsg = (error) => String(error?.message ?? error);
const setProp = (style, name, value) => {
  if (value) {
    if (style.getPropertyValue(name) !== value) style.setProperty(name, value);
  } else if (style.getPropertyValue(name)) {
    style.removeProperty(name);
  }
};
const removeStorageKeys = (keys) => {
  for (const key of keys) {
    try { localStorage.removeItem(key); } catch {}
  }
};

const SHANGHAI_TIME_FMT = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', hour12: false,
});
const SHANGHAI_DAY_FMT = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' });

const app = $('app');
const importBtn = $('importBtn');
const listenFrame = $('listenFrame');
const playerFrame = $('playerFrame');
const readFrame = $('readFrame');
const FRAMES = [listenFrame, playerFrame, readFrame];
const toastEl = $('toast');
const miniPlayerEl = $('miniPlayer');
const miniTitleEl = $('miniTitle');
const miniStateEl = $('miniState');
const miniToggleEl = $('miniToggle');
const miniProgressEl = $('miniProgress');
const miniCoverEl = $('miniCover');
const tabsNavEl = document.querySelector('.tabs');
const paneEls = [...document.querySelectorAll('.pane')];
const tabEls = [...document.querySelectorAll('.tab')];
const tabGlyphs = tabEls.map((el) => el.querySelector('svg[data-base]'));
const glider = document.querySelector('.glider');

const forEachFrameDoc = (fn) => {
  for (const frame of FRAMES) {
    try {
      const doc = frame.contentDocument;
      if (doc) fn(doc);
    } catch {}
  }
};

let toastTimer = 0;
let toastInProgress = false;
let deferredToast = null;

const TOAST_ICONS = { success: 'check-bold', error: 'exclamation-mark-bold', info: 'info-bold' };

function dismissToast(runUndo = false) {
  const fn = activeToastUndo;
  activeToastUndo = null;
  clearTimeout(toastTimer);
  toastEl.classList.remove('is-on');
  toastEl.hidden = true;
  pushToast({ visible: false, seq: ++toastSeq });
  if (runUndo && typeof fn === 'function') fn();
}

/** The prompt island: one message at a time, dropping in from the top like the Dynamic Island. */
function toast(message, options = {}) {
  const { kind = 'info', detail = '', undo = null, ms = kind === 'progress' ? 60000 : kind === 'error' ? 5000 : undo ? 3500 : 2600 } =
    typeof options === 'number' ? { ms: options } : options;
  if (options.background && toastInProgress) { deferredToast = { message, options }; return; }
  toastInProgress = kind === 'progress';
  const mark = document.createElement('span');
  mark.className = 'toast-mark';
  if (kind === 'progress') mark.append(document.createElement('i'));
  else mark.append(icon(TOAST_ICONS[kind] || 'info-bold', kind === 'info' ? 20 : 13));
  const text = document.createElement('span');
  text.className = 'toast-text';
  text.append(Object.assign(document.createElement('b'), { textContent: message }));
  if (detail) text.append(Object.assign(document.createElement('small'), { textContent: detail }));
  toastEl.className = 'toast is-' + kind;
  const children = [mark, text];
  if (typeof undo === 'function') {
    const action = document.createElement('button');
    action.type = 'button'; action.className = 'toast-action'; action.textContent = '撤销';
    action.onclick = () => dismissToast(true);
    children.push(action);
  }
  toastEl.replaceChildren(...children);
  toastEl.hidden = false;
  requestAnimationFrame(() => toastEl.classList.add('is-on'));
  clearTimeout(toastTimer);
  activeToastUndo = typeof undo === 'function' ? undo : null;
  pushToast({ visible: true, message: String(message ?? ''), detail: String(detail || ''), kind, hasUndo: Boolean(activeToastUndo), seq: ++toastSeq });
  if (kind === 'progress') return;
  toastTimer = setTimeout(() => {
    toastEl.classList.remove('is-on');
    toastTimer = setTimeout(() => {
      toastEl.hidden = true;
      activeToastUndo = null;
      const pending = deferredToast;
      deferredToast = null;
      if (pending) toast(pending.message, pending.options);
      else pushToast({ visible: false, seq: ++toastSeq });
    }, 220);
  }, ms);
}

window.hwfeeToast = toast;

function plugins() {
  return window.Capacitor?.Plugins ?? null;
}

// The native liquid-glass bar replaces the web island when the plugin exists.
const tabBarApi = plugins()?.TabBar ?? null;
let nativeChromeFailed = false;
let activeToastUndo = null;
let toastSeq = 0;
let bootTabResolved = false;
let bootMetricsDone = !tabBarApi;
let bootAppearanceDone = false;
let bootPaneReady = false;
let nativeReadySent = false;

const nativeChromeOn = () => Boolean(tabBarApi && !nativeChromeFailed
  && document.documentElement.classList.contains('hwfee-native-chrome'));
const callTabBar = (method, payload) => (
  tabBarApi && !nativeChromeFailed && typeof tabBarApi[method] === 'function'
    ? tabBarApi[method](payload) : null
);

function maybeMarkNativeReady() {
  if (nativeReadySent || !bootTabResolved || !bootMetricsDone || !bootAppearanceDone || !bootPaneReady) return;
  nativeReadySent = true;
  clearTimeout(bootReadyTimer);
  const send = () => {
    try { document.documentElement.dataset.nativeReadyAt = String(Math.round(performance.now() * 100) / 100); } catch {}
    tabBarApi?.markReady?.()?.catch?.(() => {});
    scheduleReadFramePrewarm();
  };
  const waitFont = Boolean(document.getElementById('hwfee-custom-font')) && Boolean(document.fonts?.ready);
  const flush = () => {
    if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => requestAnimationFrame(send));
    else send();
  };
  if (waitFont) document.fonts.ready.then(flush, flush);
  else flush();
}
const bootReadyTimer = setTimeout(() => {
  bootMetricsDone = true;
  bootAppearanceDone = true;
  bootPaneReady = true;
  maybeMarkNativeReady();
}, 700);

let readFramePrewarmScheduled = false;
function ensureReadFrameLoaded() {
  if (readFrame.getAttribute('src') || !readFrame.dataset.src) return;
  try {
    if (readFrame.contentWindow?.hwfeePrepareDaily || readFrame.contentDocument?.readyState === 'loading') return;
  } catch {}
  readFrame.src = readFrame.dataset.src;
}
function scheduleReadFramePrewarm() {
  if (readFramePrewarmScheduled || readFrame.getAttribute('src') || !readFrame.dataset.src) return;
  readFramePrewarmScheduled = true;
  if (typeof requestIdleCallback === 'function') {
    requestIdleCallback(() => ensureReadFrameLoaded(), { timeout: 1500 });
  } else {
    setTimeout(ensureReadFrameLoaded, 900);
  }
}

function pushToast(payload) {
  callTabBar('setToast', payload)?.catch?.(() => {});
}

function useNativeChrome(enabled, { sync = true } = {}) {
  setClass(document.documentElement, 'hwfee-native-chrome', enabled);
  if (tabsNavEl) {
    setHidden(tabsNavEl, enabled);
    const display = enabled ? 'none' : '';
    if (tabsNavEl.style.display !== display) tabsNavEl.style.display = display;
  }
  if (sync) propagateReserve();
  if (!enabled) placeGlider();
}

let lastReaderChromeKey = '';
window.hwfeeSetReaderChrome = (opts) => {
  if (!tabBarApi || nativeChromeFailed || typeof tabBarApi.setReaderChrome !== 'function') return;
  const payload = {
    visible: Boolean(opts?.visible),
    canShrink: opts?.canShrink !== false,
    canGrow: opts?.canGrow !== false,
  };
  const key = `${payload.visible ? 1 : 0}|${payload.canShrink ? 1 : 0}|${payload.canGrow ? 1 : 0}`;
  if (key === lastReaderChromeKey) return;
  lastReaderChromeKey = key;
  tabBarApi.setReaderChrome(payload)?.catch(() => { lastReaderChromeKey = ''; });
};

function fallbackChrome() {
  nativeChromeFailed = true;
  lastTabBarKey = '';
  lastTabBarPromise = null;
  lastReaderChromeKey = '';
  lastMiniDomKey = '';
  useNativeChrome(false);
  if (nowPlaying) updateMiniPlayer();
  // A bridge that applied a state but lost its reply must not leave duplicate bars.
  tabBarApi?.setState({ hidden: true }).catch(() => {});
  tabBarApi?.setReaderChrome?.({ visible: false })?.catch(() => {});
  tabBarApi?.setMiniPlayer?.({ visible: false })?.catch?.(() => {});
  tabBarApi?.setToast?.({ visible: false })?.catch?.(() => {});
}

let lastNativeMetricsKey = '';
function applyNativeMetrics(m) {
  if (nativeChromeFailed) return;
  const key = `${m?.available ? 1 : 0}|${m?.reserve}|${m?.navInset}`;
  if (key === lastNativeMetricsKey) return;
  lastNativeMetricsKey = key;
  if (!m?.available) {
    lastMiniDomKey = '';
    useNativeChrome(false);
    if (nowPlaying) updateMiniPlayer();
    return;
  }
  useNativeChrome(true, { sync: false });
  const root = document.documentElement.style;
  if (Number.isFinite(m?.reserve)) setProp(root, '--island-reserve', m.reserve + 'px');
  // The WebView is only inset below the status bar, so pages that anchor to the
  // bottom (the lesson player's dock) need the gesture bar's height explicitly.
  if (Number.isFinite(m?.navInset)) setProp(root, '--hwfee-nav-inset', m.navInset + 'px');
  propagateReserve();
}

if (tabBarApi) {
  tabBarApi.addListener('metricsChanged', applyNativeMetrics);
  tabBarApi.getMetrics()
    .then(applyNativeMetrics)
    .catch(fallbackChrome)
    .finally(() => { bootMetricsDone = true; maybeMarkNativeReady(); });
  tabBarApi.addListener('tabSelected', ({ tab }) => showTab(tab));
  tabBarApi.addListener('actionPressed', ({ action }) => {
    if (action === 'import' && state.tab === 'listen') importLessons();
    if (action === 'refresh' && state.tab === 'read') readFrame.contentWindow?.hwfeeRefreshRead?.();
  });
  tabBarApi.addListener('readerChromeAction', ({ action }) => {
    if (state.tab === 'read') readFrame.contentWindow?.hwfeeReaderChromeAction?.(action);
  });
  tabBarApi.addListener('miniPlayerAction', ({ action }) => {
    if (action === 'open') $('miniOpen')?.click();
    else if (action === 'toggle') togglePlayer();
    else if (action === 'close') $('miniClose')?.click();
  });
  tabBarApi.addListener('toastAction', ({ action }) => {
    if (action === 'undo' && typeof activeToastUndo === 'function') dismissToast(true);
  });
}

const DEFAULT_FONTS = [
  { id: 'system', label: '跟随系统', kind: 'generic', cssFamily: '', localName: '', url: '' },
  { id: 'sans-serif', label: '系统无衬线', kind: 'generic', cssFamily: 'sans-serif', localName: '', url: '' },
  { id: 'serif', label: '系统衬线', kind: 'generic', cssFamily: 'serif', localName: '', url: '' },
  { id: 'sans-serif-condensed', label: '系统窄体', kind: 'generic', cssFamily: 'sans-serif-condensed, sans-serif', localName: '', url: '' },
  { id: 'monospace', label: '系统等宽', kind: 'generic', cssFamily: 'monospace', localName: '', url: '' },
];

function readStoredFont() {
  try {
    const parsed = JSON.parse(localStorage.getItem(FONT_KEY) || 'null');
    return parsed && typeof parsed.id === 'string' && parsed.id ? parsed : null;
  } catch { return null; }
}

let availableFonts = [...DEFAULT_FONTS];
let currentFont = readStoredFont() || DEFAULT_FONTS[0];
let fontsLoaded = false;
let fontRevision = 0;

function fontStacksFor(font) {
  if (!font || !font.id || font.id === 'system') return { ui: '', serif: '', css: '' };
  if (font.kind === 'file' && font.url) {
    const esc = String(font.localName || '').replace(/['"\\]/g, '');
    const u = String(font.url).replace(/['"\\)]/g, '');
    const css = `@font-face{font-family:'HwFeeSystemFont';src:${esc ? `local('${esc}'),` : ''}url('${u}');font-display:block;}`;
    const stack = `'HwFeeSystemFont',${esc ? `"${esc}",` : ''}system-ui,-apple-system,sans-serif`;
    return { ui: stack, serif: stack, css };
  }
  if (font.cssFamily) {
    const ui = `${font.cssFamily},system-ui,-apple-system,sans-serif`;
    const serif = font.id === 'serif' ? 'serif' : `${font.cssFamily},Georgia,serif`;
    return { ui, serif, css: '' };
  }
  return { ui: '', serif: '', css: '' };
}

function applyDocumentFont(doc, stacks) {
  if (!doc?.documentElement || !doc.head) return;
  const root = doc.documentElement.style;
  const { ui, serif, css } = stacks;
  let styleEl = doc.getElementById('hwfee-custom-font');
  if (css) {
    if (!styleEl) {
      styleEl = doc.createElement('style');
      styleEl.id = 'hwfee-custom-font';
      doc.head.appendChild(styleEl);
    }
    if (styleEl.textContent !== css) styleEl.textContent = css;
  } else if (styleEl) {
    styleEl.remove();
  }
  setProp(root, '--hwfee-font-ui', ui);
  setProp(root, '--hwfee-font-serif', serif);
}

// CSS vars do not cross document boundaries — mirror the bar metrics onto each
// iframe root so their padding rules see the native bar's footprint.
function propagateReserve() {
  const root = document.documentElement.style;
  const native = document.documentElement.classList.contains('hwfee-native-chrome');
  const reserve = root.getPropertyValue('--island-reserve');
  const navInset = root.getPropertyValue('--hwfee-nav-inset');
  const stacks = fontStacksFor(currentFont);
  forEachFrameDoc((doc) => {
    const el = doc.documentElement;
    if (!el) return;
    setClass(el, 'hwfee-native-chrome', native);
    if (reserve) setProp(el.style, '--island-reserve', reserve);
    if (navInset) setProp(el.style, '--hwfee-nav-inset', navInset);
    applyDocumentFont(doc, stacks);
  });
}

let lastTabBarKey = '';
let lastTabBarPromise = null;
async function pushTabBarState() {
  // The island collapses inside a lesson player, exactly like the import button: the
  // player owns the bottom of the screen. Going back brings both of them back.
  if (!tabBarApi || nativeChromeFailed) return;
  const key = `${state.tab}|${app.classList.contains('is-immersive') ? 1 : 0}`;
  if (key === lastTabBarKey && lastTabBarPromise) return lastTabBarPromise;
  lastTabBarKey = key;
  let timer;
  const request = (async () => {
    try {
      const result = await Promise.race([
        tabBarApi.setState({ tab: state.tab, hidden: app.classList.contains('is-immersive') }),
        new Promise((_, reject) => { timer = setTimeout(() => reject(new Error('Chrome did not settle')), 2000); }),
      ]);
      if (result && result.settled === false && lastTabBarKey === key) {
        lastTabBarKey = '';
        lastTabBarPromise = null;
      }
    } catch { fallbackChrome(); }
    finally { clearTimeout(timer); }
  })();
  lastTabBarPromise = request;
  return request;
}

// ------------------------------------------------------------------ listbox

/** Shared disclosure listbox controller for the Model and Font selectors. */
function createListbox({ head, list, onBeforeOpen } = {}) {
  const setOpen = (open) => {
    if (!head || !list) return;
    if (open && list.hidden) onBeforeOpen?.();
    list.hidden = !open;
    head.setAttribute('aria-expanded', String(open));
    head.classList.toggle('is-open', open);
  };
  const setSelected = (id) => {
    if (!list) return;
    for (const row of list.children) {
      row.setAttribute('aria-selected', String(row.dataset.id === id));
    }
  };
  const render = (items, selectedId, onPick) => {
    if (!list) return;
    list.replaceChildren();
    for (const item of items) {
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'model-row' + (item.className ? ' ' + item.className : '');
      row.dataset.id = item.id;
      row.setAttribute('role', 'option');
      row.setAttribute('aria-selected', String(item.id === selectedId));
      const label = document.createElement('span');
      label.className = 'm-name';
      label.textContent = item.label;
      if (item.fontFamily) label.style.fontFamily = item.fontFamily;
      row.append(label);
      if (item.sub) {
        if (item.title) row.title = item.title;
        const sub = document.createElement('span');
        sub.className = item.subClass || 'm-id';
        sub.textContent = item.sub;
        row.append(sub);
      }
      const check = icon('check', 15);
      check.classList.add('m-check');
      row.append(check);
      row.onclick = () => onPick(item);
      list.append(row);
    }
  };
  if (head && list) {
    head.addEventListener('click', () => setOpen(list.hidden));
    head.addEventListener('keydown', (event) => {
      if (event.key === 'Escape' && !list.hidden) {
        event.preventDefault();
        setOpen(false);
        head.focus();
      } else if (event.key === 'Enter' || event.key === ' ') {
        event.preventDefault();
        setOpen(list.hidden);
      }
    });
  }
  return { setOpen, setSelected, render };
}

// ----------------------------------------------------------------------- tabs

/** The glass pill sits under whichever tab is selected. */
let lastGliderWidth = '', lastGliderTransform = '';
function placeGlider() {
  if (!glider || tabsNavEl?.hidden || document.documentElement.classList.contains('hwfee-native-chrome')) return;
  const active = tabEls.find((el) => el.classList.contains('is-active'));
  if (!active) return;
  const width = active.offsetWidth + 'px';
  const transform = `translateX(${active.offsetLeft - 5}px)`;
  // .tabs has 5px of padding, which is also the glider's left offset.
  if (width !== lastGliderWidth) { lastGliderWidth = width; glider.style.width = width; }
  if (transform !== lastGliderTransform) { lastGliderTransform = transform; glider.style.transform = transform; }
}

function showTab(name) {
  if (!paneEls.some((el) => el.dataset.pane === name)) return;

  // The native tab bar is outside the reader iframe, so its taps do not reach
  // the card's document-level outside-tap handler.
  if (state.tab === 'read') {
    try { readFrame.contentWindow?.hwfeeDismissPopover?.(); } catch {}
  }
  if (name === state.tab && bootTabResolved) return;
  if (state.tab === 'listen' && name !== 'listen') {
    // A pending frame load or chrome animation must not open a page after leaving this tab.
    ++playerNavigation;
    showPlayerWhenLoaded = false;
    listenNavigating = false;
    pendingSavedSentence = null;
    clearTimeout(playerReadyTimer);
  }

  state.tab = name;
  delete document.documentElement.dataset.bootTab;

  for (const pane of paneEls) setClass(pane, 'is-active', pane.dataset.pane === name);
  for (let i = 0; i < tabEls.length; i++) {
    const tab = tabEls[i];
    const on = tab.dataset.tab === name;
    setClass(tab, 'is-active', on);
    const glyph = tabGlyphs[i];
    if (glyph) setIcon(glyph, glyph.dataset.base + (on ? '-fill' : ''));
    tab.setAttribute('aria-selected', String(on));
  }
  setHidden(importBtn, name !== 'listen');
  if (name === 'settings') refreshSettings();
  if (name === 'read') {
    ensureReadFrameLoaded();
    void readFrame.contentWindow?.hwfeePrepareDaily?.();
  }

  if (name !== 'read') {
    window.hwfeeSetReaderChrome({ visible: false });
  } else if (readerPageOpen) {
    readFrame.contentWindow?.hwfeeSyncReaderChrome?.();
  }

  placeGlider();
  updateImmersive();
  if (name === 'listen') decorateLibrary();
  try { if (localStorage.getItem(TAB_KEY) !== name) localStorage.setItem(TAB_KEY, name); } catch {}
}

// The read iframe uses this to navigate between tabs.
window.hwfeeShowTab = showTab;

for (const tab of tabEls) {
  tab.addEventListener('click', () => showTab(tab.dataset.tab));
}

window.addEventListener('resize', placeGlider);
if (document.fonts?.ready) document.fonts.ready.then(placeGlider);

// --------------------------------------------------------------------- import

function reloadFrame(frame, url) {
  try {
    frame.contentWindow.location.replace(url);
  } catch {
    frame.src = url;
  }
}

const reloadLibrary = () => reloadFrame(listenFrame, '/listen/library.html?t=' + Date.now());

function invalidateImportedPlayer(imported) {
  if (!Array.isArray(imported) || !imported.includes(lessonDir(playerFrame.dataset.src))) return;
  // A replaced lesson has a new sentence timeline even when its URL is unchanged.
  // Keeping this iframe alive would keep using the old end times indefinitely.
  try {
    getPlayerAudio()?.pause();
    playerFrame.contentWindow?.__hwfeeFlushProgress?.();
  } catch {}
  closePlayer();
  nowPlaying = null;
  playerReady = false;
  updateMiniPlayer();
  delete playerFrame.dataset.src;
  delete playerFrame.dataset.savedClip;
  playerFrame.src = 'about:blank';
}

async function reconcileSavedImport(result, api) {
  const saved = window.__hwfeeSavedState;
  if (!result?.imported?.length || !saved?.read().length) return;
  try {
    const library = JSON.parse((await api.list()).data);
    if (!Array.isArray(library.lessons)) throw new Error('课程列表不完整');
    await saved.reconcile(library.lessons);
    window.hwfeeSavedChanged();
  } catch { toast('课程已导入，收藏核对未完成', { kind: 'error' }); }
}

function reloadRead() {
  const url = (readFrame.dataset.src || '/read/index.html') + '?t=' + Date.now();
  if (!readFrame.getAttribute('src') && readFrame.dataset.src) {
    readFrame.src = url;
    return;
  }
  reloadFrame(readFrame, url);
}

const clearReaderSessionCache = () => removeStorageKeys(READER_CACHE_KEYS);

function handleImportError(error) {
  const message = errMsg(error);
  if (/cancel|取消/.test(message)) toast('已取消导入');
  else toast('导入失败', { kind: 'error', detail: message });
}

async function finishImport(result, api) {
  const imported = result?.imported ?? [];
  const failed = result?.failed ?? [];
  if (failed.length) {
    const message = imported.length ? `导入 ${imported.length} 节，${failed.length} 节失败` : '没有导入成功';
    toast(message, { kind: 'error', detail: failed[0], ms: 6000 });
  } else if (imported.length) {
    toast(`已导入 ${imported.length} 节课`, { kind: 'success',
      detail: result?.skipped?.length ? `已跳过 ${result.skipped.length} 节已有课程` : '' });
  } else if (result?.skipped?.length) {
    toast(`已跳过 ${result.skipped.length} 节已有课程`, { kind: 'success' });
  }
  if (!imported.length) return;
  invalidateImportedPlayer(imported);
  await reconcileSavedImport(result, api);
  reloadLibrary();
}

async function importLessons() {
  const api = plugins()?.Lessons;
  if (!api) { toast('导入只在 Android app 里可用'); return; }
  if (importBtn.disabled) return;
  importBtn.classList.add('is-busy');
  importBtn.disabled = true;
  tabBarApi?.setState({ importBusy: true }).catch(() => {});
  toast('正在导入课程', { kind: 'progress', detail: '课程多的时候要等一会儿' });
  try {
    await finishImport(await api.importZip(), api);
  } catch (error) {
    handleImportError(error);
  } finally {
    importBtn.classList.remove('is-busy');
    importBtn.disabled = false;
    tabBarApi?.setState({ importBusy: false }).catch(() => {});
  }
}

importBtn.addEventListener('click', importLessons);

/** A zip shared into the app from elsewhere lands here, at boot or while running. */
async function consumeShared() {
  const api = plugins()?.Lessons;
  if (!api) return;
  try {
    const result = await api.consumeShared();
    window.hwfeeLastImport = result;
    await finishImport(result, api);
  } catch (error) {
    handleImportError(error);
  }
}

window.addEventListener('hwfee:shared', consumeShared);
setTimeout(consumeShared, 1200);

// ------------------------------------------------------- listen frame fixes

// The player has its own frame and is never unloaded by going back. "Back" only hides
// it, so a lesson keeps playing while the library is browsed; its card's round button
// turns into a pause glyph, and reopening the card returns to the same player document.
let nowPlaying = null; // { dir, title }

const glyphSvg = (body) => `<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor">${body}</svg>`;
const PLAY_GLYPH = glyphSvg('<path d="M8.2 5.6v12.8a1.2 1.2 0 0 0 1.84 1.02l10.1-6.4a1.2 1.2 0 0 0 0-2.04l-10.1-6.4A1.2 1.2 0 0 0 8.2 5.6z"/>');
const PAUSE_GLYPH = glyphSvg('<rect x="6" y="4.8" width="4.3" height="14.4" rx="1.5"/><rect x="13.7" y="4.8" width="4.3" height="14.4" rx="1.5"/>');

function lessonDir(href) {
  try {
    const path = new URL(href, location.origin + '/listen/library.html').pathname;
    return /^\/lessons\/([^/]+)\//.exec(path)?.[1] || '';
  } catch { return ''; }
}

let cachedPlayerAudio = null;
function getPlayerAudio() {
  try {
    if (cachedPlayerAudio && cachedPlayerAudio.isConnected) return cachedPlayerAudio;
    cachedPlayerAudio = playerFrame.contentDocument?.querySelector('audio') || null;
  } catch { cachedPlayerAudio = null; }
  return cachedPlayerAudio;
}

function playerPlaying() {
  try {
    const audio = getPlayerAudio();
    return Boolean(audio) && !audio.paused;
  } catch { return false; }
}

function togglePlayer() {
  if (playerFrame.dataset.savedClip === '1') { openLesson(playerFrame.dataset.src); return; }
  try {
    const audio = getPlayerAudio();
    if (!audio) return;
    if (audio.paused) audio.play().catch(() => {});
    else audio.pause();
  } catch {}
  setTimeout(() => { decorateLibrary(); updateMiniPlayer(); }, 150);
}

let miniDismissed = false;
let listenHeroScrolledPast = false;
let lastMiniPushKey = '';
let lastMiniDomKey = '';
let lastDecorateKey = '';
let lastDecoratedDoc = null;
let lastDecoratedGo = null;

function pushMiniPlayer(payload) {
  const key = payload.visible
    ? `1|${payload.title}|${payload.subtitle}|${payload.playing ? 1 : 0}|${payload.artwork}|${Math.round(payload.progress * 200)}`
    : '0';
  if (key === lastMiniPushKey) return;
  lastMiniPushKey = key;
  callTabBar('setMiniPlayer', payload)?.catch?.(() => {});
}

function updateMiniPlayer() {
  const visible = Boolean(nowPlaying?.dir) && !miniDismissed && !app.classList.contains('is-immersive')
    && playerFrame.dataset.savedClip !== '1' && (state.tab !== 'listen' || listenHeroScrolledPast);
  setHidden(miniPlayerEl, !visible);
  if (!nowPlaying) {
    lastMiniDomKey = '';
    pushMiniPlayer({
      visible: false, title: '精听', subtitle: '', playing: false, progress: 0, coverLetter: 'E', artwork: '',
    });
    return;
  }
  const title = nowPlaying.title || '精听';
  const stage = ['盲听', '精听', '对照', '再盲听'][nowPlaying.step];
  const subtitle = `第 ${nowPlaying.segment || 1} 段${stage ? ' · ' + stage : ''} · 点按返回播放器`;
  const playing = playerFrame.dataset.review !== '1' && playerPlaying();
  const duration = Number(nowPlaying.duration) || 0;
  const position = Number(nowPlaying.position) || 0;
  const progress = duration > 0 ? Math.min(1, Math.max(0, position / duration)) : 0;
  const artwork = nowPlaying.artwork || '';
  const domKey = `${title}|${subtitle}|${playing ? 1 : 0}|${artwork}|${(progress * 100).toFixed(2)}`;
  if (domKey !== lastMiniDomKey) {
    lastMiniDomKey = domKey;
    if (miniTitleEl.textContent !== title) miniTitleEl.textContent = title;
    if (miniStateEl.textContent !== subtitle) miniStateEl.textContent = subtitle;
    const glyphState = playing ? 'pause' : 'play';
    if (miniToggleEl.dataset.glyph !== glyphState) {
      miniToggleEl.innerHTML = playing ? PAUSE_GLYPH : PLAY_GLYPH;
      miniToggleEl.dataset.glyph = glyphState;
    }
    const ariaLabel = playing ? '暂停' : '播放';
    if (miniToggleEl.getAttribute('aria-label') !== ariaLabel) miniToggleEl.setAttribute('aria-label', ariaLabel);
    const widthStr = (progress * 100) + '%';
    if (miniProgressEl.style.width !== widthStr) miniProgressEl.style.width = widthStr;
    // Skip decoding fallback cover artwork when the native Compose mini-player owns display.
    if (!nativeChromeOn() && miniCoverEl.dataset.artwork !== artwork) {
      miniCoverEl.dataset.artwork = artwork;
      miniCoverEl.replaceChildren();
      if (artwork) {
        const image = document.createElement('img'); image.src = artwork; image.alt = '';
        image.onerror = () => { miniCoverEl.dataset.artwork = ''; miniCoverEl.textContent = title.trim()[0] || 'E'; };
        miniCoverEl.append(image);
      } else {
        miniCoverEl.textContent = title.trim()[0] || 'E';
      }
    }
  }
  pushMiniPlayer({
    visible,
    title,
    subtitle,
    playing,
    progress,
    coverLetter: title.trim()[0] || 'E',
    artwork,
  });
}

$('miniOpen').addEventListener('click', () => {
  if (!nowPlaying?.dir) return;
  miniDismissed = false;
  // The lesson document is still loaded; reveal it before switching tabs so the
  // library never flashes between the mini bar and the player.
  let hasPlayer = false;
  try { hasPlayer = Boolean(getPlayerAudio()); } catch {}
  if (hasPlayer) {
    playerFrame.hidden = false;
    listenFrame.hidden = true;
    showTab('listen');
    decorateLibrary();
    return;
  }
  showTab('listen');
  openLesson('/lessons/' + nowPlaying.dir + '/player.html');
});
$('miniToggle').addEventListener('click', togglePlayer);
$('miniClose').addEventListener('click', () => {
  if (playerPlaying()) togglePlayer();
  miniDismissed = true;
  updateMiniPlayer();
});

/** The playing lesson's round button becomes pause; the card itself stays a way back in. */
function decorateLibrary() {
  const doc = listenFrame.contentDocument;
  if (!doc) return;
  const playing = playerPlaying();
  const review = playerFrame.dataset.review === '1';
  try { listenFrame.contentWindow?.hwfeeUpdateLibrary?.(nowPlaying && !review ? {
    ...nowPlaying, playing,
  } : null); } catch {}
  if (!nowPlaying) { lastDecorateKey = ''; lastDecoratedDoc = doc; lastDecoratedGo = null; return; }
  const key = `${nowPlaying.dir || ''}|${playing ? 1 : 0}|${review ? 1 : 0}`;
  if (doc === lastDecoratedDoc && key === lastDecorateKey && lastDecoratedGo?.isConnected) return;
  let firstGo = null;
  for (const link of doc.querySelectorAll('a[href*="player.html"]')) {
    const active = !review && lessonDir(link.getAttribute('href')) === nowPlaying.dir;
    setClass(link, 'is-playing', active);
    const circle = link.querySelector('.go');
    if (!circle) continue;
    if (!firstGo) firstGo = circle;
    const glyphState = active && playing ? 'pause' : 'play';
    if (circle.dataset.hwfeeGlyph !== glyphState) {
      circle.innerHTML = glyphState === 'pause' ? PAUSE_GLYPH : PLAY_GLYPH;
      circle.dataset.hwfeeGlyph = glyphState;
    }
  }
  lastDecoratedDoc = doc;
  lastDecorateKey = key;
  lastDecoratedGo = firstGo;
}

async function showPlayer() {
  showPlayerWhenLoaded = true;
  const revision = ++playerNavigation;
  await updateImmersive();
  if (!showPlayerWhenLoaded || revision !== playerNavigation || state.tab !== 'listen') return;
  showPlayerWhenLoaded = false;
  playerFrame.hidden = false;
  listenFrame.hidden = true;
  updateImmersive();
}

let showPlayerWhenLoaded = false;
let playerReloads = 0;
let playerNavigation = 0;
let listenNavigating = false;
let readerPageOpen = false;
let reviewPageOpen = false;
let playerReady = false;
let playerReadyTimer = 0;
let pendingSavedSentence = null;

function playPendingSavedSentence() {
  if (!pendingSavedSentence || !playerReady) return;
  const item = pendingSavedSentence;
  pendingSavedSentence = null;
  playerFrame.contentWindow?.__hwfeeOpenSentence?.(item);
}

function waitForPlayer() {
  clearTimeout(playerReadyTimer);
  playerReadyTimer = setTimeout(() => {
    if (!showPlayerWhenLoaded || playerReady) return;
    closePlayer();
    nowPlaying = null;
    toast('课程没有打开，请重试', { kind: 'error' });
  }, 8000);
}

function openLesson(href, savedSentence = null) {
  if (!href) return;
  pendingSavedSentence = savedSentence;
  if (playerFrame.dataset.savedClip === '1') {
    const revision = ++playerNavigation;
    let stopping;
    try { stopping = listenFrame.contentWindow?.__hwfeeSaved?.pause(); } catch {}
    Promise.resolve(stopping).then(() => {
      if (revision !== playerNavigation || state.tab !== 'listen') return;
      delete playerFrame.dataset.savedClip;
      nowPlaying = null;
      const restored = new URL(href, location.origin + '/listen/library.html');
      restored.searchParams.set('resumeCheckpoint', '1');
      restored.searchParams.set('resumeAt', String(Date.now()));
      openLesson(restored.href, savedSentence);
    });
    return;
  }
  let url;
  try { url = new URL(href, location.origin + '/listen/library.html'); } catch { return; }
  const review = Boolean(savedSentence);
  const wasReview = playerFrame.dataset.review === '1';
  if (review) url.searchParams.set('review', '1');
  else if (wasReview) url.searchParams.set('resumeCheckpoint', '1');
  const dir = lessonDir(href);
  try { listenFrame.contentWindow?.__hwfeeSaved?.pause(); } catch {}
  // Same lesson: keep the document and its audio, just bring it back to the front.
  if (nowPlaying && dir && dir === nowPlaying.dir && review === wasReview && playerFrame.dataset.savedClip !== '1') {
    if (playerReady && lessonDir(playerFrame.contentWindow.location.href) === dir
        && getPlayerAudio()) { void showPlayer().then(() => { if (!playerFrame.hidden) playPendingSavedSentence(); }); }
    else { showPlayerWhenLoaded = true; updateImmersive(); waitForPlayer(); }
    return;
  }
  try {
    getPlayerAudio()?.pause();
    playerFrame.contentWindow?.__hwfeeFlushProgress?.();
  } catch {}
  delete playerFrame.dataset.savedClip;
  playerFrame.dataset.review = review ? '1' : '0';
  playerFrame.dataset.src = url.pathname + url.search + url.hash;
  nowPlaying = { dir, title: '' };
  playerReloads = 0;
  playerReady = false;
  // Keep the library on screen until the lesson has painted; an empty frame flashes white.
  showPlayerWhenLoaded = true;
  ++playerNavigation;
  updateImmersive();
  playerFrame.hidden = true;
  listenFrame.hidden = false;
  playerFrame.src = playerFrame.dataset.src;
  waitForPlayer();
}

/**
 * Last resort for a dead media pipeline: a fresh player document re-runs the audio request.
 * The shim asks for this after its in-place retries fail; capped so a lesson whose file is
 * really missing cannot loop.
 */
window.hwfeeReloadPlayer = () => {
  const src = playerFrame.dataset.src;
  if (!src || playerReloads >= 2) return false;
  playerReloads++;
  playerReady = false;
  playerFrame.src = src.split('#')[0];
  return true;
};

/** Hide the player without unloading it. Returns false when no player was open. */
function closePlayer() {
  pendingSavedSentence = null;
  if (playerFrame.hidden && !showPlayerWhenLoaded) return false;
  showPlayerWhenLoaded = false;
  clearTimeout(playerReadyTimer);
  ++playerNavigation;
  playerFrame.hidden = true;
  listenFrame.hidden = false;
  updateImmersive();
  decorateLibrary();
  try { listenFrame.contentWindow?.hwfeeRefreshSaved?.(); } catch {}
  return true;
}

window.hwfeeOpenSavedSentence = item => listenFrame.contentWindow?.__hwfeeSaved?.play(item);

window.hwfeeOpenSavedSentenceInLesson = item => {
  try {
    const lessons = JSON.parse(listenFrame.contentDocument?.getElementById('data')?.textContent || '{}').lessons || [];
    const raw = String(item.dir || '').replace(/\/$/, '');
    const id = /^\/lessons\/([^/]+)/.exec(raw)?.[1] || raw.split('/').pop();
    const lesson = lessons.find(row => row.id === id || row.dir === raw || row.legacyIds?.includes(id));
    if (!lesson?.dir) throw new Error('请重新导入对应课程');
    miniDismissed = false;
    openLesson(lesson.dir + '/player.html', item);
  } catch (error) { toast('无法打开收藏句子', { kind: 'error', detail: error.message }); }
};

window.hwfeeRemoveLesson = async lesson => {
  const api = plugins()?.Lessons;
  if (!api?.remove || !lesson?.id) { toast('删除课程只在 Android app 里可用'); return false; }
  if (!confirm(`删除“${lesson.title || '这节课'}”？本地学习记录和收藏句子也会一并清理。`)) return false;
  try {
    const result = await api.remove({ id: lesson.id });
    if (!result?.removed) throw new Error('课程不存在或已被删除');
    invalidateImportedPlayer([lesson.id]);
    const library = JSON.parse((await api.list()).data);
    await window.__hwfeeSavedState?.reconcile(library.lessons || []);
    removeStorageKeys([`cherina-lesson:${lesson.id}`, ...(lesson.legacyIds || []).map(id => `cherina-lesson:${id}`)]);
    reloadLibrary();
    toast('已删除课程', { kind: 'success' });
    return true;
  } catch (error) { toast('删除课程失败', { kind: 'error', detail: error.message }); return false; }
};

window.hwfeeSavedUnavailable = (source, item) => {
  if (source !== playerFrame.contentWindow) return;
  window.__hwfeeSavedState?.remove(item);
  closePlayer();
  window.hwfeeSavedChanged();
};

window.hwfeeClosePlayer = closePlayer;
window.hwfeeSavedChanged = () => { try { listenFrame.contentWindow?.hwfeeRefreshSaved?.(); } catch {} };
window.hwfeeBeforeSavedClip = () => {
  try {
    getPlayerAudio()?.pause();
    playerFrame.contentWindow?.__hwfeeFlushProgress?.();
    playerFrame.dataset.savedClip = '1';
  } catch {}
};

// Library CSS fixes (island clearance, cover stacking) are injected while the
// page is served by LessonServer, so they survive the library's own reloads.
function wireListenFrame() {
  listenNavigating = false;
  reviewPageOpen = false;
  propagateReserve();
  if (bootTabResolved) syncAppearanceDocuments();
  updateImmersive();
  if (bootTabResolved && state.tab === 'listen') {
    bootPaneReady = true;
    maybeMarkNativeReady();
  }
  try {
    const doc = listenFrame.contentDocument;
    if (doc?.body && doc.body.dataset.hwfeeLessons !== '1') {
      doc.body.dataset.hwfeeLessons = '1';
      listenHeroScrolledPast = (doc.defaultView?.scrollY || 0) > 230;
      doc.defaultView?.addEventListener('scroll', () => {
        const passed = (doc.defaultView?.scrollY || 0) > 230;
        if (passed === listenHeroScrolledPast) return;
        listenHeroScrolledPast = passed;
        updateMiniPlayer();
      }, { passive: true });
      // Lesson links would otherwise navigate the library frame itself; the player frame
      // has to own the document so going back leaves the audio alone.
      doc.addEventListener('click', (event) => {
        const link = event.target.closest?.('a[href*="player.html"],a[href*="handout.html"]');
        if (!link) return;
        event.preventDefault();
        event.stopPropagation();
        if (link.getAttribute('href').includes('handout.html')) {
          listenNavigating = true;
          updateImmersive().then(() => {
            if (listenNavigating) listenFrame.contentWindow.location.href = link.href;
          });
          return;
        }
        const circle = event.target.closest?.('.go');
        const isHere = playerFrame.dataset.review !== '1' && nowPlaying && lessonDir(link.getAttribute('href')) === nowPlaying.dir;
        // The round button is the transport for the lesson that is open: tap pauses,
        // the card around it is still the way back into the player.
        if (circle && isHere && getPlayerAudio()) {
          togglePlayer();
          return;
        }
        openLesson(link.getAttribute('href'));
      }, true);
    }
  } catch {}
  decorateLibrary();
}

listenFrame.addEventListener('load', wireListenFrame);
window.hwfeeListenReady = (source) => {
  if (source === listenFrame.contentWindow) wireListenFrame();
};
// Images may still be pending: links need their handlers as soon as the DOM is usable.
if (['interactive', 'complete'].includes(listenFrame.contentDocument?.readyState)) wireListenFrame();

window.hwfeePlayerReady = (source) => {
  if (source !== playerFrame.contentWindow || playerReady) return;
  if (!nowPlaying || lessonDir(source.location.href) !== nowPlaying.dir) return;
  if (!getPlayerAudio()) return;
  playerReady = true;
  clearTimeout(playerReadyTimer);
  propagateReserve();
  try {
    const title = playerFrame.contentDocument?.title || '';
    if (nowPlaying && title) nowPlaying.title = title;
  } catch {}
  if (showPlayerWhenLoaded) {
    void showPlayer().then(() => { if (!playerFrame.hidden) playPendingSavedSentence(); });
  }
  decorateLibrary();
};
playerFrame.addEventListener('load', () => {
  cachedPlayerAudio = null;
  window.hwfeePlayerReady(playerFrame.contentWindow);
});

function onReadFrameReady() {
  propagateReserve();
  if (bootTabResolved) syncAppearanceDocuments();
  if (bootTabResolved && state.tab === 'read') {
    bootPaneReady = true;
    maybeMarkNativeReady();
  }
}
window.hwfeeReadReady = (source) => { if (source === readFrame.contentWindow) onReadFrameReady(); };
readFrame.addEventListener('load', onReadFrameReady);

// Android back: the native layer calls this before finishing the activity.
// true = handled; false = let the system background the task.
window.hwfeeBack = () => {
  try {
    if (state.tab === 'read' && readFrame.contentWindow?.hwfeeReadBack?.()) return true;
    if (state.tab === 'listen') {
      if (!listenFrame.hidden && listenFrame.contentWindow?.hwfeeCloseReview?.()) return true;
      if (listenNavigating) { listenNavigating = false; updateImmersive(); return true; }
      if (closePlayer()) return true;
      const path = listenFrame.contentWindow?.location?.pathname || '';
      if (path && !/library\.html$/.test(path)) {
        listenFrame.contentWindow.history.back();
        return true;
      }
    }
    if (state.tab !== 'listen') { showTab('listen'); return true; }
  } catch {}
  return false;
};

/** 'player' while a lesson player is on screen, 'page' for a handout or any other lesson page. */
function lessonPageOpen() {
  if (state.tab === 'read') return readerPageOpen ? 'reader' : '';
  if (state.tab !== 'listen') return '';
  if (reviewPageOpen) return 'review';
  if (showPlayerWhenLoaded || !playerFrame.hidden) return 'player';
  if (listenNavigating) return 'page';
  try {
    const path = listenFrame.contentWindow?.location?.pathname || '';
    if (path && !/\/listen\/library\.html$/.test(path)) return 'page';
  } catch {}
  return '';
}

function updateImmersive() {
  // A player and a handout both own the bottom of the screen. One class drives both the
  // island and the import button, from one state change, so they cannot drift apart.
  setClass(app, 'is-immersive', lessonPageOpen() !== '');
  updateMiniPlayer();
  return pushTabBarState();
}

window.hwfeeReadView = (open) => {
  readerPageOpen = Boolean(open);
  return updateImmersive();
};
window.hwfeeReviewView = (open) => {
  if (open && state.tab !== 'listen') showTab('listen');
  reviewPageOpen = Boolean(open);
  return updateImmersive();
};
window.hwfeeReadBusy = (busy) => tabBarApi?.setState({ refreshBusy: Boolean(busy) }).catch(() => {});
window.hwfeePlayerState = (detail) => {
  if (!nowPlaying || detail.dir !== nowPlaying.dir) return;
  if (detail.playing) miniDismissed = false;
  Object.assign(nowPlaying, detail);
  decorateLibrary();
  updateMiniPlayer();
};

// ------------------------------------------------------------------- settings

// Official defaults as of 2026-11-02. A saved key can refresh the current provider's list.
const DEEPSEEK_BASE = 'https://api.deepseek.com';
const DEEPSEEK_MODELS = [
  { id: 'deepseek-flash', name: 'DeepSeek V4.1 Flash' },
  { id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro' },
];
let llmConfig = null;
let modelCache = null;
let modelsLoading = false;
let llmRevision = 0;

function comparableBase(value) {
  const source = String(value || '').trim() || DEEPSEEK_BASE;
  try {
    const url = new URL(source);
    if (url.protocol === 'https:' && url.hostname === 'api.deepseek.com'
        && (!url.port || url.port === '443') && !url.username && !url.password
        && !url.search && !url.hash && ['', '/', '/v1', '/v1/'].includes(url.pathname)) return DEEPSEEK_BASE;
  } catch {}
  return source.replace(/\/+$/, '');
}

function presetsFor(base) {
  try {
    const url = new URL(base);
    return url.protocol === 'https:' && url.hostname === 'api.deepseek.com'
      && (!url.port || url.port === '443') ? DEEPSEEK_MODELS : [];
  } catch { return []; }
}

const selectedModel = () => $('llmModel').value.trim();

const modelPicker = createListbox({ head: $('llmModelHead'), list: $('llmModelList') });

function renderModelOptions(models, selected) {
  const found = models.some((model) => model.id === selected);
  const nameFor = (id) => (id === ''
    ? '手动输入模型 ID'
    : (models.find((model) => model.id === id)?.name || id));
  const pick = (id, { focus = false } = {}) => {
    modelPicker.setSelected(id);
    $('llmModel').value = id;
    $('llmModelCurrent').textContent = nameFor(id);
    $('llmManualField').hidden = Boolean(id);
    if (focus) {
      modelPicker.setOpen(false);
      if (!id) $('llmModel').focus();
    }
  };
  const items = [
    ...models.map((model) => ({
      id: model.id,
      label: model.name,
      sub: model.name === model.id ? '' : model.id,
      subClass: 'm-id',
      title: model.name === model.id ? '' : model.id,
    })),
    { id: '', label: '手动输入模型 ID', className: 'is-manual' },
  ];
  modelPicker.render(items, found ? selected : '', (item) => pick(item.id, { focus: true }));
  pick(found ? selected : '');
  $('llmModel').value = selected || '';
  if (!found) $('llmModelCurrent').textContent = selected || '未选择';
  $('llmManualField').hidden = found;
}

$('llmModelRefresh').addEventListener('click', () => void saveLlmConfig({ refreshModels: true }));

async function refreshModelList() {
  const hint = $('llmModelsHint');
  const api = plugins()?.Llm;
  if (!api) { hint.textContent = '模型列表仅在 app 内可用'; return; }
  if (!llmConfig?.has) { hint.textContent = '请先保存 API Key，再更新模型列表'; return; }
  if ($('llmKey').value.trim() || comparableBase($('llmBase').value) !== comparableBase(llmConfig.baseUrl)) {
    hint.textContent = '请先保存修改的密钥和接口地址';
    return;
  }
  if (modelsLoading) return;
  const requestedBase = llmConfig.baseUrl;
  const requestedRevision = llmRevision;
  modelsLoading = true;
  $('llmModelRefresh').disabled = true;
  hint.textContent = '正在获取模型列表…';
  try {
    const result = await api.listModels();
    if (!llmConfig || llmConfig.baseUrl !== requestedBase || requestedRevision !== llmRevision) return;
    if ($('llmKey').value.trim() || comparableBase($('llmBase').value) !== comparableBase(requestedBase)) {
      hint.textContent = '请先保存修改的密钥和接口地址';
      return;
    }
    const models = Array.isArray(result?.models) ? result.models.filter((model) =>
      model && typeof model.id === 'string' && model.id.trim() && typeof model.name === 'string') : [];
    modelCache = { base: requestedBase, models };
    renderModelOptions(models, selectedModel());
    hint.textContent = models.length ? '' : '接口没有返回模型，可以手动输入模型 ID';
  } catch (error) {
    if (llmConfig?.baseUrl === requestedBase) hint.textContent = '获取模型失败：' + error.message;
  } finally {
    modelsLoading = false;
    $('llmModelRefresh').disabled = false;
    if (requestedRevision !== llmRevision && llmConfig?.has) void refreshModelList();
  }
}

async function refreshShanbayState() {
  const el = $('shanbayState');
  const api = plugins()?.Shanbay;
  if (!api) { setBadge(el, '仅 app 内可用'); return; }
  try {
    const { has } = await api.hasCookie();
    setBadge(el, has ? '已连接' : '未连接', has);
    $('shanbayLogin').textContent = has ? '重新登录' : '网页登录';
    $('shanbayLogin').classList.toggle('is-primary', !has);
    $('shanbayClear').disabled = !has;
    $('shanbayClear').hidden = !has;
  } catch (error) {
    setBadge(el, '状态读取失败：' + error.message);
  }
}

async function refreshLlmState() {
  const el = $('llmState');
  const api = plugins()?.Llm;
  if (!api) { setBadge(el, '仅 app 内可用'); return; }
  try {
    const config = await api.getConfig();
    const previous = llmConfig;
    const preserveDraft = Boolean(previous && ($('llmKey').value.trim()
      || comparableBase($('llmBase').value) !== comparableBase(previous.baseUrl)
      || selectedModel() !== (previous.model || '')));
    llmConfig = config;
    $('autoTranslate').checked = Boolean(config.autoTranslate);
    $('autoTranslate').disabled = typeof api.setPreferences !== 'function';
    setBadge(el, config.hasShanbay ? '扇贝优先' : config.has ? '个人 API' : '未配置',
      Boolean(config.canTranslate ?? config.has));
    const selected = (modelCache?.base === config.baseUrl ? modelCache.models : presetsFor(config.baseUrl))
      ?.find((m) => m.id === config.model);
    $('apiModelName').textContent = config.has ? (selected?.name || config.model || '已配置') : '未配置';
    $('llmClear').hidden = !config.has;
    $('llmKey').classList.toggle('has-saved-key', Boolean(config.has));
    $('llmKey').placeholder = config.has ? '••••••••••••' : 'sk-…';
    if (!preserveDraft) {
      $('llmBase').value = config.baseUrl || '';
      const cached = modelCache?.base === config.baseUrl ? modelCache.models : null;
      renderModelOptions(cached ?? presetsFor(config.baseUrl), config.model || '');
      $('llmModelsHint').textContent = config.has && !cached ? '正在获取模型列表…' : '';
      if (config.has && !cached) void refreshModelList();
    }
  } catch (error) {
    setBadge(el, '状态读取失败：' + error.message);
  }
}

const updateController = createUpdateController({ api: plugins()?.AppUpdate ?? null, doc: document, notify: toast });

function refreshSettings() {
  refreshShanbayState();
  refreshLlmState();
  if (!fontsLoaded) void loadFonts();
  void refreshUsage();
  void updateController.open();
}

// ------------------------------------------------------------------- usage card

// Keep the last good snapshots: a failed re-read must not blank the card.
let usageSnapshot = null;
let balanceSnapshot = null;
let usageLoading = false;
let usageRevision = 0, usageQueued = false, usageForceQueued = false;

function invalidateUsage() {
  usageRevision++;
  usageSnapshot = null; balanceSnapshot = null;
  renderUsage();
}

const CURRENCY_MARK = { CNY: '¥', USD: '$' };
const moneyText = (info) => `${CURRENCY_MARK[info.currency] ?? info.currency + ' '}${info.totalBalance}`;
const compactNum = (n) => (n == null ? '—' : n >= 1000 ? (n / 1000).toFixed(1).replace(/\.0$/, '') + 'k' : String(n));
const fmtTime = (ms) => { try { return SHANGHAI_TIME_FMT.format(new Date(ms)); } catch { return ''; } };

const BALANCE_ERRORS = {
  NO_API_KEY: '保存 API Key 后可查询余额',
  UNSUPPORTED_PROVIDER: '仅 DeepSeek 官方端点支持余额查询',
  NO_BRIDGE: '余额查询需要新版 App',
  CONFIG_CHANGED: '配置已变更，请重新读取',
};
const balanceErrorText = (error) => BALANCE_ERRORS[error?.code] ?? '查询失败：' + errMsg(error);

function quotaResetText(value) {
  if (!value) return '账号共享额度';
  const date = new Date(value);
  if (!Number.isFinite(date.getTime())) return String(value);
  const day = SHANGHAI_DAY_FMT.format(date);
  const today = SHANGHAI_DAY_FMT.format(new Date());
  const tomorrow = SHANGHAI_DAY_FMT.format(new Date(Date.now() + 86400000));
  const prefix = day === today ? '今日' : day === tomorrow ? '明日' : `${Number(day.slice(5, 7))}月${Number(day.slice(8))}日`;
  return `${prefix} ${fmtTime(date.getTime())} 重置`;
}

function renderUsage({ usageError = null, balanceError = null, quotaError = null } = {}) {
  const u = usageSnapshot;
  const sb = u?.shanbay;
  const quota = sb?.remainingPercent;
  $('usageQuotaFill').style.width = (quota ?? 0) + '%';
  $('usageQuotaFill').parentElement.setAttribute('aria-valuenow', String(quota ?? 0));
  if (!u) {
    $('usageQuotaVal').textContent = '—';
    $('usageQuotaSub').textContent = usageError ? '读取失败：' + usageError.message : '读取中…';
  } else if (!sb?.connected) {
    $('usageQuotaVal').textContent = '未连接';
    $('usageQuotaSub').textContent = '连接扇贝后开始记录额度';
  } else if (quota == null) {
    $('usageQuotaVal').textContent = '未获取';
    $('usageQuotaSub').textContent = '点击重新读取查询额度';
  } else {
    const remaining = document.createElement('small');
    remaining.textContent = '剩余';
    $('usageQuotaVal').replaceChildren(remaining, document.createTextNode(`${quota}%`));
    $('usageQuotaSub').textContent = quotaResetText(sb.quotaResetAt);
  }
  if (usageError && !quotaError) $('usageQuotaSub').textContent = '读取失败：' + usageError.message + ' · 已保留上次记录';
  if (quotaError) $('usageQuotaSub').textContent = '查询失败：' + quotaError.message + (quota == null ? '' : ' · 已保留旧值');

  const b = balanceSnapshot;
  const infos = Array.isArray(b?.balanceInfos) ? b.balanceInfos : [];
  if (!b || balanceError) {
    if (!b) {
      $('usageBalanceVal').textContent = '—';
      $('usageBalanceComp').textContent = balanceError ? balanceErrorText(balanceError) : '读取中…';
    } else {
      // Keep the stale amount; just annotate it.
      $('usageBalanceComp').textContent = balanceErrorText(balanceError) + ` · 上方为 ${fmtTime(b.observedAt)} 的旧值`;
    }
  } else {
    $('usageBalanceVal').textContent = infos.length ? infos.map(moneyText).join(' · ') : '—';
    const bi = infos[0];
    const parts = [];
    if (bi) {
      const mark = CURRENCY_MARK[bi.currency] ?? bi.currency + ' ';
      const amount = (value) => (/^0(\.0+)?$/.test(String(value)) ? '0' : value);
      if (bi.toppedUpBalance != null) parts.push(`充值 ${mark}${amount(bi.toppedUpBalance)}`);
      if (bi.grantedBalance != null) parts.push(`赠送 ${mark}${amount(bi.grantedBalance)}`);
    }
    if (!b.isAvailable) parts.push('余额不可用');
    if (b.cached) parts.push('缓存');
    $('usageBalanceComp').textContent = parts.join(' · ');
  }

  const time = $('usageQuotaTime');
  const usageAt = sb?.usageAt;
  time.hidden = usageAt == null;
  time.textContent = usageAt == null ? '' : `${fmtTime(usageAt)} 更新`;
  time.title = usageAt == null ? '' : new Date(usageAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' });

  const t = u?.llm?.stats;
  if (u && u.llm?.configured === false) {
    $('usageTokensVal').textContent = '—';
    $('usageTokensComp').textContent = '配置个人 API 后开始统计';
  } else if (!u) {
    $('usageTokensVal').textContent = '—';
    $('usageTokensComp').textContent = usageError ? '读取失败' : '读取中…';
  } else {
    $('usageTokensVal').textContent = t?.totalTokens != null ? compactNum(t.totalTokens) : '—';
    const parts = [];
    if (t?.inputTokens != null) parts.push(`输入 ${compactNum(t.inputTokens)}`);
    if (t?.outputTokens != null) parts.push(`输出 ${compactNum(t.outputTokens)}`);
    if (t?.cachedInputTokens != null) parts.push(`缓存 ${compactNum(t.cachedInputTokens)}`);
    $('usageTokensComp').textContent = parts.length ? parts.join(' · ') : '暂无用量记录';
  }

  const s = u?.shanbay?.stats ?? {}, l = u?.llm?.stats ?? {}, p = u?.pretranslation ?? {};
  const counters = {
    usageRequests: u ? (s.requests ?? 0) + (l.requests ?? 0) : '—',
    usageCacheHits: u ? (s.cacheHits ?? 0) + (l.cacheHits ?? 0) : '—',
    usagePrepared: u ? p.completedSentences ?? 0 : '—',
    usageAnalyzed: u ? p.analyzedSentences ?? 0 : '—',
  };
  for (const [id, value] of Object.entries(counters)) $(id).textContent = String(value);
  $('usageFoot').title = u?.recording?.available === false ? '部分历史记录不完整' : '仅统计本机记录';
}

async function refreshUsage({ force = false } = {}) {
  if (usageLoading) { usageQueued = true; usageForceQueued ||= force; return; }
  const api = plugins()?.Llm;
  if (typeof api?.getUsage !== 'function' && typeof api?.getDeepSeekBalance !== 'function') {
    $('usageQuotaVal').textContent = '—';
    $('usageQuotaSub').textContent = '用量统计需要新版 App';
    $('usageBalanceComp').textContent = '余额查询需要新版 App';
    $('usageTokensComp').textContent = '—';
    for (const id of ['usageRequests', 'usageCacheHits', 'usagePrepared', 'usageAnalyzed']) $(id).textContent = '—';
    $('usageFoot').title = '仅 app 内可用';
    return;
  }
  usageLoading = true;
  const revision = usageRevision;
  $('usageRefresh').disabled = true;
  $('usageRefresh').textContent = '读取中…';
  const [u, b, q] = await Promise.allSettled([
    typeof api.getUsage === 'function'
      ? getUsage({ days: 30 }) : Promise.reject(Object.assign(new Error('需要新版 App'), { code: 'NO_BRIDGE' })),
    typeof api.getDeepSeekBalance === 'function'
      ? getDeepSeekBalance({ forceRefresh: force }) : Promise.resolve(balanceSnapshot),
    typeof api.getShanbayQuota === 'function'
      ? getShanbayQuota({ forceRefresh: force })
      : Promise.reject(new Error('额度查询需要新版 App')),
  ]);
  usageLoading = false;
  $('usageRefresh').disabled = false;
  $('usageRefresh').textContent = '重新读取';
  if (revision === usageRevision) {
    if (u.status === 'fulfilled') usageSnapshot = u.value;
    if (q.status === 'fulfilled' && q.value) {
      // The quota reply carries only the percentage; keep the request/cache counters
      // the usage snapshot already reported for this account.
      usageSnapshot = { ...(usageSnapshot ?? {}), shanbay: { ...(usageSnapshot?.shanbay ?? {}), ...q.value } };
    }
    if (q.status === 'rejected' && q.reason?.code === 'CONFIG_CHANGED' && usageSnapshot) {
      usageSnapshot = { ...usageSnapshot, shanbay: null };
    }
    if (b.status === 'fulfilled' && b.value) balanceSnapshot = b.value;
    if (b.status === 'rejected' && b.reason?.code === 'CONFIG_CHANGED') balanceSnapshot = null;
    renderUsage({
      usageError: u.status === 'rejected' ? u.reason : null,
      balanceError: b.status === 'rejected' ? b.reason : null,
      quotaError: q.status === 'rejected' ? q.reason : null,
    });
  }
  if (usageQueued || revision !== usageRevision) {
    const forceNext = usageForceQueued;
    usageQueued = false; usageForceQueued = false;
    void refreshUsage({ force: forceNext });
  }
}

$('usageRefresh').addEventListener('click', () => void refreshUsage({ force: true }));

window.hwfeePretranslationStatus = (message, { error, notify = false } = {}) => {
  $('pretranslationState').textContent = error ? '未完成 · 已暂停自动重试' : message || '自动缓存今日译文与分析 · 缓存 30 天';
  $('pretranslationRetry').hidden = !error;
  $('pretranslationDetail').hidden = !error;
  $('pretranslationDetail').textContent = error ? '本次未完成：' + error : '';
  if (error && notify) toast('文章预加载未完成', { kind: 'error', background: true,
    detail: error + '；已完成的翻译和分析保留在缓存中' });
};

$('pretranslationRetry').addEventListener('click', () => {
  void readFrame.contentWindow?.hwfeePrepareDaily?.({ forceTranslation: true });
});

$('autoTranslate').addEventListener('change', async (event) => {
  const input = event.target;
  const api = plugins()?.Llm;
  if (!api?.setPreferences) { input.checked = false; toast('请先安装新版 App'); return; }
  input.disabled = true;
  try {
    llmConfig = await api.setPreferences({ autoTranslate: input.checked });
    input.checked = Boolean(llmConfig.autoTranslate);
    $('pretranslationRetry').hidden = true;
    $('pretranslationState').textContent = input.checked
      ? ((llmConfig.canTranslate ?? llmConfig.has) ? '正在准备今日文章…' : '连接扇贝或配置回退 API 后开始预加载') : '已关闭自动预加载';
    if (input.checked) void readFrame.contentWindow?.hwfeePrepareDaily?.({ forceTranslation: true });
  } catch (error) {
    input.checked = !input.checked;
    toast('保存失败', { kind: 'error', detail: error.message });
  } finally { input.disabled = false; }
});

// --------------------------------------------------------------- appearance

const APPEARANCE_MODES = ['system', 'light', 'dark'];
const appearanceSeg = $('appearanceSeg');
const appearanceButtons = [...appearanceSeg.querySelectorAll('[data-mode]')];
let appearanceSnapshot = { mode: 'system', dark: false };
let appearanceAvailable = false;
let appearanceBusy = false;
let appearanceRevision = 0;
const appearanceMedia = new WeakMap();

// WebView may retain its original prefers-color-scheme after a DayNight change.
// Select each document's existing palette directly; never reload a playing lesson.
function applyDocumentAppearance(doc, dark) {
  if (!doc?.documentElement) return;
  doc.documentElement.style.colorScheme = dark ? 'dark' : 'light';
  const visit = (rules) => {
    for (const rule of rules) {
      if (rule.media) {
        const original = appearanceMedia.get(rule) || rule.media.mediaText;
        const match = /^\(prefers-color-scheme:\s*(dark|light)\)$/.exec(original);
        if (match) {
          appearanceMedia.set(rule, original);
          rule.media.mediaText = (match[1] === 'dark') === dark ? 'all' : 'not all';
        }
      }
      if (rule.cssRules) visit(rule.cssRules);
    }
  };
  for (const sheet of doc.styleSheets) {
    try { visit(sheet.cssRules); } catch { /* A foreign sheet cannot be inspected. */ }
  }
}

function syncAppearanceDocuments() {
  applyDocumentAppearance(document, appearanceSnapshot.dark);
  forEachFrameDoc((doc) => applyDocumentAppearance(doc, appearanceSnapshot.dark));
}

function syncFontDocuments() {
  const stacks = fontStacksFor(currentFont);
  applyDocumentFont(document, stacks);
  forEachFrameDoc((doc) => applyDocumentFont(doc, stacks));
}

const syncAllDocuments = () => { syncAppearanceDocuments(); syncFontDocuments(); };
for (const frame of FRAMES) frame.addEventListener('load', syncAllDocuments);
window.addEventListener('load', syncAllDocuments);

function paintAppearanceSeg(mode) {
  const index = Math.max(0, APPEARANCE_MODES.indexOf(mode));
  appearanceSeg.dataset.active = String(index);
  appearanceSeg.style.setProperty('--seg-index', String(index));
  for (const button of appearanceButtons) {
    const selected = button.dataset.mode === APPEARANCE_MODES[index];
    button.setAttribute('aria-checked', String(selected));
    button.tabIndex = selected ? 0 : -1;
  }
}

function syncAppearanceDisabled() {
  const disabled = !appearanceAvailable || appearanceBusy;
  appearanceSeg.classList.toggle('is-disabled', !appearanceAvailable);
  for (const button of appearanceButtons) button.disabled = disabled;
}

function renderAppearance(snapshot, available = true) {
  appearanceSnapshot = snapshot;
  appearanceAvailable = available;
  syncAppearanceDocuments();
  paintAppearanceSeg(snapshot.mode);
  syncAppearanceDisabled();
  $('appearanceState').textContent = !available ? '仅 App 内可手动切换'
    : snapshot.mode === 'system' ? `跟随系统 · 当前${snapshot.dark ? '深色' : '浅色'}`
      : snapshot.dark ? '已固定为深色' : '已固定为浅色';
}

async function loadAppearance() {
  if (typeof tabBarApi?.getAppearance !== 'function') {
    appearanceBusy = false;
    renderAppearance({ mode: 'system', dark: Boolean(window.matchMedia?.('(prefers-color-scheme: dark)').matches) }, false);
    bootAppearanceDone = true;
    maybeMarkNativeReady();
    return;
  }
  const revision = ++appearanceRevision;
  try {
    const snapshot = await tabBarApi.getAppearance();
    if (revision === appearanceRevision) { appearanceBusy = false; renderAppearance(snapshot); }
  } catch {
    if (revision === appearanceRevision) { appearanceBusy = false; renderAppearance(appearanceSnapshot, false); }
  } finally {
    bootAppearanceDone = true;
    maybeMarkNativeReady();
  }
}

async function changeAppearance(mode) {
  if (typeof tabBarApi?.setAppearance !== 'function' || !APPEARANCE_MODES.includes(mode)) return;
  if (mode === appearanceSnapshot.mode && !appearanceBusy) return;
  const previous = appearanceSnapshot;
  const revision = ++appearanceRevision;
  appearanceBusy = true;
  paintAppearanceSeg(mode);
  syncAppearanceDisabled();
  try {
    const snapshot = await tabBarApi.setAppearance({ mode });
    if (revision === appearanceRevision) { appearanceBusy = false; renderAppearance(snapshot); }
  } catch (error) {
    if (revision === appearanceRevision) { appearanceBusy = false; renderAppearance(previous); }
    toast('外观切换失败', { kind: 'error', detail: error.message });
  } finally {
    if (revision === appearanceRevision) { appearanceBusy = false; syncAppearanceDisabled(); }
  }
}

appearanceSeg.addEventListener('click', (event) => {
  const button = event.target.closest?.('[data-mode]');
  if (button && !button.disabled) void changeAppearance(button.dataset.mode);
});
appearanceSeg.addEventListener('keydown', (event) => {
  if (appearanceBusy || !appearanceAvailable) return;
  const len = APPEARANCE_MODES.length;
  const current = Math.max(0, APPEARANCE_MODES.indexOf(appearanceSnapshot.mode));
  const next = {
    ArrowRight: (current + 1) % len,
    ArrowDown: (current + 1) % len,
    ArrowLeft: (current + len - 1) % len,
    ArrowUp: (current + len - 1) % len,
    Home: 0,
    End: len - 1,
  }[event.key];
  if (next === undefined) return;
  event.preventDefault();
  const mode = APPEARANCE_MODES[next];
  void changeAppearance(mode);
  appearanceSeg.querySelector(`[data-mode="${mode}"]`)?.focus();
});
window.hwfeeAppearanceChanged = loadAppearance;
window.matchMedia?.('(prefers-color-scheme: dark)').addEventListener('change', () => {
  if (appearanceSnapshot.mode === 'system') void loadAppearance();
});

// --------------------------------------------------------------- system font

function storeFont(font) {
  try {
    if (!font || !font.id || font.id === 'system') localStorage.removeItem(FONT_KEY);
    else localStorage.setItem(FONT_KEY, JSON.stringify({
      id: font.id,
      label: font.label || font.id,
      kind: font.kind || 'generic',
      cssFamily: font.cssFamily || '',
      localName: font.localName || '',
      url: font.url || '',
    }));
  } catch {}
}

function commitFont(font) {
  currentFont = font;
  storeFont(font);
  syncFontDocuments();
  renderFontOptions();
}

const FONT_KIND_LABELS = { xml: '系统', file: '设备' };
const fontPicker = createListbox({
  head: $('fontHead'),
  list: $('fontList'),
  onBeforeOpen: () => { if (!fontsLoaded) void loadFonts(); },
});

function renderFontOptions() {
  const items = availableFonts.map((font) => ({
    id: font.id,
    label: font.label || font.id,
    className: 'font-row',
    fontFamily: font.kind !== 'file' ? font.cssFamily : '',
    sub: FONT_KIND_LABELS[font.kind] || '',
    subClass: 'm-tag',
  }));
  fontPicker.render(items, currentFont.id, (item) => {
    fontPicker.setOpen(false);
    void selectFont(item.id);
  });
  const label = currentFont?.label || '跟随系统';
  const stateEl = $('fontState');
  const currentEl = $('fontCurrent');
  if (stateEl) stateEl.textContent = label;
  if (currentEl) currentEl.textContent = label;
}

async function loadFonts() {
  const revision = ++fontRevision;
  if (typeof tabBarApi?.getFont !== 'function') {
    availableFonts = [...DEFAULT_FONTS];
    const stored = readStoredFont();
    fontsLoaded = true;
    commitFont(availableFonts.find((f) => f.id === stored?.id) || DEFAULT_FONTS[0]);
    return;
  }
  try {
    const result = await tabBarApi.getFont();
    if (revision !== fontRevision) return;
    const list = Array.isArray(result?.fonts) ? result.fonts.filter((f) => f && typeof f.id === 'string' && f.id) : [];
    availableFonts = list.length ? list : [...DEFAULT_FONTS];
    const selected = result?.selected && availableFonts.find((f) => f.id === result.selected.id);
    fontsLoaded = true;
    commitFont(selected || availableFonts[0]);
  } catch {
    if (revision !== fontRevision) return;
    renderFontOptions();
  }
}

async function selectFont(id) {
  const next = availableFonts.find((f) => f.id === id);
  if (!next || next.id === currentFont.id) return;
  const previous = currentFont;
  const revision = ++fontRevision;
  commitFont(next);
  if (typeof tabBarApi?.setFont !== 'function') return;
  try {
    const result = await tabBarApi.setFont({ id });
    if (revision !== fontRevision) return;
    if (result?.selected?.id) {
      commitFont(availableFonts.find((f) => f.id === result.selected.id) || result.selected);
    }
  } catch (error) {
    if (revision !== fontRevision) return;
    commitFont(previous);
    toast('字体切换失败', { kind: 'error', detail: error.message });
  }
}

renderFontOptions();
syncFontDocuments();

const prepareDaily = () => { void readFrame.contentWindow?.hwfeePrepareDaily?.(); };
window.hwfeeAppResumed = () => { prepareDaily(); void loadAppearance(); };
window.addEventListener('focus', prepareDaily);
document.addEventListener('visibilitychange', () => { if (!document.hidden) prepareDaily(); });

const refreshReaderAfterAuth = () => {
  invalidateUsage();
  clearReaderSessionCache();
  reloadRead();
};

$('shanbayLogin').addEventListener('click', async () => {
  const api = plugins()?.Shanbay;
  if (!api) { toast('仅 app 内可用'); return; }
  try {
    const result = await api.login();
    if (result?.connected) {
      toast('已连接扇贝', { kind: 'success' });
      refreshReaderAfterAuth();
    } else {
      toast('没有拿到登录态', { kind: 'error', detail: '可以再试，或改用粘贴 Cookie' });
    }
    refreshSettings();
  } catch (error) {
    toast('登录失败', { kind: 'error', detail: error.message });
  }
});

// Extract the cookie here instead of importing the reader's whole data layer and decoder.
function cookieFromInput(input) {
  let text = String(input || '').trim();
  if (text.startsWith('{')) {
    try {
      const json = JSON.parse(text);
      const object = json['请求 Cookie'] || json.cookies || json;
      text = Object.entries(object).filter(([key]) => ['auth_token', 'csrftoken', '_c_WBKFRo'].includes(key))
        .map(([key, value]) => key + '=' + value).join('; ');
    } catch { throw new Error('Cookie JSON 格式无效'); }
  }
  const patterns = [/(?:^|\s)(?:-b|--cookie)\s+\$?'([^']+)'/i,
    /(?:^|\s)(?:-b|--cookie)\s+"([^"]+)"/i,
    /(?:^|\s)(?:-H|--header)\s+\$?'cookie:\s*([^']+)'/i,
    /(?:^|\s)(?:-H|--header)\s+"cookie:\s*([^"]+)"/i];
  const cookie = patterns.map((pattern) => text.match(pattern)?.[1]).find(Boolean) || text.replace(/^cookie:\s*/i, '');
  if (/\r|\n/.test(cookie) || !/(?:^|;\s*)auth_token=([^;]+)/.test(cookie) || cookie.length > 20000) {
    throw new Error('未找到 auth_token。请粘贴扇贝请求的 Cookie，或复制为 cURL 的完整内容。');
  }
  return cookie;
}

$('cookieSave').addEventListener('click', async () => {
  const api = plugins()?.Shanbay;
  if (!api?.setCookie) { toast('仅 app 内可用'); return; }
  const button = $('cookieSave');
  if (button.disabled) return;
  button.disabled = true; button.textContent = '正在验证…';
  try {
    const cookie = cookieFromInput($('cookieInput').value);
    await api.setCookie({ cookie });
    $('cookieInput').value = '';
    $('cookieSettings').open = false;
    refreshReaderAfterAuth();
    refreshSettings();
    toast('已保存扇贝登录态', { kind: 'success' });
  } catch (error) {
    toast('登录态未保存', { kind: 'error', detail: error.message });
  } finally { button.disabled = false; button.textContent = '验证并保存登录态'; }
});

$('shanbayClear').addEventListener('click', async () => {
  const api = plugins()?.Shanbay;
  if (!api || !confirm('断开扇贝？词表和短文将无法刷新。')) return;
  await api.clearCookie();
  toast('已断开扇贝');
  refreshReaderAfterAuth();
  refreshSettings();
});

async function saveLlmConfig({ refreshModels = false } = {}) {
  const api = plugins()?.Llm;
  if (!api) { toast('仅 app 内可用'); return false; }
  const key = $('llmKey').value.trim();
  const baseUrl = $('llmBase').value.trim();
  const model = selectedModel();
  try {
    const previousBase = llmConfig?.baseUrl;
    const saved = await api.setConfig({ key: key || undefined, baseUrl, model });
    llmRevision++;
    invalidateUsage();
    if (key || saved.baseUrl !== previousBase) modelCache = null;
    $('llmKey').value = '';
    await refreshLlmState();
    toast(key ? '已保存翻译密钥' : '已保存接口设置', { kind: 'success' });
    void refreshUsage();
    void readFrame.contentWindow?.hwfeePrepareDaily?.({ forceTranslation: true });
    if (refreshModels) await refreshModelList();
    return true;
  } catch (error) {
    toast('保存失败', { kind: 'error', detail: error.message });
    return false;
  }
}

$('llmSave').addEventListener('click', () => void saveLlmConfig());

$('llmClear').addEventListener('click', async () => {
  const api = plugins()?.Llm;
  if (!api || !confirm('清除翻译密钥？')) return;
  await api.clearConfig();
  llmRevision++;
  invalidateUsage();
  modelCache = null;
  toast('已清除翻译密钥');
  refreshLlmState();
  void refreshUsage();
});

// ----------------------------------------------------------------------- boot

// Settings is a destination, not a place to resume into.
const savedTab = localStorage.getItem(TAB_KEY);
showTab(savedTab === 'read' ? 'read' : 'listen');
bootTabResolved = true;
if (state.tab === 'listen' && ['interactive', 'complete'].includes(listenFrame.contentDocument?.readyState)) {
  bootPaneReady = true;
} else if (state.tab === 'read' && readFrame.getAttribute('src')
    && ['interactive', 'complete'].includes(readFrame.contentDocument?.readyState)) {
  bootPaneReady = true;
}
void loadAppearance();
void loadFonts();
maybeMarkNativeReady();
console.log('[shell] ready', location.origin);
