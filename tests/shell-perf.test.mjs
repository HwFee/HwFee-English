import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';
import { setIcon } from '../web/icons/icons.mjs';

const html = await readFile(new URL('../web/index.html', import.meta.url), 'utf8');
const script = (await readFile(new URL('../web/shell.js', import.meta.url), 'utf8')).replace(/^import .+;\r?$/gm, '');
const savedState = await readFile(new URL('../web/listen/saved-state.js', import.meta.url), 'utf8');
const settle = async () => { for (let i = 0; i < 30; i++) await Promise.resolve(); };

function fixture() {
  const dom = new JSDOM(html, { url: 'https://localhost/index.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window, doc = w.document;
  const states = [], miniPushes = [], readerChrome = [];
  let styleSets = 0;
  const listeners = new Map();
  w.hydrateIcons = () => {};
  w.setIcon = () => {};
  w.icon = () => doc.createElement('span');
  w.createUpdateController = () => ({ open: async () => {} });
  w.requestAnimationFrame = (fn) => { fn(); return 0; };
  w.Capacitor = { Plugins: {
    TabBar: {
      getMetrics: async () => ({ available: true, reserve: 100, navInset: 20 }),
      getAppearance: async () => ({ mode: 'system', dark: false }),
      getFont: async () => ({ selected: { id: 'system' }, fonts: [{ id: 'system', label: '跟随系统' }] }),
      markReady: async () => {},
      addListener: async (name, fn) => { listeners.set(name, fn); return { remove() {} }; },
      setState: (s) => { states.push(s); return Promise.resolve({ settled: true }); },
      setMiniPlayer: (p) => { miniPushes.push(p); return Promise.resolve(); },
      setReaderChrome: (p) => { readerChrome.push(p); return Promise.resolve(); },
      setToast: async () => {},
    },
    Lessons: { consumeShared: async () => ({ imported: [] }), list: async () => ({ data: '{"lessons":[]}' }) },
  } };
  const libDoc = doc.getElementById('listenFrame').contentDocument;
  libDoc.open(); libDoc.write('<html><head></head><body></body></html>'); libDoc.close();
  Object.defineProperty(libDoc, 'readyState', { configurable: true, get: () => 'interactive' });
  w.eval(savedState);
  w.eval(script);
  const rootStyle = doc.documentElement.style;
  const origSetProperty = rootStyle.setProperty.bind(rootStyle);
  rootStyle.setProperty = (...args) => { styleSets++; return origSetProperty(...args); };
  return { dom, w, doc, states, miniPushes, readerChrome, listeners, styleSets: () => styleSets };
}

test('unchanged native metrics and repeated same-tab taps do zero bridge and style work', async () => {
  const f = fixture();
  try {
    await settle();
    const baselineStates = f.states.length;
    const baselineStyleSets = f.styleSets();
    for (let i = 0; i < 20; i++) {
      f.listeners.get('metricsChanged')({ available: true, reserve: 100, navInset: 20 });
      f.w.hwfeeShowTab('listen');
    }
    await settle();
    assert.equal(f.states.length, baselineStates, 'unchanged hidden/tab state never re-pushes TabBar.setState');
    assert.equal(f.styleSets(), baselineStyleSets, 'unchanged metrics never rewrite root CSS vars');
  } finally {
    f.dom.window.close();
  }
});

test('repeated reader chrome and playback packets coalesce native bridge pushes', async () => {
  const f = fixture();
  try {
    await settle();
    const doc = f.doc.getElementById('listenFrame').contentDocument;
    doc.body.innerHTML = '<a href="/lessons/current/player.html"><span class="go"></span></a>';
    const link = doc.querySelector('a[href*="player.html"]');
    link.click();
    await settle();
    f.w.hwfeePlayerReady(f.doc.getElementById('playerFrame').contentWindow);
    await settle();
    const statesAfterOpen = f.states.length;
    const chromeBefore = f.readerChrome.length;
    f.w.hwfeeSetReaderChrome({ visible: true, canShrink: true, canGrow: true });
    for (let i = 0; i < 20; i++) f.w.hwfeeSetReaderChrome({ visible: true, canShrink: true, canGrow: true });
    await settle();
    assert.equal(f.readerChrome.length, chromeBefore + 1, 'identical reader chrome state sent once');
    for (let i = 0; i < 30; i++) {
      f.w.hwfeePlayerState({ dir: 'current', playing: false, position: 10 + i, duration: 100, segment: 1, step: 1 });
    }
    await settle();
    assert.equal(f.states.length, statesAfterOpen, 'playback packets never re-send TabBar.setState');
  } finally {
    f.dom.window.close();
  }
});

test('setIcon skips rebuilding SVG path children when glyph is unchanged', () => {
  const dom = new JSDOM('<svg></svg>');
  globalThis.document = dom.window.document;
  try {
    const svg = dom.window.document.querySelector('svg');
    setIcon(svg, 'gear-six');
    const firstChild = svg.firstElementChild;
    assert.ok(firstChild);
    setIcon(svg, 'gear-six');
    assert.equal(svg.firstElementChild, firstChild);
    setIcon(svg, 'gear-six-fill');
    assert.notEqual(svg.firstElementChild, firstChild);
  } finally {
    delete globalThis.document;
    dom.window.close();
  }
});
