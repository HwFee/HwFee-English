import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';
import {
  createUpdateController, formatVersion, formatBytes, progressPercent,
  progressText, notesPreview, UPDATE_CHECK_TTL,
} from '../web/app-update.mjs';

const html = await readFile(new URL('../web/index.html', import.meta.url), 'utf8');

function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

function setup(api, { now = () => Date.now(), notify = () => {} } = {}) {
  const dom = new JSDOM(html, { url: 'https://localhost/' });
  const doc = dom.window.document;
  const controller = createUpdateController({ api, doc, notify, now });
  const $ = (id) => doc.getElementById(id);
  async function settle(predicate = (p) => p !== 'loading' && p !== 'checking' && p !== 'installing' && p !== 'downloading') {
    for (let i = 0; i < 100; i++) {
      if (predicate(controller.phase)) return;
      await new Promise((resolve) => setTimeout(resolve, 5));
    }
    throw new Error('update controller did not settle (phase ' + controller.phase + ')');
  }
  return { dom, doc, controller, $, settle };
}

const tick = () => new Promise((resolve) => setTimeout(resolve, 10));

test('formatting helpers render versions, bytes and release notes for the card', () => {
  assert.equal(formatVersion({ versionName: '1.0.13', versionCode: 14 }), '1.0.13 (14)');
  assert.equal(formatVersion({ versionName: '1.0.13' }), '1.0.13');
  assert.equal(formatVersion({ versionCode: 14 }), '14');
  assert.equal(formatVersion(null), '—');
  assert.equal(formatBytes(10045000), '9.6 MB');
  assert.equal(formatBytes(4_600_000), '4.4 MB');
  assert.equal(formatBytes(0), '');
  assert.equal(progressPercent({ loaded: 4_600_000, total: 10_000_000 }), 46);
  assert.equal(progressPercent({ loaded: 5, total: 0 }), 0);
  assert.equal(progressText({ loaded: 4_600_000, total: 10_000_000 }), '下载中 46% · 4.4 MB / 9.5 MB');
  assert.equal(progressText({}), '下载中…');
  assert.equal(
    notesPreview('## 本次更新\n- 修复逐句播放偶发延迟\n- 优化生词高亮命中\n1. 改进睡眠定时恢复逻辑'),
    '本次更新 · 修复逐句播放偶发延迟 · 优化生词高亮命中 · 改进睡眠定时恢复逻辑',
  );
  assert.equal(notesPreview('a'.repeat(20), 10), 'aaaaaaaaa…');
});

test('update card reports unavailable outside the Android app and stays disabled', async () => {
  const { dom, controller, $ } = setup(null);
  try {
    await controller.open();
    assert.equal($('updateState').textContent, '仅 App 内可用');
    assert.equal($('updateCurrent').textContent, '—');
    assert.equal($('updateCheck').disabled, true);
    assert.equal($('updateAction').hidden, true);
    assert.equal($('updateMeter').hidden, true);
    assert.equal($('updateNotes').hidden, true);
  } finally { dom.window.close(); }
});

test('opening settings shows the installed version and auto-checks once per TTL', async () => {
  let clock = 1_000_000;
  let checks = 0;
  const api = {
    getInfo: async () => ({ versionName: '1.0.13', versionCode: 14 }),
    check: async () => {
      checks++;
      return { currentVersion: '1.0.13', latestVersion: '1.0.13', hasUpdate: false, noRelease: false };
    },
  };
  const { dom, controller, $, settle } = setup(api, { now: () => clock });
  try {
    await controller.open();
    await settle();
    assert.equal($('updateCurrent').textContent, '1.0.13 (14)');
    assert.equal($('updateState').textContent, '已是最新');
    assert.ok($('updateState').className.includes('is-ok'));
    assert.match($('updateDetail').textContent, /最新版本 v1\.0\.13/);
    assert.equal($('updateNotes').hidden, true);
    assert.equal($('updateCheck').disabled, false);
    assert.equal($('updateAction').hidden, true);
    assert.equal(checks, 1);

    await controller.open();
    await tick();
    assert.equal(checks, 1, 'reopening within the TTL must reuse the last check');
    clock += UPDATE_CHECK_TTL + 1;
    await controller.open();
    await settle();
    assert.equal(checks, 2);
  } finally { dom.window.close(); }
});

test('concurrent open calls deduplicate getInfo and only run one auto-check', async () => {
  const infoGate = deferred();
  let getInfoCount = 0;
  let checkCount = 0;
  const api = {
    getInfo: () => {
      getInfoCount++;
      return infoGate.promise;
    },
    check: async () => {
      checkCount++;
      return { currentVersion: '1.0.13', latestVersion: '1.0.13', hasUpdate: false, noRelease: false };
    },
    addListener: () => Promise.reject(new Error('listener unsupported')),
  };
  const { dom, controller, $, settle } = setup(api);
  try {
    const first = controller.open();
    const second = controller.open();
    assert.equal(getInfoCount, 1);
    infoGate.resolve({ versionName: '1.0.13', versionCode: 14 });
    await Promise.all([first, second]);
    await settle();
    assert.equal(getInfoCount, 1);
    assert.equal(checkCount, 1);
    assert.equal($('updateCurrent').textContent, '1.0.13 (14)');
    assert.equal($('updateState').textContent, '已是最新');
  } finally { dom.window.close(); }
});

