package com.hwfee.english;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Shanbay first, personal LLM fallback. Manual taps and pretranslation share the same reservations. */
final class SentenceService {
    private static final Pattern RESET_DIGITS = Pattern.compile("\\d{10,13}");
    private static final Pattern RESET_TZ = Pattern.compile(".*[+-]\\d{2}:\\d{2}$");
    private static final Pattern RESET_MILLIS = Pattern.compile("\\.\\d+$");
    private final LlmCache cache;
    private final LlmRepository fallback;
    private final ShanbaySseClient shanbay;
    private final UsageStore usage;
    private final Object quotaReadLock = new Object();
    private final ConcurrentHashMap<String, Work> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> cancelledIds = new ConcurrentHashMap<>();

    SentenceService(LlmCache cache, LlmRepository fallback, ShanbaySseClient shanbay) {
        this(cache, fallback, shanbay, new UsageStore(cache));
    }

    SentenceService(LlmCache cache, LlmRepository fallback, ShanbaySseClient shanbay, UsageStore usage) {
        this.cache = cache; this.fallback = fallback; this.shanbay = shanbay;
        this.usage = usage;
    }

    static final class Settings {
        final String cookie, key, scope;
        final LlmClient.Config config;
        Settings(String cookie, String key, LlmClient.Config config) {
            this.cookie = cookie; this.key = key; this.config = config;
            String account = "";
            if (cookie != null) for (String part : cookie.split(";")) {
                if (part.trim().startsWith("auth_token=")) { account = part.trim(); break; }
            }
            scope = LlmRepository.hash(account);
        }
        boolean hasKey() { return key != null && !key.trim().isEmpty(); }
    }

