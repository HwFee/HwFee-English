import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';

const read = (path) => readFile(new URL(`../${path}`, import.meta.url), 'utf8');
const [libraryCode, activityCode, savedCode, savedStateCode, shimCode, nativeCode] = await Promise.all([
  read('web/listen/library-shim.js'),
  read('web/listen/activity.js'),
  read('web/listen/saved-sentences.js'),
  read('web/listen/saved-state.js'),
  read('web/listen/player-shim.js'),
  read('web/listen/native-audio.js'),
]);

const settle = async () => { for (let i = 0; i < 30; i++) await Promise.resolve(); };

test('steady playback pushes with live activity tracker do zero parses and zero storage reads', () => {
  const lessons = Array.from({ length: 39 }, (_, i) => ({
    id: `lesson${i}`, dir: `/lessons/lesson${i}`, title: `Lesson ${i}`, segments: 40, duration: 3600,
  }));
  const cards = lessons.map(l => `<div class="card"><div class="links"><a class="pri" href="${l.dir}/player.html">精听</a></div><div class="pg"><i></i></div><div class="pgt"></div></div>`).join('');
  const stats = [0, 1, 2].map(() => '<div class="stat"><div class="k">k</div><div class="v">0</div><div class="week"><i title="2026-11-10"></i></div></div>').join('');
  const dom = new JSDOM(`<script id="data" type="application/json">${JSON.stringify({ lessons })}</script><div id="stats">${stats}</div><a id="hero"></a><div id="grid">${cards}</div>`,
    { url: 'https://localhost/listen/library.html', runScripts: 'outside-only' });
  const w = dom.window;
  w.localStorage.setItem('cherina-pod:activity', JSON.stringify({
    days: { '2026-11-10': { sec: 300, segs: 2 } }, completed: {},
  }));
  for (const lesson of lessons) {
    w.localStorage.setItem(`cherina-lesson:${lesson.id}`, JSON.stringify({
      seg: 2, step: 1, steps: { 1: 4 }, parts: { 2: { cur: 2, step: 1, t: 30, stages: { 0: { t: 30 } } } },
    }));
  }
  w.eval(activityCode);
  w.eval(libraryCode);
  w.hwfeeUpdateLibrary({ dir: 'lesson0', segment: 3, step: 1, playing: true, position: 0 });

  let parses = 0, gets = 0, queryAll = 0;
  const proto = Object.getPrototypeOf(w.localStorage);
  const origParse = w.JSON.parse, origGet = proto.getItem, origQueryAll = w.Document.prototype.querySelectorAll;
  w.JSON.parse = (...args) => { parses++; return origParse(...args); };
  proto.getItem = function (k) { gets++; return origGet.call(this, k); };
  w.Document.prototype.querySelectorAll = function (...args) { queryAll++; return origQueryAll.apply(this, args); };
  try {
    for (let i = 0; i < 200; i++) w.hwfeeUpdateLibrary({ dir: 'lesson0', segment: 3, step: 1, playing: true, position: i });
    assert.equal(parses, 0);
    assert.equal(gets, 0);
    assert.equal(queryAll, 0);

    // External cross-document activity write + storage event must still refresh stat tiles.
    w.localStorage.setItem('cherina-pod:activity', JSON.stringify({
      days: { '2026-11-10': { sec: 300, segs: 2 }, [new Date().toISOString().slice(0, 10)]: { sec: 900, segs: 5 } },
    }));
    w.dispatchEvent(new w.StorageEvent('storage', { key: 'cherina-pod:activity' }));
    assert.ok(parses >= 1, 'activity change is parsed once after invalidation');
  } finally {
    dom.window.close();
  }
});

test('activity summary memoizes unchanged data and respects midnight rollover', () => {
  const dom = new JSDOM('<audio></audio>', { url: 'https://localhost/listen/library.html', runScripts: 'outside-only' });
  const w = dom.window;
  let now = new Date(2026, 10, 2, 23, 59, 50).getTime();
  const NativeDate = w.Date;
  w.Date = class extends NativeDate {
    constructor(...args) { super(...(args.length ? args : [now])); }
    static now() { return now; }
  };
  w.localStorage.setItem('cherina-pod:activity', JSON.stringify({
    days: { '2026-11-01': { sec: 120, segs: 1 }, '2026-11-02': { sec: 100, segs: 2 } },
  }));
  w.eval(activityCode);
  let parses = 0;
  const origParse = w.JSON.parse;
  w.JSON.parse = (...args) => { parses++; return origParse(...args); };
  const first = w.__hwfeeActivity.summary();
  for (let i = 0; i < 100; i++) w.__hwfeeActivity.summary();
  assert.equal(parses, 1, '100 repeated summaries parse activity storage once');
  assert.equal(first.streak, 2);
  now += 20_000; // crosses midnight into 2026-11-03
  const nextDay = w.__hwfeeActivity.summary();
  assert.equal(nextDay.seconds, 0, 'new calendar day resets today seconds even on memo hit');
  dom.window.close();
});

