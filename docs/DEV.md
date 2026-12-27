# Dev workflow

Everything below runs from the project root unless stated.

## Prerequisites

Listening generation, the unified 39-lesson package and progress migration are in [LISTENING.md](LISTENING.md).

- **Node.js 20+**, **JDK 21** (`JAVA_HOME` or `org.gradle.java.home` in `~/.gradle/gradle.properties`; enforced by `tools/android-build.mjs`), and Android SDK **`platforms;android-37.1`** (`minSdk 31`) with build tools **36.0.0+** (AGP 9.1).

## Build & test

```powershell
npm ci
pwsh -File tools\sync-web.ps1     # only when upstream web templates/data layer changed
npx cap sync android
npm run apk                       # -> android\app\build\outputs\apk\debug\app-debug.apk
npm run apk:release               # -> android\app\build\outputs\apk\release\app-release.apk
npm test                          # Node tests (incl. tests/repo-invariants.test.mjs) + Robolectric/JVM unit tests
npm run lint:android
npm run assets:check
npm run check:docs
```

- `npm run test:web` runs Node's automatic discovery (`node --test`); avoid shell globs on Windows.
- Behind an HTTP proxy, configure Gradle and its test JVM with proxy + CA trust while keeping `localhost` excluded for Robolectric/MockWebServer tests.
- Release builds enable R8 full mode (`android/app/proguard-rules.pro`, `res/raw/keep.xml`). Keep `android/hwfee-release.jks` and `android/keystore.properties` (both gitignored) safe; losing them breaks in-place APK upgrades (`CN=HwFee English, OU=Personal, O=HwFee, C=CN`, SHA-256 `ab63a748ce01b01e3e20e6f4a56abf1ab1bd4944855900aa0c53d853a17eb58c`).

## In-app update releases

Settings → 关于 → 应用更新 checks the US VPS mirror `https://dav.hwfee.me:8443/hwfee-english/latest.json` first and falls back to `https://api.github.com/repos/HwFee/HwFee-English/releases/latest` (drafts and prereleases are ignored; no GitHub token required in the app). To publish an update that the app offers:

- Bump `version` in `package.json` and `versionName` / `versionCode` in `android/app/build.gradle` together (`tests/repo-invariants.test.mjs` enforces the name sync).
- Build the signed release APK and create a GitHub Release tagged `v<versionName>` (e.g. `v1.0.16`) with an `.apk` asset attached (an asset whose name contains `release` is preferred if there are several).
- Sync the release onto the US VPS (`dav.hwfee.me:8443`): `hwfee-english-sync.timer` polls GitHub Releases every 10 minutes using `If-None-Match` ETags, or publish immediately without waiting for GitHub rate limits via `/opt/hwfee-english/sync-release.py --local-apk <apk> --tag v<versionName>`.
- Only `https://dav.hwfee.me:8443/hwfee-english/releases/<tag>/<file>.apk` and `https://github.com/HwFee/HwFee-English/releases/download/<tag>/<file>.apk` (plus GitHub HTTPS asset redirects) are accepted. When `digest` (`sha256:…`) is present, the APK is verified after download and again before install.
- Installing over the current app relies on Android signature continuity: a debug build cannot overwrite a release build (and vice versa), so test the flow with a signed release APK. On Android 8+ the first install opens the system “安装未知应用” permission page for this app; tapping 安装更新 again after returning continues the install.

## Device & instrumentation checks

Set `ANDROID_SERIAL` explicitly before running `connected*AndroidTest`:

```powershell
# Full 6-plugin R8 release bridge check (requires local keystore; no paid API calls)
node tools/android-build.mjs :app:connectedReleaseAndroidTest '-PhwfeeTestBuildType=release' '-PhwfeeTestRunner=com.hwfee.english.NativeBridgeInstrumentation'

# Synthetic AAC two-tone sentence clip check
node tools/android-build.mjs :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.hwfee.english.SentenceClipDeviceTest
```

- **Compose previews** (`android/app/src/debug/java/com/hwfee/english/glass/GlassPreviews.kt`): `android preview list 'android?app'` / `android preview render 'android?app'`.
- **Additional local tools**:
  - `node tools/verify-saved-review.mjs` — exercises Java-served library fixture, bookmark review, and live counts (run after `npm test`).
  - `node tools/benchmark-library.mjs` — library storage parsing micro-benchmark.
  - `python tools/generate-password-font.py` — regenerates `web/fonts/PasswordDots.woff2` from bundled OFL Noto Sans SC.
  - `python tools/generate-tab-font.py` — subsets `android/app/src/main/res/font/noto_sans_sc_tabs.ttf` when native tab labels in `GlassTabBar.kt` change.
  - `npm run assets:generate` && `npm run assets:check` — rebuilds/validates brand icons and splash ([assets/brand/README.md](../assets/brand/README.md)); run `npx cap sync android` after changing web favicon.

## Emulator & CDP debugging

```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
& "$env:ANDROID_HOME\emulator\emulator.exe" -avd hwfee -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -accel on
```

Wait until `adb shell getprop sys.boot_completed` prints `1` (~50s). Install, launch, and attach `tools/invoke.mjs`:

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb install -r android\app\build\outputs\apk\debug\app-debug.apk
& $adb shell am start -n com.hwfee.english/.MainActivity
$appPid = ((& $adb shell pidof com.hwfee.english) | Out-String).Trim()
& $adb forward tcp:9222 "localabstract:webview_devtools_remote_$appPid"
node tools\invoke.mjs "Capacitor.Plugins.Lessons.list()"
```

Screenshot: `adb shell screencap -p /sdcard/s.png` then `adb pull /sdcard/s.png .tmp\shots\name.png`.

## Importing a lesson zip on the emulator

Scoped storage blocks `/sdcard/Download` and unowned `/sdcard/Android/data` paths. Copy into app-internal storage via `run-as` and invoke debug-only `importPath`:

```powershell
$adb shell "cat /sdcard/Download/lesson.zip | run-as com.hwfee.english sh -c 'cat > /data/data/com.hwfee.english/files/lesson.zip'"
node tools\invoke.mjs "Capacitor.Plugins.Lessons.importPath({path:'/data/data/com.hwfee.english/files/lesson.zip'})"
```

## Platform & runtime caveats

- **Windows symlink tests skip**: `java.io` canonicalisation on Windows keeps reporting the link path, so `LessonPathTest` and `LessonRequestSupportTest` skip symlink cases via `SymlinkSupport` (they run for real on Linux/macOS/Android).
- **`BuildConfig` is off** under AGP defaults; use `ApplicationInfo.FLAG_DEBUGGABLE` rather than enabling `BuildConfig`.
- **Two levels, one payload id**: cherina-pod's historical `cet4/` and `cet6/` folders share payload IDs, so imported IDs derive from path/metadata (`LessonStore`).
- **Pending real-device checks**: arm64-only `base.apk` visual glass parity; real-phone background `PlaybackService` / lock-screen `MediaSession` / Bluetooth `PcmSentence` stopping latency / doze sleep expiry; WeChat OAuth wakeup in `LoginActivity`; paid LLM key round-trip; `HandoutPdfExporter` print UI; in-app update download and system installer / unknown-sources authorization flow; spot-checking `< 0.2` Wav2Vec2 confidence boundaries ([LISTENING.md](LISTENING.md)).
