package cc.huxiao.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cc.huxiao.backup.backup.ApkBackup
import cc.huxiao.backup.backup.BackupManager
import cc.huxiao.backup.backup.InstalledApp
import cc.huxiao.backup.backup.RootlessEngine
import cc.huxiao.backup.core.BackupSelection
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.restore.BackupPackage
import cc.huxiao.backup.restore.RestoreManager
import cc.huxiao.backup.restore.RestoreResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainViewModel(app: Application) : AndroidViewModel(app) {

    val prefs = app.getSharedPreferences("huxiao_backup", Context.MODE_PRIVATE)

    // 备份选项
    var includeApk by mutableStateOf(true)
    var includeContacts by mutableStateOf(true)
    var includeCallLog by mutableStateOf(true)
    var includeMedia by mutableStateOf(true)
    var mediaTreeUris by mutableStateOf<List<Uri>>(emptyList())
    var mediaTreeLabels by mutableStateOf<List<String>>(emptyList())

    // 应用列表
    var apps by mutableStateOf<List<InstalledApp>>(emptyList())
        private set
    var selectedPkgs by mutableStateOf<Set<String>>(emptySet())
    var appsLoading by mutableStateOf(false)

    // 状态
    var busy by mutableStateOf(false)
    var progressText by mutableStateOf("")
    var progressPercent by mutableStateOf(0)
    var lastBackupText by mutableStateOf(prefs.getString("last_backup", "尚未备份") ?: "尚未备份")
    var backupDone by mutableStateOf(false)
    var backupItems by mutableStateOf<List<ItemManifest>>(emptyList())
    var backupDetail by mutableStateOf("")

    // 恢复
    var restoreResults by mutableStateOf<List<RestoreResult>>(emptyList())
    var restoreDetail by mutableStateOf("")
    var restoreBusy by mutableStateOf(false)
    var restorePercent by mutableStateOf(0)
    var restoreProgressText by mutableStateOf("")

    fun loadApps() {
        if (apps.isNotEmpty()) return
        appsLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            apps = ApkBackup.listThirdPartyApps(getApplication())
            appsLoading = false
        }
    }

    fun togglePkg(pkg: String) {
        selectedPkgs = if (pkg in selectedPkgs) selectedPkgs - pkg else selectedPkgs + pkg
    }

    fun startBackup() {
        if (busy) return
        if (includeApk && selectedPkgs.isEmpty()) { backupDetail = "请至少勾选一个要备份的应用"; return }
        busy = true
        progressPercent = 0
        backupDone = false
        backupItems = emptyList()
        backupDetail = ""
        val sel = BackupSelection(
            includeApk = includeApk, apkPkgs = selectedPkgs,
            includeContacts = includeContacts, includeCallLog = includeCallLog,
            includeMedia = includeMedia, mediaTreeUris = mediaTreeUris)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val engine = RootlessEngine(getApplication())
                val outcome = BackupManager.runBackup(getApplication(), engine, sel) { text, percent ->
                    viewModelScope.launch(Dispatchers.Main) {
                        progressText = text
                        progressPercent = percent
                    }
                }
                val sizeText = android.text.format.Formatter.formatShortFileSize(getApplication(), outcome.zipSize)
                lastBackupText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date()) +
                    " · " + sizeText + "（" + outcome.zipName + "）"
                prefs.edit().putString("last_backup", lastBackupText).apply()
                backupItems = outcome.items
                backupDetail = "备份完成：${outcome.zipName}（$sizeText）\nSHA-256: ${outcome.zipSha256}"
                backupDone = true
            } catch (e: Exception) {
                backupDetail = "备份失败：${e.message}"
            } finally {
                busy = false
                progressText = ""
                progressPercent = 0
            }
        }
    }

    /** 恢复通讯录/通话记录/媒体：全部在 IO 线程执行，避免主线程 ANR。busy 时直接返回防重复点击。 */
    fun startRestore(pkg: BackupPackage) {
        if (restoreBusy) return
        restoreBusy = true
        restorePercent = 0
        restoreProgressText = "准备恢复…"
        restoreResults = emptyList()
        restoreDetail = ""
        viewModelScope.launch {
            try {
                val ctx = getApplication<Application>()
                val results = withContext(Dispatchers.IO) {
                    val out = mutableListOf<RestoreResult>()
                    suspend fun step(text: String, percent: Int, block: () -> RestoreResult) {
                        withContext(Dispatchers.Main) {
                            restoreProgressText = text
                            restorePercent = percent
                        }
                        out += block()
                    }
                    step("恢复通讯录…", 0) { RestoreManager.restoreContacts(ctx, pkg) }
                    step("恢复通话记录…", 33) { RestoreManager.restoreCallLog(ctx, pkg) }
                    step("恢复媒体文件…", 66) { RestoreManager.restoreMedia(ctx, pkg) }
                    withContext(Dispatchers.Main) {
                        restoreProgressText = "恢复完成"
                        restorePercent = 100
                    }
                    out
                }
                restoreResults = results
            } catch (e: Exception) {
                restoreDetail = "恢复失败：${e.message}"
            } finally {
                restoreBusy = false
                restoreProgressText = ""
                restorePercent = 0
            }
        }
    }
}
