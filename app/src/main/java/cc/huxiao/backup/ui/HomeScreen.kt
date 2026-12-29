package cc.huxiao.backup.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import cc.huxiao.backup.MainViewModel

@Composable
fun HomeScreen(vm: MainViewModel, modifier: Modifier, onBackup: () -> Unit,
               onRestore: () -> Unit, onSettings: () -> Unit) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth(), Alignment.CenterEnd) {
            IconButton(onSettings) { Icon(Icons.Filled.Settings, "设置与说明") }
        }
        Icon(Icons.Filled.CloudUpload, null, Modifier.size(132.dp), tint = Primary)
        Text("一键备份", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))

        // lastBackupText 格式：时间 · 大小（文件名）
        val last = vm.lastBackupText
        val done = last != "尚未备份"
        Row(Modifier.fillMaxWidth().glass().clickable(onClick = onRestore).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(if (done) Icons.Filled.CheckCircle else Icons.Filled.Info, null,
                Modifier.size(40.dp), tint = if (done) Success else TextSub)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(if (done) "上次备份 · 已完成" else "上次备份", style = MaterialTheme.typography.titleMedium)
                Text(last.substringBefore("（"), color = TextSub)
                if (done && "（" in last) Text(last.substringAfter("（").removeSuffix("）"),
                    color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
        }

        // 未勾选应用时，先去备份页选择
        GradientButton(if (vm.busy) "备份中…" else "开始备份", Icons.Filled.PlayArrow, {
            if (vm.includeApk && vm.selectedPkgs.isEmpty()) onBackup() else vm.startBackup()
        }, enabled = !vm.busy)
        OutlineGlassButton("去恢复", Icons.Filled.Restore, onRestore)
        BackupStatus(vm)
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
internal fun BackupStatus(vm: MainViewModel) {
    if (vm.busy) {
        LinearProgressIndicator(progress = vm.progressPercent / 100f, modifier = Modifier.fillMaxWidth())
        Text("${vm.progressPercent}% · ${vm.progressText}", color = TextSub)
    }
    if (vm.backupDetail.isNotEmpty()) Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
        Text(vm.backupDetail, style = MaterialTheme.typography.bodySmall)
        vm.backupItems.forEach {
            Text("${if (it.ok) "✅" else "❌"} ${labelOf(it.type)}：${it.detail}",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal fun labelOf(type: String): String = when (type) {
    "apk" -> "应用"; "contacts" -> "通讯录"; "calllog" -> "通话记录"
    "media" -> "照片/视频/文件"; else -> type
}
