package com.hwfee.english;

import android.content.Context;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Serves imported lessons on the app's own origin, so every lesson shares one localStorage.
 * The player seeks audio constantly for line-by-line playback, so byte ranges are honoured
 * here rather than left to a plain asset loader.
 */
public final class LessonServer {

    private static volatile String cachedLibraryFixedTemplate;
    private static volatile LibraryPage cachedLibraryPage;
    private static final int MAX_HTML_CACHE_ENTRIES = 8;
    private static final long MAX_HTML_CACHE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_SINGLE_HTML_CACHE_BYTES = 12 * 1024 * 1024;
    private static final AtomicLong HTML_CACHE_GENERATION = new AtomicLong(1);
    private static final LinkedHashMap<String, CachedHtml> HTML_CACHE = new LinkedHashMap<>(16, 0.75f, true);
    private static long htmlCacheBytes;
    private static final Pattern EMPTY_LIBRARY_HINT = Pattern.compile("还没有课。运行 python3[^\"]*");
    private static final String EMPTY_LIBRARY_TEXT = "还没有课。点右上角的导入按钮，选择 cherina-pod 课程 ZIP。";
    private static final Pattern RVX_BUTTON_PATTERN = Pattern.compile(
            "(<button[^>]*\\bid=\"rvX\"[^>]*>)[\\s\\S]*?(</button>)");
    private static final String BACK_CHEVRON_SVG =
            "<svg viewBox=\"0 0 256 256\" fill=\"currentColor\" aria-hidden=\"true\">"
            + "<path d=\"M165.66,202.34a8,8,0,0,1-11.32,11.32l-80-80a8,8,0,0,1,0-11.32"
            + "l80-80a8,8,0,0,1,11.32,11.32L91.31,128Z\"/></svg>";
    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry("html", "text/html"), Map.entry("css", "text/css"),
            Map.entry("js", "text/javascript"), Map.entry("mjs", "text/javascript"),
            Map.entry("json", "application/json"), Map.entry("mp4", "audio/mp4"),
            Map.entry("m4a", "audio/mp4"), Map.entry("mp3", "audio/mpeg"),
            Map.entry("wav", "audio/wav"), Map.entry("ogg", "audio/ogg"),
            Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"), Map.entry("woff2", "font/woff2"),
            Map.entry("md", "text/plain"), Map.entry("txt", "text/plain"));

    private static final class CachedHtml {
        final byte[] bytes;
        CachedHtml(byte[] bytes) { this.bytes = bytes; }
    }

    private static final class LibraryPage {
        final String data;
        final byte[] bytes;
        LibraryPage(String data, byte[] bytes) { this.data = data; this.bytes = bytes; }
    }

    interface HtmlBytesLoader {
        byte[] load() throws IOException;
    }
    private static final String FONT_BOOTSTRAP_SCRIPT =
            "(function(){try{var r=document.documentElement;"
            + "var t=window.top&&window.top.document&&window.top.document.documentElement;"
            + "if(t){['--hwfee-font-ui','--hwfee-font-serif'].forEach(function(k){"
            + "var v=t.style.getPropertyValue(k);if(v)r.style.setProperty(k,v);});"
            + "var ts=window.top.document.getElementById('hwfee-custom-font');"
            + "if(ts&&ts.textContent){var st=document.createElement('style');"
            + "st.id='hwfee-custom-font';st.textContent=ts.textContent;document.head.appendChild(st);return;}}"
            + "var raw=localStorage.getItem('hwfee:font');if(!raw)return;"
            + "var f=JSON.parse(raw);if(!f||!f.id||f.id==='system')return;"
            + "if(f.kind==='file'&&f.url){var e=String(f.localName||'').replace(/['\"\\\\]/g,'');"
            + "var u=String(f.url).replace(/['\"\\\\)]/g,'');"
            + "var s=document.createElement('style');s.id='hwfee-custom-font';"
            + "s.textContent=\"@font-face{font-family:'HwFeeSystemFont';src:\"+(e?\"local('\"+e+\"'),\":\"\")+\"url('\"+u+\"');font-display:block;}\";"
            + "document.head.appendChild(s);"
            + "var st=\"'HwFeeSystemFont',\"+(e?'\"'+e+'\",':'')+\"system-ui,-apple-system,sans-serif\";"
            + "r.style.setProperty('--hwfee-font-ui',st);r.style.setProperty('--hwfee-font-serif',st);}"
            + "else if(f.cssFamily){r.style.setProperty('--hwfee-font-ui',f.cssFamily+',system-ui,-apple-system,sans-serif');"
            + "r.style.setProperty('--hwfee-font-serif',f.id==='serif'?'serif':(f.cssFamily+',Georgia,serif'));}"
            + "}catch(e){}})();";

    private LessonServer() {
    }

    /** Serves an allowlisted system-installed font file discovered by SystemFontsCatalog. */
    public static WebResourceResponse serveSystemFont(String id) throws IOException {
        File file = SystemFontsCatalog.resolveFontFile(id);
        if (file == null || !file.isFile()) return notFound();
        String lower = file.getName().toLowerCase(Locale.ROOT);
        String mime = lower.endsWith(".otf") ? "font/otf" : "font/ttf";
        return new WebResourceResponse(mime, null, 200, "OK",
                headersOf("Cache-Control", "public, max-age=31536000, immutable",
                        "Content-Length", String.valueOf(file.length())),
                new BufferedInputStream(new FileInputStream(file), 32 * 1024));
    }

    public static WebResourceResponse serveLesson(LessonStore store, WebResourceRequest request) throws IOException {
        String rawPath = request.getUrl().getPath();
        if (rawPath == null || !rawPath.startsWith("/lessons/")) return notFound();
        // Uri.getPath() is already decoded. Decoding it again corrupts literal '+' and '%' names.
        String relative = rawPath.substring("/lessons/".length());

        File file = LessonRequestSupport.resolveLessonFile(store.root(), relative);
        if (file == null) return notFound();
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
        } catch (IOException missing) {
            return notFound();
        }
        if (!attrs.isRegularFile()) return notFound();

        String mime = mimeFor(file.getName());
        long total = attrs.size();
        long modified = attrs.lastModifiedTime().toMillis();
        String range = header(request.getRequestHeaders(), "Range");

        // The player page is the one file that gets help: the background-playback shim goes in on
        // the way out, so the lesson HTML on disk stays exactly as cherina-pod generated it.
        if (file.getName().equals("player.html")) {
            return servePlayerWithShim(file, total, modified);
        }
        if (file.getName().equals("handout.html")) {
            return serveHandout(file, total, modified);
        }

        if (range != null && range.startsWith("bytes=") && total > 0
                && !LessonRequestSupport.isMultiRange(range)) {
            long[] bounds = LessonRequestSupport.parseRange(range, total);
            if (bounds == null) {
                return new WebResourceResponse(mime, null, 416, "Range Not Satisfiable",
                        headersOf("Content-Range", "bytes */" + total),
                        new ByteArrayInputStream(new byte[0]));
            }
            long start = bounds[0];
            long end = bounds[1];
            long length = end - start + 1;
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            raf.seek(start);
            return new WebResourceResponse(mime, null, 206, "Partial Content",
                    headersOf("Content-Range", "bytes " + start + "-" + end + "/" + total,
                            "Accept-Ranges", "bytes",
                            "Content-Length", String.valueOf(length),
                            "Cache-Control", "no-store"),
                    new LessonRequestSupport.RangeStream(raf, length));
        }

        return new WebResourceResponse(mime, null, 200, "OK",
                headersOf("Accept-Ranges", "bytes",
                        "Content-Length", String.valueOf(total),
                        "Cache-Control", isImageMime(mime) ? "private, max-age=300" : "no-store"),
                new BufferedInputStream(new FileInputStream(file), 32 * 1024));
    }

    /**
     * The library page is a build-time template: __DATA__ is replaced by the live lesson index
     * on every load, so the page's own code never has to change.
     */
    public static WebResourceResponse serveLibrary(Context context, LessonStore store) throws IOException {
        String data = store.libraryDataJson();
        LibraryPage page = cachedLibraryPage;
        if (page != null && (page.data == data || page.data.equals(data))) {
            return htmlBytesResponse(page.bytes);
        }
        String fixed = cachedLibraryFixedTemplate;
        if (fixed == null) {
            synchronized (LessonServer.class) {
                fixed = cachedLibraryFixedTemplate;
                if (fixed == null) {
                    String template;
                    try (InputStream in = context.getAssets().open("public/listen/library.html")) {
                        template = new String(IoSupport.readAllBytes(in), StandardCharsets.UTF_8);
                    }
                    fixed = injectLibraryFixes(template);
                    cachedLibraryFixedTemplate = fixed;
                }
            }
        }
        String html = fixed.replace("__DATA__", LessonRequestSupport.escapeJsonForHtmlScript(data));

        // The vendored page tells the reader to run a Python command; here there is a button.
        if (data.contains("\"lessons\":[]")) {
            html = EMPTY_LIBRARY_HINT.matcher(html).replaceAll(EMPTY_LIBRARY_TEXT);
        }
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        cachedLibraryPage = new LibraryPage(data, bytes);
        return htmlBytesResponse(bytes);
    }

    /**
     * Library fixes that must apply even when the page reloads on its own:
     * the floating tab bar's clearance, V3 layout styles, and the grid-cell cover stacking.
     */
    static String injectLibraryFixes(String html) {
        html = injectSavedHooks(html);
        String fixes = "<style id=\"hwfee-library-fixes\">"
                + ".wrap{padding-bottom:calc(var(--island-reserve,92px) + env(safe-area-inset-bottom))}"
                + ".stats+.empty{margin-top:16px}"
                + ".cover>*{grid-area:1/1}"
                + ".cover:has(img),.card .cover:has(img){font-size:0!important;background:var(--track)!important}"
                + ".cover img{opacity:0;transition:opacity .18s ease-out}"
                + ".cover img.is-loaded{opacity:1}"
                + "@media (prefers-reduced-motion:reduce){.cover img{opacity:1;transition:none}}"
                + "</style>"
                + "<link rel=\"stylesheet\" id=\"hwfee-library-v3\" href=\"/listen/library-v3.css\">"
                + "<style id=\"hwfee-library-boot\">html.hwfee-boot body{visibility:hidden}</style>"
                + "<script>" + FONT_BOOTSTRAP_SCRIPT + "(function(){var r=document.documentElement;r.classList.add('hwfee-boot');"
                + "setTimeout(function(){r.classList.remove('hwfee-boot');},800);"
                + "try{var t=window.top&&window.top.document&&window.top.document.documentElement;if(!t)return;"
                + "if(t.classList.contains('hwfee-native-chrome'))r.classList.add('hwfee-native-chrome');"
                + "var cs=t.style.colorScheme;if(cs)r.style.colorScheme=cs;"
                + "['--island-reserve','--hwfee-nav-inset'].forEach(function(k){var v=t.style.getPropertyValue(k);if(v)r.style.setProperty(k,v);});"
                + "}catch(e){}})();</script>";
        int head = html.indexOf("</head>");
        html = head >= 0 ? html.substring(0, head) + fixes + html.substring(head) : html;
        String shim = "<script src=\"/listen/activity.js\"></script>"
                + "<script src=\"/listen/library-shim.js\"></script>";
        int body = html.lastIndexOf("</body>");
        return body >= 0 ? html.substring(0, body) + shim + html.substring(body) : html + shim;
    }

    /** Reconnect saved clips and refresh the original cards without replacing their UI. */
    static String injectSavedHooks(String html) {
        int data = html.indexOf("id=\"data\"");
        int end = data < 0 ? -1 : html.indexOf("</script>", data);
        if (end >= 0) {
            end += "</script>".length();
            html = html.substring(0, end) + "<script src=\"/listen/saved-state.js\"></script>"
                    + "<script src=\"/listen/saved-sentences.js\"></script>" + html.substring(end);
        }
        int play = html.indexOf("function playClip(x){");
        int render = play < 0 ? -1 : html.indexOf("\nfunction renderSaved()", play);
        if (render >= 0) html = html.substring(0, play)
                + "function playClip(x){window.__hwfeeSaved.play(x);}\n" + html.substring(render);
        String marker = "renderSaved();";
        int mount = html.indexOf(marker);
        if (mount >= 0) {
            mount += marker.length();
            String hook = "window.hwfeeSavedResolved=function(k,item){if(queue)queue.forEach(function(x){if(x.k===k)Object.assign(x,item);});};"
                    // Open review from the freshest bookmark list: the template's SAV copy is
                    // only refreshed by hwfeeRefreshSaved, so a stale copy made the entry a no-op.
                    + "window.hwfeeOpenReview=function(){SAV=readJ('cherina-pod:saved',[]);"
                    + "if(!SAV.length)return false;openReview();return $('rv').classList.contains('on');};"
                    + "window.hwfeeRefreshSaved=function(){SAV=readJ('cherina-pod:saved',[]);"
                    + "due=SAV.slice();"
                    + "if(window.hwfeeRenderSavedHeader)window.hwfeeRenderSavedHeader(SAV.length);"
                    + "else $('hSaved').textContent=L.saved+(SAV.length?' '+SAV.length:'');"
                    + "var v=document.querySelector('#stRev .v');if(v){var unit=v.querySelector('small');"
                    + "v.textContent=String(due.length);if(unit)v.appendChild(unit);}(window.renderSaved||renderSaved)();"
                    + "if($('rv').classList.contains('on')&&queue&&queue[qi]){var current=queue[qi],index=qi;"
                    + "queue=(queue||[]).filter(function(x){return SAV.some(function(y){return y.k===x.k;});});"
                    + "qi=queue.findIndex(function(x){return x.k===current.k;});"
                    + "if(qi<0){qi=Math.min(index,queue.length);showCard();}"
                    + "else if(queue.length)$('rvN').textContent=(qi+1)+' / '+queue.length;}"
                    + "window.__hwfeeSaved.paint();};window.__hwfeeSaved.mount(window.hwfeeRefreshSaved);";
            hook += "window.hwfeeCloseReview=function(){if(!$('rv').classList.contains('on'))return false;"
                    + "window.__hwfeeSaved.pause();$('rv').classList.remove('on');window.hwfeeRefreshSaved();return true;};"
                    + "document.addEventListener('keydown',function(e){if(e.key==='Escape'&&window.hwfeeCloseReview())e.preventDefault();});";
            html = html.substring(0, mount) + hook + html.substring(mount);
        }
        String reviewStyle = "<style id=\"hwfee-review-layout\">"
                + ".rv{padding-bottom:var(--island-reserve,92px)}"
                // Match the reader's leading glass back button; keep clear of the shell's import action.
                + ".rv-h{position:relative;flex-shrink:0;justify-content:center;"
                + "height:calc(64px + env(safe-area-inset-top));padding:calc(10px + env(safe-area-inset-top)) 68px 10px}"
                + ".rv-h .x{position:absolute;top:calc(10px + env(safe-area-inset-top));left:12px;"
                + "width:44px;height:44px;color:var(--ink2);background:rgba(252,252,253,.62);"
                + "border:1px solid rgba(255,255,255,.55);-webkit-backdrop-filter:blur(18px) saturate(180%);"
                + "backdrop-filter:blur(18px) saturate(180%);box-shadow:0 10px 26px rgba(29,29,31,.16),"
                + "inset 0 1px 0 rgba(255,255,255,.75);transition:transform .15s ease}"
                + ".rv-h .x:active{transform:scale(.92)}"
                + ".rv-h .x:focus-visible{outline:2px solid var(--acc);outline-offset:3px}"
                + ".rv-h .x svg{width:20px;height:20px;display:block}"
                + "@media (prefers-color-scheme:dark){.rv-h .x{background:rgba(30,30,32,.62);"
                + "border-color:rgba(255,255,255,.08);box-shadow:0 10px 26px rgba(0,0,0,.55),"
                + "inset 0 1px 0 rgba(255,255,255,.14)}}"
                + "@media (prefers-reduced-transparency:reduce){.rv-h .x{background:var(--bg);"
                + "-webkit-backdrop-filter:none;backdrop-filter:none;border-color:var(--line)}}"
                + "@media (prefers-reduced-motion:reduce){.rv-h .x{transition:none}}"
                + "@supports not ((backdrop-filter:blur(1px)) or (-webkit-backdrop-filter:blur(1px))){"
                + ".rv-h .x{background:var(--bg)}}"
                + ".rv-b{min-height:0;overflow-y:auto;justify-content:flex-start}"
                + ".rv-b>#rvP{flex-shrink:0;margin-top:auto}"
                + ".rv-b>.flip{flex-shrink:0;margin-bottom:auto}"
                + ".rv-b:has(.grade.on)>.flip{margin-bottom:0}"
                + ".rv-b>.grade.on{flex-shrink:0;margin-bottom:auto}"
                + ".rv-b>.done{margin-block:auto}</style>";
        html = html.replace("id=\"rvX\" aria-label=\"close\"",
                "id=\"rvX\" type=\"button\" aria-label=\"返回课程库\" title=\"返回课程库\"");
        // The hidden prompt is part of the template markup, so replace it once here instead
        // of rewriting it from a MutationObserver after every card render.
        html = html.replace("<div class=\"q\">· · ·</div>", "<div class=\"q\">先盲听，点一下揭开原文</div>");
        html = RVX_BUTTON_PATTERN.matcher(html).replaceAll("$1" + BACK_CHEVRON_SVG + "$2");
        return html.replace("</head>", reviewStyle + "</head>")
                .replace("};playClip(x);", "};window.__hwfeeSaved.play(x,{toggle:false});")
                .replace("SAV.filter(function(x){return (x.due||0)<=Date.now();})", "SAV.slice()")
                .replace("var g=+btn.dataset.g,DAY=864e5;", "var g=+btn.dataset.g,DAY=864e5;"
                        + "window.__hwfeeSaved.pause();if(g===2){var all=readJ('cherina-pod:saved',[]);"
                        + "writeJ('cherina-pod:saved',all.filter(function(y){return y.k!==x.k;}));"
                        + "queue.splice(qi,1);showCard();window.hwfeeRefreshSaved();return;}")
                .replace("qi++;showCard();", "qi++;showCard();window.hwfeeRefreshSaved();")
                .replace("au.pause();$(\"rv\").classList.remove(\"on\");location.reload();",
                "window.hwfeeCloseReview();");
    }

    /**
     * Player fixes that must apply even to lessons imported before they existed. A lesson's
     * player.html is generated by cherina-pod and is never rewritten on disk, so the geometry
     * corrections live here: the dock clears the gesture bar and the transport stays centred
     * on narrow screens.
     */
    static String injectPlayerFixes(String html) {
        html = injectPlayerHeadFixes(html);
        // Backport corrected completion and phone layout to already imported lessons.
        boolean hasFitLyrics = html.contains("if(window.__hwfeeFitLyrics)");
        return replaceAllPairs(html,
                hasFitLyrics ? PLAYER_BACKPORT_TARGETS : PLAYER_BACKPORT_WITH_CENTER_TARGETS,
                hasFitLyrics ? PLAYER_BACKPORT_REPLACEMENTS : PLAYER_BACKPORT_WITH_CENTER_REPLACEMENTS);
    }

    static String injectPlayerHeadFixes(String html) {
        String fixes = "<style id=\"hwfee-player-fixes\">"
                // The WebView runs under the navigation bar (it is only inset below the status
                // bar), so env(safe-area-inset-bottom) is 0 here. The shell mirrors the real
                // inset in --hwfee-nav-inset; the island collapses inside a player, so this is
                // all the dock has to clear.
                + ":root{--hwfee-bottom:calc(var(--hwfee-nav-inset,0px)"
                + " + env(safe-area-inset-bottom,0px))}"
                + ".app>.dock{padding-bottom:calc(12px + var(--hwfee-bottom))}"
                // 1fr tracks are floored at min-content: the 46px speed pill used to widen its
                // track and push the play button off centre. minmax(0,1fr) keeps both sides equal.
                + ".dock .ctl{grid-template-columns:minmax(0,1fr) auto auto auto minmax(0,1fr)}"
                + ".dock .ctl>.speed{min-width:min(46px,100%)}"
                + ".dock .ctl>.loop{width:min(42px,100%)}"
                // A stage that has not been reached yet reads as unavailable.
                + ".steps button.hwfee-locked{opacity:.42}"
                + ".steps button.hwfee-locked .no{color:var(--ink3)}"
                + ".stage{min-height:0}.ln.cur{max-height:var(--hwfee-line-height,none);overflow-y:auto;overscroll-behavior:contain}"
                + ".stage.hwfee-tall{-webkit-mask-image:none;mask-image:none}"
                + ".nav{position:relative}"
                // The "not yet" note sits under the chips, where nothing else lives.
                + ".hwfee-note{position:absolute;left:0;right:0;top:100%;margin-top:8px;text-align:center;"
                + "font-size:12.5px;font-weight:600;color:var(--acc-ink);opacity:0;transform:translateY(-4px);"
                + "transition:opacity .2s var(--ease),transform .2s var(--ease);pointer-events:none}"
                + ".hwfee-note.is-on{opacity:1;transform:none}"
                // The transcript sheet and the translation sheet are bottom-anchored too.
                + ".side .side-b{padding-bottom:calc(30px + var(--hwfee-bottom))}"
                + ".sheet{padding-bottom:calc(24px + var(--hwfee-bottom))}"
                + "@media (min-width:900px){.app>.dock{padding-bottom:calc(24px + var(--hwfee-bottom))}}"
                // V3 preview geometry and typography. The generated player keeps its behavior.
                + "html,body{font-family:var(--hwfee-font-ui,system-ui,-apple-system,BlinkMacSystemFont,'SF Pro Text','PingFang SC','Microsoft YaHei',sans-serif)}"
                + ".top{padding-top:calc(4px + env(safe-area-inset-top))}"
                + ".top .col{align-items:center;gap:10px;padding:0 14px}"
                + ".kicker{font-size:12px}.ttl{font-size:18px;line-height:1.3}"
                + ".top .round{height:36px;min-width:36px}"
                + ".top #bHome{width:44px;height:44px;color:var(--ink2);background:rgba(252,252,253,.68);"
                + "border:1px solid rgba(255,255,255,.62);-webkit-backdrop-filter:blur(18px) saturate(180%);"
                + "backdrop-filter:blur(18px) saturate(180%);box-shadow:0 10px 26px rgba(29,29,31,.14),inset 0 1px 0 rgba(255,255,255,.78)}"
                + ".top .round.sleep{width:36px;padding:0;gap:0}"
                + ".top .round.sleep.is-active{background:var(--acc-soft);color:var(--acc-ink)}"
                + ".nav{padding-top:12px}.nav .col{padding:0 18px}.row1{margin-bottom:10px}"
                + ".segchip{height:30px;padding:0 12px;font-size:13px}.steps button{height:31px;font-size:12.5px}"
                + ".ln{padding:8px 0}.ln .s{font-size:17px;line-height:1.35}"
                + ".ln.cur .s{font-size:25px;line-height:1.28;letter-spacing:-.024em}.ln.cur.m .s{font-size:23px;line-height:1.34}"
                + ".ln.cur.l .s{font-size:20px;line-height:1.42}.ln.cur.xl .s{font-size:17.5px;line-height:1.5}"
                + ".ln.cur .t{font-size:15px;line-height:1.55}.acts{gap:12px;margin-top:18px}.act{width:46px;height:46px}"
                + ".orb{width:132px;height:132px;box-shadow:0 24px 50px rgba(0,0,0,.10)}"
                + ".v3-blind-copy{font-size:13px;font-weight:500;color:var(--ink2)}"
                + ".dock>.col{padding:13px 18px 14px;border:1px solid rgba(255,255,255,.62)}"
                + ".ticks{height:12px;gap:3px}.dock .ctl{gap:16px}.skip{width:42px;height:42px}.play{width:58px;height:58px}"
                + ".loop{width:40px;height:40px}"
                + "@media (prefers-color-scheme:dark){.top #bHome{background:rgba(30,30,32,.72);border-color:rgba(255,255,255,.10);"
                + "box-shadow:0 10px 26px rgba(0,0,0,.55),inset 0 1px 0 rgba(255,255,255,.14)}"
                + ".dock>.col{border-color:rgba(255,255,255,.10)}}"
                + "@media (prefers-reduced-transparency:reduce){.top #bHome{background:var(--surface);-webkit-backdrop-filter:none;backdrop-filter:none;border-color:var(--line)}}"
                + "@supports not ((backdrop-filter:blur(1px)) or (-webkit-backdrop-filter:blur(1px))){.top #bHome{background:var(--surface)}}"
                + ".v3-sleep-scrim{position:fixed;inset:0;z-index:70;display:flex;align-items:flex-end;background:rgba(0,0,0,.32)}"
                + ".v3-sleep-scrim[hidden]{display:none}.v3-sleep-sheet{width:100%;padding:12px 20px calc(28px + var(--hwfee-bottom));"
                + "border-radius:28px 28px 0 0;background:var(--surface);animation:hwfee-v3-sheet-up .24s var(--ease)}"
                + ".v3-sheet-grab{width:36px;height:4px;margin:0 auto 14px;border-radius:2px;background:var(--line)}"
                + ".v3-sleep-sheet h3{margin:0;text-align:center;font-size:18px}.v3-sleep-sheet>p{margin:4px 0 0;text-align:center;font-size:12.5px;color:var(--ink2)}"
                + ".v3-sleep-grid{display:grid;grid-template-columns:repeat(2,1fr);gap:8px;margin-top:14px}"
                + ".v3-sleep-grid button{height:44px;border-radius:14px;background:var(--track);font-size:14px;font-weight:600}"
                + ".v3-sleep-grid button.is-on{background:var(--acc);color:#fff}"
                + "@keyframes hwfee-v3-sheet-up{from{transform:translateY(100%)}to{transform:none}}"
                + "@media (prefers-reduced-motion:reduce){.v3-sleep-sheet{animation:none}}"
                + "</style><script>" + FONT_BOOTSTRAP_SCRIPT + "</script>";
        int head = html.indexOf("</head>");
        return head >= 0 ? html.substring(0, head) + fixes + html.substring(head) : html;
    }

    private static final String[] PLAYER_BACKPORT_TARGETS = {
            "if((st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}",
            "var H=$(\"stage\").clientHeight,y=H*0.44-(el.offsetTop+el.offsetHeight/2);",
            "if(st.cur+1>=g.to&&st.step===1){markStep(2);setStep(2,false);playSentence(g.from);return;}"
    };
    private static final String[] PLAYER_BACKPORT_REPLACEMENTS = {
            "if(st.cur+1>=g.to&&(st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}",
            "var stage=$(\"stage\"),H=stage.clientHeight;"
                    + "stage.style.setProperty('--hwfee-line-height',Math.max(80,H-24)+'px');"
                    + "stage.classList.toggle('hwfee-tall',el.offsetHeight>H*.7);"
                    + "var y=H*.5-(el.offsetTop+el.offsetHeight/2);",
            "if(st.cur+1>=g.to&&st.step===1){if((st.steps[g.n]||0)<2){playSentence(st.cur);return;}"
                    + "setStep(2,false);playSentence(g.from);return;}"
    };
    private static final String[] PLAYER_BACKPORT_WITH_CENTER_TARGETS = {
            "function center(){",
            PLAYER_BACKPORT_TARGETS[0], PLAYER_BACKPORT_TARGETS[1], PLAYER_BACKPORT_TARGETS[2]
    };
    private static final String[] PLAYER_BACKPORT_WITH_CENTER_REPLACEMENTS = {
            "function center(){if(window.__hwfeeFitLyrics){window.__hwfeeFitLyrics();return;}",
            PLAYER_BACKPORT_REPLACEMENTS[0], PLAYER_BACKPORT_REPLACEMENTS[1], PLAYER_BACKPORT_REPLACEMENTS[2]
    };

    /**
     * handout.html is a print-first A4 page; on a phone it gets tighter margins, readable
     * type, a scrollable notes table, room for the glass tab bar, and a floating back button
     * — all injected on the way out so the file on disk stays untouched.
     */
    static String injectHandoutFixes(String html) {
        String fixes = "<style id=\"hwfee-handout-fixes\">"
                + "@media screen{"
                // The island collapses here like it does in a player, so the page owns both
                // ends: the back button at the top, the print controls wrapped at the bottom.
                + ".page{padding:62px 16px calc(34px + var(--hwfee-nav-inset,0px) + 190px)}"
                + ".tool{position:fixed;left:12px;right:12px;top:auto;bottom:calc(var(--hwfee-nav-inset,0px) + 10px);"
                + "z-index:39;margin:0;padding:10px 12px;display:flex;gap:8px;align-items:center;"
                + "justify-content:center;flex-wrap:wrap;white-space:nowrap;"
                + "background:rgba(252,252,253,.94);color:#1D1D1F;border-radius:22px;"
                + "border:1px solid rgba(255,255,255,.55);-webkit-backdrop-filter:blur(18px) saturate(180%);"
                + "backdrop-filter:blur(18px) saturate(180%);"
                + "box-shadow:0 10px 26px rgba(29,29,31,.16),inset 0 1px 0 rgba(255,255,255,.75)}"
                + ".tool>*{flex:none}"
                + ".tool button{background:rgba(118,118,128,.12);color:#1D1D1F;font-size:12.5px;"
                + "font-weight:600;line-height:1.2;padding:7px 12px;border-radius:999px;white-space:nowrap}"
                + ".tool button.on{background:#0071E3;color:#fff}"
                + ".tool button:active{background:rgba(118,118,128,.26)}"
                // The native selects stay hidden; the injected chip strip drives them.
                + ".tool select{display:none}"
                + ".tool .rng{display:flex;align-items:center;gap:8px;flex-wrap:wrap;width:100%}"
                + ".tool .rng-lv{display:flex;align-items:center;width:100%;font-size:12.5px;"
                + "font-weight:600;color:#6E6E73;white-space:nowrap}"
                + ".tool .rng-lv b{color:#1D1D1F}"
                + ".tool .rng-lv .all{margin-left:auto;background:none;color:#0066CC;padding:4px 0;"
                + "font-size:12.5px;font-weight:600}"
                + ".tool .rng-c{display:flex;gap:6px;width:100%;overflow-x:auto;"
                + "-webkit-overflow-scrolling:touch;scrollbar-width:none}"
                + ".tool .rng-c::-webkit-scrollbar{display:none}"
                + ".tool .rng-c button{flex:none;min-width:34px;height:34px;padding:0 9px;border-radius:17px;"
                + "background:rgba(118,118,128,.12);color:#1D1D1F;font-size:13px;font-weight:600;"
                + "line-height:1;white-space:nowrap}"
                + ".tool .rng-c button.sel{background:#0071E3;color:#fff}"
                + ".tool .rng-c button:active{transform:scale(.9)}"
                // Two rows inside the card: the mode pills on the first, the print range
                // and the print button on the second, split by a hairline.
                + ".tool>.sep{display:none}"
                + ".tool>.sep:first-of-type{display:block;width:100%;height:1px;"
                + "background:rgba(0,0,0,.1);margin:2px 0}"
                + ".tool>button#bc,.tool>button#bd{flex:1;min-width:0}"
                + ".tool button[onclick*='print'],.tool #hwfee-save-pdf{flex:1;background:#0071E3;color:#fff}"
                + "table.notes{display:block;overflow-x:auto;font-size:12.5px;-webkit-overflow-scrolling:touch}"
                // Same floating glass circle as the reader's back button, at the same spot.
                + ".hbf{position:fixed;top:10px;left:12px;z-index:40;width:44px;height:44px;border-radius:50%;"
                + "display:grid;place-items:center;padding:0;border:1px solid rgba(255,255,255,.55);"
                + "color:#6E6E73;background:rgba(252,252,253,.62);-webkit-backdrop-filter:blur(18px) saturate(180%);"
                + "backdrop-filter:blur(18px) saturate(180%);box-shadow:0 10px 26px rgba(29,29,31,.16),"
                + "inset 0 1px 0 rgba(255,255,255,.75);transition:transform .15s ease}"
                + ".hbf:active{transform:scale(.92)}"
                + ".hbf svg{width:20px;height:20px;display:block}"
                + "}"
                + "@media screen and (max-width:600px){"
                + "h1{font-size:19px}.meta{font-size:12.5px}.method{font-size:12.5px}"
                + ".seg h2{font-size:15px}.seg h2 span{font-size:12px}"
                + ".src{font-size:15.5px;line-height:1.55}.tgt{font-size:13.5px;line-height:1.5}"
                + ".tool{gap:6px}"
                + "}"
                + "@media print{.hbf,.tool{display:none}}"
                + "</style>"
                + "<a class=\"hbf\" href=\"/listen/library.html\" onclick=\"history.back();return false\" "
                + "aria-label=\"返回课程库\" title=\"返回课程库\">" + BACK_CHEVRON_SVG + "</a>";
        int head = html.indexOf("</head>");
        if (head >= 0) html = html.substring(0, head) + fixes + html.substring(head);

        // The range picker: the generated page only offers two native <select>s, which raise
        // the dated system spinner. They stay in the DOM (hidden) so the page's own rg() keeps
        // running; this chip strip writes the values back and fires the same change event.
        String rangeScript = "<script id=\"hwfee-handout-range\">"
                + "var tool=document.querySelector('.tool'),r0=document.getElementById('r0'),"
                + "r1=document.getElementById('r1');"
                + "if(tool&&r0&&r1){"
                + "var zh=/^zh/.test(document.documentElement.lang||'zh');"
                + "var kids=[].slice.call(tool.childNodes);"
                + "for(var i=0;i<kids.length;i++)if(kids[i].nodeType===3)kids[i].remove();"
                + "var N=r0.options.length;"
                + "var rng=document.createElement('div');rng.className='rng';"
                + "var lv=document.createElement('div');lv.className='rng-lv';"
                + "lv.appendChild(document.createTextNode(zh?'打印范围：':'Range:'));"
                + "var val=document.createElement('b');lv.appendChild(val);"
                + "var all=document.createElement('button');all.type='button';all.className='all';"
                + "all.textContent=zh?'全部':'All';"
                + "all.onclick=function(){r0.value=1;r1.value=N;apply();};"
                + "lv.appendChild(all);"
                + "var chips=document.createElement('div');chips.className='rng-c';"
                + "rng.appendChild(lv);rng.appendChild(chips);"
                + "var first=tool.querySelector('.sep');"
                + "tool.insertBefore(rng,first?first.nextSibling:null);"
                + "var btns=[];"
                + "function paint(){var a=+r0.value,b=+r1.value;"
                + "val.textContent=zh?('第 '+a+' – '+b+' 段'):(a+' – '+b);"
                + "for(var i=0;i<btns.length;i++)btns[i].classList.toggle('sel',(i+1)>=a&&(i+1)<=b);}"
                + "function apply(){r0.dispatchEvent(new Event('change'));paint();}"
                + "for(var n=1;n<=N;n++){(function(n){"
                + "var btn=document.createElement('button');btn.type='button';btn.textContent=n;"
                + "btn.onclick=function(){var a=+r0.value,c=+r1.value;"
                + "if(n<a)a=n;else if(n>c)c=n;else if(n===a)c=n;else if(n===c)a=n;"
                + "else if(n-a<=c-n)a=n;else c=n;"
                + "r0.value=a;r1.value=c;apply();};"
                + "chips.appendChild(btn);btns.push(btn);})(n);}"
                + "paint();}"
                + "</script>";
        int bodyEnd = html.lastIndexOf("</body>");
        return bodyEnd >= 0 ? html.substring(0, bodyEnd) + rangeScript + html.substring(bodyEnd) : html;
    }

    private static WebResourceResponse serveHandout(File file, long length, long modified) throws IOException {
        byte[] bytes = cachedHtmlBytes("h", file, length, modified, () -> {
            String html = injectHandoutFixes(readUtf8(file))
                    .replace(">打印 / 存为 PDF</button>", ">存为 PDF</button>");
            String script = "<script src=\"/listen/handout-shim.js\"></script>";
            int body = html.lastIndexOf("</body>");
            html = body < 0 ? html + script : html.substring(0, body) + script + html.substring(body);
            return html.getBytes(StandardCharsets.UTF_8);
        });
        return htmlBytesResponse(bytes);
    }

    /** player.html plus the background-playback shim, injected on the way out. */
    private static WebResourceResponse servePlayerWithShim(File file, long length, long modified) throws IOException {
        return htmlBytesResponse(cachedHtmlBytes("p", file, length, modified, () -> buildPlayerHtmlBytes(file)));
    }

    static byte[] buildPlayerHtmlBytes(File file) throws IOException {
        String html = readUtf8(file);
        html = injectPlayerFixes(html);
        html = injectNativeAudioHooks(html);
        html = injectPlayerIdentity(html);
        html = injectActivityFixes(html);
        if (!html.contains("player-shim.js")) {
            String tag = "<script src=\"/listen/player-shim.js\"></script>"
                    + "<script src=\"/listen/player-v3.js\"></script>";
            int body = html.lastIndexOf("</body>");
            html = body >= 0
                    ? html.substring(0, body) + tag + html.substring(body)
                    : html + tag;
        }
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /** Drops cached serve-time HTML when lessons are imported, replaced or removed. */
    static void invalidateLessonContent() {
        HTML_CACHE_GENERATION.incrementAndGet();
        cachedLibraryPage = null;
        synchronized (HTML_CACHE) {
            HTML_CACHE.clear();
            htmlCacheBytes = 0L;
        }
        LessonRequestSupport.invalidateResolvedPaths();
    }

    static byte[] cachedHtmlBytes(String kind, File file, long length, long modified, HtmlBytesLoader loader) throws IOException {
        long generation = HTML_CACHE_GENERATION.get();
        String key = kind + '|' + generation + '|' + file.getPath() + '|' + length + '|' + modified;
        synchronized (HTML_CACHE) {
            CachedHtml hit = HTML_CACHE.get(key);
            if (hit != null) return hit.bytes;
        }
        byte[] bytes = loader.load();
        if (bytes.length > 0 && bytes.length <= MAX_SINGLE_HTML_CACHE_BYTES) {
            synchronized (HTML_CACHE) {
                // An import/remove happened while loader.load() ran outside the lock. Return the
                // freshly loaded bytes to this caller without poisoning the current generation.
                if (HTML_CACHE_GENERATION.get() != generation) return bytes;
                CachedHtml existing = HTML_CACHE.get(key);
                if (existing != null) return existing.bytes;
                HTML_CACHE.put(key, new CachedHtml(bytes));
                htmlCacheBytes += bytes.length;
                evictHtmlCacheLocked();
            }
        }
        return bytes;
    }

    private static void evictHtmlCacheLocked() {
        if (HTML_CACHE.isEmpty()) {
            htmlCacheBytes = 0L;
            return;
        }
        Iterator<Map.Entry<String, CachedHtml>> iterator = HTML_CACHE.entrySet().iterator();
        while ((HTML_CACHE.size() > MAX_HTML_CACHE_ENTRIES || htmlCacheBytes > MAX_HTML_CACHE_BYTES)
                && iterator.hasNext()) {
            Map.Entry<String, CachedHtml> eldest = iterator.next();
            htmlCacheBytes -= eldest.getValue().bytes.length;
            iterator.remove();
        }
        if (HTML_CACHE.isEmpty() || htmlCacheBytes < 0) htmlCacheBytes = 0L;
    }

    private static WebResourceResponse htmlBytesResponse(byte[] bytes) {
        return new WebResourceResponse("text/html", "utf-8", 200, "OK",
                headersOf("Cache-Control", "no-store", "Content-Type", "text/html; charset=utf-8"),
                new ByteArrayInputStream(bytes));
    }

    public static WebResourceResponse error(String mime, String message) {
        return new WebResourceResponse(mime, "utf-8", 500, "Internal Error",
                headersOf("Cache-Control", "no-store"),
                new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)));
    }

    /** Normalize the served payload before the generated player reads its storage key. */
    static String injectPlayerIdentity(String html) {
        int data = html.indexOf("id=\"data\"");
        if (data < 0) data = html.indexOf("id='data'");
        int end = data < 0 ? -1 : html.indexOf("</script>", data);
        if (end < 0) return html;
        end += "</script>".length();
        return html.substring(0, end) + "<script src=\"/listen/progress-migration.js\"></script>"
                + "<script src=\"/listen/saved-state.js\"></script>"
                + "<script src=\"/listen/player-identity.js\"></script>"
                + "<script src=\"/listen/player-layout.js\"></script>"
                + "<script src=\"/listen/native-audio.js\"></script>"
                + "<script src=\"/listen/sleep-playback.js\"></script>"
                + "<script src=\"/listen/lesson-progress.js\"></script>"
                + html.substring(end);
    }

    static String injectNativeAudioHooks(String html) {
        return replaceAllPairs(html, NATIVE_AUDIO_TARGETS, NATIVE_AUDIO_REPLACEMENTS);
    }

    private static final String NATIVE_HOOKS =
            "window.__hwfeeNativeTick=function(){cancelAnimationFrame(raf);var before=st.cur;tick();if(before!==st.cur)tick();};"
                + "var savedRequest=0;window.__hwfeeOpenSentence=function(item){var request=++savedRequest;"
                + "var i=window.__hwfeeSavedState?window.__hwfeeSavedState.match(item,S):-1;"
                + "if(i<0){window.__hwfeeSavedState&&window.__hwfeeSavedState.remove(item);"
                + "window.parent.hwfeeSavedUnavailable&&window.parent.hwfeeSavedUnavailable(window,item);return false;}"
                + "function open(){if(request!==savedRequest)return;au.pause();goSeg(segOf(i),i);setStep(1,false);playSentence(i);}"
                + "if(au.readyState>=1)open();else au.addEventListener('loadedmetadata',function(){queueMicrotask(open);},{once:true});};"
                + "window.__hwfeeNativeRange=function(){if(au.hwfeeSleepActive)return {start:0,end:0,loop:false,drill:false};"
                + "var s=S[st.cur],g=G[st.seg];"
                + "return {start:s.a,end:(loop||st.step===1)?s.b:S[g.to-1].b,loop:loop,drill:st.step===1};};"
                + "if(window.__hwfeeProgress){var cp=window.__hwfeeProgress.install({state:st,audio:au,"
                + "segments:G,sentences:S,save:save,goSeg:goSeg,setStep:setStep,render:function(){"
                + "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();}});"
                + "save=cp.save;goSeg=cp.goSeg;setStep=cp.setStep;}"
                + "if(window.__hwfeeSleepPlayback){var sleepTick=window.__hwfeeSleepPlayback.install({audio:au,state:st,"
                + "indexAt:findIdx,segmentOf:segOf,render:function(){"
                + "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();},"
                + "renderLine:function(){applyLineState();updateTicks();renderSide();},"
                + "finishTick:function(){trackTime();markWords(false);renderTime();if(!au.paused)raf=requestAnimationFrame(tick);}});"
                + "var practiceTick=tick;tick=function(){if(!sleepTick())practiceTick();};}";

    private static final String NATIVE_HOOK_MARKER =
            "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();";

    private static final String[] NATIVE_AUDIO_TARGETS = {
            NATIVE_HOOK_MARKER,
            "function save(){",
            "var sv=JSON.parse(localStorage.getItem(KEY)||\"null\")",
            "if(t<s.a-0.6||t>s.b+0.6)",
            "else if(t>=s.b-0.03){",
            "if(t<s.a-0.05||t>=s.b-0.08)au.currentTime=s.a;",
            "$(\"bLoop\").classList.toggle(\"on\",loop);",
            "else if(e.key===\"r\"||e.key===\"R\"){loop=!loop;renderCtl();}",
            "function next(){",
            "if(k>=0)goSeg(k);"
    };
    private static final String[] NATIVE_AUDIO_REPLACEMENTS = {
            NATIVE_HOOKS + NATIVE_HOOK_MARKER,
            "function save(){if(window.__hwfeeReviewPlayback)return;",
            "var sv=window.__hwfeeReviewPlayback?null:JSON.parse(localStorage.getItem(KEY)||\"null\")",
            "if((t<s.a-0.6||t>s.b+0.6)&&!(st.step===1&&t>=s.b-0.03))",
            "else if(t>=s.b-0.03&&(!au.hwfeeBoundedPlayback||au.paused)){",
            "if(!au.hwfeeSleepActive&&(t<s.a-0.05||t>=s.b-0.08))au.currentTime=s.a;",
            "$(\"bLoop\").classList.toggle(\"on\",loop&&!au.hwfeeSleepActive);$(\"bLoop\").disabled=!!au.hwfeeSleepActive;",
            "else if(e.key===\"r\"||e.key===\"R\"){if(!au.hwfeeSleepActive){loop=!loop;renderCtl();}}",
            "function next(){if(au.hwfeeSleepActive){if(st.cur+1<S.length)playSentence(st.cur+1);return;}",
            "if(k>=0&&k!==st.seg)goSeg(k);"
    };

    /** Keep the original 2-minute/completed-part rule; replace its rAF-only stopwatch. */
    static String injectActivityFixes(String html) {
        int start = html.indexOf("var lastTick=0,pendSec=0;");
        int end = start < 0 ? -1 : html.indexOf("function streak()", start);
        if (end < 0) return html;
        html = html.substring(0, start) + "var lastTick=0,pendSec=0;\n"
                + "function trackTime(){window.__hwfeeActivity&&window.__hwfeeActivity.tick();}\n"
                + "function logSegDone(){window.__hwfeeActivity&&window.__hwfeeActivity.completeSegment(G[st.seg].n);}\n"
                + html.substring(end);
        String identity = "<script src=\"/listen/player-identity.js\"></script>";
        return html.replace(identity, identity + "<script src=\"/listen/activity.js\"></script>");
    }

    public static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new LinkedHashMap<>(),
                new ByteArrayInputStream(new byte[0]));
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Single left-to-right pass over mutually independent literal targets. Only use for target/replacement
     * sets whose targets never overlap, no replacement contains a later target, and no replacement's
     * prefix/suffix can combine with surrounding text to form another target.
     */
    private static String replaceAllPairs(String html, String[] targets, String[] replacements) {
        int count = targets.length;
        int[] hits = new int[count];
        for (int i = 0; i < count; i++) hits[i] = html.indexOf(targets[i]);
        StringBuilder out = null;
        int copied = 0;
        int cursor = 0;
        int length = html.length();
        while (cursor < length) {
            int best = -1;
            int bestPos = Integer.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                int h = hits[i];
                if (h >= cursor && h < bestPos) {
                    bestPos = h;
                    best = i;
                }
            }
            if (best < 0) break;
            if (out == null) out = new StringBuilder(length + 4096);
            out.append(html, copied, bestPos).append(replacements[best]);
            cursor = bestPos + targets[best].length();
            copied = cursor;
            for (int i = 0; i < count; i++) {
                if (hits[i] >= 0 && hits[i] < cursor) hits[i] = html.indexOf(targets[i], cursor);
            }
        }
        if (out == null) return html;
        out.append(html, copied, length);
        return out.toString();
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
        }
        return null;
    }

    private static Map<String, String> headersOf(String... kv) {
        Map<String, String> headers = new LinkedHashMap<>(kv.length / 2);
        for (int i = 0; i < kv.length; i += 2) headers.put(kv[i], kv[i + 1]);
        return headers;
    }

    private static String readUtf8(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return new String(IoSupport.readAllBytes(in), StandardCharsets.UTF_8);
        }
    }

    private static boolean isImageMime(String mime) {
        return mime != null && mime.startsWith("image/");
    }

    private static String mimeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "application/octet-stream";
        return MIME_TYPES.getOrDefault(name.substring(dot + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
    }

}
