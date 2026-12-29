package cc.huxiao.backup.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.huxiao.backup.UpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun InfoScreen(modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("关于", style = MaterialTheme.typography.titleLarge)
        Fold("本 App 能做到", "无 root（档①）· 导出与恢复", Icons.Filled.VerifiedUser, Success,
            "• 导出第三方应用 APK（含 split APK）\n• 通讯录导出/导入（vCard）\n• 通话记录导出/导入（JSON）\n• 照片、视频、所选目录文件备份与恢复")
        Fold("本 App 做不到", "不要指望它救这些数据", Icons.Filled.Warning, Color(0xFFFFB454),
            "• 微信/QQ 等聊天记录（无 root 看不到应用私有数据）\n• 各应用的登录状态，恢复后需重新登录\n• WiFi 密码\n• 应用内部设置、草稿、游戏进度\n• 短信备份与恢复")
        Fold("权限用途", "仅用于备份与恢复", Icons.Filled.Folder, Primary,
            "• 通讯录：导出与恢复联系人\n• 通话记录：导出与恢复通话历史\n• 照片/视频：读取媒体库以备份\n• 安装未知应用：恢复时逐个安装 APK")
        Fold("备份位置", "Download/HuxiaoBackup/", Icons.Filled.Download, Secondary,
            "文件名 huxiao-backup-<时间戳>.zip。建议定期把 zip 拷到电脑或网盘。")
        Fold("SHA-256 校验", "记录备份校验和", Icons.Filled.Info, Primary,
            "备份包内 manifest.json 含设备信息、各项清单与 SHA-256 校验和；备份完成后显示 zip 的 SHA-256，可自行比对。")
        UpdateSection()
        Text("规划中（未实现）：Shizuku/无线调试档（可备份部分应用数据）、Root 完全体档。",
            color = TextSub, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Fold(title: String, sub: String, icon: ImageVector, tint: Color, body: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().glass()
        .clickable(onClickLabel = if (open) "收起" else "展开") { open = !open }.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(32.dp), tint = tint)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(sub, color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
        }
        AnimatedVisibility(open) { Text(body, Modifier.padding(top = 12.dp)) }
    }
}

@Composable
fun UpdateSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val current = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.1.1"
        } catch (e: Exception) { "1.1.1" }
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
