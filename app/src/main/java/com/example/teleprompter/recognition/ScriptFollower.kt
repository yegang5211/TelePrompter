package com.example.teleprompter.recognition

import com.example.teleprompter.data.NormalizedScript
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 文稿跟随算法：把语音识别的文本流对齐到文稿位置。
 *
 * 安全原则（防止"没说话也自己往下走"）：
 * 1. 只有真实识别文本事件才会推进位置，没有任何定时/匀速推进逻辑；
 *    没有新识别事件时位置绝对不变。
 * 2. 每次状态变化都通过 [onUpdate] 通知调用方；返回最新 [FollowUpdate]。
 * 3. 少于 [MIN_QUERY_CHARS] 个字的识别片段视为不可靠（噪声/半截词），不推进。
 * 4. 在当前位置附近做高匹配度对齐，必须命中足够多字符（≥4 且比例≥0.75），
 *    不允许靠一两个偶然字符跳到几十字之后。
 * 5. 停顿后跳读重新锚定需要至少 [REANCHOR_MIN_QUERY] 个字的强匹配（≥0.8），
 *    短的噪声不可能触发全文跳转。
 * 6. 识别失败/无关内容一律原地等待，绝不盲目前冲。
 */
class ScriptFollower(script: NormalizedScript) {

    /** 归一化后的文稿字符序列 */
    private val text = script.normalized
    /** 归一化字符 -> 原文下标，用于 UI 精确高亮 */
    val originIndex = script.originIndex
    /** 原文全文 */
    val original = script.original

    /** 当前对齐到的文稿位置（归一化坐标，指向"下一个要读的字"） */
    private var anchor = 0
    /** 上一次参与对齐的识别文本（当前句累积文本） */
    private var lastRecognized = ""
    /** 最近一次成功对齐的时间戳 */
    private var lastMatchTime = 0L
    /** 最近一次对齐置信度 */
    private var lastConfidence = 0f

    /** 每次 feed / nudge / reset 后回调最新位置 */
    var onUpdate: ((FollowUpdate) -> Unit)? = null

    data class FollowUpdate(
        /** 原文中当前应高亮字符的下标 */
        val highlightIndex: Int,
        /** 匹配置信度 0..1 */
        val confidence: Float,
        /** 是否已读到最后 */
        val finished: Boolean,
        /** 归一化文稿坐标（指向下一个要读的字），供 UI 做平滑推进 */
        val normalizedIndex: Int
    )

    /**
     * 喂入一次识别结果（当前句累积文本，非增量）。
     * @param recognized 识别引擎返回的文本
     * @param now 当前时间戳，用于停顿后重新锚定
     * @param isFinal 是否最终结果
     */
    fun feed(
        recognized: String,
        now: Long = System.currentTimeMillis(),
        isFinal: Boolean = false
    ): FollowUpdate {
        if (text.isEmpty()) return emit(currentUpdate(0f))

        val q = TextNormalizer.normalizeQuery(recognized)
        val minQuery = min(MIN_QUERY_CHARS, text.length)

        // 相同文本重复回调：不推进，直接返回当前位置
        if (q == lastRecognized) {
            if (isFinal) lastRecognized = ""
            return emit(currentUpdate(lastConfidence))
        }

        if (q.isEmpty()) {
            if (isFinal) lastRecognized = ""
            return emit(currentUpdate(0f))
        }

        // 识别片段太短不可靠：不推进，也不把它当成增量基准（否则会丢失新增字数）
        if (q.length < minQuery) {
            if (isFinal) lastRecognized = ""
            return emit(currentUpdate(0f))
        }

        val prev = lastRecognized
        val common = commonPrefixLength(prev, q)
        val newChars = (q.length - common).coerceAtLeast(0)
        val query = if (q.length > QUERY_WINDOW) q.takeLast(QUERY_WINDOW) else q
        val expectedEnd = (anchor + newChars).coerceIn(0, text.length)

        // 1) 只在当前位置附近匹配，避免被噪声带到很远的地方
        var result = match(query, expectedEnd, searchAll = false)
        var usedGlobal = false
        if (result == null) {
            // 2) 停顿后跳读：必须满足长文本 + 高相似度，才允许全文重新锚定
            val pausedLongEnough = lastMatchTime == 0L || now - lastMatchTime >= REANCHOR_MS
            if (query.length >= REANCHOR_MIN_QUERY && pausedLongEnough) {
                val global = match(query, expectedEnd, searchAll = true)
                if (global != null && global.score >= REANCHOR_MIN_SCORE) {
                    result = global
                    usedGlobal = true
                }
            }
        }

        lastRecognized = q
        if (isFinal) lastRecognized = ""

        if (result != null) {
            val end = result.endIndex.coerceIn(0, text.length)
            if (end >= anchor) {
                anchor = end
                lastMatchTime = now
                lastConfidence = result.score
            } else if (result.score >= BACKTRACK_SCORE && anchor - end <= BACKTRACK_MAX) {
                // 识别修正/之前冲过头时允许小幅回退纠错
                anchor = end
                lastMatchTime = now
                lastConfidence = result.score
            } else {
                lastConfidence = result.score
            }
        } else {
            // 匹配不上（口误/即兴发挥/环境噪声）：保持在原地，不盲目前冲
            lastConfidence = 0f
        }

        if (usedGlobal) lastMatchTime = now
        return emit(currentUpdate(lastConfidence))
    }

