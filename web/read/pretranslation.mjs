import { nativeLlm, getLlmConfig } from './llm.mjs';
import { paragraphSentences } from './sentences.mjs';
import { readJsonStorage, writeJsonStorage } from './lib.mjs';

const RETRY_MS = 2 * 60000;
const FAILURE_KEY = 'hwfee:pretranslation-failure';
const COMPLETED_KEY = 'hwfee:pretranslation-completed';
let running = null;
let queued = null;

function store(key, value) {
  if (value) writeJsonStorage(key, value);
  else try { globalThis.localStorage?.removeItem(key); } catch { /* In-memory state is sufficient while reading. */ }
  return value;
}
let failed = readJsonStorage(FAILURE_KEY);
let completed = readJsonStorage(COMPLETED_KEY);

function preparationId(config, article, sentences) {
  return JSON.stringify(['translation-analysis-v3', config.cacheVersion, config.routing, config.sessionScope,
    config.baseUrl, config.model, article.date, article.source, sentences]);
}
const wordCount = text => text.split(/\s+/).filter(word => /[A-Za-z]/.test(word)).length;

const sentenceCache = new WeakMap();

function sentenceEntry(article) {
  const groups = (article?.paragraphs || []).map((text, i) => paragraphSentences(text, article.sentenceGroups?.[i]));
  const all = [...new Set(groups.flat().map(text => text.trim()).filter(Boolean))];
  const entry = { paragraphs: article.paragraphs, sentenceGroups: article.sentenceGroups, groups, all,
    keyDate: undefined, keySource: undefined, requestKey: '', idKey: '', idValue: '' };
  sentenceCache.set(article, entry);
  return entry;
}

function cachedEntry(article) {
  if (!article || typeof article !== 'object') return null;
  const hit = sentenceCache.get(article);
  if (hit && hit.paragraphs === article.paragraphs && hit.sentenceGroups === article.sentenceGroups) return hit;
  return sentenceEntry(article);
}

export function articleSentences(article, startParagraph = 0) {
  const entry = cachedEntry(article);
  if (!entry) return [];
  if (!startParagraph) return entry.all;
  return [...new Set([...entry.groups.slice(startParagraph), ...entry.groups.slice(0, startParagraph)].flat()
    .map(text => text.trim()).filter(Boolean))];
}

function requestKeyFor(article) {
  const entry = cachedEntry(article);
  if (!entry) return JSON.stringify([article?.date, article?.source, articleSentences(article)]);
  if (entry.keyDate === article.date && entry.keySource === article.source && entry.requestKey) return entry.requestKey;
  entry.keyDate = article.date;
  entry.keySource = article.source;
  entry.requestKey = JSON.stringify([article.date, article.source, entry.all]);
  return entry.requestKey;
}

function preparationIdCached(config, article, entry) {
  const idKey = JSON.stringify([article.date, article.source, config.cacheVersion, config.routing, config.sessionScope,
    config.baseUrl, config.model]);
  if (entry.idKey === idKey && entry.idValue) return entry.idValue;
  entry.idKey = idKey;
  entry.idValue = preparationId(config, article, entry.all);
  return entry.idValue;
}

function* batches(sentences) {
  let batch = [], length = 0;
  for (const text of sentences) {
    if (batch.length === 400 || length + text.length > 250000) {
      yield batch;
      batch = []; length = 0;
    }
    batch.push(text); length += text.length;
  }
  if (batch.length) yield batch;
}

function status(message, options) {
  window.top?.hwfeePretranslationStatus?.(message, options);
}

/** One native job owns the active article. Entry, resume and minute ticks share its work. */
export function prepareTranslation(article, options = {}) {
  const api = nativeLlm();
  if (!api?.pretranslate || !article?.paragraphs?.length) return Promise.resolve(null);
  const key = requestKeyFor(article);
  if (running) {
    if (key === running.key && !running.obsolete && !options.force) return running.promise;
    queued = { article, key, options: { ...options, force: options.force || (queued?.key === key && queued.options.force) } };
    if (key !== running.key && !running.obsolete) {
      running.obsolete = true;
      if (running.dispatched) api.cancelPretranslation?.().catch(() => {});
    }
    return running.promise;
  }
  const job = { key, obsolete: false, dispatched: false };
  running = job;
  job.promise = prepare(job, api, article, options).catch(error => {
    if (!job.obsolete) status('预译设置读取失败：' + error.message, { error: error.message, notify: options.force });
    return null;
  }).finally(() => {
    running = null;
    const next = queued;
    queued = null;
    if (next) return prepareTranslation(next.article, next.options);
  });
  return job.promise;
}

