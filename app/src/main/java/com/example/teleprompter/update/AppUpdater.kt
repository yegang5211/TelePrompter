package com.example.teleprompter.update

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/** 从 GitHub Release 的 update.json 解析出的新版本信息 */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val notes: String,
    val apkUrl: String,
    val apkSha256: String,
    val apkFileName: String,
    val apkSize: Long = 0L
)

/**
 * 更新清单地址：GitHub Releases 最新版本的 update.json。
 * 每次发布新版本时由 publish_release.sh 生成并上传，客户端直接从这里读取，
 * 不需要 GitHub API Token，也不会触发 API 限流。
 */
object UpdateManifest {
    const val URL = "https://github.com/yegang5211/TelePrompter/releases/latest/download/update.json"

    fun parse(json: String): UpdateInfo {
        val root = JSONObject(json)
        val apk = root.optJSONObject("apk") ?: root
        val versionName = root.optString("version").ifBlank { apk.optString("versionName") }.trim()
        val versionCode = root.optInt("versionCode", apk.optInt("versionCode", 0))
        val url = apk.optString("url").trim()
        require(versionName.isNotBlank()) { "更新清单缺少版本号" }
        require(versionCode > 0) { "更新清单缺少 versionCode" }
        require(url.startsWith("https://")) { "更新清单中的 APK 地址必须为 HTTPS" }
        return UpdateInfo(
            versionName = versionName,
            versionCode = versionCode,
            notes = root.optString("notes", "").trim(),
            apkUrl = url,
            apkSha256 = apk.optString("sha256", "").trim(),
            apkFileName = apk.optString("file", "").trim(),
            apkSize = apk.optLong("size", 0L)
        )
    }

    /** 优先用 versionCode 比较，缺失时用版本名按数字段比较 */
    fun isNewer(currentCode: Int, currentName: String, latest: UpdateInfo): Boolean {
        if (latest.versionCode > 0 && currentCode > 0) {
            return latest.versionCode > currentCode
        }
        return compareVersionNames(latest.versionName, currentName) > 0
    }

    fun compareVersionNames(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").removePrefix("V").split('.', '-', '+')
        val pb = b.trim().removePrefix("v").removePrefix("V").split('.', '-', '+')
        val count = maxOf(pa.size, pb.size)
        for (i in 0 until count) {
            val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}

/** 更新清单拉取与 APK 下载（全部在 IO 线程执行） */
object UpdateClient {
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 60000
    private const val USER_AGENT = "TelePrompter-Updater"

    suspend fun fetchLatest(manifestUrl: String = UpdateManifest.URL): UpdateInfo =
        withContext(Dispatchers.IO) {
            val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("更新清单返回 HTTP $code")
                }
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                UpdateManifest.parse(text)
            } finally {
                conn.disconnect()
            }
        }

    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (received: Long, total: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeVersion = info.versionName.filter { it.isLetterOrDigit() || it == '.' || it == '-' }
        val target = File(dir, "update-${safeVersion.ifBlank { "latest" }}.apk")
        val part = File(dir, "${target.name}.part")
        val expectedSha = info.apkSha256.trim().lowercase(Locale.ROOT)

        // 之前已经下载并校验过的安装包直接复用，避免应用重启后重复下载 278MB
        if (target.isFile && target.length() > 0L && expectedSha.isNotEmpty()) {
            val cachedSha = try {
                sha256OfFile(target)
            } catch (_: Throwable) {
                ""
            }
            if (cachedSha == expectedSha) {
                onProgress(target.length(), target.length())
                return@withContext target
            }
            target.delete()
        }

        val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("下载安装包失败：HTTP $code")
            }
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            part.delete()
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        if (received - lastReport >= 256 * 1024 || received == total) {
                            lastReport = received
                            onProgress(received, total)
                        }
                    }
                }
            }
            if (received <= 0L) {
                throw IllegalStateException("下载的安装包为空")
            }
            val actualSha = hex(digest.digest())
            if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                throw IllegalStateException("安装包校验失败（SHA256 不一致）")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                throw IllegalStateException("保存安装包失败")
            }
            onProgress(received, received)
            target
        } catch (e: Throwable) {
            try {
                part.delete()
            } catch (_: Throwable) {
            }
            throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
