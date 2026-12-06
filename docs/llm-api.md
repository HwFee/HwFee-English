# Sentence tools, routing & caching (`LlmPlugin` / `web/read/llm.mjs`)

- **Routing**: **Shanbay official SSE first, personal OpenAI-compatible API fallback** (default DeepSeek) for manual tools and pretranslation. Valid 30-day cached answers (primary or fallback) win before any network call. No URL or credential is accepted from JavaScript.
- **Analysis alignment & gates**: `SourceAlign.java` rebuilds spans from the original sentence because providers normalize whitespace/punctuation. Every word must receive a provider-backed role (`subj`, `pred`, `obj`, `clause`, `prep`, `nonpred`, `appos`, `other`); gaps or placeholder labels ("未分析", "其他") fail validation and trigger fallback (never cached as success). Analysis gates on 10–120 `[A-Za-z]` whitespace tokens; selections up to 300 words / 8,000 chars allow translation; larger inputs reject without truncation.
- **Caching & pretranslation scopes**:
  - Primary cache entries scope to the stored Shanbay login (`sessionScope`); fallback entries scope to endpoint, model, task, and prompt version (`v3` for analysis, `v1` for translation).
  - Translation cache keys normalize whitespace without changing case; analysis keys preserve exact internal whitespace so reader selection and pretranslation share cache hits.
  - `Llm.pretranslate({sentences, includeAnalysis: true})` prioritizes open articles from the saved reading paragraph and wraps to the start; with fallback-only config, analysis runs first and seeds the translation cache to avoid paying twice.
- **Cancellation & executors**: An `AbortSignal` calls `Llm.cancelSentence({requestId})`; cancelling the last subscriber aborts the Shanbay SSE stream while shared work keeps running for other subscribers. Network/file operations, pretranslation, cancellation, usage reads (`getUsage`), and balance reads (`getDeepSeekBalance`) run on dedicated executors outside Capacitor's shared plugin thread.
- **Usage & balance semantics**: `getUsage({days})` reads local `UsageStore` records in `Asia/Shanghai` without network calls (`null` `remainingPercent` renders as “未获取”, never `0%`). `getDeepSeekBalance()` caches official `api.deepseek.com` responses in memory for 60s and rejects custom endpoints (`UNSUPPORTED_PROVIDER`).

See [shanbay-api.md](shanbay-api.md) for the upstream Shanbay endpoint map.
