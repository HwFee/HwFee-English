package com.hwfee.english;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The player and library pages are cherina-pod's own files and are never rewritten on disk,
 * so every correction has to survive the serve-time injection. These checks keep the rules
 * that fix the phone layout from silently disappearing.
 */
public class LessonServerInjectionTest {

    private static final String PLAYER = "<!doctype html><html><head><title>t</title></head>"
            + "<body><a id=\"bHome\" href=\"../index.html\">x</a></body></html>";

    @Test
    public void playerFixesLandInHeadAndLeaveThePageAlone() {
        String fixed = LessonServer.injectPlayerFixes(PLAYER);
        assertTrue(fixed.contains("<style id=\"hwfee-player-fixes\">"));
        assertTrue(fixed.indexOf("hwfee-player-fixes") < fixed.indexOf("</head>"));
        assertTrue(fixed.startsWith("<!doctype html>"));
        assertTrue(fixed.endsWith("</body></html>"));
        assertEquals(1, count(fixed, "</head>"));
    }

    @Test
    public void playerFixesClearTheGestureBarAndCentreTheTransport() {
        String fixed = LessonServer.injectPlayerFixes(PLAYER);
        // The island collapses inside a player, so the dock only has to clear the gesture bar.
        assertTrue(fixed.contains("var(--hwfee-nav-inset,0px)"));
        assertFalse(fixed.contains("--island-reserve"));
        assertTrue(fixed.contains("grid-template-columns:minmax(0,1fr) auto auto auto minmax(0,1fr)"));
        // The speed pill may not grow its track back past the flexible column.
        assertTrue(fixed.contains("min-width:min(46px,100%)"));
    }

    @Test
    public void playerFixesWithoutAHeadDoNotCorruptTheDocument() {
        assertEquals("<html></html>", LessonServer.injectPlayerFixes("<html></html>"));
    }

    @Test
    public void libraryFixesStillClearTheIsland() {
        String fixed = LessonServer.injectLibraryFixes("<html><head></head><body></body></html>");
        assertTrue(fixed.contains("--island-reserve,92px"));
        assertTrue(fixed.contains("id=\"hwfee-library-v3\""));
        assertTrue(fixed.contains("id=\"hwfee-library-boot\""));
        assertFalse(fixed.contains("NotoSansSC.woff2"));
        assertTrue(fixed.contains("--hwfee-font-ui"));
        assertTrue(fixed.contains("background:var(--track)!important"));
        assertFalse(fixed.contains("background:none!important"));
        assertFalse(fixed.contains("hwfee-player-fixes"));
        assertTrue(fixed.indexOf("library-shim.js") < fixed.indexOf("</body>"));
    }

    @Test public void lessonIdentityRunsAfterPayloadButBeforeGeneratedPlayer() {
        String input = "<script id=\"data\" type=\"application/json\">{}</script>"
                + "<script>var D=JSON.parse(document.getElementById('data').textContent)</script>";
        String fixed = LessonServer.injectPlayerIdentity(input);
        assertTrue(fixed.indexOf("player-identity.js") > fixed.indexOf("{}</script>"));
        assertTrue(fixed.indexOf("player-identity.js") < fixed.indexOf("var D="));
        assertTrue(fixed.indexOf("player-layout.js") > fixed.indexOf("{}</script>"));
        assertTrue(fixed.indexOf("player-layout.js") < fixed.indexOf("var D="));
    }

    @Test public void backgroundStopwatchReplacesTheLegacyAnimationFrameAccumulator() {
        String input = "<script src=\"/listen/player-identity.js\"></script>"
                + "var lastTick=0,pendSec=0;function trackTime(){oldAccumulator();}"
                + "function logSegDone(){oldCounter();}function streak(){return 2;}";
        String fixed = LessonServer.injectActivityFixes(input);
        assertFalse(fixed.contains("oldAccumulator"));
        assertFalse(fixed.contains("oldCounter"));
        assertTrue(fixed.contains("/listen/activity.js"));
        assertTrue(fixed.contains("window.__hwfeeActivity.completeSegment(G[st.seg].n)"));
        assertTrue(fixed.contains("function streak(){return 2;}"));
    }

