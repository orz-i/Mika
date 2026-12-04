package com.wangzan101.mika.core.vision

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模板匹配的纯 JVM 测试：不走安卓、不解码 PNG，直接构造灰度图。
 *
 * 画面里放一个「按钮」，再套一层渐变、亮度偏移和确定性的噪点——真机截图从来不是同一张图，
 * 匹配要能扛住这些，才算可用。缩放的用例走的是插件包的常见情形：模板在 1080p 上截的，
 * 到另一块屏上按比例缩了 20%。
 */
class TemplateMatchTest {

    private fun gray(w: Int, h: Int, fn: (Int, Int) -> Int): GrayImage {
        val out = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) out[y * w + x] = fn(x, y).coerceIn(0, 255).toByte()
        return GrayImage(w, h, out)
    }

    /** 48×24 的「按钮」：深色边框、浅色底、中间一个十字形图标。 */
    private fun button(x: Int, y: Int): Int {
        if (x !in 0 until 48 || y !in 0 until 24) return 0
        return when {
            x < 2 || y < 2 || x >= 46 || y >= 22 -> 45
            (x in 18..22 && y in 6..17) || (y in 10..13 && x in 12..35) -> 35
            else -> 215
        }
    }

    private fun background(x: Int, y: Int): Int = 70 + (x * 3 + y * 5) % 40

    private fun noise(x: Int, y: Int): Int {
        var v = x * 374761393 + y * 668265263
        v = (v xor (v ushr 13)) * 1274126177
        return ((v xor (v ushr 16)) and 7) - 3
    }

    /** 把 [pattern] 以 [scale] 画到画面的 ([atX], [atY])。 */
    private fun draw(
        screen: (Int, Int) -> Int,
        atX: Int,
        atY: Int,
        patternW: Int,
        patternH: Int,
        scale: Double,
        pattern: (Int, Int) -> Int,
        brightness: Int,
    ): (Int, Int) -> Int {
        val w = (patternW * scale).toInt()
        val h = (patternH * scale).toInt()
        return { x, y ->
            if (x in atX until atX + w && y in atY until atY + h) {
                pattern((x - atX) * patternW / w, (y - atY) * patternH / h).plus(brightness)
            } else screen(x, y)
        }
    }

    @Test
    fun findsTheTemplateAndIgnoresBrightnessAndNoise() {
        val base: (Int, Int) -> Int = { x, y -> background(x, y) + noise(x, y) }
        val screen = gray(320, 560) { x, y -> draw(base, 130, 300, 48, 24, 1.0, ::button, 18)(x, y) }
        val template = gray(48, 24) { x, y -> button(x, y) }

        val hits = TemplateMatcher.find(screen, template, TemplateOptions(threshold = 0.8, scales = listOf(1.0)))

        assertEquals("应该只有一个位置像按钮", 1, hits.size)
        val hit = hits.single()
        assertTrue("分数 ${hit.score}", hit.score > 0.9)
        assertTrue("落点 ${hit.centerX},${hit.centerY}", abs(hit.centerX - 154) <= 3 && abs(hit.centerY - 312) <= 3)
    }

    @Test
    fun findsTheSameButtonAtAnotherScale() {
        val base: (Int, Int) -> Int = { x, y -> background(x, y) + noise(x, y) }
        val screen = gray(320, 560) { x, y -> draw(base, 90, 420, 48, 24, 0.8, ::button, 0)(x, y) }
        val template = gray(48, 24) { x, y -> button(x, y) }

        val hits = TemplateMatcher.find(
            screen, template,
            TemplateOptions(threshold = 0.8, scales = listOf(0.74, 0.8, 0.86)),
        )

        assertEquals(hits.toString(), 1, hits.size)
        val hit = hits.single()
        assertTrue("分数 ${hit.score}", hit.score > 0.85)
        assertTrue("落点 ${hit.centerX},${hit.centerY}", abs(hit.centerX - 109) <= 4 && abs(hit.centerY - 430) <= 4)
        assertTrue("倍数 ${hit.scale}", abs(hit.scale - 0.8) < 0.01)
    }

    @Test
    fun returnsNothingWhenThePatternIsNotThere() {
        val screen = gray(320, 560) { x, y -> background(x, y) + noise(x, y) }
        val template = gray(48, 24) { x, y -> button(x, y) }

        val hits = TemplateMatcher.find(screen, template, TemplateOptions(threshold = 0.9, scales = listOf(1.0)))

        assertTrue(hits.toString(), hits.isEmpty())
    }

    @Test
    fun regionSkipsWhatIsOutsideIt() {
        val base: (Int, Int) -> Int = { x, y -> background(x, y) + noise(x, y) }
        val withTop = draw(base, 60, 40, 48, 24, 1.0, ::button, 0)
        val screen = gray(320, 560) { x, y -> draw(withTop, 60, 460, 48, 24, 1.0, ::button, 0)(x, y) }
        val template = gray(48, 24) { x, y -> button(x, y) }

        val bottom = TemplateMatcher.find(
            screen, template,
            TemplateOptions(threshold = 0.8, scales = listOf(1.0), regionTop = 0.6, regionBottom = 1.0),
        )

        assertEquals(bottom.toString(), 1, bottom.size)
        assertTrue("落点 ${bottom.single().centerY}", bottom.single().centerY > 400)
    }

    @Test
    fun keepsTwoSeparateMatches() {
        val base: (Int, Int) -> Int = { x, y -> background(x, y) + noise(x, y) }
        val first = draw(base, 30, 100, 48, 24, 1.0, ::button, 0)
        val screen = gray(320, 560) { x, y -> draw(first, 200, 420, 48, 24, 1.0, ::button, 0)(x, y) }
        val template = gray(48, 24) { x, y -> button(x, y) }

        val hits = TemplateMatcher.find(
            screen, template,
            TemplateOptions(threshold = 0.8, scales = listOf(1.0), maxResults = 4),
        )

        assertEquals(hits.toString(), 2, hits.size)
        assertTrue(hits[0].centerX != hits[1].centerX)
    }
}
