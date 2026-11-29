package com.jinn.inputmethod

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 2026-11-28 审查修复的回归用例（键盘侧）。
 *
 *  1. 双拼消费：全拼重切会把两个双拼音节并成一个（ti+an → tian），按「音节数 × 2」删键会少删；
 *     改按 [Shuangpin.toQuanpin] 的两键分组把全拼消费量换回按键数（[Shuangpin.keysForQuanpinChars]）。
 *  2. 模糊音单字消费：首音节的变体须先于后续音节的精确匹配（与 2026-11-22 起的展示序一致）。
 *  3. 数字行 / 预览键（PinyinKey 默认触摸路径）抬手须仍在键内才算点击。
 *  4. 候选纵向层拦截须过 touchSlop，且父类拦截簿记照跑。
 *  5. 搜索态长按转大写须进搜索框；收起键盘时撤掉待触发的长按。
 *
 * 引擎用例走 [PinyinEngine.loadFromTexts] 注入小表（不依赖资产）。
 */
class ReviewFixKeyboardTest {

    @Before
    fun setUp() {
        PinyinEngine.resetForTest()
    }

    @After
    fun tearDown() {
        PinyinEngine.setFuzzyMask(FuzzyPinyin.NONE)
        PinyinEngine.resetForTest()
        UserFrequency.resetForTest()
    }

    // ── 1. 双拼按键换算 ─────────────────────────────

    private val zr = ShuangpinScheme.ZIRANMA

    @Test
    fun 双拼两音节并成一个全拼音节时按键按分组换算() {
        // tiajde = ti + an + de → tiande；选「提案」消费全拼 4 字符 = ti(2) + aj(2) 共 4 键
        assertEquals("tiande", Shuangpin.toQuanpin("tiajde", zr))
        assertEquals(4, Shuangpin.keysForQuanpinChars("tiajde", zr, 4))
        // 其它并音：xi+an、qi+e、ji+ang
        assertEquals(4, Shuangpin.keysForQuanpinChars("xiajde", zr, 4))
        assertEquals(4, Shuangpin.keysForQuanpinChars("qieede", zr, 3))
        assertEquals(4, Shuangpin.keysForQuanpinChars("jiahde", zr, 5))
    }

    @Test
    fun 双拼常规音节与全量消费() {
        assertEquals(2, Shuangpin.keysForQuanpinChars("vsgo", zr, 5))   // zhong | guo
        assertEquals(4, Shuangpin.keysForQuanpinChars("vsgo", zr, 8))
        assertEquals(2, Shuangpin.keysForQuanpinChars("tiajde", zr, 2))
        assertEquals(6, Shuangpin.keysForQuanpinChars("tiajde", zr, 6))
        assertEquals(0, Shuangpin.keysForQuanpinChars("tiajde", zr, 0))
        // 超量不越界
        assertEquals(6, Shuangpin.keysForQuanpinChars("tiajde", zr, 99))
    }

    @Test
    fun 双拼边界落在一段中间时向上取整到段尾() {
        // fh = fang；重切成 fan|ge 时消费 3 落在 fang 中间 ⇒ 吃满这一段（2 键），绝不能 0 键前进
        assertEquals("fange", Shuangpin.toQuanpin("fhee", zr))
        assertEquals(2, Shuangpin.keysForQuanpinChars("fhee", zr, 3))
        assertEquals(2, Shuangpin.keysForQuanpinChars("fhee", zr, 1))
    }

    @Test
    fun 双拼末尾单键与坏码按单键计() {
        // 末尾单键 v = zh（2 个全拼字符、1 个键）
        assertEquals("nihaozh", Shuangpin.toQuanpin("nihkv", zr))
        assertEquals(4, Shuangpin.keysForQuanpinChars("nihkv", zr, 5))
        assertEquals(5, Shuangpin.keysForQuanpinChars("nihkv", zr, 7))
        // 坏码 bb：只丢一键、游标前进（与 toQuanpin 同口径）
        assertEquals("nibb", Shuangpin.toQuanpin("nibb", zr))
        assertEquals(3, Shuangpin.keysForQuanpinChars("nibb", zr, 3))
    }

    @Test
    fun 双拼分号码与单独非字母键() {
        val sg = ShuangpinScheme.SOGOU
        // 搜狗 b; = bing（分号在码里）
        assertEquals(2, Shuangpin.keysForQuanpinChars("b;de", sg, 4))
        // 单独的分号键在查询串里长 0：消费路过时一并吃掉，不让它卡住游标
        assertEquals("nihao", Shuangpin.toQuanpin(";nihk", sg))
        assertEquals(3, Shuangpin.keysForQuanpinChars(";nihk", sg, 2))
    }

    @Test
    fun 全拼方案按字符数换算() {
        assertEquals(4, Shuangpin.keysForQuanpinChars("tiande", ShuangpinScheme.QUANPIN, 4))
        assertEquals(6, Shuangpin.keysForQuanpinChars("tiande", ShuangpinScheme.QUANPIN, 9))
    }

