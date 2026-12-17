package com.example.teleprompter

import com.example.teleprompter.recognition.ScriptFollower
import com.example.teleprompter.recognition.TextNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跟随算法单元测试：覆盖真实语速推进、停顿不漂移、重复回调、错字容错、修正回退、跳读重锚定等场景。
 */
class ScriptFollowerTest {

    private val scriptText = "大家好，欢迎来到今天的分享。今天我们要介绍的是一款非常实用的随行提词工具。它可以跟随你的语速自动滚动文稿，让你在录制口播视频的时候再也不用担心忘词。"

    private fun follower(): ScriptFollower =
        ScriptFollower(TextNormalizer.normalize(scriptText))

    /** 场景1：识别文本与文稿开头完全一致 → 高亮精确推进到匹配末尾 */
    @Test
    fun feed_exactPrefix_advancesAnchor() {
        val f = follower()
        val norm = TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享")
        val update = f.feed(norm, now = 1000)
        assertEquals("精确匹配后应停在 12 个字之后", 12, update.normalizedIndex)
        assertTrue("高亮应前进", update.highlightIndex > 0)
        assertTrue("匹配置信度应较高", update.confidence >= 0.5f)
    }

    /** 场景2：识别有错别字/漏字 → 模糊匹配仍应推进到正确位置附近 */
    @Test
    fun feed_withErrors_stillAdvances() {
        val f = follower()
        val update = f.feed(TextNormalizer.normalizeQuery("大家好欢来到今的分享"), now = 1000)
        assertEquals("即使识别漏字，也应落到该句末尾", 12, update.normalizedIndex)
        assertTrue(update.confidence >= 0.5f)
    }

    /** 场景3：识别文本与文稿完全无关（即兴发挥/噪声）→ 保持在原地，不盲目冲跑 */
    @Test
    fun feed_unmatchableText_holdsPosition() {
        val f = follower()
        val update = f.feed(TextNormalizer.normalizeQuery("今天天气真好我们出去玩吧"), now = 1000)
        assertEquals("匹配不上时不应把提词带跑", 0, update.normalizedIndex)
    }

    /** 场景4：慢速说话按字推进；停顿（无新识别/重复文本）提词必须停住，不能自动匀速走 */
    @Test
    fun feed_slowSpeechAndPause_doesNotDrift() {
        val f = ScriptFollower(TextNormalizer.normalize("大家好欢迎来到今天的分享"))
        assertEquals(3, f.feed("大家好", now = 1000).normalizedIndex)
        assertEquals(4, f.feed("大家好欢", now = 1500).normalizedIndex)
        assertEquals(5, f.feed("大家好欢迎", now = 2000).normalizedIndex)
        assertEquals(7, f.feed("大家好欢迎来到", now = 3500).normalizedIndex)

        // 停顿 5 秒：重复同一识别文本 / 空文本都不能让高亮继续前进
        assertEquals(7, f.feed("大家好欢迎来到", now = 8500).normalizedIndex)
        assertEquals(7, f.feed("", now = 9000).normalizedIndex)
    }

    /** 场景5：快语速一次识别出整段文字 → 应直接对齐到全文末尾 */
    @Test
    fun feed_fastSpeech_fullTextAdvancesToEnd() {
        val norm = TextNormalizer.normalize("大家好欢迎来到今天的分享")
        val f = ScriptFollower(norm)
        val update = f.feed(norm.normalized, now = 1000)
        assertEquals(norm.length, update.normalizedIndex)
        assertTrue(update.finished)
    }

    /** 场景6：相同的 partial 被重复推送多次 → 位置不能重复累加 */
    @Test
    fun feed_repeatedSamePartial_doesNotAdvance() {
        val f = follower()
        val first = f.feed(TextNormalizer.normalizeQuery("大家好欢迎"), now = 1000)
        assertEquals(5, first.normalizedIndex)
        repeat(10) { i ->
            val again = f.feed(TextNormalizer.normalizeQuery("大家好欢迎"), now = 1100L + i * 100)
            assertEquals("重复推送同一 partial 不应推进", 5, again.normalizedIndex)
        }
    }

    /** 场景7：识别结果被修正变短 → 允许小幅回退纠错 */
    @Test
    fun feed_revision_shorterCorrectsBackward() {
        val f = follower()
        val long = f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享今天"), now = 1000)
        assertEquals(14, long.normalizedIndex)
        val revised = f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1400)
        assertEquals("识别修正后应回退到修正位置", 12, revised.normalizedIndex)
    }

    /** 场景8：即兴发挥几句后重新回到文稿 → 还能重新对齐，不永久卡死 */
    @Test
    fun feed_adLibThenBackToScript_resyncs() {
        val f = follower()
        assertEquals(3, f.feed("大家好", now = 1000).normalizedIndex)
        assertEquals(3, f.feed("天气真好", now = 1600).normalizedIndex)
        val back = f.feed(TextNormalizer.normalizeQuery("大家好欢迎"), now = 2400)
        assertEquals(5, back.normalizedIndex)
    }

    /** 场景9：句子结束（isFinal）后，新一句继续向后对齐，不回到开头 */
    @Test
    fun feed_afterFinal_newSentenceContinuesForward() {
        val f = follower()
        f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1000, isFinal = true)
        val next = f.feed(
            TextNormalizer.normalizeQuery("今天我们要介绍的是一款非常实用的随行提词工具"),
            now = 2200
        )
        assertTrue("新句子应继续向前对齐，实际=${next.normalizedIndex}", next.normalizedIndex > 12)
        assertTrue("不应退回开头", next.highlightIndex > 12)
    }

    /** 场景10：停顿后跳读到大段之后 → 允许全文重新锚定 */
    @Test
    fun feed_afterPause_skipAheadReanchorsGlobally() {
        val filler = "一二三四五六七八九十".repeat(12) // 120 字，超过局部前瞻窗口
        val text = "大家好欢迎来到今天的分享${filler}现在开始讲全新的结尾内容"
        val norm = TextNormalizer.normalize(text)
        val f = ScriptFollower(norm)
        f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1000, isFinal = true)
        val resumed = f.feed(
            TextNormalizer.normalizeQuery("现在开始讲全新的结尾内容"),
            now = 1000 + 5000
        )
        val expectedMin = 12 + filler.length
        assertTrue(
            "停顿后跳读应重新锚定到后文，实际=${resumed.normalizedIndex}",
            resumed.normalizedIndex > expectedMin
        )
    }

    /** 场景11：reset 归零 */
    @Test
    fun reset_returnsToStart() {
        val f = follower()
        f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1000)
        f.reset()
        val update = f.feed("", now = 2000)
        assertEquals(0, update.highlightIndex)
        assertEquals(0, update.normalizedIndex)
    }

    /** 场景12：nudge 手动微调 */
    @Test
    fun nudge_movesByDelta() {
        val f = follower()
        val before = f.feed("", now = 1000).normalizedIndex
        f.nudge(5)
        val after = f.feed("", now = 2000).normalizedIndex
        assertTrue("nudge(+5) 后高亮应前进", after > before)
    }

    /** 场景13：读完全文 finished=true */
    @Test
    fun feed_fullText_marksFinished() {
        val norm = TextNormalizer.normalize(scriptText)
        val f = ScriptFollower(norm)
        val update = f.feed(norm.normalized, now = 1000)
        assertEquals(norm.length, update.normalizedIndex)
        assertTrue("读完全文应标记 finished", update.finished)
    }
}
