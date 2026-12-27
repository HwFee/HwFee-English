// Floating cross-tab mini player — Glasmio 0.1.7 liquid-glass capsule above the dock.
package com.hwfee.english.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hwfee.english.R
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.glass.GlassSurface
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.NavigationGlassMaterial
import io.github.neoruaa.glasmio.glass.render.Backdrop
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_ARTWORK_BYTES = 4L * 1024 * 1024
private const val MAX_ARTWORK_EDGE = 512

private fun miniPlayerIcon(vararg paths: String) = ImageVector.Builder(
    name = "miniPlayerIcon", defaultWidth = 24.dp, defaultHeight = 24.dp,
    viewportWidth = 256f, viewportHeight = 256f)
    .apply { for (d in paths) addPath(pathData = addPathNodes(d), fill = SolidColor(Color.Black)) }
    .build()

// Phosphor Icons (MIT, web/icons/PHOSPHOR-LICENSE.txt).
private val playIcon = miniPlayerIcon(
    "M240,128a15.74,15.74,0,0,1-7.6,13.51L88.32,229.65a16,16,0,0,1-16.2.3A15.86,15.86,0,0,1,64,216.13V39.87a15.86,15.86,0,0,1,8.12-13.82,16,16,0,0,1,16.2.3L232.4,114.49A15.74,15.74,0,0,1,240,128Z")
private val pauseIcon = miniPlayerIcon(
    "M200,32H163.33a4,4,0,0,0-4,4V220a4,4,0,0,0,4,4H200a4,4,0,0,0,4-4V36A4,4,0,0,0,200,32Zm-108,4H56a4,4,0,0,0-4,4V216a4,4,0,0,0,4,4H92a4,4,0,0,0,4-4V40A4,4,0,0,0,92,36Z")
private val closeIcon = miniPlayerIcon(
    "M205.66,194.34a8,8,0,0,1-11.32,11.32L128,139.31,61.66,205.66a8,8,0,0,1-11.32-11.32L116.69,128,50.34,61.66A8,8,0,0,1,61.66,50.34L128,116.69l66.34-66.35a8,8,0,0,1,11.32,11.32L139.31,128Z")

/**
 * Local lesson cover decoding only (no remote fetch); mirrors MediaArtwork's bounds,
 * canonical-path containment, 4MB cap and 512px sampling on Dispatchers.IO.
 */
private fun decodeLocalArtwork(context: Context, source: String): Bitmap? {
    if (source.isBlank()) return null
    val uri = Uri.parse(source)
    if (uri.scheme != null && !"https".equals(uri.scheme, ignoreCase = true)) return null
    if (!uri.host.isNullOrEmpty() && !"localhost".equals(uri.host, ignoreCase = true)) return null
    if (uri.userInfo != null) return null
    val path = uri.path ?: return null
    if (!path.startsWith("/lessons/")) return null
    val root = File(context.filesDir, "lessons").canonicalFile
    val file = File(root, path.removePrefix("/lessons/")).canonicalFile
    if (!file.path.startsWith(root.path + File.separator)) return null
    if (!file.isFile || file.length() > MAX_ARTWORK_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_ARTWORK_EDGE) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(file.path, opts)
}

@Composable
fun GlassMiniPlayer(collapse: Float, modifier: Modifier = Modifier) {
    val snap = GlassMiniPlayerState.state.value
    val dark = GlassState.isDark.value
    val reveal by animateFloatAsState(
        if (snap.visible) 1f else 0f,
        tween(260, easing = CubicBezierEasing(.22f, .8f, .24f, 1f)),
        label = "miniPlayerReveal")
    if ((!snap.visible && reveal <= 0.001f) || collapse >= 1f) return

    val backdrop: Backdrop = LocalGlassBackdrop.current
    val context = LocalContext.current
    val primaryInk = if (dark) Color(0xFFF5F5F7) else Color(0xFF1D1D1F)
    val secondaryInk = if (dark) Color(0xFF98989D) else Color(0xFF6E6E73)
    val accent = if (dark) Color(0xFF2997FF) else Color(0xFF0071E3)
    val fontFamily = FontFamily(Font(R.font.noto_sans_sc_tabs, weight = FontWeight.SemiBold))

    val artwork by produceState<ImageBitmap?>(null, snap.artworkPath) {
        value = if (snap.artworkPath.isBlank()) null else withContext(Dispatchers.IO) {
            runCatching { decodeLocalArtwork(context, snap.artworkPath)?.asImageBitmap() }.getOrNull()
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp)
            .padding(bottom = 76.dp)
            .graphicsLayer {
                translationY = (140.dp.toPx() * (1f - reveal)) + (140.dp.toPx() * collapse)
                alpha = (reveal * (1f - collapse)).coerceIn(0f, 1f)
            }) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth().height(54.dp),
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
                            .fillMaxWidth(snap.progress.coerceIn(0f, 1f))
                            .background(accent))
                }
            }
            }
    }
}
