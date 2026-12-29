// Live library state, injected by LessonServer after the generated library has rendered.
(() => {
  if (!document.getElementById('hwfee-library-v3')) {
    const link = document.createElement('link');
    link.id = 'hwfee-library-v3';
    link.rel = 'stylesheet';
    link.href = '/listen/library-v3.css';
    document.head.append(link);
  }
  const wireCoverImg = (img) => {
    if (!img) return img;
    img.decoding = 'async';
    if (img.complete && img.naturalWidth > 0) img.classList.add('is-loaded');
    else img.addEventListener('load', () => img.classList.add('is-loaded'), { once: true });
    return img;
  };
  let lessons;
  try { lessons = JSON.parse(document.getElementById('data').textContent).lessons; } catch { return; }
  const lessonById = new Map();
  for (const lesson of lessons) {
    lessonById.set(lesson.id, lesson);
    if (lesson.dir) lessonById.set(lesson.dir, lesson);
    for (const legacyId of (lesson.legacyIds || [])) lessonById.set(legacyId, lesson);
  }
  let active = null;
  let lastRender = '';
  let lastCardsRender = '';
  let lastFilter = '';
  let cardEntries = null;
  // Progress includes every stage checkpoint. Reparse only the keys whose stored text changed.
  const parsed = new Map();
  let renderProgress;
  const doneCounts = new WeakMap();
  let dirtyRender = false;
  let lastSessionKey = '';
  let lastActivityPaintKey = null;
  let statRefs = null;
  let lastSavedHeaderCount = null;
  let lastSavedHeaderHead = null;
  let lastSavedRenderSig = null;
  const sessionKey = (session) => session
    ? `${session.dir || ''}|${session.id || ''}|${session.segment ?? ''}|${session.step ?? ''}|${session.playing ? 1 : 0}`
    : '';
  const read = (key) => {
    try {
      const raw = localStorage.getItem(key);
      if (parsed.get(key)?.raw === raw) return parsed.get(key).value;
      const value = JSON.parse(raw);
      parsed.set(key, { raw, value });
      return value;
    } catch { return null; }
  };
  const idOf = (value) => {
    if (!value) return '';
    const id = /^\/lessons\/([^/]+)/.exec(value.dir || '')?.[1] || value.dir || value.id || '';
    return lessonById.get(id)?.id || id;
  };
  const doneCount = (lesson) => {
    const p = progress(lesson);
    const memoizable = p !== null && typeof p === 'object';
    if (memoizable) {
      const hit = doneCounts.get(p);
      if (hit !== undefined) return hit;
    }
    const steps = p && p.steps;
    let count = 0;
    if (steps) for (const k in steps) if (steps[k] >= 4) count++;
    const value = Math.min(lesson.segments || 0, count);
    if (memoizable) doneCounts.set(p, value);
    return value;
  };
  const lessonFromHref = (raw) => {
    const id = /^\/lessons\/([^/]+)/.exec(raw || '')?.[1] || (raw || '').split('/').pop();
    return lessonById.get(id) || lessonById.get(raw);
  };
  const getCardEntries = () => {
    if (cardEntries) return cardEntries;
    const out = [];
    for (const card of document.querySelectorAll('#grid .card')) {
      const link = card.querySelector('a[href*="player.html"]');
      const lesson = lessonFromHref(link?.getAttribute('href'));
      if (!lesson) continue;
      out.push({
        card,
        lesson,
        link,
        primary: card.querySelector('.links a.pri'),
        fill: card.querySelector('.pg i'),
        label: card.querySelector('.pgt'),
      });
    }
    if (out.length) cardEntries = out;
    return out;
  };
  const progress = (lesson) => {
    if (!renderProgress.has(lesson.id)) {
      const existing = read('cherina-lesson:' + lesson.id);
      const legacy = (lesson.legacyIds || []).map(id => read('cherina-lesson:' + id)).filter(Boolean)
        .sort((a, b) => Math.max(0, ...Object.values(b.parts || {}).map(p => p.at || 0))
          - Math.max(0, ...Object.values(a.parts || {}).map(p => p.at || 0)));
      const value = existing || legacy[0] || read('cherina-lesson:' + lesson.id.replace(/^(cet4|cet6)-/, '')) || {};
      renderProgress.set(lesson.id, value);
    }
    return renderProgress.get(lesson.id);
  };
  const make = (tag, text, cls) => {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    if (cls) node.className = cls;
    return node;
  };
  const PLAY_PATH = 'M8.2 5.6v12.8a1.2 1.2 0 0 0 1.84 1.02l10.1-6.4a1.2 1.2 0 0 0 0-2.04l-10.1-6.4A1.2 1.2 0 0 0 8.2 5.6z';
  const playSvg = (size, extra = '') =>
    `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="currentColor"${extra}><path d="${PLAY_PATH}"/></svg>`;
  const glyph = (playing) => playing
    ? '<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="4.8" width="4.3" height="14.4" rx="1.5"/><rect x="13.7" y="4.8" width="4.3" height="14.4" rx="1.5"/></svg>'
    : playSvg(22);

  function render() {
    dirtyRender = false;
    lastSessionKey = sessionKey(active);
    renderProgress = new Map();
    renderActivity();
    const last = read('hwfee:listen:last') || read('cherina-pod:last');
    const pick = lessonById.get(idOf(active))
      || lessonById.get(idOf(last))
      || lessonById.get(last?.id)
      || lessons.find((lesson) => doneCount(lesson) < lesson.segments)
      || lessons[0];
    const hero = document.getElementById('hero');
    if (!pick || !hero) return;
    const st = progress(pick);
    const isActive = pick.id === idOf(active);
    const segment = Math.min(pick.segments || 1, Math.max(1,
      isActive ? active.segment || st.seg + 1 || 1 : pick.id === idOf(last) ? last?.segment || last?.seg || st.seg + 1 || 1 : st.seg + 1 || 1));
    const doneParts = new Array(lessons.length);
    const segParts = new Array(lessons.length);
    for (let i = 0; i < lessons.length; i++) {
      doneParts[i] = doneCount(lessons[i]);
      segParts[i] = progress(lessons[i]).seg || 0;
    }
    const doneSig = doneParts.join(',');
    const cardsSig = `${doneSig}|${segParts.join(',')}`;
    const signature = `${pick.id}|${segment}|${active?.playing ? 1 : 0}|${active?.step ?? ''}|${st.step ?? ''}|${last ? 1 : 0}`;
    if (signature === lastRender && courseFilter === lastFilter && cardsSig === lastCardsRender) return;
    const heroChanged = signature !== lastRender;
    const cardsChanged = cardsSig !== lastCardsRender;
    lastRender = signature;
    lastFilter = courseFilter;
    lastCardsRender = cardsSig;
    renderCourseFilter();
    if (heroChanged) {
      hero.href = pick.dir + '/player.html#seg=' + segment;
      const cover = make('div', undefined, 'cover');
      if (pick.image) {
        const img = wireCoverImg(make('img')); img.src = pick.image; img.alt = '';
        img.onerror = () => img.remove(); cover.append(img);
      }
      cover.append(make('span', (pick.podcast || pick.title || '?').trim()[0].toUpperCase()));
      const body = make('div', undefined, 'm');
      const status = isActive ? active.playing ? '正在播放' : '已暂停'
        : last || st.steps ? '继续练习' : null;
      hero.classList.toggle('is-playing', isActive && Boolean(active.playing));
      const kicker = isActive ? active.playing ? '正在精听' : '继续精听'
        : last || st.steps ? '继续精听' : '开始精听';
      body.append(make('div', kicker, 'hk'));
      const step = isActive ? active.step ?? st.step : st.step;
      const stText = status
        ? `${status} · 第 ${segment} 段${Number.isInteger(step) ? ' · ' + ['盲听', '精听', '对照', '再盲听'][step] : ''}`
        : `从第 ${segment} 段开始`;
      body.append(make('div', pick.title, 'tt'), make('div', pick.podcast || '', 'ss'),
        make('div', `共 ${pick.segments} 段${pick.duration ? ' · ' + Math.round(pick.duration / 60) + ' 分钟' : ''}`, 'ss'));
      const go = make('span', undefined, 'go'); go.innerHTML = glyph(isActive && active.playing);
      go.setAttribute('aria-label', isActive && active.playing ? '暂停' : '播放');
      const row = make('div', undefined, 'hrow');
      row.append(cover, body);
      const act = make('div', undefined, 'hact');
      const stEl = make('div', stText, 'st' + (isActive && active.playing ? ' is-live' : ''));
      act.append(stEl, go);
      hero.replaceChildren(row, act);
    }
    if (!cardsChanged) return;
    for (const entry of getCardEntries()) {
      const { lesson, fill, label, link } = entry;
      const p = progress(lesson);
      const done = doneCount(lesson);
      const width = Math.round(done / Math.max(1, lesson.segments) * 100) + '%';
      if (fill && fill.style.width !== width) fill.style.width = width;
      const text = `${done} / ${lesson.segments} 已完成`;
      if (label && label.textContent !== text) label.textContent = text;
      const href = lesson.dir + '/player.html#seg=' + Math.min(lesson.segments || 1, (p.seg || 0) + 1);
      if (link && link.getAttribute('href') !== href) link.setAttribute('href', href);
    }
  }

  function renderActivity() {
    const summary = window.__hwfeeActivity?.summary();
    if (!summary) return;
    if (statRefs && !statRefs.root.isConnected) statRefs = null;
    if (!statRefs) {
      const root = document.getElementById('stats');
      if (!root) return;
      const tiles = root.querySelectorAll('.stat');
      if (tiles.length < 3) return;
      const numbers = [], units = [];
      for (let i = 0; i < 3; i++) {
        const number = tiles[i].querySelector('.v');
        numbers.push(number);
        units.push(number ? number.querySelector('small') : null);
      }
      statRefs = { root, numbers, units, dots: [...tiles[0].querySelectorAll('.week i')] };
    }
    const minutes = Math.floor(summary.seconds / 60);
    let weekSig = '';
    for (let i = 0; i < statRefs.dots.length; i++) {
      const day = summary.days[statRefs.dots[i].title];
      weekSig += day && (day.segs > 0 || day.sec >= 120) ? '1' : '0';
    }
    const paintKey = `${summary.streak}|${minutes}|${summary.segments}|${weekSig}`;
    if (paintKey === lastActivityPaintKey) return;
    lastActivityPaintKey = paintKey;
    const values = [summary.streak, minutes, summary.segments];
    for (let i = 0; i < 3; i++) {
      const number = statRefs.numbers[i];
      if (!number || number.firstChild?.textContent === String(values[i])) continue;
      const unit = statRefs.units[i];
      number.replaceChildren(document.createTextNode(String(values[i])));
      if (unit) number.append(unit);
    }
    for (let i = 0; i < statRefs.dots.length; i++) {
      const dot = statRefs.dots[i];
      const day = summary.days[dot.title];
      dot.classList.toggle('on', Boolean(day && (day.segs > 0 || day.sec >= 120)));
    }
  }
  let savedExpanded = false;
  let courseFilter = 'all';
  let openCourseMenu = null;
  const playGlyph = playSvg(16, ' aria-hidden="true"');
  const bookmarkGlyph = '<svg width="16" height="16" viewBox="0 0 256 256" fill="currentColor" aria-hidden="true"><path d="M184,32H72A16,16,0,0,0,56,48V224a8,8,0,0,0,12.24,6.78L128,193.43l59.77,37.35A8,8,0,0,0,200,224V48A16,16,0,0,0,184,32Z"/></svg>';

  function openReviewFromView() {
    let opened = false;
    try { opened = window.hwfeeOpenReview?.(); } catch {}
    if (opened === false) {
      try { window.parent?.hwfeeToast?.('还没有收藏的句子'); } catch {}
    }
    return opened === true;
  }

  function renderSavedHeader(count) {
    const head = document.getElementById('hSaved');
    if (!head) return;
    if (count === lastSavedHeaderCount && head === lastSavedHeaderHead) return;
    lastSavedHeaderCount = count;
    lastSavedHeaderHead = head;
    const title = make('span', undefined, 'saved-title');
    title.append(make('span', '收藏的句子'));
    if (count) title.append(make('small', String(count)));
    const review = make('button', '开始复习 ›', 'review-link');
    review.type = 'button'; review.hidden = !count;
    review.onclick = openReviewFromView;
    head.replaceChildren(title, review);
  }
  window.hwfeeRenderSavedHeader = renderSavedHeader;

  function removeSaved(item) {
    void window.__hwfeeSaved?.pause();
    window.__hwfeeSavedState?.remove(item);
    window.hwfeeRefreshSaved?.();
    try {
      window.parent?.hwfeeToast?.('已取消收藏', { undo: () => {
        window.__hwfeeSavedState?.restore(item);
        window.hwfeeRefreshSaved?.();
      } });
    } catch {}
  }

  window.renderSaved = function renderSavedV3() {
    const box = document.getElementById('saved');
    if (!box) return;
    const rows = (window.__hwfeeSavedState?.read() || []).slice().sort((a, b) => (b.at || 0) - (a.at || 0));
    renderSavedHeader(rows.length);
    let sig = savedExpanded ? '1|' : '0|';
    for (const item of rows) {
      sig += `${item.k || ''}\u0001${item.s || ''}\u0001${item.t || ''}\u0001${item.title || item.podcast || ''}\u0001${item.segment || item.seg || ''}\u0002`;
    }
    if (sig === lastSavedRenderSig && box.firstChild) return;
    lastSavedRenderSig = sig;
    box.replaceChildren();
    if (!rows.length) {
      box.append(make('div', '精听或对照时点句子下方的书签，就能收藏到这里', 'empty'));
      return;
    }
    const visible = savedExpanded ? rows : rows.slice(0, 3);
    for (const item of visible) {
      const row = make('div', undefined, 'sv');
      const main = make('div', undefined, 'sv-main');
      main.setAttribute('role', 'button'); main.tabIndex = 0;
      main.setAttribute('aria-label', '跳回原课：' + (item.s || '收藏句子'));
      main.append(make('div', item.s || '', 's'), make('div', item.t || '', 't'));
      const source = make('div', undefined, 'w');
      source.append(make('span', item.title || item.podcast || '原课程', 'sv-source-title'));
      const segment = Number(item.segment || item.seg);
      source.append(make('span', `${segment > 0 ? '· 第 ' + segment + ' 段 ' : ''}›`, 'sv-source-seg'));
      main.append(source);
      const open = () => { try { window.parent?.hwfeeOpenSavedSentenceInLesson?.(item); } catch {} };
      main.onclick = open;
      main.onkeydown = event => {
        if (event.key !== 'Enter' && event.key !== ' ') return;
        event.preventDefault(); open();
      };
      const actions = make('div', undefined, 'sv-actions');
      const play = make('button', undefined, 'sv-play');
      play.type = 'button'; play.dataset.k = item.k; play.innerHTML = playGlyph;
      play.setAttribute('aria-label', '播放句子');
      play.onclick = () => { void window.__hwfeeSaved?.play(item); };
      const remove = make('button', undefined, 'sv-remove');
      remove.type = 'button'; remove.innerHTML = bookmarkGlyph;
      remove.title = '取消收藏'; remove.setAttribute('aria-label', '取消收藏');
      remove.dataset.removeSaved = item.k;
      remove.onclick = () => removeSaved(item);
      actions.append(play, remove); row.append(main, actions); box.append(row);
    }
    if (rows.length > 3) {
      const toggle = make('button', undefined, 'saved-toggle');
      toggle.type = 'button';
      toggle.append(make('span', savedExpanded ? '收起' : `查看全部 ${rows.length} 句`), make('span', savedExpanded ? '▴' : '▾'));
      toggle.setAttribute('aria-expanded', String(savedExpanded));
      toggle.onclick = () => { savedExpanded = !savedExpanded; window.hwfeeRefreshSaved?.(); };
      box.append(toggle);
    }
  };

  function renderCourseFilter() {
    let activeCount = 0;
    for (const entry of getCardEntries()) {
      const { card, lesson, primary } = entry;
      const done = doneCount(lesson);
      const practicing = done > 0 && done < lesson.segments;
      if (practicing) activeCount++;
      const hidden = courseFilter === 'active' && !practicing;
      if (card.hidden !== hidden) card.hidden = hidden;
      const label = practicing ? `继续第 ${Math.min(lesson.segments, done + 1)} 段` : '精听';
      if (primary && primary.textContent !== label) primary.textContent = label;
    }
    const all = document.querySelector('#courseFilter [data-filter="all"]');
    const current = document.querySelector('#courseFilter [data-filter="active"]');
    const allLabel = `全部 ${lessons.length}`;
    const activeLabel = `练习中 ${activeCount}`;
    if (all && all.textContent !== allLabel) all.textContent = allLabel;
    if (current && current.textContent !== activeLabel) current.textContent = activeLabel;
  }

  function installCourseControls() {
    const head = document.getElementById('hLib');
    if (head && !document.getElementById('courseFilter')) {
      const title = make('span', '课程库', 'library-title');
      const filter = make('div', undefined, 'mini-seg'); filter.id = 'courseFilter';
      for (const [value, label] of [['all', '全部'], ['active', '练习中']]) {
        const button = make('button', label); button.type = 'button'; button.dataset.filter = value;
        button.classList.toggle('is-on', value === courseFilter);
        button.setAttribute('aria-pressed', String(value === courseFilter));
        button.onclick = () => {
          courseFilter = value;
          for (const option of filter.children) {
            option.classList.toggle('is-on', option === button);
            option.setAttribute('aria-pressed', String(option === button));
          }
          lastFilter = value;
          renderProgress = new Map();
          renderCourseFilter();
        };
        filter.append(button);
      }
      head.replaceChildren(title, filter);
    }
    for (const { card, lesson } of getCardEntries()) {
      if (card.querySelector('.dots')) continue;
      const top = card.querySelector('.top');
      const more = make('button', '⋯', 'dots'); more.type = 'button';
      more.setAttribute('aria-label', '更多操作'); more.setAttribute('aria-expanded', 'false');
      const menu = make('div', undefined, 'course-menu'); menu.hidden = true;
      const remove = make('button', '删除该课程'); remove.type = 'button';
      more.onclick = event => {
        event.stopPropagation();
        const opening = menu.hidden;
        if (openCourseMenu && openCourseMenu !== menu) {
          openCourseMenu.hidden = true;
          openCourseMenu.closest('.card')?.querySelector('.dots')?.setAttribute('aria-expanded', 'false');
        }
        menu.hidden = !opening; more.classList.toggle('is-open', opening); more.setAttribute('aria-expanded', String(opening));
        openCourseMenu = opening ? menu : null;
      };
      remove.onclick = async event => {
        event.stopPropagation(); remove.disabled = true;
        try { await window.parent?.hwfeeRemoveLesson?.(lesson); } catch {}
        remove.disabled = false; menu.hidden = true; openCourseMenu = null;
      };
      menu.append(remove); top?.append(more); card.append(menu);
    }
  }

  function installReviewCopy() {
    const panel = document.getElementById('rv');
    let reviewVisible = false;
    if (panel) new MutationObserver(() => {
      const open = panel.classList.contains('on');
      if (open === reviewVisible) return;
      reviewVisible = open;
      try { window.parent?.hwfeeReviewView?.(open); } catch {}
    }).observe(panel, { attributes: true, attributeFilter: ['class'] });
  }

  function installPreview() {
    const reviewStat = document.querySelector('#stRev .k');
    if (reviewStat && !reviewStat.querySelector('.chev-mini')) reviewStat.append(make('span', '›', 'chev-mini'));
    const stat = document.getElementById('stRev');
    if (stat) stat.onclick = openReviewFromView;
    installCourseControls();
    installReviewCopy();
    for (const img of document.querySelectorAll('#grid .cover img')) wireCoverImg(img);
    document.addEventListener('click', event => {
      const remove = event.target.closest?.('[data-remove-saved]');
      if (remove && !remove.classList.contains('sv-remove')) {
        const item = window.__hwfeeSavedState?.read().find(row => row.k === remove.dataset.removeSaved);
        if (item) { event.preventDefault(); removeSaved(item); }
        return;
      }
      if (!openCourseMenu || event.target.closest?.('.course-menu,.dots')) return;
      openCourseMenu.hidden = true; openCourseMenu = null;
      for (const button of document.querySelectorAll('.dots.is-open')) { button.classList.remove('is-open'); button.setAttribute('aria-expanded', 'false'); }
    });
    window.hwfeeRefreshSaved?.();
  }

  window.hwfeeUpdateLibrary = (session) => {
    active = session;
    if (!dirtyRender && sessionKey(active) === lastSessionKey) return;
    render();
  };
  window.addEventListener('storage', event => {
    if (!event.key || /^(cherina-lesson:|cherina-pod:activity|cherina-pod:last|hwfee:listen:last)/.test(event.key)) {
      dirtyRender = true;
      render();
    }
  });
  window.addEventListener('pageshow', () => { dirtyRender = true; render(); });
  // load waits for every image; the shell needs working links before remote assets finish.
  installPreview();
  render();
  document.documentElement.classList.remove('hwfee-boot');
  try { window.parent?.hwfeeListenReady?.(window); } catch {}
})();