test('available update shows version, downloads with progress, verifies install hand-off and permission retry', async () => {
  const listeners = {};
  const notify = [];
  const installs = [];
  const download = deferred();
  let checkCount = 0;
  const api = {
    getInfo: async () => ({ versionName: '1.0.13', versionCode: 14 }),
    check: async () => {
      checkCount++;
      return {
        currentVersion: '1.0.13', latestVersion: '1.0.14', noRelease: false,
        hasUpdate: true, missingAsset: false, apkName: 'app-release.apk',
        apkSize: 10_000_000, sha256: 'b'.repeat(64),
        notes: '修复逐句播放偶发延迟\n- 优化生词高亮命中', publishedAt: '2026-12-01T00:00:00Z',
      };
    },
    addListener: (name, handler) => { listeners[name] = handler; },
    download: () => download.promise,
    cancelDownload: async () => {},
    install: async () => installs.shift(),
  };
  installs.push({ needsPermission: true }, { started: true });
  const { dom, controller, $, settle } = setup(api, { notify: (...args) => notify.push(args) });
  try {
    await controller.open();
    await settle();
    assert.equal($('updateState').textContent, '发现新版本');
    assert.match($('updateDetail').textContent, /新版本 v1\.0\.14/);
    assert.match($('updateDetail').textContent, /9\.5 MB/);
    assert.equal($('updateAction').hidden, false);
    assert.equal($('updateAction').textContent, '下载更新');
    assert.ok($('updateAction').classList.contains('is-primary'));
    assert.equal($('updateNotes').hidden, false);
    assert.equal($('updateNotes').textContent, '修复逐句播放偶发延迟 · 优化生词高亮命中');

    $('updateAction').click();
    assert.equal(controller.phase, 'downloading');
    await tick();
    assert.equal($('updateState').textContent, '正在下载');
    assert.equal($('updateCheck').disabled, true);
    assert.equal($('updateAction').textContent, '取消下载');
    assert.ok(!$('updateAction').classList.contains('is-primary'));

    assert.equal(typeof listeners.downloadProgress, 'function');
    listeners.downloadProgress({ loaded: 4_600_000, total: 10_000_000, done: false });
    assert.equal($('updateDetail').textContent, '下载中 46% · 4.4 MB / 9.5 MB');
    assert.equal($('updateMeter').hidden, false);
    assert.equal($('updateMeter').getAttribute('aria-valuenow'), '46');
    assert.equal($('updateFill').style.width, '46%');

    download.resolve({ downloaded: true, cached: false, size: 10_000_000 });
    await settle();
    assert.equal($('updateState').textContent, '已下载');
    assert.equal($('updateAction').textContent, '安装更新');
    assert.ok($('updateAction').classList.contains('is-primary'));
    assert.match($('updateDetail').textContent, /新版本 v1\.0\.14 安装包已就绪 · 9\.5 MB/);
    assert.equal($('updateMeter').hidden, true);

    $('updateAction').click();
    await settle();
    assert.equal(controller.phase, 'permission');
    assert.equal($('updateState').textContent, '等待系统授权');
    assert.equal($('updateAction').textContent, '安装更新');
    assert.equal(notify[0][0], '请允许安装未知应用');
    assert.equal(notify[0][1].kind, 'info');

    $('updateAction').click();
    await settle();
    assert.equal(controller.phase, 'installed');
    assert.equal($('updateState').textContent, '已打开安装器');
    assert.equal($('updateAction').textContent, '再次安装');
    assert.ok(!$('updateAction').classList.contains('is-primary'));
    assert.equal(notify[1][0], '已打开系统安装器');
    assert.equal(checkCount, 1);
  } finally { dom.window.close(); }
});

test('install NOT_DOWNLOADED or DIGEST_MISMATCH offers redownload instead of looping install', async () => {
  let downloadCalls = 0;
  let installCalls = 0;
  const api = {
    getInfo: async () => ({ versionName: '1.0.13', versionCode: 14 }),
    check: async () => ({
      currentVersion: '1.0.13', latestVersion: '1.0.14', hasUpdate: true,
      apkSize: 10_000_000, notes: '',
    }),
    download: async () => {
      downloadCalls++;
      return { downloaded: true, cached: false, size: 10_000_000 };
    },
    install: async () => {
      installCalls++;
      if (installCalls === 1) throw Object.assign(new Error('请先下载更新包'), { code: 'NOT_DOWNLOADED' });
      if (installCalls === 2) throw Object.assign(new Error('更新包校验失败，请重新下载'), { code: 'DIGEST_MISMATCH' });
      return { started: true };
    },
  };
  const { dom, controller, $, settle } = setup(api);
  try {
    await controller.open();
    await settle();
    $('updateAction').click();
    await settle();
    assert.equal(controller.phase, 'ready');
    assert.equal(downloadCalls, 1);

    $('updateAction').click();
    await settle();
    assert.equal(controller.phase, 'error');
    assert.equal($('updateState').textContent, '下载失败');
    assert.equal($('updateAction').textContent, '重新下载');

    $('updateAction').click();
    await settle();
    assert.equal(downloadCalls, 2);
    assert.equal(controller.phase, 'ready');

    $('updateAction').click();
    await settle();
    assert.equal(controller.phase, 'error');
    assert.equal($('updateState').textContent, '下载失败');
    assert.equal($('updateAction').textContent, '重新下载');

    $('updateAction').click();
    await settle();
    assert.equal(downloadCalls, 3);
    $('updateAction').click();
    await settle();
    assert.equal(controller.phase, 'installed');
  } finally { dom.window.close(); }
});