    @Test public void nativeAudioAndCheckpointsRunBeforeTheGeneratedPlayer() {
        String input = "<script id=\"data\">{}</script><script>var D={};"
                + "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();"
                + "if(k>=0)goSeg(k);</script>";
        String fixed = LessonServer.injectNativeAudioHooks(LessonServer.injectPlayerIdentity(input));
        assertTrue(fixed.indexOf("native-audio.js") < fixed.indexOf("var D="));
        assertTrue(fixed.indexOf("lesson-progress.js") < fixed.indexOf("var D="));
        assertTrue(fixed.indexOf("saved-state.js") < fixed.indexOf("var D="));
        assertTrue(fixed.contains("__hwfeeSavedState.match(item,S)"));
        assertFalse(fixed.contains("findIdx(item.a+.001)"));
        assertTrue(fixed.contains("window.__hwfeeNativeRange"));
        assertTrue(fixed.contains("window.__hwfeeProgress.install"));
        assertFalse(fixed.contains("if(k>=0)goSeg(k);"));
        assertTrue(fixed.contains("if(k>=0&&k!==st.seg)goSeg(k);"));
    }

    @Test public void existingPlayersReceiveTheDrillCompletionAndScrollablePhoneFix() {
        String legacy = PLAYER.replace("</body>", "if((st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}"
                + "var H=$(\"stage\").clientHeight,y=H*0.44-(el.offsetTop+el.offsetHeight/2);</body>");
        String fixed = LessonServer.injectPlayerFixes(legacy);
        assertTrue(fixed.contains("if(st.cur+1>=g.to&&(st.steps[g.n]||0)<2)"));
        assertTrue(fixed.contains("--hwfee-line-height"));
        assertTrue(fixed.contains("overflow-y:auto"));
        assertTrue(fixed.contains("var y=H*.5-"));
        assertFalse(fixed.contains("y=H*0.44"));
    }

    @Test public void oldAndRebuiltPlayersDelegateEveryCenterRequestToTheFittingHelper() {
        String legacy = PLAYER.replace("</body>", "function center(){\nvar el=1;\n}</body>");
        String fixed = LessonServer.injectPlayerFixes(legacy);
        assertTrue(fixed.contains("function center(){if(window.__hwfeeFitLyrics){window.__hwfeeFitLyrics();return;}"));
        String current = PLAYER.replace("</body>", "function center(){\nif(window.__hwfeeFitLyrics){window.__hwfeeFitLyrics();return;}\n}</body>");
        assertEquals(1, count(LessonServer.injectPlayerFixes(current), "if(window.__hwfeeFitLyrics)"));
        assertFalse(LessonServer.injectLibraryFixes(PLAYER).contains("library-overrides.css"));
    }

    @Test public void librarySavedPlaybackAndRefreshRunThroughTheOriginalCards() throws Exception {
        java.nio.file.Path template = java.nio.file.Path.of("src/main/assets/public/listen/library.html");
        String source = java.nio.file.Files.readString(template);
        String data = "{\"ui\":\"zh\",\"lessons\":[{\"id\":\"course\",\"dir\":\"/lessons/course\","
                + "\"title\":\"Course\",\"podcast\":\"Test\",\"segments\":2,\"duration\":120,\"rate\":100}]}";
        String fixed = LessonServer.injectLibraryFixes(source.replace("__DATA__", data));
        assertTrue(fixed.indexOf("saved-sentences.js") < fixed.indexOf("var D=JSON.parse"));
        assertTrue(fixed.indexOf("saved-state.js") < fixed.indexOf("saved-sentences.js"));
        assertTrue(fixed.contains("function playClip(x){window.__hwfeeSaved.play(x);}"));
        assertFalse(fixed.contains("stopAt=x.b+0.15"));
        assertTrue(fixed.contains("window.hwfeeRefreshSaved=function()"));
        assertTrue(fixed.contains("window.__hwfeeSaved.mount(window.hwfeeRefreshSaved)"));
        assertTrue(fixed.contains("writeJ('cherina-pod:saved',all.filter(function(y){return y.k!==x.k;}))"));
        assertTrue(fixed.contains("due=SAV.slice()"));
        assertTrue(fixed.contains("queue=SAV.slice()"));
        assertFalse(fixed.contains("(x.due||0)<=Date.now()"));
        assertTrue(fixed.contains("L.good")); // Keep the original 记住了 label.
        assertTrue(fixed.contains("hwfee-review-layout"));
        assertFalse(fixed.contains("location.reload()"));
        java.nio.file.Path fixture = java.nio.file.Path.of("build/reports/listening-library-fixture.html");
        java.nio.file.Files.createDirectories(fixture.getParent());
        java.nio.file.Files.writeString(fixture, fixed);
    }

