package cc.huxiao.backup.ui

import android.graphics.Paint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

val Bg = Color(0xFFF2F6FF)
val Primary = Color(0xFF6A4FE0)
val Secondary = Color(0xFF2563EB)
val Cyan = Color(0xFF007C91)
val Success = Color(0xFF087F5B)
val TextMain = Color(0xFF111A3A)
val TextSub = Color(0xFF526084)
val Accent = Brush.horizontalGradient(listOf(Secondary, Color(0xFF7556E8)))

/** 轻量玻璃：半透明渐变 + 高光描边，不做实时背景模糊 */
val Glass = Brush.linearGradient(listOf(Color(0xE6FFFFFF), Color(0xB3F4F6FF)))
val GlassEdge = Brush.linearGradient(listOf(Color.White, Color(0x668FA8E8)))

/** 只画在圆角矩形外侧的柔和阴影，避免透过半透明卡片发灰 */
private fun Modifier.softShadow(radius: Int): Modifier = drawBehind {
    val r = minOf(radius.dp.toPx(), size.minDimension / 2)
    val outline = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r))) }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        setShadowLayer(14.dp.toPx(), 0f, 5.dp.toPx(), 0x26375AA8)
    }
    clipPath(outline, ClipOp.Difference) {
        drawIntoCanvas { it.nativeCanvas.drawRoundRect(0f, 0f, size.width, size.height, r, r, paint) }
    }
}

fun Modifier.glass(radius: Int = 22): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    return softShadow(radius).clip(shape).background(Glass).border(1.dp, GlassEdge, shape)
}

private val Colors = lightColorScheme(
    primary = Primary, onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE7FF), onPrimaryContainer = TextMain,
    secondary = Secondary, onSecondary = Color.White,
    secondaryContainer = Color(0xFFE9E3FF), onSecondaryContainer = TextMain,
    background = Bg, onBackground = TextMain, surface = Bg, onSurface = TextMain,
    surfaceVariant = Color(0xFFE5EBFA), onSurfaceVariant = TextSub,
    surfaceContainer = Color.White, surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFE5EBFA),
    outline = Color(0xFF7482A8), outlineVariant = Color(0xFFC9D3EC))

@Composable
fun HuxiaoBackupTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = Colors, content = content)

/** 立体功能图标：渐变底色 + 顶部高光 + 彩色投影 */
@Composable
fun IconTile(icon: ImageVector, tint: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(13.dp)
    Box(modifier.size(40.dp)
        .shadow(6.dp, shape, ambientColor = tint, spotColor = tint)
        .background(Brush.verticalGradient(listOf(lerp(tint, Color.White, 0.3f), tint)), shape)
        .border(1.dp, Brush.verticalGradient(listOf(Color(0xCCFFFFFF), Color.Transparent)), shape),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(24.dp), tint = Color.White)
    }
}

/** 列表内的小号渐变胶囊主按钮 */
@Composable
fun GradientPill(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, label = "press")
    Box(Modifier.heightIn(min = 48.dp).graphicsLayer(scaleX = scale, scaleY = scale)
        .clip(CircleShape).background(Accent, alpha = if (enabled) 1f else 0.4f)
        .clickable(interactionSource = source, indication = LocalIndication.current,
            enabled = enabled, onClick = onClick).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center) {
        Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun GradientButton(text: String, icon: ImageVector, onClick: () -> Unit,
                   modifier: Modifier = Modifier, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, label = "press")
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp)
        .graphicsLayer(scaleX = scale, scaleY = scale)
        .clip(CircleShape).background(Accent, alpha = if (enabled) 1f else 0.4f)
        .clickable(interactionSource = source, indication = LocalIndication.current,
            enabled = enabled, onClick = onClick).padding(12.dp),
        Arrangement.Center, Alignment.CenterVertically) {
        Icon(icon, null, tint = Color.White)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
fun OutlineGlassButton(text: String, icon: ImageVector, onClick: () -> Unit) {
    OutlinedButton(onClick, Modifier.fillMaxWidth().heightIn(min = 56.dp),
        border = BorderStroke(1.dp, Accent),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextMain)) {
        Icon(icon, null)
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/** 分组标题：各页统一 */
@Composable
fun SectionTitle(text: String) {
    Text(text, Modifier.padding(top = 4.dp), color = Primary,
        style = MaterialTheme.typography.titleSmall)
}

/** 渐变卡片上的白色主按钮（首页一键备份/完成） */
@Composable
fun WhitePillButton(text: String, icon: ImageVector, onClick: () -> Unit,
                    modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).clip(CircleShape)
        .background(Color.White.copy(alpha = if (enabled) 1f else 0.5f))
        .clickable(enabled = enabled, onClick = onClick).padding(12.dp),
        Arrangement.Center, Alignment.CenterVertically) {
        Icon(icon, null, tint = Primary)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Primary, style = MaterialTheme.typography.titleMedium)
    }
}

/** 环形进度（备份/恢复执行中） */
@Composable
fun ProgressRing(percent: Int, modifier: Modifier = Modifier) {
    Box(modifier.size(84.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(progress = { percent / 100f },
            Modifier.fillMaxSize(), color = Color.White,
            trackColor = Color.White.copy(alpha = 0.3f), strokeWidth = 7.dp)
        Text("$percent%", color = Color.White,
            style = MaterialTheme.typography.titleMedium)
    }
}

/** 一级页面标题（无返回箭头） */
@Composable
fun PageHeader(title: String) {
    Text(title, Modifier.padding(top = 12.dp, bottom = 4.dp),
        style = MaterialTheme.typography.headlineSmall)
}

/** 统一弹框：纯白底 + 深色文字 + 蓝紫按钮，与玻璃拟态主题一致 */
@Composable
fun GlassAlertDialog(onDismissRequest: () -> Unit,
                     title: @Composable (() -> Unit)? = null,
                     text: @Composable (() -> Unit)? = null,
                     confirmButton: @Composable () -> Unit,
                     dismissButton: @Composable (() -> Unit)? = null) {
    AlertDialog(onDismissRequest = onDismissRequest,
        title = title, text = text,
        confirmButton = confirmButton, dismissButton = dismissButton,
        shape = RoundedCornerShape(28.dp),
        containerColor = Color.White,
        titleContentColor = TextMain, textContentColor = TextSub)
}
