package com.example.teleprompter.ui.record

import android.widget.Toast
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.teleprompter.camera.CameraController
import com.example.teleprompter.ui.components.PromptView
import com.example.teleprompter.util.RequestPermissions
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 录制页：相机全屏预览 + 顶部半透明提词层 + 底部录制控制条。
 * 提词层是 Compose UI，不会被录进视频。
 */
@Composable
fun RecordScreen(
    scriptId: String?,
    camera: CameraController,
    viewModel: RecordViewModel,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val script by viewModel.currentScript.collectAsState()
    val highlight by viewModel.highlightIndex.collectAsState()
    val settings by viewModel.settings.collectAsState(
        initial = com.example.teleprompter.data.PromptSettings()
    )
    val elapsed by viewModel.elapsedMs.collectAsState()
    val status by viewModel.engineStatus.collectAsState()
    val active by viewModel.isSessionActive.collectAsState()
    val engineError = active && status != "聆听中" && status != "待机"
    val cameraState by camera.state.collectAsState()
    val heard by viewModel.heard.collectAsState()
    val savedVideo by camera.lastVideo.collectAsState()

    var showBeautyPanel by rememberSaveable { mutableStateOf(false) }
    var beautySmooth by rememberSaveable { mutableFloatStateOf(settings.beautySmooth) }
    var beautyBrighten by rememberSaveable { mutableFloatStateOf(settings.beautyBrighten) }

    LaunchedEffect(settings.beautySmooth, settings.beautyBrighten) {
        val smooth = settings.beautySmooth
        val brighten = settings.beautyBrighten
        beautySmooth = smooth
        beautyBrighten = brighten
        camera.setBeauty(smooth, brighten)
    }

    LaunchedEffect(scriptId) { viewModel.loadScript(scriptId) }

    LaunchedEffect(cameraState) {
        val s = cameraState
        if (s is CameraController.CameraState.ERROR) {
            Toast.makeText(context, s.message, Toast.LENGTH_LONG).show()
        }
    }

    // 录制完成：明确告知视频保存位置（相册优先，失败则提示私有目录）
    LaunchedEffect(savedVideo) {
        savedVideo?.let { v ->
            val msg = if (v.inGallery) {
                "录制完成 ✓\n已保存到手机相册：${v.path}\n文件名：${v.name}"
            } else {
                "录制完成 ✓\n相册写入失败，已保存到：\n${v.path}\n文件名：${v.name}"
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    val permissionsGranted by RequestPermissions(
        onDenied = { Toast.makeText(context, "需要相机和麦克风权限才能录制", Toast.LENGTH_LONG).show() }
    )

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // 相机预览（画面主体：用户本人）。权限通过后创建并绑定一次，避免重组反复初始化
        if (permissionsGranted) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        post { camera.bind(lifecycleOwner, this) }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("等待相机权限授权…", color = Color.White.copy(0.7f))
            }
        }

        // 顶部提词层（不录入视频）
        PromptView(
            text = script?.content ?: "请先选择一段文稿",
            highlightIndex = highlight,
            settings = settings,
            onManualScroll = { viewModel.nudge(it) },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 56.dp)
        )

        // 顶部状态栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .align(Alignment.TopStart),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = "关闭", tint = Color.White)
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = "● $status",
                color = when {
                    !active -> Color.White.copy(0.8f)
                    engineError -> Color(0xFFFFD166)
                    else -> Color(0xFF22C55E)
                },
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { showBeautyPanel = !showBeautyPanel }) {
                Icon(
                    Icons.Default.AutoFixHigh,
                    contentDescription = "美颜与补光",
                    tint = if (showBeautyPanel) Color(0xFF7AB8FF) else Color.White
                )
            }
            IconButton(onClick = { camera.switchCamera() }) {
                Icon(Icons.Default.Cameraswitch, contentDescription = "切换摄像头", tint = Color.White)
            }
        }

        // 诊断条：显示识别原文与当前跟随模式，便于判断是否在工作
        if (active) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 52.dp)
                    .background(Color(0x99000000), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = if (engineError) "语音识别不可用：$status"
                           else "跟随模式：语音识别（说话才走，停顿即停）",
                    color = if (engineError) Color(0xFFFFD166) else Color(0xFF22C55E),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "我听到了：${if (heard.isNotBlank()) heard else "…"}",
                    color = Color.White.copy(0.85f),
                    fontSize = 12.sp,
                    maxLines = 2
                )
            }
        }

        // 底部控制条
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color(0x99000000), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (showBeautyPanel) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    BeautySlider(
                        label = "补光",
                        value = beautyBrighten,
                        onChange = { v ->
                            beautyBrighten = v
                            camera.setBeauty(beautySmooth, v)
                        },
                        onFinished = { viewModel.saveBeauty(beautySmooth, beautyBrighten) }
                    )
                    BeautySlider(
                        label = "美颜",
                        value = beautySmooth,
                        onChange = { v ->
                            beautySmooth = v
                            camera.setBeauty(v, beautyBrighten)
                        },
                        onFinished = { viewModel.saveBeauty(beautySmooth, beautyBrighten) }
                    )
                    Text(
                        "实时作用于预览与录制视频",
                        color = Color.White.copy(0.45f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
            }
            Text(
                text = script?.title ?: "未选择文稿",
                color = Color.White.copy(0.8f),
                fontSize = 13.sp
            )
            Spacer(Modifier.size(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = formatTime(elapsed),
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = {
                        if (active) viewModel.stopSession() else viewModel.startSession()
                    },
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(if (active) Color(0xFFE5484D) else Color(0xFF2F6DF6))
                ) {
                    Icon(
                        imageVector = if (active) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = if (active) "停止录制" else "开始录制",
                        tint = Color.White,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = "重头",
                    color = Color.White.copy(0.7f),
                    fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .background(Color.White.copy(0.12f))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .clickableNoRipple { viewModel.resetHighlight() }
                )
            }
            Spacer(Modifier.size(6.dp))
            Text(
                text = "文字跟随语速滚动 · 提词不入片 · 支持美颜补光 · 视频存到相册「随行提词」",
                color = Color.White.copy(0.5f),
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun BeautySlider(
    label: String,
    value: Float,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = Color.White.copy(0.85f),
            fontSize = 13.sp,
            modifier = Modifier.width(40.dp)
        )
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onFinished,
            valueRange = 0f..1f,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = "${(value * 100).roundToInt()}%",
            color = Color.White.copy(0.85f),
            fontSize = 12.sp,
            modifier = Modifier.width(40.dp)
        )
    }
}

private fun formatTime(ms: Long): String {
    val total = ms / 1000
    return String.format(Locale.getDefault(), "%02d:%02d", total / 60, total % 60)
}

private fun Modifier.clickableNoRipple(onClick: () -> Unit) = clickable(onClick = onClick)
