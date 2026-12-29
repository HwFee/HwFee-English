# Changelog

版本演进、关键架构调整、安全加固与已记录的自动化/联调验证摘要。所有条目由早期评审与验收记录汇总而来。

## v1.0.18（2026-12-29，`versionCode 19`）

- **手机系统字体选择与移除内置字体包体**：移除所有内置字体文件（`web/fonts/*.woff2`、`android/app/src/main/res/font/noto_sans_sc*.ttf` 等及生成脚本），新增 `SystemFontsCatalog.java` 枚举设备系统字体并通过不透明白名单 ID `/system-font/<id>` 供给 WebView；设置页新增「应用字体」选择器，启动首帧同步应用所选字体避免跳变；通用预设字体走 O(1) 快速路径并缓存 `Typeface` / `FontFamily`。
- **包体深度瘦身（较 v1.0.17 缩减约 85.1%）**：排除 Glasmio 未使用的传递依赖 `material-icons-extended`（34 MB AAR）与 `reorderable`（`hwfeeIconResolver` 回退改为 Phosphor 图标），启用 `packaging.dex.useLegacyPackaging = true`、`android.enableR8.fullMode = true`、`resourceConfigurations += ['zh', 'zh-rCN', 'en']`，排除未使用的 `libglasmio_liquid_menu_sdf.so` 与 `player.template.html`，覆盖未使用的 `glasmio_tapback_*.webp`，并去除重复许可证文本副本与 Release `Log.v/d/i`。签名 Release APK 降至 `2,003,941` 字节（1.911 MiB，对比 v1.0.17 的 `13,446,711` 字节缩小 **6.71x**）。
- **原生与 Web 性能深度优化（实测热路径与启动加速）**：
  - `UsageStore` 改为内存聚合 + 批处理单事务刷盘（1,000 次 `reuse` `76.219 ms → 0.606 ms`，**125.8x**）；`LlmCache` / `LlmRepository` 批量化 `IN (...)` 查询（200 句缓存预译 `41.267 ms → 3.161 ms`，**13.1x**）；`Vault` 增加进程内 Keystore 解密缓存（不缓存瞬时异常）；`ShanbayClient` / `LlmClient` 启用 gzip 并统一通过 `IoSupport` / `NetSupport` 安全关闭流。
  - `LessonServer` 增加有界 LRU HTML 注入缓存与代际失效校验、`LessonStore` 缓存库索引 JSON 与线性扫描 `stripDataUrls`（`51.182 ms → 0.190 ms`，**269.5x**）、`LessonArchive` 增大流缓冲并跳过无点号路径的冗余 `getCanonicalFile()`、`LessonWebViewClient` 增加 4 MiB 同源静态资源内存缓存。
  - 精听/精读/壳层前端全面记忆化与去冗余写入（未变曲库更新 `14.5 ms / 500 parses → 0.6 ms / 0 parses`；精读未变高亮 0 次 DOM toggle/normalize；`pushTabBarState` / `applyNativeMetrics` / `showTab` 去重；`readFrame` 懒加载预热；60 次 tab 切换 `LayoutCount 120 → 4`）。
  - 模拟器 `-gpu guest` 冷启动 `am start -W TotalTime`（5 轮均值）：`3,824.6 ms → 2,071.0 ms`（**-45.9%**）。
