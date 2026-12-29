package cc.huxiao.backup.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

@Composable
fun RestoreScreen(vm: MainViewModel, modifier: Modifier, onBack: () -> Unit) {
    val ctx = LocalContext.current
    // 状态全在 ViewModel，切 tab 不丢、打开备份包的协程不随页面取消
    val pkg = vm.restorePkg
    val error = vm.restoreError
    val opening = vm.restoreOpening
    val recent = vm.recentBackups

    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.openRestorePackage(uri) }

    LaunchedEffect(vm.busy) { vm.loadRecentBackups(); vm.refreshShizuku(); vm.refreshCacheSize() }

    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PageTitle("恢复备份", onBack)
        Column(Modifier.fillMaxWidth().glass(28).padding(20.dp), Arrangement.spacedBy(12.dp),
            Alignment.CenterHorizontally) {
            Icon(Icons.Filled.FolderOpen, null, Modifier.size(96.dp), tint = Primary)
            GradientButton("选择备份包（.zip）", Icons.Filled.Folder,
                { zipLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                enabled = !opening && !vm.restoreBusy)
        }
        if (opening) {
            Text("正在打开备份包…", color = TextSub, style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (error.isNotEmpty()) Text("❌ $error", color = MaterialTheme.colorScheme.error)
        if (vm.restoreDetail.isNotEmpty()) Text("❌ ${vm.restoreDetail}", color = MaterialTheme.colorScheme.error)

        pkg?.let { p ->
            val device = p.manifest.optJSONObject("device")
            Text("设备：${device?.optString("manufacturer") ?: "?"} ${device?.optString("model") ?: "?"} · " +
                "Android ${device?.optString("android_version") ?: "?"} · 备份于 ${p.manifest.optString("created_at")}")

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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            style = MaterialTheme.typography.bodyMedium)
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            Button(onClick = { vm.startRestore(p) }, enabled = !vm.restoreBusy && !opening) {
                Text(if (vm.restoreBusy) "恢复中…" else "恢复通讯录 / 通话记录 / 媒体")
            }
            if (vm.restoreBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${vm.restorePercent}%", style = MaterialTheme.typography.headlineMedium,
                        color = Primary)
                    Spacer(Modifier.width(12.dp))
                    Text(vm.restoreProgressText, color = TextSub,
                        style = MaterialTheme.typography.bodyMedium)
                }
                LinearProgressIndicator(progress = vm.restorePercent / 100f,
                    modifier = Modifier.fillMaxWidth())
            }

            vm.restoreResults.forEach { r ->
                val mark = if (r.ok) "✅" else "❌"
                Text("$mark ${labelOf(r.type)}：${r.detail}", style = MaterialTheme.typography.bodySmall)
            }
        }

        if (recent.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("最近备份", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (recent.size > 3) TextButton(onClick = { vm.restoreShowAll = !vm.restoreShowAll }) {
                    Text(if (vm.restoreShowAll) "收起" else "查看全部")
                }
            }
            (if (vm.restoreShowAll) recent else recent.take(3)).forEach { b ->
                Row(Modifier.fillMaxWidth().glass()
                    .clickable(enabled = !opening && !vm.restoreBusy, onClickLabel = "恢复此备份") { vm.openRestorePackage(b.uri) }
                    .padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.History, null, tint = Primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(b.time)
                        Text(b.name, color = TextSub, style = MaterialTheme.typography.bodySmall)
                        Text(b.size, color = TextSub, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("恢复", color = Primary)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("临时缓存：${vm.cacheSizeText.ifEmpty { "计算中…" }}",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TextSub)
            OutlinedButton(onClick = { vm.clearCacheManual() },
                enabled = !vm.cacheBusy && !vm.installBusy && !vm.restoreBusy && !opening) {
                Text(if (vm.cacheBusy) "清理中…" else "清理缓存")
            }
        }
        Text("清理只删恢复解压等临时文件，不删下载目录里的备份包；清理后需重新打开备份包。",
            style = MaterialTheme.typography.bodySmall, color = TextSub)
        Spacer(Modifier.height(16.dp))
    }
}

