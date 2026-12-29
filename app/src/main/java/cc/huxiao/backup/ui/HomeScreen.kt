package cc.huxiao.backup.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.huxiao.backup.MainViewModel

@Composable
fun HomeScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("虎啸备份", style = MaterialTheme.typography.headlineMedium)
        Card(modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("上次备份", style = MaterialTheme.typography.titleMedium)
                Text(vm.lastBackupText, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { vm.startBackup() }, enabled = !vm.busy, modifier = Modifier.weight(1f)) {
                Text("开始备份")
            }
            OutlinedButton(onClick = {}, modifier = Modifier.weight(1f)) {
                Text("去恢复")
            }
        }
        if (vm.busy) {
            LinearProgressIndicator(modifier.fillMaxWidth())
            Text(vm.progressText)
        }
        if (vm.backupDetail.isNotEmpty()) {
            Card(modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(vm.backupDetail, style = MaterialTheme.typography.bodySmall)
                    vm.backupItems.forEach {
                        val mark = if (it.ok) "✅" else "❌"
                        Text("$mark ${labelOf(it.type)}：${it.detail}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

internal fun labelOf(type: String): String = when (type) {
    "apk" -> "应用"; "contacts" -> "通讯录"; "calllog" -> "通话记录"
    "sms" -> "短信"; "media" -> "照片/视频/文件"; else -> type
}
