package cc.huxiao.backup.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

val Bg = Color(0xFF080B19)
val Primary = Color(0xFFA879FF)
val Secondary = Color(0xFF527DFF)
val Success = Color(0xFF42D995)
val TextMain = Color(0xFFF5F3FF)
val TextSub = Color(0xFFAAA9C1)
val Accent = Brush.horizontalGradient(listOf(Primary, Secondary))

/** 轻量玻璃：半透明渐变 + 细描边，不做实时模糊，低端机无额外负担 */
val Glass = Brush.linearGradient(listOf(Color(0x662F2C66), Color(0x55182255)))
val GlassEdge = Color(0x33CFC8FF)

fun Modifier.glass(radius: Int = 22): Modifier =
    clip(RoundedCornerShape(radius.dp)).background(Glass).border(1.dp, GlassEdge, RoundedCornerShape(radius.dp))

private val Colors = darkColorScheme(
    primary = Primary, onPrimary = Color.White, secondary = Secondary,
    background = Bg, onBackground = TextMain, surface = Bg, onSurface = TextMain,
    onSurfaceVariant = TextSub, outline = TextSub)

@Composable
fun HuxiaoBackupTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = Colors, content = content)

@Composable
fun GradientButton(text: String, icon: ImageVector, onClick: () -> Unit,
                   modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).clip(CircleShape).background(Accent,
        alpha = if (enabled) 1f else 0.4f).clickable(enabled = enabled, onClick = onClick).padding(12.dp),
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

@Composable
fun PageTitle(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回首页") }
        Text(title, style = MaterialTheme.typography.titleLarge)
    }
}
