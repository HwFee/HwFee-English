# HwFee English

Personal Android app (Capacitor 7, single origin `https://localhost`) combining cherina-pod listening lessons (`web/listen/`, immutable on-disk ZIP imports enhanced at serve time by `LessonServer.java`) and Shanbay reading (`web/read/`, `web/shell.*`, native Compose liquid-glass bar in `android/.../glass/`).

## Where to look

- `README.md` — architecture overview, directory layout, and doc index.
- `docs/DEV.md` — build/emulator/CDP/`run-as` runbooks, instrumentation tests, previews, and release signing continuity.
- `docs/LISTENING.md` & `listening/cherina-pod/SKILL.md` — unified 39-lesson schema, progress migration, and course production.
- `docs/shanbay-api.md` & `docs/llm-api.md` — reverse-engineered Shanbay endpoints and sentence analysis/translation routing & cache semantics.

## Checks & enforced invariants

- `npm test` (Web `node --test` + Android unit tests), `npm run apk`, `npm run lint:android`, `npm run assets:check`, `npm run check:docs`.
- Automated guards in `tests/repo-invariants.test.mjs` and `tools/android-build.mjs` already enforce: `window.top?.Capacitor` inside iframe tabs, `View.LAYER_TYPE_HARDWARE` in `GlassHost.kt`, Keystore secret isolation (`Vault`), palette/CSS var sync (`--island-reserve`, `--hwfee-nav-inset`), `business_id` on wordbook `POST`, read-only `LessonServer`, version sync, markdown links, and JDK 21.

## Operational boundaries

- Imported lesson files on disk are immutable; apply player/library/handout fixes via `LessonServer` serve-time injectors and `web/listen/`.
- Secrets (Shanbay cookie, LLM key) stay in Android Keystore (`Vault`) and never return to the WebView.
- `base.apk` (Coolapk glass reference) is arm64-only and crashes on x86_64 emulators; compare visually on a physical phone. Ask before running `adb` against a physical device.
