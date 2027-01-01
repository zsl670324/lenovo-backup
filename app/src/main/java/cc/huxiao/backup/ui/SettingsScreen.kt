package cc.huxiao.backup.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.backup.SettingsBackup
import cc.huxiao.backup.shizuku.ShizukuInstaller

@Composable
fun SettingsScreen(vm: MainViewModel, modifier: Modifier) {
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var showCloud by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showHelp || showCloud) { showHelp = false; showCloud = false }
    if (showHelp) {
        HelpScreen(vm, modifier) { showHelp = false }
        return
    }
    if (showCloud) {
        CloudScreen(vm, modifier) { showCloud = false }
        return
    }
    LaunchedEffect(Unit) { vm.refreshShizuku(); vm.refreshCacheSize(); vm.refreshTaskHistory() }
    val ctx = LocalContext.current
    val destLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val name = androidx.documentfile.provider.DocumentFile
                .fromTreeUri(ctx, uri)?.name ?: "自选目录"
            vm.setDestTree(uri, name)
        }
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PageHeader("设置")
        var dialogSection by rememberSaveable { mutableStateOf("") }
        // 顶部状态卡 + 单列横向长条卡片：8 个入口一屏全见，副标题完整显示
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Accent).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("虎啸备份", color = Color.White,
                style = MaterialTheme.typography.titleLarge)
            Text("备份位置：" + if (vm.destTreeUri == null) "Download/HuxiaoBackup/"
                else vm.destLabel,
                color = Color.White.copy(alpha = 0.9f),
                style = MaterialTheme.typography.bodySmall)
            Text("网络存储：" + cloudSummary(vm),
                color = Color.White.copy(alpha = 0.9f),
                style = MaterialTheme.typography.bodySmall)
        }
        SettingBar(Icons.Filled.Download, Secondary, "备份位置",
            if (vm.destTreeUri == null) "/storage/emulated/0/Download/HuxiaoBackup/" else vm.destLabel,
            false, chevron = true) { dialogSection = "storage" }
        SettingBar(Icons.Filled.Cloud, Primary, "网络存储", cloudSummary(vm),
            false, chevron = true) { dialogSection = "cloud" }
        SettingBar(Icons.Filled.Bolt, Cyan, "系统权限", "Shizuku · 修改系统设置 · 后台运行",
            false, chevron = true) { dialogSection = "perm" }
        SettingBar(Icons.Filled.History, Primary, "任务记录",
            if (vm.taskHistory.isEmpty()) "暂无记录" else "最近 ${vm.taskHistory.size} 条备份/恢复",
            false, chevron = true) { dialogSection = "task" }
        SettingBar(Icons.Filled.Settings, Secondary, "配置导入 / 导出",
            "加密配置一键恢复全部设置",
            false, chevron = true) { dialogSection = "config" }
        SettingBar(Icons.Filled.Refresh, Success, "检查更新", "在线更新到最新版",
            false, chevron = true) { dialogSection = "update" }
        SettingBar(Icons.Filled.Folder, Cyan, "临时缓存",
            vm.cacheSizeText.ifEmpty { "计算中…" },
            false, chevron = true) { dialogSection = "cache" }
        SettingBar(Icons.Filled.Info, Success, "使用说明", "功能范围 · 权限用途 · 注意事项",
            false, chevron = true) { dialogSection = "help" }

        if (dialogSection == "storage") SettingDialog("备份位置", { dialogSection = "" }) {
            SettingRow(Icons.Filled.Download, Secondary, "备份位置",
                if (vm.destTreeUri == null) "/storage/emulated/0/Download/HuxiaoBackup/"
                else "自选目录：${vm.destLabel}") {
                OutlinedButton(onClick = { destLauncher.launch(null) }) { Text("选择") }
            }
            if (vm.destTreeUri != null) {
                TextButton(onClick = { vm.setDestTree(null, "") },
                    Modifier.padding(start = 52.dp)) { Text("恢复默认位置") }
            }
        }
        if (dialogSection == "cache") SettingDialog("临时缓存", { dialogSection = "" }) {
            SettingRow(Icons.Filled.Folder, Cyan, "临时缓存",
                vm.cacheSizeText.ifEmpty { "计算中…" }) {
                OutlinedButton(onClick = { vm.clearCacheManual() },
                    enabled = !vm.cacheBusy && !vm.busy && !vm.installBusy &&
                        !vm.restoreBusy && !vm.restoreOpening) {
                    Text(if (vm.cacheBusy) "清理中…" else "清理")
                }
            }
            Text("清理恢复解压、安装暂存等临时文件，不删备份包。",
                style = MaterialTheme.typography.bodySmall, color = TextSub)
        }
        if (dialogSection == "cloud") SettingDialog("网络存储", { dialogSection = "" }) {
            Text(cloudSummary(vm), style = MaterialTheme.typography.bodyMedium)
            Text("WebDAV / SMB / S3 地址、账号与自动上传在网络存储页配置。",
                style = MaterialTheme.typography.bodySmall, color = TextSub)
            GradientPill("进入网络存储", { dialogSection = ""; showCloud = true })
        }
        if (dialogSection == "help") SettingDialog("使用说明", { dialogSection = "" }) {
            Text("功能范围 · 权限用途 · 注意事项 · 崩溃日志",
                style = MaterialTheme.typography.bodyMedium)
            GradientPill("查看使用说明", { dialogSection = ""; showHelp = true })
        }
        if (dialogSection == "perm") SettingDialog("系统权限", { dialogSection = "" }) {
        SettingCard {
            SettingRow(Icons.Filled.Bolt, Primary, "Shizuku 静默安装",
                ShizukuInstaller.statusText(vm.shizukuState)) {
                if (vm.shizukuState != ShizukuInstaller.State.READY) {
                    OutlinedButton(onClick = { vm.requestShizuku() }) {
                        Text(when (vm.shizukuState) {
                            ShizukuInstaller.State.NOT_GRANTED -> "申请授权"
                            ShizukuInstaller.State.NOT_INSTALLED -> "未安装"
                            else -> "打开"
                        })
                    }
                }
            }
            Divider()
            SettingRow(Icons.Filled.Settings, Cyan, "修改系统设置",
                if (SettingsBackup.canWrite(ctx)) "已授权" else "未授权，恢复系统设置前需授权") {
                if (!SettingsBackup.canWrite(ctx)) {
                    OutlinedButton(onClick = {
                        ctx.startActivity(SettingsBackup.writeSettingsIntent(ctx))
                    }) { Text("去授权") }
                }
            }
        }

        SettingCard {
            val pm = ctx.getSystemService(android.os.PowerManager::class.java)
            val batteryOk = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            SettingRow(Icons.Filled.Bolt, Cyan, "后台运行（电池优化）",
                if (batteryOk) "已豁免，后台上传不限速"
                else "未豁免，切后台上传可能被限速到几K") {
                if (!batteryOk) {
                    OutlinedButton(onClick = {
                        runCatching {
                            ctx.startActivity(android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                android.net.Uri.parse("package:" + ctx.packageName)))
                        }.onFailure {
                            runCatching { ctx.startActivity(android.content.Intent(
                                android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                        }
                    }) { Text("申请豁免") }
                }
            }
        }
        }

        if (vm.showAppDataEntry) {
        GroupTitle("应用数据备份密码")
        SettingCard {
            var showAppPwd by rememberSaveable { mutableStateOf(false) }
            val appPwdVisual = if (showAppPwd)
                androidx.compose.ui.text.input.VisualTransformation.None
                else PasswordVisualTransformation()
            val appEyeToggle: @Composable () -> Unit = {
                IconButton(onClick = { showAppPwd = !showAppPwd }) {
                    Icon(if (showAppPwd) Icons.Filled.VisibilityOff
                        else Icons.Filled.Visibility,
                        if (showAppPwd) "隐藏密码" else "显示密码")
                }
            }
            Text("备份应用数据（allowBackup）时，全部可备份应用合并一次备份，系统「完全备份」窗口只弹一次，" +
                "输入这里预设的密码并点「备份我的数据」即可（系统限制：密码只能在弹窗里手输，无法预填）。恢复应用数据时系统弹窗同样只输一次这个密码。" +
                "密码经 AndroidKeyStore 加密存本地。",
                style = MaterialTheme.typography.bodySmall, color = TextSub)
            OutlinedTextField(vm.appDataPassword, { vm.appDataPassword = it },
                Modifier.fillMaxWidth(),
                placeholder = { Text("预设应用数据备份密码") }, singleLine = true,
                visualTransformation = appPwdVisual, trailingIcon = appEyeToggle)
            OutlinedTextField(vm.appDataPasswordConfirm, { vm.appDataPasswordConfirm = it },
                Modifier.fillMaxWidth(),
                placeholder = { Text("再次输入确认") }, singleLine = true,
                visualTransformation = appPwdVisual, trailingIcon = appEyeToggle,
                isError = vm.appDataPasswordConfirm.isNotEmpty() &&
                    vm.appDataPassword != vm.appDataPasswordConfirm)
            if (vm.appDataPasswordConfirm.isNotEmpty() &&
                vm.appDataPassword != vm.appDataPasswordConfirm)
                Text("两次输入不一致，点眼睛可显示明文核对。",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.saveAppDataPassword() },
                    enabled = vm.appDataPassword == vm.appDataPasswordConfirm) {
                    Text("保存预设密码")
                }
            }
            if (vm.appDataPasswordStatus.isNotEmpty())
                Text(vm.appDataPasswordStatus,
                    style = MaterialTheme.typography.bodySmall, color = TextSub)
        }

        }
        if (dialogSection == "task") SettingDialog("任务记录", { dialogSection = "" }) { TaskHistorySection(vm, embedded = true) }
        if (dialogSection == "config") SettingDialog("配置导入 / 导出", { dialogSection = "" }) { ConfigSection(vm, embedded = true) }
        if (dialogSection == "update") SettingDialog("检查更新", { dialogSection = "" }) {
            UpdateRow(vm)
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** 设置弹框：点击横向卡片弹出详情，不再下拉展开 */
@Composable
private fun SettingDialog(title: String, onDismiss: () -> Unit,
                          content: @Composable ColumnScope.() -> Unit) {
    GlassAlertDialog(onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}

/** 网盘入口摘要：各目标配置/自动上传状态 */
private fun cloudSummary(vm: MainViewModel): String {
    fun part(name: String, configured: Boolean, auto: Boolean) =
        name + when { auto && configured -> " 自动上传"; configured -> " 已配置"; else -> " 未配置" }
    return listOf(
        part("WebDAV", vm.webDavUrl.isNotBlank(), vm.webDavAutoUpload),
        part("SMB", vm.smbHost.isNotBlank(), vm.smbAutoUpload),
        part("S3", vm.s3Bucket.isNotBlank(), vm.s3AutoUpload)
    ).joinToString(" · ")
}

/** 网盘备份二级页：WebDAV/SMB/S3 集合一处 */
@Composable
private fun CloudScreen(vm: MainViewModel, modifier: Modifier, onBack: () -> Unit) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") }
            Text("网络存储", style = MaterialTheme.typography.headlineSmall)
        }
        WebDavSection(vm)
        SmbSection(vm)
        S3Section(vm)
        Spacer(Modifier.height(16.dp))
    }
}


