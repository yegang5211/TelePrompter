package com.example.teleprompter.ui.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.teleprompter.update.UpdateUiState
import com.example.teleprompter.update.UpdateViewModel
import kotlinx.coroutines.delay
import java.io.File

/**
 * 自动更新宿主：
 * - 应用在前台时自动检查（启动/回到前台 + 每 10 分钟一次）
 * - 发现新版本后自动下载（无需点“立即更新”）
 * - 下载完成后：开启 Root 静默安装且手机有 root → 直接 `su` + `pm install -r` 静默安装；
 *   否则 / Root 安装失败 → 回退系统安装页
 * - 正在录制页时不弹更新界面、不强行切走；离开录制页后再继续自动安装
 */
@Composable
fun UpdateHost(viewModel: UpdateViewModel, updatesAllowed: Boolean) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.state.collectAsState()
    var canInstall by remember { mutableStateOf(canRequestInstall(context)) }
    var resumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var settingsOpenedForVersion by remember { mutableStateOf(-1) }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    DisposableEffect(lifecycleOwner, updatesAllowed) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resumed = true
                    canInstall = canRequestInstall(context)
                    if (updatesAllowed) viewModel.checkForUpdates()
                }
                Lifecycle.Event.ON_PAUSE -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(updatesAllowed) {
        if (!updatesAllowed) return@LaunchedEffect
        viewModel.checkForUpdates()
        while (true) {
            delay(AUTO_CHECK_INTERVAL_MS)
            viewModel.checkForUpdates()
        }
    }

    if (updatesAllowed) {
        when (val s = state) {
            is UpdateUiState.Downloading -> {
                val fraction = if (s.total > 0) {
                    (s.received.toFloat() / s.total.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text("正在自动下载新版本 v${s.info.versionName}") },
                    text = {
                        Column {
                            Text(
                                "检测到新版本，正在自动下载并准备安装（约 ${formatBytes(s.total.coerceAtLeast(s.info.apkSize))}）。",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Spacer(Modifier.height(10.dp))
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                if (s.total > 0) "${formatBytes(s.received)} / ${formatBytes(s.total)}"
                                else "已下载 ${formatBytes(s.received)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "下载完成后会自动安装：已 root 时走 Root 静默安装，否则打开系统安装页。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(0.6f)
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { viewModel.cancelDownload() }) {
                            Text("取消")
                        }
                    }
                )
            }

            is UpdateUiState.DownloadFailed -> {
                AlertDialog(
                    onDismissRequest = { viewModel.dismissFailure() },
                    title = { Text("自动更新失败") },
                    text = { Text(s.message) },
                    confirmButton = {
                        TextButton(onClick = { viewModel.retryDownload() }) {
                            Text("重试")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismissFailure() }) {
                            Text("取消")
                        }
                    }
                )
            }

            is UpdateUiState.ReadyToInstall -> {
                if (resumed) {
                    LaunchedEffect(s.info.versionCode, s.file.absolutePath, resumed) {
                        viewModel.startInstall()
                    }
                }
            }

            is UpdateUiState.InstallingRoot -> {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text("正在 Root 静默安装 v${s.info.versionName}") },
                    text = {
                        Column {
                            Text("正在通过 Root 权限安装新版本，安装完成后应用会自动更新，无需你操作。")
                            Spacer(Modifier.height(10.dp))
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "如果首次使用，手机会弹出 Root 授权提示，请选择「允许」。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(0.6f)
                            )
                        }
                    },
                    confirmButton = {}
                )
            }

            is UpdateUiState.ReadyForSystemInstall -> {
                if (canInstall && resumed) {
                    // 必须在前台才调起系统安装页；若下载完成时在后台，回到前台后自动继续
                    LaunchedEffect(s.info.versionCode, s.file.absolutePath, canInstall, resumed) {
                        if (startApkInstaller(context, s.file)) {
                            viewModel.markInstallPrompted()
                        }
                    }
                } else if (!canInstall && resumed) {
                    // 自动打开“允许安装未知应用”页面，用户授权返回后自动继续安装
                    LaunchedEffect(s.info.versionCode, resumed) {
                        if (settingsOpenedForVersion != s.info.versionCode) {
                            settingsOpenedForVersion = s.info.versionCode
                            openUnknownSourcesSettings(context)
                        }
                    }
                    AlertDialog(
                        onDismissRequest = {},
                        title = { Text("需要允许安装应用") },
                        text = {
                            val prefix = s.rootFailure?.let { "Root 静默安装失败：$it\n" } ?: ""
                            Text(
                                "${prefix}新版本 v${s.info.versionName} 已自动下载完成。请在系统设置中允许「随行提词」安装未知应用，返回后会继续自动打开系统安装页。"
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { openUnknownSourcesSettings(context) }) {
                                Text("去设置")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { viewModel.markInstallPrompted() }) {
                                Text("取消")
                            }
                        }
                    )
                }
            }

            else -> Unit
        }
    }
}

private const val AUTO_CHECK_INTERVAL_MS = 10 * 60 * 1000L

private fun canRequestInstall(context: Context): Boolean =
    context.packageManager.canRequestPackageInstalls()

private fun openUnknownSourcesSettings(context: Context) {
    try {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, "无法打开安装权限设置：${e.message}", Toast.LENGTH_LONG).show()
    }
}

private fun startApkInstaller(context: Context, file: File): Boolean {
    return try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        Toast.makeText(context, "调起安装失败：${e.message}", Toast.LENGTH_LONG).show()
        false
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
