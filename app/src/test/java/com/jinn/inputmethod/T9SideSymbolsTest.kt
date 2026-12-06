package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T9SideSymbols] 的纯函数守卫：默认左 5 右 5、空槽回落、清洗与 3 码点限长、序列化幂等。
 */
class T9SideSymbolsTest {

    @Test
    fun `空串与缺省回落默认左右十槽`() {
        val def = T9SideSymbols.DEFAULT_SYMBOLS
        assertEquals(10, def.size)
        assertEquals(listOf("？", "！", "、", "：", "@"), T9SideSymbols.DEFAULT_LEFT)
        assertEquals(listOf("“”", "《》", "【】", "（）", "{}"), T9SideSymbols.DEFAULT_RIGHT)
        for (raw in listOf(null, "", "   ", "[]")) {
            val eff = T9SideSymbols.effective(raw)
            assertEquals("raw=$raw 必须是 10 项", 10, eff.size)
            assertEquals("raw=$raw 必须全回落默认", def, eff)
            eff.forEach { assertTrue("生效值不得为空", it.isNotEmpty()) }
        }
    }

    @Test
    fun `部分槽位自定义其余回落`() {
        val raw = T9SideSymbols.serialize(listOf("……", "", "", "", "", "『』") + List(4) { "" })
        val eff = T9SideSymbols.effective(raw)
        assertEquals("……", eff[0])
        assertEquals("！", eff[1])
        assertEquals("『』", eff[5])
        assertEquals("{}", eff[9])
    }

    @Test
    fun `清洗不可见字符并回落默认`() {
        val dirty = listOf("？\u200B", "！\u00A0", "、\u3000", "\uFEFF", "\u200B\u200B") + List(5) { "" }
        val eff = T9SideSymbols.effective(T9SideSymbols.serialize(dirty))
        assertEquals(T9SideSymbols.DEFAULT_SYMBOLS, eff)
    }

    @Test
    fun `限长按码点计且上限为3`() {
        val threeEmoji = "\uD83D\uDE00".repeat(3)
        val fourEmoji = "\uD83D\uDE00".repeat(4)
        assertEquals(3, T9SideSymbols.MAX_CHARS)
        assertTrue(FavoriteSymbols.withinLimit(threeEmoji, T9SideSymbols.MAX_CHARS))
        assertTrue(FavoriteSymbols.withinLimit("甲乙丙", T9SideSymbols.MAX_CHARS))
        assertFalse(FavoriteSymbols.withinLimit("甲乙丙丁", T9SideSymbols.MAX_CHARS))
        assertFalse(FavoriteSymbols.withinLimit(fourEmoji, T9SideSymbols.MAX_CHARS))

        val ok = T9SideSymbols.effective(T9SideSymbols.serialize(listOf(threeEmoji) + List(9) { "" }))
        assertEquals(threeEmoji, ok[0])
        val tooLong = T9SideSymbols.effective(T9SideSymbols.serialize(listOf(fourEmoji) + List(9) { "" }))
        assertEquals("？", tooLong[0])
    }

    @Test
    fun `长度不是10整份回退默认`() {
        for (raw in listOf(
            """["？"]""",
            """["1","2","3","4","5","6","7","8","9","0","x"]""",
            """["1","2","3","4","5","6","7","8","9"]""",
            """{"0":"？"}""",
            """[1,2,3,4,5,6,7,8,9,0]""",
            """not json""",
        )) {
            assertEquals("raw=$raw 必须整份回退默认", T9SideSymbols.DEFAULT_SYMBOLS, T9SideSymbols.effective(raw))
        }
    }

    @Test
    fun `序列化往返幂等`() {
        val items = listOf("……", "甲乙丙", "", "\"\\", "“”", "「」", "", "()", "[]", "《》")
        val once = T9SideSymbols.serialize(items)
        val twice = T9SideSymbols.serialize(T9SideSymbols.parse(once))
        assertEquals(once, twice)
        val parsed = T9SideSymbols.parse(once)
        assertEquals(10, parsed.size)
        assertEquals("……", parsed[0])
        assertEquals("甲乙丙", parsed[1])
        assertEquals("", parsed[2])
        assertEquals("\"\\", parsed[3])
    }
}
