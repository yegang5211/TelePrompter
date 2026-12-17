package com.example.teleprompter.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.teleprompter.data.PromptSettings

/** 提词行：保留该行在原文中的起始下标，保证高亮/滚动能精确对应原文位置 */
private data class PromptLine(
    val text: String,
    val start: Int
)

/**
 * 提词显示层：覆盖在相机预览之上的独立 UI，不会被录进视频。
 * - 按标点/字数/换行分行，行高固定，便于精确平滑滚动
 * - 当前朗读位置高亮显示，行内按朗读进度连续滚动（不是整行跳动）
 * - 支持手动上下拖动微调位置
 */
@Composable
fun PromptView(
    text: String,
    highlightIndex: Int,
    settings: PromptSettings,
    onManualScroll: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val lines = remember(text, settings.fontSizeSp) { splitIntoLines(text, settings.fontSizeSp) }
    if (lines.isEmpty()) return

    val lineHeightSp = (settings.fontSizeSp * settings.lineSpacing).sp
    val lineHeightDp = (settings.fontSizeSp * settings.lineSpacing).dp
    val viewportHeight = 260.dp
    val centerOffset = 90.dp // 当前朗读位置保持在视口顶部往下约 90dp

    // 找到当前高亮所在的提词行（highlightIndex 为原文下标）
    var currentLine = 0
    for (i in lines.indices) {
        if (highlightIndex >= lines[i].start) {
            currentLine = i
        } else {
            break
        }
    }

    // 当前行内进度 0..1：高亮每前进一个字，滚动目标就平滑前移一点，
    // 这样跟随语速是连续滚动而不是等整行读完才"跳一行"。
    val line = lines[currentLine]
    val lineProgress = if (line.text.isEmpty()) 0f
    else ((highlightIndex - line.start).toFloat() / line.text.length).coerceIn(0f, 1f)
    val targetOffset = (currentLine + lineProgress) * lineHeightDp.value - centerOffset.value

    var manualOffset by remember { mutableFloatStateOf(0f) }
    val animated by animateFloatAsState(
        targetValue = if (settings.autoScroll) targetOffset else manualOffset,
        animationSpec = tween(durationMillis = 180),
        label = "promptScroll"
    )

    LaunchedEffect(settings.autoScroll) {
        if (!settings.autoScroll) manualOffset = 0f
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(viewportHeight)
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount ->
                    manualOffset -= dragAmount
                    if (dragAmount < -6f) onManualScroll(4)
                    else if (dragAmount > 6f) onManualScroll(-4)
                }
            },
        contentAlignment = Alignment.TopCenter
    ) {
        // 半透明遮罩背景（提词区）
        Box(
            modifier = Modifier
                .fillMaxSize()
                .alpha(settings.overlayAlpha * 0.5f)
                .background(Color.Black, androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset(y = (-animated).dp)
                .padding(horizontal = 20.dp)
                .graphicsLayer {
                    if (settings.mirrorText) scaleX = -1f
                }
        ) {
            androidx.compose.foundation.layout.Column {
                lines.forEachIndexed { index, promptLine ->
                    val isCurrent = index == currentLine
                    val annotated = buildLine(
                        line = promptLine.text,
                        lineStart = promptLine.start,
                        highlightIndex = highlightIndex,
                        current = isCurrent,
                        showHighlight = settings.showHighlight
                    )
                    Text(
                        text = annotated,
                        fontSize = settings.fontSizeSp.sp,
                        lineHeight = lineHeightSp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                        color = if (isCurrent) Color.White else Color.White.copy(alpha = 0.55f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(lineHeightDp)
                    )
                }
            }
        }
    }
}

private fun buildLine(
    line: String,
    lineStart: Int,
    highlightIndex: Int,
    current: Boolean,
    showHighlight: Boolean
): AnnotatedString = buildAnnotatedString {
    if (!current || !showHighlight) {
        append(line)
        return@buildAnnotatedString
    }
    val localHighlight = highlightIndex - lineStart
    if (localHighlight !in line.indices) {
        append(line)
        return@buildAnnotatedString
    }
    append(line.substring(0, localHighlight))
    withStyle(SpanStyle(color = Color(0xFFFFD166), background = Color(0x33FFD166))) {
        append(line.substring(localHighlight, minOf(localHighlight + 4, line.length)))
    }
    append(line.substring(minOf(localHighlight + 4, line.length)))
}

/** 按换行、标点与字数切行，记录每行在原文中的起始下标 */
private fun splitIntoLines(text: String, fontSizeSp: Float): List<PromptLine> {
    if (text.isEmpty()) return emptyList()
    val maxPerLine = (220 / fontSizeSp).toInt().coerceIn(8, 20)
    val breaks = setOf('。', '！', '？', '；', '，', '、', '：', ',', '.', '!', '?')
    val result = mutableListOf<PromptLine>()
    val sb = StringBuilder()
    var lineStart = 0

    fun flush(nextStart: Int) {
        if (sb.isNotEmpty()) {
            result.add(PromptLine(sb.toString(), lineStart))
            sb.clear()
        }
        lineStart = nextStart
    }

    text.forEachIndexed { i, ch ->
        if (ch == '\n' || ch == '\r') {
            flush(i + 1)
            return@forEachIndexed
        }
        sb.append(ch)
        if ((ch in breaks && sb.length >= 6) || sb.length >= maxPerLine) {
            flush(i + 1)
        }
    }
    if (sb.isNotEmpty()) result.add(PromptLine(sb.toString(), lineStart))
    return result
}
