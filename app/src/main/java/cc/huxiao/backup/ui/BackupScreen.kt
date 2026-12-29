package cc.huxiao.backup.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import cc.huxiao.backup.MainViewModel

@Composable
fun BackupScreen(vm: MainViewModel, modifier: Modifier, onBack: () -> Unit) {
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

    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PageTitle("备份内容", onBack)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Column(Modifier.fillMaxWidth().glass().padding(8.dp)) {
                    Text("数据备份", Modifier.padding(8.dp), style = MaterialTheme.typography.titleMedium)
                    CheckRow("照片 / 视频 / 文件", Icons.Filled.Folder, vm.includeMedia) { vm.includeMedia = it }
                    TextButton(onClick = { treeLauncher.launch(null) }) { Text("添加目录") }
                    vm.mediaTreeLabels.forEachIndexed { i, label ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("目录${i + 1}：$label", Modifier.weight(1f).padding(start = 16.dp),
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                vm.mediaTreeUris = vm.mediaTreeUris.filterIndexed { j, _ -> j != i }
                                vm.mediaTreeLabels = vm.mediaTreeLabels.filterIndexed { j, _ -> j != i }
                            }) { Text("移除") }
                        }
                    }
                    CheckRow("通讯录（vCard）", Icons.Filled.Person, vm.includeContacts) { vm.includeContacts = it }
                    CheckRow("通话记录（JSON）", Icons.Filled.Phone, vm.includeCallLog) { vm.includeCallLog = it }
                }
            }
            item {
                val visibleCount = vm.apps.count { vm.showSystemApps || !it.isSystem }
                Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text("应用备份（${vm.selectedPkgs.size}/$visibleCount 已选）",
                        style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("显示系统应用", Modifier.weight(1f))
                        Switch(checked = vm.showSystemApps,
                            onCheckedChange = { vm.showSystemApps = it })
                    }
                    Row {
                        TextButton(onClick = {
                            vm.selectedPkgs = vm.apps
                                .filter { vm.showSystemApps || !it.isSystem }
                                .map { it.pkg }.toSet()
                        }) { Text("全选") }
                        TextButton(onClick = { vm.selectedPkgs = emptySet() }) { Text("清空") }
                    }
                    if (vm.appsLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            items(vm.apps.filter { vm.showSystemApps || !it.isSystem }, key = { it.pkg }) { app ->
                Row(Modifier.fillMaxWidth().glass(20)
                    .toggleable(app.pkg in vm.selectedPkgs, role = Role.Checkbox) { vm.togglePkg(app.pkg) }
                    .padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(app.pkg in vm.selectedPkgs, null)
                    AppIcon(app.pkg)
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(app.label, style = MaterialTheme.typography.bodyMedium)
                            if (app.isSystem) Text("  系统", color = Primary,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Text(app.pkg, color = TextSub, style = MaterialTheme.typography.bodySmall)
                        Text("v${app.versionName} (${app.versionCode}) · ${app.sourceDirs.size} 个 APK",
                            color = TextSub, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item { BackupStatus(vm) }
        }
        GradientButton(if (vm.busy) "备份中…" else "开始备份", Icons.Filled.PlayArrow,
            { vm.startBackup() }, Modifier.padding(bottom = 4.dp), enabled = !vm.busy)
        // 列表滚动时也能看到进度和提示（底部固定区域，不随 LazyColumn 滚动）
        if (vm.busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${vm.progressPercent}%", style = MaterialTheme.typography.headlineMedium,
                    color = Primary)
                Spacer(Modifier.width(12.dp))
                Text(vm.progressText, color = TextSub, style = MaterialTheme.typography.bodyMedium)
            }
            LinearProgressIndicator(progress = vm.progressPercent / 100f,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
        } else {
            val hint = vm.backupDetail.substringBefore("\n")
            if (hint.isNotEmpty()) Text(hint, color = TextSub, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CheckRow(label: String, icon: ImageVector, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, role = Role.Checkbox, onValueChange = onChange).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        Icon(icon, null, Modifier.padding(horizontal = 12.dp), tint = Primary)
        Text(label)
    }
}

@Composable
private fun AppIcon(pkg: String) {
    val ctx = LocalContext.current
    val icon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching { ctx.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap() }.getOrNull()
        }
    }
    Box(Modifier.padding(horizontal = 12.dp).size(40.dp)) {
        icon?.let { Image(it, null, Modifier.fillMaxSize()) }
    }
}