    /** 手动微调位置（用户手动拖动时调用） */
    fun nudge(deltaChars: Int): FollowUpdate {
        anchor = (anchor + deltaChars).coerceIn(0, text.length)
        lastRecognized = ""
        lastMatchTime = 0L
        return emit(currentUpdate(1f))
    }

    /** 重置到文稿开头 */
    fun reset(): FollowUpdate {
        anchor = 0
        lastRecognized = ""
        lastMatchTime = 0L
        lastConfidence = 0f
        return emit(currentUpdate(0f))
    }

    private fun emit(update: FollowUpdate): FollowUpdate {
        onUpdate?.invoke(update)
        return update
    }

    private fun currentUpdate(score: Float): FollowUpdate {
        val idx = if (originIndex.isEmpty()) 0
        else originIndex[anchor.coerceIn(0, originIndex.lastIndex)]
        return FollowUpdate(
            highlightIndex = idx,
            confidence = score.coerceIn(0f, 1f),
            finished = anchor >= text.length,
            normalizedIndex = anchor
        )
    }

    /**
     * 在当前位置附近（或全文）寻找查询串的最佳对齐位置。
     * 使用 LCS 动态规划，允许识别错字、漏字，也允许文稿中跳过少量未读文字，
     * 但要求高匹配比例，避免噪声靠少量字符误命中。
     */
    private fun match(query: String, expectedEnd: Int, searchAll: Boolean): MatchResult? {
        if (query.isEmpty() || text.isEmpty()) return null
        val qLen = query.length
        val minMatched = max(MIN_MATCHED_CHARS, ceilRatio(qLen, MIN_MATCH_RATIO))
        if (qLen < minMatched) return null

        val start = if (searchAll) 0 else max(0, anchor - BACKOFF_WINDOW - qLen)
        val end = if (searchAll) text.length - 1
        else min(text.length - 1, max(anchor + LOCAL_LOOKAHEAD_MIN, expectedEnd + LOCAL_LOOKAHEAD_SLACK))

        var best: MatchResult? = null
        for (i in start..end) {
            val remaining = text.length - i
            if (remaining < minMatched) continue
            val maxSeg = min(remaining, qLen + MAX_SCRIPT_SKIP)
            val segment = text.substring(i, i + maxSeg)
            val alignment = align(query, segment)
            if (alignment.matched < minMatched) continue

            val usedLen = alignment.usedLen
            val score = alignment.matched.toFloat() / max(qLen, usedLen).toFloat()
            if (score < MIN_SCORE) continue

            val endIndex = (i + usedLen).coerceAtMost(text.length)
            val candidate = MatchResult(endIndex, score)
            val current = best
            if (current == null ||
                candidate.score > current.score + SCORE_EPS ||
                (abs(candidate.score - current.score) <= SCORE_EPS &&
                    abs(candidate.endIndex - expectedEnd) < abs(current.endIndex - expectedEnd))
            ) {
                best = candidate
            }
        }
        return best
    }

    /**
     * 用 LCS 把 query 对齐到 segment，返回匹配字符数与实际用到的最短 segment 前缀长度。
     */
    private fun align(query: String, segment: String): Alignment {
        val m = query.length
        val n = segment.length
        var prev = IntArray(n + 1)
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = 0
            val qc = query[i - 1]
            for (j in 1..n) {
                curr[j] = if (qc == segment[j - 1]) prev[j - 1] + 1
                else max(prev[j], curr[j - 1])
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        val matched = prev[n]
        if (matched == 0) return Alignment(0, 0)
        var usedLen = n
        for (j in 1..n) {
            if (prev[j] == matched) {
                usedLen = j
                break
            }
        }
        return Alignment(matched, usedLen)
    }

    private fun ceilRatio(length: Int, ratio: Float): Int =
        kotlin.math.ceil(length * ratio).toInt()

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = min(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    private data class Alignment(val matched: Int, val usedLen: Int)

    private data class MatchResult(val endIndex: Int, val score: Float)

    companion object {
        private const val QUERY_WINDOW = 16        // 识别文本尾部窗口大小
        private const val MIN_QUERY_CHARS = 4      // 参与对齐的最短识别片段（防噪声单字触发）
        private const val MIN_MATCHED_CHARS = 4    // 至少命中 4 个字才允许推进
        private const val MIN_MATCH_RATIO = 0.75f  // 匹配字符占查询/片段长度的最低比例
        private const val BACKOFF_WINDOW = 8       // 当前位置附近允许向后搜索的字数
        private const val LOCAL_LOOKAHEAD_MIN = 24 // 至少看当前位置后 24 字
        private const val LOCAL_LOOKAHEAD_SLACK = 8
        private const val MAX_SCRIPT_SKIP = 8      // 单个窗口内允许跳过的文稿字数
        private const val MIN_SCORE = 0.75f        // 局部最低匹配置信度
        private const val REANCHOR_MS = 1500L      // 停顿多久后允许全文重新锚定
        private const val REANCHOR_MIN_QUERY = 6   // 全文重锚定最短查询（防噪声跳转）
        private const val REANCHOR_MIN_SCORE = 0.8f
        private const val BACKTRACK_SCORE = 0.85f  // 回退纠错所需置信度
        private const val BACKTRACK_MAX = 8        // 单次允许回退的最大字数
        private const val SCORE_EPS = 0.0001f
    }
}