test('saved clip native ticks never rewrite SVG innerHTML or redundant attributes, and fresh DOM paints synchronously', async () => {
  const dom = new JSDOM('<div id="saved">' + Array.from({ length: 6 }, (_, i) =>
    `<div class="sv"><button class="sv-play" data-k="/lessons/c#${i + 1}"><svg><path d="M0"/></svg></button></div>`).join('')
    + '</div><audio id="au"></audio><script id="data" type="application/json">{"lessons":[{"id":"c","dir":"/lessons/c","title":"C"}]}</script>',
  { url: 'https://localhost/listen/library.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window;
  let listener, lease = '';
  w.fetch = async () => ({ ok: true, status: 200, text: async () => '<script id="data">' + JSON.stringify({
    sentences: [{ n: 1, a: 0, b: 10, s: 'Line 1' }, { n: 2, a: 10, b: 20, s: 'Line 2' }], audio: 'audio/a.mp4',
  }) + '</script>' });
  w.Capacitor = { Plugins: { Audio: {
    addListener: async (_, cb) => { listener = cb; return { remove() {} }; },
    nativePrepare: async () => ({}),
    nativeControl: async (data) => { if (data.sourceId) lease = data.sourceId; return {}; },
  } } };
  w.eval(savedStateCode);
  w.eval(savedCode);
  await settle();
  await w.__hwfeeSaved.play({ k: '/lessons/c#1', n: 1, dir: '/lessons/c', a: 0, b: 10, s: 'Line 1' });
  await settle();
  listener({ sourceId: lease, playing: true, position: 1, sequence: 0, event: '' });
  await settle();

  let innerHTMLWrites = 0, attrWrites = 0;
  const desc = Object.getOwnPropertyDescriptor(w.Element.prototype, 'innerHTML');
  Object.defineProperty(w.Element.prototype, 'innerHTML', {
    configurable: true, get: desc.get,
    set(value) { innerHTMLWrites++; return desc.set.call(this, value); },
  });
  const origSetAttr = w.Element.prototype.setAttribute;
  w.Element.prototype.setAttribute = function (...args) { attrWrites++; return origSetAttr.apply(this, args); };
  try {
    for (let i = 0; i < 200; i++) {
      listener({ sourceId: lease, playing: true, position: i * 0.2, sequence: i + 1, event: '' });
    }
    assert.equal(innerHTMLWrites, 0, 'steady position packets must not rebuild SVG icons');
    assert.equal(attrWrites, 0, 'steady position packets must not rewrite aria attributes');
  } finally {
    dom.window.close();
  }
});

test('native range sync coalesces same-turn mutations and skips unchanged ranges', async () => {
  const dom = new JSDOM('<div id="steps"><button>1</button></div><div id="segName">1</div><audio></audio><script id="data">{"id":"r1"}</script>',
    { url: 'https://localhost/lessons/r1/player.html', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window, commands = [];
  let range = { start: 0, end: 10, loop: false, drill: true };
  w.__hwfeeNativeRange = () => range;
  w.Capacitor = { Plugins: { Audio: {
    addListener: async () => ({ remove() {} }),
    nativePrepare: async () => ({ prepared: true }),
    nativeControl: async (data) => { commands.push(data); return { prepared: true }; },
  } } };
  w.eval(nativeCode);
  w.document.getElementById('steps').innerHTML = '<button>1</button><button>2</button>';
  w.document.getElementById('segName').textContent = 'changed';
  w.document.querySelector('#steps button').click();
  await settle();
  const initialRangeCalls = commands.filter(c => c.action === 'range').length;
  assert.ok(initialRangeCalls <= 1, `same-turn range triggers must coalesce, got ${initialRangeCalls}`);

  commands.length = 0;
  for (let i = 0; i < 10; i++) w.document.getElementById('segName').textContent = 'same range ' + i;
  await settle();
  assert.equal(commands.filter(c => c.action === 'range').length, 0, 'unchanged range must not hit native IPC');

  range = { start: 10, end: 20, loop: false, drill: true };
  w.document.getElementById('segName').textContent = 'next segment';
  await settle();
  const changed = commands.filter(c => c.action === 'range');
  assert.equal(changed.length, 1);
  assert.equal(changed[0].start, 10);
  assert.equal(changed[0].end, 20);
  dom.window.close();
});

test('player timeupdate ticks reuse parsed progress and throttle cross-frame listen:last writes by value', async () => {
  const dom = new JSDOM('<div id="warn"></div><audio src="audio/a.mp4"></audio><script id="data">{"id":"current","title":"L"}</script>',
    { url: 'https://localhost/lessons/current/player.html', runScripts: 'outside-only' });
  const w = dom.window, audio = w.document.querySelector('audio');
  w.localStorage.setItem('cherina-lesson:current', JSON.stringify({ seg: 0, step: 1, parts: { 0: { t: 12 } } }));
  let now = 1_000_000;
  w.Date.now = () => now;
  Object.defineProperties(audio, { paused: { get: () => false }, readyState: { get: () => 4 }, duration: { get: () => 600 } });
  w.hwfeePlayerState = () => {};
  w.eval(shimCode);
  await settle();

  let progressParses = 0, lastWrites = 0;
  const origParse = w.JSON.parse;
  w.JSON.parse = (text, ...rest) => {
    if (typeof text === 'string' && text.includes('"parts"')) progressParses++;
    return origParse(text, ...rest);
  };
  const proto = Object.getPrototypeOf(w.localStorage);
  const origProtoSet = proto.setItem;
  proto.setItem = function (k, v) { if (k === 'hwfee:listen:last') lastWrites++; return origProtoSet.call(this, k, v); };
  try {
    for (let i = 0; i < 200; i++) {
      now += 250;
      audio.currentTime += 0.25;
      audio.dispatchEvent(new w.Event('timeupdate'));
    }
    assert.equal(progressParses, 0, 'unchanged lesson progress must never be re-parsed on ticks');
    assert.ok(lastWrites <= 5, `hwfee:listen:last writes must be deduplicated by value (got ${lastWrites})`);

    w.localStorage.setItem('cherina-lesson:current', JSON.stringify({ seg: 4, step: 2 }));
    audio.dispatchEvent(new w.Event('seeked'));
    const last = JSON.parse(w.localStorage.getItem('hwfee:listen:last'));
    assert.equal(last.segment, 5, 'external progress write invalidates cached seg/step');
    assert.equal(last.step, 2);
  } finally {
    dom.window.close();
  }
});