    @Test
    fun 自然码选提案后残码只剩de() {
        PinyinEngine.loadFromTexts(
            chars = "ti\t提\nan\t案\ntian\t天\nde\t的",
            phrases = "tian\t提案",
            syllables = "ti\nan\ntian\nde",
        )
        val composing = StringBuilder("tiajde")
        val full = Shuangpin.toQuanpin(composing.toString(), zr)
        val used = PinyinEngine.consumption(full, "提案")
        assertEquals("「提案」只消费 tian", 4, used.quanpinChars)
        composing.delete(0, Shuangpin.keysForQuanpinChars(composing.toString(), zr, used.quanpinChars))
        assertEquals("残码必须是 de（旧算法剩 ajde）", "de", composing.toString())
        assertEquals("de", Shuangpin.toQuanpin(composing.toString(), zr))
    }

    @Test
    fun 消费换算接入生产路径() {
        val body = TestSources.blockAfter(
            TestSources.codeSource("PinyinKeyboardView.kt"), "private fun consumePinyin(",
        )
        assertTrue("双拼删键必须走分组换算", "Shuangpin.keysForQuanpinChars(" in body)
        assertFalse("不得退回「音节数 × 2」", "consumption.syllables * 2" in body)
    }

    // ── 2. 模糊音单字消费 ───────────────────────────

    private fun loadZang() {
        PinyinEngine.loadFromTexts(
            chars = "zang\t脏,藏\nzhang\t张,章",
            phrases = "",
            syllables = "zang\nzhang",
        )
    }

    @Test
    fun 首音节变体字先于后续音节精确匹配() {
        loadZang()
        PinyinEngine.setFuzzyMask(FuzzyPinyin.Z_ZH)
        // 展示侧：zangzhang 只出首音节单字，「张」来自首音节 zang 的变体 zhang
        assertTrue(PinyinEngine.query("zangzhang").candidates.contains("张"))
        assertEquals(
            "点到的「张」来自首音节变体，只消费 zang，残码 zhang 保留",
            PinyinEngine.Consumption(quanpinChars = 4, syllables = 1),
            PinyinEngine.consumption("zangzhang", "张"),
        )
        // 精确字照旧
        assertEquals(
            PinyinEngine.Consumption(quanpinChars = 4, syllables = 1),
            PinyinEngine.consumption("zangzhang", "脏"),
        )
    }

    @Test
    fun 模糊音关闭时消费与旧序一致() {
        loadZang()
        // 无模糊音：「张」只在第 2 音节精确命中 ⇒ (9,2)，与修复前逐字节一致
        assertEquals(
            PinyinEngine.Consumption(quanpinChars = 9, syllables = 2),
            PinyinEngine.consumption("zangzhang", "张"),
        )
    }

    // ── 3. PinyinKey 抬手命中 ───────────────────────

    @Test
    fun 键内抬手判定() {
        val slop = 8f
        // 本视图坐标：键 100×60
        assertTrue(isInsideKeyBounds(50f, 30f, 0, 0, 100, 60, slop))
        assertTrue("贴边抖动在 slop 内仍算点击", isInsideKeyBounds(-5f, 63f, 0, 0, 100, 60, slop))
        assertFalse("滑出键外松手不算点击", isInsideKeyBounds(150f, 30f, 0, 0, 100, 60, slop))
        assertFalse(isInsideKeyBounds(50f, -40f, 0, 0, 100, 60, slop))
    }

    @Test
    fun PinyinKey抬手前必须判命中() {
        val body = TestSources.blockAfter(
            TestSources.codeSource("PinyinKey.kt"), "override fun onTouchEvent(event: MotionEvent)",
        )
        val all = Regex("performClick\\(\\)").findAll(body).count()
        val guarded = Regex("if \\(touchInside\\(event\\)\\) performClick\\(\\)").findAll(body).count()
        assertTrue("onTouchEvent 里必须有点击", all >= 1)
        assertEquals("每处 performClick 都必须先判抬手点仍在键内", all, guarded)
    }

    // ── 4. 候选纵向层拦截 ──────────────────────────

    @Test
    fun 候选纵向拦截须过touchSlop且跑父类簿记() {
        val body = TestSources.blockAfter(
            TestSources.codeSource("CandidateRowsScrollView.kt"), "override fun onInterceptTouchEvent(",
        )
        assertTrue("必须调父类拦截（mActivePointerId 等簿记）", "super.onInterceptTouchEvent(ev)" in body)
        assertTrue("纵向位移必须过 touchSlop", "dy > touchSlop" in body)
        assertTrue("纵向仍须占主导（横向归内层）", "dy > dx" in body)
    }

    // ── 5. 长按转大写 ──────────────────────────────

    @Test
    fun 搜索态长按大写进搜索框() {
        val body = TestSources.blockAfter(
            TestSources.codeSource("PinyinKeyboardView.kt"), "private fun handleKeyTouch(",
        )
        val runnable = TestSources.blockAfter(body, "val runnable = Runnable")
        assertTrue("长按落地必须先判搜索态", "isPanelSearch()" in runnable)
        assertTrue("搜索态进搜索框", "searchPanel?.appendSearch(upper)" in runnable)
    }

    @Test
    fun 收起键盘撤掉待触发长按() {
        val body = TestSources.blockAfter(
            TestSources.codeSource("PinyinKeyboardView.kt"), "fun stopBackspaceRepeat()",
        )
        assertTrue("JinnIme 收起键盘只调 stopBackspaceRepeat，长按必须在这里一起撤", "cancelAllLongPresses()" in body)
    }
}
