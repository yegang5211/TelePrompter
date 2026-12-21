package com.example.teleprompter.update

import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root 静默安装通道：
 * 1. 通过 `su -c id` 判断是否有可用 root；
 * 2. 把 APK 复制到 /data/local/tmp（pm 无法直接读应用私有目录）；
 * 3. 执行 `pm install -r --user <当前用户> <apk>`；
 * 4. 无论成功失败都删除临时文件。
 *
 * 注意：安装当前正在运行的应用会把本进程杀掉，这是正常现象；
 * 新版本启动后如果更新成功，不会再出现旧版本号。
 */
object RootInstaller {
    const val TEMP_APK_PATH = "/data/local/tmp/teleprompter_update.apk"
    private const val DETECT_TIMEOUT_SEC = 30L
    private const val INSTALL_TIMEOUT_SEC = 120L

    data class InstallResult(val success: Boolean, val message: String)

    @Volatile
    private var rootAvailable: Boolean? = null

    /** 是否有 root（首次调用可能弹出 Root 授权框）；结果在进程内缓存 */
    suspend fun isRootAvailable(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!force) {
            rootAvailable?.let { return@withContext it }
        }
        val result = runSu("id", DETECT_TIMEOUT_SEC)
        val ok = result.exitCode == 0 &&
            result.output.contains("uid=0") &&
            !result.timedOut
        rootAvailable = ok
        ok
    }

    /** 用 root 静默安装 APK */
    suspend fun install(apkFile: File): InstallResult = withContext(Dispatchers.IO) {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return@withContext InstallResult(false, "安装包文件不存在")
        }
        if (!isRootAvailable()) {
            return@withContext InstallResult(false, "未获取到 root 权限")
        }
        // Android app uid = userId * 100000 + appId，避免依赖隐藏的 UserHandle API
        val userId = runCatching { Process.myUid() / 100000 }.getOrDefault(0)
        val command = buildInstallCommand(apkFile.absolutePath, userId, TEMP_APK_PATH)
        val result = runSu(command, INSTALL_TIMEOUT_SEC)
        if (result.timedOut) {
            return@withContext InstallResult(false, "Root 安装超时（${INSTALL_TIMEOUT_SEC}秒）")
        }
        val out = result.output.trim()
        val lower = out.lowercase()
        val failed = result.exitCode != 0 ||
            lower.contains("failure") ||
            lower.contains("error")
        if (failed) {
            return@withContext InstallResult(false, summarize(out, result.exitCode))
        }
        if (!lower.contains("success")) {
            return@withContext InstallResult(
                false,
                "Root 安装未返回 Success：${summarize(out, result.exitCode)}"
            )
        }
        InstallResult(true, "Success")
    }

    /** 构造 su -c 执行的安装命令（公开以便单元测试校验路径转义与清理逻辑） */
    fun buildInstallCommand(sourcePath: String, userId: Int, tempPath: String): String {
        val src = shellQuote(sourcePath)
        val tmp = shellQuote(tempPath)
        return "cp $src $tmp && chmod 644 $tmp && pm install -r --user $userId $tmp; " +
            "RC=\$?; rm -f $tmp; exit \$RC"
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun summarize(output: String, exitCode: Int): String {
        val text = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(4)
            .joinToString("；")
        return if (text.isNotBlank()) text else "退出码 $exitCode"
    }

    private data class SuResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean
    )

    private fun runSu(command: String, timeoutSec: Long): SuResult {
        val process = try {
            ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            return SuResult(-1, "无法执行 su：${e.message ?: e.javaClass.simpleName}", false)
        }
        val output = StringBuffer()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        output.append(line).append('\n')
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = try {
            process.waitFor(timeoutSec, TimeUnit.SECONDS)
        } catch (e: Exception) {
            false
        }
        if (!finished) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
            return SuResult(-1, output.toString(), true)
        }
        try {
            reader.join(1000)
        } catch (_: Throwable) {
        }
        val exit = try {
            process.exitValue()
        } catch (_: Throwable) {
            -1
        }
        return SuResult(exit, output.toString(), false)
    }
}