    static int words(String text) {
        if (text == null || text.isEmpty()) return 0;
        int count = 0;
        boolean inToken = false, hasLetter = false, hasLineTerminator = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (LlmRepository.isWhitespace(c)) {
                if (inToken && hasLetter && !hasLineTerminator) count++;
                inToken = false;
                hasLetter = false;
                hasLineTerminator = false;
            } else {
                inToken = true;
                // Legacy String.matches(".*[A-Za-z].*") fails on tokens containing NEL (\u0085),
                // the only regex line terminator outside LlmRepository.WHITESPACE.
                if (c == '\u0085') hasLineTerminator = true;
                if (!hasLetter && ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) hasLetter = true;
            }
        }
        if (inToken && hasLetter && !hasLineTerminator) count++;
        return count;
    }

    static String validate(String task, String text) {
        if (text == null || text.trim().isEmpty()) throw new IllegalArgumentException("没有要处理的句子");
        int wordCount = words(text);
        if (text.length() > LlmRepository.MAX_SENTENCE_LENGTH || wordCount > 300) {
            throw new IllegalArgumentException("选择内容过长，请缩小到 300 个英文词以内");
        }
        if (task.equals("analysis") && (wordCount < 10 || wordCount > 120)) {
            throw new IllegalArgumentException("长难句分析支持 10–120 个英文词");
        }
        return text; // Preserve every source character for Shanbay's component tiling.
    }

    static final class Answer {
        final JSONObject analysis;
        final String translation, provider, model, fallbackReason;
        final boolean cached;
        final long expiresAt;
        final JSONObject quota;
        Answer(JSONObject analysis, String translation, String provider, String model, boolean cached,
               String fallbackReason, long expiresAt, JSONObject quota) {
            this.analysis = analysis; this.translation = translation; this.provider = provider; this.model = model;
            this.cached = cached; this.fallbackReason = fallbackReason; this.expiresAt = expiresAt; this.quota = quota;
        }
        JSONObject json() throws JSONException {
            JSONObject result = new JSONObject().put("provider", provider).put("model", model).put("cached", cached)
                    .put("fallbackReason", fallbackReason).put("expiresAt", expiresAt);
            if (analysis != null) result.put("analysis", analysis); else result.put("translation", translation);
            if (quota.has("remainingPercent")) result.put("remainingPercent", quota.getInt("remainingPercent"));
            if (quota.has("usageAt")) result.put("usageAt", quota.getLong("usageAt"));
            if (quota.has("resetAt")) result.put("quotaResetAt", quota.getString("resetAt"));
            return result;
        }
    }

    private String primaryId(Settings settings, String task, String text) {
        return "shanbay:" + LlmRepository.hash(new JSONArray().put(task.equals("analysis") ? "v3" : "v1").put(settings.scope).put(task)
                .put(task.equals("translation") ? LlmRepository.sentence(text) : text).toString());
    }

    private Answer saved(Settings settings, String task, String text) throws JSONException {
        String id = primaryId(settings, task, text);
        String primary = cache.get(id, System.currentTimeMillis());
        if (primary != null) try {
            JSONObject value = new JSONObject(primary);
            return new Answer(value.optJSONObject("analysis"), value.optString("translation", null), "shanbay", "扇贝",
                    true, "", cache.expiresAt(id), quota(settings));
        } catch (JSONException ignored) { /* A corrupt answer is a cache miss. */ }
        LlmRepository.Result existing = fallback.cached(task, settings.config, text);
        return existing == null ? null : fallbackAnswer(settings, task, text, existing, "");
    }

    Answer request(Settings settings, String task, String source, String requestId) throws Exception {
        String text = validate(task, source);
        Answer existing = saved(settings, task, text);
        if (existing != null) { reuse(settings, task, existing, false); return existing; }
        String id = LlmRepository.hash(new JSONArray().put(settings.scope).put(settings.config.baseUrl)
                .put(settings.config.model).put(task).put(task.equals("translation") ? LlmRepository.sentence(text) : text).toString());
        Subscriber subscriber;
        Work work;
        boolean joined;
        for (;;) {
            Work own = new Work(id, settings, task, text);
            Work other = pending.putIfAbsent(id, own);
            work = other == null ? own : other;
            synchronized (work) {
                if (work.cancellation.cancelled()) { pending.remove(id, work); continue; }
                work.waiters++;
                subscriber = new Subscriber(work);
                joined = other != null;
                break;
            }
        }
        if (requestId != null && !requestId.isEmpty()) {
            pruneCancelled();
            subscribers.put(requestId, subscriber);
            if (cancelledIds.remove(requestId) != null) subscriber.cancel();
        }
        try {
            if (subscriber.cancelled) throw new ShanbaySseClient.Failure("CANCELLED", "请求已取消");
            work.future.run(); // Only the first caller executes a FutureTask.
            for (;;) {
                if (subscriber.cancelled) throw new ShanbaySseClient.Failure("CANCELLED", "请求已取消");
                try {
                    Answer result = work.future.get(150, TimeUnit.MILLISECONDS);
                    if (joined || result.cached) reuse(settings, task, result, joined);
                    return result;
                }
                catch (TimeoutException waiting) { /* A cancelled subscriber need not wait for another subscriber's LLM. */ }
            }
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new ShanbaySseClient.Failure("SERVICE_ERROR", "句子处理失败，请重试");
        } finally {
            subscriber.detach();
            if (requestId != null) subscribers.remove(requestId, subscriber);
        }
    }

    private void reuse(Settings settings, String task, Answer answer, boolean joined) {
        usage.reuse(answer.provider, answer.provider.equals("shanbay") ? settings.scope : settings.config.baseUrl,
                answer.provider.equals("shanbay") ? "扇贝" : answer.model, task, joined);
    }

    private final class Work {
        final String id;
        final SentenceCancellation cancellation = new SentenceCancellation();
        final FutureTask<Answer> future;
        int waiters;
        Work(String id, Settings settings, String task, String text) {
            this.id = id;
            future = new FutureTask<>(() -> {
                try { return load(settings, task, text, cancellation); }
                finally { pending.remove(id, this); }
            });
        }
    }

    private final class Subscriber {
        final Work work;
        volatile boolean cancelled;
        boolean detached;
        Subscriber(Work work) { this.work = work; }
        void cancel() { cancelled = true; detach(); }
        void detach() {
            synchronized (work) {
                if (detached) return;
                detached = true;
                if (--work.waiters == 0 && !work.future.isDone()) {
                    work.cancellation.cancel(); pending.remove(work.id, work);
                }
            }
        }
    }

    void cancel(String requestId) {
        Subscriber subscriber = subscribers.get(requestId);
        if (subscriber != null) subscriber.cancel();
        else { pruneCancelled(); if (cancelledIds.size() < 256) cancelledIds.put(requestId, System.currentTimeMillis()); }
    }

    private void pruneCancelled() {
        long cutoff = System.currentTimeMillis() - 60000;
        for (Map.Entry<String, Long> entry : cancelledIds.entrySet()) if (entry.getValue() < cutoff) cancelledIds.remove(entry.getKey(), entry.getValue());
    }

    private Answer load(Settings settings, String task, String text, SentenceCancellation cancellation) throws Exception {
        Answer existing = saved(settings, task, text);
        if (existing != null) return existing;
        String reason = unavailable(settings, task);
        ShanbaySseClient.Failure primaryFailure = null;
        String reset = quota(settings).optString("resetAt", "");
        if (reason.isEmpty()) {
            long started = System.nanoTime();
            boolean success = false, cancelled = false;
            usage.started("shanbay");
            try {
                ShanbaySseClient.Result result = shanbay.request(task, text, settings.cookie, cancellation);
                if (cancellation.cancelled()) throw new ShanbaySseClient.Failure("CANCELLED", "请求已取消");
                success = true;
                rememberUsage(settings, result.remainingPercent);
                String id = primaryId(settings, task, text);
                JSONObject value = new JSONObject();
                if (result.analysis != null) value.put("analysis", result.analysis); else value.put("translation", result.translation);
                cache.put(id, value.toString(), System.currentTimeMillis());
                return new Answer(result.analysis, result.translation, "shanbay", "扇贝", false, "", cache.expiresAt(id), quota(settings));
            } catch (ShanbaySseClient.Failure failure) {
                if (failure.code.equals("CANCELLED") || cancellation.cancelled()) {
                    cancelled = true;
                    throw new ShanbaySseClient.Failure("CANCELLED", "请求已取消");
                }
                rememberFailure(settings, task, failure);
                primaryFailure = failure;
                reason = failure.getMessage(); reset = failure.resetAt;
            } finally {
                try { usage.request("shanbay", settings.scope, "扇贝", task, success, cancelled,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), null); }
                finally { usage.finished("shanbay"); }
            }
        }
        if (cancellation.cancelled()) throw new ShanbaySseClient.Failure("CANCELLED", "请求已取消");
        if (!settings.hasKey()) throw new ShanbaySseClient.Failure("FALLBACK_UNAVAILABLE",
                reason + "；尚未配置回退 API，请在设置中填写密钥", reset, primaryFailure);
        try {
            LlmRepository.Result result = fallback.request(task, settings.key, settings.config, text);
            if (cancellation.cancelled()) throw new ShanbaySseClient.Failure("CANCELLED", "请求已取消");
            return fallbackAnswer(settings, task, text, result, reason);
        } catch (LlmClient.TranslationException | IllegalArgumentException error) {
            throw new ShanbaySseClient.Failure("FALLBACK_FAILED", reason + "；回退 API 也失败：" + error.getMessage(), reset, error);
        }
    }

    private Answer fallbackAnswer(Settings settings, String task, String text, LlmRepository.Result result, String reason) throws JSONException {
        JSONObject analysis = task.equals("analysis") ? adaptAnalysis(text, new JSONObject(result.value)) : null;
        return new Answer(analysis, task.equals("translation") ? result.value : null, "llm", settings.config.model,
                result.cached, reason, fallback.expiresAt(task, settings.config, text), quota(settings));
    }

    /** Retain the original whitespace while adapting the existing, validated LLM offsets. */
    static JSONObject adaptAnalysis(String raw, JSONObject original) throws JSONException {
        String normalized = LlmRepository.sentence(raw);
        if (!normalized.equals(original.getString("sentence"))) throw new JSONException("analysis source changed");
        int[] ends = new int[normalized.length() + 1];
        int normal = 0;
        java.util.regex.Matcher whitespace = LlmRepository.WHITESPACE.matcher(raw);
        int cursor = 0;
        while (cursor < raw.length()) {
            whitespace.region(cursor, raw.length());
            if (whitespace.lookingAt()) {
                int end = whitespace.end();
                if (normal > 0 && end < raw.length()) ends[++normal] = end;
                cursor = end;
            } else { ends[++normal] = ++cursor; }
        }
        JSONArray source = original.getJSONArray("segments"), components = new JSONArray();
        int previous = 0;
        for (int i = 0; i < source.length(); i++) {
            JSONObject segment = source.getJSONObject(i);
            int end = i == source.length() - 1 ? raw.length()
                    : ends[Math.min(Math.max(segment.optInt("end", 0), 0), normalized.length())];
            if (end <= previous) continue;
            String type = segment.optString("type", "other");
            String label = segment.optString("label", "");
            components.put(new JSONObject().put("type", ShanbaySseClient.TYPES.contains(type) ? type : "other")
                    .put("text", raw.substring(previous, end))
                    .put("label", label.trim().isEmpty() ? SourceAlign.labelFor(type) : label));
            previous = end;
        }
        if (components.length() == 0) throw new JSONException("analysis segments");
        if (previous < raw.length()) {
            JSONObject last = components.getJSONObject(components.length() - 1);
            last.put("text", last.getString("text") + raw.substring(previous));
        }
        return new JSONObject().put("schemaVersion", 2).put("sentence", raw).put("segments", components);
    }

    private static final class Preparation {
        int total, completed, cached, shanbay, llm;
        long expiry = Long.MAX_VALUE, retryAt;
        String error = "", errorCode = "", fallbackReason = "";
        boolean blocked;

        void add(Answer answer) {
            completed++;
            if (answer.cached) cached++;
            if (answer.provider.equals("shanbay")) shanbay++; else llm++;
            if (!answer.fallbackReason.isEmpty()) fallbackReason = answer.fallbackReason;
            expiry = Math.min(expiry, answer.expiresAt);
        }

        JSONObject analysisJson(boolean included) throws JSONException {
            return new JSONObject().put("included", included).put("total", total).put("completed", completed)
                    .put("cached", cached).put("analyzed", completed - cached).put("shanbay", shanbay).put("llm", llm)
                    .put("stopped", completed < total).put("error", error).put("errorCode", errorCode);
        }
    }

    private void preparationFailure(Settings settings, Preparation progress, Exception failure) {
        Throwable cause = failure.getCause();
        boolean sentenceOnly = cause instanceof LlmClient.AnalysisFormatException
                || (cause instanceof ShanbaySseClient.Failure && "INCOMPLETE_ANALYSIS".equals(((ShanbaySseClient.Failure) cause).code));
        progress.blocked = !sentenceOnly;
        if (sentenceOnly && !progress.error.isEmpty()) return;
        progress.error = failure.getMessage();
        progress.errorCode = failure instanceof ShanbaySseClient.Failure ? ((ShanbaySseClient.Failure) failure).code : "PREPARATION_FAILED";
        if (progress.blocked && !settings.hasKey()) {
            JSONObject state = quota(settings);
            String code = state.optString("code");
            if ("NETWORK_ERROR".equals(code) || "QUOTA_EXCEEDED".equals(code) || "RATE_LIMITED".equals(code)) {
                progress.retryAt = state.optLong("blockedUntil");
            }
        }
    }

    private void prepareOne(Settings settings, String task, String text, Preparation progress) throws Exception {
        // After an account or transport failure, still count usable cache entries without new requests.
        if (progress.blocked) {
            Answer answer = saved(settings, task, text);
            if (answer != null) { progress.add(answer); reuse(settings, task, answer, false); }
            return;
        }
        try { progress.add(request(settings, task, text, null)); }
        catch (ShanbaySseClient.Failure failure) { preparationFailure(settings, progress, failure); }
    }

    private void prepareFallbackTranslations(Settings settings, List<String> texts, LlmRepository.Enabled enabled,
                                             Preparation progress) throws Exception {
        List<String> missing = new ArrayList<>();
        for (String text : texts) {
            Answer answer = saved(settings, "translation", text);
            if (answer == null) missing.add(text);
            else { progress.add(answer); reuse(settings, "translation", answer, false); }
        }
        if (missing.isEmpty() || !enabled.getAsBoolean()) return;
        try {
            JSONObject result = fallback.pretranslate(settings.key, settings.config, missing, enabled);
            progress.completed += result.getInt("completed");
            progress.cached += result.getInt("cached");
            progress.llm += result.getInt("completed");
            if (result.getLong("expiresAt") > 0) progress.expiry = Math.min(progress.expiry, result.getLong("expiresAt"));
        } catch (LlmClient.TranslationException failure) { preparationFailure(settings, progress, failure); }
    }

    JSONObject pretranslate(Settings settings, List<String> sources, LlmRepository.Enabled enabled) throws Exception {
        return pretranslate(settings, sources, enabled, true);
    }

    JSONObject pretranslate(Settings settings, List<String> sources, LlmRepository.Enabled enabled, boolean includeAnalysis) throws Exception {
        // Translating normalizes whitespace, but two differently spaced originals need separate analyses.
        Map<String, LinkedHashSet<String>> groups = new LinkedHashMap<>();
        Preparation translations = new Preparation(), analyses = new Preparation();
        for (String source : sources) {
            String text = LlmRepository.sentence(validate("translation", source));
            LinkedHashSet<String> variants = groups.get(text);
            if (variants == null) { variants = new LinkedHashSet<>(); groups.put(text, variants); }
            int count = words(text);
            if (includeAnalysis && count >= 10 && count <= 120 && variants.add(source.trim())) analyses.total++;
        }
        List<String> texts = new ArrayList<>(groups.keySet());
        translations.total = texts.size();
        boolean failed = false;
        try {
            for (int i = 0; i < texts.size() && enabled.getAsBoolean();) {
                String unavailable = unavailable(settings, "translation");
                boolean batch = !translations.blocked && !unavailable.isEmpty() && settings.hasKey();
                int end = Math.min(texts.size(), i + (batch ? LlmRepository.BATCH_SIZE : 1));
                for (String text : texts.subList(i, end)) {
                    if (!enabled.getAsBoolean()) break;
                    if (!batch) prepareOne(settings, "translation", text, translations);
                    for (String exact : groups.get(text)) {
                        if (!enabled.getAsBoolean()) break;
                        prepareOne(settings, "analysis", exact, analyses);
                    }
                }
                // A fallback analysis can seed its translation. Batch only the remaining misses.
                if (batch && enabled.getAsBoolean()) {
                    translations.fallbackReason = unavailable;
                    prepareFallbackTranslations(settings, texts.subList(i, end), enabled, translations);
                }
                i = end;
            }
            long expiry = Math.min(translations.expiry, analyses.expiry);
            JSONObject result = new JSONObject().put("total", texts.size()).put("completed", translations.completed)
                    .put("cached", translations.cached).put("translated", translations.completed - translations.cached)
                    .put("shanbay", translations.shanbay).put("llm", translations.llm)
                    .put("fallbackReason", translations.fallbackReason).put("error", translations.error)
                    .put("retryAt", Math.max(translations.retryAt, analyses.retryAt))
                    .put("analysis", analyses.analysisJson(includeAnalysis))
                    .put("stopped", translations.completed < translations.total || analyses.completed < analyses.total)
                    .put("expiresAt", expiry == Long.MAX_VALUE ? 0 : expiry);
            JSONObject state = quota(settings);
            if (state.has("remainingPercent")) result.put("remainingPercent", state.getInt("remainingPercent"));
            if (state.has("resetAt")) result.put("quotaResetAt", state.getString("resetAt"));
            return result;
        } catch (Exception error) { failed = true; throw error; }
        finally { usage.pretranslation(settings.scope, translations.completed, translations.cached, translations.shanbay, translations.llm,
                translations.completed < translations.total || analyses.completed < analyses.total,
                failed || !translations.error.isEmpty() || !analyses.error.isEmpty(), analyses.completed, analyses.cached); }
    }

    private JSONObject readState(String key, long now) {
        try {
            String raw = cache.get(key, now);
            return raw == null ? new JSONObject() : new JSONObject(raw);
        } catch (JSONException error) { return new JSONObject(); }
    }

    synchronized JSONObject quota(Settings settings) {
        return readState("shanbay-state:" + settings.scope, System.currentTimeMillis());
    }

    /** The account endpoint is independent of sentence quota, caches and cooldowns. */
    JSONObject refreshQuota(Settings settings, ShanbayClient client, boolean force) throws Exception {
        synchronized (quotaReadLock) {
            if (settings.cookie == null || settings.cookie.trim().isEmpty()) {
                return usage(settings, 30).getJSONObject("shanbay");
            }
            long started = System.currentTimeMillis();
            long checked = quota(settings).optLong("quotaCheckedAt", 0);
            if (!force && checked > 0 && started >= checked && started - checked < 60000) {
                return usage(settings, 30).getJSONObject("shanbay");
            }
            JSONObject response;
            int percent;
            String reset;
            try {
                response = new JSONObject(client.request("GET", "/bay-translate/quota", null, settings.cookie));
                Object raw = response.opt("remaining_percent"), rawReset = response.opt("reset_at");
                if (!(raw instanceof Number) || ((Number) raw).doubleValue() != ((Number) raw).intValue()
                        || ((Number) raw).intValue() < 0 || ((Number) raw).intValue() > 100
                        || (rawReset != null && rawReset != JSONObject.NULL && !(rawReset instanceof String))) {
                    throw new JSONException("Invalid quota");
                }
                percent = ((Number) raw).intValue();
                reset = rawReset instanceof String ? (String) rawReset : "";
                if (reset.length() > 100) throw new JSONException("Invalid reset");
            } catch (JSONException invalid) {
                throw new ShanbayClient.ShanbayException("INVALID_RESPONSE", "扇贝额度返回格式无效，请重试");
            }
            synchronized (this) {
                JSONObject state = quota(settings);
                // A sentence completed during the read may have consumed more quota.
                if (state.optLong("usageAt", 0) <= started) {
                    state.put("remainingPercent", percent).put("usageAt", started).put("quotaCheckedAt", started);
                    state.remove("resetAt");
                    if (!reset.isEmpty()) state.put("resetAt", reset);
                    if (percent > 0 && "QUOTA_EXCEEDED".equals(state.optString("code"))) {
                        state.remove("blockedUntil"); state.remove("reason"); state.remove("code");
                    } else if (percent == 0 && (state.optLong("blockedUntil", 0) <= started
                            || "QUOTA_EXCEEDED".equals(state.optString("code")))) {
                        state.put("blockedUntil", resetTime(reset, started))
                                .put("reason", "扇贝额度已用完").put("code", "QUOTA_EXCEEDED");
                    }
                    cache.put("shanbay-state:" + settings.scope, state.toString(), System.currentTimeMillis());
                }
            }
            return usage(settings, 30).getJSONObject("shanbay");
        }
    }

    JSONObject usage(Settings settings, int days) throws JSONException {
        JSONObject report = usage.snapshot(days, settings.scope);
        JSONObject state = quota(settings), account = report.getJSONObject("shanbay");
        boolean connected = settings.cookie != null && !settings.cookie.trim().isEmpty();
        account.put("connected", connected).put("quotaScope", "current_session_account_shared");
        account.put("remainingPercent", state.has("remainingPercent") ? state.getInt("remainingPercent") : JSONObject.NULL);
        account.put("accountUsedPercent", state.has("remainingPercent") ? 100 - state.getInt("remainingPercent") : JSONObject.NULL);
        account.put("usageAt", state.has("usageAt") ? state.getLong("usageAt") : JSONObject.NULL);
        account.put("resetAt", state.has("resetAt") ? state.getString("resetAt") : JSONObject.NULL);
        JSONObject availability = new JSONObject();
        long now = System.currentTimeMillis();
        for (String task : new String[]{"analysis", "translation"}) {
            JSONObject selected = state;
            if (state.optLong("blockedUntil", 0) <= now) {
                selected = readState("shanbay-task-state:" + settings.scope + ':' + task, now);
            }
            boolean blocked = selected.optLong("blockedUntil", 0) > now;
            availability.put(task, new JSONObject().put("canRequest", connected && !blocked)
                    .put("code", !connected ? "NO_SESSION" : blocked ? selected.optString("code", "COOLDOWN") : "")
                    .put("reason", !connected ? "尚未连接扇贝" : blocked ? selected.optString("reason", "扇贝暂不可用") : "")
                    .put("blockedUntil", blocked ? selected.getLong("blockedUntil") : JSONObject.NULL));
        }
        account.put("availability", availability);
        report.getJSONObject("llm").put("configured", settings.hasKey());
        return report;
    }

    private synchronized String unavailable(Settings settings, String task) {
        if (settings.cookie == null || settings.cookie.trim().isEmpty()) return "尚未连接扇贝";
        long now = System.currentTimeMillis();
        JSONObject state = readState("shanbay-state:" + settings.scope, now);
        if (state.optLong("blockedUntil", 0) > now) return state.optString("reason", "扇贝暂不可用");
        JSONObject specific = readState("shanbay-task-state:" + settings.scope + ':' + task, now);
        return specific.optLong("blockedUntil", 0) > now ? specific.optString("reason", "扇贝暂不可用") : "";
    }

    private synchronized void rememberUsage(Settings settings, Integer percent) throws JSONException {
        if (percent == null) return;
        JSONObject state = quota(settings);
        if (percent > 0 && state.optInt("remainingPercent", -1) == 0 && state.optLong("blockedUntil", 0) > System.currentTimeMillis()) return;
        if (percent > 0) { state.remove("blockedUntil"); state.remove("reason"); state.remove("resetAt"); state.remove("code"); }
        state.put("remainingPercent", percent).put("usageAt", System.currentTimeMillis());
        if (percent == 0) state.put("blockedUntil", System.currentTimeMillis() + 15 * 60000)
                .put("reason", "扇贝额度已用完").put("code", "QUOTA_EXCEEDED");
        cache.put("shanbay-state:" + settings.scope, state.toString(), System.currentTimeMillis());
    }

    private synchronized void rememberFailure(Settings settings, String task, ShanbaySseClient.Failure failure) throws JSONException {
        if (failure.code.equals("INCOMPLETE_ANALYSIS")) return; // A partial sentence is not an account outage.
        long now = System.currentTimeMillis();
        long until = now + 30000;
        if (failure.code.equals("QUOTA_EXCEEDED")) until = resetTime(failure.resetAt, now);
        else if (failure.code.equals("UNAUTHORIZED") || failure.code.equals("FORBIDDEN")) until = now + 10 * 60000;
        else if (failure.code.equals("RATE_LIMITED")) until = now + 60000;
        boolean taskOnly = failure.code.equals("FORBIDDEN") || failure.code.equals("INVALID_RESPONSE")
                || failure.code.equals("INCOMPLETE_RESPONSE") || failure.code.equals("SERVICE_ERROR");
        JSONObject state = (taskOnly ? new JSONObject() : quota(settings)).put("blockedUntil", until).put("reason", failure.getMessage()).put("code", failure.code);
        if (!failure.resetAt.isEmpty()) state.put("resetAt", failure.resetAt);
        if (failure.code.equals("QUOTA_EXCEEDED")) state.put("remainingPercent", 0).put("usageAt", now);
        cache.put(taskOnly ? "shanbay-task-state:" + settings.scope + ':' + task : "shanbay-state:" + settings.scope, state.toString(), now);
    }

    static long resetTime(String raw, long now) {
        long fallback = now + 15 * 60000;
        try {
            long parsed;
            if (RESET_DIGITS.matcher(raw).matches()) { parsed = Long.parseLong(raw); if (raw.length() <= 10) parsed *= 1000; }
            else {
                String value = raw;
                java.util.TimeZone zone = java.util.TimeZone.getTimeZone("Asia/Shanghai");
                if (value.endsWith("Z")) { zone = java.util.TimeZone.getTimeZone("UTC"); value = value.substring(0, value.length() - 1); }
                else if (RESET_TZ.matcher(value).matches()) {
                    zone = java.util.TimeZone.getTimeZone("GMT" + value.substring(value.length() - 6)); value = value.substring(0, value.length() - 6);
                }
                value = RESET_MILLIS.matcher(value.replace('T', ' ')).replaceFirst("");
                java.text.SimpleDateFormat format = new java.text.SimpleDateFormat(value.length() == 10 ? "yyyy-MM-dd" : "yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT);
                format.setTimeZone(zone); format.setLenient(false);
                java.text.ParsePosition position = new java.text.ParsePosition(0);
                java.util.Date date = format.parse(value, position);
                if (date == null || position.getIndex() != value.length()) return fallback;
                parsed = date.getTime();
            }
            return parsed > now && parsed <= now + 7L * 86400000 ? parsed : fallback;
        } catch (RuntimeException invalid) { return fallback; }
    }
}
