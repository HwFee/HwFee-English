import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';

const code = await readFile(new URL('../web/listen/player-layout.js', import.meta.url), 'utf8');

function setup({ stageHeight = 500, lineHeight = 120, lineTop = 60 } = {}) {
  const dom = new JSDOM('<div id="stage"><div id="ly"><div class="ln">a</div><div class="ln cur">b</div></div></div>', {
    url: 'https://localhost', runScripts: 'outside-only', pretendToBeVisual: true,
  });
  const w = dom.window;
  const roCallbacks = [];
  w.ResizeObserver = class { constructor(cb) { roCallbacks.push(cb); } observe() {} };
  w.__roCallbacks = roCallbacks;
  const stage = w.document.getElementById('stage');
  const lyrics = w.document.getElementById('ly');
  const line = w.document.querySelector('.ln.cur');
  const state = { stageHeight, lineHeight, lineTop, rectCalls: 0, transforms: [], styleSets: 0, lastTransformY: 0 };
  // Model CSS transform: translateY shifts both lyrics and its child line equally.
  const applyShift = (baseTop) => baseTop + state.lastTransformY;
  stage.getBoundingClientRect = () => { state.rectCalls++; return { top: 0, bottom: state.stageHeight, height: state.stageHeight, left: 0, right: 300 }; };
  lyrics.getBoundingClientRect = () => { state.rectCalls++; return { top: applyShift(0), bottom: applyShift(400), height: 400, left: 0, right: 300 }; };
  line.getBoundingClientRect = () => { state.rectCalls++; return { top: applyShift(state.lineTop), bottom: applyShift(state.lineTop) + state.lineHeight, height: state.lineHeight, left: 0, right: 300 }; };
  const origSetProperty = stage.style.setProperty.bind(stage.style);
  stage.style.setProperty = (k, v) => { state.styleSets++; return origSetProperty(k, v); };
  const origTransformDesc = Object.getOwnPropertyDescriptor(w.CSSStyleDeclaration.prototype, 'transform');
  Object.defineProperty(lyrics.style, 'transform', {
    configurable: true,
    get() { return origTransformDesc.get.call(this); },
    set(v) {
      origTransformDesc.set.call(this, v);
      state.transforms.push(v);
      const m = /translateY\(([-\d.]+)px\)/.exec(v);
      state.lastTransformY = m ? Number(m[1]) : 0;
    },
  });
  w.eval(code);
  return { dom, w, stage, lyrics, line, state };
}

test('fitLyrics matches original placement formula and deduplicates redundant writes', () => {
  const f = setup({ stageHeight: 600, lineHeight: 140, lineTop: 30 });
  try {
    // Reset initial observe() run's transform offset so the mathematical baseline is pure.
    f.lyrics.style.transform = 'translateY(0px)';
    f.state.transforms.length = 0;
    f.state.styleSets = 0;
    f.w.__hwfeeFitLyrics();
    const pad = Math.min(12, Math.max(0, (600 - 100) / 4));
    assert.equal(f.stage.style.getPropertyValue('--hwfee-line-height'), (600 - pad * 2) + 'px');
    assert.equal(f.stage.style.getPropertyValue('--hwfee-line-padding'), Math.min(14, Math.max(0, (600 - 100) / 4)) + 'px');
    // lineRect.top - lyricsRect.top is transform-invariant: equals lineTop (30).
    const top = Math.max(pad, Math.min(600 - 140 - pad, 600 * 0.44 - 140 / 2));
    const expectedTransform = 'translateY(' + (top - 30) + 'px)';
    assert.equal(f.lyrics.style.transform, expectedTransform);

    // Repeating with unchanged geometry produces zero style writes and zero transforms.
    const setsAfterFirst = f.state.styleSets;
    const transformsAfterFirst = f.state.transforms.length;
    for (let i = 0; i < 50; i++) f.w.__hwfeeFitLyrics();
    assert.equal(f.state.styleSets, setsAfterFirst);
    assert.equal(f.state.transforms.length, transformsAfterFirst);

    // A tall line toggles the class; switching lines resets scrollTop once.
    f.state.lineHeight = 460;
    f.w.__hwfeeFitLyrics();
    assert.equal(f.stage.classList.contains('hwfee-tall'), true);
    f.line.scrollTop = 50;
    f.w.__hwfeeFitLyrics();
    assert.equal(f.line.scrollTop, 50, 'scrollTop reset only happens when active line element changes');
  } finally {
    f.dom.window.close();
  }
});

test('fitLyrics caps rect queries per run and ResizeObserver bursts coalesce into one frame', async () => {
  const f = setup();
  try {
    f.state.rectCalls = 0;
    f.w.__hwfeeFitLyrics();
    assert.equal(f.state.rectCalls, 3, 'stage + one batched (line, lyrics) rect read per fit');

    const origRaf = f.w.requestAnimationFrame.bind(f.w);
    let scheduled = 0;
    f.w.requestAnimationFrame = (cb) => { scheduled++; return origRaf(cb); };
    f.w.document.dispatchEvent(new f.w.Event('DOMContentLoaded'));
    assert.equal(f.w.__roCallbacks.length, 1, 'observer attached on load');
    const notify = f.w.__roCallbacks[0];
    notify();
    notify();
    notify();
    assert.equal(scheduled, 1, 'multiple ResizeObserver notifications coalesce into one rAF');
    await new Promise(r => setTimeout(r, 40));
  } finally {
    f.dom.window.close();
  }
});
