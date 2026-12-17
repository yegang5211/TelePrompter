package com.example.teleprompter.recognition

import com.example.teleprompter.data.NormalizedScript

/**
 * 文本归一化：去掉标点、空白，全角转半角，便于语音识别结果与文稿对齐。
 * 同时保留每个字符在原文中的位置，供 UI 精确高亮。
 */
object TextNormalizer {

    private val KEEP_RANGES = listOf(
        '\u4e00' to '\u9fff',   // 中日韩统一表意文字
        '\u3400' to '\u4dbf',   // 扩展 A
        'a' to 'z',
        'A' to 'Z',
        '0' to '9'
    )

    fun normalize(input: String): NormalizedScript {
        val sb = StringBuilder()
        val indexMap = mutableListOf<Int>()
        input.forEachIndexed { i, ch ->
            val c = toHalfWidth(ch).lowercaseChar()
            if (isKeep(c)) {
                sb.append(c)
                indexMap.add(i)
            }
        }
        return NormalizedScript(
            original = input,
            normalized = sb.toString(),
            originIndex = indexMap.toIntArray()
        )
    }

    fun normalizeQuery(input: String): String {
        val sb = StringBuilder()
        input.forEach { ch ->
            val c = toHalfWidth(ch).lowercaseChar()
            if (isKeep(c)) sb.append(c)
        }
        return sb.toString()
    }

    private fun isKeep(c: Char): Boolean = KEEP_RANGES.any { (lo, hi) -> c in lo..hi }

    private fun toHalfWidth(c: Char): Char {
        val code = c.code
        return when {
            code in 0xFF01..0xFF5E -> (code - 0xFEE0).toChar() // 全角标点/字母数字
            code == 0x3000 -> ' '                              // 全角空格
            else -> c
        }
    }
}
