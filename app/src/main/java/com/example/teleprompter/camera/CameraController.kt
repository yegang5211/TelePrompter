package com.example.teleprompter.camera

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 相机控制器：基于 CameraX 实现预览与视频录制。
 *
 * 提词层是 Compose UI，绘制在 PreviewView 之上的独立视图树；
 * 视频由 CameraX 直接从相机硬件采集编码，因此提词文字不会被录进成片。
 *
 * 画面美化（美颜 + 补光）通过 CameraEffect/SurfaceProcessor 注入 CameraX 管线，
 * 预览与录制视频走过同一套 GL 处理；另用 CameraControl 叠加曝光补偿增强真实进光。
 *
 * 录制策略（稳健优先）：
 * 1) 先录制到 App 私有目录 —— FileOutputOptions 在所有机型都可靠；
 * 2) 录制成功后，再尽力复制到公共相册（VideoStore），复制失败不影响录制成功。
 */
class CameraController(private val context: Context) {

    private val videoStore = VideoStore(context)

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lensFacing = CameraSelector.LENS_FACING_FRONT
    private var lifecycleOwner: LifecycleOwner? = null
    private var previewView: PreviewView? = null

    private val _state = MutableStateFlow<CameraState>(CameraState.IDLE)
    val state = _state.asStateFlow()

    /** 录制完成后的视频信息（含保存位置提示），用于通知用户 */
    data class SavedVideo(val name: String, val path: String, val inGallery: Boolean)

    private val _lastVideo = MutableStateFlow<SavedVideo?>(null)
    val lastVideo = _lastVideo.asStateFlow()

    /** 当前美颜/补光参数（0..1），由设置页/录制页实时更新 */
    @Volatile private var beautySmooth = BeautySurfaceProcessor.DEFAULT_SMOOTH
    @Volatile private var beautyBrighten = BeautySurfaceProcessor.DEFAULT_BRIGHTEN
    @Volatile private var beautyBroken = false
    private val beautyProcessor = BeautySurfaceProcessor { throwable ->
        beautyBroken = true
        Log.e("CameraController", "Beauty pipeline failed", throwable)
    }
    private val beautyEffect = BeautyCameraEffect(beautyProcessor) { throwable ->
        beautyBroken = true
        Log.e("CameraController", "Beauty effect error", throwable)
    }

    sealed class CameraState {
        data object IDLE : CameraState()
        data object READY : CameraState()
        data class RECORDING(val elapsedMs: Long) : CameraState()
        data class ERROR(val message: String) : CameraState()
    }

    /** 绑定相机到生命周期（在 Compose 的生命周期中调用） */
    fun bind(owner: LifecycleOwner, view: PreviewView) {
        this.lifecycleOwner = owner
        this.previewView = view
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
                startCamera()
            } catch (e: Exception) {
                _state.value = CameraState.ERROR("相机初始化失败：${e.message}")
                Log.e("CameraController", "bind failed", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun startCamera() {
        val provider = cameraProvider ?: return
        val owner = lifecycleOwner ?: return
        val view = previewView ?: return

        provider.unbindAll()

        preview = Preview.Builder().build().also { p ->
            p.setSurfaceProvider(view.surfaceProvider)
        }

        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HD))
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        val selector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        val previewUseCase = preview ?: return
        val captureUseCase = videoCapture ?: return

        val useEffect = !beautyBroken && beautyProcessor.prepare()
        var bound: Camera? = null
        try {
            val group = UseCaseGroup.Builder()
                .addUseCase(previewUseCase)
                .addUseCase(captureUseCase)
            if (useEffect) {
                group.addEffect(beautyEffect)
            }
            bound = provider.bindToLifecycle(owner, selector, group.build())
        } catch (e: Exception) {
            Log.w("CameraController", "bind with beauty effect failed, fallback", e)
            if (useEffect) {
                beautyBroken = true
                try {
                    provider.unbindAll()
                    bound = provider.bindToLifecycle(
                        owner, selector, previewUseCase, captureUseCase
                    )
                } catch (e2: Exception) {
                    _state.value = CameraState.ERROR("相机绑定失败：${e2.message}")
                    Log.e("CameraController", "fallback bindToLifecycle failed", e2)
                    return
                }
            } else {
                _state.value = CameraState.ERROR("相机绑定失败：${e.message}")
                Log.e("CameraController", "bindToLifecycle failed", e)
                return
            }
        }

        camera = bound
        beautyProcessor.setParams(beautySmooth, beautyBrighten)
        applyExposureCompensation()
        _state.value = CameraState.READY
    }

