import { readFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
import { JSDOM } from 'jsdom';

const baselineGit = process.env.BASELINE_GIT === '1';
const load = (path) => baselineGit
  ? execFileSync('git', ['show', `HEAD:${path}`], { encoding: 'utf8' })
  : readFile(new URL(`../${path}`, import.meta.url), 'utf8');
const [libraryCode, activityCode, savedCode, savedStateCode, shimCode] = await Promise.all([
  load('web/listen/library-shim.js'),
  load('web/listen/activity.js'),
  load('web/listen/saved-sentences.js'),
  load('web/listen/saved-state.js'),
  load('web/listen/player-shim.js'),
]);

const median = (values) => {
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.floor(sorted.length / 2)];
};

function instrument(window, { trackSetItemKeys = [] } = {}) {
  const stats = { jsonParses: 0, getItem: 0, setItem: 0, trackedWrites: 0, queryAll: 0, innerHTML: 0 };
  const parse = window.JSON.parse;
  window.JSON.parse = (...args) => { stats.jsonParses++; return parse(...args); };
  const storage = window.localStorage;
  const storageProto = Object.getPrototypeOf(storage);
  const getItem = storageProto.getItem;
  const setItem = storageProto.setItem;
  storageProto.getItem = function (key) { stats.getItem++; return getItem.call(this, key); };
  storageProto.setItem = function (key, value) {
    stats.setItem++;
    if (trackSetItemKeys.includes(key)) stats.trackedWrites++;
    return setItem.call(this, key, value);
  };
  const queryAll = window.Document.prototype.querySelectorAll;
  window.Document.prototype.querySelectorAll = function (...args) {
    stats.queryAll++;
    return queryAll.apply(this, args);
  };
  const desc = Object.getOwnPropertyDescriptor(window.Element.prototype, 'innerHTML');
  Object.defineProperty(window.Element.prototype, 'innerHTML', {
    configurable: true,
    get: desc.get,
    set(value) { stats.innerHTML++; return desc.set.call(this, value); },
  });
  return stats;
}

