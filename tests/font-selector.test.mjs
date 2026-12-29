import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { JSDOM } from 'jsdom';

const html = await readFile(new URL('../web/index.html', import.meta.url), 'utf8');
const shell = (await readFile(new URL('../web/shell.js', import.meta.url), 'utf8')).replace(/^import .+;\r?$/gm, '');
const settle = async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); };

const MOCK_FONTS = [
  { id: 'system', label: '跟随系统', kind: 'generic', cssFamily: '', localName: '', url: '' },
  { id: 'serif', label: '系统衬线', kind: 'generic', cssFamily: 'serif', localName: '', url: '' },
  { id: 'noto-serif', label: 'Noto Serif', kind: 'xml', cssFamily: 'noto-serif', localName: '', url: '' },
  { id: 'file-vendor-sans', label: 'Vendor Sans', kind: 'file', cssFamily: '', localName: 'Vendor Sans', url: '/system-font/file-vendor-sans' },
];

function fixture({ failSet = false } = {}) {
  const dom = new JSDOM(html, { url: 'https://localhost/', runScripts: 'outside-only', pretendToBeVisual: true });
  const w = dom.window;
  const doc = w.document;
  const calls = [];
  let selected = MOCK_FONTS[0];
  w.hydrateIcons = () => {}; w.setIcon = () => {}; w.icon = () => doc.createElement('span');
  w.createUpdateController = () => ({ open: async () => {} });
  w.Capacitor = { Plugins: {
    TabBar: {
      getMetrics: async () => ({ available: false }),
      addListener: async () => ({ remove() {} }),
      setState: async () => ({}),
      getAppearance: async () => ({ mode: 'system', dark: false }),
      getFont: async () => ({ selected, fonts: MOCK_FONTS }),
      setFont: async ({ id }) => {
        calls.push(id);
        if (failSet) throw new Error('保存失败');
        selected = MOCK_FONTS.find((f) => f.id === id);
        return { selected };
      },
    },
    Lessons: { consumeShared: async () => ({ imported: [] }) },
  } };
  for (const id of ['listenFrame', 'readFrame', 'playerFrame']) {
    const frameDoc = doc.getElementById(id).contentDocument;
    frameDoc.open(); frameDoc.write('<html><head></head><body></body></html>'); frameDoc.close();
  }
  w.eval(shell);
  return { dom, w, doc, calls };
}

test('font selector lists device fonts, applies generic/xml/file selections to all frames, and persists', async () => {
  const f = fixture();
  try {
    await settle();
    const head = f.doc.getElementById('fontHead');
    const list = f.doc.getElementById('fontList');
    assert.equal(list.children.length, MOCK_FONTS.length);
    assert.equal(f.doc.getElementById('fontCurrent').textContent, '跟随系统');

    // Open and choose an XML font family.
    head.click();
    assert.equal(list.hidden, false);
    list.querySelector('[data-id="noto-serif"]').click();
    await settle();
    assert.equal(list.hidden, true);
    assert.deepEqual(f.calls, ['noto-serif']);
    assert.equal(f.doc.getElementById('fontState').textContent, 'Noto Serif');
    assert.equal(JSON.parse(f.w.localStorage.getItem('hwfee:font')).id, 'noto-serif');
    for (const id of [null, 'listenFrame', 'readFrame', 'playerFrame']) {
      const targetDoc = id ? f.doc.getElementById(id).contentDocument : f.doc;
      assert.match(targetDoc.documentElement.style.getPropertyValue('--hwfee-font-ui'), /^noto-serif,/);
      assert.equal(targetDoc.getElementById('hwfee-custom-font'), null);
    }

    // Choose a file-backed font: injects @font-face with font-display: block.
    head.click();
    list.querySelector('[data-id="file-vendor-sans"]').click();
    await settle();
    assert.deepEqual(f.calls, ['noto-serif', 'file-vendor-sans']);
    for (const id of [null, 'listenFrame', 'readFrame', 'playerFrame']) {
      const targetDoc = id ? f.doc.getElementById(id).contentDocument : f.doc;
      const st = targetDoc.getElementById('hwfee-custom-font');
      assert.ok(st, `custom font style injected in ${id || 'shell'}`);
      assert.match(st.textContent, /font-display:block/);
      assert.match(st.textContent, /local\('Vendor Sans'\)/);
      assert.match(st.textContent, /url\('\/system-font\/file-vendor-sans'\)/);
    }

    // Switching back to system clears custom style and localStorage.
    head.click();
    list.querySelector('[data-id="system"]').click();
    await settle();
    assert.equal(f.w.localStorage.getItem('hwfee:font'), null);
    for (const id of [null, 'listenFrame', 'readFrame', 'playerFrame']) {
      const targetDoc = id ? f.doc.getElementById(id).contentDocument : f.doc;
      assert.equal(targetDoc.getElementById('hwfee-custom-font'), null);
      assert.equal(targetDoc.documentElement.style.getPropertyValue('--hwfee-font-ui'), '');
    }
  } finally { f.dom.window.close(); }
});

test('failed font change reverts selection and shows an error toast', async () => {
  const f = fixture({ failSet: true });
  try {
    await settle();
    f.doc.getElementById('fontHead').click();
    f.doc.querySelector('#fontList [data-id="serif"]').click();
    await settle();
    assert.equal(f.doc.getElementById('fontCurrent').textContent, '跟随系统');
    assert.equal(f.w.localStorage.getItem('hwfee:font'), null);
    assert.match(f.doc.getElementById('toast').textContent, /字体切换失败/);
  } finally { f.dom.window.close(); }
});
