package com.termux.app.compose

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终端小键盘工具栏布局与滚动判定单元测试。
 * 验证在各种屏幕尺寸、显示缩放及自定义列数下，按键等分宽度与横向滚动的计算正确性，
 * 彻底防止小屏设备或多列键盘按键被截断且无法滚动的缺陷（Issue #ISSUE-001）。
 *
 * 按键栏已对齐官方 Termux：按键之间无间距、左右无内边距，整条栏等分铺满。
 */
class TerminalKeyboardToolbarTest {

    @Test
    fun testOfficialDefaultLayout_7Columns_fitsEvenly() {
        // 官方默认两行 7 键：360dp 手机每键 360 / 7 ≈ 51.43dp
        val result = TerminalKeyboardLayoutCalculator.calculate(360.dp, 7)
        assertFalse("Official 7-key layout must not scroll on a 360dp screen", result.needsScroll)
        assertEquals(360.dp / 7, result.keyWidth)
        assertEquals(360.dp, result.contentWidth)
    }

    @Test
    fun testNarrowPhoneWidth_7Columns_fitsEvenly() {
        // 320dp 紧凑型手机跑官方 7 键布局：320 / 7 ≈ 45.71dp，仍远高于 28dp 下限。
        val result = TerminalKeyboardLayoutCalculator.calculate(320.dp, 7)
        assertFalse("Official 7-key layout must not scroll on a 320dp screen", result.needsScroll)
        assertEquals(320.dp / 7, result.keyWidth)
        assertEquals(320.dp, result.contentWidth)
    }

    @Test
    fun testStandardPhoneWidth_12Columns_needsScroll() {
        // 360dp 手机自定义 12 列按键：
        // available = 360dp（无左右内边距）
        // gap = 0
        // fitWidth = 360 / 12 = 30dp >= 28dp
        // 宽度充足，等分铺满，无需滚动。
        val result = TerminalKeyboardLayoutCalculator.calculate(360.dp, 12)
        assertFalse("On 360dp screen with 12 keys, needsScroll must be false", result.needsScroll)
        assertEquals(30.dp, result.keyWidth)
        assertEquals(360.dp, result.contentWidth)
    }

    @Test
    fun testWidePhoneWidth_12Columns_fitsWithoutScroll() {
        // 411dp 手机（如 Pixel 系列）12 列按键：
        // available = 411dp，fitWidth = 411 / 12 = 34.25dp >= 28dp
        val result = TerminalKeyboardLayoutCalculator.calculate(411.dp, 12)
        assertFalse("On 411dp screen with 12 keys, needsScroll must be false", result.needsScroll)
        assertEquals(34.25.dp, result.keyWidth)
        assertEquals(411.dp, result.contentWidth)
    }

    @Test
    fun testSmallPhone_needsScroll() {
        // 320dp 紧凑型手机或开启大显示缩放：
        // fitWidth = 320 / 12 ≈ 26.67dp < 28dp，退回横向滚动。
        val result = TerminalKeyboardLayoutCalculator.calculate(320.dp, 12)
        assertTrue("On 320dp screen with 12 keys, needsScroll must be true", result.needsScroll)
        assertEquals(28.dp, result.keyWidth)
        assertEquals(336.dp, result.contentWidth)
    }

    @Test
    fun testFewColumns_fitsEvenly() {
        // 360dp 屏幕上自定义 6 列按键：fitWidth = 360 / 6 = 60dp
        val result = TerminalKeyboardLayoutCalculator.calculate(360.dp, 6)
        assertFalse("On 360dp screen with 6 keys, needsScroll must be false", result.needsScroll)
        assertEquals(60.dp, result.keyWidth)
        assertEquals(360.dp, result.contentWidth)
    }

    @Test
    fun testZeroColumns_gracefulHandling() {
        val result = TerminalKeyboardLayoutCalculator.calculate(360.dp, 0)
        assertFalse(result.needsScroll)
        assertEquals(360.dp, result.contentWidth)
    }
}
