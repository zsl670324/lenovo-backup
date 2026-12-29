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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.huxiao.backup.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContent { HuxiaoBackupTheme { AppRoot() } }
    }
}

@Composable
fun AppRoot(vm: MainViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("首页" to Icons.Filled.Home, "备份" to Icons.Filled.CloudUpload,
        "恢复" to Icons.Filled.History, "说明" to Icons.Filled.Info)
    BackHandler(enabled = tab != 0) { tab = 0 }
    Box(Modifier.fillMaxSize().background(Bg).background(Brush.linearGradient(
        0f to Color(0x55A879FF), 0.3f to Color.Transparent,
        0.7f to Color(0x22527DFF), 1f to Color.Transparent))) {
        Scaffold(containerColor = Color.Transparent, contentColor = TextMain, bottomBar = {
            Row(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth().glass(28).padding(6.dp)) {
                tabs.forEachIndexed { i, (label, icon) ->
                    val on = tab == i
                    Column(Modifier.weight(1f).clip(CircleShape)
                        .then(if (on) Modifier.background(Accent, alpha = 0.55f) else Modifier)
                        .selectable(on, role = Role.Tab) { tab = i }.padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(icon, null, tint = if (on) TextMain else TextSub)
                        Text(label, color = if (on) TextMain else TextSub,
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }) { padding ->
            val modifier = Modifier.fillMaxSize().padding(padding)
            when (tab) {
                0 -> HomeScreen(vm, modifier, { tab = 1 }, { tab = 2 }, { tab = 3 })
                1 -> BackupScreen(vm, modifier) { tab = 0 }
                2 -> RestoreScreen(vm, modifier) { tab = 0 }
                else -> InfoScreen(vm, modifier)
            }
        }
    }
}
