package com.example.teleprompter.recognition

import com.example.teleprompter.data.NormalizedScript
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 文稿跟随算法：把语音识别的文本流对齐到文稿位置。
 *
 * 关键原则：
 * 1. 只由真实识别文本驱动，不做定时匀速推进 —— 用户停顿提词就停，
 *    语速快慢完全跟随识别到的字数，避免"没说话也在走/越走越偏"。
 * 2. 识别结果按累计文本处理：相同文本重复回调不推进；文本被修正时重新对齐。
 * 3. 用尾部窗口在当前位置附近做带跳字容忍的序列对齐（LCS 动态规划），
 *    把识别结尾映射回文稿的精确字符位置。
 * 4. 对不上文稿时不盲目前冲（即兴发挥/噪声不应把提词带跑）；
 *    停顿后若用户跳读，允许在全文范围内重新锚定。
 * 5. 识别对齐结果只允许小范围回退纠错，避免高亮来回跳。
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
    /** 上一次喂入的完整识别文本（当前这一句） */
    private var lastRecognized = ""
    /** 最近一次成功对齐的时间戳 */
    private var lastMatchTime = 0L
    /** 最近一次对齐置信度 */
    private var lastConfidence = 0f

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
     * 喂入一次识别结果。
     * @param recognized 识别引擎返回的文本（当前句累积式）
     * @param now 当前时间戳，用于停顿后重新锚定
     * @param isFinal 是否最终结果
     */
    fun feed(
        recognized: String,
        now: Long = System.currentTimeMillis(),
        isFinal: Boolean = false
    ): FollowUpdate {
        if (text.isEmpty()) return currentUpdate(0f)

        val q = TextNormalizer.normalizeQuery(recognized)

        // 相同文本重复回调：不推进，直接返回当前位置
        if (q == lastRecognized) {
            if (isFinal) lastRecognized = ""
            return currentUpdate(lastConfidence)
        }

        if (q.isEmpty()) {
            if (isFinal) lastRecognized = ""
            return currentUpdate(lastConfidence)
        }

        val prev = lastRecognized
        val common = commonPrefixLength(prev, q)
        val newChars = (q.length - common).coerceAtLeast(0)
        val query = if (q.length > QUERY_WINDOW) q.takeLast(QUERY_WINDOW) else q
        val expectedEnd = (anchor + newChars).coerceIn(0, text.length)

        // 先在当前位置附近搜索；若停顿后跳读找不到，再全文重新锚定
        var result = match(query, expectedEnd, searchAll = false)
        val localScore = result?.score ?: 0f
        if (localScore < MIN_SCORE && now - lastMatchTime >= REANCHOR_MS) {
            val global = match(query, expectedEnd, searchAll = true)
            if (global != null && global.score > localScore) {
                result = global
            }
        }

        lastRecognized = q
        if (isFinal) lastRecognized = ""

        if (result != null && result.score >= MIN_SCORE) {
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
            lastConfidence = result?.score ?: 0f
        }

        return currentUpdate(lastConfidence)
    }

    /** 手动微调位置（用户手动拖动/点重头时调用） */
    fun nudge(deltaChars: Int) {
        anchor = (anchor + deltaChars).coerceIn(0, text.length)
        lastRecognized = ""
        lastMatchTime = 0L
        onUpdate?.invoke(currentUpdate(1f))
    }

    /** 重置到文稿开头 */
    fun reset() {
        anchor = 0
        lastRecognized = ""
        lastMatchTime = 0L
        lastConfidence = 0f
        onUpdate?.invoke(currentUpdate(0f))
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
     * 使用 LCS 动态规划，允许识别错字、漏字，也允许文稿中跳过少量未读文字。
     */
    private fun match(query: String, expectedEnd: Int, searchAll: Boolean): MatchResult? {
        if (query.isEmpty() || text.isEmpty()) return null
        val qLen = query.length
        val minNeed = min(qLen, MIN_QUERY)
        val start = if (searchAll) 0 else max(0, anchor - BACKOFF_WINDOW)
        val end = if (searchAll) text.length - 1
        else min(text.length - 1, anchor + LOOKAHEAD_WINDOW)

        var best: MatchResult? = null
        for (i in start..end) {
            val remaining = text.length - i
            if (remaining < minNeed) continue
            val maxSeg = min(remaining, qLen + MAX_SCRIPT_SKIP)
            val segment = text.substring(i, i + maxSeg)
            val alignment = align(query, segment)
            if (alignment.matched < minNeed) continue

            val usedLen = alignment.usedLen
            // usedLen 同时包含识别的错漏与文稿被跳过的字，因此取分母较大者做惩罚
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
     * 例：query 有错字时 matched < qLen；文稿里被跳读若干字时 usedLen > qLen。
     */
    private fun align(query: String, segment: String): Alignment {
        val m = query.length
        val n = segment.length
        var prev = IntArray(n + 1)
        var curr = IntArray(n + 1)
        // 只需要最后一行 dp[m][j] 找出匹配数和最早结束位置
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

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = min(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    private data class Alignment(val matched: Int, val usedLen: Int)

    private data class MatchResult(val endIndex: Int, val score: Float)

    companion object {
        private const val QUERY_WINDOW = 12        // 识别文本尾部窗口大小
        private const val MIN_QUERY = 3            // 参与匹配的最短查询
        private const val BACKOFF_WINDOW = 24      // 当前位置附近允许向后搜索的字数
        private const val LOOKAHEAD_WINDOW = 80    // 向前搜索的字数（覆盖较快语速/短时延迟）
        private const val MAX_SCRIPT_SKIP = 16     // 单个窗口内允许跳过的文稿字数
        private const val MIN_SCORE = 0.5f         // 最低匹配置信度
        private const val BACKTRACK_SCORE = 0.8f   // 回退纠错所需置信度
        private const val BACKTRACK_MAX = 16       // 单次允许回退的最大字数
        private const val REANCHOR_MS = 1500L      // 停顿多久后允许全文重新锚定
        private const val SCORE_EPS = 0.0001f
    }
}
