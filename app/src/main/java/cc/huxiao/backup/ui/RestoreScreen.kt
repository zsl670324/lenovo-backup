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
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.restore.BackupPackage
import cc.huxiao.backup.restore.RestoreManager
import cc.huxiao.backup.restore.RestoreResult

@Composable
fun RestoreScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var pkg by remember { mutableStateOf<BackupPackage?>(null) }
    var error by remember { mutableStateOf("") }
    var apkToInstall by remember { mutableStateOf<java.io.File?>(null) }

    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                pkg = RestoreManager.openPackage(ctx, uri); error = ""
            } catch (e: Exception) { error = "打开备份包失败：${e.message}"; pkg = null }
        }
    }

    Column(modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("恢复备份", style = MaterialTheme.typography.titleLarge)
        Text("选择一个「虎啸备份」生成的 .zip 备份包，分项恢复。", style = MaterialTheme.typography.bodyMedium)
        Button(onClick = { zipLauncher.launch(arrayOf("application/zip", "application/octet-stream")) }) {
            Text("选择备份包（.zip）")
        }
        if (error.isNotEmpty()) Text("❌ $error", color = MaterialTheme.colorScheme.error)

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

            // 一键分项恢复
            Button(onClick = {
                vm.restoreBusy = true
                val results = mutableListOf<RestoreResult>()
                results += RestoreManager.restoreContacts(ctx, p)
                results += RestoreManager.restoreCallLog(ctx, p)
                results += RestoreManager.restoreSms(ctx, p)
                results += RestoreManager.restoreMedia(ctx, p)
                vm.restoreResults = results
                vm.restoreBusy = false
            }, enabled = !vm.restoreBusy) { Text("恢复通讯录 / 通话记录 / 媒体") }

            vm.restoreResults.forEach { r ->
                val mark = if (r.ok) "✅" else "❌"
                Text("$mark ${labelOf(r.type)}：${r.detail}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
