package com.hwfee.english.glass

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.ui.GlasmioIconButton

private val importIcon = phosphor("M224,144v64a8,8,0,0,1-8,8H40a8,8,0,0,1-8-8V144a8,8,0,0,1,16,0v56H208V144a8,8,0,0,1,16,0Zm-101.66,5.66a8,8,0,0,0,11.32,0l40-40a8,8,0,0,0-11.32-11.32L136,124.69V32a8,8,0,0,0-16,0v92.69L93.66,98.34a8,8,0,0,0-11.32,11.32Z")
// Lucide refresh-cw (MIT), 24x24 viewport with 2dp rounded stroke.
private val refreshIcon: ImageVector by lazy {
    val stroke = SolidColor(Color.Black)
    ImageVector.Builder(
        name = "lucide.refresh-cw",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        listOf(
            "M3 12a9 9 0 0 1 9-9a9.75 9.75 0 0 1 6.74 2.74L21 8",
            "M21 3v5h-5",
            "M21 12a9 9 0 0 1-9 9a9.75 9.75 0 0 1-6.74-2.74L3 16",
            "M8 16H3v5",
        ).forEach { d ->
            addPath(
                pathData = addPathNodes(d),
                stroke = stroke,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()
}

/** Native actions share the tab bar's clock, including interrupted transitions. */
@Composable
fun GlassAction(collapse: () -> Float) {
    val collapsed by remember(collapse) { derivedStateOf { collapse() >= 0.999f } }
    val tab = GlassState.selected.intValue
    if (tab > 1 || collapsed) return
    val refresh = tab == 1
    val busy = if (refresh) GlassState.refreshBusy.value else GlassState.importBusy.value
    val dark = GlassState.isDark.value
    val color = if (busy) {
        if (dark) Color(0xFF2997FF) else Color(0xFF0071E3)
    } else if (dark) Color(0xFFF5F5F7) else Color(0xFF1D1D1F)
    val label = if (refresh) "刷新今天的一篇" else "导入课程"
    val rotationState = if (busy && refresh) {
        val transition = rememberInfiniteTransition(label = "refresh")
        transition.animateFloat(0f, 360f,
            infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Restart), label = "spin")
    } else null
    Box(Modifier.fillMaxWidth().padding(top = 10.dp, end = 12.dp), contentAlignment = Alignment.TopEnd) {
        // GlassSurface inside GlasmioIconButton owns clickable(role = Button) without
        // onClickLabel, so expose the accessible label on a merged parent node.
        Box(
            Modifier.size(44.dp)
                .graphicsLayer {
                    val c = collapse()
                    translationY = -66.dp.toPx() * c
                    alpha = 1f - c
                }
                .semantics(mergeDescendants = true) { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            GlasmioIconButton(
                onClick = { if (collapse() < 0.01f) GlassState.plugin?.onAction() },
                backdrop = io.github.neoruaa.glasmio.glass.LocalGlassBackdrop.current,
                enabled = !busy,
                size = 44.dp,
            ) {
                Image(if (refresh) refreshIcon else importIcon,
                    contentDescription = null,
                    modifier = Modifier.size(21.dp).graphicsLayer {
                        rotationZ = rotationState?.value ?: 0f
                    },
                    colorFilter = ColorFilter.tint(color))
            }
        }
    }
}