/** 设置入口长条卡片：左图标右文案，副标题完整显示不截断 */
@Composable
private fun SettingBar(icon: ImageVector, tint: Color, title: String, sub: String,
                       expanded: Boolean, chevron: Boolean = false,
                       onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().glass().clickable(onClick = onClick)
        .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, tint)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, color = TextMain, style = MaterialTheme.typography.titleMedium)
            Text(sub, color = TextSub, style = MaterialTheme.typography.bodySmall)
        }
        Icon(when {
            chevron -> Icons.Filled.ChevronRight
            expanded -> Icons.Filled.ExpandLess
            else -> Icons.Filled.ExpandMore
        }, null, tint = TextSub)
    }
}

@Composable
private fun SettingCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().shadow(4.dp, RoundedCornerShape(22.dp),
            ambientColor = Color(0xFF375AA8), spotColor = Color(0xFF375AA8))
        .clip(RoundedCornerShape(22.dp)).background(Color.White)
        .border(1.dp, GlassEdge, RoundedCornerShape(22.dp))
        .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

@Composable
private fun Divider() {
    HorizontalDivider(Modifier.padding(start = 52.dp), color = TextSub.copy(alpha = 0.15f))
}

@Composable
private fun SettingRow(icon: ImageVector, tint: androidx.compose.ui.graphics.Color,
                       title: String, sub: String,
                       action: @Composable () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, tint)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(sub, color = TextSub, style = MaterialTheme.typography.bodySmall)
        }
        action()
    }
}

