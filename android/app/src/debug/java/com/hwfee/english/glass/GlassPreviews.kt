package com.hwfee.english.glass

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.icons.GlasmioIconProvider

@Composable
private fun PreviewSurface(chrome: @Composable BoxScope.() -> Unit) {
    val dark = isSystemInDarkTheme()
    GlasmioTheme(
        isDark = dark,
        appearance = GlassAppearance(liquidGlassEnabled = true, adaptiveColorScheme = true),
    ) {
        GlasmioIconProvider(resolver = hwfeeIconResolver) {
            GlasmioBackdropHost(
                sampledContentClipped = true,
                modifier = Modifier.fillMaxSize(),
                sampledContent = {
                    Column(Modifier.fillMaxSize()
                        .background(if (dark) Color.Black else Color(0xFFF5F5F7))
                        .padding(24.dp)) {
                        repeat(4) {
                            BasicText("HwFee English · ${it + 1}",
                                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                style = TextStyle(color = if (dark) Color.White else Color.Black, fontSize = 18.sp))
                        }
                    }
                },
                overlayContent = { chrome() },
            )
        }
    }
}

@Preview(name = "Glass tabs · light", widthDp = 390, heightDp = 220)
@Preview(name = "Glass tabs · dark", widthDp = 390, heightDp = 220,
    uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun GlassTabBarPreview() {
    PreviewSurface {
        Box(Modifier.fillMaxWidth().align(Alignment.BottomCenter)) { GlassTabBar(collapse = { 0f }) }
    }
}

@Preview(name = "Glass action · light", widthDp = 390, heightDp = 160)
@Preview(name = "Glass action · dark", widthDp = 390, heightDp = 160,
    uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun GlassActionPreview() {
    PreviewSurface {
        Box(Modifier.fillMaxWidth().align(Alignment.TopCenter).statusBarsPadding()) {
            GlassAction(collapse = { 0f })
        }
    }
}
