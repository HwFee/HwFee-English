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

  function currentLabel() {
    if (info) return formatVersion(info);
    if (release?.currentVersion) return String(release.currentVersion);
    return '—';
  }

  function view() {
    const latest = release?.latestVersion ? `v${release.latestVersion}` : '';
    const out = {
      state: '读取中…', ok: false, detail: '从 GitHub Releases 检查更新', notes: '',
      checkLabel: '检查更新', checkDisabled: true,
      showAction: false, actionLabel: '', actionDisabled: false, primary: true,
      meter: null,
    };
    switch (phase) {
      case 'unavailable':
        out.state = '仅 App 内可用';
        out.detail = '应用更新仅在 Android App 内可用';
        break;
      case 'loading':
        break;
      case 'idle':
        out.state = '尚未检查';
        out.checkDisabled = false;
        break;
      case 'checking':
        out.state = '正在检查…';
        out.detail = '正在查询 GitHub Releases…';
        out.checkLabel = '检查中…';
        break;
      case 'noRelease':
        out.state = '暂无发布';
        out.detail = 'GitHub 仓库尚未发布 Release';
        out.checkDisabled = false;
        break;
      case 'current':
        out.state = '已是最新';
        out.ok = true;
        out.detail = latest ? `最新版本 ${latest} · GitHub Releases` : 'GitHub Releases';
        out.checkDisabled = false;
        break;
      case 'missing':
        out.state = '缺少安装包';
        out.detail = `发现新版本 ${latest}，但发布中暂无 APK 安装包`;
        out.checkDisabled = false;
        break;
      case 'available': {
        const sizeText = formatBytes(release?.apkSize) || '大小未知';
        out.state = '发现新版本';
        out.ok = true;
        out.detail = latest ? `新版本 ${latest} · 安装包 ${sizeText}` : `安装包 ${sizeText} · GitHub Releases`;
        out.notes = notesPreview(release?.notes);
        out.checkDisabled = false;
        out.showAction = true;
        out.actionLabel = '下载更新';
        break;
      }
      case 'downloading':
        out.state = cancelling ? '正在取消…' : '正在下载';
        out.detail = progressText(progress);
        out.meter = progressPercent(progress);
        out.showAction = true;
        out.actionLabel = cancelling ? '取消中…' : '取消下载';
        out.actionDisabled = cancelling;
        out.primary = false;
        break;
      case 'ready': {
        const sizeText = formatBytes(downloadedSize || release?.apkSize);
        const heading = latest ? `新版本 ${latest} 安装包已就绪` : '新版本安装包已就绪';
        out.state = '已下载';
        out.ok = true;
        out.detail = sizeText ? `${heading} · ${sizeText}` : heading;
        out.checkDisabled = false;
        out.showAction = true;
        out.actionLabel = '安装更新';
        break;
      }
      case 'installing':
        out.state = '正在打开安装器…';
        out.detail = '正在唤起系统安装器…';
        out.showAction = true;
        out.actionLabel = '安装更新';
        out.actionDisabled = true;
        break;
      case 'permission':
        out.state = '等待系统授权';
        out.detail = '请在系统设置中允许本应用安装未知应用，返回后再次点按「安装更新」';
        out.checkDisabled = false;
        out.showAction = true;
        out.actionLabel = '安装更新';
        break;
      case 'installed':
        out.state = '已打开安装器';
        out.ok = true;
        out.detail = '请在系统安装器中确认更新；安装完成后重新打开应用';
        out.checkDisabled = false;
        out.showAction = true;
        out.actionLabel = '再次安装';
        out.primary = false;
        break;
      case 'error':
        if (failedAt === 'download') {
          out.state = '下载失败';
          out.detail = error || '下载更新包失败';
          out.checkDisabled = false;
          out.showAction = true;
          out.actionLabel = '重新下载';
        } else if (failedAt === 'install') {
          out.state = '安装未启动';
          out.detail = error || '无法打开系统安装器';
          out.checkDisabled = false;
          out.showAction = true;
          out.actionLabel = '安装更新';
        } else {
          out.state = '检查失败';
          out.detail = error || '检查更新失败';
          out.checkDisabled = false;
        }
        break;
    }
    return out;
  }

  function render() {
    if (!el.state) return;
    const v = view();
    el.current.textContent = currentLabel();
    el.state.textContent = v.state;
    el.state.className = 'state' + (v.ok ? ' is-ok' : '');
    el.detail.textContent = v.detail;
    if (el.notes) {
      el.notes.textContent = v.notes;
      el.notes.hidden = !v.notes;
    }
    if (el.meter && el.fill) {
      const showMeter = v.meter !== null;
      el.meter.hidden = !showMeter;
      const percent = showMeter ? v.meter : 0;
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
      if (!result || result.noRelease) phase = 'noRelease';
      else if (result.hasUpdate) phase = 'available';
      else if (result.missingAsset) phase = 'missing';
      else phase = 'current';
    } catch (failure) {
      if (current !== revision) return;
      checkedAt = now();
      failedAt = 'check';
      error = failure?.message || '检查更新失败';
      phase = 'error';
    } finally {
      if (current === revision) {
        pending = false;
        render();
      }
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
      if (current === revision) {
        cancelling = false;
        pending = false;
        render();
      }
    }
  }

  async function cancel() {
    if (phase !== 'downloading' || cancelling || typeof api?.cancelDownload !== 'function') return;
    cancelling = true;
    render();
    try {
      await api.cancelDownload();
    } catch {
      if (phase === 'downloading') {
        cancelling = false;
        render();
      }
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
      if (current === revision) {
        pending = false;
        render();
      }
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
    if (!info && !infoFailed) {
      await loadInfo();
    }
    if (pending) return;
    const stale = now() - checkedAt >= UPDATE_CHECK_TTL;
    const settled = phase === 'idle' || phase === 'current' || phase === 'noRelease'
      || phase === 'missing' || (phase === 'error' && failedAt === 'check');
    if (settled && (phase === 'idle' || stale)) void check();
  }

  return { open, check, download, cancel, install, get phase() { return phase; } };
}
