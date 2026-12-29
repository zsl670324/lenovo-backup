package cc.huxiao.backup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.huxiao.backup.ui.HuxiaoBackupTheme
import cc.huxiao.backup.ui.HomeScreen
import cc.huxiao.backup.ui.BackupScreen
import cc.huxiao.backup.ui.RestoreScreen
import cc.huxiao.backup.ui.InfoScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HuxiaoBackupTheme {
                AppRoot()
            }
        }
    }
}

private data class TabItem(val label: String, val icon: ImageVector)

@Composable
fun AppRoot(vm: MainViewModel = viewModel()) {
    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf(
        TabItem("首页", Icons.Filled.Home),
        TabItem("备份", Icons.Outlined.Backup),
        TabItem("恢复", Icons.Outlined.Restore),
        TabItem("说明", Icons.Filled.Settings))
    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, t ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(t.icon, contentDescription = t.label) },
                        label = { Text(t.label) })
                }
            }
        }) { padding ->
        val modifier = Modifier.fillMaxSize().padding(padding)
        when (tab) {
            0 -> HomeScreen(vm, modifier)
            1 -> BackupScreen(vm, modifier)
            2 -> RestoreScreen(vm, modifier)
            else -> InfoScreen(modifier)
        }
    }
}
