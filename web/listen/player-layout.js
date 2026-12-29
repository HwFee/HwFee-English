// Keep the active bilingual line inside the available stage, including older lessons.
(() => {
  if (window.__hwfeeFitLyrics) { window.__hwfeeFitLyrics(); return; }
  let previousLine;
  const style = document.createElement('style');
  style.id = 'hwfee-player-layout';
  style.textContent = '.stage{min-height:0}.ln.cur{max-height:var(--hwfee-line-height,none);'
    + 'padding:var(--hwfee-line-padding,14px) 0;overflow-y:auto;overscroll-behavior:contain;'
    + '-webkit-overflow-scrolling:touch}.ln.cur .s,.ln.cur .t{overflow-wrap:anywhere}'
    + '.stage.hwfee-tall{-webkit-mask-image:none;mask-image:none}'
    + '.stage.hwfee-tall .lyrics{transition:opacity .4s}';
  document.head.append(style);
  let lastMaxHeight = '', lastLinePadding = '', lastTransform = '';

  function fit() {
    const stage = document.getElementById('stage'), lyrics = document.getElementById('ly');
    const line = lyrics?.querySelector('.ln.cur');
    if (!stage || !line) return;
    const height = stage.getBoundingClientRect().height;
    const rawPad = Math.min(14, Math.max(0, (height - 100) / 4));
    const pad = Math.min(12, Math.max(0, (height - 100) / 4));
    const maxHeight = Math.max(0, height - pad * 2) + 'px';
    const linePadding = rawPad + 'px';
    if (maxHeight !== lastMaxHeight) {
      lastMaxHeight = maxHeight;
      stage.style.setProperty('--hwfee-line-height', maxHeight);
    }
    if (linePadding !== lastLinePadding) {
      lastLinePadding = linePadding;
      stage.style.setProperty('--hwfee-line-padding', linePadding);
    }
    const lineRect = line.getBoundingClientRect();
    const lyricsRect = lyrics.getBoundingClientRect();
    const lineHeight = lineRect.height;
    stage.classList.toggle('hwfee-tall', lineHeight > height * .7);
    if (line !== previousLine) { previousLine = line; line.scrollTop = 0; }
    const top = Math.max(pad, Math.min(height - lineHeight - pad, height * .44 - lineHeight / 2));
    const offset = lineRect.top - lyricsRect.top;
    const transform = 'translateY(' + (top - offset) + 'px)';
    if (transform !== lastTransform) {
      lastTransform = transform;
      lyrics.style.transform = transform;
    }
  }
  window.__hwfeeFitLyrics = fit;
  let frame = 0;
  function scheduleFit() {
    if (frame) return;
    frame = requestAnimationFrame(() => { frame = 0; fit(); });
  }
  function observe() {
    const stage = document.getElementById('stage');
    if (stage && window.ResizeObserver) new ResizeObserver(scheduleFit).observe(stage);
    fit();
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', observe, { once: true });
  else observe();
  window.addEventListener('resize', scheduleFit);
  window.visualViewport?.addEventListener('resize', scheduleFit);
  document.fonts?.ready.then(scheduleFit);
})();