@Composable
private fun GroupTitle(text: String) = SectionTitle(text)

@Composable
private fun UpdateRow(vm: MainViewModel) {
    val context = LocalContext.current
    val current = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.8.4"
        } catch (e: Exception) { "1.8.4" }
    }
    Column {
        SettingRow(Icons.Filled.Refresh, Primary, "检查更新", "当前 v$current") {
            OutlinedButton(onClick = { vm.checkUpdate(current) }, enabled = !vm.updateChecking) {
                Text(if (vm.updateChecking) "检查中…" else "检查")
            }
        }
        if (vm.updateStatus.isNotEmpty())
            Text(vm.updateStatus, Modifier.padding(start = 52.dp, top = 4.dp),
                style = MaterialTheme.typography.bodySmall)
    }
}

/** 崩溃日志：闪退/备份失败堆栈，查看后可复制发给开发者定位 */
@Composable
private fun CrashLogRow(vm: MainViewModel) {
    var show by rememberSaveable { mutableStateOf(false) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    LaunchedEffect(Unit) { vm.refreshCrashLog() }
    SettingRow(Icons.Filled.BugReport, Cyan, "崩溃日志",
        if (vm.crashLogText.isEmpty()) "无记录" else "有记录，点查看可复制") {
        OutlinedButton(onClick = { vm.refreshCrashLog(); show = true }) { Text("查看") }
    }
    if (show) {
        GlassAlertDialog(onDismissRequest = { show = false },
            title = { Text("崩溃日志") },
            text = {
                Text(vm.crashLogText.ifEmpty { "无记录" },
                    Modifier.heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall)
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(vm.crashLogText))
                }, enabled = vm.crashLogText.isNotEmpty()) { Text("复制") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.clearCrashLog() },
                        enabled = vm.crashLogText.isNotEmpty()) { Text("清除") }
                    TextButton(onClick = { show = false }) { Text("关闭") }
                }
            })
    }
}

