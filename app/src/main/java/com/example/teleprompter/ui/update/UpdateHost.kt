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
import com.example.teleprompter.BuildConfig
import com.example.teleprompter.update.UpdateUiState
import com.example.teleprompter.update.UpdateViewModel
import java.io.File

/**
 * 应用内更新弹窗宿主：自动检查新版本 → 弹窗通知 → 用户确认后下载 → 调起系统安装确认。
 * 不对自动更新静默下载/安装，是否更新完全由用户点击决定。
 */
@Composable
fun UpdateHost(viewModel: UpdateViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.state.collectAsState()
    var canInstall by remember { mutableStateOf(canRequestInstall(context)) }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canInstall = canRequestInstall(context)
                viewModel.checkForUpdates()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        viewModel.checkForUpdates()
    }

    when (val s = state) {
        is UpdateUiState.Available -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismiss() },
                title = { Text("发现新版本 v${s.info.versionName}") },
                text = {
                    Column {
                        Text(
                            "当前版本 v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(0.6f)
                        )
                        if (s.info.notes.isNotBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Text(s.info.notes)
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("是否现在下载并安装？")
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.downloadAndInstall() }) {
                        Text("立即更新")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismiss() }) {
                        Text("稍后")
                    }
                }
            )
        }

        is UpdateUiState.Downloading -> {
            val fraction = if (s.total > 0) {
                (s.received.toFloat() / s.total.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            AlertDialog(
                onDismissRequest = {},
                title = { Text("正在下载更新 v${s.info.versionName}") },
                text = {
                    Column {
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
                            "下载完成后会调起系统安装确认",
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
                onDismissRequest = { viewModel.dismiss() },
                title = { Text("更新失败") },
                text = { Text(s.message) },
                confirmButton = {
                    TextButton(onClick = { viewModel.downloadAndInstall() }) {
                        Text("重试")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismiss() }) {
                        Text("取消")
                    }
                }
            )
        }

        is UpdateUiState.ReadyToInstall -> {
            if (canInstall) {
                LaunchedEffect(s.info.versionCode, canInstall) {
                    startApkInstaller(context, s.file)
                    viewModel.markInstallPrompted()
                }
            } else {
                AlertDialog(
                    onDismissRequest = { viewModel.dismiss() },
                    title = { Text("需要允许安装应用") },
                    text = {
                        Text("新版本已下载完成。请在系统设置中允许「随行提词」安装未知应用，返回后会继续调起系统安装确认。")
                    },
                    confirmButton = {
                        TextButton(onClick = { openUnknownSourcesSettings(context) }) {
                            Text("去设置")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismiss() }) {
                            Text("取消")
                        }
                    }
                )
            }
        }

        else -> Unit
    }
}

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

private fun startApkInstaller(context: Context, file: File) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, "调起安装失败：${e.message}", Toast.LENGTH_LONG).show()
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
