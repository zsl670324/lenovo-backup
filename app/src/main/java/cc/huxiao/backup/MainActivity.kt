package cc.huxiao.backup

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.huxiao.backup.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cc.huxiao.backup.core.CrashLog.install(this)
        val bars = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContent { HuxiaoBackupTheme { AppRoot() } }
    }
}

@Composable
fun AppRoot(vm: MainViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("备份" to Icons.Filled.CloudUpload,
        "恢复" to Icons.Filled.History, "设置" to Icons.Filled.Settings)
    BackHandler(enabled = tab != 0) { tab = 0 }
    Box(Modifier.fillMaxSize().background(Bg).background(Brush.linearGradient(
        0f to Color(0x559BB8FF), 0.35f to Color.Transparent,
        0.7f to Color(0x33B9A4FF), 1f to Color.Transparent))
        .drawBehind {
            // 柔焦光斑，让半透明卡片透出层次
            listOf(Triple(0.92f, 0.12f, Color(0x55A58BFF)), Triple(0.05f, 0.5f, Color(0x4461C8F5)),
                Triple(0.85f, 0.82f, Color(0x446E94FF))).forEach { (x, y, c) ->
                val center = Offset(size.width * x, size.height * y)
                val radius = size.minDimension * 0.6f
                drawCircle(Brush.radialGradient(listOf(c, Color.Transparent), center, radius), radius, center)
            }
        }) {
        Scaffold(containerColor = Color.Transparent, contentColor = TextMain, bottomBar = {
            Row(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth().glass(26).padding(6.dp)) {
                tabs.forEachIndexed { i, (label, icon) ->
                    val on = tab == i
                    Column(Modifier.weight(1f).clip(CircleShape)
                        .then(if (on) Modifier.background(Accent) else Modifier)
                        .selectable(on, role = Role.Tab) { tab = i }.padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(icon, label, tint = if (on) Color.White else TextSub)
                        Text(label, color = if (on) Color.White else TextSub,
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }) { padding ->
            val modifier = Modifier.fillMaxSize().padding(padding)
                .wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 640.dp).fillMaxWidth()
            when (tab) {
                0 -> BackupScreen(vm, modifier)
                1 -> RestoreScreen(vm, modifier)
                else -> SettingsScreen(vm, modifier)
            }
        }
    }
}