- **液态玻璃稳定度修复与代码去重**：修复 `GlassToast` / `GlassReaderChrome` 的 `derivedStateOf` 陈旧闭包、`GlassHost` 同帧 `hidden` 往返翻转 `hiddenSeq` 防挂起、`GlassAction` / `GlassMiniPlayer` 全收起态卸载语义节点、`GlassMiniPlayer` 进度 tick 零重组、`LessonStore` 缓存数组排序错位、`LessonRequestSupport` 原子 `RootPair`、`NativeAudioEngine` seek 后 ticker 刷新、`bridge.mjs` / `library-shim.js` / `reading-state.mjs` 缓存边界；合并 `library-v3.css` 单一源、`web/read/lib.mjs` 公共工具、`MediaArtwork.loadLocal`、`phosphor()` 图标构建器、`shell.js` 通用 `createListbox()` 及清理 `shell.css` 死选择器（生产代码较上轮快照净减 474 LOC）。
- **验证**：`npm run test:web` **325/325** 通过；Android 本地单测 **306** 项（302 通过、4 项 Windows 符号链接跳过、0 失败）；`npm run lint:android`（0 错误）、`npm run assets:check`、`npm run check:docs` 均通过；签名 Release APK 体积 `2,003,941` 字节（SHA-256 `90dc57ac81381987526f55288fc1a237919097a7111664c49f2bb9f5dd615f9b`，V2 签名证书 SHA-256 与基线一致 `ab63a748ce01b01e3e20e6f4a56abf1ab1bd4944855900aa0c53d853a17eb58c`）；模拟器 `HwFeeEmuBench` 已实证迷你播放器语义节点/渲染与冷启动首帧「阅读」页直出。真机 GPU `gfxinfo` 帧率及 39 课导入/MediaCodec 设备端测试留待真机通过应用内更新（`1.0.17 → 1.0.18`）验收。

## v1.0.17（2026-12-28，`versionCode 18`）

- **冷启动启动屏与 Tab 连续性**：`MainActivity` 接入 `SplashScreen.setKeepOnScreenCondition`（1,200 ms 超时兜底），等待首帧稳定后再撤掉启动屏；`GlassState` 持久化并恢复上次停留的 `listen` / `read` 标签（忽略 `settings`），并新增 `TabBar.markReady()` 与外壳 `hwfeeListenReady` / `hwfeeReadReady`、metrics、外观协同握手（700 ms 兜底，双 rAF 释放）。外壳 `<head>` 同步标记 `hwfee-native-chrome` 与 `data-boot-tab`，并在扇贝登录/保存 Cookie/断开连接时一并清理阅读会话缓存。
- **「我的精读」首帧直出、等高骨架屏与 DOM 复用**：`web/read/index.html` 与 `style.css` 增加 `<head>` 同步镜像原生状态与色板、日期行右侧安静的 `· 同步中` 指示、1:1 等高骨架屏（`.hero.is-skeleton` / `.skel-val`）、中性封面加载底色及 `prefers-reduced-motion` 降级；`app.js` 在 `init()` 中先同步渲染 `cachedState()` 首帧（久未打开时过期日新词/复习显示骨架占位，空缓存/切号直接显示等高骨架），并将 `renderHero()` / `renderRecent()` 改为签名校验与按 `date` 的 DOM diff 复用，避免重复销毁重建卡片和封面图片。
- **「我的精听」原子首屏与读盘缓存**：`LessonStore.libraryData()` 改为单次读取 `meta.json` 并按目录名/mtime/size 做指纹缓存；`LessonServer` 在下发 `library.html` 时直接内联 V3 样式、字体预加载、中性封面占位及防闪烁 `hwfee-boot`（盘上课程与模板文件保持只读不变）；`library-shim.js` 守卫样式注入并为封面图片开启 `decoding="async"` 与加载渐显，在 `installPreview(); render();` 完成后再揭开页面并通知外壳。
- **验证**：`npm run test:web` 300 项全部通过；Android 本地单测 215 项（212 通过、3 项 Windows 符号链接跳过、0 失败）；`npm run lint:android`（0 错误）、`npm run assets:check`、`npm run check:docs` 均通过；无头 Chromium `390×844` 冷启动实测空缓存 CLS `0.005`（骨架/主卡片高度差 `4.5px`）、跨天旧缓存 CLS `0.0343`；签名 Release APK 体积 `13,446,711` 字节（`0` 个 `.sfc` 条目，SHA-256 `a5d3b9978235d1274093641491f7e378988a8127f2537adf86139a64df3a15b1`）。真机留待通过应用内更新（`1.0.16 → 1.0.17`）验收。

## v1.0.16（2026-12-27，`versionCode 17`）

