package com.example.teleprompter

import com.example.teleprompter.recognition.TextNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 文本归一化单元测试 */
class TextNormalizerTest {

    @Test
    fun normalize_keepsChineseRemovesPunctuation() {
        val n = TextNormalizer.normalize("大家好，欢迎！")
        assertEquals("大家好欢迎", n.normalized)
    }

    @Test
    fun normalize_removesSpacesAndNewlines() {
        val n = TextNormalizer.normalize("你好 世界\n第二行")
        assertEquals("你好世界第二行", n.normalized)
    }

    @Test
    fun normalize_keepsAsciiLettersAndDigits() {
        val n = TextNormalizer.normalize("版本 v2.0 有 3 个功能")
        assertEquals("版本v20有3个功能", n.normalized)
    }

    @Test
    fun normalize_fullWidthToHalfWidth() {
        val n = TextNormalizer.normalize("ＡＢＣ１２３")
        assertEquals("abc123", n.normalized)
    }

    @Test
    fun normalize_originIndex_mapsBackToOriginal() {
        val original = "你好，世界！"
        val n = TextNormalizer.normalize(original)
        // "你好世界" 4个字符，分别对应原文下标 0,1,3,4
        assertEquals(4, n.normalized.length)
        assertEquals(listOf(0, 1, 3, 4), n.originIndex.toList())
    }

    @Test
    fun normalizeQuery_sameAsNormalizedScript() {
        val q = TextNormalizer.normalizeQuery("大家好，欢迎！")
        val s = TextNormalizer.normalize("大家好，欢迎！").normalized
        assertEquals("查询与文稿的归一化结果应一致，否则永远匹配不上", s, q)
    }

    @Test
    fun normalize_englishLowercase() {
        val n = TextNormalizer.normalize("Hello World")
        assertEquals("helloworld", n.normalized)
    }

    @Test
    fun normalize_empty() {
        val n = TextNormalizer.normalize("")
        assertTrue(n.normalized.isEmpty())
        assertTrue(n.originIndex.isEmpty())
    }
}