    @Test public void v3PlayerFixtureUsesPreviewGeometryAndKeepsNativeHooks() throws Exception {
        String template = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/assets/public/listen/player.template.html"));
        String data = "{\"id\":\"course\",\"dir\":\"/lessons/course\",\"ui\":\"zh\","
                + "\"title\":\"A cosy day at home in the UK\",\"podcast\":\"English with Evie\","
                + "\"duration\":30,\"audio\":\"audio/episode.mp4\",\"source_lang\":\"en\",\"target_lang\":\"zh\",\"notes\":[],"
                + "\"segments\":[{\"n\":1,\"from\":0,\"to\":2,\"start\":0,\"end\":30,\"rate\":120}],"
                + "\"sentences\":[{\"n\":1,\"a\":0,\"b\":10,\"s\":\"I popped into the kitchen to make a proper cup of tea.\",\"t\":\"我去厨房泡了杯茶。\",\"w\":[0]},"
                + "{\"n\":2,\"a\":10,\"b\":20,\"s\":\"It turns out the kettle had boiled dry ages ago.\",\"t\":\"结果水壶早就烧干了。\",\"w\":[10]}]}";
        String fixed = LessonServer.injectPlayerFixes(template.replace("__DATA__", data).replace("__TITLE__", "V3 Player"));
        fixed = LessonServer.injectActivityFixes(LessonServer.injectPlayerIdentity(LessonServer.injectNativeAudioHooks(fixed)));
        assertTrue(fixed.contains(".top #bHome"));
        assertTrue(fixed.contains(".ln.cur .s{font-size:25px"));
        assertTrue(fixed.contains("grid-template-columns:minmax(0,1fr) auto auto auto minmax(0,1fr)"));
        assertTrue(fixed.contains("window.__hwfeeNativeRange"));
        fixed = fixed.replace("</body>", "<script src=\"/listen/player-shim.js\"></script>"
                + "<script src=\"/listen/player-v3.js\"></script></body>");
        java.nio.file.Path fixture = java.nio.file.Path.of("build/reports/listening-player-fixture.html");
        java.nio.file.Files.writeString(fixture, fixed);
    }

    private static int count(String text, String needle) {
        int total = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) total++;
        return total;
    }