- **Glasmio 液态玻璃浮层全面升级**：原生玻璃引擎从 `io.github.kyant0:backdrop` 迁移至 `io.github.neoruaa.glasmio:glasmio-ui:0.1.7`（`minSdk 31` / `compileSdk 37.1`），移除 6 个旧底栏手势文件，同时完整保留原有 HTML 降级路径（`.tabs` / `.import` / `.chrome` / `.mini-player` / `.toast`）：
  - **底栏与右上角动作**：迁移 `GlassTabBar`（选中态实心/常规线框 Phosphor 图标切换）与 `GlassAction`，并将精读页右上角刷新按钮替换为 Lucide `refresh-cw`（24×24、2dp 圆角描边）。
  - **阅读器顶栏、悬浮迷你播放器与提示岛**：新增原生 `GlassReaderChrome`（返回 + `− / Aa / +` 字号胶囊）、跨标签 `GlassMiniPlayer`（本地 `/lessons/` 封面安全解码、播放/暂停/关闭与进度条）以及顶部 `GlassToast`（状态徽章、进度环与可点击撤销）。
- **主题同步、布局修复与包体精简**：新增 `GlassState.isDark` 同步原生深浅色模式并补齐隐藏状态收敛计时；底部浮层容器显式锚定 `Alignment.BottomCenter` 防止底栏随迷你播放器显隐上跳遮挡，并将迷你播放器正文字体改回系统完整字体；排除 75 个未使用的 `assets/glasmio/sfcompose/*.sfc` 图标资源包（节省约 71 MB）。
- **验证**：`npm run test:web` 293 项全部通过；Android 本地单测 214 项（211 通过、3 项 Windows 符号链接跳过、0 失败）；`npm run lint:android`（0 错误）、`npm run assets:check`、`npm run check:docs` 均通过；签名 Release APK 体积 `13,443,415` 字节（`0` 个 `.sfc` 条目，较精简前 `88,094,542` 字节缩减约 84.7%）。真机留待通过应用内更新（`1.0.15 → 1.0.16`）验收。

## v1.0.15（2026-12-16，`versionCode 16`）

- **自托管美国 VPS 更新镜像与主备路由**：针对 GitHub API 限流，在自托管美国 VPS（`dav.hwfee.me:8443/hwfee-english/`，复用 Caddy Let's Encrypt HTTPS 静态服务与 ETag 条件同步定时器 `hwfee-english-sync.timer`）部署发布镜像。`AppUpdateClient.java` 默认优先查询自托管 `latest.json` 并按需回退 GitHub Releases，`AppUpdateSupport.java` 严格放行 `https://dav.hwfee.me:8443/hwfee-english/releases/…apk` 与本仓库 GitHub Releases 下载域名/路径；同步精简设置页更新卡片文案（`web/index.html`、`web/app-update.mjs`）。
- **验证**：`AppUpdateSupportTest` 新增自托管白名单与 `MockWebServer` 主备回退测试；Web 测试（293 项）、Android 本地单测（211 项，其中 208 项通过、3 项 Windows 符号链接跳过）、`npm run lint:android`（0 错误）、`npm run check:docs`、`npm run assets:check`、无头 Chrome UI 验证及签名 Release APK 构建全部通过。

## v1.0.14（2026-12-16，`versionCode 15`）

