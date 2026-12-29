package cc.huxiao.backup.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun InfoScreen(modifier: Modifier = Modifier) {
    Column(modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("使用说明与能力边界", style = MaterialTheme.typography.titleLarge)
        UpdateSection()
        Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("✅ 本 App 能做到（无 root，档①）", style = MaterialTheme.typography.titleMedium)
            Text("• 导出第三方应用 APK（含 split APK）")
            Text("• 通讯录导出/导入（vCard）")
            Text("• 通话记录导出/导入（JSON）")
            Text("• 短信导出（需临时设为默认短信应用）")
            Text("• 照片、视频、所选目录文件备份与恢复（记录 SHA-256 校验）")
        }}
        Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("❌ 本 App 明确做不到，不要指望它救这些数据", style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error)
            Text("• 微信/QQ 等应用的聊天记录（应用私有数据无 root 不可见）")
            Text("• 各应用的登录状态，恢复后需要重新登录")
            Text("• WiFi 密码（系统不允许普通应用读取）")
            Text("• 应用内部的设置、草稿、游戏进度等私有数据")
        }}
        Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("权限用途", style = MaterialTheme.typography.titleMedium)
            Text("• 通讯录：导出与恢复联系人")
            Text("• 通话记录：导出与恢复通话历史")
            Text("• 短信：仅在临时成为默认短信应用期间读取导出")
            Text("• 照片/视频：读取媒体库以备份")
            Text("• 安装未知应用：恢复时逐个安装备份的 APK")
        }}
        Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("备份位置", style = MaterialTheme.typography.titleMedium)
            Text("Download/HuxiaoBackup/huxiao-backup-<时间戳>.zip，含 manifest.json（设备信息、每项清单与 SHA-256 校验和）。建议定期把 zip 拷到电脑或网盘。")
        }}
        Text("规划中（未实现）：Shizuku/无线调试档（可备份部分应用数据）、Root 完全体档。",
            style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(24.dp))
    }
}
