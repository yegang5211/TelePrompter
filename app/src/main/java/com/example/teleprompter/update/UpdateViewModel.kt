package com.example.teleprompter.update

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.teleprompter.BuildConfig
import com.example.teleprompter.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState

    data class Downloading(
        val info: UpdateInfo,
        val received: Long,
        val total: Long
    ) : UpdateUiState

    /** 已下载校验完成，等待前台/录制结束后开始安装 */
    data class ReadyToInstall(val info: UpdateInfo, val file: File) : UpdateUiState

    /** 正在通过 Root 静默安装 */
    data class InstallingRoot(val info: UpdateInfo, val file: File) : UpdateUiState

    /** 未 root / 关闭了 Root 安装 / Root 安装失败：走系统安装页 */
    data class ReadyForSystemInstall(
        val info: UpdateInfo,
        val file: File,
        val rootFailure: String? = null
    ) : UpdateUiState

    data class DownloadFailed(val info: UpdateInfo, val message: String) : UpdateUiState
}

class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsStore = SettingsStore(application)
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var installJob: Job? = null
    /** 本进程内已取消/已调起安装的版本，避免自动检查立刻重复触发 */
    private var skippedVersionCode = -1
    private var lastCheckAt = 0L

    /**
     * 自动检查 GitHub 最新版本；发现新版本后直接开始下载，不再询问"是否更新"。
     * @param force 手动点击“检查更新”时忽略节流与取消记录
     * @param notifyResult 手动检查时用 Toast 告知“已是最新版本/检查失败”
     */
    fun checkForUpdates(force: Boolean = false, notifyResult: Boolean = false) {
        val current = _state.value
        if (current is UpdateUiState.Downloading ||
            current is UpdateUiState.ReadyToInstall ||
            current is UpdateUiState.InstallingRoot ||
            current is UpdateUiState.ReadyForSystemInstall
        ) return
        if (downloadJob?.isActive == true || checkJob?.isActive == true || installJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckAt < AUTO_CHECK_INTERVAL_MS) return
        lastCheckAt = now

        checkJob = viewModelScope.launch {
            _state.value = UpdateUiState.Checking
            try {
                val info = UpdateClient.fetchLatest()
                if (UpdateManifest.isNewer(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME, info)) {
                    if (!force && info.versionCode == skippedVersionCode) {
                        _state.value = UpdateUiState.Idle
                    } else {
                        // 自动下载新版本，下载完成后由界面决定 Root 静默安装或系统安装
                        beginDownload(info)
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

    private fun beginDownload(info: UpdateInfo) {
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

    /**
     * 开始安装已下载的更新：
     * 优先走 Root 静默安装；未 root、用户关闭开关或 Root 安装失败时回退系统安装页。
     */
    fun startInstall() {
        val ready = _state.value as? UpdateUiState.ReadyToInstall ?: return
        if (installJob?.isActive == true) return
        installJob = viewModelScope.launch {
            val rootEnabled = runCatching {
                settingsStore.settings.first().rootSilentInstall
            }.getOrDefault(true)
            val hasRoot = rootEnabled && RootInstaller.isRootAvailable()
            if (!hasRoot) {
                _state.value = UpdateUiState.ReadyForSystemInstall(ready.info, ready.file, null)
                return@launch
            }
            _state.value = UpdateUiState.InstallingRoot(ready.info, ready.file)
            val result = RootInstaller.install(ready.file)
            if (result.success) {
                skippedVersionCode = ready.info.versionCode
                _state.value = UpdateUiState.Idle
                _messages.tryEmit("Root 静默安装成功，应用即将更新")
            } else {
                _messages.tryEmit("Root 静默安装失败：${result.message}，改用系统安装")
                _state.value = UpdateUiState.ReadyForSystemInstall(
                    ready.info,
                    ready.file,
                    result.message
                )
            }
        }
    }

    /** 下载失败后用户点“重试” */
    fun retryDownload() {
        val info = (state.value as? UpdateUiState.DownloadFailed)?.info ?: return
        beginDownload(info)
    }

    /** 用户取消自动下载：本进程内不再自动尝试该版本，下次启动仍会自动检查 */
    fun cancelDownload() {
        val info = (state.value as? UpdateUiState.Downloading)?.info
        downloadJob?.cancel()
        downloadJob = null
        if (info != null) skippedVersionCode = info.versionCode
        _state.value = UpdateUiState.Idle
    }

    /** 下载失败弹窗点“取消”：本进程内不再自动重试该版本 */
    fun dismissFailure() {
        val info = (state.value as? UpdateUiState.DownloadFailed)?.info
        if (info != null) skippedVersionCode = info.versionCode
        _state.value = UpdateUiState.Idle
    }

    /** 已自动调起系统安装界面，收起应用内弹窗；系统安装器会请用户最终确认 */
    fun markInstallPrompted() {
        when (val s = _state.value) {
            is UpdateUiState.ReadyForSystemInstall -> {
                skippedVersionCode = s.info.versionCode
                _state.value = UpdateUiState.Idle
            }
            is UpdateUiState.ReadyToInstall -> {
                skippedVersionCode = s.info.versionCode
                _state.value = UpdateUiState.Idle
            }
            else -> _state.value = UpdateUiState.Idle
        }
    }

    companion object {
        private const val AUTO_CHECK_INTERVAL_MS = 10 * 60 * 1000L
    }
}