- **设置页应用内更新**：新增「关于」分组与状态胶囊样式的「应用更新」卡片（`web/app-update.mjs`、`web/index.html`、`web/shell.js`、`web/shell.css`）。显示当前版本 `versionName (versionCode)`；进入设置页自动检查（10 分钟节流，并发打开去重）并可手动检查，覆盖未发布、已是最新、发现新版本（含版本号、体积与发布说明预览）、缺少 APK、下载中（进度条与立即取消状态）、已下载、等待系统授权、已打开安装器与可恢复重试状态（如系统缓存被清理触发 `NOT_DOWNLOADED` / `DIGEST_MISMATCH` 时直接回退为「重新下载」）。
- **原生 `AppUpdate` 插件**：`AppUpdatePlugin.java` / `AppUpdateClient.java` / `AppUpdateSupport.java` 请求公开 GitHub Releases 最新版（过滤 `draft`、`prerelease` 与 `androidTest`/`unsigned` 包，处理 JSON `null` 字段），只接受本仓库 `releases/download/…apk` 的 HTTPS 地址与 GitHub 子域跳转白名单；APK 流式下载至应用缓存 `updates/`（带 `256 MiB` 与预期体积上限、活动连接断开取消及旧缓存清理、已校验缓存复用），下载后与安装前校验大小及可选 `sha256` 摘要，再经 FileProvider 交给系统安装器；Android 8+ 首次缺少「安装未知应用」授权时跳转系统授权页。`AndroidManifest.xml` 加入 `REQUEST_INSTALL_PACKAGES`，`file_paths.xml` 加入 `updates/` 路径，`MainActivity` 注册插件，`NativeBridgeDeviceTest` / `NativeBridgeInstrumentation` 纳入 `AppUpdate.getInfo()` 校验。
- **继承自 `1.0.13` 开发基线的积累改进**：汇总自 `v1.0.12` 以来的工程与阅读端演进，包括句子预加载/SSE 解析与 `SourceAlign` 对齐改进、`LessonStore` / `LessonsPlugin` 稳健性加固、仓库不变量守卫（`tests/repo-invariants.test.mjs`）、文档链接检查与 JDK 21 校验（`tools/android-build.mjs`），以及规范化 `tests/popover-scroll.test.mjs` 在 Windows CRLF 下的 CSS 换行匹配。
- **验证**：Web 测试共 293 项全部通过（含 `tests/app-update.test.mjs` 9 项）；Android 本地单测共 210 项（207 项通过，3 项 Windows 符号链接跳过，含 `AppUpdateSupportTest` 15 项与 `MockWebServer` 传输测试）；无头 Chrome 在 `390×844` 与 `326×700` 浅/深色下验证应用更新交互与排版零溢出；`npm run lint:android` 通过（0 错误）；`npm run check:docs`、`npm run assets:check` 通过。真机上的下载与系统安装器授权流程留待真机验证。

## v1.0.12 — v7（2026-11-13，`versionCode 13`）

- **外部意图与分享安全**：外部 `VIEW` / `SEND` 导入课程只接受 `content://` URI（含显式 Intent），待处理 URI 原子性消费。
- **底部栏生命周期与适配**：`TabBarPlugin` 在 Activity 销毁时解绑并结清未决回调；向壳与同源 iframe 推送真实的系统导航栏 inset（`--hwfee-nav-inset`）。
- **包体裁剪与调试预览**：启用 R8 Full Mode 与资源收缩（保留 `res/raw/keep.xml` 以兼容 Cordova 运行时加载 `config.xml`），移除冗余布局/模板字符串与意外遗留文件；签名 APK 体积降至 10,045,186 字节（较 v6 减少 63.5%）。在 `debug` 源集新增 4 组浅/深色 `GlassPreviews.kt` Compose 预览；包元数据版本同步至 `1.0.12`。
- **验证**：267 项 Web 测试、185 项原生单测通过（3 项 Windows 符号链接用例跳过）；release/debug 仪器化桥接测试在 Activity 重建前后通过；4 组预览渲染通过；Android Lint 0 错误 / 15 警告。

## v1.0.12 — v6（2026-11-11）

- **连续睡眠模式**：开启 15/30/45 分钟睡眠定时后跳过逐句/逐段自动暂停、单句循环与自动评分弹窗，同时保留手动暂停、进度拖拽、倍速调节与修改定时器；到期仅暂停一次并退出模式。
- **进度与音源隔离**：`NativeAudioEngine` 通过 `continuousLesson` 标记将整课切回完整音源播放，保留并恢复开启前的正常练习检查点；库内收藏/复习短句继续使用有界 PCM 片段，不受睡眠定时影响；服务侧使用原子请求状态避免迟到回调覆盖新定时器或反复暂停。
- **验证**：266 项 Web 测试、183 项原生单测通过（3 项 Windows 跳过）；注入式真播放器 Chromium 覆盖 8 组阶段/循环组合、竞态定时器与隐藏框架恢复；Saved review 与 release Lint（0 错误 / 19 警告）通过。

