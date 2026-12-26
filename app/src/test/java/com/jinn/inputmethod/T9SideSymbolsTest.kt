package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T9SideSymbols] 的纯函数守卫：默认左 5 右 4（共 9 槽，右列首位固定删除键）、空槽回落、清洗与 3 码点限长、序列化幂等。
 */
class T9SideSymbolsTest {

    @Test
    fun `空串与缺省回落默认左右九槽`() {
        val def = T9SideSymbols.DEFAULT_SYMBOLS
        assertEquals(9, def.size)
        assertEquals(listOf("？", "！", "、", "：", "@"), T9SideSymbols.DEFAULT_LEFT)
        assertEquals(listOf("“”", "《》", "【】", "（）"), T9SideSymbols.DEFAULT_RIGHT)
        for (raw in listOf(null, "", "   ", "[]")) {
            val eff = T9SideSymbols.effective(raw)
            assertEquals("raw=$raw 必须是 9 项", 9, eff.size)
            assertEquals("raw=$raw 必须全回落默认", def, eff)
            eff.forEach { assertTrue("生效值不得为空", it.isNotEmpty()) }
        }
    }

    @Test
    fun `部分槽位自定义其余回落`() {
        val raw = T9SideSymbols.serialize(listOf("……", "", "", "", "", "『』") + List(3) { "" })
        val eff = T9SideSymbols.effective(raw)
        assertEquals("……", eff[0])
        assertEquals("！", eff[1])
        assertEquals("『』", eff[5])
        assertEquals("（）", eff[8])
    }

    @Test
    fun `清洗不可见字符并回落默认`() {
        val dirty = listOf("？\u200B", "！\u00A0", "、\u3000", "\uFEFF", "\u200B\u200B") + List(4) { "" }
        val eff = T9SideSymbols.effective(T9SideSymbols.serialize(dirty))
        assertEquals(T9SideSymbols.DEFAULT_SYMBOLS, eff)
    }

    @Test
    fun `限长按码点计且上限为3`() {
        val threeEmoji = "\uD83D\uDE00".repeat(3)
        val fourEmoji = "\uD83D\uDE00".repeat(4)
        assertEquals(3, T9SideSymbols.MAX_CHARS)
        assertEquals(1, T9SideSymbols.SUB_MAX_CHARS)
        assertTrue(FavoriteSymbols.withinLimit(threeEmoji, T9SideSymbols.MAX_CHARS))
        assertTrue(FavoriteSymbols.withinLimit("甲乙丙", T9SideSymbols.MAX_CHARS))
        assertFalse(FavoriteSymbols.withinLimit("甲乙丙丁", T9SideSymbols.MAX_CHARS))
        assertFalse(FavoriteSymbols.withinLimit(fourEmoji, T9SideSymbols.MAX_CHARS))

        // 旧用户 3 码点主符号无损兼容
        val ok = T9SideSymbols.effective(T9SideSymbols.serialize(listOf(threeEmoji, "甲乙丙") + List(7) { "" }))
        assertEquals(threeEmoji, ok[0])
        assertEquals("甲乙丙", ok[1])
        val tooLong = T9SideSymbols.effective(T9SideSymbols.serialize(listOf(fourEmoji) + List(8) { "" }))
        assertEquals("？", tooLong[0])

        // ── 右上角副符号（出厂 `| / \`，仅限 1 码点；显式删除留空不回落）──
        assertEquals(listOf("|", "/", "\\", "", "", "", "", "", ""), T9SideSymbols.DEFAULT_SUB_SYMBOLS)
        assertEquals(T9SideSymbols.DEFAULT_SUB_SYMBOLS, T9SideSymbols.effectiveSub(null))
        assertEquals(T9SideSymbols.DEFAULT_SUB_SYMBOLS, T9SideSymbols.effectiveSub(""))
        assertEquals(T9SideSymbols.EMPTY_SUB_SYMBOLS, T9SideSymbols.parseSub(null))
        assertEquals(T9SideSymbols.EMPTY_SUB_SYMBOLS, T9SideSymbols.parseSub("""["a"]"""))
        val emptySlot0 = T9SideSymbols.serializeSub(listOf("") + List(8) { "" })
        assertEquals("", T9SideSymbols.effectiveSub(emptySlot0)[0])
        assertEquals("", T9SideSymbols.effectiveSub(emptySlot0)[1])
        val oneEmoji = "\uD83D\uDE00"
        val subRaw = T9SideSymbols.serializeSub(listOf("?", "ab", oneEmoji, fourEmoji, "!\u200B", "", "", "", "#"))
        val subParsed = T9SideSymbols.parseSub(subRaw)
        assertEquals(9, subParsed.size)
        assertEquals("?", subParsed[0])
        assertEquals("", subParsed[1])
        assertEquals(oneEmoji, subParsed[2])
        assertEquals("", subParsed[3])
        assertEquals("!", subParsed[4])
        assertEquals("#", subParsed[8])
        assertEquals(subRaw, T9SideSymbols.serializeSub(subParsed))
        assertFalse(T9SideSymbols.DEFAULT_SUB_SYMBOLS === T9SideSymbols.effectiveSub(null))

        // 无副符号键必须清监听并关闭 isLongClickable（L-1563）
        val bindBody = TestSources.blockAfter(TestSources.codeSource("NineKeyBoards.kt"), "private fun bindSideLongClick(")
        assertTrue("无副符号时须置空长按监听", "box.setOnLongClickListener(null)" in bindBody)
        assertTrue("无副符号时须关闭 isLongClickable", "box.isLongClickable = false" in bindBody)

        // Prefs.floatOr 拒非有限值，9 键列宽 getter 须与 setter 同口径钳位（L-843）
        val prefsSrc = TestSources.codeSource("Prefs.kt")
        val floatOrBody = TestSources.window(prefsSrc, "private fun floatOr(", "var host: String")
        assertTrue("floatOr 须过滤 NaN / Infinite", "isFinite()" in floatOrBody)
        val leftColBody = TestSources.window(prefsSrc, "var t9LeftColDp: Float", "var t9RightColDp: Float")
        val rightColBody = TestSources.window(prefsSrc, "var t9RightColDp: Float", "var pairedSymbolCursorInside: Boolean")
        assertTrue("t9LeftColDp getter 须钳位", "KeyAppearance.clampT9ColDp(floatOr(" in leftColBody)
        assertTrue("t9RightColDp getter 须钳位", "KeyAppearance.clampT9ColDp(floatOr(" in rightColBody)
    }

