package cc.huxiao.backup.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.Alignment
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.restore.RestoreManager
import cc.huxiao.backup.shizuku.ShizukuInstaller

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RestoreScreen(vm: MainViewModel, modifier: Modifier) {
    val ctx = LocalContext.current
    // 状态全在 ViewModel，切 tab 不丢、打开备份包的协程不随页面取消
    val pkg = vm.restorePkg
    val error = vm.restoreError
    val opening = vm.restoreOpening
    val recent = vm.recentBackups
    var pendingDelete by remember { mutableStateOf<cc.huxiao.backup.RecentBackup?>(null) }

    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.openRestorePackage(uri) }
    // 手动上传本地备份：选任意本地 .zip/.zip.enc，上传前逐个已配置目标查重
    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.manualUpload(uri) }

    LaunchedEffect(vm.busy) { vm.loadRecentBackups(); vm.refreshShizuku(); vm.refreshCacheSize() }

    // 恢复前台服务进度通知权限（Android 13+）；备份页已申请过则直接通过
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33)
            notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PageHeader("恢复")
        // 一键恢复：点击直接列本地备份包，点恢复打开
        var showLocal by rememberSaveable { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().glass().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.FolderOpen, Secondary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("一键恢复", style = MaterialTheme.typography.titleMedium)
                    Text("本地备份包 · 共 ${recent.size} 个", color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
                GradientPill(if (showLocal) "收起" else "查看本地备份", {
                    showLocal = !showLocal
                    if (showLocal) vm.loadRecentBackups()
                }, enabled = !opening && !vm.restoreBusy)
            }
            AnimatedVisibility(showLocal) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (recent.isEmpty())
                        Text("暂无本地备份包，可选择其他文件恢复", color = TextSub,
                            style = MaterialTheme.typography.bodySmall)
                    recent.forEach { b ->
                        Row(Modifier.fillMaxWidth().glass(18).padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            IconTile(Icons.Filled.History, Primary)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(b.time)
                                Text(b.name, color = TextSub,
                                    style = MaterialTheme.typography.bodySmall)
                                Text(b.size, color = TextSub,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            GradientPill("恢复", { vm.openRestorePackage(b.uri) },
                                enabled = !opening && !vm.restoreBusy)
                            Box {
                                var menuOpen by remember { mutableStateOf(false) }
                                IconButton(onClick = { menuOpen = true },
                                    enabled = !vm.manualUploadBusy && !opening && !vm.restoreBusy) {
                                    Icon(Icons.Filled.MoreVert, "更多操作")
                                }
                                DropdownMenu(expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false }) {
                                    DropdownMenuItem(
                                        text = { Text("上传到网盘") },
                                        leadingIcon = { Icon(Icons.Filled.CloudUpload, null) },
                                        onClick = { menuOpen = false; vm.manualUpload(b.uri) })
                                    DropdownMenuItem(
                                        text = { Text("删除本地备份") },
                                        leadingIcon = { Icon(Icons.Filled.Delete, null) },
                                        enabled = !vm.busy,
                                        onClick = { menuOpen = false; pendingDelete = b })
                                }
                            }
                        }
                    }
                    TextButton(onClick = {
                        zipLauncher.launch(arrayOf("application/zip",
                            "application/octet-stream", "*/*"))
                    }, enabled = !opening && !vm.restoreBusy) {
                        Text("选择其他备份文件（.zip / .zip.enc）")
                    }
                }
            }
        }
        if (vm.localDeleteText.isNotEmpty())
            Text(vm.localDeleteText, color = TextSub, style = MaterialTheme.typography.bodySmall)
        pendingDelete?.let { b ->
            AlertDialog(onDismissRequest = { pendingDelete = null },
                title = { Text("删除本地备份？") },
                text = { Text("${b.name}（${b.size}）将从本机删除，网盘上的副本不受影响。" +
                    "注意：若它是增量备份的基础包，删掉后后续增量包将无法拼齐恢复。") },
                confirmButton = {
                    TextButton(onClick = { vm.deleteLocalBackup(b); pendingDelete = null }) {
                        Text("删除")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) { Text("取消") }
                })
        }
        SectionTitle("云端恢复")
        if (vm.pendingDecryptUri != null) {
            var pwd by remember { mutableStateOf("") }
            var showPwd by remember { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { vm.pendingDecryptUri = null },
                title = { Text("加密备份包") },
                text = {
                    Column {
                        Text("输入备份时设置的密码解密。")
                        OutlinedTextField(pwd, { pwd = it }, singleLine = true,
                            placeholder = { Text("备份密码") },
                            visualTransformation = if (showPwd)
                                androidx.compose.ui.text.input.VisualTransformation.None
                                else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showPwd = !showPwd }) {
                                    Icon(if (showPwd) Icons.Filled.VisibilityOff
                                        else Icons.Filled.Visibility,
                                        if (showPwd) "隐藏密码" else "显示密码")
                                }
                            })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { vm.openRestorePackageWithPassword(pwd) },
                        enabled = pwd.isNotEmpty()) { Text("解密打开") }
                },
                dismissButton = {
                    TextButton(onClick = { vm.pendingDecryptUri = null }) { Text("取消") }
                })
        }
        // 手动上传选目的地：多个网盘配置时勾选
        if (vm.manualDestOptions.isNotEmpty()) {
            val picked = remember(vm.manualDestOptions) {
                mutableStateMapOf<String, Boolean>().apply {
                    vm.manualDestOptions.forEach { put(it, true) } } }
            AlertDialog(onDismissRequest = { vm.confirmManualDest(null) },
                title = { Text("上传到哪里？") },
                text = {
                    Column {
                        vm.manualDestOptions.forEach { label ->
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { picked[label] = !(picked[label] ?: false) }) {
                                Checkbox(checked = picked[label] ?: false,
                                    onCheckedChange = { picked[label] = it })
                                Text(label)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        vm.confirmManualDest(picked.filterValues { it }.keys) }) {
                        Text("开始上传") }
                },
                dismissButton = {
                    TextButton(onClick = { vm.confirmManualDest(null) }) { Text("取消") }
                })
        }
        // 手动上传冲突：服务端同名不同大小，覆盖/跳过/取消
        if (vm.manualConflicts.isNotEmpty()) {
            AlertDialog(onDismissRequest = { vm.resolveManualConflicts(null) },
                title = { Text("服务端已有同名文件") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        vm.manualConflicts.forEach { Text(it) }
                        Text("覆盖会用本地文件替换服务端文件；跳过则保留服务端文件，" +
                            "其余目标照常上传。", color = TextSub,
                            style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { vm.resolveManualConflicts(true) }) {
                        Text("覆盖服务端文件")
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { vm.resolveManualConflicts(false) }) {
                            Text("跳过冲突项")
                        }
                        TextButton(onClick = { vm.resolveManualConflicts(null) }) {
                            Text("取消")
                        }
                    }
                })
        }
        // WebDAV 恢复：列出远程备份包，下载后打开
        Column(Modifier.fillMaxWidth().glass().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.Cloud, Primary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("从 WebDAV 恢复", style = MaterialTheme.typography.titleMedium)
                    Text("地址/账号在设置页配置", color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { vm.loadWebDavFiles() },
                    enabled = !vm.webDavBusy && !opening && !vm.restoreBusy) {
                    Text(if (vm.webDavBusy) "处理中…" else "列出备份")
                }
            }
            if (vm.webDavStatus.isNotEmpty())
                Text(vm.webDavStatus, style = MaterialTheme.typography.bodySmall, color = TextSub)
            vm.webDavFiles.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.bodySmall)
                        Text(android.text.format.Formatter.formatShortFileSize(ctx, f.size),
                            color = TextSub, style = MaterialTheme.typography.bodySmall)
                    }
                    GradientPill("下载恢复", { vm.downloadWebDavAndOpen(f) },
                        enabled = !vm.webDavBusy && !opening && !vm.restoreBusy)
                }
            }
        }
        // SMB 恢复：列出 Windows 共享上的备份包，下载后打开
        Column(Modifier.fillMaxWidth().glass().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.Computer, Cyan)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("从 SMB 恢复", style = MaterialTheme.typography.titleMedium)
                    Text("服务器/共享在设置页配置", color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { vm.loadSmbFiles() },
                    enabled = !vm.smbBusy && !opening && !vm.restoreBusy) {
                    Text(if (vm.smbBusy) "处理中…" else "列出备份")
                }
            }
            if (vm.smbStatus.isNotEmpty())
                Text(vm.smbStatus, style = MaterialTheme.typography.bodySmall, color = TextSub)
            vm.smbFiles.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.bodySmall)
                        Text(android.text.format.Formatter.formatShortFileSize(ctx, f.size),
                            color = TextSub, style = MaterialTheme.typography.bodySmall)
                    }
                    GradientPill("下载恢复", { vm.downloadSmbAndOpen(f) },
                        enabled = !vm.smbBusy && !opening && !vm.restoreBusy)
                }
            }
        }
        // S3 恢复：列出对象存储上的备份包，Range 断点续传下载后打开
        Column(Modifier.fillMaxWidth().glass().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.CloudUpload, Secondary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("从 S3 恢复", style = MaterialTheme.typography.titleMedium)
                    Text("Endpoint/Bucket 在设置页配置", color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { vm.loadS3Files() },
                    enabled = !vm.s3Busy && !opening && !vm.restoreBusy) {
                    Text(if (vm.s3Busy) "处理中…" else "列出备份")
                }
            }
            if (vm.s3Status.isNotEmpty())
                Text(vm.s3Status, style = MaterialTheme.typography.bodySmall, color = TextSub)
            vm.s3Files.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.bodySmall)
                        Text(android.text.format.Formatter.formatShortFileSize(ctx, f.size),
                            color = TextSub, style = MaterialTheme.typography.bodySmall)
                    }
                    GradientPill("下载恢复", { vm.downloadS3AndOpen(f) },
                        enabled = !vm.s3Busy && !opening && !vm.restoreBusy)
                }
            }
        }
        SectionTitle("手动上传")
        // 手动上传本地备份：已备份好的文件补传到已配置网盘，上传前查重
        Column(Modifier.fillMaxWidth().glass().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.CloudUpload, Cyan)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("手动上传本地备份", style = MaterialTheme.typography.titleMedium)
                    Text("传到已配置的 WebDAV/SMB/S3；服务端已有相同文件自动跳过，" +
                        "同名不同大小会先问你。备份记录的更多菜单也可直接上传",
                        color = TextSub, style = MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedButton(onClick = {
                uploadLauncher.launch(arrayOf("application/zip",
                    "application/octet-stream", "*/*"))
            }, enabled = !vm.manualUploadBusy && !opening && !vm.restoreBusy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Icon(Icons.Filled.UploadFile, null)
                Spacer(Modifier.width(8.dp))
                Text(if (vm.manualUploadBusy) "处理中…" else "选择本地备份文件上传")
            }
            if (vm.manualUploadBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${vm.manualUploadPercent}%",
                        style = MaterialTheme.typography.headlineMedium, color = Primary)
                    Spacer(Modifier.width(12.dp))
                    Text(vm.manualUploadText, color = TextSub,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { vm.cancelManualUpload() }) { Text("取消") }
                }
                LinearProgressIndicator(progress = vm.manualUploadPercent / 100f,
                    modifier = Modifier.fillMaxWidth())
            }
            if (vm.manualUploadResult.isNotEmpty())
                Text(vm.manualUploadResult, style = MaterialTheme.typography.bodySmall,
                    color = TextSub)
        }
        if (opening) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${vm.openPercent}%", style = MaterialTheme.typography.headlineMedium,
                    color = Primary)
                Spacer(Modifier.width(12.dp))
                Text(vm.openText.ifEmpty { "正在打开备份包…" }, color = TextSub,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { vm.cancelRestore() }) { Text("取消") }
            }
            LinearProgressIndicator(progress = vm.openPercent / 100f,
                modifier = Modifier.fillMaxWidth())
        }
        if (error.isNotEmpty()) Text("❌ $error", color = MaterialTheme.colorScheme.error)
        if (vm.restoreDetail.isNotEmpty()) Text("❌ ${vm.restoreDetail}", color = MaterialTheme.colorScheme.error)

        pkg?.let { p ->
            Column(Modifier.fillMaxWidth().glass(24).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val device = p.manifest.optJSONObject("device")
            Text("设备：${device?.optString("manufacturer") ?: "?"} ${device?.optString("model") ?: "?"} · " +
                "Android ${device?.optString("android_version") ?: "?"} · 备份于 ${p.manifest.optString("created_at")}")

            // 恢复向导：权限/前置条件缺失一次性提示
            if (vm.restoreHints.isNotEmpty()) {
                Text("恢复前请先处理：", style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error)
                vm.restoreHints.forEach { hint ->
                    Text("• $hint", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }

            // APK 恢复
            val apkItem = p.items.firstOrNull { it.type == "apk" }
            if (apkItem != null && apkItem.ok) {
                val mains = (0 until apkItem.entries.length())
                    .map { apkItem.entries.getJSONObject(it) }
                    .filter { !it.optBoolean("isSplit") }
                val n = mains.size
                Text("应用：$n 个 APK")
                if (!RestoreManager.canInstallApps(ctx)) {
                    Button(onClick = { ctx.startActivity(RestoreManager.unknownSourceSettings(ctx)) }) {
                        Text("允许安装未知应用")
                    }
                }
                // Shizuku 静默批量安装（未就绪时降级为下方逐个安装）
                Text(ShizukuInstaller.statusText(vm.shizukuState),
                    style = MaterialTheme.typography.bodySmall, color = TextSub)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.startShizukuInstall(p) },
                        enabled = vm.shizukuState == ShizukuInstaller.State.READY &&
                            !vm.installBusy && !opening) {
                        Text(if (vm.installBusy) "静默安装中…" else "Shizuku 一键全部安装")
                    }
                    if (vm.shizukuState != ShizukuInstaller.State.READY) {
                        OutlinedButton(onClick = { vm.requestShizuku() }, enabled = !vm.installBusy) {
                            Text(when (vm.shizukuState) {
                                ShizukuInstaller.State.NOT_GRANTED -> "申请 Shizuku 授权"
                                ShizukuInstaller.State.NOT_INSTALLED -> "未安装 Shizuku"
                                else -> "打开 Shizuku"
                            })
                        }
                    }
                    if (vm.installFailures.isNotEmpty() && !vm.installBusy) {
                        OutlinedButton(onClick = { vm.startShizukuInstall(p, retryOnly = true) }) {
                            Text("重试失败的 ${vm.installFailures.size} 个")
                        }
                    }
                }
                if (vm.installBusy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${vm.installPercent}%", style = MaterialTheme.typography.headlineMedium,
                            color = Primary)
                        Spacer(Modifier.width(12.dp))
                        Text(vm.installText, color = TextSub,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { vm.cancelRestore() }) { Text("取消") }
                    }
                    LinearProgressIndicator(progress = vm.installPercent / 100f,
                        modifier = Modifier.fillMaxWidth())
                }
                if (vm.installSummary.isNotEmpty())
                    Text(vm.installSummary, style = MaterialTheme.typography.bodySmall)
                vm.installFailures.forEach { f ->
                    Text("❌ $f", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        if (vm.apkInstallIdx < n) {
                            val e = mains[vm.apkInstallIdx]
                            try {
                                val f = java.io.File(p.dir, e.getString("path"))
                                if (!f.exists()) throw IllegalStateException("APK 文件不存在：${f.name}")
                                vm.apkToInstall = f
                                RestoreManager.installApk(ctx, f)
                                vm.restoreError = ""
                            } catch (ex: Exception) {
                                vm.restoreError = "安装 ${e.optString("label")} 失败：${ex.message}"
                            }
                            vm.apkInstallIdx++
                        }
                    }, enabled = RestoreManager.canInstallApps(ctx) && vm.apkInstallIdx < n && !vm.installBusy && !opening) {
                        Text(if (vm.apkInstallIdx < n) "安装下一个（${vm.apkInstallIdx + 1}/$n）" else "已完成")
                    }
                    TextButton(onClick = { vm.apkInstallIdx = 0 }) { Text("从头开始") }
                }
                Text("说明：Shizuku 就绪时可一键静默装完全部（含 split）；未就绪时逐个安装主包，split 由系统自动带上。",
                    style = MaterialTheme.typography.bodySmall)
            }

            // 一键分项恢复（后台线程执行，见 MainViewModel.startRestore）
            GradientButton(if (vm.restoreBusy) "恢复中…" else "恢复通讯录 / 通话 / 日历 / 设置 / 媒体",
                Icons.Filled.Restore, { vm.startRestore(p) }, enabled = !vm.restoreBusy && !opening)
            if (vm.restoreBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${vm.restorePercent}%", style = MaterialTheme.typography.headlineMedium,
                        color = Primary)
                    Spacer(Modifier.width(12.dp))
                    Text(vm.restoreProgressText, color = TextSub,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { vm.cancelRestore() }) { Text("取消") }
                }
                LinearProgressIndicator(progress = vm.restorePercent / 100f,
                    modifier = Modifier.fillMaxWidth())
            }

            // 桌面清单（手动对照，不自动恢复布局/小部件）
            val launcherItem = p.items.firstOrNull { it.type == "launcher" }
            if (launcherItem != null && launcherItem.ok) {
                var showLauncher by remember { mutableStateOf(false) }
                TextButton(onClick = { showLauncher = !showLauncher }) {
                    Text(if (showLauncher) "收起桌面清单" else "查看桌面清单（手动对照摆放）")
                }
                if (showLauncher) {
                    val text = remember(p) {
                        runCatching {
                            val o = org.json.JSONObject(
                                java.io.File(p.dir, "launcher.json").readText())
                            val sb = StringBuilder()
                            sb.append("默认桌面：").append(o.optString("default_launcher")).append("\n")
                            sb.append(o.optString("layout_note")).append("\n")
                            val note = o.optString("shortcut_note")
                            if (note.isNotEmpty()) sb.append(note).append("\n")
                            val apps = o.optJSONArray("apps")
                            if (apps != null) for (i in 0 until apps.length()) {
                                val a = apps.getJSONObject(i)
                                sb.append("• ").append(a.optString("label"))
                                    .append("（").append(a.optString("package")).append("）\n")
                            }
                            sb.toString()
                        }.getOrDefault("桌面清单读取失败")
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall, color = TextSub)
                }
            }
            vm.restoreResults.forEach { r ->
                val mark = if (r.ok) "✅" else "❌"
                Text("$mark ${labelOf(r.type)}：${r.detail}", style = MaterialTheme.typography.bodySmall)
            }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

