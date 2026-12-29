package com.hwfee.english.glass

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import com.hwfee.english.Appearance
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Reparents the WebView into a ComposeView whose backdrop the tab bar samples. */
object GlassHost {
    @JvmStatic
    fun installGlassHost(activity: Activity, webView: WebView) {
        GlassState.hostInstalled = false
        GlassState.updateDark(Appearance.isDark(activity, Appearance.getMode(activity)))
        val parent = webView.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(webView)
        parent.removeView(webView)
        // Keep the WebView's drawing in a hardware RenderNode so its GPU functor
        // survives the backdrop's graphicsLayer recording (software capture drops
        // composited content — backdrop-filter, fixed elements, DOM scroll).
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        val host = ComposeView(activity)
        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
            GlassState.updateNavigationInset(
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom)
            insets
        }
        host.setContent {
            val appearance = remember { GlassAppearance(liquidGlassEnabled = true, adaptiveColorScheme = true) }
            val chromeSpec = remember { tween<Float>(260, easing = CubicBezierEasing(.22f, .8f, .24f, 1f)) }
            GlasmioTheme(
                isDark = GlassState.isDark.value,
                appearance = appearance,
            ) {
                GlasmioIconProvider(resolver = hwfeeIconResolver) {
                    // Both the top action and the bottom switcher read this state in graphicsLayer,
                    // keeping per-frame collapse updates out of composition. snapshotFlow drives the
                    // Animatable from a coroutine so toggling `hidden` never recomposes the host tree.
                    val collapseAnim = remember {
                        Animatable(if (GlassState.hidden.value) 1f else 0f)
                    }
                    LaunchedEffect(collapseAnim) {
                        var animationJob: Job? = null
                        var fallbackJob: Job? = null
                        snapshotFlow { GlassState.hidden.value to GlassState.hiddenSeq.intValue }.collect { (targetHidden, _) ->
                            val target = if (targetHidden) 1f else 0f
                            animationJob?.cancel()
                            fallbackJob?.cancel()
                            if (collapseAnim.value == target) {
                                GlassState.chromeSettled(targetHidden)
                            } else {
                                animationJob = this@LaunchedEffect.launch {
                                    collapseAnim.animateTo(target, chromeSpec)
                                    fallbackJob?.cancel()
                                    GlassState.chromeSettled(targetHidden)
                                }
                                // Safety net under heavy load or software GPU.
                                fallbackJob = this@LaunchedEffect.launch {
                                    delay(350L)
                                    GlassState.chromeSettled(targetHidden)
                                }
                            }
                        }
                    }
                    GlasmioBackdropHost(
                        sampledContentClipped = true,
                        modifier = Modifier.fillMaxSize(),
                        sampledContent = {
                            AndroidView(
                                factory = { webView },
                                // Lay the WebView out below the status bar instead of relying on
                                // env(safe-area-inset-top), which collapses to 0 when the view's
                                // own insets go missing (cold launch in night mode).
                                modifier = Modifier.fillMaxSize().statusBarsPadding()
                            )
                        },
                        overlayContent = {
                            Box(
                                modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                GlassMiniPlayer(collapse = { collapseAnim.value })
                                GlassTabBar(collapse = { collapseAnim.value })
                            }
                            Box(Modifier.fillMaxWidth().align(Alignment.TopCenter).statusBarsPadding()) {
                                GlassAction(collapse = { collapseAnim.value })
                                // SLOT: READER_CHROME
                                GlassReaderChrome()
                                GlassToast()
                            }
                        }
                    )
                }
            }
        }
        parent.addView(host, index, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        GlassState.hostInstalled = true
        host.doOnAttach { ViewCompat.requestApplyInsets(it) }
        GlassState.plugin?.onMetricsChanged()
    }
}