async function prepare(job, api, article, { force = false, now, startParagraph = 0 } = {}) {
  const config = await getLlmConfig();
  if (job.obsolete) return null;
  if (!config.autoTranslate) { status('已关闭自动预加载'); return null; }
  if (!(config.canTranslate ?? config.has)) return null;
  const entry = cachedEntry(article);
  const original = entry ? entry.all : articleSentences(article);
  if (!original.length) return null;
  const id = entry ? preparationIdCached(config, article, entry) : preparationId(config, article, original);
  const time = () => now ?? Date.now();
  if (!force && completed?.id === id && time() < completed.expiresAt) {
    status('今日文章已就绪'); return null;
  }
  // Older versions stopped the entire article on its first bad sentence. Revisit that
  // article once after upgrading. Successful sentences already live in the native cache.
  if (!force && failed?.id === id && failed.status && failed.hasKey === Boolean(config.has)
      && (!failed.retryAt || time() < failed.retryAt)) {
    status(failed.status, { error: failed.detail }); return null;
  }
  if (force && completed?.id === id) completed = store(COMPLETED_KEY, null);

  const ordered = startParagraph > 0 && startParagraph < article.paragraphs.length
    ? articleSentences(article, startParagraph) : original;
  const eligible = ordered.filter(text => text.length <= 8000 && wordCount(text) <= 300);
  let expiry = Infinity, retryAt = 0, detail = '', partial = eligible.length !== ordered.length, lastResult = null;
  const stillCurrent = async () => {
    if (job.obsolete) return false;
    const current = await getLlmConfig();
    if (job.obsolete || !current.autoTranslate || Boolean(current.has) !== Boolean(config.has)) return false;
    const currentId = entry ? preparationIdCached(current, article, entry) : preparationId(current, article, original);
    return currentId === id;
  };
  function rememberFailure(message, reason) {
    const attempts = (failed?.id === id && !force ? failed.attempts || 0 : 0) + 1;
    if (retryAt) retryAt = Math.max(retryAt, time() + RETRY_MS * 2 ** Math.min(attempts - 1, 4));
    failed = store(FAILURE_KEY, { id, status: message, detail: reason, retryAt, attempts, hasKey: Boolean(config.has) });
    status(message, { error: reason, notify: force });
  }

  status('正在预加载…');
  try {
    for (const batch of batches(eligible)) {
      if (job.obsolete) return null;
      job.dispatched = true;
      const result = await api.pretranslate({ sentences: batch, includeAnalysis: true });
      job.dispatched = false;
      if (!await stillCurrent()) return null;
      lastResult = result;
      const translations = new Set(batch.map(text => text.replace(/\s+/g, ' '))).size;
      const analyses = batch.filter(text => { const n = wordCount(text); return n >= 10 && n <= 120; }).length;
      const ready = !result?.stopped && result?.total === translations && result.completed === translations
        && (!analyses || (result.analysis?.total === analyses && result.analysis.completed === analyses));
      if (!ready) {
        partial = true;
        detail ||= result?.analysis?.error || result?.error || result?.fallbackReason;
      }
      expiry = Math.min(expiry, result?.expiresAt > time() ? result.expiresAt : time() + RETRY_MS);
      retryAt = Math.max(retryAt, result?.retryAt || 0);
      if (retryAt) break;
    }
  } catch (error) {
    job.dispatched = false;
    if (!await stillCurrent()) return null;
    const reset = error.quotaResetAt || error.data?.quotaResetAt;
    const reason = error.message + (reset ? ' · 额度恢复：' + reset : '');
    rememberFailure('预加载未完成', reason);
    return null;
  }
  if (job.obsolete) return null;
  if (partial) {
    rememberFailure('预加载未完成', detail || '部分内容尚未完成，已完成的结果已保留。');
  } else {
    completed = store(COMPLETED_KEY, { id, expiresAt: expiry });
    failed = store(FAILURE_KEY, null);
    status('今日文章已就绪');
  }
  return lastResult;
}
