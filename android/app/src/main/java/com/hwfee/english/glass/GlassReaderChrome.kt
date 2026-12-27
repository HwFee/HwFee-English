package com.hwfee.english.glass

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.NavigationGlassMaterial
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.ui.GlasmioIconButton

private fun readerPhosphor(vararg paths: String) = ImageVector.Builder(
    name = "readerChrome", defaultWidth = 24.dp, defaultHeight = 24.dp,
    viewportWidth = 256f, viewportHeight = 256f)
    .apply { for (d in paths) addPath(pathData = addPathNodes(d), fill = SolidColor(Color.Black)) }
    .build()

private val backIcon = readerPhosphor(
    "M165.66,202.34a8,8,0,0,1-11.32,11.32l-80-80a8,8,0,0,1,0-11.32l80-80a8,8,0,0,1,11.32,11.32L91.31,128Z")
private val minusIcon = readerPhosphor(
    "M224,128a8,8,0,0,1-8,8H40a8,8,0,0,1,0-16H216A8,8,0,0,1,224,128Z")
private val textAaIcon = readerPhosphor(
    "M87.24,52.59a8,8,0,0,0-14.48,0l-64,136a8,8,0,1,0,14.48,6.81L39.9,160h80.2l16.66,35.4a8,8,0,1,0,14.48-6.81ZM47.43,144,80,74.79,112.57,144ZM200,96c-12.76,0-22.73,3.47-29.63,10.32a8,8,0,0,0,11.26,11.36c3.8-3.77,10-5.68,18.37-5.68,13.23,0,24,9,24,20v3.22A42.76,42.76,0,0,0,200,128c-22.06,0-40,16.15-40,36s17.94,36,40,36a42.73,42.73,0,0,0,24-7.25,8,8,0,0,0,16-.75V132C240,112.15,222.06,96,200,96Zm0,88c-13.23,0-24-9-24-20s10.77-20,24-20,24,9,24,20S213.23,184,200,184Z")
private val plusIcon = readerPhosphor(
    "M224,128a8,8,0,0,1-8,8H136v80a8,8,0,0,1-16,0V136H40a8,8,0,0,1,0-16h80V40a8,8,0,0,1,16,0v80h80A8,8,0,0,1,224,128Z")

/**
 * Reader top chrome (back button + font-size capsule) rendered as Glasmio liquid glass.
 * Hosted inside GlassHost's TopCenter statusBarsPadding() slot via GlasmioBackdropProvider.
 */
@Composable
fun GlassReaderChrome(modifier: Modifier = Modifier) {
    val visible = GlassState.readerChromeVisible.value
    val canShrink = GlassState.readerCanShrink.value
    val canGrow = GlassState.readerCanGrow.value
    val progress by animateFloatAsState(
        if (visible) 1f else 0f,
        tween(260, easing = CubicBezierEasing(.22f, .8f, .24f, 1f)),
        label = "readerChrome")
    if (!visible && progress <= 0.001f) return

    val backdrop: Backdrop = LocalGlassBackdrop.current

    val dark = isSystemInDarkTheme()
    val ink = if (dark) Color(0xFFF2F2F7) else Color(0xFF1C1C1E)
    val secondaryInk = if (dark) Color(0xFF98989D) else Color(0xFF6E6E73)

    Box(
        modifier.fillMaxWidth()
            .padding(top = 10.dp, start = 12.dp, end = 12.dp)
            .graphicsLayer {
                translationY = -66.dp.toPx() * (1f - progress)
                alpha = progress
            }) {
        GlasmioIconButton(
            onClick = { GlassState.plugin?.onReaderChromeAction("back") },
            modifier = Modifier.align(Alignment.TopStart).size(44.dp),
            backdrop = backdrop,
            enabled = visible,
            size = 44.dp) {
            Image(
                imageVector = backIcon,
                contentDescription = "回到近几篇",
                modifier = Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(ink))
        }

        GlassSurface(
            modifier = Modifier.align(Alignment.TopEnd).height(44.dp),
            backdrop = backdrop,
            shape = Capsule(),
            material = NavigationGlassMaterial.RegularSmall) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.semantics(mergeDescendants = false) { contentDescription = "字号" }) {
                ReaderSizeButton(
                    enabled = visible && canShrink,
                    dimmed = !canShrink,
                    label = "缩小字号",
                    icon = minusIcon,
                    tint = ink,
                    onClick = { GlassState.plugin?.onReaderChromeAction("smaller") })
                Box(
                    modifier = Modifier.width(28.dp),
                    contentAlignment = Alignment.Center) {
                    Image(
                        imageVector = textAaIcon,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        colorFilter = ColorFilter.tint(secondaryInk))
                }
                ReaderSizeButton(
                    enabled = visible && canGrow,
                    dimmed = !canGrow,
                    label = "放大字号",
                    icon = plusIcon,
                    tint = ink,
                    onClick = { GlassState.plugin?.onReaderChromeAction("larger") })
            }
        }
    }
}

@Composable
private fun ReaderSizeButton(
    enabled: Boolean,
    dimmed: Boolean,
    label: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .graphicsLayer { alpha = if (dimmed) 0.35f else 1f }
            .semantics { contentDescription = label; role = Role.Button }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Image(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            colorFilter = ColorFilter.tint(tint))
    }
}
