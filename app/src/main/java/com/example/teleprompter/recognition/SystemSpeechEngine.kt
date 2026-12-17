package com.example.teleprompter.recognition

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 基于 Android 系统 SpeechRecognizer 的识别实现。
 * 支持中文普通话流式识别（partial results），静音后自动重启以保持连续聆听。
 */
class SystemSpeechEngine(private val context: Context) : RecognitionEngine {

    private val _events = MutableSharedFlow<RecognitionEngine.RecognizedEvent>(extraBufferCapacity = 16)
    override val events: Flow<RecognitionEngine.RecognizedEvent> = _events

    private val _state = MutableStateFlow<RecognitionEngine.EngineState>(RecognitionEngine.EngineState.Idle)
    override val state = _state.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val restartRunnable = Runnable { if (listening) startListening() }

    override fun start() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _state.value = RecognitionEngine.EngineState.Error(-1, "设备不支持语音识别")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _state.value = RecognitionEngine.EngineState.Error(-2, "缺少录音权限")
            return
        }
        listening = true
        mainHandler.post {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(buildListener())
            }
            startListening()
        }
    }

    private fun startListening() {
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        }
        try {
            r.startListening(intent)
            _state.value = RecognitionEngine.EngineState.Listening
        } catch (e: Exception) {
            _state.value = RecognitionEngine.EngineState.Error(-3, e.message ?: "启动识别失败")
        }
    }

    private fun buildListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            // 结束后安排重启，保持连续聆听
            mainHandler.postDelayed(restartRunnable, 120)
        }

        override fun onResults(results: Bundle?) {
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.let { text ->
                    _events.tryEmit(RecognitionEngine.RecognizedEvent(text, isFinal = true))
                }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.let { text ->
                    _events.tryEmit(RecognitionEngine.RecognizedEvent(text, isFinal = false))
                }
        }

        override fun onError(error: Int) {
            val msg = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "未识别到语音"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "等待语音超时"
                SpeechRecognizer.ERROR_NETWORK -> "网络异常"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少录音权限"
                else -> "识别错误($error)"
            }
            _state.value = RecognitionEngine.EngineState.Error(error, msg)
            // 非致命错误自动重启
            if (error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS && listening) {
                mainHandler.postDelayed(restartRunnable, 300)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun stop() {
        listening = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post {
            try {
                recognizer?.stopListening()
            } catch (_: Exception) {
            }
            _state.value = RecognitionEngine.EngineState.Idle
        }
    }

    override fun destroy() {
        stop()
        mainHandler.post {
            recognizer?.destroy()
            recognizer = null
        }
    }
}