    /**
     * 更新美颜/补光参数，立即作用于预览与后续录制的视频。
     * smooth：美颜磨皮强度 0..1；brighten：补光/调亮强度 0..1。
     */
    fun setBeauty(smooth: Float, brighten: Float) {
        beautySmooth = smooth.coerceIn(0f, 1f)
        beautyBrighten = brighten.coerceIn(0f, 1f)
        beautyProcessor.setParams(beautySmooth, beautyBrighten)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyExposureCompensation()
        } else {
            mainHandler.post { applyExposureCompensation() }
        }
    }

    /**
     * 在 GL 补光之外叠加少量相机曝光补偿：最高 0.4 EV（受机型支持范围限制）。
     * 不再叠加过高的正向 EV，避免亮环境背景和肤色过曝发白、画面起雾。
     */
    private fun applyExposureCompensation() {
        val cam = camera ?: return
        try {
            val exposureState = cam.cameraInfo.exposureState
            if (!exposureState.isExposureCompensationSupported) return
            val range = exposureState.exposureCompensationRange
            val step = exposureState.exposureCompensationStep.toFloat()
            if (range.upper <= 0 || step <= 0f) return
            val maxEv = range.upper * step
            val targetEv = beautyBrighten * minOf(maxEv, 0.4f)
            val index = (targetEv / step).roundToInt().coerceIn(range.lower, range.upper)
            cam.cameraControl.setExposureCompensationIndex(index)
        } catch (t: Throwable) {
            Log.w("CameraController", "setExposureCompensationIndex failed", t)
        }
    }

    fun switchCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT)
            CameraSelector.LENS_FACING_BACK else CameraSelector.LENS_FACING_FRONT
        if (recording != null) stopRecording()
        startCamera()
    }

    fun startRecording() {
        val capture = videoCapture
        if (capture == null) {
            _state.value = CameraState.ERROR("相机未就绪，请稍候重试")
            return
        }
        // 第一落点：App 私有目录，100% 可靠
        val outFile = try {
            videoStore.createPrivateFile()
        } catch (e: Exception) {
            _state.value = CameraState.ERROR("无法创建视频文件：${e.message}")
            return
        }

        val options = FileOutputOptions.Builder(outFile).build()
        try {
            recording = capture.output.prepareRecording(context, options)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(context)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> _state.value = CameraState.RECORDING(0)
                        is VideoRecordEvent.Finalize -> {
                            recording = null
                            if (!event.hasError()) {
                                // 录制本身已成功，立即恢复就绪；大文件复制到相册放到后台线程，
                                // 避免阻塞主线程（视频越大越可能卡死/丢复制）。
                                _state.value = CameraState.READY
                                val displayName = "随行提词_${System.currentTimeMillis()}.mp4"
                                cameraExecutor.execute {
                                    val result = videoStore.copyToGallery(outFile, displayName)
                                    mainHandler.post {
                                        _lastVideo.value = SavedVideo(
                                            name = result.galleryName,
                                            path = result.galleryLocation ?: result.privatePath,
                                            inGallery = result.inGallery
                                        )
                                    }
                                }
                            } else {
                                _state.value = CameraState.ERROR("录制失败：${event.cause?.message}")
                            }
                        }
                    }
                }
        } catch (e: Exception) {
            _state.value = CameraState.ERROR("启动录制失败：${e.message}")
            Log.e("CameraController", "startRecording failed", e)
        }
    }

    fun stopRecording() {
        try {
            recording?.stop()
        } catch (e: Exception) {
            Log.e("CameraController", "stopRecording failed", e)
        }
        recording = null
    }

    fun release() {
        stopRecording()
        cameraProvider?.unbindAll()
        camera = null
        beautyProcessor.release()
        cameraExecutor.shutdown()
    }
}
