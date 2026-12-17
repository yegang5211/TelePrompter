package com.example.teleprompter.recognition

import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * 语音识别引擎抽象。
 * 默认实现基于 Android 系统 SpeechRecognizer；
 * 如需完全离线，可另实现本接口（例如接入 sherpa-onnx / Whisper）并在工厂中替换。
 */
interface RecognitionEngine {
    /** 识别文本流：isFinal=true 表示该句识别结束 */
    val events: Flow<RecognizedEvent>
    /** 引擎状态流 */
    val state: Flow<EngineState>
    /** 最近一次听到的原文（诊断用，界面可显示"我听到了…"） */
    val heard: Flow<String> get() = kotlinx.coroutines.flow.emptyFlow()

    fun start()
    fun stop()
    fun destroy()

    data class RecognizedEvent(val text: String, val isFinal: Boolean)
    sealed class EngineState {
        data object Idle : EngineState()
        data object Listening : EngineState()
        data class Error(val code: Int, val message: String) : EngineState()
    }
}

object RecognitionEngineFactory {
    /**
     * 优先使用内置离线引擎（sherpa-onnx），彻底不依赖系统语音识别服务。
     * 模型随 App 打包在 assets/asr/ 中，完全离线运行。
     */
    fun create(context: Context): RecognitionEngine = SherpaOnnxEngine(context)
}
