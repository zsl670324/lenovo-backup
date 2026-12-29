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
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.shizuku.ShizukuInstaller

@Composable
fun InfoScreen(vm: MainViewModel, modifier: Modifier) {
    LaunchedEffect(Unit) { vm.refreshShizuku() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("关于", style = MaterialTheme.typography.titleLarge)
        Fold("本 App 能做到", "无 root（档①）· 导出与恢复", Icons.Filled.VerifiedUser, Success,
            "• 导出第三方应用 APK（含 split APK）\n• 通讯录导出/导入（vCard）\n• 通话记录导出/导入（JSON）\n• 照片、视频、所选目录文件备份与恢复\n• 恢复自动去重：通讯录、通话记录、媒体已存在的不重复导入")
        Fold("本 App 做不到", "不要指望它救这些数据", Icons.Filled.Warning, Color(0xFFFFB454),
            "• 微信/QQ 等聊天记录（无 root 看不到应用私有数据）\n• 各应用的登录状态，恢复后需重新登录\n• WiFi 密码\n• 应用内部设置、草稿、游戏进度\n• 短信备份与恢复")
        Fold("权限用途", "仅用于备份与恢复", Icons.Filled.Folder, Primary,
            "• 通讯录：导出与恢复联系人\n• 通话记录：导出与恢复通话历史\n• 照片/视频：读取媒体库以备份\n• 安装未知应用：恢复时逐个安装 APK")
        Fold("Shizuku 静默安装", "恢复时一键装完全部应用", Icons.Filled.Bolt, Primary,
            "• 恢复页点「Shizuku 一键全部安装」，以 shell 身份静默安装全部 APK（含 split），不用逐个确认\n" +
            "• 前提：已安装 Shizuku、服务正在运行、且已授权本应用；未就绪时恢复页会提示，并可降级逐个安装\n" +
            "• 手机重启后 Shizuku 服务会停，需要重新打开 Shizuku 用无线调试启动（配对只需一次）\n" +
            "• v1.2.3 起安装指定主用户，不再装成分身；此前已装成分身的应用无法自动迁移，请手动卸载分身后重新一键安装\n" +
            "当前状态：" + ShizukuInstaller.statusText(vm.shizukuState))
        Fold("备份位置", "Download/HuxiaoBackup/", Icons.Filled.Download, Secondary,
            "文件名 huxiao-backup-<时间戳>.zip。建议定期把 zip 拷到电脑或网盘。")
        Fold("SHA-256 校验", "记录备份校验和", Icons.Filled.Info, Primary,
            "备份包内 manifest.json 含设备信息、各项清单与 SHA-256 校验和；备份完成后显示 zip 的 SHA-256，可自行比对。")
        CacheSection(vm)
        UpdateSection(vm)
        Text("规划中（未实现）：Root 完全体档（备份应用私有数据）。",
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
fun CacheSection(vm: MainViewModel) {
    LaunchedEffect(Unit) { vm.refreshCacheSize() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("临时缓存：${vm.cacheSizeText.ifEmpty { "计算中…" }}",
            Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = { vm.clearCacheManual() },
            enabled = !vm.cacheBusy && !vm.installBusy && !vm.restoreBusy && !vm.restoreOpening) {
            Text(if (vm.cacheBusy) "清理中…" else "清理缓存")
        }
    }
    Text("恢复解压、安装暂存等临时文件，备份/恢复后自动清理；不删下载目录里的备份包。",
        color = TextSub, style = MaterialTheme.typography.bodySmall)
}

@Composable
fun UpdateSection(vm: MainViewModel) {
    val context = LocalContext.current
    val current = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.2.3"
        } catch (e: Exception) { "1.2.3" }
    }
    OutlinedButton(
        onClick = { vm.checkUpdate(current) },
        enabled = !vm.updateChecking,
        modifier = Modifier.fillMaxWidth()
    ) { Text("检查更新（当前 v$current）") }
    if (vm.updateStatus.isNotEmpty()) Text(vm.updateStatus, style = MaterialTheme.typography.bodySmall)
}
