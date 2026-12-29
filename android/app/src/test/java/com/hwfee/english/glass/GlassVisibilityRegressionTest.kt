package com.hwfee.english.glass

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@Implements(className = "androidx.compose.ui.graphics.AndroidPath")
class GlassVisibilityConvexPathShadow {
    @Implementation protected fun isConvex(): Boolean = true
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [GlassVisibilityConvexPathShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassVisibilityRegressionTest {
    private val controllers = mutableListOf<ActivityController<ComponentActivity>>()

    @After fun tearDown() {
        controllers.forEach {
            runCatching {
                val content = it.get().findViewById<android.view.ViewGroup>(android.R.id.content)
                for (i in 0 until content.childCount) {
                    val child = content.getChildAt(i)
                    if (child is android.view.ViewGroup) {
                        for (j in 0 until child.childCount) {
                            (child.getChildAt(j) as? ComposeView)?.disposeComposition()
                        }
                    }
                }
                it.pause().stop().destroy()
            }
        }
        controllers.clear()
        GlassToastState.reset()
        GlassMiniPlayerState.reset()
        GlassState.readerChromeVisible.value = false
        GlassState.hidden.value = false
        GlassState.hiddenSeq.intValue = 0
        // Drain pending AndroidUiDispatcher/Choreographer callbacks before Robolectric resets the looper.
        val looper = shadowOf(android.os.Looper.getMainLooper())
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        looper.idleFor(32, TimeUnit.MILLISECONDS)
        looper.idle()
    }

    private fun mount(content: @Composable () -> Unit): Pair<View, View> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        controllers.add(controller)
        val activity = controller.setup().get()
        val root = android.widget.FrameLayout(activity)
        activity.setContentView(root)
        val composeView = ComposeView(activity)
        root.addView(composeView)
        composeView.setContent(content)
        advance(100)
        return root to findComposeView(root)!!
    }

    private fun findComposeView(view: View): View? {
        if (view.javaClass.methods.any { it.name == "getSemanticsOwner" }) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findComposeView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun advance(ms: Long, stepMs: Long = 16L) {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        var remaining = ms
        while (remaining > 0) {
            val step = minOf(stepMs, remaining)
            looper.idleFor(step, TimeUnit.MILLISECONDS)
            remaining -= step
        }
        looper.idle()
    }

    private fun drawFrame(root: View) {
        val w = root.width.coerceAtLeast(1)
        val h = root.height.coerceAtLeast(1)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            root.draw(android.graphics.Canvas(bmp))
        } finally {
            bmp.recycle()
        }
    }

    private fun wrapOverlay(content: @Composable () -> Unit): @Composable () -> Unit = {
        GlasmioTheme(isDark = false, appearance = GlassAppearance(liquidGlassEnabled = true, adaptiveColorScheme = true)) {
            GlasmioIconProvider(resolver = hwfeeIconResolver) {
                GlasmioBackdropHost(
                    sampledContentClipped = true,
                    modifier = Modifier.fillMaxSize(),
                    sampledContent = { Box(Modifier.fillMaxSize().background(ComposeColor(0xFFE5E5EA))) },
                    overlayContent = { content() },
                )
            }
        }
    }

    private fun nodes(acv: View): List<SemanticsNode> {
        val owner = acv.javaClass.methods.first { it.name == "getSemanticsOwner" }.invoke(acv) as SemanticsOwner
        val out = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { out.add(n); n.children.forEach { walk(it) } }
        walk(owner.unmergedRootSemanticsNode)
        return out
    }

    private fun descriptions(acv: View): List<String> =
        nodes(acv).mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }

    private fun hasLabel(acv: View, label: String) = descriptions(acv).any { it.contains(label) }

    @Test fun miniPlayerMountsOnVisibleTransitionPositionsAboveTabBarAndUnmountsCompletelyOnHide() {
        GlassMiniPlayerState.state.value = MiniPlayerSnapshot()
        val collapse = mutableFloatStateOf(0f)
        val (root, acv) = mount(wrapOverlay {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                GlassMiniPlayer(collapse = { collapse.floatValue })
                GlassTabBar(collapse = { collapse.floatValue })
            }
        })

        assertFalse(hasLabel(acv, "收起并暂停"))

        GlassMiniPlayerState.state.value = MiniPlayerSnapshot(
            visible = true, title = "Regression Lesson", subtitle = "第 2 段", playing = false, progress = 0.5f)
        advance(1000)
        drawFrame(root)