## v1.0.12 — v5（2026-11-11）

- **阅读器交互恢复与高亮刷新**：完善卡片外部点击关闭、手势打断恢复、长按误触防护以及原生请求中断重试（含慢请求与无空间放置提示）；阅读页新增手动**刷新高亮**按钮。
- **与官方扩展高亮对齐**：对照 **扇贝翻译 0.17.1**（只读源码）统一同步机制——启动/进入阅读页按 1 分钟节流重新校对，用当日已知 NEW/REVIEW 头词及变形词表补充高亮，规范排版引号与连字符，拒绝残缺覆盖率污染完整缓存，跨天清除昨日学习标记但保留生词本标记。
- **设置页 V3 对齐与等宽密码字体**：按 390/326 CSS px 对齐间距、展开式 Cookie 面板与模型列表行为；由本地脚本生成 `web/fonts/PasswordDots.woff2`（800 字节），统一密码草稿与已保存占位符的实心圆点尺寸，且输入始终留在原生 `type="password"`。
- **验证**：252 项 Web 测试、173 项原生单测通过（3 项 Windows 跳过）；Chromium 事件压测 250 次点击与 160 次标签切换、CDP 触摸重放与 DOM/字形测量通过；Lint 0 错误 / 19 警告。

## v1.0.12 — v3 / v4（2026-11-11）

- **V3 界面升级（不改写导入课件）**：
  - 设置页升级为分组卡片、4 格用量条、额度进度条、余额与 Token 双栏及折叠式 Cookie/cURL 输入。
  - 精听库支持分组收藏卡片（默认展示 3 条可原地展开）、clip 与跳转原课双操作、课程筛选、原生删除课程（`删除该课程`）及沉浸式复习面板（与正在播放的音频状态同步）。
  - 新增跨标签悬浮迷你播放器；播放器顶部返回图标与睡眠定时菜单由 `LessonServer` + `web/listen/player-v3.js` 注入。
- **首次真机试装回修**：修复 `#usageFoot` 残留规则导致的四格对齐拉伸、额度刷新清空计数、折叠箭头方向以及打开复习前重读最新收藏。
- **验证**：214 项 Web 测试、173 项原生单测通过（3 项 Windows 跳过）；`node tools/verify-saved-review.mjs` 通过；Chromium 390/326 px 浅深色检查通过；Lint 0 错误 / 20 警告。

## v1.0.11（2026-11-05，`versionCode 12`）

- **原地收藏复习**：保留「忘了」「模糊」「记住了」按钮名称与等宽布局，将所有收藏纳入待复习（不再受历史 `due` 日期隐藏），「记住了」立即移出收藏并更新待复习数量。
- **精准原地播放与旧键清理**：点击播放前按原句在当前课程内精确校验后直接调用原生有界音频播放（支持普通文件及内嵌音频），不跳转课程页面亦不改动正常学习检查点；仅在课程导入完成后批量对齐/清理失效旧收藏，避免常规浏览修改缓存。
- **验证**：200 项 Web 测试、169 项原生单测通过（3 项 Windows 跳过）；`tools/verify-saved-review.mjs` 实测 `3 → 2 → 1 → 0`；API 35 模拟器检查及 Chromium 320/360/390 px 布局通过；Lint 0 错误 / 18 警告。

## v1.0.10（2026-11-05，`versionCode 11`）

