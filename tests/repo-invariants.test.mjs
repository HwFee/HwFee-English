import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { findBrokenDocLinks } from '../tools/check-doc-links.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function walkFiles(dir, extensions) {
  const out = [];
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      out.push(...walkFiles(full, extensions));
    } else if (extensions.some((ext) => entry.name.endsWith(ext))) {
      out.push(full);
    }
  }
  return out;
}

function readRel(rel) {
  return fs.readFileSync(path.join(root, rel), 'utf8');
}

test('iframe tabs route Capacitor calls through window.top', () => {
  for (const sub of ['web/read', 'web/listen']) {
    for (const file of walkFiles(path.join(root, sub), ['.js', '.mjs'])) {
      const text = fs.readFileSync(file, 'utf8');
      if (!/\bCapacitor\b/.test(text)) continue;
      assert.match(
        text,
        /window\.top\??\.Capacitor/,
        `${path.relative(root, file)} uses Capacitor inside an iframe without window.top?.Capacitor`,
      );
      assert.doesNotMatch(
        text,
        /(?<!top\??\.)\bwindow\.Capacitor\.Plugins\b/,
        `${path.relative(root, file)} calls window.Capacitor.Plugins directly inside an iframe`,
      );
    }
  }
});

test('WebView stays hardware-accelerated for native liquid-glass backdrop sampling', () => {
  const glassHost = readRel('android/app/src/main/java/com/hwfee/english/glass/GlassHost.kt');
  assert.match(glassHost, /webView\.setLayerType\(\s*View\.LAYER_TYPE_HARDWARE\s*,\s*null\s*\)/);
  for (const file of walkFiles(path.join(root, 'android/app/src/main'), ['.java', '.kt'])) {
    const text = fs.readFileSync(file, 'utf8');
    assert.doesNotMatch(
      text,
      /LAYER_TYPE_SOFTWARE/,
      `${path.relative(root, file)} must not switch WebView to software rendering`,
    );
  }
});

test('Keystore secrets stay isolated in native layer and file/content WebView access stays disabled', () => {
  const mainActivity = readRel('android/app/src/main/java/com/hwfee/english/MainActivity.java');
  assert.match(mainActivity, /setAllowFileAccess\(\s*false\s*\)/);
  assert.match(mainActivity, /setAllowContentAccess\(\s*false\s*\)/);

  const vault = readRel('android/app/src/main/java/com/hwfee/english/Vault.java');
  assert.match(vault, /KEY_ALIAS\s*=\s*"hwfee\.vault\.v1"/);
  assert.match(vault, /AES\/GCM\/NoPadding/);

  for (const pluginRel of [
    'android/app/src/main/java/com/hwfee/english/ShanbayPlugin.java',
    'android/app/src/main/java/com/hwfee/english/LlmPlugin.java',
  ]) {
    const code = readRel(pluginRel);
    assert.doesNotMatch(
      code,
      /\.put\(\s*"[^"]+"\s*,\s*Vault\.get\(/,
      `${pluginRel} must never place raw Vault secrets into a JSObject response`,
    );
    assert.doesNotMatch(
      code,
      /\.put\(\s*"(?:cookie|apiKey|key)"\s*,/,
      `${pluginRel} must never expose raw cookie or API key fields to JS`,
    );
  }
});

test('design palette tokens and native island reserve CSS vars stay synchronized', () => {
  const shellCss = readRel('web/shell.css');
  const readCss = readRel('web/read/style.css');
  const brandScript = readRel('tools/generate-brand-assets.mjs');

  for (const hex of ['#F5F5F7', '#0071E3', '#FF6B00', '#1C1C1E', '#2997FF']) {
    const re = new RegExp(hex, 'i');
    assert.match(shellCss, re, `web/shell.css missing token ${hex}`);
    assert.match(readCss, re, `web/read/style.css missing token ${hex}`);
    assert.match(brandScript, re, `tools/generate-brand-assets.mjs missing token ${hex}`);
  }

  const shellJs = readRel('web/shell.js');
  assert.match(shellJs, /--island-reserve/);
  assert.match(shellJs, /--hwfee-nav-inset/);
});

test('Shanbay wordbook creation always includes business_id', () => {
  for (const file of walkFiles(path.join(root, 'web'), ['.js', '.mjs'])) {
    const text = fs.readFileSync(file, 'utf8');
    const postRe = /call\(\s*['"]\/wordscollection\/words['"]\s*,\s*['"]POST['"]\s*,([^)]+)\)/g;
    let match;
    while ((match = postRe.exec(text)) !== null) {
      assert.match(
        match[1],
        /business_id/,
        `${path.relative(root, file)} posts to /wordscollection/words without business_id`,
      );
    }
  }
});

test('LessonServer serves imported lessons read-only without rewriting disk files', () => {
  const serverJava = readRel('android/app/src/main/java/com/hwfee/english/LessonServer.java');
  assert.doesNotMatch(serverJava, /FileOutputStream|FileWriter|Files\.write|RandomAccessFile\([^,]+,\s*"rw"/);
});

test('package version and Android SDK toolchain versions stay synchronized', () => {
  const pkg = JSON.parse(readRel('package.json'));
  const buildGradle = readRel('android/app/build.gradle');
  const variablesGradle = readRel('android/variables.gradle');
  assert.match(
    buildGradle,
    new RegExp(`versionName\\s+"${pkg.version.replaceAll('.', '\\.')}"`),
    'android/app/build.gradle versionName must match package.json version',
  );
  assert.match(variablesGradle, /compileSdkVersion\s*=\s*37\b/);
});

test('all relative markdown links resolve to existing files', () => {
  const broken = findBrokenDocLinks(root);
  assert.deepEqual(broken, []);
});

test('no duplicate .claude/skills mirror alongside .agents/skills', () => {
  assert.equal(
    fs.existsSync(path.join(root, '.claude', 'skills')),
    false,
    '.claude/skills duplicates .agents/skills and must not be recreated',
  );
});

test('only the cherina-pod pointer skill stays under .agents/skills', () => {
  assert.deepEqual(
    fs.readdirSync(path.join(root, '.agents', 'skills')).sort(),
    ['cherina-pod'],
    '.agents/skills must only carry the cherina-pod pointer; Apple HIG packs were pruned',
  );
  assert.equal(
    fs.existsSync(path.join(root, 'skills-lock.json')),
    false,
    'skills-lock.json tracks the pruned Apple HIG skill pack and must not be recreated',
  );
});

test('no font binaries are bundled under web/ or android/app/src/main/res/font/', () => {
  const fontExts = ['.woff', '.woff2', '.ttf', '.otf'];
  assert.deepEqual(walkFiles(path.join(root, 'web'), fontExts), []);
  assert.deepEqual(walkFiles(path.join(root, 'android/app/src/main/res/font'), fontExts), []);
});