        val all = nodes(acv)
        val descs = descriptions(acv)
        assertTrue("Expected 播放 in $descs (labels=${labelsSummary(acv)})", hasLabel(acv, "播放"))
        assertTrue(hasLabel(acv, "收起并暂停"))
        val playNode = all.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() == "播放" }
        assertTrue(playNode.boundsInRoot.width > 0f && playNode.boundsInRoot.height > 0f)
        assertTrue(hasText(acv, "Regression Lesson"))

        GlassMiniPlayerState.state.value = MiniPlayerSnapshot()
        advance(1000)
        assertFalse(hasLabel(acv, "收起并暂停"))
        assertFalse(hasLabel(acv, "播放"))
        assertFalse(hasText(acv, "Regression Lesson"))
    }

    @Test fun toastAndReaderChromeUnmountAfterHideAndComposeOnFirstFrameWhenVisible() {
        val (root, acv) = mount(wrapOverlay {
            Box(Modifier.fillMaxSize()) {
                GlassToast()
                GlassReaderChrome()
            }
        })
        assertFalse(hasText(acv, "永不挂载消息"))

        GlassToastState.state.value = ToastSnapshot(visible = true, message = "瞬时可见消息")
        advance(0)
        assertTrue(hasText(acv, "瞬时可见消息"))

        GlassToastState.state.value = GlassToastState.state.value.copy(visible = false)
        advance(1500)
        assertFalse(hasText(acv, "瞬时可见消息"))

        GlassState.readerChromeVisible.value = true
        advance(0)
        assertTrue(hasLabel(acv, "回到近几篇"))
        assertTrue(hasLabel(acv, "放大字号"))

        GlassState.readerChromeVisible.value = false
        advance(1500)
        assertFalse(hasLabel(acv, "回到近几篇"))
        assertFalse(hasLabel(acv, "放大字号"))
    }

    @Test fun fullCollapseRemovesActionAndMiniPlayerFromSemanticsAndRemountsOnExpand() {
        GlassMiniPlayerState.state.value = MiniPlayerSnapshot(visible = true, title = "Collapsed", playing = true)
        GlassState.selected.intValue = 0
        val collapse = mutableFloatStateOf(0f)
        val (_, acv) = mount(wrapOverlay {
            Box(Modifier.fillMaxSize()) {
                GlassAction(collapse = { collapse.floatValue })
                GlassMiniPlayer(collapse = { collapse.floatValue })
            }
        })
        advance(500)
        assertTrue("Expected 导入课程 in ${descriptions(acv)}", hasLabel(acv, "导入课程"))
        assertTrue("Expected 暂停 in ${descriptions(acv)}", hasLabel(acv, "暂停"))

        collapse.floatValue = 1f
        advance(32)
        assertFalse("Expected no 导入课程 at collapse=1, got ${descriptions(acv)}", hasLabel(acv, "导入课程"))
        assertFalse(hasLabel(acv, "暂停"))
        assertFalse(hasLabel(acv, "收起并暂停"))

        collapse.floatValue = 0f
        advance(32)
        assertTrue(hasLabel(acv, "导入课程"))
        assertTrue(hasLabel(acv, "暂停"))
    }

    @Test fun snapshotFlowOnValueAndHiddenSeqEmitsSameFrameRoundTripWherePlainValueDoesNot() {
        val received = mutableListOf<Pair<Boolean, Int>>()
        val plain = mutableListOf<Boolean>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate)
        val job1 = scope.launch {
            kotlinx.coroutines.flow.flowOf(Unit).collect {
                androidx.compose.runtime.snapshotFlow { GlassState.hidden.value to GlassState.hiddenSeq.intValue }
                    .take(2).collect { received.add(it) }
            }
        }
        val job2 = scope.launch {
            androidx.compose.runtime.snapshotFlow { GlassState.hidden.value }.take(2).collect { plain.add(it) }
        }
        GlassState.hidden.value = false
        GlassState.hiddenSeq.intValue = 0
        advance(0)
        // Round-trip in same snapshot application cycle:
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            GlassState.hidden.value = true
            GlassState.hiddenSeq.intValue++
            GlassState.hidden.value = false
            GlassState.hiddenSeq.intValue++
        }
        advance(50)
        assertTrue("snapshotFlow(value to seq) must emit second value after round-trip, got $received", received.size >= 2)
        assertEquals("plain snapshotFlow(hidden.value) dedups same-frame round-trip (demonstrates root cause)", 1, plain.size)
        job1.cancel()
        job2.cancel()
    }

    @Test fun mediaArtworkLoadLocalEnforcesUriContainmentAndSizeCap() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val lessonsDir = java.io.File(context.filesDir, "lessons")
        val lessonDir = java.io.File(lessonsDir, "demo")
        lessonDir.mkdirs()
        val validFile = java.io.File(lessonDir, "cover.png")
        val bmp = android.graphics.Bitmap.createBitmap(1024, 512, android.graphics.Bitmap.Config.ARGB_8888)
        java.io.FileOutputStream(validFile).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val secretFile = java.io.File(context.filesDir, "secret.png")
        java.io.FileOutputStream(secretFile).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val hugeFile = java.io.File(lessonDir, "huge.png")
        java.io.RandomAccessFile(hugeFile, "rw").use { it.setLength(4L * 1024 * 1024 + 1) }

        try {
            val fromHttps = com.hwfee.english.MediaArtwork.loadLocal(context, "https://localhost/lessons/demo/cover.png")
            assertNotNull(fromHttps)
            assertTrue("Expected downsampled width <= 512, got ${fromHttps!!.width}", fromHttps.width <= 512)
            assertNotNull(com.hwfee.english.MediaArtwork.loadLocal(context, "/lessons/demo/cover.png"))

            listOf(
                "",
                "   ",
                "http://localhost/lessons/demo/cover.png",
                "https://evil.com/lessons/demo/cover.png",
                "https://user@localhost/lessons/demo/cover.png",
                "https:///lessons/demo/cover.png",
                "//evil.com/lessons/demo/cover.png",
                "file:///lessons/demo/cover.png",
                "https://localhost/other/demo/cover.png",
                "https://localhost/lessons/../secret.png",
                "/lessons/../secret.png",
                "https://localhost/lessons/demo/huge.png",
            ).forEach { bad ->
                assertNull("Expected rejection for $bad", com.hwfee.english.MediaArtwork.loadLocal(context, bad))
            }
        } finally {
            validFile.delete()
            secretFile.delete()
            hugeFile.delete()
            lessonDir.delete()
            bmp.recycle()
        }
    }

    private fun labelsSummary(acv: View): String = descriptions(acv).toString()

    private fun hasText(acv: View, needle: String): Boolean {
        return nodes(acv).any { n ->
            val list = n.config.getOrNull(SemanticsProperties.Text)
            list?.any { it.text.contains(needle) } == true
        }
    }
}
