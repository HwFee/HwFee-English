// Settings "应用更新" card controller. The native AppUpdate plugin performs the
// GitHub Releases request, download and installer hand-off; this module keeps the
// card's state machine independent of Capacitor so it can be exercised in jsdom.

export const UPDATE_CHECK_TTL = 10 * 60 * 1000;

export function formatVersion(info) {
  if (!info) return '—';
  const name = String(info.versionName ?? '').trim();
  const rawCode = info.versionCode;
  const code = rawCode === null || rawCode === undefined || rawCode === '' ? NaN : Number(rawCode);
  if (!name && !Number.isFinite(code)) return '—';
  if (!name) return String(code);
  return Number.isFinite(code) ? `${name} (${code})` : name;
}

export function formatBytes(bytes) {
  const n = Number(bytes);
  if (!Number.isFinite(n) || n <= 0) return '';
  if (n >= 1024 * 1024) return `${(n / 1048576).toFixed(1)} MB`;
  if (n >= 1024) return `${(n / 1024).toFixed(n < 10240 ? 1 : 0)} KB`;
  return `${Math.round(n)} B`;
}

export function progressPercent(progress = {}) {
  const loaded = Math.max(0, Number(progress?.loaded) || 0);
  const total = Math.max(0, Number(progress?.total) || 0);
  if (total <= 0) return 0;
  return Math.min(100, Math.max(0, Math.floor((loaded / total) * 100)));
}

export function progressText(progress = {}) {
  const loaded = Math.max(0, Number(progress?.loaded) || 0);
  const total = Math.max(0, Number(progress?.total) || 0);
  if (total > 0) {
    return `下载中 ${progressPercent(progress)}% · ${formatBytes(Math.min(loaded, total))} / ${formatBytes(total)}`;
  }
  return loaded > 0 ? `下载中 · ${formatBytes(loaded)}` : '下载中…';
}

