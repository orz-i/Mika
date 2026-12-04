package com.wangzan101.mika.core.uistate

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模板缩放表的纯算术测试。[ScreenTemplate.scalesFor] 的输入是工作图宽（不是物理屏宽），
 * 口径错了模板会在小屏上被叠缩两次，这条测试就是钉住这个口径。
 */
class TemplateScreenTest {

    @Test
    fun explicitScalesWin() {
        assertEquals(listOf(0.5, 1.5), ScreenTemplate.scalesFor(720, 1080, listOf(0.5, 1.5)))
    }

    @Test
    fun noReferenceWidthAssumes1080() {
        val scales = ScreenTemplate.scalesFor(720, null, emptyList())

        assertEquals(5, scales.size)
        assertTrue(scales.toString(), abs(scales[2] - 720.0 / 1080.0) < 1e-9)
        assertTrue(scales.toString(), scales.first() < scales.last())
    }

    @Test
    fun referenceWidthShiftsTheWholeTable() {
        val wide = ScreenTemplate.scalesFor(720, 1440, emptyList())
        val narrow = ScreenTemplate.scalesFor(720, 720, emptyList())

        assertTrue("$wide", abs(wide[2] - 0.5) < 1e-9)
        assertTrue("$narrow", abs(narrow[2] - 1.0) < 1e-9)
        assertTrue("倍数应覆盖中间值附近", wide[2] < narrow[2])
    }

    @Test
    fun degenerateReferenceWidthDoesNotDivideByZero() {
        val scales = ScreenTemplate.scalesFor(720, 0, emptyList())

        assertEquals(5, scales.size)
        assertTrue(scales.toString(), scales.all { it.isFinite() && it > 0 })
    }
}
