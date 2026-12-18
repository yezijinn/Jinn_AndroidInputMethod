package com.jinn.inputmethod

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 物理键盘按键映射（投屏 / 扩展坞 / 蓝牙键盘）：数字 1..0 选候选、`-` `=` 翻页、字母归一、
 * 标准 108 键位标点（中文 / 英文）与小键盘数字 / 导航。
 *
 * [PhysicalKeyMap] 是纯函数，这里逐键钉住真值表；[JinnIme.onKeyDown] 的分发顺序由
 * `RecentFixesRegressionTest` 的源码守卫钉住。
 */
class HardwareKeyboardRoutingTest {

    @Test
    fun `主数字行映射到候选序号_0 是第十个_小键盘不参与`() {
        assertEquals(1, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_1))
        assertEquals(9, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_9))
        assertEquals(10, PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_0))
        assertNull(PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_NUMPAD_5))
        assertNull(PhysicalKeyMap.candidateIndex(KeyEvent.KEYCODE_NUMPAD_0))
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
    fun `Shift 主数字与减等号输出标准符号`() {
        assertEquals('!', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_1))
        assertEquals('@', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_2))
        assertEquals('#', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_3))
        assertEquals('$', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_4))
        assertEquals('%', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_5))
        assertEquals('^', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_6))
        assertEquals('&', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_7))
        assertEquals('*', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_8))
        assertEquals('(', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_9))
        assertEquals(')', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_0))
        assertEquals('_', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_MINUS))
        assertEquals('+', PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_EQUALS))
        assertNull(PhysicalKeyMap.shiftedSymbol(KeyEvent.KEYCODE_A))
    }

    @Test
    fun `108 键位标点_中文模式未 Shift 与 Shift 真值表`() {
        fun cn(code: Int, shifted: Boolean, left: Boolean = true) =
            PhysicalKeyMap.punctuationOf(code, shifted, english = false, singleQuoteLeft = left, doubleQuoteLeft = left)

        assertEquals('【', cn(KeyEvent.KEYCODE_LEFT_BRACKET, false))
        assertEquals('】', cn(KeyEvent.KEYCODE_RIGHT_BRACKET, false))
        assertEquals('、', cn(KeyEvent.KEYCODE_BACKSLASH, false))
        assertEquals('；', cn(KeyEvent.KEYCODE_SEMICOLON, false))
        assertEquals('‘', cn(KeyEvent.KEYCODE_APOSTROPHE, false, left = true))
        assertEquals('’', cn(KeyEvent.KEYCODE_APOSTROPHE, false, left = false))
        assertEquals('，', cn(KeyEvent.KEYCODE_COMMA, false))
        assertEquals('。', cn(KeyEvent.KEYCODE_PERIOD, false))
        assertEquals('、', cn(KeyEvent.KEYCODE_SLASH, false))
        assertEquals('{', cn(KeyEvent.KEYCODE_LEFT_BRACKET, true))
        assertEquals('}', cn(KeyEvent.KEYCODE_RIGHT_BRACKET, true))
        assertEquals('|', cn(KeyEvent.KEYCODE_BACKSLASH, true))
        assertEquals('：', cn(KeyEvent.KEYCODE_SEMICOLON, true))
        assertEquals('“', cn(KeyEvent.KEYCODE_APOSTROPHE, true, left = true))
        assertEquals('”', cn(KeyEvent.KEYCODE_APOSTROPHE, true, left = false))
        assertEquals('《', cn(KeyEvent.KEYCODE_COMMA, true))
        assertEquals('》', cn(KeyEvent.KEYCODE_PERIOD, true))
        assertEquals('？', cn(KeyEvent.KEYCODE_SLASH, true))
        assertNull(cn(KeyEvent.KEYCODE_A, false))
    }

    @Test
    fun `108 键位标点_英文模式未 Shift 与 Shift 真值表`() {
        fun en(code: Int, shifted: Boolean) =
            PhysicalKeyMap.punctuationOf(code, shifted, english = true)

        assertEquals('[', en(KeyEvent.KEYCODE_LEFT_BRACKET, false))
        assertEquals(']', en(KeyEvent.KEYCODE_RIGHT_BRACKET, false))
        assertEquals('\\', en(KeyEvent.KEYCODE_BACKSLASH, false))
        assertEquals(';', en(KeyEvent.KEYCODE_SEMICOLON, false))
        assertEquals('\'', en(KeyEvent.KEYCODE_APOSTROPHE, false))
        assertEquals(',', en(KeyEvent.KEYCODE_COMMA, false))
        assertEquals('.', en(KeyEvent.KEYCODE_PERIOD, false))
        assertEquals('/', en(KeyEvent.KEYCODE_SLASH, false))
        assertEquals('{', en(KeyEvent.KEYCODE_LEFT_BRACKET, true))
        assertEquals('}', en(KeyEvent.KEYCODE_RIGHT_BRACKET, true))
        assertEquals('|', en(KeyEvent.KEYCODE_BACKSLASH, true))
        assertEquals(':', en(KeyEvent.KEYCODE_SEMICOLON, true))
        assertEquals('"', en(KeyEvent.KEYCODE_APOSTROPHE, true))
        assertEquals('<', en(KeyEvent.KEYCODE_COMMA, true))
        assertEquals('>', en(KeyEvent.KEYCODE_PERIOD, true))
        assertEquals('?', en(KeyEvent.KEYCODE_SLASH, true))
        assertNull(en(KeyEvent.KEYCODE_A, false))
    }

    @Test
    fun `小键盘标准数字与符号_NumLock 关闭走导航`() {
        assertEquals("0", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_0, numLockOn = true))
        assertEquals("5", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_5, numLockOn = true))
        assertEquals("9", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_9, numLockOn = true))
        assertEquals(".", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_DOT, numLockOn = true))
        assertEquals("+", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_ADD, numLockOn = true))
        assertEquals("-", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, numLockOn = true))
        assertEquals("*", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, numLockOn = true))
        assertEquals("/", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_DIVIDE, numLockOn = true))
        assertNull(PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_5, numLockOn = false))
        assertNull(PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_DOT, numLockOn = false))
        assertEquals("+", PhysicalKeyMap.numpadText(KeyEvent.KEYCODE_NUMPAD_ADD, numLockOn = false))
        assertNull(PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_5))
        assertEquals(KeyEvent.KEYCODE_INSERT, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_0))
        assertEquals(KeyEvent.KEYCODE_MOVE_END, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_1))
        assertEquals(KeyEvent.KEYCODE_DPAD_DOWN, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_2))
        assertEquals(KeyEvent.KEYCODE_PAGE_DOWN, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_3))
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_4))
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_6))
        assertEquals(KeyEvent.KEYCODE_MOVE_HOME, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_7))
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_8))
        assertEquals(KeyEvent.KEYCODE_PAGE_UP, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_9))
        assertEquals(KeyEvent.KEYCODE_FORWARD_DEL, PhysicalKeyMap.numpadNavKey(KeyEvent.KEYCODE_NUMPAD_DOT))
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

    @Test
    fun `按键配对_重叠按下先抬 A 再抬 B 都命中`() {
        val tracker = HardwareKeyTracker()
        tracker.onConsumedDown(KeyEvent.KEYCODE_A)
        tracker.onConsumedDown(KeyEvent.KEYCODE_B)
        assertEquals(2, tracker.size)
        assertTrue("先抬 A 必须命中", tracker.onKeyUp(KeyEvent.KEYCODE_A))
        assertEquals(1, tracker.size)
        assertTrue("再抬 B 必须命中", tracker.onKeyUp(KeyEvent.KEYCODE_B))
        assertTrue("全部抬起后为空", tracker.isEmpty())
    }

    @Test
    fun `按键配对_重复按下只配对一次抬起`() {
        val tracker = HardwareKeyTracker()
        // 长按会连发 DOWN：集合按 keyCode 去重，只配最后一次 UP，不能按计数泄漏
        tracker.onConsumedDown(KeyEvent.KEYCODE_A)
        tracker.onConsumedDown(KeyEvent.KEYCODE_A)
        assertEquals(1, tracker.size)
        assertTrue("首次抬起命中", tracker.onKeyUp(KeyEvent.KEYCODE_A))
        assertTrue("重复的 UP 不再命中", !tracker.onKeyUp(KeyEvent.KEYCODE_A))
    }

    @Test
    fun `按键配对_未登记的抬起不命中`() {
        val tracker = HardwareKeyTracker()
        assertTrue("空表 UP 不命中", !tracker.onKeyUp(KeyEvent.KEYCODE_A))
        tracker.onConsumedDown(KeyEvent.KEYCODE_A)
        assertTrue("别的键 UP 不命中", !tracker.onKeyUp(KeyEvent.KEYCODE_B))
        assertTrue("原键仍在表内", tracker.onKeyUp(KeyEvent.KEYCODE_A))
    }

    @Test
    fun `按键配对_清空后旧键抬起不命中且新键正常`() {
        val tracker = HardwareKeyTracker()
        tracker.onConsumedDown(KeyEvent.KEYCODE_A)
        tracker.clear()
        assertTrue("清空后旧键 UP 必须不命中", !tracker.onKeyUp(KeyEvent.KEYCODE_A))
        tracker.onConsumedDown(KeyEvent.KEYCODE_B)
        assertTrue("清空后新登记的键仍可配对", tracker.onKeyUp(KeyEvent.KEYCODE_B))
    }

    @Test
    fun `Shift空格切硬件中英_普通空格语义不变`() {
        val ime = TestSources.codeSource("JinnIme.kt")
        // ① Space 分支：Shift 走翻转函数，普通空格仍只按内核空格语义
        val spaceBranch = TestSources.blockAfter(ime, "KeyEvent.KEYCODE_SPACE -> {")
        assertTrue("Shift+Space 必须走中英翻转", "if (event.isShiftPressed) toggleHardwareEnglish()" in spaceBranch)
        assertTrue("普通空格必须仍按内核空格", "else applyHardwareResult(hwCore.space())" in spaceBranch)
        // ② 翻转函数：残留拼音按空格结算（首候选），不是 enter 原样落字
        val toggle = TestSources.blockAfter(ime, "private fun toggleHardwareEnglish()")
        assertTrue("翻转前须按空格结算未上屏串", "applyHardwareResult(hwCore.space())" in toggle)
        assertTrue("结算不能用 enter 原样落字", "hwCore.enter()" !in toggle)
        assertTrue("覆盖值取当前生效英文态取反", "hwEnglishOverride = !current" in toggle)
        assertTrue("翻转后须重配内核", "configureHardwareCore()" in toggle)
        assertTrue("翻转后须刷新候选条", "updateHardwareCandidates()" in toggle)
        // ③ 只动会话字段，不得写偏好
        assertTrue("不得污染软键盘偏好", "prefs.keyboardEnglish =" !in toggle)
    }
}