/** 配置导出/导入：AES-256 加密文件，新装 App 输密码一键恢复全部配置 */
@Composable
private fun ConfigSection(vm: MainViewModel, embedded: Boolean = false) {
    var mode by rememberSaveable { mutableStateOf("") } // export / import
    var pwd by rememberSaveable { mutableStateOf("") }
    var pwd2 by rememberSaveable { mutableStateOf("") }
    var pendingUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val cloudPicked = remember { mutableStateMapOf<String, Boolean>() }
    var cloudImportPicked by remember { mutableStateOf("") }
    var cloudImportFile by remember { mutableStateOf("") }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) pendingUri = uri else mode = "" }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pendingUri = uri else mode = "" }
    var configOpen by rememberSaveable { mutableStateOf(embedded) }
    SettingCard {
        if (!embedded) Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clickable { configOpen = !configOpen }) {
            Box(Modifier.weight(1f)) {
                SettingRow(Icons.Filled.Settings, Primary, "配置导出 / 导入",
                    "加密导出全部配置（网盘/S3/密码等），新装 App 导入一键恢复")
            }
            Icon(if (configOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
        }
        AnimatedVisibility(configOpen) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(modifier = Modifier.weight(1f),
                onClick = { mode = "export"; pwd = ""; pwd2 = ""
                exportLauncher.launch("huxiao-backup-config.enc") }) { Text("导出配置", maxLines = 1) }
            OutlinedButton(modifier = Modifier.weight(1f),
                onClick = { mode = "import"; pwd = ""
                importLauncher.launch(arrayOf("*/*")) }) { Text("导入配置", maxLines = 1) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(modifier = Modifier.weight(1f),
                onClick = { mode = "cloud"; pwd = ""; pwd2 = "" }) {
                Text("上传云端", maxLines = 1) }
            OutlinedButton(modifier = Modifier.weight(1f),
                onClick = { mode = "cloudImport"; pwd = ""; pwd2 = "" }) {
                Text("从云端导入", maxLines = 1) }
        }
        if (vm.configStatus.isNotEmpty())
            Text(vm.configStatus, style = MaterialTheme.typography.bodySmall, color = TextSub)
        }
        }
    }
    if (mode == "cloud" || mode == "cloudImport" || (pendingUri != null && mode.isNotEmpty())) {
        GlassAlertDialog(onDismissRequest = { pendingUri = null; mode = "" },
            title = { Text(when (mode) { "export" -> "设置导出密码"; "cloud" -> "上传配置到云端"; "cloudImport" -> "从云端导入配置"; else -> "输入导入密码" }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(pwd, { pwd = it }, Modifier.fillMaxWidth(),
                        placeholder = { Text("密码") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation())
                    if (mode == "export" || mode == "cloud") OutlinedTextField(pwd2, { pwd2 = it },
                        Modifier.fillMaxWidth(), placeholder = { Text("再次输入确认") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        isError = pwd2.isNotEmpty() && pwd != pwd2)
                    if (mode == "cloudImport") {
                        val targets = vm.configCloudTargets()
                        if (targets.isEmpty()) Text("还没有配置网盘，先在网盘备份里配置。",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                        targets.forEach { label ->
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    cloudImportPicked = label; cloudImportFile = ""; vm.loadConfigCloudFiles(label) }) {
                                RadioButton(selected = cloudImportPicked == label,
                                    onClick = { cloudImportPicked = label; cloudImportFile = ""
                                        vm.loadConfigCloudFiles(label) })
                                Text(label)
                            }
                        }
                    }
                    if (mode == "cloudImport" && vm.configCloudFilesLabel == cloudImportPicked) {
                        if (vm.configCloudFiles.isEmpty())
                            Text("该云端暂无配置文件（或读取中…）",
                                style = MaterialTheme.typography.bodySmall)
                        vm.configCloudFiles.forEach { fn ->
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    cloudImportFile = fn }) {
                                RadioButton(selected = cloudImportFile == fn,
                                    onClick = { cloudImportFile = fn })
                                Text(fn, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (mode == "cloud") {
                        val targets = vm.configCloudTargets()
                        if (targets.isEmpty()) Text("还没有配置网盘，先在网盘备份里配置。",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                        targets.forEach { label ->
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    cloudPicked[label] = !(cloudPicked[label] ?: true) }) {
                                Checkbox(checked = cloudPicked[label] ?: true,
                                    onCheckedChange = { cloudPicked[label] = it })
                                Text(label)
                            }
                        }
                    }
                    Text("密码忘记无法恢复配置。", color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (mode == "cloudImport") {
                        vm.importConfigFromCloud(cloudImportPicked, pwd, cloudImportFile)
                    } else if (mode == "cloud") {
                        val sel = vm.configCloudTargets()
                            .filter { cloudPicked[it] ?: true }.toSet()
                        vm.uploadConfigToCloud(pwd, sel)
                    } else {
                        val uri = pendingUri!!
                        if (mode == "export") vm.exportConfig(uri, pwd)
                        else vm.importConfig(uri, pwd)
                    }
                    pendingUri = null; mode = ""; pwd = ""; pwd2 = ""
                }, enabled = pwd.isNotEmpty() &&
                    (mode == "import" || mode == "cloudImport" || pwd == pwd2) &&
                    (mode != "cloud" || vm.configCloudTargets()
                        .any { cloudPicked[it] ?: true }) &&
                    (mode != "cloudImport" || (cloudImportPicked.isNotEmpty() && cloudImportFile.isNotEmpty()))) {
                    Text(when (mode) { "export" -> "导出"; "cloud" -> "上传"; "cloudImport" -> "导入恢复"; else -> "导入恢复" }) }
            },
            dismissButton = {
                TextButton(onClick = { pendingUri = null; mode = "" }) { Text("取消") }
            })
    }
}

@Composable
private fun WebDavSection(vm: MainViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingCard {
        Row(Modifier.fillMaxWidth().clickable { open = !open },
            verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Filled.Cloud, Primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("WebDAV 备份", style = MaterialTheme.typography.titleMedium)
                Text(if (vm.webDavUrl.isBlank()) "未配置"
                    else if (vm.webDavAutoUpload) "已配置 · 自动上传开" else "已配置",
                    color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                tint = TextSub)
        }
        AnimatedVisibility(open) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(vm.webDavUrl, { vm.webDavUrl = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("地址，如 https://dav.jianguoyun.com/dav/备份/") },
                    singleLine = true)
                OutlinedTextField(vm.webDavUser, { vm.webDavUser = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("账号") }, singleLine = true)
                OutlinedTextField(vm.webDavPassword, { vm.webDavPassword = it },
                    Modifier.fillMaxWidth(),
                    placeholder = { Text("密码（坚果云用应用密码）") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("备份完成自动上传", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = vm.webDavAutoUpload,
                        onCheckedChange = { vm.webDavAutoUpload = it; vm.saveWebDav() })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.saveWebDav() }, enabled = !vm.webDavBusy) {
                        Text("保存")
                    }
                    OutlinedButton(onClick = { vm.testWebDav() }, enabled = !vm.webDavBusy) {
                        Text(if (vm.webDavBusy) "处理中…" else "测试连接")
                    }
                }
                if (vm.webDavStatus.isNotEmpty())
                    Text(vm.webDavStatus, style = MaterialTheme.typography.bodySmall, color = TextSub)
            }
        }
    }
}