    @Test
    fun `长度不是9整份回退默认`() {
        for (raw in listOf(
            """["？"]""",
            """["1","2","3","4","5","6","7","8","9","0"]""",
            """["1","2","3","4","5","6","7","8"]""",
            """{"0":"？"}""",
            """[1,2,3,4,5,6,7,8,9]""",
            """not json""",
        )) {
            assertEquals("raw=$raw 必须整份回退默认", T9SideSymbols.DEFAULT_SYMBOLS, T9SideSymbols.effective(raw))
        }
    }

    @Test
    fun `序列化往返幂等`() {
        val items = listOf("……", "甲乙丙", "", "\"\\", "“”", "「」", "", "()", "[]")
        val once = T9SideSymbols.serialize(items)
        val twice = T9SideSymbols.serialize(T9SideSymbols.parse(once))
        assertEquals(once, twice)
        val parsed = T9SideSymbols.parse(once)
        assertEquals(9, parsed.size)
        assertEquals("……", parsed[0])
        assertEquals("甲乙丙", parsed[1])
        assertEquals("", parsed[2])
        assertEquals("\"\\", parsed[3])
        assertEquals(9, T9SideSymbols.parse(T9SideSymbols.serialize(listOf("……"))).size)
        assertEquals(9, T9SideSymbols.parse(T9SideSymbols.serialize(List(12) { "x" })).size)

        // ── 9 键侧边行数档位（默认 4 键，支持 5 / 4 / 3 键）──
        assertEquals(T9SideSymbols.ROWS_4, T9SideSymbols.DEFAULT_ROWS)
        assertEquals(3, T9SideSymbols.clampRows(3))
        assertEquals(4, T9SideSymbols.clampRows(4))
        assertEquals(5, T9SideSymbols.clampRows(5))
        assertEquals(4, T9SideSymbols.clampRows(0))
        assertEquals(4, T9SideSymbols.clampRows(6))
        assertEquals(listOf("？", "！", "、", "：", "@"), T9SideSymbols.activeLeft(null, T9SideSymbols.ROWS_5))
        assertEquals(listOf("“”", "《》", "【】", "（）"), T9SideSymbols.activeRight(null, T9SideSymbols.ROWS_5))
        assertEquals(listOf("？", "！", "、", "："), T9SideSymbols.activeLeft(null, T9SideSymbols.ROWS_4))
        assertEquals(listOf("“”", "《》", "（）"), T9SideSymbols.activeRight(null, T9SideSymbols.ROWS_4))
        assertEquals(listOf("？", "！", "、"), T9SideSymbols.activeLeft(null, T9SideSymbols.ROWS_3))
        assertEquals(listOf("《》", "（）"), T9SideSymbols.activeRight(null, T9SideSymbols.ROWS_3))

        // ── 成对符号光标中点定位 ──
        for ((pair, expectedSplit) in listOf(
            "《》" to 1,
            "“”" to 1,
            "（）" to 1,
            "【】" to 1,
            "()" to 1,
            "[]" to 1,
            "{}" to 1,
            "<>" to 1,
            "「」" to 1,
            "『』" to 1,
            "︵︶" to 1,
            "\"\"" to 1,
            "''" to 1,
            "**" to 1,
            "~~~~" to 2,
            "/**/" to 2,
            "{{}}" to 2,
            "《《》》" to 2,
        )) {
            assertEquals("pair=$pair 应定位到中点", expectedSplit, PairedSymbols.centerSplitIndex(pair))
        }
        for (nonPair in listOf(
            "", "？", "……", "——", "--", "..", "！！", "？？", "。。",
            "哈哈", "aa", "11", "a()", "( )", "（） ", "([{",
            "(]", "（】", "[}", "“’", "｢)",
        )) {
            assertEquals("nonPair=$nonPair 不应拆开光标", null, PairedSymbols.centerSplitIndex(nonPair))
        }

        // ── 整对上屏后的光标回退目标（右半长度按 UTF-16 计；必须在正确光标处）──
        assertEquals(1, PairedSymbols.cursorInsideTarget(2, 2, 1))
        assertEquals(12, PairedSymbols.cursorInsideTarget(14, 4, 2))
        for ((end, len, split) in listOf(Triple(0, 2, 1), Triple(1, 2, 1), Triple(2, 2, 0), Triple(2, 2, 2), Triple(2, 1, 0))) {
            assertEquals("非法参数 end=$end len=$len split=$split 应返回 null", null, PairedSymbols.cursorInsideTarget(end, len, split))
        }
    }
}