function libraryFixture() {
  const lessons = Array.from({ length: 39 }, (_, i) => ({
    id: `lesson${i}`, dir: `/lessons/lesson${i}`, title: `Lesson ${i}`, podcast: '6 Minute English',
    segments: 40, duration: 3600, legacyIds: i % 3 === 0 ? [`cet4-l${i}`] : [],
  }));
  const cards = lessons.map(l => `<div class="card"><div class="top"><div class="cover"></div></div><div class="pg"><i></i></div><div class="pgt"></div><div class="links"><a class="pri" href="${l.dir}/player.html">精听</a></div></div>`).join('');
  const statsHtml = '<div id="stRev"><div class="k">复习</div><div class="v"><small>句</small></div></div>'
    + [0, 1, 2].map(() => '<div class="stat"><div class="k">x</div><div class="v">0<small>天</small></div><div class="week">'
      + Array.from({ length: 7 }, (_, d) => `<i title="2026-11-${10 + d}"></i>`).join('') + '</div></div>').join('');
  const dom = new JSDOM(`<script id="data" type="application/json">${JSON.stringify({ lessons })}</script>`
    + `<div id="stats">${statsHtml}</div><a id="hero"></a><h2 id="hSaved"></h2><div id="saved"></div><h2 id="hLib"></h2><div id="grid">${cards}</div>`,
  { url: 'https://localhost/listen/library.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window;
  const today = new Date();
  const days = {};
  for (let i = 0; i < 365; i++) {
    const d = new Date(today.getFullYear(), today.getMonth(), today.getDate() - i);
    const key = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
    days[key] = { sec: 900, segs: 3 };
  }
  w.localStorage.setItem('cherina-pod:activity', JSON.stringify({ days, completed: {} }));
  for (const lesson of lessons) {
    const parts = {};
    for (let s = 0; s < 40; s++) {
      const stages = {};
      for (let st = 0; st < 4; st++) stages[st] = { cur: s, step: st, t: s * 20.5, speed: 1, at: 1700000000000 + st };
      parts[s] = { cur: s, step: 1, t: s * 20.5, speed: 1, at: 1700000000000, stages };
    }
    w.localStorage.setItem(`cherina-lesson:${lesson.id}`, JSON.stringify({
      seg: 2, cur: 2, step: 1, speed: 1, steps: { 1: 4, 2: 4 }, ratings: { 1: { r1: 3 } },
      completionVersion: 2, updatedAt: 1700000000000, parts,
    }));
  }
  w.__hwfeeSaved = { paint() {}, pause: async () => {} };
  w.eval(activityCode);
  w.eval(libraryCode);
  w.hwfeeUpdateLibrary({ dir: 'lesson0', segment: 3, step: 1, playing: true });
  return { dom, w };
}

function benchLibraryUnchanged() {
  const f = libraryFixture();
  const stats = instrument(f.w, { trackSetItemKeys: [] });
  const runs = [];
  for (let r = 0; r < 5; r++) {
    const s0 = { ...stats };
    const start = performance.now();
    for (let i = 0; i < 200; i++) {
      f.w.hwfeeUpdateLibrary({ dir: 'lesson0', segment: 3, step: 1, playing: true, position: i * 0.2 });
    }
    runs.push({ ms: performance.now() - start, ...Object.fromEntries(Object.keys(stats).map(k => [k, stats[k] - s0[k]])) });
  }
  const best = runs.reduce((a, b) => (a.ms < b.ms ? a : b));
  const avgParses = median(runs.map(r => r.jsonParses));
  f.dom.window.close();
  return { ms: +median(runs.map(r => r.ms)).toFixed(2), bestMs: +best.ms.toFixed(2), jsonParses: avgParses, getItem: median(runs.map(r => r.getItem)), queryAll: median(runs.map(r => r.queryAll)) };
}

async function benchSavedClipTicks() {
  const dom = new JSDOM('<div id="saved">' + Array.from({ length: 8 }, (_, i) =>
    `<div class="sv"><button class="sv-play" data-k="/lessons/c#${i + 1}"><svg><path d="M0"/></svg></button></div>`).join('')
    + '</div><audio id="au"></audio><script id="data" type="application/json">{"lessons":[{"id":"c","dir":"/lessons/c","title":"C"}]}</script>',
  { url: 'https://localhost/listen/library.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window;
  let listener;
  let lease = '';
  w.fetch = async () => ({ ok: true, status: 200, text: async () => '<script id="data">' + JSON.stringify({
    sentences: [{ n: 1, a: 0, b: 10, s: 'Line 1' }], audio: 'audio/a.mp4',
  }) + '</script>' });
  w.Capacitor = { Plugins: { Audio: {
    addListener: async (_, cb) => { listener = cb; return { remove() {} }; },
    nativePrepare: async () => ({}),
    nativeControl: async (data) => { if (data.sourceId) lease = data.sourceId; return {}; },
  } } };
  w.eval(savedStateCode);
  w.eval(savedCode);
  for (let i = 0; i < 30; i++) await Promise.resolve();
  await w.__hwfeeSaved.play({ k: '/lessons/c#1', n: 1, dir: '/lessons/c', a: 0, b: 10, s: 'Line 1' });
  for (let i = 0; i < 30; i++) await Promise.resolve();
  const stats = instrument(w);
  listener({ sourceId: lease, playing: true, position: 0, sequence: 0, event: '' });
  const start = performance.now();
  for (let i = 0; i < 200; i++) {
    listener({ sourceId: lease, playing: true, position: i * 0.2, sequence: i + 1, event: '' });
  }
  const ms = performance.now() - start;
  const out = { ms: +ms.toFixed(2), innerHTMLWrites: stats.innerHTML, queryAll: stats.queryAll };
  dom.window.close();
  return out;
}

async function benchPlayerReports(mutateDom = true) {
  const dom = new JSDOM('<div id="steps"><button class="on">1</button><button>2</button></div><div id="segName">段 1</div><div id="warn"></div><audio src="audio/a.mp4"></audio><script id="data" type="application/json">{"id":"current","title":"L","podcast":"P"}</script>',
    { url: 'https://localhost/lessons/current/player.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window, audio = w.document.querySelector('audio');
  const parts = {};
  for (let s = 0; s < 40; s++) parts[s] = { cur: s, step: 1, t: s * 20, stages: { 0: { t: s * 20 }, 1: { t: s * 20 } } };
  w.localStorage.setItem('cherina-lesson:current', JSON.stringify({ seg: 0, step: 1, steps: { 1: 2 }, parts }));
  let now = 100000;
  w.Date.now = () => now;
  Object.defineProperties(audio, { paused: { get: () => false }, readyState: { get: () => 4 }, duration: { get: () => 600 } });
  let parentCalls = 0;
  w.hwfeePlayerState = () => { parentCalls++; };
  w.eval(shimCode);
  await Promise.resolve(); await Promise.resolve();
  const stats = instrument(w, { trackSetItemKeys: ['hwfee:listen:last'] });
  const start = performance.now();
  for (let i = 0; i < 200; i++) {
    now += 250;
    audio.currentTime += 0.25;
    audio.dispatchEvent(new w.Event('timeupdate'));
    if (mutateDom && i % 20 === 0) {
      const btn = w.document.getElementById('segName');
      btn.textContent = '段 ' + (1 + (i % 40));
    }
    await Promise.resolve();
  }
  await Promise.resolve(); await Promise.resolve();
  const ms = performance.now() - start;
  const out = { ms: +ms.toFixed(2), jsonParses: stats.jsonParses, lastKeyWrites: stats.trackedWrites, parentReports: parentCalls };
  dom.window.close();
  return out;
}

const result = {
  library200UnchangedPlaybackPushes: benchLibraryUnchanged(),
  savedClip200NativeStateTicks: await benchSavedClipTicks(),
  player200PureTimeupdateTicks: await benchPlayerReports(false),
  player200TimeupdateWithTenStageRenders: await benchPlayerReports(true),
};
console.log(JSON.stringify({ mode: baselineGit ? 'git-HEAD-baseline' : 'working-tree', ...result }, null, 2));