@Composable
private fun SmbSection(vm: MainViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingCard {
        Row(Modifier.fillMaxWidth().clickable { open = !open },
            verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Filled.Computer, Cyan)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("SMB 备份", style = MaterialTheme.typography.titleMedium)
                Text(if (vm.smbHost.isBlank()) "未配置"
                    else if (vm.smbAutoUpload) "已配置 · 自动上传开" else "已配置",
                    color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                tint = TextSub)
        }
        AnimatedVisibility(open) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(vm.smbHost, { vm.smbHost = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("服务器 IP/主机名，如 192.168.1.100") },
                    singleLine = true)
                OutlinedTextField(vm.smbShare, { vm.smbShare = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("共享名，如 手机备份") }, singleLine = true)
                OutlinedTextField(vm.smbSubDir, { vm.smbSubDir = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("子目录（可选），如 backup/2026") }, singleLine = true)
                OutlinedTextField(vm.smbUser, { vm.smbUser = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("Windows 账号") }, singleLine = true)
                OutlinedTextField(vm.smbPassword, { vm.smbPassword = it },
                    Modifier.fillMaxWidth(),
                    placeholder = { Text("Windows 密码") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                OutlinedTextField(vm.smbDomain, { vm.smbDomain = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("域（可选，默认空）") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("备份完成自动上传（可与 WebDAV 同开）", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = vm.smbAutoUpload,
                        onCheckedChange = { vm.smbAutoUpload = it; vm.saveSmb() })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.saveSmb() }, enabled = !vm.smbBusy) {
                        Text("保存")
                    }
                    OutlinedButton(onClick = { vm.testSmb() }, enabled = !vm.smbBusy) {
                        Text(if (vm.smbBusy) "处理中…" else "测试连接")
                    }
                }
                if (vm.smbStatus.isNotEmpty())
                    Text(vm.smbStatus, style = MaterialTheme.typography.bodySmall, color = TextSub)
            }
        }
    }
}

