package com.jinn.inputmethod

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 物理键盘按键映射（投屏 / 扩展坞 / 蓝牙键盘）：数字 1..0 选候选、`-` `=` 翻页、字母归一。
 *
 * [PhysicalKeyMap] 是纯函数，这里逐键钉住真值表；[JinnIme.onKeyDown] 的分发顺序由
 * `RecentFixesRegressionTest` 的源码守卫钉住。
 */
class HardwareKeyboardRoutingTest {

    @Test
    fun `数字行映射到候选序号_0 是第十个_小键盘同口径`() {
        assertEquals(1, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_1))
        assertEquals(9, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_9))
        assertEquals(10, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_0))
        assertEquals(5, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_NUMPAD_5))
        assertEquals(10, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_NUMPAD_0))
        assertNull(PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_A))
        assertNull(PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_MINUS))
    }

    @Test
    fun `减号等号左右翻页_成对的翻页键同义_其余键不翻页`() {
        assertEquals(-1, PhysicalKeyMap.pageDirection(KeyEvent.KEYCODE_MINUS))
        assertEquals(1, PhysicalKeyMap.pageDirection(KeyEvent.KEYCODE_EQUALS))
        assertEquals(-1, PhysicalKeyMap.pageDirection(KeyEvent.KEYCODE_PAGE_UP))
        assertEquals(1, PhysicalKeyMap.pageDirection(KeyEvent.KEYCODE_PAGE_DOWN))
        assertNull(PhysicalKeyMap.pageDirection(KeyEvent.KEYCODE_SPACE))
        assertNull(PhysicalKeyMap.pageDirection(KeyEvent.KEYCODE_1))
    }

    @Test
    fun `字母按实际布局取字符并归一为小写`() {
        // AZERTY：键位 KEYCODE_Q 上刻的是 A，unicodeChar 才是真值
        assertEquals('a', PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_Q, 'a'.code))
        assertEquals('a', PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_A, 'A'.code))
        assertEquals('z', PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_Z, 'z'.code))
    }

    @Test
    fun `注入器只给键码时按 A 到 Z 反推`() {
        assertEquals('a', PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_A, 0))
        assertEquals('m', PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_M, 0))
        assertEquals('z', PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_Z, 0))
    }

    @Test
    fun `候选热键按屏幕起点编号_翻页整页步进`() {
        // 1..0 的序号以「当前屏最左边那条」为 1，翻页后不能还按全表第 1 条算 —— 否则数字键
        // 选中的与眼睛看到的不一致；翻页按整屏宽步进且夹在两端，左右各按一次能回到原位。
        val source = TestSources.codeSource("PinyinKeyboardView.kt")
        val pick = TestSources.window(source, "internal fun pickVisibleCandidate", "private fun visibleCandidateStart")
        assertTrue(pick.contains("visibleCandidateStart() + n - 1"))
        val start = TestSources.window(source, "private fun visibleCandidateStart", "private fun candidateColumns")
        assertTrue(start.contains("if (column.left < scrollX) start += count else break"))
        val page = TestSources.window(source, "private fun pageHorizontalCandidates", "private fun pageExpandedCandidates")
        assertTrue(page.contains("(from + direction * page).coerceIn(0, maxCandidateScrollX())"))
        assertTrue(page.contains("renderNextCandidateBatch()"))
        assertTrue(page.contains("if (viewCandidateList.childCount == before) return true"))
        assertTrue(page.contains("scroll.fling(0)"))
    }

    @Test
    fun `标点数字与组合键不是字母`() {
        assertNull(PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_COMMA, ','.code))
        assertNull(PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_1, '1'.code))
        assertNull(PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_SPACE, ' '.code))
        // 非拉丁字母不进拼音串（拼音串只接受 ASCII 小写）
        assertNull(PhysicalKeyMap.letterOf(KeyEvent.KEYCODE_UNKNOWN, 'Ш'.code))
    }
}