@Test public void injectPlayerFixesMatchesSequentialReplaceChainByteForByteAcrossVariants() throws Exception {
        String[] templates = loadPlayerTemplates();
        String data = "{\"id\":\"t\",\"title\":\"Variant\",\"sentences\":[{\"n\":1,\"a\":0,\"b\":3,\"s\":\"hi\",\"t\":\"你好\"}]}";
        for (String rawTemplate : templates) {
            String base = rawTemplate.replace("__DATA__", data).replace("__TITLE__", "Variant");
            String[] variants = {
                    base,
                    base.replace("</head>", ""),
                    base.replace("</body>", ""),
                    base.replace("function center(){", "function center(){\nif(window.__hwfeeFitLyrics){window.__hwfeeFitLyrics();return;}"),
                    base + "function center(){if((st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}" +
                        "var H=$(\"stage\").clientHeight,y=H*0.44-(el.offsetTop+el.offsetHeight/2);" +
                        "if(st.cur+1>=g.to&&st.step===1){markStep(2);setStep(2,false);playSentence(g.from);return;}function center(){"
            };
            for (String variant : variants) {
                assertEquals(referencePlayerFixes(variant), LessonServer.injectPlayerFixes(variant));
            }
        }

        // Adversarial overlap-heavy inputs targeting the exact markers and their boundary substrings.
        String[] toks = {
                "function center(){", "if(window.__hwfeeFitLyrics){window.__hwfeeFitLyrics();return;}",
                "if(window.__hwfeeFitLyrics)", "function cent", "er(){",
                "if((st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}",
                "if(st.cur+1>=g.to&&(st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}",
                "var H=$(\"stage\").clientHeight,y=H*0.44-(el.offsetTop+el.offsetHeight/2);",
                "if(st.cur+1>=g.to&&st.step===1){markStep(2);setStep(2,false);playSentence(g.from);return;}",
                "if(st.cur+1>=g.to&&st.step===1){", "markStep(2)", "save();", "</head>", "<head>"
        };
        java.util.Random rnd = new java.util.Random(99L);
        for (int trial = 0; trial < 5000; trial++) {
            StringBuilder sb = new StringBuilder();
            if (rnd.nextBoolean()) sb.append("<html><head></head><body>");
            int n = 3 + rnd.nextInt(25);
            for (int j = 0; j < n; j++) {
                String t = toks[rnd.nextInt(toks.length)];
                if (rnd.nextInt(3) == 0) {
                    // Partial prefix to trigger boundary straddles
                    sb.append(t, 0, 1 + rnd.nextInt(Math.max(1, t.length() - 1)));
                } else {
                    sb.append(t);
                }
                if (rnd.nextInt(3) == 0) sb.append(' ');
            }
            if (rnd.nextBoolean()) sb.append("</body></html>");
            assertEquals("adversarial trial " + trial, referencePlayerFixes(sb.toString()), LessonServer.injectPlayerFixes(sb.toString()));
        }
    }

    private static String referencePlayerFixes(String html) throws Exception {
        java.lang.reflect.Method m = LessonServer.class.getDeclaredMethod("injectPlayerHeadFixes", String.class);
        m.setAccessible(true);
        html = (String) m.invoke(null, html);
        if (!html.contains("if(window.__hwfeeFitLyrics)")) {
            html = html.replace("function center(){", "function center(){if(window.__hwfeeFitLyrics){window.__hwfeeFitLyrics();return;}");
        }
        return html.replace("if((st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}",
                        "if(st.cur+1>=g.to&&(st.steps[g.n]||0)<2){markStep(2);save();renderSteps();}")
                .replace("var H=$(\"stage\").clientHeight,y=H*0.44-(el.offsetTop+el.offsetHeight/2);",
                        "var stage=$(\"stage\"),H=stage.clientHeight;"
                        + "stage.style.setProperty('--hwfee-line-height',Math.max(80,H-24)+'px');"
                        + "stage.classList.toggle('hwfee-tall',el.offsetHeight>H*.7);"
                        + "var y=H*.5-(el.offsetTop+el.offsetHeight/2);")
                .replace("if(st.cur+1>=g.to&&st.step===1){markStep(2);setStep(2,false);playSentence(g.from);return;}",
                        "if(st.cur+1>=g.to&&st.step===1){if((st.steps[g.n]||0)<2){playSentence(st.cur);return;}"
                        + "setStep(2,false);playSentence(g.from);return;}");
    }

    @Test public void injectNativeAudioHooksMatchesSequentialReplaceChainByteForByte() throws Exception {
        for (String rawTemplate : loadPlayerTemplates()) {
            assertEquals(referenceNativeAudio(rawTemplate), LessonServer.injectNativeAudioHooks(rawTemplate));
            // Template with injected-like snippets embedded in script strings
            String packed = rawTemplate + "\n<script>var s=\"function save(){if(k>=0)goSeg(k);renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();}\";</script>";
            assertEquals(referenceNativeAudio(packed), LessonServer.injectNativeAudioHooks(packed));
        }
        String[] toks = {
                "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();",
                "function save(){", "function save(){if(window.__hwfeeReviewPlayback)return;",
                "var sv=JSON.parse(localStorage.getItem(KEY)||\"null\")",
                "if(t<s.a-0.6||t>s.b+0.6)", "else if(t>=s.b-0.03){",
                "if(t<s.a-0.05||t>=s.b-0.08)au.currentTime=s.a;",
                "$(\"bLoop\").classList.toggle(\"on\",loop);",
                "else if(e.key===\"r\"||e.key===\"R\"){loop=!loop;renderCtl();}",
                "function next(){", "if(k>=0)goSeg(k);", "function ", "renderTop();", "{", "}", "if("
        };
        java.util.Random rnd = new java.util.Random(777L);
        for (int trial = 0; trial < 5000; trial++) {
            StringBuilder sb = new StringBuilder();
            int n = 4 + rnd.nextInt(24);
            for (int j = 0; j < n; j++) {
                String t = toks[rnd.nextInt(toks.length)];
                if (rnd.nextInt(3) == 0) sb.append(t, 0, 1 + rnd.nextInt(Math.max(1, t.length() - 1)));
                else sb.append(t);
            }
            assertEquals("native trial " + trial, referenceNativeAudio(sb.toString()), LessonServer.injectNativeAudioHooks(sb.toString()));
        }
    }

    static String referenceNativeAudio(String html) {
        String marker = "renderTop();renderSteps();renderStage();renderTicks();renderSide();renderCtl();renderTime();";
        String hooks = "window.__hwfeeNativeTick=function(){cancelAnimationFrame(raf);var before=st.cur;tick();if(before!==st.cur)tick();};"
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
        return html.replace(marker, hooks + marker)
                .replace("function save(){", "function save(){if(window.__hwfeeReviewPlayback)return;")
                .replace("var sv=JSON.parse(localStorage.getItem(KEY)||\"null\")",
                        "var sv=window.__hwfeeReviewPlayback?null:JSON.parse(localStorage.getItem(KEY)||\"null\")")
                .replace("if(t<s.a-0.6||t>s.b+0.6)", "if((t<s.a-0.6||t>s.b+0.6)&&!(st.step===1&&t>=s.b-0.03))")
                .replace("else if(t>=s.b-0.03){", "else if(t>=s.b-0.03&&(!au.hwfeeBoundedPlayback||au.paused)){")
                .replace("if(t<s.a-0.05||t>=s.b-0.08)au.currentTime=s.a;",
                        "if(!au.hwfeeSleepActive&&(t<s.a-0.05||t>=s.b-0.08))au.currentTime=s.a;")
                .replace("$(\"bLoop\").classList.toggle(\"on\",loop);",
                        "$(\"bLoop\").classList.toggle(\"on\",loop&&!au.hwfeeSleepActive);$(\"bLoop\").disabled=!!au.hwfeeSleepActive;")
                .replace("else if(e.key===\"r\"||e.key===\"R\"){loop=!loop;renderCtl();}",
                        "else if(e.key===\"r\"||e.key===\"R\"){if(!au.hwfeeSleepActive){loop=!loop;renderCtl();}}")
                .replace("function next(){", "function next(){if(au.hwfeeSleepActive){if(st.cur+1<S.length)playSentence(st.cur+1);return;}")
                .replace("if(k>=0)goSeg(k);", "if(k>=0&&k!==st.seg)goSeg(k);");
    }

    private static String[] loadPlayerTemplates() throws Exception {
        java.util.List<String> list = new java.util.ArrayList<>();
        for (String path : new String[]{
                "src/main/assets/public/listen/player.template.html",
                "../../web/listen/player.template.html",
                "../../listening/cherina-pod/scripts/templates/player.html"}) {
            java.nio.file.Path p = java.nio.file.Path.of(path);
            if (java.nio.file.Files.isRegularFile(p)) list.add(java.nio.file.Files.readString(p));
        }
        assertTrue("expected at least one player template fixture", !list.isEmpty());
        return list.toArray(new String[0]);
    }
}