@Composable
private fun S3Section(vm: MainViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    SettingCard {
        Row(Modifier.fillMaxWidth().clickable { open = !open },
            verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Filled.CloudUpload, Secondary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("S3 兼容存储", style = MaterialTheme.typography.titleMedium)
                Text(if (vm.s3Bucket.isBlank()) "未配置"
                    else if (vm.s3AutoUpload) "已配置 · 自动上传开" else "已配置",
                    color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                tint = TextSub)
        }
        AnimatedVisibility(open) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("兼容阿里 OSS / 腾讯 COS / 七牛 / MinIO 等 S3 接口；大包分片上传断点续传。",
                    style = MaterialTheme.typography.bodySmall, color = TextSub)
                OutlinedTextField(vm.s3Endpoint, { vm.s3Endpoint = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("Endpoint，如 https://oss-cn-hangzhou.aliyuncs.com") },
                    singleLine = true)
                OutlinedTextField(vm.s3Region, { vm.s3Region = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("Region，如 cn-hangzhou") }, singleLine = true)
                OutlinedTextField(vm.s3Bucket, { vm.s3Bucket = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("Bucket 名称") }, singleLine = true)
                OutlinedTextField(vm.s3Prefix, { vm.s3Prefix = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("前缀目录（可选），如 backup/") }, singleLine = true)
                OutlinedTextField(vm.s3AccessKey, { vm.s3AccessKey = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("AccessKey ID") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                OutlinedTextField(vm.s3SecretKey, { vm.s3SecretKey = it }, Modifier.fillMaxWidth(),
                    placeholder = { Text("SecretKey") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("备份完成自动上传（可与 WebDAV/SMB 同开）", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = vm.s3AutoUpload,
                        onCheckedChange = { vm.s3AutoUpload = it; vm.saveS3() })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.saveS3() }, enabled = !vm.s3Busy) {
                        Text("保存")
                    }
                    OutlinedButton(onClick = { vm.testS3() }, enabled = !vm.s3Busy) {
                        Text(if (vm.s3Busy) "处理中…" else "测试连接")
                    }
                    OutlinedButton(onClick = { vm.cleanupS3Incomplete() }, enabled = !vm.s3Busy) {
                        Text("清理残留分片")
                    }
                }
                if (vm.s3Status.isNotEmpty())
                    Text(vm.s3Status, style = MaterialTheme.typography.bodySmall, color = TextSub)
            }
        }
    }
}

