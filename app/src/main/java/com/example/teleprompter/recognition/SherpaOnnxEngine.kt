package com.example.teleprompter.recognition

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineLMConfig
import com.k2fsa.sherpa.onnx.OnlineCtcFstDecoderConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.thread

/**
 * 基于 sherpa-onnx 的完全离线流式语音识别引擎。
 *
 * 模型内置在 assets/asr/ 中（中文流式 Paraformer int8），
 * 不依赖系统 SpeechRecognizer，适用于无语音服务的国产 Rom。
 */
class SherpaOnnxEngine(private val context: Context) : RecognitionEngine {

    private val _events = MutableSharedFlow<RecognitionEngine.RecognizedEvent>(extraBufferCapacity = 16)
    override val events: Flow<RecognitionEngine.RecognizedEvent> = _events

    private val _state = MutableStateFlow<RecognitionEngine.EngineState>(RecognitionEngine.EngineState.Idle)
    override val state = _state.asStateFlow()

    private val _heard = MutableStateFlow("")
    override val heard = _heard.asStateFlow()

    @Volatile private var recognizer: OnlineRecognizer? = null
    @Volatile private var stream: OnlineStream? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private var recognizeThread: Thread? = null
    @Volatile private var running = false

    override fun start() {
        if (running) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _state.value = RecognitionEngine.EngineState.Error(-2, "缺少录音权限")
            return
        }

        try {
            recognizer = buildRecognizer()
            stream = recognizer!!.createStream("")
            running = true
            // 先置为聆听中，若麦克风初始化失败，startAudioCapture 会覆盖为 Error
            _state.value = RecognitionEngine.EngineState.Listening
            startAudioCapture()
        } catch (e: Exception) {
            running = false
            _state.value = RecognitionEngine.EngineState.Error(-10, "离线识别初始化失败：${e.message}")
        }
    }

    /** 组装 Paraformer 流式识别配置 */
    private fun buildRecognizer(): OnlineRecognizer {
        val assetManager = context.assets
        val featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80)

        val paraformerConfig = OnlineParaformerModelConfig(
            encoder = "asr/encoder.int8.onnx",
            decoder = "asr/decoder.int8.onnx"
        )
        val modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(),
            paraformer = paraformerConfig,
            zipformer2Ctc = OnlineZipformer2CtcModelConfig(),
            neMoCtc = OnlineNeMoCtcModelConfig(),
            tokens = "asr/tokens.txt",
            numThreads = 2,
            debug = false,
            provider = "cpu",
            modelType = "paraformer",
            modelingUnit = "",
            bpeVocab = ""
        )

        // 端点检测：静音断句（mustContainNonSilence, minTrailingSilence, minUtteranceLength）
        val rule1 = EndpointRule(true, 0.8f, 0.15f)
        val endpointConfig = EndpointConfig(
            rule1 = rule1,
            rule2 = EndpointRule(false, 0.0f, 0.0f),
            rule3 = EndpointRule(false, 0.0f, 0.0f)
        )

        val config = OnlineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            lmConfig = OnlineLMConfig(),
            ctcFstDecoderConfig = OnlineCtcFstDecoderConfig(),
            endpointConfig = endpointConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
            maxActivePaths = 4,
            hotwordsFile = "",
            hotwordsScore = 0f,
            ruleFsts = "",
            ruleFars = "",
            blankPenalty = 0f
        )
        return OnlineRecognizer(assetManager, config)
    }

    /** 采集麦克风音频并喂给识别器 */
    private fun startAudioCapture() {
        // getMinBufferSize 返回的是「字节数」，不是样本数
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            failAndStop(-11, "麦克风不支持 16kHz 录音")
            return
        }
        // 每次读约 100ms（16bit 单声道 16kHz ≈ 3200 字节），取较大值
        val readBytes = maxOf(minBufBytes, SAMPLE_RATE * 2 / 10)
        val samplesPerRead = readBytes / 2

        // VOICE_RECOGNITION 音源会做降噪/增益处理，且与录像的 MIC 采集冲突更小
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            readBytes
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            failAndStop(-11, "麦克风初始化失败（可能被其他录音占用）")
            return
        }
        audioRecord = record
        try {
            record.startRecording()
        } catch (e: Exception) {
            record.release()
            audioRecord = null
            failAndStop(-11, "麦克风启动失败：${e.message}")
            return
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            audioRecord = null
            failAndStop(-11, "麦克风未进入录音状态")
            return
        }

        recognizeThread = thread(name = "sherpa-asr") {
            val shortBuf = ShortArray(samplesPerRead)
            // 当前句已推送过的文本：仅在内容变化时发事件，避免每 100ms 重复喂同一结果
            var lastEmitted = ""
            while (running) {
                val n = try {
                    record.read(shortBuf, 0, shortBuf.size)
                } catch (e: Exception) {
                    -1
                }
                if (n <= 0) {
                    // 麦克风被抢占/断开时直接退出，避免空转（空转会让界面一直显示"匀速跟随"）
                    if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                        if (running) failAndStop(-12, "麦克风读取中断，语音跟随已停止")
                        return@thread
                    }
                    continue
                }

                val s = stream ?: return@thread
                val r = recognizer ?: return@thread
                // 注意：sherpa-onnx 的 acceptWaveform 第 2 个参数是「采样率」，
                // 且 JNI 按数组长度取样本数，必须传本次真正读到的 n 个样本。
                val frame = FloatArray(n) { shortBuf[it] / 32768f }
                // 1) 送入音频
                s.acceptWaveform(frame, SAMPLE_RATE)
                // 2) 只要有足够帧就先解码（关键：必须 decode 后才能取到结果）
                while (r.isReady(s)) {
                    r.decode(s)
                }
                // 3) 取当前累积识别文本，仅在变化时作为 partial 推送
                val current = r.getResult(s).text.trim()
                if (current.isNotBlank() && current != lastEmitted) {
                    lastEmitted = current
                    _heard.value = current
                    _events.tryEmit(RecognitionEngine.RecognizedEvent(current, isFinal = false))
                }
                // 4) 检测到静音断点：取最终结果并重置流（注意顺序在 decode 之后）
                if (r.isEndpoint(s)) {
                    val finalText = r.getResult(s).text.trim()
                    if (finalText.isNotBlank()) {
                        _heard.value = finalText
                        _events.tryEmit(RecognitionEngine.RecognizedEvent(finalText, isFinal = true))
                    }
                    r.reset(s)
                    lastEmitted = ""
                }
            }
        }
    }

    private fun failAndStop(code: Int, message: String) {
        running = false
        _state.value = RecognitionEngine.EngineState.Error(code, message)
    }

    override fun stop() {
        running = false
        // 先停麦克风让采集线程退出，再释放原生对象，避免线程仍在 decode 时对象被释放
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        recognizeThread?.let { t ->
            t.interrupt()
            try {
                t.join(500)
            } catch (_: InterruptedException) {
            }
        }
        recognizeThread = null
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        stream?.release()
        stream = null
        recognizer?.release()
        recognizer = null
        _state.value = RecognitionEngine.EngineState.Idle
        _heard.value = ""
    }

    override fun destroy() = stop()

    companion object {
        /** 模型特征提取要求的采样率，必须与 featConfig.sampleRate 一致 */
        private const val SAMPLE_RATE = 16000
    }
}
