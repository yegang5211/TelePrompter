package com.example.teleprompter.update

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.teleprompter.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class Available(val info: UpdateInfo) : UpdateUiState
    data class Downloading(val info: UpdateInfo, val received: Long, val total: Long) : UpdateUiState
    data class ReadyToInstall(val info: UpdateInfo, val file: File) : UpdateUiState
    data class DownloadFailed(val info: UpdateInfo, val message: String) : UpdateUiState
}

class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var dismissedVersionCode = -1
    private var lastCheckAt = 0L

    /**
     * 检查 GitHub 最新版本。
     * @param force 手动点击“检查更新”时忽略节流与“稍后”屏蔽
     * @param notifyResult 手动检查时用 Toast 告知“已是最新版本/检查失败”
     */
    fun checkForUpdates(force: Boolean = false, notifyResult: Boolean = false) {
        val current = _state.value
        if (current is UpdateUiState.Downloading || current is UpdateUiState.ReadyToInstall) return
        if (checkJob?.isActive == true) return
        if (!force && current !is UpdateUiState.Idle) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckAt < AUTO_CHECK_INTERVAL_MS) return
        lastCheckAt = now

        checkJob = viewModelScope.launch {
            _state.value = UpdateUiState.Checking
            try {
                val info = UpdateClient.fetchLatest()
                if (UpdateManifest.isNewer(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, info)) {
                    if (force || info.versionCode != dismissedVersionCode) {
                        _state.value = UpdateUiState.Available(info)
                    } else {
                        _state.value = UpdateUiState.Idle
                    }
                } else {
                    _state.value = UpdateUiState.Idle
                    if (notifyResult) {
                        _messages.tryEmit("已是最新版本（v${BuildConfig.VERSION_NAME}）")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = UpdateUiState.Idle
                if (notifyResult) {
                    _messages.tryEmit("检查更新失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    /** 用户点“立即更新”后才开始下载 */
    fun downloadAndInstall() {
        val info = when (val s = _state.value) {
            is UpdateUiState.Available -> s.info
            is UpdateUiState.DownloadFailed -> s.info
            else -> return
        }
        if (downloadJob?.isActive == true) return
        downloadJob = viewModelScope.launch {
            _state.value = UpdateUiState.Downloading(info, 0L, 0L)
            try {
                val file = UpdateClient.downloadApk(getApplication<Application>(), info) { received, total ->
                    _state.value = UpdateUiState.Downloading(info, received, total)
                }
                _state.value = UpdateUiState.ReadyToInstall(info, file)
            } catch (e: CancellationException) {
                _state.value = UpdateUiState.Idle
                throw e
            } catch (e: Exception) {
                _state.value = UpdateUiState.DownloadFailed(
                    info,
                    e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.value = UpdateUiState.Idle
    }

    /** 用户点“稍后”/取消：本次运行内不再自动弹该版本 */
    fun dismiss() {
        val s = _state.value
        when (s) {
            is UpdateUiState.Available -> dismissedVersionCode = s.info.versionCode
            is UpdateUiState.DownloadFailed -> dismissedVersionCode = s.info.versionCode
            is UpdateUiState.ReadyToInstall -> dismissedVersionCode = s.info.versionCode
            else -> Unit
        }
        _state.value = UpdateUiState.Idle
    }

    /** 已调起系统安装界面，收起应用内弹窗；系统安装器会再次让用户确认 */
    fun markInstallPrompted() {
        val s = _state.value
        if (s is UpdateUiState.ReadyToInstall) {
            dismissedVersionCode = s.info.versionCode
        }
        _state.value = UpdateUiState.Idle
    }

    companion object {
        private const val AUTO_CHECK_INTERVAL_MS = 10 * 60 * 1000L
    }
}