@Composable
private fun TaskHistorySection(vm: MainViewModel, embedded: Boolean = false) {
    var open by rememberSaveable { mutableStateOf(embedded) }
    val ctx = LocalContext.current
    SettingCard {
        if (!embedded) Row(Modifier.fillMaxWidth().clickable { open = !open },
            verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Filled.History, Primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("任务记录", style = MaterialTheme.typography.titleMedium)
                Text(if (vm.taskHistory.isEmpty()) "暂无记录"
                    else "最近 ${vm.taskHistory.size} 条备份/恢复",
                    color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                tint = TextSub)
        }
        AnimatedVisibility(open) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                vm.taskHistory.take(20).forEach { e ->
                    val time = java.text.SimpleDateFormat("MM-dd HH:mm",
                        java.util.Locale.getDefault()).format(java.util.Date(e.timeMillis))
                    val size = if (e.sizeBytes > 0) " · " +
                        android.text.format.Formatter.formatShortFileSize(ctx, e.sizeBytes)
                        else ""
                    Text("${if (e.ok) "✅" else "❌"} $time ${e.kind}$size" +
                        (if (e.name.isNotEmpty()) "\n${e.name}" else "") +
                        (if (e.detail.isNotEmpty()) "\n${e.detail}" else ""),
                        style = MaterialTheme.typography.bodySmall, color = TextSub)
                }
                if (vm.taskHistory.isNotEmpty())
                    TextButton(onClick = { vm.clearTaskHistory() }) { Text("清空记录") }
            }
        }
    }
}

