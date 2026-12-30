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
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.text.input.PasswordVisualTransformation
import cc.huxiao.backup.MainViewModel
import cc.huxiao.backup.backup.SettingsBackup
import cc.huxiao.backup.shizuku.ShizukuInstaller

@Composable
fun SettingsScreen(vm: MainViewModel, modifier: Modifier) {
    LaunchedEffect(Unit) { vm.refreshShizuku(); vm.refreshCacheSize() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PageHeader("设置")

        GroupTitle("存储")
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
        Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.Download, Secondary)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("备份位置", style = MaterialTheme.typography.titleMedium)
                    Text(if (vm.destTreeUri == null) "Download/HuxiaoBackup/"
                        else "自选目录：${vm.destLabel}",
                        color = TextSub, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { destLauncher.launch(null) }) { Text("选择目录") }
            }
            Text("可选 USB OTG 或任意目录（SAF）；文件名 huxiao-backup-<时间戳>.zip（加密为 .zip.enc）。增量备份的基础包也在此目录查找，请勿删除。",
                color = TextSub, style = MaterialTheme.typography.bodySmall)
            if (vm.destTreeUri != null) TextButton(onClick = { vm.setDestTree(null, "") }) {
                Text("恢复默认 Download/HuxiaoBackup")
            }
        }
        WebDavSection(vm)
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
                IconTile(Icons.Filled.Bolt, Primary)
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
        Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.Settings, Cyan)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("修改系统设置", style = MaterialTheme.typography.titleMedium)
                    Text(if (SettingsBackup.canWrite(ctx)) "已授权，可恢复铃声/亮度等设置"
                        else "未授权，恢复系统设置前需授权",
                        color = TextSub, style = MaterialTheme.typography.bodySmall)
                }
                if (!SettingsBackup.canWrite(ctx)) {
                    OutlinedButton(onClick = {
                        ctx.startActivity(SettingsBackup.writeSettingsIntent(ctx))
                    }) { Text("去授权") }
                }
            }
        }
        Fold("权限用途", "仅用于备份与恢复", Icons.Filled.Folder, Cyan,
            "• 通讯录：导出与恢复联系人\n• 通话记录：导出与恢复通话历史\n" +
            "• 照片/视频：读取媒体库以备份\n• 日历：导出与恢复日历事件\n" +
            "• 修改系统设置：恢复铃声/亮度等公开设置\n• 安装未知应用：恢复时逐个安装 APK")

        GroupTitle("关于")
        Fold("功能范围", "能做 / 做不到", Icons.Filled.VerifiedUser, Success,
            "能做到（无 root）：\n• 导出应用 APK（含 split APK）\n• 通讯录导出/导入（vCard）\n" +
            "• 通话记录、日历导出/导入（JSON）\n• 照片、文件备份与恢复到原位置\n" +
            "• 系统设置白名单（铃声/亮度/旋转/息屏/字体缩放；动画缩放无写权限会跳过）\n" +
            "• 桌面清单导出（应用+可读快捷方式，供手动对照，布局/小部件无法自动恢复）\n" +
            "• 增量备份（未变文件跳过打包，恢复从基础包拼齐，基础包勿删）\n" +
            "• AES-256-GCM 加密备份包（密码自设，忘记无法恢复）\n" +
            "• WebDAV 备份/恢复（坚果云/Alist/群晖，Basic Auth）与自选目录/USB 备份位置\n" +
            "• 恢复自动去重：已存在的不重复导入\n\n做不到：\n" +
            "• 微信/QQ 等聊天记录（无 root 看不到应用私有数据）\n• 各应用登录状态，恢复后需重新登录\n" +
            "• WiFi 密码、应用内部设置与游戏进度\n• 短信备份与恢复（明确不做）\n" +
            "• Root 应用私有数据备份（明确不做）\n" +
            "• 身份验证器账号：无 root 备份的 APK 不含验证码账号数据。换机或清机前，请先在验证器里开启同步或导出账号，并确认新设备能用。")
        Fold("SHA-256 说明", "记录备份校验和", Icons.Filled.Info, Primary,
            "备份包内 manifest.json 含设备信息、各项清单与 SHA-256 校验和；" +
            "备份页状态卡展开可查看并复制 zip 的 SHA-256 自行比对。恢复时不自动校验。")
        UpdateSection(vm)
        Fold("开发规划", "已补齐规划的非 Root/非短信功能", Icons.Filled.Info, TextSub,
            "v1.4.0 已实现日历、系统设置、WebDAV、加密、增量、桌面清单、自选备份位置。\n" +
            "明确不做：Root 应用私有数据、短信备份。")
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
            IconTile(icon, tint)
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
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.4.0"
        } catch (e: Exception) { "1.4.0" }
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


@Composable
private fun WebDavSection(vm: MainViewModel) {
    Column(Modifier.fillMaxWidth().glass().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.Filled.Cloud, Primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("WebDAV 备份", style = MaterialTheme.typography.titleMedium)
                Text("坚果云 / Alist / 群晖等标准 WebDAV；虎啸网盘不是 WebDAV",
                    color = TextSub, style = MaterialTheme.typography.bodySmall)
            }
        }
        OutlinedTextField(vm.webDavUrl, { vm.webDavUrl = it }, Modifier.fillMaxWidth(),
            placeholder = { Text("地址，如 https://dav.jianguoyun.com/dav/备份/") },
            singleLine = true)
        OutlinedTextField(vm.webDavUser, { vm.webDavUser = it }, Modifier.fillMaxWidth(),
            placeholder = { Text("账号") }, singleLine = true)
        OutlinedTextField(vm.webDavPassword, { vm.webDavPassword = it }, Modifier.fillMaxWidth(),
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
        Text("密码经 AndroidKeyStore 加密存本地，不明文落盘。恢复页可从 WebDAV 列出并下载备份包。",
            color = TextSub, style = MaterialTheme.typography.bodySmall)
    }
}
