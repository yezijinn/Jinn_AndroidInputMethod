package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NavInsetsMath] 的纯 JVM 行为测试（无 Android 运行时）。
 *
 * 钉住候选条避让导航栏的数值语义：负数 inset 归一为 0、是否需要留透明区、
 * 四边 padding 由基础值叠加三边 inset 得出（左 / 右 / 底各自独立，顶部不动）。
 */
class NavInsetsMathTest {

    @Test
    fun `负数 inset 归一为零`() {
        assertEquals(0, NavInsetsMath.clamp(0))
        assertEquals(0, NavInsetsMath.clamp(-1))
        assertEquals(12, NavInsetsMath.clamp(12))
    }

    @Test
    fun `是否留透明区只在任一边 inset 大于零时成立`() {
        assertFalse(NavInsetsMath.needsInset(0, 0, 0))
        assertTrue(NavInsetsMath.needsInset(1, 0, 0))
        assertTrue(NavInsetsMath.needsInset(0, 1, 0))
        assertTrue(NavInsetsMath.needsInset(0, 0, 1))
    }

    @Test
    fun `四边 padding 由基础值叠加三边 inset`() {
        // 固定 left=20 / right=30 / bottom=40，基础 padding 为 (10, 6)。
        val p = NavInsetsMath.padding(baseH = 10, baseV = 6, left = 20, right = 30, bottom = 40)
        assertEquals(30, p.left)
        assertEquals(6, p.top)
        assertEquals(40, p.right)
        assertEquals(46, p.bottom)
    }

    @Test
    fun `仅底部 inset 时左右不变底部抬高`() {
        val p = NavInsetsMath.padding(baseH = 10, baseV = 6, left = 0, right = 0, bottom = 48)
        assertEquals(10, p.left)
        assertEquals(6, p.top)
        assertEquals(10, p.right)
        assertEquals(54, p.bottom)
    }

    @Test
    fun `零 inset 时四边 padding 等于基础值`() {
        val p = NavInsetsMath.padding(baseH = 10, baseV = 6, left = 0, right = 0, bottom = 0)
        assertEquals(NavInsetsMath.Padding(10, 6, 10, 6), p)
    }
}
