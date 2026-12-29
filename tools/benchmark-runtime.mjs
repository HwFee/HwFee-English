import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const adb = process.env.ADB || path.join(process.env.LOCALAPPDATA || '', 'Android', 'Sdk', 'platform-tools', 'adb.exe');
const labelArg = process.argv.findIndex((arg) => arg === '--label');
const label = labelArg >= 0 ? process.argv[labelArg + 1] : 'run';
const skipSetup = process.argv.includes('--no-setup');
const coldOnly = process.argv.includes('--cold-only');

function adbRun(args, options = {}) {
  return execFileSync(adb, args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], ...options }).trim();
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function summarize(values) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  return {
    runs: values.length,
    meanMs: Math.round(values.reduce((s, v) => s + v, 0) / values.length * 10) / 10,
    medianMs: Math.round(sorted[Math.floor(sorted.length / 2)] * 10) / 10,
    minMs: Math.round(sorted[0] * 10) / 10,
    maxMs: Math.round(sorted[sorted.length - 1] * 10) / 10,
  };
}

async function measureColdStarts(runs = 5) {
  const totalTimes = [];
  for (let i = 0; i < runs; i++) {
    adbRun(['shell', 'am', 'force-stop', 'com.hwfee.english']);
    await sleep(400);
    const out = adbRun(['shell', 'am', 'start', '-W', '-n', 'com.hwfee.english/.MainActivity']);
    const m = /TotalTime:\s*(\d+)/.exec(out);
    if (m) totalTimes.push(Number(m[1]));
    await sleep(1500);
  }
  return { totalTime: summarize(totalTimes) };
}

async function connectCdp() {
  for (let attempt = 0; attempt < 30; attempt++) {
    try {
      const pid = adbRun(['shell', 'pidof', 'com.hwfee.english']);
      if (pid) adbRun(['forward', 'tcp:9222', `localabstract:webview_devtools_remote_${pid}`]);
      const res = await fetch('http://127.0.0.1:9222/json/list');
      const targets = await res.json();
      const page = targets.find((t) => t.type === 'page' && t.url.startsWith('https://localhost'));
      if (page) {
        process.stderr.write(`CDP target: ${page.url}\n`);
        const ws = new WebSocket(page.webSocketDebuggerUrl);
        await new Promise((resolve, reject) => {
          ws.addEventListener('open', resolve, { once: true });
          ws.addEventListener('error', reject, { once: true });
        });
        let nextId = 1;
        const pending = new Map();
        ws.addEventListener('message', (event) => {
          const msg = JSON.parse(event.data);
          if (msg.id && pending.has(msg.id)) {
            const { resolve, reject } = pending.get(msg.id);
            pending.delete(msg.id);
            if (msg.error) reject(new Error(JSON.stringify(msg.error)));
            else resolve(msg.result);
          }
        });
        ws.addEventListener('close', () => {
          for (const { reject } of pending.values()) reject(new Error('CDP socket closed'));
          pending.clear();
        });
        const send = (method, params = {}, timeoutMs = 30000) => new Promise((resolve, reject) => {
          const id = nextId++;
          const timer = setTimeout(() => {
            if (pending.has(id)) {
              pending.delete(id);
              reject(new Error(`CDP timeout: ${method}`));
            }
          }, timeoutMs);
          pending.set(id, {
            resolve: (v) => { clearTimeout(timer); resolve(v); },
            reject: (e) => { clearTimeout(timer); reject(e); },
          });
          ws.send(JSON.stringify({ id, method, params }));
        });
        const evaluate = async (expression) => {
          const result = await send('Runtime.evaluate', {
            expression,
            awaitPromise: true,
            returnByValue: true,
          });
          if (result.exceptionDetails) {
            throw new Error('CDP eval failed: ' + JSON.stringify(result.exceptionDetails).slice(0, 600));
          }
          return result.result?.value;
        };
        return { send, evaluate, close: () => ws.close() };
      }
    } catch {
      // retry while WebView boots
    }
    await sleep(500);
  }
  throw new Error('Could not attach to WebView CDP on tcp:9222');
}

async function metricsMap(send) {
  const { metrics } = await send('Performance.getMetrics');
  const out = {};
  for (const m of metrics) out[m.name] = m.value;
  return out;
}

function metricDelta(before, after, names) {
  const out = {};
  for (const n of names) {
    const d = (after[n] || 0) - (before[n] || 0);
    out[n] = n.endsWith('Duration') ? Math.round(d * 10000) / 10 : Math.round(d * 100) / 100;
  }
  return out;
}

