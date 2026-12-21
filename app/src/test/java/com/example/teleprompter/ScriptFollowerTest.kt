package com.example.teleprompter

import com.example.teleprompter.recognition.ScriptFollower
import com.example.teleprompter.recognition.TextNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跟随算法单元测试：
 * - 真实识别文本驱动推进（含 onUpdate 回调，防止"界面根本没接上识别结果"）
 * - 没有说话/短噪声/无关文本时绝对不能自动前进
 * - 慢速逐字、停顿不漂移、重复 partial、识别修正回退、跳读重锚定
 */
class ScriptFollowerTest {

    private val scriptText = "大家好，欢迎来到今天的分享。今天我们要介绍的是一款非常实用的随行提词工具。它可以跟随你的语速自动滚动文稿，让你在录制口播视频的时候再也不用担心忘词。"

    private fun follower(): ScriptFollower =
        ScriptFollower(TextNormalizer.normalize(scriptText))

    @Test
    fun feed_exactPrefix_advancesAnchorAndInvokesCallback() {
        val f = follower()
        val callbacks = mutableListOf<ScriptFollower.FollowUpdate>()
        f.onUpdate = { callbacks += it }

        val update = f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1000)

        assertEquals(12, update.normalizedIndex)
        assertTrue("onUpdate 回调必须被触发，否则 ViewModel 收不到位置", callbacks.isNotEmpty())
        assertEquals(update, callbacks.last())
        assertTrue(update.highlightIndex > 0)
        assertTrue(update.confidence >= 0.5f)
    }

    @Test
    fun feed_withErrors_stillAdvances() {
        val f = follower()
        val update = f.feed(TextNormalizer.normalizeQuery("大家好欢来到今的分享"), now = 1000)
        assertEquals(12, update.normalizedIndex)
        assertTrue(update.confidence >= 0.75f)
    }

    @Test
    fun feed_unmatchableText_holdsPosition() {
        val f = follower()
        // 即使已经停顿很久、允许全文重锚定，无关文本也不能让提词移动
        val update = f.feed(TextNormalizer.normalizeQuery("今天天气真好我们出去玩吧"), now = 10000)
        assertEquals(0, update.normalizedIndex)
        assertEquals(0, update.highlightIndex)
    }

    @Test
    fun feed_shortNoise_neverMovesPrompt() {
        val f = follower()
        val noises = listOf("嗯", "啊", "的", "大家好", "嗯嗯嗯", "谢谢", "好的", "好的谢谢")
        noises.forEachIndexed { i, noise ->
            val update = f.feed(TextNormalizer.normalizeQuery(noise), now = 20000L + i * 1000)
            assertEquals("噪声 [$noise] 不应推进提词", 0, update.normalizedIndex)
        }
        // 真正说出 4 个字才开始跟随
        val real = f.feed(TextNormalizer.normalizeQuery("大家好欢"), now = 30000)
        assertEquals(4, real.normalizedIndex)
    }

    @Test
    fun feed_slowSpeechAndPause_doesNotDrift() {
        val f = ScriptFollower(TextNormalizer.normalize("大家好欢迎来到今天的分享"))
        assertEquals(0, f.feed("大家好", now = 1000).normalizedIndex)      // 3 字太短，忽略
        assertEquals(4, f.feed("大家好欢", now = 1500).normalizedIndex)
        assertEquals(5, f.feed("大家好欢迎", now = 2000).normalizedIndex)
        assertEquals(7, f.feed("大家好欢迎来到", now = 3500).normalizedIndex)

        // 停顿 5 秒：重复同一识别文本 / 空文本都不能让高亮继续前进
        assertEquals(7, f.feed("大家好欢迎来到", now = 8500).normalizedIndex)
        assertEquals(7, f.feed("", now = 9000).normalizedIndex)
        // 停顿后短噪声也不能跳
        assertEquals(7, f.feed("结尾", now = 12000).normalizedIndex)
    }

    @Test
    fun feed_fastSpeech_fullTextAdvancesToEnd() {
        val norm = TextNormalizer.normalize("大家好欢迎来到今天的分享")
        val f = ScriptFollower(norm)
        val update = f.feed(norm.normalized, now = 1000)
        assertEquals(norm.length, update.normalizedIndex)
        assertTrue(update.finished)
    }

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

    @Test
    fun feed_revision_shorterCorrectsBackward() {
        val f = follower()
        val long = f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享今天"), now = 1000)
        assertEquals(14, long.normalizedIndex)
        val revised = f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1400)
        assertEquals("识别修正后应回退到修正位置", 12, revised.normalizedIndex)
    }

    @Test
    fun feed_adLibThenBackToScript_resyncs() {
        val f = follower()
        assertEquals(4, f.feed("大家好欢", now = 1000).normalizedIndex)
        assertEquals(4, f.feed("天气真好", now = 1600).normalizedIndex)
        val back = f.feed(TextNormalizer.normalizeQuery("大家好欢迎"), now = 2400)
        assertEquals(5, back.normalizedIndex)
    }

    @Test
    fun feed_afterFinal_newSentenceContinuesForward() {
        val f = follower()
        f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1000, isFinal = true)
        val next = f.feed(
            TextNormalizer.normalizeQuery("今天我们要介绍的是一款非常实用的随行提词工具"),
            now = 2200
        )
        assertEquals("新句子应继续对齐到第二句末尾", 34, next.normalizedIndex)
        assertTrue("不应退回开头", next.highlightIndex > 12)
    }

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

    @Test
    fun reset_returnsToStart() {
        val f = follower()
        f.feed(TextNormalizer.normalizeQuery("大家好欢迎来到今天的分享"), now = 1000)
        f.reset()
        val update = f.feed("", now = 2000)
        assertEquals(0, update.highlightIndex)
        assertEquals(0, update.normalizedIndex)
    }

    @Test
    fun nudge_movesByDelta() {
        val f = follower()
        val before = f.feed("", now = 1000).normalizedIndex
        f.nudge(5)
        val after = f.feed("", now = 2000).normalizedIndex
        assertTrue("nudge(+5) 后高亮应前进", after > before)
    }

    @Test
    fun feed_fullText_marksFinished() {
        val norm = TextNormalizer.normalize(scriptText)
        val f = ScriptFollower(norm)
        val update = f.feed(norm.normalized, now = 1000)
        assertEquals(norm.length, update.normalizedIndex)
        assertTrue("读完全文应标记 finished", update.finished)
    }
}
