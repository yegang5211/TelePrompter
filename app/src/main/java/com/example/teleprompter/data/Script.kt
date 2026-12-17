package com.example.teleprompter.data

/**
 * 一条口播文稿。
 */
data class Script(
    val id: String,
    val title: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * 归一化后的文稿与索引映射。
 *
 * 语音识别结果去标点、去空格后与 normalized 对齐；
 * normalized[k] 对应原文 original[originIndex[k]]。
 */
data class NormalizedScript(
    val original: String,
    val normalized: String,
    val originIndex: IntArray
) {
    val length: Int get() = normalized.length
}
