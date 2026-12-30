package cc.huxiao.backup.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.File
import kotlin.coroutines.resume

/**
 * Shizuku 静默安装。
 *
 * Shizuku API 13.1.5 的 Shizuku.newProcess 已私有化（官方要求改用 UserService），
 * 因此这里用 UserService：服务进程以 shell（uid 2000）或 root 身份运行，
 * 在其中用 PackageInstaller 会话命令一次装完同包的 base + split：
 * `pm install-create -r -t -S <total>` → 逐个 `pm install-write` → `pm install-commit`。
 * 注意 `install-multiple` 是电脑端 adb 的命令，手机端 pm 没有这个子命令
 * （v1.2.0 真机 71 个应用全报 Unknown command: install-multiple）。
 * 通信用裸 Binder transact（不用 AIDL，避免引入 aidl 构建配置）：
 * 客户端 writeStringArray(paths)，服务端回 writeInt(exitCode) + writeString(output)。
 */
object ShizukuInstaller {

    const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST_CODE = 1001
    const val TRANSACTION_INSTALL = 1
    const val TRANSACTION_SHELL = 2
    private const val TRANSACTION_DESTROY = 16777115

    enum class State { NOT_INSTALLED, NOT_RUNNING, PRE_V11, NOT_GRANTED, READY }

    fun isManagerInstalled(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(MANAGER_PACKAGE, 0); true
    }.getOrDefault(false)

    /** 当前 Shizuku 状态。pingBinder 为 false 时不能调其他 Shizuku 方法（会抛异常）。 */
    fun state(ctx: Context): State {
        if (!Shizuku.pingBinder()) {
            return if (isManagerInstalled(ctx)) State.NOT_RUNNING else State.NOT_INSTALLED
        }
        return runCatching {
            when {
                Shizuku.isPreV11() -> State.PRE_V11
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> State.READY
                else -> State.NOT_GRANTED
            }
        }.getOrDefault(State.NOT_RUNNING)
    }

    fun statusText(state: State): String = when (state) {
        State.NOT_INSTALLED -> "未安装 Shizuku：安装并启动后可一键静默安装全部应用；未就绪时仍可逐个安装。"
        State.NOT_RUNNING -> "Shizuku 未运行：打开 Shizuku，用无线调试（或已配对的启动方式）启动服务后再回来。"
        State.PRE_V11 -> "Shizuku 版本太旧（pre-v11）：请升级 Shizuku 后再用静默安装。"
        State.NOT_GRANTED -> "Shizuku 已运行但未授权：点「申请 Shizuku 授权」，在弹窗里允许本应用。"
        State.READY -> "Shizuku 已授权，可一键静默安装全部应用。"
    }

    private fun userServiceArgs(ctx: Context) = Shizuku.UserServiceArgs(
        ComponentName(ctx.packageName, ShizukuInstallService::class.java.name))
        .daemon(false)
        .tag("huxiao-backup-installer")
        .version(1)
        .processNameSuffix("shizuku")

