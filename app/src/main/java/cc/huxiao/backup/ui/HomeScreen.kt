package cc.huxiao.backup.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import cc.huxiao.backup.UpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        UpdateSection()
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


@Composable
private fun UpdateSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val current = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) { "1.0.0" }
    }
    OutlinedButton(
        onClick = {
            checking = true; status = "正在检查更新…"
            scope.launch {
                var err: String? = null
                val info = withContext(Dispatchers.IO) {
                    UpdateManager.check(current) { err = it }
                }
                when {
                    err != null -> { status = err!!; checking = false }
                    info == null -> { status = "已是最新版本 v$current"; checking = false }
                    else -> {
                        status = "发现新版本 v${info.version}，正在下载…"
                        withContext(Dispatchers.IO) {
                            UpdateManager.downloadAndInstall(context, info,
                                onProgress = { p -> status = "下载 v${info.version}：$p%" },
                                onError = { status = it })
                        }
                        checking = false
                    }
                }
            }
        },
        enabled = !checking,
        modifier = Modifier.fillMaxWidth()
    ) { Text("检查更新（当前 v$current）") }
    if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
}
