package com.jinn.inputmethod

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 2026-11-28 复审的语音 / 翻译修复回归：
 *
 * - 讯飞 wpgs 的 `rg` 是 `sn` 区间而不是列表下标（rpl 之后再来局部 rpl 不许落空成追加）；
 * - 三家 WebSocket 实现必须处理 `onClosing`（OkHttp 4 下对端先关时只有这一个回调）；
 * - 预连的「判 state → connect」与 `close()` 同一把锁；
 * - 批量上传登记 call 之后复核任务归属（取消落在登记之前也要拦住请求）；
 * - 假名少、汉字多的日文不许判成中文。
 *
 * 客户端依赖 OkHttp / Handler，进不了 JVM 单测，那几条只钉源码结构（[TestSources] 剥注释后再判）。
 */
class ReviewFixVoiceTest {

    // ── 讯飞累积器：rg = sn 区间 ─────────────────────────────────

    private fun XfTextAccumulator.feed(
        text: String,
        sn: Int,
        pgs: String? = null,
        rg: List<Int>? = null,
        ls: Boolean = false,
    ): String = accept(checkNotNull(XfIatProtocol.parseResponse(responseOf(text, sn, pgs, rg, ls))))

    @Test
    fun `rpl 之后的局部 rpl 按 sn 定位而不是追加`() {
        val acc = XfTextAccumulator()
        acc.feed("今天", sn = 1, pgs = "apd")
        acc.feed("天气", sn = 2, pgs = "apd")
        assertEquals("今天天气很", acc.feed("天气很", sn = 3, pgs = "rpl", rg = listOf(2, 2)))
        assertEquals("今天天气很好", acc.feed("好", sn = 4, pgs = "apd"))
        // 按下标时 rg=[4,4] 越过列表长度（3）⇒ 追加成「今天天气很好好啊」
        assertEquals("今天天气很好啊", acc.feed("好啊", sn = 5, pgs = "rpl", rg = listOf(4, 4)))
    }

    @Test
    fun `连续 rpl 链各自按 sn 替换`() {
        val acc = XfTextAccumulator()
        acc.feed("我", sn = 1, pgs = "apd")
        assertEquals("我们", acc.feed("我们", sn = 2, pgs = "rpl", rg = listOf(1, 1)))
        acc.feed("去", sn = 3, pgs = "apd")
        assertEquals("我们去吧", acc.feed("去吧", sn = 4, pgs = "rpl", rg = listOf(3, 3)))
        // rg 指向一片「本身由 rpl 产生」的 sn（2）与后面的 apd（3 已被 4 换掉）
        assertEquals("咱们走吧", acc.feed("咱们走吧", sn = 5, pgs = "rpl", rg = listOf(2, 4)))
        assertEquals("咱们走吧。", acc.feed("。", sn = 6, pgs = "apd"))
    }

    @Test
    fun `rpl 区间指向由 rpl 产生的 sn 时整片清掉`() {
        val acc = XfTextAccumulator()
        acc.feed("今", sn = 1, pgs = "apd")
        acc.feed("今天", sn = 2, pgs = "rpl", rg = listOf(1, 1))
        acc.feed("天气", sn = 3, pgs = "apd")
        // sn=2、3 两片都要清；按下标时 [2,3] 只覆盖到「天气」，前面的「今天」会留下 ⇒「今天今天天气好」
        assertEquals("今天天气好", acc.feed("今天天气好", sn = 4, pgs = "rpl", rg = listOf(2, 3)))
        assertEquals("今天天气好", acc.feed("今天天气好", sn = 5, pgs = "rpl", rg = listOf(4, 4)))
    }

    @Test
    fun `同一 sn 重传不重复拼接`() {
        val acc = XfTextAccumulator()
        acc.feed("你", sn = 1, pgs = "apd")
        acc.feed("好", sn = 2, pgs = "apd")
        assertEquals("你好", acc.feed("好", sn = 2, pgs = "apd"))
    }

    @Test
    fun `倒置或越界的 rg 不抛异常也不丢前文`() {
        val acc = XfTextAccumulator()
        acc.feed("一", sn = 1, pgs = "apd")
        assertEquals("一二", acc.feed("二", sn = 2, pgs = "rpl", rg = listOf(9, 3)))
        assertEquals("一二三", acc.feed("三", sn = 3, pgs = "rpl", rg = listOf(Int.MAX_VALUE - 1, Int.MAX_VALUE)))
    }

    @Test
    fun `断句后第二句的局部 rpl 仍只改第二句`() {
        val acc = XfTextAccumulator()
        acc.feed("第一句", sn = 1, pgs = "apd")
        acc.feed("话", sn = 2, pgs = "apd")
        // sn 回到 1 = 新一句
        acc.feed("第二", sn = 1, pgs = "apd")
        acc.feed("第二句", sn = 2, pgs = "rpl", rg = listOf(1, 1))
        acc.feed("话", sn = 3, pgs = "apd")
        assertEquals("第一句话第二句话吧", acc.feed("话吧", sn = 4, pgs = "rpl", rg = listOf(3, 3)))
    }

    // ── WebSocket：对端先关 ────────────────────────────────────

