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
import android.content.ContentUris
import android.provider.MediaStore
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.Alignment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.restore.BackupPackage
import cc.huxiao.backup.restore.RestoreManager

@Composable
fun RestoreScreen(vm: MainViewModel, modifier: Modifier, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var pkg by remember { mutableStateOf<BackupPackage?>(null) }
    var error by remember { mutableStateOf("") }
    var apkToInstall by remember { mutableStateOf<java.io.File?>(null) }
    var opening by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 解压整个 zip 是重活，必须放 IO 线程，否则主线程 ANR
    fun open(uri: android.net.Uri) {
        if (opening || vm.restoreBusy) return
        opening = true
        scope.launch {
            try {
                val opened = withContext(Dispatchers.IO) { RestoreManager.openPackage(ctx, uri) }
                pkg = opened; error = ""; vm.restoreResults = emptyList(); vm.restoreDetail = ""
            } catch (e: Exception) { error = "打开备份包失败：${e.message}"; pkg = null }
            finally { opening = false }
        }
    }

    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) open(uri) }

    var recent by remember { mutableStateOf<List<RecentBackup>>(emptyList()) }
    var showAll by remember { mutableStateOf(false) }
    LaunchedEffect(vm.busy) { recent = withContext(Dispatchers.IO) { queryRecentBackups(ctx) } }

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
                var idx by remember { mutableStateOf(0) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        if (idx < n) {
                            val e = mains[idx]
                            try {
                                val f = java.io.File(p.dir, e.getString("path"))
                                if (!f.exists()) throw IllegalStateException("APK 文件不存在：${f.name}")
                                apkToInstall = f
                                RestoreManager.installApk(ctx, f)
                                error = ""
                            } catch (ex: Exception) {
                                error = "安装 ${e.optString("label")} 失败：${ex.message}"
                            }
                            idx++
                        }
                    }, enabled = RestoreManager.canInstallApps(ctx) && idx < n) {
                        Text(if (idx < n) "安装下一个（${idx + 1}/$n）" else "已完成")
                    }
                    TextButton(onClick = { idx = 0 }) { Text("从头开始") }
                }
                Text("说明：split APK 由系统安装主包时自动带上，只需逐个安装主包。",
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
                if (recent.size > 3) TextButton(onClick = { showAll = !showAll }) {
                    Text(if (showAll) "收起" else "查看全部")
                }
            }
            (if (showAll) recent else recent.take(3)).forEach { b ->
                Row(Modifier.fillMaxWidth().glass()
                    .clickable(enabled = !opening && !vm.restoreBusy, onClickLabel = "恢复此备份") { open(b.uri) }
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
        Spacer(Modifier.height(16.dp))
    }
}

private data class RecentBackup(val uri: android.net.Uri, val name: String, val time: String, val size: String)

/** 只读查询本应用写入的备份包；重装后系统可能不再返回旧文件，此时用上方按钮手动选择 */
private fun queryRecentBackups(ctx: android.content.Context): List<RecentBackup> = runCatching {
    val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val out = mutableListOf<RecentBackup>()
    ctx.contentResolver.query(base,
        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.SIZE),
        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("huxiao-backup-%.zip"),
        "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        while (c.moveToNext()) out += RecentBackup(ContentUris.withAppendedId(base, c.getLong(0)),
            c.getString(1), fmt.format(Date(c.getLong(2) * 1000)),
            android.text.format.Formatter.formatShortFileSize(ctx, c.getLong(3)))
    }
    out
}.getOrDefault(emptyList())
