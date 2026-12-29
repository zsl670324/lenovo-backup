package cc.huxiao.backup.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.backup.SmsBackup

@Composable
fun BackupScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { vm.loadApps() }

    // 权限申请
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { }
    var requestedPerms by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!requestedPerms) {
            requestedPerms = true
            permLauncher.launch(arrayOf(
                Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
                Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG,
                Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_EXTERNAL_STORAGE))
        }
    }

    // 选择媒体目录
    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (uri !in vm.mediaTreeUris) {
                vm.mediaTreeUris = vm.mediaTreeUris + uri
                val name = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, uri)?.name ?: uri.lastPathSegment ?: "目录"
                vm.mediaTreeLabels = vm.mediaTreeLabels + name
            }
        }
    }

    // 默认短信应用角色
    val roleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()) { }

    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("备份内容", style = MaterialTheme.typography.titleLarge)
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(vm.includeMedia, { vm.includeMedia = it })
            Text("照片/视频/文件")
            TextButton(onClick = { treeLauncher.launch(null) }) { Text("添加目录") }
        }
        if (vm.mediaTreeLabels.isEmpty()) {
            Text("目录：未选择（可添加多个文件夹）", style = MaterialTheme.typography.bodySmall)
        } else {
            vm.mediaTreeLabels.forEachIndexed { i, label ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("目录${i + 1}：$label", style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        vm.mediaTreeUris = vm.mediaTreeUris.filterIndexed { j, _ -> j != i }
                        vm.mediaTreeLabels = vm.mediaTreeLabels.filterIndexed { j, _ -> j != i }
                    }) { Text("移除") }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(vm.includeContacts, { vm.includeContacts = it })
            Text("通讯录（vCard）")
        }
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(vm.includeCallLog, { vm.includeCallLog = it })
            Text("通话记录（JSON）")
        }
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(vm.includeSms, { vm.includeSms = it })
            Text("短信（JSON）")
        }
        if (vm.includeSms) {
            val held = SmsBackup.isDefaultSms(ctx)
            if (held) {
                Text("✅ 已是默认短信应用，可以备份短信", style = MaterialTheme.typography.bodySmall)
            } else if (SmsBackup.canRequestRole(ctx)) {
                Text("短信读取需要临时成为默认短信应用（备份后可切回）。",
                    style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    SmsBackup.roleIntent(ctx)?.let { roleLauncher.launch(it) }
                }) { Text("设为默认短信应用") }
            } else {
                Text("❌ 本机不支持短信角色，无法备份短信。", style = MaterialTheme.typography.bodySmall)
            }
        }

        HorizontalDivider()
        Text("应用（${vm.selectedPkgs.size}/${vm.apps.size} 已选，全选后点「开始备份」）",
            style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { vm.selectedPkgs = vm.apps.map { it.pkg }.toSet() }) { Text("全选") }
            TextButton(onClick = { vm.selectedPkgs = emptySet() }) { Text("清空") }
        }
        if (vm.appsLoading) { LinearProgressIndicator(modifier.fillMaxWidth()) }
        LazyColumn(modifier.weight(1f)) {
            items(vm.apps, key = { it.pkg }) { app ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Checkbox(app.pkg in vm.selectedPkgs, { vm.togglePkg(app.pkg) })
                    Column(Modifier.weight(1f)) {
                        Text(app.label, style = MaterialTheme.typography.bodyMedium)
                        Text("${app.pkg}  v${app.versionName} (${app.versionCode})" +
                                if (app.sourceDirs.size > 1) "  [${app.sourceDirs.size} 个 APK]" else "",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Button(onClick = { vm.startBackup() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (vm.busy) "备份中…" else "开始备份")
        }
        if (vm.busy) {
            LinearProgressIndicator(modifier.fillMaxWidth())
            Text(vm.progressText, style = MaterialTheme.typography.bodySmall)
        }
        if (vm.backupDetail.isNotEmpty()) {
            Text(vm.backupDetail, style = MaterialTheme.typography.bodySmall)
            vm.backupItems.forEach {
                val mark = if (it.ok) "✅" else "❌"
                Text("$mark ${labelOf(it.type)}：${it.detail}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
