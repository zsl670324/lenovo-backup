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
fun SettingsScreen(vm: MainViewModel, modifier: Modifier) {
    LaunchedEffect(Unit) { vm.refreshShizuku(); vm.refreshCacheSize() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PageHeader("设置")

        GroupTitle("存储")
        Fold("备份位置", "Download/HuxiaoBackup/", Icons.Filled.Download, Secondary,
            "文件名 huxiao-backup-<时间戳>.zip。建议定期把 zip 拷到电脑或网盘。")
        Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("临时缓存", style = MaterialTheme.typography.titleMedium)
                    Text(vm.cacheSizeText.ifEmpty { "计算中…" }, color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { vm.clearCacheManual() },
                    enabled = !vm.cacheBusy && !vm.busy && !vm.installBusy &&
                        !vm.restoreBusy && !vm.restoreOpening) {
                    Text(if (vm.cacheBusy) "清理中…" else "清理缓存")
                }
            }
            Text("恢复解压、安装暂存等临时文件，备份/恢复后自动清理；不删下载目录里的备份包，清理后需重新打开备份包。",
                color = TextSub, style = MaterialTheme.typography.bodySmall)
        }

        GroupTitle("安装与权限")
        Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Bolt, null, Modifier.size(32.dp), tint = Primary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("Shizuku 静默安装", style = MaterialTheme.typography.titleMedium)
                    Text(ShizukuInstaller.statusText(vm.shizukuState), color = TextSub,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (vm.shizukuState != ShizukuInstaller.State.READY) {
                    OutlinedButton(onClick = { vm.requestShizuku() }) {
                        Text(when (vm.shizukuState) {
                            ShizukuInstaller.State.NOT_GRANTED -> "申请授权"
                            ShizukuInstaller.State.NOT_INSTALLED -> "未安装"
                            else -> "打开 Shizuku"
                        })
                    }
                }
            }
            Text("恢复时一键静默装完全部 APK（含 split）；手机重启后需重新打开 Shizuku 用无线调试启动（配对只需一次）。" +
                "安装指定主用户，不装成分身；此前已装成分身的应用请手动卸载分身后重新一键安装。",
                color = TextSub, style = MaterialTheme.typography.bodySmall)
        }
        Fold("权限用途", "仅用于备份与恢复", Icons.Filled.Folder, Primary,
            "• 通讯录：导出与恢复联系人\n• 通话记录：导出与恢复通话历史\n" +
            "• 照片/视频：读取媒体库以备份\n• 安装未知应用：恢复时逐个安装 APK")

        GroupTitle("关于")
        Fold("功能范围", "能做 / 做不到", Icons.Filled.VerifiedUser, Success,
            "能做到（无 root）：\n• 导出应用 APK（含 split APK）\n• 通讯录导出/导入（vCard）\n" +
            "• 通话记录导出/导入（JSON）\n• 照片、文件备份与恢复到原位置\n" +
            "• 恢复自动去重：已存在的不重复导入\n\n做不到：\n" +
            "• 微信/QQ 等聊天记录（无 root 看不到应用私有数据）\n• 各应用登录状态，恢复后需重新登录\n" +
            "• WiFi 密码、应用内部设置与游戏进度\n• 短信备份与恢复\n" +
            "• 身份验证器账号：无 root 备份的 APK 不含验证码账号数据。换机或清机前，请先在验证器里开启同步或导出账号，并确认新设备能用。")
        Fold("SHA-256 说明", "记录备份校验和", Icons.Filled.Info, Primary,
            "备份包内 manifest.json 含设备信息、各项清单与 SHA-256 校验和；" +
            "备份页状态卡展开可查看并复制 zip 的 SHA-256 自行比对。恢复时不自动校验。")
        UpdateSection(vm)
        Fold("开发规划", "规划中，未实现", Icons.Filled.Info, TextSub,
            "• Root 完全体档（备份应用私有数据）")
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun GroupTitle(text: String) {
    Text(text, Modifier.padding(top = 8.dp), color = Primary,
        style = MaterialTheme.typography.titleSmall)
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
private fun UpdateSection(vm: MainViewModel) {
    val context = LocalContext.current
    val current = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.3.0"
        } catch (e: Exception) { "1.3.0" }
    }
    Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("检查更新", style = MaterialTheme.typography.titleMedium)
                Text("当前 v$current", color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = { vm.checkUpdate(current) }, enabled = !vm.updateChecking) {
                Text(if (vm.updateChecking) "检查中…" else "检查更新")
            }
        }
        if (vm.updateStatus.isNotEmpty())
            Text(vm.updateStatus, style = MaterialTheme.typography.bodySmall)
    }
}