const METRIC_NAMES = [
  'LayoutCount', 'RecalcStyleCount', 'LayoutDuration', 'RecalcStyleDuration',
  'ScriptDuration', 'TaskDuration', 'TaskOtherDuration',
];

async function main() {
  if (!skipSetup) {
    adbRun(['shell', 'am', 'start', '-n', 'com.hwfee.english/.MainActivity']);
    await sleep(4000);
  }
  const coldStart = skipSetup ? null : await measureColdStarts(5);
  await sleep(1500);
  if (coldOnly) {
    const report = { label, at: new Date().toISOString(), coldStart };
    fs.mkdirSync(path.join(root, '.tmp'), { recursive: true });
    const outFile = path.join(root, '.tmp', `bench-${label}.json`);
    fs.writeFileSync(outFile, JSON.stringify(report, null, 2));
    console.log(JSON.stringify(report, null, 2));
    console.log('Saved to', outFile);
    return;
  }
  const cdp = await connectCdp();
  try {
    await cdp.send('Performance.enable');
    await cdp.send('Runtime.enable');
    await sleep(1000);
    process.stderr.write('Step: lessonsCount\n');

    const lessonsCount = await cdp.evaluate(`(async () => {
      try {
        const res = await window.Capacitor.Plugins.Lessons.list();
        return (JSON.parse(res.data).lessons || []).length;
      } catch (e) { return -1; }
    })()`);

    if (lessonsCount === 0 && !skipSetup) {
      try {
        const zip = path.join(root, 'examples', 'listening', 'native-speed.zip');
        if (fs.existsSync(zip)) {
          adbRun(['push', zip, '/data/local/tmp/hwfee-bench-lesson.zip']);
          adbRun(['shell', 'cat /data/local/tmp/hwfee-bench-lesson.zip | run-as com.hwfee.english sh -c "cat > /data/data/com.hwfee.english/files/hwfee-bench-lesson.zip"']);
          await cdp.evaluate(`(async () => {
            try { await window.Capacitor.Plugins.Lessons.importPath({ path: '/data/data/com.hwfee.english/files/hwfee-bench-lesson.zip' }); } catch (e) {}
          })()`);
          await sleep(1500);
          await cdp.evaluate(`new Promise(r => { const f = document.getElementById('listenFrame'); f.onload = () => r(true); f.src = '/listen/library.html'; })`);
          await sleep(1500);
        }
      } catch (e) {
        process.stderr.write('Lesson import skipped: ' + String(e.message || e).slice(0, 120) + '\n');
      }
    }

    const report = { label, lessonsCount, at: new Date().toISOString() };
    if (coldStart) report.coldStart = coldStart;

    report.bridgeGetMetricsMs = await cdp.evaluate(`(async () => {
      const api = window.Capacitor.Plugins.TabBar;
      if (!api) return null;
      for (let i = 0; i < 10; i++) await api.getMetrics();
      const t0 = performance.now();
      const N = 100;
      for (let i = 0; i < N; i++) await api.getMetrics();
      return Number(((performance.now() - t0) / N).toFixed(3));
    })()`);
    process.stderr.write('Step: bridgeNoopSetState\n');

    report.bridgeNoopSetStateMs = await cdp.evaluate(`(async () => {
      const api = window.Capacitor.Plugins.TabBar;
      if (!api) return null;
      const t0 = performance.now();
      const N = 100;
      for (let i = 0; i < N; i++) await api.setState({ importBusy: false });
      return Number(((performance.now() - t0) / N).toFixed(3));
    })()`);

    report.tabSwitch = await (async () => {
      process.stderr.write('Step: tabSwitch\n');
      const b = await metricsMap(cdp.send);
      const timing = await cdp.evaluate(`(() => {
        const N = 60;
        const t0 = performance.now();
        for (let i = 0; i < N; i++) {
          window.hwfeeShowTab('settings');
          void document.body.offsetHeight;
          window.hwfeeShowTab('listen');
          void document.body.offsetHeight;
        }
        const ms = performance.now() - t0;
        return { totalMs: Number(ms.toFixed(1)), perSwitchMs: Number((ms / (N * 2)).toFixed(3)) };
      })()`);
      const a = await metricsMap(cdp.send);
      await sleep(400);
      return { ...timing, perf: metricDelta(b, a, METRIC_NAMES) };
    })();

    report.libraryUnchangedUpdates = await cdp.evaluate(`(() => {
      const w = document.getElementById('listenFrame').contentWindow;
      if (!w || !w.hwfeeUpdateLibrary) return null;
      const N = 500;
      let parses = 0;
      const origParse = w.JSON.parse;
      w.JSON.parse = (...a) => { parses++; return origParse(...a); };
      const t0 = performance.now();
      for (let i = 0; i < N; i++) {
        w.hwfeeUpdateLibrary({ dir: 'native-speed', segment: 2, step: 1, playing: true, position: i * 0.1, duration: 120 });
      }
      const ms = performance.now() - t0;
      w.JSON.parse = origParse;
      return { totalMs: Number(ms.toFixed(2)), avgMs: Number((ms / N).toFixed(4)), jsonParses: parses };
    })()`);

    // Open the first lesson and measure the real playback packet path in the shell.
    report.openLesson = await cdp.evaluate(`(async () => {
      const libDoc = document.getElementById('listenFrame').contentDocument;
      const link = libDoc && libDoc.querySelector('a[href*="player.html"]');
      if (!link) return { skipped: 'no lesson link' };
      const t0 = performance.now();
      link.click();
      const start = performance.now();
      while (!document.getElementById('playerFrame').contentWindow?.__hwfeeNativeAudio || !document.getElementById('playerFrame').contentDocument?.querySelector('audio')) {
        if (performance.now() - start > 12000) return { timeout: true };
        await new Promise(r => setTimeout(r, 100));
      }
      await new Promise(r => setTimeout(r, 800));
      return { clickToAudioDomMs: Number((performance.now() - t0).toFixed(1)) };
    })()`);

    report.playerStatePackets = await (async () => {
      const hasRealAudio = await cdp.evaluate(`Boolean(document.getElementById('playerFrame').contentDocument?.querySelector('audio'))`);
      if (!hasRealAudio) {
        // Ensure nowPlaying is populated via the real openLesson path (404 is fine; shell hot path runs).
        await cdp.evaluate(`(() => {
          const doc = document.getElementById('listenFrame').contentDocument;
          let a = doc.getElementById('bench-synthetic-link');
          if (!a) {
            a = doc.createElement('a');
            a.id = 'bench-synthetic-link';
            a.href = '/lessons/bench-synthetic/player.html';
            a.textContent = 'bench';
            a.style.display = 'none';
            doc.body.appendChild(a);
          }
          a.click();
        })()`);
        await sleep(200);
      }
      const b = await metricsMap(cdp.send);
      const timing = await cdp.evaluate(`(() => {
        const dir = (() => { try { return new URL(document.getElementById('playerFrame').contentWindow.location.href).pathname.split('/')[2]; } catch { return 'bench-synthetic'; } })() || 'bench-synthetic';
        const N = 500;
        const t0 = performance.now();
        for (let i = 0; i < N; i++) {
          window.hwfeePlayerState({ dir, playing: i % 40 < 20, position: (i * 0.2) % 60, duration: 120, segment: 1 + (i % 5), step: 1 });
        }
        const ms = performance.now() - t0;
        return { totalMs: Number(ms.toFixed(2)), avgMs: Number((ms / N).toFixed(4)) };
      })()`);
      await cdp.send('HeapProfiler.collectGarbage');
      const a = await metricsMap(cdp.send);
      return { ...timing, perf: metricDelta(b, a, METRIC_NAMES) };
    })();

    // Scroll smoothness inside the library iframe.
    report.libraryScroll = await cdp.evaluate(`(async () => {
      window.hwfeeClosePlayer();
      const w = document.getElementById('listenFrame').contentWindow;
      w.scrollTo(0, 0);
      await new Promise(r => setTimeout(r, 150));
      const frames = [];
      await new Promise(resolve => {
        const t0 = performance.now();
        let last = t0;
        function step(now) {
          frames.push(now - last);
          last = now;
          const t = (now - t0) / 1600;
          if (t >= 1) { resolve(); return; }
          const y = t < 0.5 ? (t * 2) * 900 : (1 - (t - 0.5) * 2) * 900;
          w.scrollTo(0, y);
          requestAnimationFrame(step);
        }
        requestAnimationFrame(step);
      });
      const sorted = frames.slice(2).sort((a, b) => a - b);
      const avg = sorted.reduce((s, v) => s + v, 0) / Math.max(1, sorted.length);
      return {
        frames: sorted.length,
        avgFrameMs: Number(avg.toFixed(2)),
        p95FrameMs: Number((sorted[Math.floor(sorted.length * 0.95)] || 0).toFixed(2)),
        over32ms: sorted.filter((v) => v > 32).length,
      };
    })()`);

    fs.mkdirSync(path.join(root, '.tmp'), { recursive: true });
    const outFile = path.join(root, '.tmp', `bench-${label}.json`);
    fs.writeFileSync(outFile, JSON.stringify(report, null, 2));
    console.log(JSON.stringify(report, null, 2));
    console.log('Saved to', outFile);
  } finally {
    cdp.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
