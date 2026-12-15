package com.wangzan101.mika.core.cap.phone

import com.agent.use.flow.FlowHit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 屏上文字（OCR 整行）对上词表的规矩。
 *
 * 这几例不是凭空写的，全部来自 2026-12-11 起点福利中心的真机回执：
 * 锚点 4 个字永远查不到（整行 11 字被长度闸挡）、3 字的「知道了」被 8 字的
 * 「听一分钟就知道了」抓走。这两条以前只有真机才知道，现在钉在这里。
 */
class TextLineHitsTest {
    private fun line(text: String, y: Int) = FlowHit(name = text, center = 500 to y, fromText = true)

    @Test
    fun sevenCharAnchorPassesTheLengthGate() {
        // 真机整行「完成3个广告任务得奖励」11 字，锚点「广告任务得奖励」7 字 → 11 ≤ 15
        val hits = textLineHits(
            listOf(line("完成3个广告任务得奖励", 400)),
            listOf("广告任务得奖励"),
        )
        assertEquals(listOf("完成3个广告任务得奖励"), hits.map { it.name })
    }

    @Test
    fun fourCharAnchorIsBlockedByTheSameLine() {
        // 同一个锚点收窄成 4 字「广告任务」→ 11 > 9，永远查不到。这是 §8.15 报 ad_not_shown 的根因。
        val hits = textLineHits(
            listOf(line("完成3个广告任务得奖励", 400)),
            listOf("广告任务"),
        )
        assertTrue(hits.isEmpty())
    }

    @Test
    fun threeCharButtonDoesNotSwallowALongSentence() {
        // 「听到了解一下」这类素材文案，不该被 3 字的「知道了」抓走（v42 实测点掉五圈）
        val hits = textLineHits(
            listOf(line("听一分钟就知道了", 700)),
            listOf("知道了"),
        )
        assertTrue(hits.isEmpty())
    }

    @Test
    fun oneOrTwoCharKeysNeverFallBackToContains() {
        // 底栏「我」查询会把整段书评撒回来，所以 1–2 字的词只认整行相等
        val hits = textLineHits(
            listOf(line("我的全订收藏", 300), line("我", 980)),
            listOf("我"),
        )
        assertEquals(listOf("我"), hits.map { it.name })
    }

    @Test
    fun anchorLookupSkipsTheLengthGate() {
        // 2026-12-12 真机：任务行整行是「再完成3个广告任务得10点章节卡」20 个字。
        // 当锚点查（`anchor = true`）时不做长度闸，4 字的「广告任务」也能取到这行的坐标；
        // 当目标查时同样一行会被挡住——这正是两者的区别。
        val line = line("再完成3个广告任务得10点章节卡 @", 620)
        assertEquals(
            listOf(line.name),
            textLineHits(listOf(line), listOf("广告任务"), lengthGate = false).map { it.name },
        )
        assertTrue(textLineHits(listOf(line), listOf("广告任务")).isEmpty())
    }

    @Test
    fun exactLineWinsAndStopsTheFallback() {
        // 整行恰好是某个词时只留精确的，不再带回「带后缀」的行
        val hits = textLineHits(
            listOf(line("去完成", 408), line("去完成领奖励", 700)),
            listOf("去完成"),
        )
        assertEquals(listOf("去完成"), hits.map { it.name })
    }

    @Test
    fun emptyKeysKeepEveryLine() {
        val all = listOf(line("去完成", 408), line("限时福利", 800))
        assertEquals(all, textLineHits(all, emptyList()))
    }
}