- **根本解决逐句精听串音**：引入 `PcmSentence` / `SentenceClip`，在后台线程通过 `MediaExtractor` + `MediaCodec` 将精听第二步及单句循环区间精准解码为有界 PCM WAV 缓存（48 MiB 预算淘汰），由原生播放器自然播至文件末尾停止，彻底消除整段音频定时器停句延迟导致的下一句开头串音；盲听、对照、回听维持整段音源且原课程数据零修改。
- **定位同步竞态修复**：桥接层保留定位目标直至原生确认，原生定位推进序号防止迟到心跳包回跳上一句。
- **验证**：191 项 Web 测试、169 项原生单测通过（3 项 Windows 跳过）；API 35 设备测试 `SentenceClipDeviceTest`（合成 440/1760 Hz AAC 双音调截断精度）及整课多倍速验证通过；Lint 0 错误 / 18 警告。

## v1.0.9（2026-11-04，`versionCode 10`）与 2026-11-04 播放调查

- **统一 39 节修订课程**：完成 Wav2Vec2 词级对齐与长句语义切分，7,643 条字幕中 287 条长句拆分为 574 片段；通过 `hwfeeCourse` v2 元数据（`legacyIds`、`legacyTimeline`、`legacy_n`）无损迁移旧四六级进度；详情见 [LISTENING.md](LISTENING.md)。
- **界面回退与稳定增强**：界面回到 1.0.8 布局并加入浅/深色跟随系统切换；精听/对照共用 `player-layout.js` 实现视口自适应防溢出（624 组最长句布局检查零溢出）；隔离收藏回放 `review=1` 文档防止污染正常学习进度；显式外观跨框架下发；替换导入课程使已打开播放器缓存失效。
- **验证**：180+ 项 Web 测试、152+ 项原生单测（3 项 Windows 跳过）、课程全量审计零失败；Lint 0 错误 / 18 警告。

## v1.0.8（2026-11-04，`versionCode 9`）

- **独立额度刷新**：设置页对接官方 `GET /bay-translate/quota`，即便余额为 0 或处于冷却期也可独立获取账户额度与重置时间（60 秒缓存，支持手动跳过）。
- **长难句完整覆盖与展示优化**：双方提供者（扇贝 SSE 与个人 API）均强制完整覆盖源句语法角色，禁止「未分析」占位片段（分析缓存升级至 v3）；标点保持附着不单列标签，相邻同类短语标签合并且严格保留原句空白。
- **验证**：168 项 Web 测试、147 项原生单测（3 项 Windows 跳过）；实网只读调用 `/bay-translate/quota` 通过；Chromium 326/390 px 测量通过；Lint 0 错误 / 18 警告。

## v1.0.7（2026-11-03，`versionCode 8`）

- **修正生词本与已掌握计数来源**：将原本误读自高亮子集的计数拆回官方接口——`生词本` 读自 `/wordscollection/words?page=1&ipp=1`、`已掌握` 读自当前词书 `simple_learned_items?page=1&ipp=1`（使用 `countsVersion: 2` 丢弃旧脏缓存）。
- **无闪烁平滑刷新**：首页同步恢复缓存数字，前后台切换按 60 秒窗口复核，确认增删后立即后台更新并拦截过期旧请求；复用 DOM 节点仅对变动数字做 220 ms 淡入（遵循 `prefers-reduced-motion`）。
- **验证**：实网只读校验（364 生词 / 79 已掌握）；162 项 Web 测试、141 项原生单测；Lint 0 错误 / 18 警告。

## v1.0.5 与 2026-11-03 卡片对齐修复（`versionCode 6`）

- **长难句分析预加载与锚定稳态**：每日文章预加载扩展至长难句分析（限 10–120 英文词，共享 30 天本地缓存，兜底分析同时回填译文缓存）；句子卡片根据长度预估并锁定上下弹出方向，移除结果页冗余诊断脚注；`SourceAlign.java` 容忍扇贝合并空白与个人 LLM 的 Markdown/标点偏差按原文精确重组切片，卡片内 tab 头固定、正文区独立滚动并补齐深色配色。
- **验证**：135 → 142 项 Web 测试、136 → 140 项原生单测通过；授权实网 7 次分析请求核验空白归一化行为；Chromium 检查与 Lint（0 错误 / 19 警告）通过。

