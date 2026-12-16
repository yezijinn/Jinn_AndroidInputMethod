package com.jinn.inputmethod

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [HardwareInputCore] 纯 JVM 单测。
 *
 * 硬件键盘接管路径的拼音内核：不依赖完整输入面板是否创建 / 测量（TIM / QQ / 桌面），
 * 覆盖字母进串、候选查询、数字选词、纯逻辑翻页、退格、空格、回车原样上屏、
 * 标点 / 引号交替、英文大写、双拼、显隐条件与会话清空。
 */
class HardwareInputCoreTest {

    private fun core(
        english: Boolean = false,
        shuangpin: Boolean = false,
        suppressLearning: Boolean = true,
    ): HardwareInputCore {
        val c = HardwareInputCore()
        c.configure(
            HardwareInputCore.Config(
                shuangpin = shuangpin,
                scheme = ShuangpinScheme.ZIRANMA,
                english = english,
                suppressLearning = suppressLearning,
                userPhrases = false,
            )
        )
        return c
    }

    @Before
    fun setUp() {
        UserFrequency.resetForTest()
        UserFrequency.loadForTest(true)
        val chars = """
            ni	你,尼,泥,呢,逆,妮,倪,霓,伱,沵,祢,狔,抳,岷,洣
            hao	好,号,浩
            ma	吗,妈,麻
            zhong	中,种
            guo	国,过
            jue	觉,绝
            ce	策,测
            you	有,友
            xue	学,雪
        """.trimIndent()
        val phrases = """
            nihao	你好
            nihaoma	你好吗
            zhongguo	中国
            juece	决策
        """.trimIndent()
        val syllables = """
            ni
            hao
            ma
            zhong
            guo
            jue
            ce
            you
            xue
        """.trimIndent()
        PinyinEngine.loadFromTexts(chars, phrases, syllables)
    }

    // ── 字母 / 候选 / 显隐 ──

    @Test
    fun 字母进串才显示候选_空拼音无候选() {
        val c = core()
        assertFalse(c.hasComposing())
        assertTrue(c.candidates().isEmpty())
        assertTrue(c.visibleCandidates().isEmpty())

        c.typeLetter('n', false)
        c.typeLetter('i', false)
        assertTrue(c.hasComposing())
        assertEquals("ni", c.rawText())
        assertEquals("ni", c.composingHint())
        assertTrue("有拼音应有候选", c.candidates().isNotEmpty())

        val cleared = c.clear()
        assertTrue(cleared.hide)
        assertFalse(c.hasComposing())
    }

