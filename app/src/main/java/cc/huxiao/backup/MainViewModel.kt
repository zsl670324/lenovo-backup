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
import cc.huxiao.backup.core.CrashLog
import cc.huxiao.backup.core.CryptoUtil
import cc.huxiao.backup.core.SecureStore
import cc.huxiao.backup.core.WebDavClient
import cc.huxiao.backup.core.SmbClient
import cc.huxiao.backup.core.S3Client
import cc.huxiao.backup.core.S3ConfigData
import cc.huxiao.backup.core.SmbConfigData
import cc.huxiao.backup.core.TaskLog
import cc.huxiao.backup.core.TransferState
import cc.huxiao.backup.core.WebDavConfig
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
import kotlinx.coroutines.isActive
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
    var includeCalendar by mutableStateOf(true)
    var includeSettings by mutableStateOf(true)
    var includeLauncher by mutableStateOf(true)
    var incremental by mutableStateOf(false)
    // 应用数据备份入口暂时隐藏，Root 版实现后改 true 开放（代码保留）
    val showAppDataEntry = false
    var includeAppData by mutableStateOf(false)
    var encryptEnabled by mutableStateOf(false)
    var encryptPassword by mutableStateOf("")
    var encryptPasswordConfirm by mutableStateOf("")
    // 应用数据（allowBackup）系统弹窗密码预设：KeyStore 加密存，备份时逐个应用弹窗输同一个
    var appDataPassword by mutableStateOf("")
    var appDataPasswordConfirm by mutableStateOf("")
    var appDataPasswordStatus by mutableStateOf("")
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
    // 恢复三段任务（打开包/静默安装/分项恢复）的 Job，通知取消按钮真取消
    private var openJob: Job? = null
    private var installJob: Job? = null
    private var restoreJob: Job? = null
    private var downloadJob: Job? = null
    var openPercent by mutableStateOf(0)
    var openText by mutableStateOf("")

    /** 恢复前台服务保活（复用 BackupService）：切后台/息屏不被回收，通知带取消 */
    private fun startRestoreService(text: String) {
        BackupService.onCancel = { cancelRestore() }
        BackupService.start(getApplication(), title = "恢复备份",
            text = text, cancelLabel = "取消恢复")
    }

    private fun updateRestoreService(text: String, percent: Int) =
        BackupService.update(getApplication(), text, percent,
            title = "恢复备份", cancelLabel = "取消恢复")

    /** 取消当前恢复任务（打开包/安装/分项恢复任一在跑的） */
    fun cancelRestore() {
        openJob?.cancel(); installJob?.cancel(); restoreJob?.cancel(); downloadJob?.cancel()
    }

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

    // WebDAV（密码经 SecureStore 加密存本地，不明文落盘）
    var webDavUrl by mutableStateOf(prefs.getString("webdav_url", "") ?: "")
    var webDavUser by mutableStateOf(prefs.getString("webdav_user", "") ?: "")
    var webDavPassword by mutableStateOf("")
    var webDavAutoUpload by mutableStateOf(prefs.getBoolean("webdav_auto", false))
    var webDavStatus by mutableStateOf("")
    var webDavBusy by mutableStateOf(false)
    var webDavFiles by mutableStateOf<List<WebDavClient.RemoteFile>>(emptyList())

    // SMB（局域网 Windows 共享；密码经 SecureStore 加密存本地）
    var smbHost by mutableStateOf(prefs.getString("smb_host", "") ?: "")
    var smbShare by mutableStateOf(prefs.getString("smb_share", "") ?: "")
    var smbSubDir by mutableStateOf(prefs.getString("smb_subdir", "") ?: "")
    var smbUser by mutableStateOf(prefs.getString("smb_user", "") ?: "")
    var smbDomain by mutableStateOf(prefs.getString("smb_domain", "") ?: "")
    var smbPassword by mutableStateOf("")
    var smbAutoUpload by mutableStateOf(prefs.getBoolean("smb_auto", false))
    var smbStatus by mutableStateOf("")
    var smbBusy by mutableStateOf(false)
    var smbFiles by mutableStateOf<List<SmbClient.RemoteFile>>(emptyList())

    // S3 兼容存储（阿里 OSS/腾讯 COS/七牛/MinIO；密钥经 SecureStore 加密存）
    var s3Endpoint by mutableStateOf(prefs.getString("s3_endpoint", "") ?: "")
    var s3Region by mutableStateOf(prefs.getString("s3_region", "") ?: "")
    var s3Bucket by mutableStateOf(prefs.getString("s3_bucket", "") ?: "")
    var s3Prefix by mutableStateOf(prefs.getString("s3_prefix", "") ?: "")
    var s3AccessKey by mutableStateOf("")
    var s3SecretKey by mutableStateOf("")
    var s3AutoUpload by mutableStateOf(prefs.getBoolean("s3_auto", false))
    var s3Status by mutableStateOf("")
    var s3Busy by mutableStateOf(false)
    var s3Files by mutableStateOf<List<S3Client.RemoteFile>>(emptyList())

    // 任务记录（备份/恢复历史，设置页查看）
    var taskHistory by mutableStateOf<List<TaskLog.Entry>>(emptyList())
    // 恢复向导：打开包后的权限缺失提示
    var restoreHints by mutableStateOf<List<String>>(emptyList())

    // SAF 备份位置（null = Download/HuxiaoBackup）
    var destTreeUri by mutableStateOf<Uri?>(
        prefs.getString("dest_tree_uri", null)?.let { Uri.parse(it) })
    var destLabel by mutableStateOf(prefs.getString("dest_label", "") ?: "")

    // 加密包打开：等用户输密码的 Uri
    var pendingDecryptUri by mutableStateOf<Uri?>(null)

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

    // 崩溃日志/上次中断位置（设置页查看复制，定位大包闪退）
    var crashLogText by mutableStateOf("")

    fun refreshCrashLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val text = CrashLog.readCrashLog(getApplication())
            withContext(Dispatchers.Main) { crashLogText = text }
        }
    }

    fun clearCrashLog() {
        CrashLog.clearCrashLog(getApplication())
        crashLogText = ""
    }

    // ---- 配置导出/导入（加密）：新装 App 一键恢复全部配置 ----
    var configStatus by mutableStateOf("")
    private val secretKeys = listOf("webdav_password","smb_password",
        "s3_access_key","s3_secret_key","appdata_password")

    fun exportConfig(uri: Uri, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val root = org.json.JSONObject()
                root.put("app", "huxiao-backup-config"); root.put("version", 1)
                val pj = org.json.JSONObject()
                prefs.all.forEach { (k, v) -> if (v != null) pj.put(k, v) }
                root.put("prefs", pj)
                val sj = org.json.JSONObject()
                secretKeys.forEach { k ->
                    val v = SecureStore.get(getApplication(), k)
                    if (v.isNotEmpty()) sj.put(k, v) }
                root.put("secrets", sj)
                val tmp = File(getApplication<Application>().cacheDir, "cfg.json")
                tmp.writeText(root.toString())
                val enc = File(getApplication<Application>().cacheDir, "cfg.enc")
                CryptoUtil.encryptFile(tmp, enc, password.toCharArray())
                getApplication<Application>().contentResolver
                    .openOutputStream(uri)?.use { out ->
                        enc.inputStream().use { it.copyTo(out) } }
                    ?: throw IllegalStateException("无法写入所选文件")
                tmp.delete(); enc.delete()
                withContext(Dispatchers.Main) {
                    configStatus = "配置已加密导出（密码忘记无法恢复）" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    configStatus = "导出失败：${e.message}" }
            }
        }
    }

    fun importConfig(uri: Uri, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val enc = File(getApplication<Application>().cacheDir, "cfg-in.enc")
                getApplication<Application>().contentResolver
                    .openInputStream(uri)?.use { ins ->
                        enc.outputStream().use { ins.copyTo(it) } }
                    ?: throw IllegalStateException("无法读取所选文件")
                val tmp = File(getApplication<Application>().cacheDir, "cfg-in.json")
                CryptoUtil.decryptFile(enc, tmp, password.toCharArray())
                val root = org.json.JSONObject(tmp.readText())
                if (root.optString("app") != "huxiao-backup-config")
                    throw IllegalStateException("不是一键备份配置文件")
                val pj = root.optJSONObject("prefs") ?: org.json.JSONObject()
                val ed = prefs.edit()
                pj.keys().forEach { k ->
                    when (val v = pj.get(k)) {
                        is Boolean -> ed.putBoolean(k, v)
                        is Int -> ed.putInt(k, v)
                        is Long -> ed.putLong(k, v)
                        is Double -> ed.putFloat(k, v.toFloat())
                        else -> ed.putString(k, v.toString())
                    }
                }
                ed.apply()
                val sj = root.optJSONObject("secrets") ?: org.json.JSONObject()
                sj.keys().forEach { k ->
                    SecureStore.put(getApplication(), k, sj.getString(k)) }
                enc.delete(); tmp.delete()
                withContext(Dispatchers.Main) {
                    reloadConfigState()
                    configStatus = "配置已恢复（网盘/S3/自动上传等已生效）" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    configStatus = "导入失败（密码错误或文件不对）：${e.message}" }
            }
        }
    }

    var configCloudFiles by mutableStateOf<List<String>>(emptyList())
    var configCloudFilesLabel by mutableStateOf("")
    fun loadConfigCloudFiles(label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val names = when (label) {
                    "WebDAV" -> webDavConfig()?.let {
                        WebDavClient(it.url, it.user, it.password).listBackups()
                            .map { f -> f.name } } ?: emptyList()
                    "SMB" -> smbConfig()?.let {
                        SmbClient(it).listBackups().map { f -> f.name } } ?: emptyList()
                    "S3" -> s3Config()?.let {
                        S3Client(it).listBackups().map { f -> f.name } } ?: emptyList()
                    else -> emptyList()
                }.filter { it.contains("-config") && it.endsWith(".enc") }
                withContext(Dispatchers.Main) {
                    configCloudFiles = names; configCloudFilesLabel = label
                    if (names.isEmpty())
                        configStatus = "$label 上还没有配置文件，先上传一次"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    configStatus = "读取 $label 配置列表失败：${e.message}" }
            }
        }
    }

    /** 从选定的云端下载配置加密文件并导入恢复 */
    fun importConfigFromCloud(label: String, password: String, fileName: String = "huxiao-backup-config.enc") {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = fileName
                val enc = File(getApplication<Application>().cacheDir, "cfg-cloud.enc")
                if (enc.exists()) enc.delete()
                withContext(Dispatchers.Main) {
                    configStatus = "正在从 $label 下载配置…" }
                when (label) {
                    "WebDAV" -> {
                        val cfg = webDavConfig()
                            ?: throw IllegalStateException("WebDAV 未配置")
                        val client = WebDavClient(cfg.url, cfg.user, cfg.password)
                        val size = client.remoteFileSize(name)
                            ?: throw IllegalStateException("WebDAV 上没有配置文件，先上传一次")
                        client.download(WebDavClient.RemoteFile(name, "", size), enc)
                    }
                    "SMB" -> {
                        val cfg = smbConfig()
                            ?: throw IllegalStateException("SMB 未配置")
                        val client = SmbClient(cfg)
                        val size = client.remoteFileSize(name)
                            ?: throw IllegalStateException("SMB 上没有配置文件，先上传一次")
                        client.download(SmbClient.RemoteFile(name, size), enc)
                    }
                    "S3" -> {
                        val cfg = s3Config()
                            ?: throw IllegalStateException("S3 未配置")
                        val client = S3Client(cfg)
                        val size = client.remoteFileSize(name)
                            ?: throw IllegalStateException("S3 上没有配置文件，先上传一次")
                        client.download(S3Client.RemoteFile(name, size), enc)
                    }
                    else -> throw IllegalStateException("未知云端：$label")
                }
                val tmp = File(getApplication<Application>().cacheDir, "cfg-cloud.json")
                CryptoUtil.decryptFile(enc, tmp, password.toCharArray())
                val root = org.json.JSONObject(tmp.readText())
                if (root.optString("app") != "huxiao-backup-config")
                    throw IllegalStateException("不是一键备份配置文件")
                val pj = root.optJSONObject("prefs") ?: org.json.JSONObject()
                val ed = prefs.edit()
                pj.keys().forEach { k ->
                    when (val v = pj.get(k)) {
                        is Boolean -> ed.putBoolean(k, v)
                        is Int -> ed.putInt(k, v)
                        is Long -> ed.putLong(k, v)
                        is Double -> ed.putFloat(k, v.toFloat())
                        else -> ed.putString(k, v.toString())
                    }
                }
                ed.apply()
                val sj = root.optJSONObject("secrets") ?: org.json.JSONObject()
                sj.keys().forEach { k ->
                    SecureStore.put(getApplication(), k, sj.getString(k)) }
                enc.delete(); tmp.delete()
                withContext(Dispatchers.Main) {
                    reloadConfigState()
                    configStatus = "已从 $label 导入并恢复配置" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    configStatus = "从云端导入失败：${e.message}" }
            }
        }
    }

    /** 配置加密文件手动上传云端：目的地由 UI 勾选传入 */
    fun configCloudTargets(): List<String> = manualTargets().map { it.label }

    fun uploadConfigToCloud(password: String, chosen: Set<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val targets = manualTargets().filter { it.label in chosen }
                if (targets.isEmpty()) throw IllegalStateException("未选择云端或未配置网盘")
                val root = org.json.JSONObject()
                root.put("app", "huxiao-backup-config"); root.put("version", 1)
                val pj = org.json.JSONObject()
                prefs.all.forEach { (k, v) -> if (v != null) pj.put(k, v) }
                root.put("prefs", pj)
                val sj = org.json.JSONObject()
                secretKeys.forEach { k ->
                    val v = SecureStore.get(getApplication(), k)
                    if (v.isNotEmpty()) sj.put(k, v) }
                root.put("secrets", sj)
                val tmp = File(getApplication<Application>().cacheDir, "cfg.json")
                tmp.writeText(root.toString())
                val code = (1000..9999).random()
                val encName = "huxiao-backup-config-$code.enc"
                val enc = File(getApplication<Application>().cacheDir, encName)
                CryptoUtil.encryptFile(tmp, enc, password.toCharArray())
                val done = mutableListOf<String>()
                targets.forEach { t ->
                    withContext(Dispatchers.Main) {
                        configStatus = "正在上传配置到 ${t.label}…" }
                    t.upload(enc, encName, null, { false }) { }
                    done += t.label
                }
                tmp.delete(); enc.delete()
                withContext(Dispatchers.Main) {
                    configStatus = "配置已加密上传到：${done.joinToString("、")}（文件 $encName）" }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    configStatus = "配置上传失败：${e.message}" }
            }
        }
    }

    private fun reloadConfigState() {
        webDavUrl = prefs.getString("webdav_url", "") ?: ""
        webDavUser = prefs.getString("webdav_user", "") ?: ""
        webDavAutoUpload = prefs.getBoolean("webdav_auto", false)
        smbHost = prefs.getString("smb_host", "") ?: ""
        smbShare = prefs.getString("smb_share", "") ?: ""
        smbSubDir = prefs.getString("smb_subdir", "") ?: ""
        smbUser = prefs.getString("smb_user", "") ?: ""
        smbDomain = prefs.getString("smb_domain", "") ?: ""
        smbAutoUpload = prefs.getBoolean("smb_auto", false)
        s3Endpoint = prefs.getString("s3_endpoint", "") ?: ""
        s3Region = prefs.getString("s3_region", "") ?: ""
        s3Bucket = prefs.getString("s3_bucket", "") ?: ""
        s3Prefix = prefs.getString("s3_prefix", "") ?: ""
        s3AutoUpload = prefs.getBoolean("s3_auto", false)
        destLabel = prefs.getString("dest_label", "") ?: ""
        destTreeUri = prefs.getString("dest_tree_uri", null)?.let { Uri.parse(it) }
        webDavPassword = SecureStore.get(getApplication(), "webdav_password")
        smbPassword = SecureStore.get(getApplication(), "smb_password")
        s3AccessKey = SecureStore.get(getApplication(), "s3_access_key")
        s3SecretKey = SecureStore.get(getApplication(), "s3_secret_key")
        appDataPassword = SecureStore.get(getApplication(), "appdata_password")
        appDataPasswordConfirm = appDataPassword
    }

    init {
        // 上次备份若被系统杀进程，面包屑还在：状态卡直接显示中断位置
        val crumb = CrashLog.readBreadcrumb(app)
        if (crumb.isNotEmpty()) {
            backupDetail = "上次备份中断于：$crumb\n（进程被系统回收或闪退；设置页可查看崩溃日志）"
            lastBackupResult = "已中断"
        }
        startupCleanup = viewModelScope.async(Dispatchers.IO) {
            RestoreManager.clearCache(getApplication())
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        }
        refreshShizuku()
        webDavPassword = SecureStore.get(app, "webdav_password")
        smbPassword = SecureStore.get(app, "smb_password")
        s3AccessKey = SecureStore.get(app, "s3_access_key")
        s3SecretKey = SecureStore.get(app, "s3_secret_key")
        appDataPassword = SecureStore.get(app, "appdata_password")
        appDataPasswordConfirm = appDataPassword
        taskHistory = TaskLog.list(app)
    }

    /** 保存应用数据弹窗密码预设（二次确认一致才存；清空则删除） */
    fun saveAppDataPassword() {
        if (appDataPassword != appDataPasswordConfirm) {
            appDataPasswordStatus = "两次输入不一致，未保存，请重新输入确认"
            return
        }
        if (appDataPassword.isNotEmpty())
            SecureStore.put(getApplication(), "appdata_password", appDataPassword)
        else SecureStore.remove(getApplication(), "appdata_password")
        appDataPasswordStatus = if (appDataPassword.isEmpty()) "已清除预设密码"
            else "已保存。备份应用数据时系统「完全备份」窗口只弹一次，输入这个密码即可"
    }

    fun saveWebDav() {
        prefs.edit().putString("webdav_url", webDavUrl.trim())
            .putString("webdav_user", webDavUser.trim())
            .putBoolean("webdav_auto", webDavAutoUpload).apply()
        if (webDavPassword.isNotEmpty())
            SecureStore.put(getApplication(), "webdav_password", webDavPassword)
        else SecureStore.remove(getApplication(), "webdav_password")
        webDavStatus = "已保存"
    }

    private fun webDavConfig(): WebDavConfig? {
        if (webDavUrl.isBlank() || webDavUser.isBlank()) return null
        return WebDavConfig(webDavUrl.trim(), webDavUser.trim(), webDavPassword)
    }

    fun testWebDav() {
        if (webDavBusy) return
        saveWebDav()
        val cfg = webDavConfig()
        if (cfg == null) { webDavStatus = "请先填 WebDAV 地址和账号"; return }
        webDavBusy = true; webDavStatus = "正在连接…"
        viewModelScope.launch {
            webDavStatus = try {
                withContext(Dispatchers.IO) {
                    WebDavClient(cfg.url, cfg.user, cfg.password).test()
                }
            } catch (e: Exception) { "连接失败：${e.message}" }
            webDavBusy = false
        }
    }

    fun loadWebDavFiles() {
        if (webDavBusy) return
        val cfg = webDavConfig()
        if (cfg == null) { webDavStatus = "请先在设置页填 WebDAV 地址和账号"; return }
        webDavBusy = true; webDavStatus = "正在列 WebDAV 备份…"
        viewModelScope.launch {
            try {
                webDavFiles = withContext(Dispatchers.IO) {
                    WebDavClient(cfg.url, cfg.user, cfg.password).listBackups()
                }
                webDavStatus = if (webDavFiles.isEmpty()) "WebDAV 上没有备份包"
                    else "WebDAV 上 ${webDavFiles.size} 个备份包"
            } catch (e: Exception) {
                webDavStatus = "列目录失败：${e.message}"
            } finally { webDavBusy = false }
        }
    }

    /** 从 WebDAV 下载备份包到缓存再打开（加密包走输密码流程） */
    fun downloadWebDavAndOpen(remote: WebDavClient.RemoteFile) {
        if (webDavBusy || restoreOpening || restoreBusy) return
        val cfg = webDavConfig() ?: return
        webDavBusy = true
        startRestoreService("正在从 WebDAV 下载备份包…")
        var handedOff = false
        downloadJob = viewModelScope.launch {
            try {
                val dest = File(getApplication<Application>().cacheDir,
                    "webdav_download/" + remote.name + ".part")
                dest.parentFile?.mkdirs()
                withContext(Dispatchers.IO) {
                    WebDavClient(cfg.url, cfg.user, cfg.password).download(remote, dest,
                        isCancelled = { downloadJob?.isActive == false },
                        resumeFile = TransferState.fileFor(
                            File(getApplication<Application>().filesDir, "transfer"),
                            "webdav-down-" + remote.name)) { p ->
                        webDavStatus = "下载 ${remote.name}：$p%"
                        updateRestoreService("下载 ${remote.name}…", p)
                    }
                }
                webDavStatus = "下载完成，正在打开…"
                val finalDest = File(dest.parentFile, remote.name)
                dest.renameTo(finalDest)
                handedOff = true // 前台服务交接给打开包流程，不在此停
                openRestorePackage(Uri.fromFile(finalDest))
            } catch (e: CancellationException) {
                webDavStatus = "下载已取消"
            } catch (e: Exception) {
                webDavStatus = "下载失败：${e.message}"
                BackupService.showResult(getApplication(), "恢复备份",
                    webDavStatus)
            } finally {
                if (!handedOff) BackupService.stop(getApplication())
                webDavBusy = false
            }
        }
    }

    fun saveSmb() {
        prefs.edit().putString("smb_host", smbHost.trim())
            .putString("smb_share", smbShare.trim())
            .putString("smb_subdir", smbSubDir.trim())
            .putString("smb_user", smbUser.trim())
            .putString("smb_domain", smbDomain.trim())
            .putBoolean("smb_auto", smbAutoUpload).apply()
        if (smbPassword.isNotEmpty())
            SecureStore.put(getApplication(), "smb_password", smbPassword)
        else SecureStore.remove(getApplication(), "smb_password")
        smbStatus = "已保存"
    }

    private fun smbConfig(): SmbConfigData? {
        if (smbHost.isBlank() || smbShare.isBlank() || smbUser.isBlank()) return null
        return SmbConfigData(smbHost.trim(), smbShare.trim(), smbSubDir.trim(),
            smbUser.trim(), smbPassword, smbDomain.trim())
    }

    fun testSmb() {
        if (smbBusy) return
        saveSmb()
        val cfg = smbConfig()
        if (cfg == null) { smbStatus = "请先填服务器 IP、共享名和账号"; return }
        smbBusy = true; smbStatus = "正在连接…"
        viewModelScope.launch {
            smbStatus = try {
                withContext(Dispatchers.IO) { SmbClient(cfg).test() }
            } catch (e: Exception) { "连接失败：${e.message}" }
            smbBusy = false
        }
    }

    fun loadSmbFiles() {
        if (smbBusy) return
        val cfg = smbConfig()
        if (cfg == null) { smbStatus = "请先在设置页填 SMB 服务器、共享名和账号"; return }
        smbBusy = true; smbStatus = "正在列 SMB 备份…"
        viewModelScope.launch {
            try {
                smbFiles = withContext(Dispatchers.IO) { SmbClient(cfg).listBackups() }
                smbStatus = if (smbFiles.isEmpty()) "SMB 上没有备份包"
                    else "SMB 上 ${smbFiles.size} 个备份包"
            } catch (e: Exception) {
                smbStatus = "列目录失败：${e.message}"
            } finally { smbBusy = false }
        }
    }

    /** 从 SMB 下载备份包到缓存再打开（加密包走输密码流程） */
    fun downloadSmbAndOpen(remote: SmbClient.RemoteFile) {
        if (smbBusy || restoreOpening || restoreBusy) return
        val cfg = smbConfig() ?: return
        smbBusy = true
        startRestoreService("正在从 SMB 下载备份包…")
        var handedOff = false
        downloadJob = viewModelScope.launch {
            try {
                val dest = File(getApplication<Application>().cacheDir,
                    "smb_download/" + remote.name + ".part")
                dest.parentFile?.mkdirs()
                withContext(Dispatchers.IO) {
                    SmbClient(cfg).download(remote, dest,
                        isCancelled = { downloadJob?.isActive == false },
                        resumeFile = TransferState.fileFor(
                            File(getApplication<Application>().filesDir, "transfer"),
                            "smb-down-" + remote.name)) { p ->
                        smbStatus = "下载 ${remote.name}：$p%"
                        updateRestoreService("下载 ${remote.name}…", p)
                    }
                }
                smbStatus = "下载完成，正在打开…"
                val finalDest = File(dest.parentFile, remote.name)
                dest.renameTo(finalDest)
                handedOff = true // 前台服务交接给打开包流程，不在此停
                openRestorePackage(Uri.fromFile(finalDest))
            } catch (e: CancellationException) {
                smbStatus = "下载已取消"
            } catch (e: Exception) {
                smbStatus = "下载失败：${e.message}"
                BackupService.showResult(getApplication(), "恢复备份",
                    smbStatus)
            } finally {
                if (!handedOff) BackupService.stop(getApplication())
                smbBusy = false
            }
        }
    }

    fun saveS3() {
        prefs.edit().putString("s3_endpoint", s3Endpoint.trim())
            .putString("s3_region", s3Region.trim())
            .putString("s3_bucket", s3Bucket.trim())
            .putString("s3_prefix", s3Prefix.trim())
            .putBoolean("s3_auto", s3AutoUpload).apply()
        if (s3AccessKey.isNotEmpty())
            SecureStore.put(getApplication(), "s3_access_key", s3AccessKey)
        else SecureStore.remove(getApplication(), "s3_access_key")
        if (s3SecretKey.isNotEmpty())
            SecureStore.put(getApplication(), "s3_secret_key", s3SecretKey)
        else SecureStore.remove(getApplication(), "s3_secret_key")
        s3Status = "已保存"
    }

    private fun s3Config(): S3ConfigData? {
        if (s3Endpoint.isBlank() || s3Region.isBlank() || s3Bucket.isBlank() ||
            s3AccessKey.isBlank() || s3SecretKey.isBlank()) return null
        return S3ConfigData(s3Endpoint.trim(), s3Region.trim(), s3Bucket.trim(),
            s3AccessKey.trim(), s3SecretKey.trim(), s3Prefix.trim())
    }

    fun testS3() {
        if (s3Busy) return
        saveS3()
        val cfg = s3Config()
        if (cfg == null) { s3Status = "请先填 Endpoint、Region、Bucket 和密钥"; return }
        s3Busy = true; s3Status = "正在连接…"
        viewModelScope.launch {
            s3Status = try {
                withContext(Dispatchers.IO) { S3Client(cfg).test() }
            } catch (e: Exception) { "连接失败：${e.message}" }
            s3Busy = false
        }
    }

    fun cleanupS3Incomplete() {
        if (s3Busy) return
        saveS3()
        val cfg = s3Config()
        if (cfg == null) { s3Status = "请先填 Endpoint、Region、Bucket 和密钥"; return }
        s3Busy = true; s3Status = "正在清理未完成上传…"
        viewModelScope.launch {
            s3Status = try {
                val n = withContext(Dispatchers.IO) { S3Client(cfg).abortIncompleteUploads() }
                if (n == 0) "没有未完成上传残留" else "已清理 $n 个未完成上传，占用稍后释放"
            } catch (e: Exception) { "清理失败：${e.message}" }
            s3Busy = false
        }
    }

    fun loadS3Files() {
        if (s3Busy) return
        val cfg = s3Config()
        if (cfg == null) { s3Status = "请先在设置页填 S3 配置"; return }
        s3Busy = true; s3Status = "正在列 S3 备份…"
        viewModelScope.launch {
            try {
                s3Files = withContext(Dispatchers.IO) { S3Client(cfg).listBackups() }
                s3Status = if (s3Files.isEmpty()) "S3 上没有备份包"
                    else "S3 上 ${s3Files.size} 个备份包"
            } catch (e: Exception) {
                s3Status = "列目录失败：${e.message}"
            } finally { s3Busy = false }
        }
    }

    /** 从 S3 下载备份包（Range 断点续传）到缓存再打开 */
    fun downloadS3AndOpen(remote: S3Client.RemoteFile) {
        if (s3Busy || restoreOpening || restoreBusy) return
        val cfg = s3Config() ?: return
        s3Busy = true
        startRestoreService("正在从 S3 下载备份包…")
        var handedOff = false
        downloadJob = viewModelScope.launch {
            try {
                val dest = File(getApplication<Application>().cacheDir,
                    "s3_download/" + remote.name + ".part")
                dest.parentFile?.mkdirs()
                withContext(Dispatchers.IO) {
                    S3Client(cfg).download(remote, dest,
                        isCancelled = { downloadJob?.isActive == false },
                        resumeFile = TransferState.fileFor(
                            File(getApplication<Application>().filesDir, "transfer"),
                            "s3-down-" + remote.name)) { p ->
                        s3Status = "下载 ${remote.name}：$p%"
                        updateRestoreService("下载 ${remote.name}…", p)
                    }
                }
                s3Status = "下载完成，正在打开…"
                val finalDest = File(dest.parentFile, remote.name)
                dest.renameTo(finalDest)
                handedOff = true
                openRestorePackage(Uri.fromFile(finalDest))
            } catch (e: CancellationException) {
                s3Status = "下载已取消（断点已保留，下次续传）"
            } catch (e: Exception) {
                s3Status = "下载失败：${e.message}"
                BackupService.showResult(getApplication(), "恢复备份", s3Status)
            } finally {
                if (!handedOff) BackupService.stop(getApplication())
                s3Busy = false
            }
        }
    }

    // ---- 手动上传本地备份（v1.5.4）：上传前逐个已配置目标查重 ----
    // 同名+同大小 = 已存在跳过；同名不同大小 = 冲突弹窗选覆盖/跳过；
    // 不存在 = 正常上传（复用各协议断点续传）。只传已配置目标，
    // 不受「自动上传」开关影响（手动即明确意图）。
    var manualUploadBusy by mutableStateOf(false)
    var manualUploadPercent by mutableStateOf(0)
    var manualUploadText by mutableStateOf("")
    var manualUploadResult by mutableStateOf("")
    // 冲突待决策：非空时恢复页弹窗，resolveManualConflicts(覆盖?)，null=取消全部
    var manualConflicts by mutableStateOf<List<String>>(emptyList())
    // 多个网盘配置时手动上传先选目的地：非空时恢复页弹窗勾选
    var manualDestOptions by mutableStateOf<List<String>>(emptyList())
    private var pendingDestUri: Uri? = null
    fun confirmManualDest(selected: Set<String>?) {
        val uri = pendingDestUri; pendingDestUri = null; manualDestOptions = emptyList()
        if (uri != null && !selected.isNullOrEmpty()) manualUpload(uri, selected)
    }
    private var manualUploadJob: Job? = null
    private var pendingManual: PendingManualUpload? = null

    private data class ManualTarget(
        val label: String,
        val resumeKey: String,
        val remoteSize: (String) -> Long?,
        val upload: (File, String, File?, () -> Boolean, (Int) -> Unit) -> Unit)

    private data class PendingManualUpload(
        val uri: Uri, val name: String, val size: Long,
        val plan: List<Pair<ManualTarget, Long?>>) // target to 远程大小(null=不存在)

    private fun manualTargets(): List<ManualTarget> {
        val out = mutableListOf<ManualTarget>()
        webDavConfig()?.let { cfg ->
            out += ManualTarget("WebDAV", "webdav-up-",
                { n -> WebDavClient(cfg.url, cfg.user, cfg.password).remoteFileSize(n) },
                { f, n, r, c, p ->
                    WebDavClient(cfg.url, cfg.user, cfg.password)
                        .upload(f, n, isCancelled = c, resumeFile = r, onProgress = p)
                })
        }
        smbConfig()?.let { cfg ->
            out += ManualTarget("SMB", "smb-up-",
                { n -> SmbClient(cfg).remoteFileSize(n) },
                { f, n, r, c, p ->
                    SmbClient(cfg).upload(f, n, isCancelled = c, resumeFile = r, onProgress = p)
                })
        }
        s3Config()?.let { cfg ->
            out += ManualTarget("S3", "s3-up-",
                { n -> S3Client(cfg).remoteFileSize(n) },
                { f, n, r, c, p ->
                    S3Client(cfg).upload(f, n, resumeFile = r, isCancelled = c, onProgress = p)
                })
        }
        return out
    }

    /** 手动上传入口：文件选择器选的任意 .zip/.zip.enc，或备份记录每项的上传按钮 */
    fun manualUpload(uri: Uri, chosen: Set<String>? = null) {
        if (manualUploadBusy) return
        if (busy || restoreBusy || restoreOpening || installBusy) {
            manualUploadResult = "有备份/恢复任务进行中，请等它完成或取消后再手动上传"
            return
        }
        val allTargets = manualTargets()
        if (chosen == null && allTargets.size > 1) {
            pendingDestUri = uri
            manualDestOptions = allTargets.map { it.label }
            return
        }
        val targets = if (chosen == null) allTargets else allTargets.filter { it.label in chosen }
        if (targets.isEmpty()) {
            manualUploadResult = "还没有配置任何网盘目标：请先在设置页「网盘备份」里配置 WebDAV / SMB / S3"
            return
        }
        manualUploadBusy = true
        manualUploadPercent = 0
        manualUploadResult = ""
        manualUploadText = "正在读取本地文件信息…"
        manualUploadJob = viewModelScope.launch {
            try {
                val (name, size) = withContext(Dispatchers.IO) { queryNameSize(uri) }
                if (!name.endsWith(".zip") && !name.endsWith(".zip.enc"))
                    throw IllegalStateException("只能上传备份包文件（.zip / .zip.enc）：$name")
                if (size <= 0) throw IllegalStateException("读不到本地文件大小：$name")
                manualUploadText = "正在比对服务端是否已有 $name…"
                val plan = withContext(Dispatchers.IO) {
                    targets.map { t ->
                        t to try { t.remoteSize(name) } catch (e: Exception) {
                            throw IllegalStateException("${t.label} 查重失败：${e.message}")
                        }
                    }
                }
                val conflicts = plan.filter { it.second != null && it.second != size }
                if (conflicts.isNotEmpty()) {
                    // 冲突先停下等用户决策，其余目标也不先传，避免传一半再取消
                    pendingManual = PendingManualUpload(uri, name, size, plan)
                    manualConflicts = conflicts.map { (t, remote) ->
                        "${t.label}：服务端已有同名文件，大小 " +
                            android.text.format.Formatter.formatShortFileSize(
                                getApplication(), remote ?: 0) +
                            "，本地 " + android.text.format.Formatter
                                .formatShortFileSize(getApplication(), size)
                    }
                    manualUploadText = "服务端有同名不同大小的文件，请选择处理方式"
                    return@launch
                }
                doManualUpload(PendingManualUpload(uri, name, size, plan), overwrite = false)
                manualUploadBusy = false
            } catch (e: CancellationException) {
                manualUploadResult = "手动上传已取消"
                manualUploadBusy = false
            } catch (e: Exception) {
                manualUploadResult = "手动上传失败：${e.message}"
                manualUploadBusy = false
            } finally {
                if (pendingManual == null) manualUploadText = ""
            }
        }
    }

    /** 冲突弹窗决策：true=覆盖冲突项，false=跳过冲突项其余照常，null=取消全部 */
    fun resolveManualConflicts(overwrite: Boolean?) {
        val pending = pendingManual ?: return
        pendingManual = null
        manualConflicts = emptyList()
        if (overwrite == null) {
            manualUploadResult = "已取消手动上传（服务端同名文件未改动）"
            manualUploadBusy = false
            manualUploadText = ""
            return
        }
        manualUploadJob = viewModelScope.launch {
            try {
                doManualUpload(pending, overwrite)
            } catch (e: CancellationException) {
                manualUploadResult = "手动上传已取消（断点已保留，下次手动上传同文件自动续传）"
            } catch (e: Exception) {
                manualUploadResult = "手动上传失败：${e.message}"
            } finally {
                manualUploadBusy = false
                manualUploadText = ""
            }
        }
    }

    fun cancelManualUpload() { manualUploadJob?.cancel() }

    private suspend fun doManualUpload(pending: PendingManualUpload, overwrite: Boolean) {
        val ctx = getApplication<Application>()
        val results = mutableListOf<String>()
        val toUpload = pending.plan.filter { (t, remote) ->
            when {
                remote == null -> true
                remote == pending.size -> {
                    results += "${t.label}：服务端已存在相同文件（同名同大小），跳过"
                    // 已传完的旧断点记录清掉，避免下次误续
                    TransferState.clear(TransferState.fileFor(
                        File(ctx.filesDir, "transfer"), t.resumeKey + pending.name))
                    false
                }
                overwrite -> true
                else -> {
                    results += "${t.label}：服务端同名文件大小不同，已按选择跳过"
                    false
                }
            }
        }
        if (toUpload.isEmpty()) {
            manualUploadResult = results.joinToString("\n")
            TaskLog.record(ctx, "手动上传", pending.name, pending.size, true,
                results.joinToString("；"))
            refreshTaskHistory()
            return
        }
        BackupService.onCancel = { cancelManualUpload() }
        BackupService.start(ctx, title = "手动上传备份",
            text = "准备上传 ${pending.name}…", cancelLabel = "取消上传")
        var tempCopy: File? = null
        try {
            val local = withContext(Dispatchers.IO) {
                resolveLocalFile(pending.uri, pending.name, pending.size) { p ->
                    // 进度单一数据源：IO 回调直写状态（Compose snapshot 线程安全）
                    // + 同一回调直发通知，不经 Main 队列，后台不冻结
                    manualUploadText = "准备本地文件 ${pending.name}：$p%"
                    manualUploadPercent = p
                    BackupService.update(ctx, "准备本地文件…", p,
                        title = "手动上传备份", cancelLabel = "取消上传")
                }.also { if (it.second) tempCopy = it.first }
            }.first
            toUpload.forEachIndexed { idx, (t, remote) ->
                if (manualUploadJob?.isActive == false)
                    throw CancellationException("已取消")
                val isOverwrite = remote != null && remote != pending.size
                if (isOverwrite) {
                    // 覆盖时清旧断点：否则上传会把服务端旧文件当断点续写，
                    // 前半截仍是旧内容（SMB 随机写尤其危险）
                    TransferState.clear(TransferState.fileFor(
                        File(ctx.filesDir, "transfer"), t.resumeKey + pending.name))
                }
                manualUploadText = "上传 ${t.label}（${idx + 1}/${toUpload.size}）…"
                manualUploadPercent = 0
                try {
                    withContext(Dispatchers.IO) {
                        t.upload(local, pending.name,
                            TransferState.fileFor(File(ctx.filesDir, "transfer"),
                                t.resumeKey + pending.name),
                            { manualUploadJob?.isActive == false }) { p ->
                            manualUploadPercent = p
                            manualUploadText =
                                "上传 ${t.label} ${pending.name}：$p%（${idx + 1}/${toUpload.size}）"
                            BackupService.update(ctx,
                                "上传 ${t.label} ${pending.name}…", p,
                                title = "手动上传备份", cancelLabel = "取消上传")
                        }
                    }
                    results += "${t.label}：" +
                        if (isOverwrite) "已覆盖上传成功" else "上传成功"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    results += "${t.label}：上传失败：${e.message}"
                }
            }
            manualUploadResult = results.joinToString("\n")
            val ok = results.none { it.contains("失败") }
            TaskLog.record(ctx, "手动上传", pending.name, pending.size, ok,
                results.joinToString("；"))
            refreshTaskHistory()
            BackupService.showResult(ctx, "手动上传备份",
                if (ok) "${pending.name} 处理完成" else "${pending.name} 部分失败，详情见恢复页")
        } finally {
            tempCopy?.delete()
            BackupService.stop(ctx)
        }
    }

    /** 本地文件名称+大小（SAF/MediaStore 通用） */
    private fun queryNameSize(uri: Uri): Pair<String, Long> {
        val ctx = getApplication<Application>()
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            return f.name to f.length()
        }
        var name = ""
        var size = -1L
        ctx.contentResolver.query(uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME,
                android.provider.OpenableColumns.SIZE),
            null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: ""
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        if (name.isEmpty()) name = uri.lastPathSegment?.substringAfterLast('/') ?: ""
        if (size <= 0) size = runCatching {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, uri)
                ?.length() ?: -1L
        }.getOrDefault(-1L)
        return name to size
    }

    /**
     * 上传客户端是 File 随机读（断点续传要 seek）。优先解析真实路径零拷贝
     * （备份记录在 Download/HuxiaoBackup 一般可直读）；解析不到才拷到缓存，
     * 拷前查剩余空间，拷完由调用方删除。返回 文件 to 是否临时副本。
     */
    private fun resolveLocalFile(uri: Uri, name: String, size: Long,
                                 onCopyProgress: (Int) -> Unit): Pair<File, Boolean> {
        val ctx = getApplication<Application>()
        val candidates = mutableListOf<File>()
        if (uri.scheme == "file") uri.path?.let { candidates += File(it) }
        runCatching {
            ctx.contentResolver.query(uri,
                arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { candidates += File(it) }
            }
        }
        val download = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS)
        candidates += File(File(download, "HuxiaoBackup"), name)
        candidates += File(download, name)
        candidates.firstOrNull { it.exists() && it.canRead() && it.length() == size }
            ?.let { return it to false }
        val dir = File(ctx.cacheDir, "manual_upload").apply { mkdirs() }
        val avail = android.os.StatFs(dir.absolutePath).availableBytes
        if (avail < size + 512L * 1024 * 1024) throw IllegalStateException(
            "本地文件无法直读、需先拷到缓存，但剩余空间不足（需约 " +
                android.text.format.Formatter.formatShortFileSize(ctx, size) + "）")
        val dest = File(dir, name)
        dest.delete()
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            dest.outputStream().buffered().use { out ->
                val buf = ByteArray(65536)
                var done = 0L
                var last = -1
                while (true) {
                    if (manualUploadJob?.isActive == false)
                        throw CancellationException("已取消")
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n); done += n
                    val p = (done * 100 / size.coerceAtLeast(1)).toInt()
                    if (p != last) { last = p; onCopyProgress(p) }
                }
            }
        } ?: throw IllegalStateException("无法打开本地文件：$name")
        if (dest.length() != size) {
            dest.delete()
            throw IllegalStateException("本地文件读取不完整：${dest.length()}/$size")
        }
        return dest to true
    }

    fun refreshTaskHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val list = TaskLog.list(getApplication())
            withContext(Dispatchers.Main) { taskHistory = list }
        }
    }

    fun clearTaskHistory() {
        TaskLog.clear(getApplication())
        taskHistory = emptyList()
    }

    fun setDestTree(uri: Uri?, label: String) {
        destTreeUri = uri
        destLabel = label
        prefs.edit().putString("dest_tree_uri", uri?.toString())
            .putString("dest_label", label).apply()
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
        if (installBusy || busy) return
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
        startRestoreService("正在静默安装应用…")
        installJob = viewModelScope.launch {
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
                    if (!isActive) throw CancellationException("恢复已取消")
                    val label = files.first().first
                    installText = "正在安装 $label（${idx + 1}/${targets.size}）…"
                    installPercent = idx * 100 / targets.size
                    updateRestoreService(installText, installPercent)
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
                BackupService.showResult(getApplication(), "恢复备份",
                    "应用安装完成：$installSummary")
            } catch (e: CancellationException) {
                installSummary = "静默安装已取消（已装 $okCount 个，未装的下次可重试）"
                BackupService.showResult(getApplication(), "恢复备份", installSummary)
            } catch (e: Exception) {
                installSummary = "静默安装中断：${e.message}"
                BackupService.showResult(getApplication(), "恢复备份", installSummary)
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
                BackupService.stop(getApplication())
                installBusy = false
                installJob = null
            }
        }
    }

    /** 打开备份包（解压整个 zip）：IO 线程执行，结果回填 ViewModel，切页不中断。
     *  加密包先弹密码框（pendingDecryptUri），输完调 openRestorePackageWithPassword。 */
    fun openRestorePackage(uri: Uri) {
        if (restoreOpening || restoreBusy || busy) return
        openJob = viewModelScope.launch {
            val encrypted = withContext(Dispatchers.IO) {
                RestoreManager.isEncryptedPackage(getApplication(), uri)
            }
            if (encrypted) { pendingDecryptUri = uri; return@launch }
            doOpenRestorePackage(uri, null)
        }
    }

    fun openRestorePackageWithPassword(password: String) {
        val uri = pendingDecryptUri ?: return
        pendingDecryptUri = null
        if (restoreOpening || restoreBusy || busy) return
        openJob = viewModelScope.launch { doOpenRestorePackage(uri, password.toCharArray()) }
    }

    private suspend fun doOpenRestorePackage(uri: Uri, password: CharArray?) {
        restoreOpening = true
        openPercent = 0; openText = "正在打开备份包…"
        startRestoreService(openText)
        val job = openJob
        try {
                startupCleanup.await() // 等启动清理结束再解压，防竞态删文件
                val opened = withContext(Dispatchers.IO) {
                    RestoreManager.openPackage(getApplication(), uri, password,
                        onProgress = { text, percent ->
                            openText = text; openPercent = percent
                            updateRestoreService(text, percent)
                        },
                        isCancelled = { job?.isActive == false })
                }
                restorePkg = opened; restoreError = ""
                restoreHints = RestoreManager.permissionChecklist(getApplication(), opened)
                restoreResults = emptyList(); restoreDetail = ""; apkInstallIdx = 0
                BackupService.showResult(getApplication(), "恢复备份",
                    "备份包已打开，可开始恢复")
        } catch (e: CancellationException) {
            restoreError = "已取消打开备份包"; restorePkg = null
        } catch (e: Exception) {
            restoreError = "打开备份包失败：${e.message}"; restorePkg = null
            BackupService.showResult(getApplication(), "恢复备份", restoreError)
        } finally {
            BackupService.stop(getApplication())
            restoreOpening = false; openText = ""; openPercent = 0
            openJob = null; refreshCacheSize()
        }
    }

    var localDeleteText by mutableStateOf("")

    /** 手动删除本地备份包（上传服务端后腾空间）；只删本地文件，不动网盘副本 */
    fun deleteLocalBackup(b: RecentBackup) {
        if (busy || restoreBusy || restoreOpening || manualUploadBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<android.app.Application>()
            val ok = runCatching {
                if (b.uri.scheme == "file") File(b.uri.path ?: "").delete()
                else {
                val doc = androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, b.uri)
                if (doc != null && doc.exists() && doc.delete()) true
                else ctx.contentResolver.delete(b.uri, null, null) > 0
                }
            }.getOrDefault(false)
            localDeleteText = if (ok) "已删除本地备份 ${b.name}（${b.size}），网盘副本不受影响"
                else "删除失败：${b.name}，请在文件管理器里手动删除"
            loadRecentBackups()
        }
    }

    fun loadRecentBackups() {
        viewModelScope.launch(Dispatchers.IO) {
            val builtIn = queryBuiltInBackups(getApplication())
            val local = queryRecentBackups(getApplication(), lastBackupName, lastBackupMillis)
            val saf = destTreeUri?.let { querySafBackups(getApplication(), it) } ?: emptyList()
            recentBackups = (builtIn + saf + local).distinctBy { it.name }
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
                                updateStatus = "下载 v${info.version}：$p%"
                            },
                            onError = { msg ->
                                updateStatus = msg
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
        if (restoreBusy || restoreOpening || installBusy) {
            backupDetail = "恢复进行中，请等恢复完成或取消后再备份"; return
        }
        if (includeApk && selectedPkgs.isEmpty() && !includeMedia && !includeContacts && !includeCallLog && !includeCalendar && !includeSettings && !includeLauncher) {
            appsExpanded = true
            backupDetail = "请至少勾选一项要备份的内容"; return
        }
        if (encryptEnabled && encryptPassword.isEmpty()) {
            backupDetail = "已开启加密，请先设置备份密码（忘记将无法恢复）"; return
        }
        if (encryptEnabled && encryptPassword != encryptPasswordConfirm) {
            backupDetail = "加密密码两次输入不一致，请重新输入确认后再备份"; return
        }
        if (webDavAutoUpload && webDavConfig() == null) {
            backupDetail = "已开启 WebDAV 自动上传，请先在设置页填地址和账号"; return
        }
        if (smbAutoUpload && smbConfig() == null) {
            backupDetail = "已开启 SMB 自动上传，请先在设置页填服务器、共享名和账号"; return
        }
        if (s3AutoUpload && s3Config() == null) {
            backupDetail = "已开启 S3 自动上传，请先在设置页填 Endpoint/Region/Bucket/密钥"; return
        }
        busy = true
        progressPercent = 0
        backupDone = false
        backupItems = emptyList()
        backupDetail = ""
        val sel = BackupSelection(
            includeApk = includeApk, apkPkgs = selectedPkgs,
            includeContacts = includeContacts, includeCallLog = includeCallLog,
            includeMedia = includeMedia, mediaTreeUris = mediaTreeUris,
            includeCalendar = includeCalendar, includeSettings = includeSettings,
            includeLauncher = includeLauncher, incremental = incremental,
            encryptPassword = if (encryptEnabled) encryptPassword.toCharArray() else null,
            webDav = if (webDavAutoUpload) webDavConfig() else null,
            smb = if (smbAutoUpload) smbConfig() else null,
            s3 = if (s3AutoUpload) s3Config() else null,
            includeAppData = includeAppData,
            destTreeUri = destTreeUri)
        // 前台服务保活：10GB 长备份切后台/息屏不被系统回收；通知取消按钮接 cancelBackup
        BackupService.onCancel = { cancelBackup() }
        BackupService.start(getApplication())
        CrashLog.breadcrumb(getApplication(), "备份开始", force = true)
        backupJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                startupCleanup.await() // 等启动清理结束再写暂存，防竞态删文件
                val engine = RootlessEngine(getApplication())
                val outcome = BackupManager.runBackup(getApplication(), engine, sel) { text, percent ->
                    progressText = text
                    progressPercent = percent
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
                backupDetail = "备份完成：${outcome.zipName}（$sizeText）\nSHA-256: ${outcome.zipSha256}" +
                    if (outcome.extraNote.isNotEmpty()) "\n" + outcome.extraNote else ""
                backupDone = true
                TaskLog.record(getApplication(), "备份", outcome.zipName,
                    outcome.zipSize, true, outcome.extraNote)
                refreshTaskHistory()
                BackupService.showResult(getApplication(), "一键备份",
                    "备份完成：${outcome.zipName}（$sizeText）")
                loadRecentBackups()
            } catch (e: CancellationException) {
                TaskLog.record(getApplication(), "备份", "", 0, false, "已取消")
                refreshTaskHistory()
                lastBackupResult = "已取消"
                backupDetail = "备份已取消"
                backupDone = false
            } catch (e: Throwable) {
                // 含 OutOfMemoryError 等 Error：不闪退，写崩溃日志供回传定位
                CrashLog.appendCrash(getApplication(), Thread.currentThread(), e)
                lastBackupResult = "失败"
                backupDetail = if (e is OutOfMemoryError)
                    "备份失败：内存不足（数据量过大）。请减少勾选范围后重试，缓存已自动清理。"
                else "备份失败：${e.message ?: e.javaClass.simpleName}（详情见设置页崩溃日志）"
                backupDone = false
                TaskLog.record(getApplication(), "备份", "", 0, false,
                    e.message ?: e.javaClass.simpleName)
                refreshTaskHistory()
            } finally {
                // 正常收尾（成功/失败/取消）清面包屑；只有被杀进程时它才留下来
                CrashLog.clearBreadcrumb(getApplication())
                BackupService.stop(getApplication())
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
        if (restoreBusy || busy) return
        restoreBusy = true
        restorePercent = 0
        restoreProgressText = "准备恢复…"
        restoreResults = emptyList()
        restoreDetail = ""
        startRestoreService(restoreProgressText)
        restoreJob = viewModelScope.launch {
            try {
                val ctx = getApplication<Application>()
                val results = withContext(Dispatchers.IO) {
                    val out = mutableListOf<RestoreResult>()
                    suspend fun step(text: String, percent: Int, block: () -> RestoreResult) {
                        if (restoreJob?.isActive == false)
                            throw CancellationException("恢复已取消")
                        withContext(Dispatchers.Main) {
                            restoreProgressText = text
                            restorePercent = percent
                        }
                        updateRestoreService(text, percent)
                        out += block()
                    }
                    val steps = listOf<Pair<String, () -> RestoreResult>>(
                        "恢复通讯录…" to { RestoreManager.restoreContacts(ctx, pkg) },
                        "恢复通话记录…" to { RestoreManager.restoreCallLog(ctx, pkg) },
                        "恢复日历…" to { RestoreManager.restoreCalendar(ctx, pkg) },
                        "恢复系统设置…" to { RestoreManager.restoreSettings(ctx, pkg) },
                        "桌面清单…" to { RestoreManager.launcherSummary(pkg) },
                        "恢复应用数据…" to { RestoreManager.restoreAppData(ctx, pkg) },
                        "恢复媒体文件…" to {
                            RestoreManager.restoreMedia(ctx, pkg,
                                onProgress = { name, done, total ->
                                    val pct = if (total > 0)
                                        83 + done * 17 / total else 83
                                    restoreProgressText = "恢复媒体 $name（${done + 1}/$total）…"
                                    restorePercent = pct
                                    updateRestoreService("恢复媒体 $name…", pct)
                                },
                                isCancelled = { restoreJob?.isActive == false })
                        },
                    )
                    steps.forEachIndexed { idx, (text, block) ->
                        step(text, idx * 100 / steps.size) { block() }
                    }
                    withContext(Dispatchers.Main) {
                        restoreProgressText = "恢复完成"
                        restorePercent = 100
                    }
                    out
                }
                restoreResults = results
                TaskLog.record(getApplication(), "恢复",
                    pkg.manifest.optString("created_at"), 0,
                    results.all { it.ok },
                    results.joinToString("；") { "${it.type}:${if (it.ok) "成功" else "失败"}" })
                refreshTaskHistory()
                BackupService.showResult(getApplication(), "恢复备份",
                    if (results.all { it.ok }) "恢复完成" else "恢复完成（部分失败，详情见恢复页）")
                // 三项都成功才删解压的媒体/数据文件；有失败保留供重试
                if (results.isNotEmpty() && results.all { it.ok }) {
                    withContext(Dispatchers.IO) { RestoreManager.clearRestoredData(pkg) }
                }
                refreshCacheSize()
            } catch (e: CancellationException) {
                restoreDetail = "恢复已取消（已恢复的部分保留，可重新恢复）"
                BackupService.showResult(getApplication(), "恢复备份", restoreDetail)
            } catch (e: OutOfMemoryError) {
                restoreDetail = "恢复失败：内存不足（备份包过大）"
                BackupService.showResult(getApplication(), "恢复备份", restoreDetail)
            } catch (e: Exception) {
                restoreDetail = "恢复失败：${e.message}"
                BackupService.showResult(getApplication(), "恢复备份", restoreDetail)
            } finally {
                BackupService.stop(getApplication())
                restoreBusy = false
                restoreProgressText = ""
                restorePercent = 0
                restoreJob = null
            }
        }
    }
}

data class RecentBackup(val uri: Uri, val name: String, val time: String, val size: String)

/** 一键恢复内置目录直读：/storage/emulated/0/Download/HuxiaoBackup/（分区存储无权限时返回空，靠 MediaStore 兜底） */
private fun queryBuiltInBackups(ctx: Context): List<RecentBackup> = runCatching {
    val dir = File("/storage/emulated/0/Download/HuxiaoBackup")
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    (dir.listFiles() ?: emptyArray())
        .filter { f -> f.isFile &&
            (f.name.startsWith("huxiao-backup-") || f.name.startsWith("huxiao-photos-")) &&
            (f.name.endsWith(".zip") || f.name.endsWith(".zip.enc")) }
        .sortedByDescending { it.name }
        .map { f -> RecentBackup(Uri.fromFile(f), f.name,
            fmt.format(Date(f.lastModified())),
            android.text.format.Formatter.formatShortFileSize(ctx, f.length())) }
}.getOrDefault(emptyList())

/** 只读查询本应用写入的备份包；重装后系统可能不再返回旧文件，此时手动选择 */
private fun queryRecentBackups(ctx: Context, lastName: String = "", lastMillis: Long = 0L): List<RecentBackup> = runCatching {
    val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val out = mutableListOf<RecentBackup>()
    ctx.contentResolver.query(base,
        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.SIZE),
        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
        arrayOf("huxiao-backup-%.zip", "huxiao-backup-%.zip.enc", "huxiao-photos-%.zip", "huxiao-photos-%.zip.enc"),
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


/** SAF 备份位置里的备份包列表（USB/自选目录） */
private fun querySafBackups(ctx: Context, treeUri: Uri): List<RecentBackup> = runCatching {
    val dir = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, treeUri)
        ?: return emptyList()
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    dir.listFiles()
        .filter { f ->
            val n = f.name ?: ""
            f.isFile && (n.startsWith("huxiao-backup-") || n.startsWith("huxiao-photos-")) &&
                (n.endsWith(".zip") || n.endsWith(".zip.enc"))
        }
        .sortedByDescending { it.name }
        .map { f ->
            RecentBackup(f.uri, f.name ?: "",
                fmt.format(Date(f.lastModified())),
                android.text.format.Formatter.formatShortFileSize(ctx, f.length()))
        }
}.getOrDefault(emptyList())
