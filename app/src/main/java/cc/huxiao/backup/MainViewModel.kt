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
import cc.huxiao.backup.shizuku.ShizukuInstaller
import android.content.Intent
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import android.content.ContentUris
import android.provider.MediaStore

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
    var showSystemApps by mutableStateOf(false)

    // 状态
    var busy by mutableStateOf(false)
    var progressText by mutableStateOf("")
    var progressPercent by mutableStateOf(0)
    var lastBackupText by mutableStateOf(prefs.getString("last_backup", "尚未备份") ?: "尚未备份")
    var backupDone by mutableStateOf(false)
    var backupItems by mutableStateOf<List<ItemManifest>>(emptyList())
    var backupDetail by mutableStateOf("")
    // 状态卡结构化字段（与恢复页最近备份共用同一完成时间，消除两处时间不一致）
    var lastBackupMillis by mutableStateOf(prefs.getLong("last_backup_millis", 0L))
    var lastBackupName by mutableStateOf(prefs.getString("last_backup_name", "") ?: "")
    var lastBackupSize by mutableStateOf(prefs.getString("last_backup_size", "") ?: "")
    var lastBackupSha by mutableStateOf(prefs.getString("last_backup_sha", "") ?: "")
    var lastBackupResult by mutableStateOf(prefs.getString("last_backup_result", "") ?: "")
    var statusExpanded by mutableStateOf(false)
    var appsExpanded by mutableStateOf(false)
    var appSearch by mutableStateOf("")
    private var backupJob: Job? = null

    // 恢复
    var restoreResults by mutableStateOf<List<RestoreResult>>(emptyList())
    var restoreDetail by mutableStateOf("")
    var restoreBusy by mutableStateOf(false)
    var restorePercent by mutableStateOf(0)
    var restoreProgressText by mutableStateOf("")
    // 恢复页状态放 ViewModel：切 tab 时页面移出组合，remember 状态会丢、协程会被取消
    var restorePkg by mutableStateOf<BackupPackage?>(null)
    var restoreError by mutableStateOf("")
    var restoreOpening by mutableStateOf(false)
    var apkToInstall by mutableStateOf<File?>(null)
    var apkInstallIdx by mutableStateOf(0)
    var recentBackups by mutableStateOf<List<RecentBackup>>(emptyList())
    var restoreShowAll by mutableStateOf(false)

    // 说明页更新检查状态同样放 ViewModel，切页不丢
    var updateStatus by mutableStateOf("")
    var updateChecking by mutableStateOf(false)

    // Shizuku 状态与静默安装进度（ViewModel 持有，切页不丢）
    var shizukuState by mutableStateOf(ShizukuInstaller.State.NOT_RUNNING)
    var installBusy by mutableStateOf(false)
    var installPercent by mutableStateOf(0)
    var installText by mutableStateOf("")
    var installFailures by mutableStateOf<List<String>>(emptyList())
    var installSummary by mutableStateOf("")
    private var failedPkgs: Set<String> = emptySet()

    // 临时缓存占用（恢复解压等），说明页/恢复页显示并可手动清理
    var cacheSizeText by mutableStateOf("")
    var cacheBusy by mutableStateOf(false)

    // 启动时清理上次残留的恢复解压/安装暂存/备份暂存（v1.2.2 真机残留 9GB）。
    // 只能在 init 时清：此时尚未打开任何备份包。打开备份包/开始备份前先 await 它，
    // 避免清理与解压竞态。授权回调里绝不能清——用户可能已打开备份包，
    // 清掉解压目录会让静默安装报「APK 文件不存在」（v1.3.1 修复）。
    private lateinit var startupCleanup: Deferred<Unit>

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshShizuku()
        refreshCacheSize()
    }

    fun refreshCacheSize() {
        viewModelScope.launch(Dispatchers.IO) {
            val size = RestoreManager.cacheSize(getApplication())
            withContext(Dispatchers.Main) {
                cacheSizeText = android.text.format.Formatter
                    .formatShortFileSize(getApplication(), size)
            }
        }
    }

    /** 手动清理临时缓存；忙碌时不执行，避免删正在用的解压文件 */
    fun clearCacheManual() {
        if (cacheBusy || busy || restoreBusy || restoreOpening || installBusy) return
        cacheBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            RestoreManager.clearCache(getApplication())
            withContext(Dispatchers.Main) {
                restorePkg = null; apkInstallIdx = 0
                installFailures = emptyList(); failedPkgs = emptySet()
                cacheBusy = false
            }
            refreshCacheSize()
        }
    }
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshShizuku() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { refreshShizuku() }

    init {
        startupCleanup = viewModelScope.async(Dispatchers.IO) {
            RestoreManager.clearCache(getApplication())
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        }
        refreshShizuku()
    }

    override fun onCleared() {
        runCatching {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
        }
        super.onCleared()
    }

    fun refreshShizuku() {
        shizukuState = ShizukuInstaller.state(getApplication())
    }

    /** 未授权时申请；未运行/未安装时打开 Shizuku 管理器引导启动。 */
    fun requestShizuku() {
        refreshShizuku()
        when (shizukuState) {
            ShizukuInstaller.State.NOT_GRANTED ->
                runCatching { Shizuku.requestPermission(ShizukuInstaller.REQUEST_CODE) }
            ShizukuInstaller.State.NOT_RUNNING, ShizukuInstaller.State.NOT_INSTALLED,
            ShizukuInstaller.State.PRE_V11 -> {
                val ctx = getApplication<Application>()
                val intent = ctx.packageManager
                    .getLaunchIntentForPackage(ShizukuInstaller.MANAGER_PACKAGE)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (intent != null) runCatching { ctx.startActivity(intent) }
            }
            ShizukuInstaller.State.READY -> {}
        }
    }

    /**
     * Shizuku 一键全部安装：按包分组（base + split 同一安装会话），
     * IO 线程逐包执行，进度/失败清单回填 ViewModel。retryOnly=true 时只重试上次失败的包。
     */
    fun startShizukuInstall(pkg: BackupPackage, retryOnly: Boolean = false) {
        if (installBusy) return
        refreshShizuku()
        if (shizukuState != ShizukuInstaller.State.READY) {
            installSummary = ShizukuInstaller.statusText(shizukuState)
            return
        }
        val apkItem = pkg.items.firstOrNull { it.type == "apk" }
        if (apkItem == null || !apkItem.ok) { installSummary = "备份包中没有应用数据"; return }
        // 按 package 分组，组内主包在前、split 在后
        val groups = linkedMapOf<String, MutableList<Pair<String, File>>>()
        for (i in 0 until apkItem.entries.length()) {
            val e = apkItem.entries.getJSONObject(i)
            val name = e.optString("package").ifEmpty { e.optString("label") }
            val f = File(pkg.dir, e.getString("path"))
            groups.getOrPut(name) { mutableListOf() }
                .add(e.optString("label").ifEmpty { name } to f)
        }
        val targets = groups.entries.filter { !retryOnly || it.key in failedPkgs }
        if (targets.isEmpty()) { installSummary = "没有可安装的应用"; return }

        installBusy = true
        installPercent = 0
        installFailures = emptyList()
        installSummary = ""
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            var okCount = 0
            val failures = mutableListOf<String>()
            val newFailed = mutableSetOf<String>()
            val processed = mutableSetOf<String>()
            var conn: android.content.ServiceConnection? = null
            try {
                installText = "正在连接 Shizuku 服务…"
                val bound = withContext(Dispatchers.IO) { ShizukuInstaller.bind(ctx) }
                if (bound == null) {
                    installSummary = "连接 Shizuku 服务失败：请确认 Shizuku 正在运行且已授权后重试"
                    return@launch
                }
                val (binder, connection) = bound
                conn = connection
                targets.forEachIndexed { idx, (pkgName, files) ->
                    val label = files.first().first
                    installText = "正在安装 $label（${idx + 1}/${targets.size}）…"
                    installPercent = idx * 100 / targets.size
                    val result = withContext(Dispatchers.IO) {
                        val existing = files.map { it.second }.filter { it.exists() }
                        if (existing.isEmpty()) {
                            ShizukuInstaller.InstallResult(false, "APK 文件不存在")
                        } else {
                            val staged = ShizukuInstaller.stageApks(ctx, existing)
                            ShizukuInstaller.install(binder, pkgName, staged.map { it.absolutePath })
                        }
                    }
                    processed += pkgName
                    if (result.ok) okCount++ else {
                        newFailed += pkgName
                        failures += "$label：${result.output.lineSequence().lastOrNull { it.isNotBlank() } ?: "安装失败"}"
                    }
                    installPercent = (idx + 1) * 100 / targets.size
                }
                installText = "安装完成"
                installSummary = "成功 $okCount 个，失败 ${failures.size} 个（共 ${targets.size} 个）"
            } catch (e: Exception) {
                installSummary = "静默安装中断：${e.message}"
            } finally {
                failedPkgs = newFailed
                installFailures = failures
                withContext(Dispatchers.IO) {
                    ShizukuInstaller.clearStaged(ctx)
                    // 删已装成功的解压 APK 释放缓存；失败/未处理包保留供重试，
                    // 通讯录/媒体数据保留供后续恢复
                    if (processed.isNotEmpty()) {
                        val keep: Set<String> = newFailed + targets.map { it.key }
                            .filter { it !in processed }
                        RestoreManager.clearInstalledApks(pkg, keep.toSet())
                    }
                }
                refreshCacheSize()
                conn?.let { ShizukuInstaller.unbind(ctx, it) }
                installBusy = false
            }
        }
    }

    /** 打开备份包（解压整个 zip）：IO 线程执行，结果回填 ViewModel，切页不中断。 */
    fun openRestorePackage(uri: Uri) {
        if (restoreOpening || restoreBusy) return
        restoreOpening = true
        viewModelScope.launch {
            try {
                startupCleanup.await() // 等启动清理结束再解压，防竞态删文件
                val opened = withContext(Dispatchers.IO) {
                    RestoreManager.openPackage(getApplication(), uri)
                }
                restorePkg = opened; restoreError = ""
                restoreResults = emptyList(); restoreDetail = ""; apkInstallIdx = 0
            } catch (e: Exception) {
                restoreError = "打开备份包失败：${e.message}"; restorePkg = null
            } finally { restoreOpening = false; refreshCacheSize() }
        }
    }

    fun loadRecentBackups() {
        viewModelScope.launch(Dispatchers.IO) {
            recentBackups = queryRecentBackups(getApplication(), lastBackupName, lastBackupMillis)
        }
    }

    fun checkUpdate(currentVersion: String) {
        if (updateChecking) return
        updateChecking = true; updateStatus = "正在检查更新…"
        viewModelScope.launch {
            var err: String? = null
            val info = withContext(Dispatchers.IO) {
                UpdateManager.check(currentVersion) { err = it }
            }
            when {
                err != null -> updateStatus = err!!
                info == null -> updateStatus = "已是最新版本 v$currentVersion"
                else -> {
                    updateStatus = "发现新版本 v${info.version}，正在下载…"
                    withContext(Dispatchers.IO) {
                        UpdateManager.downloadAndInstall(getApplication(), info,
                            onProgress = { p ->
                                viewModelScope.launch(Dispatchers.Main) {
                                    updateStatus = "下载 v${info.version}：$p%"
                                }
                            },
                            onError = { msg ->
                                viewModelScope.launch(Dispatchers.Main) { updateStatus = msg }
                            })
                    }
                }
            }
            updateChecking = false
        }
    }

    fun loadApps() {
        if (apps.isNotEmpty()) return
        appsLoading = true
        viewModelScope.launch(Dispatchers.IO) {
            apps = ApkBackup.listAllApps(getApplication())
            appsLoading = false
        }
    }

    fun togglePkg(pkg: String) {
        selectedPkgs = if (pkg in selectedPkgs) selectedPkgs - pkg else selectedPkgs + pkg
    }

    fun startBackup() {
        if (busy) return
        if (includeApk && selectedPkgs.isEmpty()) {
            appsExpanded = true
            backupDetail = "请至少勾选一个要备份的应用"; return
        }
        busy = true
        progressPercent = 0
        backupDone = false
        backupItems = emptyList()
        backupDetail = ""
        val sel = BackupSelection(
            includeApk = includeApk, apkPkgs = selectedPkgs,
            includeContacts = includeContacts, includeCallLog = includeCallLog,
            includeMedia = includeMedia, mediaTreeUris = mediaTreeUris)
        backupJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                startupCleanup.await() // 等启动清理结束再写暂存，防竞态删文件
                val engine = RootlessEngine(getApplication())
                val outcome = BackupManager.runBackup(getApplication(), engine, sel) { text, percent ->
                    viewModelScope.launch(Dispatchers.Main) {
                        progressText = text
                        progressPercent = percent
                    }
                }
                val sizeText = android.text.format.Formatter.formatShortFileSize(getApplication(), outcome.zipSize)
                // 统一用写入下载目录的完成时刻，状态卡与恢复页最近备份共用
                lastBackupMillis = outcome.completedAtMillis
                lastBackupName = outcome.zipName
                lastBackupSize = sizeText
                lastBackupSha = outcome.zipSha256
                lastBackupResult = "已完成"
                lastBackupText = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    .format(Date(outcome.completedAtMillis)) +
                    " · " + sizeText + "（" + outcome.zipName + "）"
                prefs.edit().putString("last_backup", lastBackupText)
                    .putLong("last_backup_millis", lastBackupMillis)
                    .putString("last_backup_name", lastBackupName)
                    .putString("last_backup_size", lastBackupSize)
                    .putString("last_backup_sha", lastBackupSha)
                    .putString("last_backup_result", lastBackupResult).apply()
                backupItems = outcome.items
                backupDetail = "备份完成：${outcome.zipName}（$sizeText）\nSHA-256: ${outcome.zipSha256}"
                backupDone = true
                loadRecentBackups()
            } catch (e: CancellationException) {
                lastBackupResult = "已取消"
                backupDetail = "备份已取消"
                backupDone = false
            } catch (e: Exception) {
                lastBackupResult = "失败"
                backupDetail = "备份失败：${e.message}"
            } finally {
                busy = false
                progressText = ""
                progressPercent = 0
                backupJob = null
            }
        }
    }

    /** 取消备份：取消协程，BackupManager finally 清理暂存缓存 */
    fun cancelBackup() {
        if (!busy) return
        progressText = "正在取消…"
        backupJob?.cancel()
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
                // 三项都成功才删解压的媒体/数据文件；有失败保留供重试
                if (results.isNotEmpty() && results.all { it.ok }) {
                    withContext(Dispatchers.IO) { RestoreManager.clearRestoredData(pkg) }
                }
                refreshCacheSize()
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

data class RecentBackup(val uri: Uri, val name: String, val time: String, val size: String)

/** 只读查询本应用写入的备份包；重装后系统可能不再返回旧文件，此时手动选择 */
private fun queryRecentBackups(ctx: Context, lastName: String = "", lastMillis: Long = 0L): List<RecentBackup> = runCatching {
    val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val out = mutableListOf<RecentBackup>()
    ctx.contentResolver.query(base,
        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.SIZE),
        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("huxiao-backup-%.zip"),
        "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        while (c.moveToNext()) {
            val name = c.getString(1)
            // 与状态卡同一备份包时用同一完成时间，避免一处 21:51 一处 21:50
            val millis = if (name == lastName && lastMillis > 0) lastMillis else c.getLong(2) * 1000
            out += RecentBackup(ContentUris.withAppendedId(base, c.getLong(0)),
            name, fmt.format(Date(millis)),
            android.text.format.Formatter.formatShortFileSize(ctx, c.getLong(3))) }
    }
    out
}.getOrDefault(emptyList())