    /** 绑定 UserService，超时或失败返回 null。调用方用完须 unbind。 */
    suspend fun bind(ctx: Context): Pair<IBinder, ServiceConnection>? {
        val connRef = arrayOfNulls<ServiceConnection>(1)
        val binder = withTimeoutOrNull(20_000) {
            suspendCancellableCoroutine<IBinder?> { cont ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        if (cont.isActive) cont.resume(service)
                    }
                    override fun onServiceDisconnected(name: ComponentName?) {}
                }
                connRef[0] = conn
                runCatching { Shizuku.bindUserService(userServiceArgs(ctx), conn) }
                    .onFailure { if (cont.isActive) cont.resume(null) }
            }
        }
        val conn = connRef[0]
        return if (binder != null && conn != null) binder to conn else null
    }

    fun unbind(ctx: Context, conn: ServiceConnection) {
        runCatching { Shizuku.unbindUserService(userServiceArgs(ctx), conn, true) }
    }

    data class InstallResult(val ok: Boolean, val output: String)

    /** 同步调用服务进程执行会话安装。须在 IO 线程调用。pkgName 仅用于拼临时文件名。 */
    fun install(binder: IBinder, pkgName: String, apkPaths: List<String>): InstallResult {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeString(pkgName)
            data.writeStringArray(apkPaths.toTypedArray())
            val sent = binder.transact(TRANSACTION_INSTALL, data, reply, 0)
            if (!sent) return InstallResult(false, "与 Shizuku 服务通信失败")
            val code = reply.readInt()
            val output = reply.readString() ?: ""
            InstallResult(code == 0 && output.contains("Success"), output.trim())
        } catch (e: Exception) {
            InstallResult(false, "安装调用失败：${e.message}")
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    /**
     * 通用 shell 执行（v1.5.0 应用数据尝试备份用）：服务进程以 shell 身份
     * 执行命令数组，带超时（bu backup 等可能等确认挂起，超时强杀如实报错）。
     * 须在 IO 线程调用。命令由调用方拼装，包名/路径须先净化防注入。
     */
    fun shell(binder: IBinder, cmd: List<String>, timeoutMs: Long = 60_000): InstallResult {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeStringArray(cmd.toTypedArray())
            data.writeLong(timeoutMs)
            val sent = binder.transact(TRANSACTION_SHELL, data, reply, 0)
            if (!sent) return InstallResult(false, "与 Shizuku 服务通信失败")
            val code = reply.readInt()
            val output = reply.readString() ?: ""
            InstallResult(code == 0, output.trim())
        } catch (e: Exception) {
            InstallResult(false, "shell 调用失败：${e.message}")
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    /**
     * shell 身份读不到本应用私有 cacheDir，先把 APK 拷到外部专属目录
     * （Android/data/<pkg>/files，shell 可读），装完清理。
     */
    fun stageApks(ctx: Context, files: List<File>): List<File> {
        val dir = File(ctx.getExternalFilesDir(null), "install-tmp").apply {
            deleteRecursively(); mkdirs()
        }
        return files.map { src ->
            File(dir, src.name).also { dest -> src.copyTo(dest, overwrite = true) }
        }
    }

    fun clearStaged(ctx: Context) {
        runCatching { File(ctx.getExternalFilesDir(null), "install-tmp").deleteRecursively() }
    }
}

/** 在 Shizuku 服务进程（shell/root 身份）中运行。必须有无参构造。 */
class ShizukuInstallService : Binder() {

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            ShizukuInstaller.TRANSACTION_INSTALL -> {
                val pkgName = data.readString().orEmpty()
                val paths = data.createStringArray()?.toList().orEmpty()
                val (exit, output) = runInstall(pkgName, paths)
                reply?.writeInt(exit)
                reply?.writeString(output)
                return true
            }
            ShizukuInstaller.TRANSACTION_SHELL -> {
                val cmd = data.createStringArray()?.toList().orEmpty()
                val timeoutMs = data.readLong()
                val (exit, output) = runShell(cmd, timeoutMs)
                reply?.writeInt(exit)
                reply?.writeString(output)
                return true
            }
            16777115 -> { // destroy（官方约定事务码）
                reply?.writeInt(0)
                Thread { Thread.sleep(100); kotlin.system.exitProcess(0) }.start()
                return true
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun runCmd(cmd: List<String>): Pair<Int, String> = try {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        proc.waitFor() to output.trim()
    } catch (e: Exception) {
        1 to "执行 ${cmd.joinToString(" ")} 失败：${e.message}"
    }

    /** 通用 shell：输出限长防 Parcel 溢出；超时强杀（bu 等确认场景） */
    private fun runShell(cmd: List<String>, timeoutMs: Long): Pair<Int, String> {
        if (cmd.isEmpty()) return 1 to "空命令"
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine {
                        if (sb.length < 8000) sb.append(it).append("\n")
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(1000)
                124 to "命令超时（${timeoutMs / 1000} 秒，已强杀）：$sb"
            } else {
                reader.join(2000)
                proc.exitValue() to sb.toString().trim()
            }
        } catch (e: Exception) {
            1 to "执行失败：${e.message}"
        }
    }

    /**
     * PackageInstaller 会话安装：create → write（base+split 同一 session）→ commit。
     * pm install-write 拒绝读 Android/data/... 下文件（真机报
     * "Consider using a file under /data/local/tmp/"），故先以 shell 身份把 APK
     * 拷到 /data/local/tmp/huxiao-install/ 再 write，装完（成功/失败）清理。
     * 临时文件名用净化后的包名+序号+时间戳拼，不用原始文件名防路径注入。
     * 必须显式 --user 0 指定主用户：不指定时 shell 身份的默认目标用户在
     * 带分身/双开的机型上会装进分身用户（v1.2.2 真机 71 个应用全带分身角标）。
     * --user 是 AOSP PackageManagerShellCommand 统一 install 选项解析的一部分，
     * install-create 与 install 共用，参数放在 -S 之前。
     * 任一步失败则 abandon 清理会话，返回完整输出方便定位。
     */
    private fun runInstall(pkgName: String, paths: List<String>): Pair<Int, String> {
        if (paths.isEmpty()) return 1 to "没有可安装的 APK"
        val log = StringBuilder()
        val safePkg = pkgName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "pkg" }
        val tmpDir = "/data/local/tmp/huxiao-install"
        val stamp = System.currentTimeMillis()
        val tmpPaths = mutableListOf<String>()
        try {
            val (mkdirCode, mkdirOut) = runCmd(listOf("mkdir", "-p", tmpDir))
            if (mkdirCode != 0) return 1 to "创建临时目录失败：$mkdirOut"
            paths.forEachIndexed { index, path ->
                val dest = "$tmpDir/${safePkg}_${stamp}_$index.apk"
                val (cpCode, cpOut) = runCmd(listOf("cp", path, dest))
                log.append(cpOut)
                if (cpCode != 0 || !File(dest).exists()) {
                    return 1 to "拷贝 APK 到 /data/local/tmp 失败（${File(path).name}）：$log"
                }
                tmpPaths += dest
            }
            val total = tmpPaths.sumOf { File(it).length() }
            val (createCode, createOut) = runCmd(
                listOf("pm", "install-create", "-r", "-t", "--user", "0", "-S", total.toString()))
            log.append(createOut)
            val sessionId = Regex("\\[(\\d+)]").find(createOut)?.groupValues?.get(1)
            if (createCode != 0 || sessionId == null) {
                return 1 to "创建安装会话失败：$log"
            }
            tmpPaths.forEachIndexed { index, path ->
                val size = File(path).length()
                val (writeCode, writeOut) = runCmd(listOf(
                    "pm", "install-write", "-S", size.toString(), sessionId, index.toString(), path))
                log.append("\n").append(writeOut)
                if (writeCode != 0 || !writeOut.contains("Success")) {
                    runCmd(listOf("pm", "install-abandon", sessionId))
                    return 1 to "写入 APK 失败（${File(path).name}）：$log"
                }
            }
            val (commitCode, commitOut) = runCmd(listOf("pm", "install-commit", sessionId))
            log.append("\n").append(commitOut)
            if (commitCode != 0 || !commitOut.contains("Success")) {
                runCmd(listOf("pm", "install-abandon", sessionId))
                return 1 to "提交安装失败：$log"
            }
            return 0 to "Success"
        } finally {
            tmpPaths.forEach { runCmd(listOf("rm", "-f", it)) }
        }
    }
}