/** 全部说明集中一页：功能范围、权限用途、注意事项。 */
@Composable
private fun HelpScreen(vm: MainViewModel, modifier: Modifier, onBack: () -> Unit) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") }
            Text("使用说明", style = MaterialTheme.typography.headlineSmall)
        }
        HelpSection("功能范围", Icons.Filled.VerifiedUser, Success,
            "能做到：\n" +
            "• 导出应用 APK（含 split APK），Shizuku 静默批量安装（装到主用户，不成分身）\n" +
            "• 通讯录、通话记录、日历导出与恢复，自动去重\n" +
            "• 照片、文件备份与恢复到原位置、原文件名\n" +
            "• 系统设置白名单（铃声/亮度/旋转/息屏/字体缩放等；动画缩放无写权限会跳过）\n" +
            "• 桌面清单导出（应用+可读快捷方式，供手动对照；布局/小部件无法自动恢复）\n" +
            "• 增量备份、AES-256 加密备份包、WebDAV/SMB/S3 备份/恢复（断点续传）、自选目录/USB 备份位置\n" +
            "• allowBackup 应用数据尝试备份（Shizuku，大厂应用基本不支持，失败列明原因）\n\n" +
            "做不到（无 Root 限制）：看不到应用私有数据，聊天记录、应用登录状态、" +
            "WiFi 密码、应用内部设置与游戏进度无法备份，恢复后需重新登录。\n\n" +
            "身份验证器：备份的 APK 不含验证码账号数据。换机或清机前，请先在验证器里" +
            "开启同步或导出账号，并确认新设备能用。")
        HelpSection("权限用途", Icons.Filled.Folder, Cyan,
            "• 通讯录：导出与恢复联系人\n" +
            "• 通话记录：导出与恢复通话历史\n" +
            "• 照片/视频：读取媒体库以备份\n" +
            "• 日历：导出与恢复日历事件\n" +
            "• 修改系统设置：恢复铃声/亮度等公开设置\n" +
            "• 安装未知应用：恢复时逐个安装 APK")
        HelpSection("注意事项", Icons.Filled.Info, Primary,
            "• 备份文件名为 huxiao-backup-<时间戳>.zip（加密为 .zip.enc），" +
            "增量备份的基础包也在备份位置查找，请勿删除。\n" +
            "• 加密密码自设，设置时需二次输入确认（可显示明文核对），忘记无法恢复；加密时自动全量备份。\n" +
            "• 应用数据备份时全部可备份应用合并一次，系统「完全备份」窗口只弹一次，输设置页预设的应用数据密码即可（系统限制无法预填）；预设密码同样二次确认、KeyStore 加密保存。\n" +
            "• WebDAV 兼容坚果云/Alist/群晖等标准 WebDAV（虎啸网盘不是 WebDAV）；" +
            "SMB 兼容 Windows 共享文件夹（填电脑局域网 IP、共享名、Windows 账号密码，" +
            "手机与电脑同一局域网）；两者自动上传可同开，依次上传。" +
            "密码经 AndroidKeyStore 加密存本地，不明文落盘；恢复页可从 WebDAV/SMB/S3 下载备份包，上传/下载断线后下次自动断点续传（WebDAV 服务端不支持 Range 时降级全量重传）。S3 兼容阿里 OSS/腾讯 COS/七牛/MinIO（填 Endpoint/Region/Bucket/AccessKey/SecretKey）。\n" +
            "• Shizuku：手机重启后需重新打开 Shizuku 用无线调试启动（配对只需一次）；" +
            "此前已装成分身的应用请手动卸载分身后重新一键安装。\n" +
            "• 临时缓存是恢复解压、安装暂存等临时文件，备份/恢复后自动清理；" +
            "清理不删备份包，但清理后需重新打开备份包。\n" +
            "• SHA-256：备份包内 manifest.json 含设备信息、各项清单与校验和；" +
            "备份页状态卡展开可查看并复制 zip 的 SHA-256 自行比对，恢复时不自动校验。")
        SettingCard { CrashLogRow(vm) }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun HelpSection(title: String, icon: ImageVector,
                        tint: androidx.compose.ui.graphics.Color, body: String) {
    SettingCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(icon, tint)
            Text(title, Modifier.padding(start = 12.dp),
                style = MaterialTheme.typography.titleMedium)
        }
        Text(body, style = MaterialTheme.typography.bodyMedium)
    }
}
