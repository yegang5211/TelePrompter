package com.example.teleprompter.ui.record

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.teleprompter.camera.CameraController
import com.example.teleprompter.data.PromptSettings
import com.example.teleprompter.data.Script
import com.example.teleprompter.data.ScriptStore
import com.example.teleprompter.data.SettingsStore
import com.example.teleprompter.recognition.RecognitionEngine
import com.example.teleprompter.recognition.RecognitionEngineFactory
import com.example.teleprompter.recognition.ScriptFollower
import com.example.teleprompter.recognition.TextNormalizer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

class RecordViewModel(
    private val context: Context,
    val camera: CameraController,
    private val settingsStore: SettingsStore,
    private val scriptStore: ScriptStore
) : ViewModel() {

    private val engine: RecognitionEngine = RecognitionEngineFactory.create(context)

    val settings = settingsStore.settings

    private val _currentScript = MutableStateFlow<Script?>(null)
    val currentScript = _currentScript.asStateFlow()

    private val _highlightIndex = MutableStateFlow(0)
    val highlightIndex = _highlightIndex.asStateFlow()

    private val _confidence = MutableStateFlow(0f)
    val confidence = _confidence.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs = _elapsedMs.asStateFlow()

    private val _engineStatus = MutableStateFlow("待机")
    val engineStatus = _engineStatus.asStateFlow()

    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive = _isSessionActive.asStateFlow()

    /** 最近识别到的原文（诊断用） */
    private val _heard = MutableStateFlow("")
    val heard = _heard.asStateFlow()

    private var follower: ScriptFollower? = null
    private var timerJob: Job? = null
    private var collectJob: Job? = null
    /** 识别对齐到的目标位置（归一化坐标） */
    private var targetNormalized = 0
    /** 界面当前显示位置（浮点，平滑逼近 targetNormalized） */
    private var displayedNormalized = 0f

    fun loadScript(id: String?) {
        val script = if (id == null) scriptStore.loadAll().firstOrNull()
        else scriptStore.loadAll().firstOrNull { it.id == id }
        setScript(script)
    }

    fun setScript(script: Script?) {
        _currentScript.value = script
        follower = script?.let {
            ScriptFollower(TextNormalizer.normalize(it.content)).also { f ->
                f.onUpdate = { update -> onFollowerUpdate(update) }
            }
        }
        targetNormalized = 0
        displayedNormalized = 0f
        _highlightIndex.value = 0
        _confidence.value = 0f
    }

    private fun onFollowerUpdate(update: ScriptFollower.FollowUpdate) {
        targetNormalized = update.normalizedIndex
        _confidence.value = update.confidence
        if (!_isSessionActive.value) {
            displayedNormalized = update.normalizedIndex.toFloat()
            _highlightIndex.value = update.highlightIndex
        }
    }

    /** 开始一次录制会话：订阅识别流 → 开启相机录制 + 语音识别 + 驱动跟随 */
    fun startSession() {
        if (_isSessionActive.value) return
        _isSessionActive.value = true

        // 关键：先订阅，再 start，避免早期识别事件丢失
        collectJob?.cancel()
        collectJob = viewModelScope.launch {
            engine.events.collectLatest { event ->
                follower?.feed(event.text, isFinal = event.isFinal)
            }
        }
        viewModelScope.launch {
            engine.heard.collectLatest { _heard.value = it }
        }
        viewModelScope.launch {
            engine.state.collectLatest { st ->
                _engineStatus.value = when (st) {
                    is RecognitionEngine.EngineState.Idle -> "待机"
                    is RecognitionEngine.EngineState.Listening -> "聆听中"
                    is RecognitionEngine.EngineState.Error -> st.message
                }
            }
        }

        camera.startRecording()
        engine.start()
        startTimer()
    }

    fun stopSession() {
        if (!_isSessionActive.value) return
        _isSessionActive.value = false
        camera.stopRecording()
        engine.stop()
        timerJob?.cancel()
        collectJob?.cancel()
        snapHighlightToTarget()
    }

    /**
     * 驱动录制计时 + 高亮平滑推进。
     *
     * 注意：这里不再做固定速度的"匀速保底滚动"。跟随位置只由真实语音识别结果驱动：
     * 用户停顿提词就停，说得快/慢完全跟随识别进度；识别不可用时状态栏会给出错误提示。
     */
    private fun startTimer() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            var lastTick = System.currentTimeMillis()
            while (_isSessionActive.value) {
                delay(50)
                val now = System.currentTimeMillis()
                val dt = (now - lastTick).coerceAtLeast(1L)
                lastTick = now
                if (camera.state.value is CameraController.CameraState.RECORDING) {
                    _elapsedMs.value += dt
                }
                smoothHighlight(dt)
            }
        }
    }

    /** 把界面高亮平滑逼近识别对齐位置，避免识别结果按块到达时画面一跳一跳 */
    private fun smoothHighlight(dtMs: Long) {
        val f = follower ?: return
        val target = targetNormalized.toFloat()
        val diff = target - displayedNormalized
        if (diff == 0f) return
        val alpha = 1f - exp(-dtMs / SMOOTH_TAU_MS)
        displayedNormalized += diff * alpha
        if (abs(target - displayedNormalized) < 0.25f) {
            displayedNormalized = target
        }
        if (f.originIndex.isNotEmpty()) {
            val idx = displayedNormalized.roundToInt()
                .coerceIn(0, f.originIndex.lastIndex)
            _highlightIndex.value = f.originIndex[idx]
        }
    }

    private fun snapHighlightToTarget() {
        val f = follower ?: return
        displayedNormalized = targetNormalized.toFloat()
        if (f.originIndex.isNotEmpty()) {
            val idx = targetNormalized.coerceIn(0, f.originIndex.lastIndex)
            _highlightIndex.value = f.originIndex[idx]
        }
    }

    init {
        viewModelScope.launch {
            settings.collectLatest {
                camera.setBeauty(it.beautySmooth, it.beautyBrighten)
            }
        }
    }

    fun nudge(delta: Int) {
        follower?.nudge(delta)
        snapHighlightToTarget()
    }

    fun resetHighlight() {
        follower?.reset()
        snapHighlightToTarget()
    }

    suspend fun updateSettings(transform: (PromptSettings) -> PromptSettings) {
        settingsStore.update(transform)
    }

    /** 保存录制页里调整的美颜/补光参数（拖动结束或关闭面板时调用） */
    fun saveBeauty(smooth: Float, brighten: Float) {
        viewModelScope.launch {
            settingsStore.update { it.copy(beautySmooth = smooth, beautyBrighten = brighten) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        engine.destroy()
        timerJob?.cancel()
        collectJob?.cancel()
    }

    companion object {
        /** 高亮平滑时间常数：约 140ms 逼近目标位置 */
        private const val SMOOTH_TAU_MS = 140f
    }

    class Factory(
        private val context: Context,
        private val camera: CameraController,
        private val settingsStore: SettingsStore,
        private val scriptStore: ScriptStore
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return RecordViewModel(context, camera, settingsStore, scriptStore) as T
        }
    }
}
