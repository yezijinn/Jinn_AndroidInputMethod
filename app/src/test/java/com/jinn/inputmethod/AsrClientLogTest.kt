package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 建连日志脱敏（[loggableUrl]）：只留 scheme + host + path。
 *
 * 这条路径守的是 logcat —— 落盘侧有 `Diagnostics.redactSensitive`，logcat 没有。
 */
class AsrClientLogTest {

    @Test
    fun 查询串整体截掉() {
        assertEquals(
            "ws://nas.local:6016/asr",
            loggableUrl("ws://nas.local:6016/asr?token=secret&x=1"),
        )
    }

    @Test
    fun 去掉地址里的用户名密码() {
        assertEquals(
            "ws://10.0.0.2:6016/asr",
            loggableUrl("ws://user:pw@10.0.0.2:6016/asr"),
        )
        // 路径里的 '@' 不是凭据，不能被一起吞掉
        assertEquals(
            "ws://10.0.0.2:6016/a@b",
            loggableUrl("ws://10.0.0.2:6016/a@b"),
        )
    }

    @Test
    fun 普通地址原样保留() {
        assertEquals("ws://127.0.0.1:6016", loggableUrl("ws://127.0.0.1:6016"))
    }

    @Test
    fun 没有协议头时只截查询串() {
        assertEquals("nas.local:6016", loggableUrl("nas.local:6016?token=x"))
    }

    @Test
    fun 地址打印经loggableUrl收口() {
        val src = TestSources.codeSource("AsrClient.kt")
        assertFalse("beginTask 不得打印原始 target（含 token）", "url=\$target" in src)
        assertFalse("onOpen 不得打印原始 connectedUrl", "onOpen: \$connectedUrl" in src)
        assertEquals(
            "target 的三处打印都要套 loggableUrl",
            3,
            Regex(Regex.escape("loggableUrl(target)")).findAll(src).count(),
        )
        assertEquals(
            "connectedUrl 的三处打印都要套 loggableUrl",
            3,
            Regex(Regex.escape("loggableUrl(connectedUrl)")).findAll(src).count(),
        )
        val bare = src.lines().filter { ("\$target" in it || "\$connectedUrl" in it) && "loggableUrl(" !in it }
        assertTrue("打印地址的行必须套 loggableUrl，发现：\$bare", bare.isEmpty())
    }
}