test('check failures, download failures and cancel UI state work cleanly without duplicate cancel calls', async () => {
  let mode = 'check-fail';
  let cancelCalls = 0;
  const download = deferred();
  const api = {
    getInfo: async () => ({ versionName: '1.0.13', versionCode: 14 }),
    check: async () => {
      if (mode === 'check-fail') throw new Error('无法连接 GitHub');
      return { currentVersion: '1.0.13', latestVersion: '1.0.14', hasUpdate: true, apkSize: 10_000_000, notes: '' };
    },
    download: () => download.promise,
    cancelDownload: async () => { cancelCalls++; },
    install: async () => ({ started: true }),
  };
  const { dom, controller, $, settle } = setup(api);
  try {
    await controller.open();
    await settle();
    assert.equal($('updateState').textContent, '检查失败');
    assert.equal($('updateDetail').textContent, '无法连接 GitHub');
    assert.equal($('updateCheck').disabled, false);
    assert.equal($('updateAction').hidden, true);

    mode = 'update';
    $('updateCheck').click();
    await settle();
    assert.equal($('updateState').textContent, '发现新版本');

    $('updateAction').click();
    await tick();
    assert.equal(controller.phase, 'downloading');
    download.reject(Object.assign(new Error('下载更新包失败'), { code: 'NETWORK_ERROR' }));
    await settle();
    assert.equal($('updateState').textContent, '下载失败');
    assert.equal($('updateDetail').textContent, '下载更新包失败');
    assert.equal($('updateAction').hidden, false);
    assert.equal($('updateAction').textContent, '重新下载');

    // Retry starts the download again; cancelling disables the button and prevents double-cancel.
    const second = deferred();
    api.download = () => second.promise;
    $('updateAction').click();
    await tick();
    assert.equal(controller.phase, 'downloading');
    $('updateAction').click();
    assert.equal($('updateState').textContent, '正在取消…');
    assert.equal($('updateAction').textContent, '取消中…');
    assert.equal($('updateAction').disabled, true);
    await controller.cancel();
    assert.equal(cancelCalls, 1);

    second.reject(Object.assign(new Error('已取消下载'), { code: 'CANCELLED' }));
    await settle();
    assert.equal($('updateState').textContent, '发现新版本');
    assert.equal($('updateAction').textContent, '下载更新');
    assert.equal($('updateAction').disabled, false);
  } finally { dom.window.close(); }
});

test('update feature is wired through the shell settings and native installer permissions', async () => {
  const shellJs = await readFile(new URL('../web/shell.js', import.meta.url), 'utf8');
  const manifest = await readFile(new URL('../android/app/src/main/AndroidManifest.xml', import.meta.url), 'utf8');
  const filePaths = await readFile(new URL('../android/app/src/main/res/xml/file_paths.xml', import.meta.url), 'utf8');
  const mainActivity = await readFile(new URL('../android/app/src/main/java/com/hwfee/english/MainActivity.java', import.meta.url), 'utf8');
  const plugin = await readFile(new URL('../android/app/src/main/java/com/hwfee/english/AppUpdatePlugin.java', import.meta.url), 'utf8');

  assert.match(shellJs, /import \{ createUpdateController \} from '\.\/app-update\.mjs'/);
  assert.match(shellJs, /createUpdateController\(\{ api: plugins\(\)\?\.\w+ \?\? null/);
  assert.match(shellJs, /function refreshSettings\(\)[\s\S]*updateController\.open\(\)/);
  assert.match(manifest, /android\.permission\.REQUEST_INSTALL_PACKAGES/);
  assert.match(filePaths, /<cache-path name="updates" path="updates\/"\s*\/>/);
  assert.match(mainActivity, /registerPlugin\(AppUpdatePlugin\.class\)/);
  assert.match(plugin, /@CapacitorPlugin\(name = "AppUpdate"\)/);
  // The download URL always comes from the native release parse, never from JavaScript arguments.
  assert.doesNotMatch(plugin, /call\.getString\(\s*"(?:url|apkUrl)"\s*\)/);
  const dom = new JSDOM(html);
  try {
    const group = [...dom.window.document.querySelectorAll('.settings-group-label')].map((el) => el.textContent);
    assert.deepEqual(group.slice(-2), ['外观', '关于']);
    assert.equal(dom.window.document.getElementById('updateState').textContent, '读取中…');
  } finally { dom.window.close(); }
});