## v1.0.4（2026-11-03，`versionCode 5`）与性能评审

- **句子工具、统计与余额后端**：落地 `Llm.analyze`（schema 2）、`Llm.translate`、`pretranslate`、30 天持久化缓存、基于订阅者的并发共享与取消；新增本地 30 天统计（`Llm.getUsage`）与 DeepSeek 账户余额查询（`Llm.getDeepSeekBalance`）；`LoginActivity` 适配官方微信 OAuth 回调唤起。
- **音频独立线程与控制竞态保护**：将全部 `MediaPlayer` 操作收拢至单一音频 `HandlerThread`，查询读缓存、同速复用跳过参数重设，引入传输版本号与快照序号。
- **性能专项治理**：
  - 库进度字符串键缓存：39 课 × 200 次不变更新从 8,400 次 JSON 解析降至 0 次（jsdom 基准测试 ~227 ms → ~20 ms）。
  - 播放状态快照以紧凑源码标识替代回传整段 base64 音频（2 MiB → <2 KiB）；复用未变更的通知与 MediaSession 元数据；保留播放按钮 DOM；ZIP 文件操作独立到串行文件执行器，避免阻塞公共桥接队列。
- **实网基线验证**：授权实调扇贝 `/bayuser/user`、SSE 分析/翻译、DeepSeek 余额/模型/补全（合计 1,035 tokens），并实测单篇 657 词 / 37 句全量扇贝翻译消耗额度 `91% → 84%`（约 7 个百分点，用时约 26 秒）。
- **验证**：131 项 Web 测试、131 项原生单测（3 项 Windows 跳过）；Lint 0 错误 / 19 警告。

## v1.0.2 – v1.0.3（2026-11-02，`versionCode 3–4`）

- **原生音频解码引擎与 PDF 讲义**：上线 `NativeAudioEngine` 替代极易在后台掉线的 WebView 解码循环；支持 `存为 PDF`（`HandoutPdfExporter`）；曾通过 `tools/bundle-lesson-covers.py` 将封面内置于课程 ZIP（统一建库内置封面后已移除）；完善按秒精确续播与阶段解锁检查。
- **326 CSS px 真机截图适配**：修复窄屏播控栏偏移 15 px 问题、注入 `--hwfee-nav-inset` 避让手势条、`#bHome` 返回应用库且后台持续播放（`#playerFrame` 与 library 分离）、`fetchLiveVocabCounts` 绕过 6 小时高亮缓存、10 分钟生词本本地乐观覆盖与 `visibility: hidden` 免重绘切屏。

## v1.0 & 基础可靠性 / 安全审核（2026-11-01 – 2026-11-02，`versionCode 1`）

- **视觉与玻璃底栏统一**：迁入 `cherina-pod` 浅/深色令牌与 Noto Sans SC + Literata 字体；采用 `io.github.kyant0:backdrop` 实现 Compose 液态玻璃底栏（`GlassHost` 锁定 WebView 硬件加速）；落地 Phosphor 图标、灵动岛风格顶部提示与自定义品牌图标及 AndroidX 启动页（`assets/brand/`）。
- **安装前安全审核加固**：发布版禁用 CDP `webContentsDebuggingEnabled`；课件服务端强校验 HTTPS、`localhost` 与规范路径边界，阻断无关 `file://` / `content://` 代理；更换个人 API `baseUrl` 时强制重输目标密钥；禁用云备份/设备迁移并将 `FileProvider` 收窄至 `cache/shared/`；登录页限定 HTTPS 扇贝域名，断开时同时清理 Keystore 与 WebView Cookie；锁定 CLI `glob`/`minimatch` 安全版本。
- **底层可靠性打底**：建立流式 ZIP 解压防炸弹限制（总量 2 GiB / 单文件 512 MiB / 预留 32 MiB）与替换回滚/启动自愈；HTTP 禁用重定向并稳定错误码；离线文章兜底与完整分页词表防脏写；WakeLock 睡眠定时器与 Keystore 真实状态校验。
