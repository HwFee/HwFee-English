// Floating cross-tab mini player — Glasmio 0.1.7 liquid-glass capsule above the dock.
package com.hwfee.english.glass

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hwfee.english.MediaArtwork
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.NavigationGlassMaterial
import io.github.neoruaa.glasmio.glass.render.Backdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Phosphor Icons (MIT, web/icons/PHOSPHOR-LICENSE.txt).
private val playIcon = phosphor(
    "M240,128a15.74,15.74,0,0,1-7.6,13.51L88.32,229.65a16,16,0,0,1-16.2.3A15.86,15.86,0,0,1,64,216.13V39.87a15.86,15.86,0,0,1,8.12-13.82,16,16,0,0,1,16.2.3L232.4,114.49A15.74,15.74,0,0,1,240,128Z")
private val pauseIcon = phosphor(
    "M200,32H163.33a4,4,0,0,0-4,4V220a4,4,0,0,0,4,4H200a4,4,0,0,0,4-4V36A4,4,0,0,0,200,32Zm-108,4H56a4,4,0,0,0-4,4V216a4,4,0,0,0,4,4H92a4,4,0,0,0,4-4V40A4,4,0,0,0,92,36Z")
private val closeIcon = phosphor(
    "M205.66,194.34a8,8,0,0,1-11.32,11.32L128,139.31,61.66,205.66a8,8,0,0,1-11.32-11.32L116.69,128,50.34,61.66A8,8,0,0,1,61.66,50.34L128,116.69l66.34-66.35a8,8,0,0,1,11.32,11.32L139.31,128Z")

@Composable
fun GlassMiniPlayer(collapse: () -> Float, modifier: Modifier = Modifier) {
    // Ignore progress ticks for text/cover/glass composition; progress draws in graphicsLayer only.
    val snap by remember {
        derivedStateOf {
            val s = GlassMiniPlayerState.state.value
            if (s.progress == 0f) s else s.copy(progress = 0f)
        }
    }
    val dark = GlassState.isDark.value
    val fontFamily = GlassState.fontFamily.value
    val revealState = animateFloatAsState(
        if (snap.visible) 1f else 0f,
        tween(260, easing = CubicBezierEasing(.22f, .8f, .24f, 1f)),
        label = "miniPlayerReveal")
    val mounted by remember {
        derivedStateOf { snap.visible || revealState.value > 0.001f }
    }
    val collapsed by remember(collapse) { derivedStateOf { collapse() >= 0.999f } }
    if (!mounted || collapsed) return

    val backdrop: Backdrop = LocalGlassBackdrop.current
    val context = LocalContext.current
    val primaryInk = if (dark) Color(0xFFF5F5F7) else Color(0xFF1D1D1F)
    val secondaryInk = if (dark) Color(0xFF98989D) else Color(0xFF6E6E73)
    val accent = if (dark) Color(0xFF2997FF) else Color(0xFF0071E3)

    val artwork by produceState<ImageBitmap?>(null, snap.artworkPath) {
        value = if (snap.artworkPath.isBlank()) null else withContext(Dispatchers.IO) {
            MediaArtwork.loadLocal(context, snap.artworkPath)?.asImageBitmap()
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp)
            .padding(bottom = 76.dp)) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth().height(54.dp)
                .graphicsLayer {
                    val r = revealState.value
                    val c = collapse()
                    translationY = (36.dp.toPx() * (1f - r)) + (140.dp.toPx() * c)
                    alpha = (r * (1f - c)).coerceIn(0f, 1f)
                },
            backdrop = backdrop,
            shape = Capsule(),
            material = NavigationGlassMaterial.RegularSmall) {
        Box(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxHeight().clip(Capsule())
                            .clickable(enabled = snap.visible, role = Role.Button, onClickLabel = "返回播放器") {
                                GlassState.plugin?.onMiniPlayerAction("open")
                            },
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier.size(38.dp).clip(CircleShape)
                                .background(Brush.linearGradient(listOf(Color(0xFF5AC8FA), Color(0xFF0071E3)))),
                            contentAlignment = Alignment.Center) {
                            val bitmap = artwork
                            if (bitmap != null) {
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop)
                            } else {
                                BasicText(
                                    text = snap.coverLetter.ifBlank { "E" }.take(1),
                                    style = TextStyle(color = Color.White, fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold, fontFamily = fontFamily))
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f).padding(start = 10.dp),
                            verticalArrangement = Arrangement.Center) {
                            BasicText(
                                text = snap.title.ifBlank { "精听" },
                                modifier = Modifier.fillMaxWidth(),
                                style = TextStyle(color = primaryInk, fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold, fontFamily = fontFamily),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            BasicText(
                                text = snap.subtitle,
                                modifier = Modifier.fillMaxWidth(),
                                style = TextStyle(color = secondaryInk, fontSize = 11.sp, fontFamily = fontFamily),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f))
                            .semantics { contentDescription = if (snap.playing) "暂停" else "播放" }
                            .clickable(enabled = snap.visible, role = Role.Button) {
                                GlassState.plugin?.onMiniPlayerAction("toggle")
                            },
                        contentAlignment = Alignment.Center) {
                        Image(
                            imageVector = if (snap.playing) pauseIcon else playIcon,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            colorFilter = ColorFilter.tint(primaryInk))
                    }

                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = "收起并暂停" }
                            .clickable(enabled = snap.visible, role = Role.Button) {
                                GlassState.plugin?.onMiniPlayerAction("close")
                            },
                        contentAlignment = Alignment.Center) {
                        Image(
                            imageVector = closeIcon,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            colorFilter = ColorFilter.tint(secondaryInk))
                    }
                }

                Box(
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .padding(horizontal = 20.dp).height(2.dp)
                        .background(accent.copy(alpha = 0.18f))) {
                    Box(
                        modifier = Modifier.fillMaxHeight()
                            .fillMaxWidth()
                            .graphicsLayer {
                                transformOrigin = TransformOrigin(0f, 0.5f)
                                scaleX = GlassMiniPlayerState.state.value.progress.coerceIn(0f, 1f)
                            }
                            .background(accent))
                }
            }
            }
    }
}