    @Test
    fun `三家 WebSocket 都处理 onClosing 并回 close 帧`() {
        for (name in listOf("AsrClient.kt", "XfIatClient.kt", "AliAsrClient.kt")) {
            val src = TestSources.codeSource(name)
            val closing = TestSources.blockAfter(src, "override fun onClosing")
            assertTrue("$name：onClosing 没回 close 帧（OkHttp 不会再给 onClosed）", "webSocket.close(" in closing)
            assertTrue("$name：onClosing 没按 onClosed 收尾（socket / state 留在 ONLINE）", "onClosed(webSocket, code, reason)" in closing)
            // 随后真到的 onClosed 靠这条守卫避免二次收尾
            assertTrue("$name：onClosed 丢了 stale 守卫", "if (webSocket !== socket) return" in TestSources.blockAfter(src, "override fun onClosed"))
        }
    }

    // ── 预连 vs close() ──────────────────────────────────────

    @Test
    fun `预连的判定与建连和 close 同一把锁`() {
        for (name in listOf("XfIatClient.kt", "AliAsrClient.kt")) {
            val src = TestSources.codeSource(name)
            assertTrue("$name：close() 没有 @Synchronized", "@Synchronized\n    override fun close()" in src)
            val release = TestSources.blockAfter(src, "private fun releaseAndPreconnect")
            val lock = release.indexOf("synchronized(this)")
            val check = release.indexOf("state == LinkState.IDLE")
            val connect = release.indexOf("connect(force = false, userInitiated = false)")
            assertTrue("$name：判 state 与 connect 不在同一个 synchronized 块里", lock in 0 until check && check < connect)
            val block = TestSources.blockAfter(release, "synchronized(this)")
            assertTrue("$name：connect 落到锁外了", "connect(force = false, userInitiated = false)" in block)
        }
    }

    // ── 批量上传：登记后复核 ───────────────────────────────────

    @Test
    fun `批量上传登记 call 后复核归属且取消先关闸再取 call`() {
        val src = TestSources.codeSource("BufferedBatchAsrClient.kt")
        val exchange = TestSources.blockAfter(src, "protected fun exchange")
        val register = exchange.indexOf("call = current")
        val recheck = exchange.indexOf("acceptingTask != owner")
        val execute = exchange.indexOf(".execute()")
        assertTrue("exchange 登记后没复核归属", register in 0 until recheck && recheck < execute)
        assertTrue("复核不通过必须当场 cancel", "current.cancel()" in exchange)

        val submit = TestSources.blockAfter(src, "private fun submitUpload")
        assertTrue("上传线程没登记归属", "uploadOwner.set(id)" in submit)
        assertTrue("线程池复用：归属必须清掉", "uploadOwner.remove()" in submit)

        val cancel = TestSources.blockAfter(src, "override fun cancelTask")
        assertTrue(
            "cancelTask 必须先关闸门再取 call（与 exchange 的「先登记再复核」相反，才不会两头落空）",
            cancel.indexOf("acceptingTask = null") in 0 until cancel.indexOf("val inFlight = call"),
        )
    }

    // ── 翻译：假名少的日文 ─────────────────────────────────────

    @Test
    fun `假名少汉字多的日文不判成中文`() {
        assertNotEquals(TranslationLanguage.CHINESE, guessSourceScript("東京に行く"))
        // 目标中文时不许对调成英文
        assertEquals(TranslateTarget.To(TranslationLanguage.CHINESE), decideTranslateTarget("東京に行く", TranslationLanguage.CHINESE))
        assertEquals(TranslationLanguage.JAPANESE, guessSourceScript("これは日本語です"))
        assertEquals(
            TranslateTarget.AlreadyTarget(TranslationLanguage.JAPANESE),
            decideTranslateTarget("これは日本語です", TranslationLanguage.JAPANESE),
        )
    }

    @Test
    fun `中文判定与对调不受影响`() {
        assertEquals(TranslationLanguage.CHINESE, guessSourceScript("今天天气很好"))
        assertEquals(TranslateTarget.To(TranslationLanguage.ENGLISH), decideTranslateTarget("今天天气很好", TranslationLanguage.CHINESE))
        // 间隔号是中文外文人名的写法，不算假名
        assertEquals(TranslationLanguage.CHINESE, guessSourceScript("列奥纳多・达・芬奇"))
        // 中文里零星借用的假名：判不出就照发，不许被当成日文拦下
        assertEquals(TranslateTarget.To(TranslationLanguage.JAPANESE), decideTranslateTarget("我の世界", TranslationLanguage.JAPANESE))
    }

    // ── helper ─────────────────────────────────────────────

    private fun responseOf(text: String, sn: Int, pgs: String?, rg: List<Int>?, ls: Boolean): String {
        val inner = JSONObject().apply {
            put("sn", sn)
            put("ls", ls)
            if (pgs != null) put("pgs", pgs)
            if (rg != null) put("rg", JSONArray().also { arr -> rg.forEach { arr.put(it) } })
            put("ws", JSONArray().put(JSONObject().put("cw", JSONArray().put(JSONObject().put("w", text)))))
        }
        val encoded = Base64.getEncoder().encodeToString(inner.toString().toByteArray(Charsets.UTF_8))
        val result = JSONObject().apply {
            put("encoding", "utf8")
            put("compress", "raw")
            put("format", "json")
            put("seq", 0)
            put("status", 1)
            put("text", encoded)
        }
        return JSONObject().apply {
            put("header", JSONObject().put("code", 0).put("message", "success").put("sid", "sid-1").put("status", 1))
            put("payload", JSONObject().put("result", result))
        }.toString()
    }
}
