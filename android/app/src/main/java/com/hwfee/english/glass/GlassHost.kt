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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import com.hwfee.english.Appearance
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider
import kotlinx.coroutines.delay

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
            GlasmioTheme(
                isDark = GlassState.isDark.value,
                appearance = GlassAppearance(liquidGlassEnabled = true, adaptiveColorScheme = true),
            ) {
                GlasmioIconProvider(resolver = hwfeeIconResolver) {
                    // Both the top action and the bottom switcher read this one animation.
                    val hidden = GlassState.hidden.value
                    val collapse by animateFloatAsState(
                        if (hidden) 1f else 0f,
                        tween(260, easing = CubicBezierEasing(.22f, .8f, .24f, 1f)),
                        label = "chrome",
                        finishedListener = { GlassState.chromeSettled(it == 1f) })
                    // A quick back can reverse the target before an animation frame starts.
                    SideEffect {
                        if (collapse == (if (hidden) 1f else 0f)) GlassState.chromeSettled(hidden)
                    }
                    // Under heavy load or software GPU, ensure setState({hidden}) never hangs past 2s.
                    LaunchedEffect(hidden) {
                        delay(350L)
                        GlassState.chromeSettled(hidden)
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
                                GlassMiniPlayer(collapse)
                                GlassTabBar(collapse)
                            }
                            Box(Modifier.fillMaxWidth().align(Alignment.TopCenter).statusBarsPadding()) {
                                GlassAction(collapse)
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
