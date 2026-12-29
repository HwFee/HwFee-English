package com.hwfee.english.glass

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.NavigationGlassMaterial

private val toastCheckIcon = phosphor(
    "M232.49,80.49l-128,128a12,12,0,0,1-17,0l-56-56a12,12,0,1,1,17-17L96,183,215.51,63.51a12,12,0,0,1,17,17Z")
private val toastErrorIcon = phosphor(
    "M148,200a20,20,0,1,1-20-20A20,20,0,0,1,148,200Zm-20-40a12,12,0,0,0,12-12V48a12,12,0,0,0-24,0V148A12,12,0,0,0,128,160Z")
private val toastInfoIcon = phosphor(
    "M108,84a16,16,0,1,1,16,16A16,16,0,0,1,108,84Zm128,44A108,108,0,1,1,128,20,108.12,108.12,0,0,1,236,128Zm-24,0a84,84,0,1,0-84,84A84.09,84.09,0,0,0,212,128Zm-72,36.68V132a20,20,0,0,0-20-20,12,12,0,0,0-4,23.32V168a20,20,0,0,0,20,20,12,12,0,0,0,4-23.32Z")

/**
 * Dynamic-Island style toast rendered in native liquid glass. Top-center within
 * the left/right chrome margins so it never overlaps Back or Import/Refresh.
 */
@Composable
fun GlassToast(modifier: Modifier = Modifier) {
    val progress = animateFloatAsState(
        if (GlassToastState.state.value.visible) 1f else 0f,
        animationSpec = if (GlassToastState.state.value.visible) spring(dampingRatio = 0.78f, stiffness = 420f) else tween(180),
        label = "glassToast")
    // Derived boolean only flips twice per transition; animation frames never recompose text/glass.
    val mounted by remember { derivedStateOf { GlassToastState.state.value.visible || progress.value > 0.001f } }
    if (!mounted) return
    val snap = GlassToastState.state.value

    val backdrop = LocalGlassBackdrop.current
    val dark = GlassState.isDark.value
    val fontFamily = GlassState.fontFamily.value
    val ink = if (dark) Color(0xFFF5F5F7) else Color(0xFF1D1D1F)
    val secondaryInk = if (dark) Color(0xFF98989D) else Color(0xFF6E6E73)
    val accent = if (dark) Color(0xFF2997FF) else Color(0xFF0071E3)

    Box(
        modifier = modifier.fillMaxWidth().padding(top = 10.dp, start = 64.dp, end = 64.dp),
        contentAlignment = Alignment.TopCenter) {
        GlassSurface(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .defaultMinSize(minHeight = 44.dp)
                .graphicsLayer {
                    val p = progress.value
                    translationY = -20.dp.toPx() * (1f - p)
                    val s = 0.86f + 0.14f * p
                    scaleX = s
                    scaleY = s
                    alpha = p.coerceIn(0f, 1f)
                },
            backdrop = backdrop,
            shape = Capsule(),
            material = NavigationGlassMaterial.RegularMedium) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ToastBadge(kind = snap.kind, dark = dark, ink = ink, accent = accent)
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    BasicText(
                        text = snap.message,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = fontFamily))
                    if (snap.detail.isNotBlank()) {
                        BasicText(
                            text = snap.detail,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = secondaryInk, fontSize = 12.sp, fontFamily = fontFamily))
                    }
                }
                if (snap.hasUndo) {
                    BasicText(
                        text = "撤销",
                        style = TextStyle(color = accent, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = fontFamily),
                        modifier = Modifier
                            .padding(vertical = 6.dp)
                            .clickable(enabled = snap.visible, role = Role.Button) { GlassState.plugin?.onToastAction("undo") })
                }
            }
        }
    }
}

@Composable
private fun ToastBadge(kind: String, dark: Boolean, ink: Color, accent: Color) {
    when (kind) {
        "success" -> {
            Box(
                modifier = Modifier.size(24.dp)
                    .clip(CircleShape)
                    .background(if (dark) Color(0xFF30D158) else Color(0xFF34C759)),
                contentAlignment = Alignment.Center) {
                Image(toastCheckIcon, contentDescription = null, modifier = Modifier.size(13.dp),
                    colorFilter = ColorFilter.tint(Color.White))
            }
        }
        "error" -> {
            Box(
                modifier = Modifier.size(24.dp).clip(CircleShape).background(Color(0xFFFF6B00)),
                contentAlignment = Alignment.Center) {
                Image(toastErrorIcon, contentDescription = null, modifier = Modifier.size(13.dp),
                    colorFilter = ColorFilter.tint(Color.White))
            }
        }
        "progress" -> {
            val transition = rememberInfiniteTransition(label = "toastProgress")
            val angle by transition.animateFloat(
                initialValue = 0f, targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(850, easing = LinearEasing), RepeatMode.Restart),
                label = "toastSpin")
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val stroke = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                    drawCircle(color = accent.copy(alpha = 0.22f), style = stroke)
                    drawArc(
                        color = accent,
                        startAngle = angle - 90f,
                        sweepAngle = 95f,
                        useCenter = false,
                        style = stroke)
                }
            }
        }
        else -> {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Image(toastInfoIcon, contentDescription = null, modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(ink))
            }
        }
    }
}