/** Release notes flatten into one short line; markdown bullets lose their markers. */
export function notesPreview(notes, limit = 180) {
  const text = String(notes || '').replace(/\r/g, '').split('\n')
    .map((line) => line.replace(/^\s*(?:[#>*•\-–—]+\s*|\d+[.)、]\s+)/, '').trim())
    .filter(Boolean)
    .join(' · ');
  return text.length > limit ? text.slice(0, limit - 1) + '…' : text;
}

const DEFAULT_VIEW = {
  state: '读取中…', ok: false, detail: '检查应用最新版本', notes: '',
  checkLabel: '检查更新', checkDisabled: true,
  showAction: false, actionLabel: '', actionDisabled: false, primary: true,
  meter: null,
};

export function createUpdateController({ api, doc = document, notify = () => {}, now = () => Date.now() }) {
  const $ = (id) => doc.getElementById(id);
  const el = {
    state: $('updateState'), current: $('updateCurrent'), detail: $('updateDetail'),
    notes: $('updateNotes'), meter: $('updateMeter'), fill: $('updateFill'),
    check: $('updateCheck'), action: $('updateAction'),
  };

  let info = null;
  let infoFailed = false;
  let infoPromise = null;
  let release = null;
  let phase = api ? 'idle' : 'unavailable';
  let failedAt = 'check';
  let error = '';
  let progress = null;
  let downloadedSize = 0;
  let checkedAt = 0;
  let pending = false;
  let cancelling = false;
  let revision = 0;

  const currentLabel = () => (info ? formatVersion(info) : release?.currentVersion ? String(release.currentVersion) : '—');
  const buildView = (patch) => ({ ...DEFAULT_VIEW, ...patch });

  function view() {
    const latest = release?.latestVersion ? `v${release.latestVersion}` : '';
    switch (phase) {
      case 'unavailable':
        return buildView({ state: '仅 App 内可用', detail: '应用更新仅在 Android App 内可用' });
      case 'idle':
        return buildView({ state: '尚未检查', checkDisabled: false });
      case 'checking':
        return buildView({ state: '正在检查…', detail: '正在查询最新版本…', checkLabel: '检查中…' });
      case 'noRelease':
        return buildView({ state: '暂无发布', detail: '暂未发布可用版本', checkDisabled: false });
      case 'current':
        return buildView({ state: '已是最新', ok: true, detail: latest ? `最新版本 ${latest}` : '当前已是最新版本', checkDisabled: false });
      case 'missing':
        return buildView({ state: '缺少安装包', detail: `发现新版本 ${latest}，但发布中暂无 APK 安装包`, checkDisabled: false });
      case 'available': {
        const sizeText = formatBytes(release?.apkSize) || '大小未知';
        return buildView({
          state: '发现新版本', ok: true,
          detail: latest ? `新版本 ${latest} · 安装包 ${sizeText}` : `安装包 ${sizeText}`,
          notes: notesPreview(release?.notes),
          checkDisabled: false, showAction: true, actionLabel: '下载更新',
        });
      }
      case 'downloading':
        return buildView({
          state: cancelling ? '正在取消…' : '正在下载',
          detail: progressText(progress),
          meter: progressPercent(progress),
          showAction: true, actionLabel: cancelling ? '取消中…' : '取消下载',
          actionDisabled: cancelling, primary: false,
        });
      case 'ready': {
        const sizeText = formatBytes(downloadedSize || release?.apkSize);
        const heading = latest ? `新版本 ${latest} 安装包已就绪` : '新版本安装包已就绪';
        return buildView({
          state: '已下载', ok: true,
          detail: sizeText ? `${heading} · ${sizeText}` : heading,
          checkDisabled: false, showAction: true, actionLabel: '安装更新',
        });
      }
      case 'installing':
        return buildView({
          state: '正在打开安装器…', detail: '正在唤起系统安装器…',
          showAction: true, actionLabel: '安装更新', actionDisabled: true,
        });
      case 'permission':
        return buildView({
          state: '等待系统授权',
          detail: '请在系统设置中允许本应用安装未知应用，返回后再次点按「安装更新」',
          checkDisabled: false, showAction: true, actionLabel: '安装更新',
        });
      case 'installed':
        return buildView({
          state: '已打开安装器', ok: true,
          detail: '请在系统安装器中确认更新；安装完成后重新打开应用',
          checkDisabled: false, showAction: true, actionLabel: '再次安装', primary: false,
        });
      case 'error':
        if (failedAt === 'download') {
          return buildView({ state: '下载失败', detail: error || '下载更新包失败', checkDisabled: false, showAction: true, actionLabel: '重新下载' });
        }
        if (failedAt === 'install') {
          return buildView({ state: '安装未启动', detail: error || '无法打开系统安装器', checkDisabled: false, showAction: true, actionLabel: '安装更新' });
        }
        return buildView({ state: '检查失败', detail: error || '检查更新失败', checkDisabled: false });
      default:
        return DEFAULT_VIEW;
    }
  }

  function render() {
    if (!el.state) return;
    const v = view();
    el.current.textContent = currentLabel();
    el.state.textContent = v.state;
    el.state.className = v.ok ? 'state is-ok' : 'state';
    el.detail.textContent = v.detail;
    if (el.notes) {
      el.notes.textContent = v.notes;
      el.notes.hidden = !v.notes;
    }
    if (el.meter && el.fill) {
      const showMeter = v.meter !== null;
      const percent = showMeter ? v.meter : 0;
      el.meter.hidden = !showMeter;
      el.fill.style.width = percent + '%';
      el.meter.setAttribute('aria-valuenow', String(percent));
    }
    el.check.textContent = v.checkLabel;
    el.check.disabled = v.checkDisabled;
    el.action.hidden = !v.showAction;
    el.action.disabled = v.actionDisabled;
    el.action.textContent = v.actionLabel;
    el.action.classList.toggle('is-primary', v.primary);
  }

  function loadInfo() {
    if (!api || typeof api.getInfo !== 'function') return Promise.resolve();
    if (infoPromise) return infoPromise;
    if (phase === 'idle') {
      phase = 'loading';
      render();
    }
    infoPromise = (async () => {
      try {
        info = await api.getInfo();
        infoFailed = false;
      } catch {
        infoFailed = true;
      } finally {
        infoPromise = null;
        if (phase === 'loading') phase = 'idle';
        render();
      }
    })();
    return infoPromise;
  }

  async function check() {
    if (!api || pending || typeof api.check !== 'function') return;
    if (phase === 'downloading' || phase === 'installing' || phase === 'checking') return;
    pending = true;
    const current = ++revision;
    phase = 'checking';
    error = '';
    progress = null;
    render();
    try {
      const result = await api.check();
      if (current !== revision) return;
      release = result || null;
      checkedAt = now();
      downloadedSize = 0;
      phase = !result || result.noRelease ? 'noRelease'
        : result.hasUpdate ? 'available'
          : result.missingAsset ? 'missing' : 'current';
    } catch (failure) {
      if (current !== revision) return;
      checkedAt = now();
      failedAt = 'check';
      error = failure?.message || '检查更新失败';
      phase = 'error';
    } finally {
      if (current === revision) { pending = false; render(); }
    }
  }

  async function download() {
    if (!api || pending || !release || typeof api.download !== 'function') return;
    pending = true;
    cancelling = false;
    const current = ++revision;
    phase = 'downloading';
    error = '';
    progress = { loaded: 0, total: Number(release.apkSize) || 0 };
    render();
    try {
      const result = await api.download();
      if (current !== revision) return;
      downloadedSize = Number(result?.size) || Number(release.apkSize) || 0;
      progress = { loaded: downloadedSize, total: downloadedSize };
      phase = 'ready';
    } catch (failure) {
      if (current !== revision) return;
      if (failure?.code === 'CANCELLED' || /取消/.test(failure?.message || '')) {
        phase = 'available';
      } else {
        failedAt = 'download';
        error = failure?.message || '下载更新包失败';
        phase = 'error';
      }
    } finally {
      if (current === revision) { cancelling = false; pending = false; render(); }
    }
  }

  async function cancel() {
    if (phase !== 'downloading' || cancelling || typeof api?.cancelDownload !== 'function') return;
    cancelling = true;
    render();
    try {
      await api.cancelDownload();
    } catch {
      if (phase === 'downloading') { cancelling = false; render(); }
    }
  }

  async function install() {
    if (!api || pending || typeof api.install !== 'function') return;
    pending = true;
    const current = ++revision;
    phase = 'installing';
    error = '';
    render();
    try {
      const result = await api.install();
      if (current !== revision) return;
      if (result?.needsPermission) {
        phase = 'permission';
        notify('请允许安装未知应用', { kind: 'info', detail: '授权后返回设置页，再次点按「安装更新」' });
      } else if (result?.started) {
        phase = 'installed';
        notify('已打开系统安装器', { kind: 'success' });
      } else {
        failedAt = 'install';
        error = '未能打开系统安装器';
        phase = 'error';
      }
    } catch (failure) {
      if (current !== revision) return;
      if (failure?.code === 'NOT_DOWNLOADED' || failure?.code === 'DIGEST_MISMATCH') {
        downloadedSize = 0;
        failedAt = release?.hasUpdate ? 'download' : 'check';
      } else {
        failedAt = 'install';
      }
      error = failure?.message || '无法打开系统安装器';
      phase = 'error';
    } finally {
      if (current === revision) { pending = false; render(); }
    }
  }

  function onAction() {
    if (pending && phase !== 'downloading') return;
    if (phase === 'downloading') { void cancel(); return; }
    if (phase === 'available' || (phase === 'error' && failedAt === 'download')) { void download(); return; }
    if (phase === 'ready' || phase === 'permission' || phase === 'installed'
        || (phase === 'error' && failedAt === 'install')) void install();
  }

  function onProgress(event) {
    if (phase !== 'downloading') return;
    progress = {
      loaded: Math.max(0, Number(event?.loaded) || 0),
      total: Math.max(0, Number(event?.total) || 0),
    };
    render();
  }

  if (el.check) el.check.addEventListener('click', () => void check());
  if (el.action) el.action.addEventListener('click', onAction);
  if (api && typeof api.addListener === 'function') {
    try {
      Promise.resolve(api.addListener('downloadProgress', onProgress)).catch(() => {});
    } catch {}
  }
  render();

  /** Called when the settings pane opens: load the version, then auto-check when stale. */
  async function open() {
    if (!api || typeof api.check !== 'function') {
      phase = 'unavailable';
      render();
      return;
    }
    if (!info && !infoFailed) await loadInfo();
    if (pending) return;
    const stale = now() - checkedAt >= UPDATE_CHECK_TTL;
    const settled = phase === 'idle' || phase === 'current' || phase === 'noRelease'
      || phase === 'missing' || (phase === 'error' && failedAt === 'check');
    if (settled && (phase === 'idle' || stale)) void check();
  }

  return { open, check, download, cancel, install, get phase() { return phase; } };
}
