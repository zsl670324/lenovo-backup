package cc.huxiao.backup.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupScreen(vm: MainViewModel, modifier: Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { vm.loadApps() }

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
                Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR,
                Manifest.permission.READ_EXTERNAL_STORAGE) +
                // 备份前台服务进度通知（Android 13+）
                if (android.os.Build.VERSION.SDK_INT >= 33)
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray())
        }
    }

    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (uri !in vm.mediaTreeUris) {
                vm.mediaTreeUris = vm.mediaTreeUris + uri
                val name = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, uri)?.name
                    ?: uri.lastPathSegment ?: "目录"
                vm.mediaTreeLabels = vm.mediaTreeLabels + name
            }
        }
    }

    val visibleApps = vm.apps.filter { vm.showSystemApps || !it.isSystem }
    val filtered = visibleApps.filter {
        vm.appSearch.isBlank() || it.label.contains(vm.appSearch, true) ||
            it.pkg.contains(vm.appSearch, true)
    }.sortedWith(compareByDescending { it.pkg in vm.selectedPkgs })

    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PageHeader("备份")
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                HeroCard(vm) { vm.startBackup() }
            }
            item { StatusCard(vm) }
            item {
                Column(Modifier.fillMaxWidth().glass().padding(8.dp)) {
                    var contentOpen by rememberSaveable { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().clickable { contentOpen = !contentOpen }
                        .padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("备份内容", Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium)
                        Text(if (contentOpen) "收起" else "展开", color = TextSub,
                            style = MaterialTheme.typography.bodySmall)
                        Icon(if (contentOpen) Icons.Filled.ExpandLess
                            else Icons.Filled.ExpandMore, null)
                    }
                    AnimatedVisibility(contentOpen) {
                    Column {
                    CheckRow("照片 / 文件", Icons.Filled.Folder, Secondary, vm.includeMedia,
                        "内置路径 /storage/emulated/0/DCIM/Camera/") { vm.includeMedia = it }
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
                    CheckRow("通讯录（vCard）", Icons.Filled.Person, Primary, vm.includeContacts) { vm.includeContacts = it }
                    CheckRow("通话记录（JSON）", Icons.Filled.Phone, Success, vm.includeCallLog) { vm.includeCallLog = it }
                    CheckRow("日历（JSON）", Icons.Filled.CalendarMonth, Secondary, vm.includeCalendar) { vm.includeCalendar = it }
                    CheckRow("系统设置（铃声/亮度等）", Icons.Filled.Settings, Primary, vm.includeSettings) { vm.includeSettings = it }
                    CheckRow("桌面清单（手动对照）", Icons.Filled.Apps, Cyan, vm.includeLauncher) { vm.includeLauncher = it }
                    CheckRow("应用（APK，在下方选择）", Icons.Filled.Android, Secondary, vm.includeApk) { vm.includeApk = it }
                    }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().glass().padding(8.dp)) {
                    Text("备份方式", Modifier.padding(8.dp), style = MaterialTheme.typography.titleMedium)
                    CheckRow("增量备份（跳过未变文件）", Icons.Filled.History, Secondary, vm.incremental) { vm.incremental = it }
                    if (vm.incremental) Text("与上次备份相同的文件不重复打包，恢复时从基础包拼齐，基础包请勿删除；仍需读取文件算哈希，省包体积不省时间。加密增量恢复时基础包须与本次同密码。",
                        Modifier.padding(start = 16.dp, end = 16.dp), color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                    CheckRow("加密备份包（AES-256）", Icons.Filled.Lock, Primary, vm.encryptEnabled) { vm.encryptEnabled = it }
                    if (vm.encryptEnabled) {
                        var showPwd by remember { mutableStateOf(false) }
                        val pwdVisual = if (showPwd)
                            androidx.compose.ui.text.input.VisualTransformation.None
                            else androidx.compose.ui.text.input.PasswordVisualTransformation()
                        val eyeToggle: @Composable () -> Unit = {
                            IconButton(onClick = { showPwd = !showPwd }) {
                                Icon(if (showPwd) Icons.Filled.VisibilityOff
                                    else Icons.Filled.Visibility,
                                    if (showPwd) "隐藏密码" else "显示密码")
                            }
                        }
                        OutlinedTextField(vm.encryptPassword, { vm.encryptPassword = it },
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            placeholder = { Text("设置备份密码") }, singleLine = true,
                            visualTransformation = pwdVisual, trailingIcon = eyeToggle)
                        OutlinedTextField(vm.encryptPasswordConfirm,
                            { vm.encryptPasswordConfirm = it },
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            placeholder = { Text("再次输入备份密码确认") }, singleLine = true,
                            visualTransformation = pwdVisual, trailingIcon = eyeToggle,
                            isError = vm.encryptPasswordConfirm.isNotEmpty() &&
                                vm.encryptPassword != vm.encryptPasswordConfirm)
                        if (vm.encryptPasswordConfirm.isNotEmpty() &&
                            vm.encryptPassword != vm.encryptPasswordConfirm)
                            Text("两次输入不一致，请核对后重新输入（点眼睛可显示明文核对）。",
                                Modifier.padding(start = 16.dp, end = 16.dp),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        Text("恢复时需输此密码，忘记将无法恢复，密码不保存。",
                            Modifier.padding(start = 16.dp, end = 16.dp), color = TextSub,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (vm.showAppDataEntry) CheckRow("应用数据（allowBackup，Shizuku）", Icons.Filled.Storage, Cyan, vm.includeAppData) { vm.includeAppData = it }
                    if (vm.showAppDataEntry && vm.includeAppData) Text("仅对已选且开启 allowBackup 的应用尝试导出数据（bu backup+外部数据），大厂应用基本不支持、会列明跳过；需 Shizuku 就绪。聊天记录/登录状态仍无法备份。备份时系统「完全备份」窗口只弹一次（全部可备份应用合并一次备份），输入设置页预设的应用数据密码并点「备份我的数据」即可。" +
                        if (vm.appDataPassword.isEmpty())
                            "尚未预设密码：请先到设置页「应用数据备份密码」设置并二次确认，否则弹窗时容易输错。"
                        else "已预设密码，弹窗时输预设的那个即可，只需输一次。",
                        Modifier.padding(start = 16.dp, end = 16.dp), color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                    if (vm.webDavAutoUpload) Text("备份完成自动上传 WebDAV（设置页配置）",
                        Modifier.padding(start = 16.dp, end = 16.dp), color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Column(Modifier.fillMaxWidth().glass().padding(8.dp)) {
                    Row(Modifier.fillMaxWidth().clickable { vm.appsExpanded = !vm.appsExpanded }
                        .padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("应用备份", Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium)
                        Text("已选 ${vm.selectedPkgs.size}/${visibleApps.size}", color = TextSub)
                        Icon(if (vm.appsExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
                    }
                    if (vm.appsLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (vm.appsExpanded) {
                        OutlinedTextField(vm.appSearch, { vm.appSearch = it },
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            placeholder = { Text("搜索应用") }, singleLine = true)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                vm.selectedPkgs = visibleApps.map { it.pkg }.toSet()
                            }) { Text("全选") }
                            TextButton(onClick = { vm.selectedPkgs = emptySet() }) { Text("清空") }
                            Spacer(Modifier.weight(1f))
                            Text("系统应用", style = MaterialTheme.typography.bodySmall)
                            Switch(checked = vm.showSystemApps,
                                onCheckedChange = { vm.showSystemApps = it })
                        }
                    }
                }
            }
            if (vm.appsExpanded) {
                items(filtered, key = { it.pkg }) { app ->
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
            }
        }
        // 底部固定：已选摘要 + 唯一开始按钮；备份中变进度条+取消
        val summary = buildList {
            if (vm.includeMedia) add("照片/文件")
            if (vm.includeContacts) add("通讯录")
            if (vm.includeCallLog) add("通话记录")
            if (vm.includeCalendar) add("日历")
            if (vm.includeSettings) add("系统设置")
            if (vm.includeLauncher) add("桌面清单")
            if (vm.incremental) add("增量")
            if (vm.encryptEnabled) add("加密")
            if (vm.includeAppData) add("应用数据")
            add("应用 ${vm.selectedPkgs.size} 个")
        }.joinToString(" · ")
        if (!vm.busy) Text("已选：$summary", color = TextSub,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 8.dp))
    }
}


/** 首页核心卡：上次备份/状态/位置 + 唯一主操作（一键备份/取消/完成） */
@Composable
private fun HeroCard(vm: MainViewModel, onStart: () -> Unit) {
    val has = vm.lastBackupMillis > 0 || vm.lastBackupText != "尚未备份"
    val timeText = if (vm.lastBackupMillis > 0)
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(vm.lastBackupMillis))
    else vm.lastBackupText.substringBefore(" ·")
    Column(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(26.dp))
        .background(Accent).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(64.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(when {
                        vm.busy -> "正在备份…"
                        vm.backupDone -> "备份完成"
                        has -> "上次备份 $timeText"
                        else -> "尚未备份"
                    }, color = Color.White, style = MaterialTheme.typography.titleLarge)
                Text(listOf(vm.lastBackupSize, vm.lastBackupResult)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                    .ifEmpty { "重要数据 · 随手备份" },
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodyMedium)
                Text("备份位置：" + if (vm.destTreeUri == null) "Download/HuxiaoBackup/"
                    else vm.destLabel.ifEmpty { "自选目录" },
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (vm.busy) ProgressRing(vm.progressPercent)
            else if (vm.backupDone) Icon(Icons.Filled.CheckCircle, null,
                Modifier.size(44.dp), tint = Color.White)
        }
        when {
            vm.busy -> {
                if (vm.progressText.isNotEmpty())
                    Text(vm.progressText, color = Color.White,
                        style = MaterialTheme.typography.bodyMedium)
                WhitePillButton("取消备份", Icons.Filled.Close, { vm.cancelBackup() })
            }
            vm.backupDone -> {
                if (vm.backupDetail.isNotEmpty())
                    Text(vm.backupDetail, color = Color.White,
                        style = MaterialTheme.typography.bodySmall)
                WhitePillButton("完成", Icons.Filled.Check, { vm.backupDone = false })
            }
            else -> WhitePillButton("一键备份", Icons.Filled.CloudUpload, onStart)
        }
    }
}

@Composable
private fun StatusCard(vm: MainViewModel) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val has = vm.lastBackupMillis > 0 || vm.lastBackupText != "尚未备份"
    val timeText = if (vm.lastBackupMillis > 0)
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(vm.lastBackupMillis))
    else vm.lastBackupText.substringBefore(" ·")
    Column(Modifier.fillMaxWidth().glass()
        .clickable { vm.statusExpanded = !vm.statusExpanded }.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (vm.busy) Icons.Filled.CloudUpload
                else if (has) Icons.Filled.CheckCircle else Icons.Filled.Info, null,
                Modifier.size(40.dp), tint = if (has && !vm.busy) Success else Primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(if (vm.busy) "正在备份…" else if (has) "上次备份" else "尚未备份",
                    style = MaterialTheme.typography.titleMedium)
                if (has) Text(listOf(timeText, vm.lastBackupSize, vm.lastBackupResult)
                    .filter { it.isNotEmpty() }.joinToString(" · "), color = TextSub)
                else if (vm.backupDetail.isNotEmpty())
                    Text(vm.backupDetail, color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(if (vm.statusExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
        }
        if (vm.statusExpanded) {
            Spacer(Modifier.height(8.dp))
            if (vm.lastBackupName.isNotEmpty())
                Text(vm.lastBackupName, style = MaterialTheme.typography.bodySmall)
            if (vm.lastBackupSha.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("SHA-256: ${vm.lastBackupSha}", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = TextSub)
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(vm.lastBackupSha)); copied = true
                    }) { Text(if (copied) "已复制" else "复制") }
                }
            }
            if (vm.backupDetail.isNotEmpty())
                Text(vm.backupDetail, style = MaterialTheme.typography.bodySmall)
            vm.backupItems.forEach {
                Text("${if (it.ok) "✅" else "❌"} ${labelOf(it.type)}：${it.detail}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal fun labelOf(type: String): String = when (type) {
    "apk" -> "应用"; "contacts" -> "通讯录"; "calllog" -> "通话记录"
    "media" -> "照片/文件"; "calendar" -> "日历"; "settings" -> "系统设置"
    "launcher" -> "桌面清单"; "appdata" -> "应用数据"; else -> type
}

@Composable
private fun CheckRow(label: String, icon: ImageVector, tint: Color, checked: Boolean,
                     sub: String = "", onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, role = Role.Checkbox, onValueChange = onChange).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        IconTile(icon, tint, Modifier.padding(horizontal = 12.dp))
        Column(Modifier.weight(1f)) {
            Text(label)
            if (sub.isNotEmpty()) Text(sub, color = TextSub,
                style = MaterialTheme.typography.bodySmall)
        }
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