    @Test
    fun 数字选词_1对应首候选_写完隐藏() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val first = c.candidates().first()
        val r = c.candidate(1)
        assertEquals(first, r.commit)
        assertTrue(r.hide)
        assertFalse("ni 单节全消费后应无 composing", c.hasComposing())
    }

    @Test
    fun 数字选词_0对应第10候选_越界不动作() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        assertTrue("ni 候选应超过 10 条以测 0 键", c.candidates().size >= 10)
        val tenth = c.candidates()[9]
        assertEquals(tenth, c.candidate(10).commit)
        // 越界：无 composing 时数字键无动作
        val c2 = core()
        assertNull(c2.candidate(5).commit)
    }

    @Test
    fun 退格删末字_删空后发DEL() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        assertEquals("ni", c.rawText())
        c.backspace()
        assertEquals("n", c.rawText())
        c.backspace()
        assertFalse(c.hasComposing())
        val last = c.backspace()
        assertEquals(KeyEvent.KEYCODE_DEL, last.navKey)
        assertTrue(last.hide)
    }

    // ── 翻页 ──

    @Test
    fun 翻页仅逻辑步进_不污染拼音串() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val rawBefore = c.rawText()
        val total = c.pageCount()
        assertTrue("需多页才测得出翻页", total >= 2)
        assertEquals(0, c.currentPage())
        val first0 = c.visibleCandidates()
        val next = c.page(1)
        assertTrue(next.composingChanged)
        assertEquals(rawBefore, c.rawText())
        assertEquals(1, c.currentPage())
        assertTrue("下一页候选应不同", c.visibleCandidates() != first0)
        // 夹在末页
        repeat(20) { c.page(1) }
        assertEquals(total - 1, c.currentPage())
        // 回退到首页
        repeat(20) { c.page(-1) }
        assertEquals(0, c.currentPage())
    }

    @Test
    fun 无候选时翻页无动作() {
        val c = core()
        val r = c.page(1)
        assertNull(r.commit)
        assertFalse(r.composingChanged)
    }

    // ── 空格 / 回车 ──

    @Test
    fun 空格取首候选_无拼音上空格() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val first = c.candidates().first()
        assertEquals(first, c.space().commit)
        assertFalse(c.hasComposing())
        // 无拼音：直接上空格
        assertEquals(" ", c.space().commit)
    }

    @Test
    fun 回车_有拼音原样上屏_无拼音发ENTER() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val r = c.enter()
        assertEquals("ni", r.rawCommit)
        assertNull(r.commit)
        assertTrue(r.hide)
        assertFalse(c.hasComposing())
        // 无 composing：发编辑器导航键
        assertEquals(KeyEvent.KEYCODE_ENTER, c.enter().navKey)
    }

    @Test
    fun 双拼回车原样上屏按键串不转全拼() {
        val c = core(shuangpin = true)
        // 自然码：b=声母，压几种按键，回车应原样输出按键串
        c.typeLetter('b', false)
        c.typeLetter('v', false)
        assertEquals("bv", c.enter().rawCommit)
    }

    // ── 标点 / 引号交替 ──

    @Test
    fun 标点_中文有拼音先上首候选再接标点() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val first = c.candidates().first()
        val r = c.punctuation(KeyEvent.KEYCODE_COMMA, false)!!
        assertEquals(first + "，", r.commit)
        assertTrue(r.hide)
        assertFalse(c.hasComposing())
    }

    @Test
    fun 标点_无拼音直接上标点_引号左右交替() {
        val c = core()
        assertEquals("。", c.punctuation(KeyEvent.KEYCODE_PERIOD, false)!!.commit)
        // 单引号左右交替
        assertEquals("‘", c.punctuation(KeyEvent.KEYCODE_APOSTROPHE, false)!!.commit)
        assertEquals("’", c.punctuation(KeyEvent.KEYCODE_APOSTROPHE, false)!!.commit)
    }

    @Test
    fun 标点_英文模式出ASCII() {
        val c = core(english = true)
        assertEquals(".", c.punctuation(KeyEvent.KEYCODE_PERIOD, false)!!.commit)
        assertEquals("<", c.punctuation(KeyEvent.KEYCODE_COMMA, true)!!.commit)
        assertNull(c.punctuation(KeyEvent.KEYCODE_A, false))
    }

    // ── 英文 / 大写 ──

    @Test
    fun 英文模式字母直出_Shift出大写_无拼音候选() {
        val c = core(english = true)
        val lower = c.typeLetter('a', false)
        assertEquals("a", lower.commit)
        assertTrue(lower.hide)
        val upper = c.typeLetter('b', true)
        assertEquals("B", upper.commit)
        assertFalse(c.hasComposing())
        assertTrue(c.candidates().isEmpty())
    }

    @Test
    fun 中文模式Shift只收小写字母不进大写() {
        val c = core()
        c.typeLetter('N', true)
        assertEquals("n", c.rawText())
    }

    // ── 双拼查询 ──

    @Test
    fun 双拼_按键串转全拼查候选() {
        val c = core(shuangpin = true)
        // 自然码 jue = j(声) + v(韵)? 只要证明双拼路径能出候选即可
        c.typeLetter('j', false)
        c.typeLetter('v', false)
        assertEquals("jv", c.rawText())
        assertTrue("双拼应能查询出候选", c.candidates().isNotEmpty())
    }

    // ── 显隐条件 / 文本直出结算 ──

    @Test
    fun 无拼音时不显示预测候选_空格只上空格() {
        val c = core()
        assertTrue(c.candidates().isEmpty())
        assertEquals(" ", c.space().commit)
        // 选中一个词之后也没有隐藏联想候选：再按空格仍只出空格
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val first = c.space().commit
        assertTrue(first!!.isNotEmpty())
        assertFalse(c.hasComposing())
        assertTrue(c.candidates().isEmpty())
        assertEquals(" ", c.space().commit)
    }

    @Test
    fun 文本直出先结算首候选_不残留拼音() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val first = c.candidates().first()
        val r = c.text("5")
        assertEquals(first + "5", r.commit)
        assertTrue(r.hide)
        assertFalse(c.hasComposing())
        assertTrue(c.candidates().isEmpty())
    }

    @Test
    fun 标点结算首候选后残留拼音整串清空() {
        val c = core()
        // nihaox：首候选只能吃掉前缀音节，剩余按键必须随标点一起清掉
        for (ch in "nihaox") c.typeLetter(ch, false)
        assertTrue(c.hasComposing())
        assertTrue(c.candidates().isNotEmpty())
        val first = c.candidates().first()
        val r = c.punctuation(KeyEvent.KEYCODE_PERIOD, false)!!
        assertEquals(first + "。", r.commit)
        assertTrue(r.hide)
        assertFalse(c.hasComposing())
        assertTrue(c.candidates().isEmpty())
    }

    @Test
    fun 候选越界不动作_不污染拼音串() {
        val c = core()
        c.typeLetter('n', false)
        c.typeLetter('i', false)
        val rawBefore = c.rawText()
        val r = c.candidate(11)
        assertNull(r.commit)
        assertEquals(rawBefore, c.rawText())
    }

    @Test
    fun 免学习会话照常选词上屏_但不写用户词频() {
        val suppressed = core(suppressLearning = true)
        suppressed.typeLetter('n', false)
        suppressed.typeLetter('i', false)
        val first = suppressed.candidates().first()
        val r = suppressed.candidate(1)
        assertEquals(first, r.commit)
        assertTrue(r.hide)
        assertNull(
            "免学习会话不得写用户词频",
            UserFrequency.weightForTest(first),
        )

        val positive = core(suppressLearning = false)
        positive.typeLetter('n', false)
        positive.typeLetter('i', false)
        val picked = positive.candidates().first()
        assertEquals(picked, positive.candidate(1).commit)
        assertNotNull(
            "正对照：正常会话选词必须写入用户词频",
            UserFrequency.weightForTest(picked),
        )
    }
}
