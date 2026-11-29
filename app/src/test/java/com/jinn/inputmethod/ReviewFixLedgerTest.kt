package com.jinn.inputmethod

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.spec.SecretKeySpec

/**
 * 2026-11-28 审查修复的守卫：
 *  ① 密钥件缺失时只把**密文**搬进孤儿目录，旧版明文留给迁移路径就地加密；
 *  ② 自造词表读不出 / 认不出时不得被下一次 offer 覆盖；
 *  ③ 自造词表满额后新词不得一进来就被自己淘汰。
 *
 * JVM 上没有 Android Keystore：[LedgerCrypto.dataKey] 在「没有要保护的密文」时会走到生成密钥
 * 并失败返回 null —— 正好用来观察「明文有没有被搬走」；「新 DEK 已建好」用注入密钥模拟。
 */
class ReviewFixLedgerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 固定 32 字节密钥：只复现格式，不含任何真实密钥 */
    private val key = SecretKeySpec(ByteArray(32) { (it * 3 + 1).toByte() }, "AES")

    private fun today(): Int = (System.currentTimeMillis() / 86_400_000L).toInt()

    private fun orphanOf(dir: File, name: String) = File(File(dir, LedgerCrypto.ORPHAN_DIR), "$name.orphan")

    @Before
    fun setUp() {
        LedgerCrypto.invalidate()
    }

    @After
    fun tearDown() {
        UserFrequency.setKeyForTest(null)
        UserFrequency.resetForTest()
        UserPhrases.setKeyForTest(null)
        LedgerCrypto.invalidate()
    }

    // ── ① 孤儿件只搬密文 ─────────────────────────────────────

    @Test
    fun `孤儿件判据_明文不算密文_各格式密文都算`() {
        val dir = tmp.newFolder()
        fun judge(name: String, text: String): Boolean {
            val f = File(dir, name).apply { writeText(text, Charsets.UTF_8) }
            return LedgerCrypto.looksLikeCipherFile(f)
        }
        val rec = LedgerCrypto.encryptLine("五湖\twu hu", key)
        assertFalse("旧版明文词频", judge("a", "# jinn user_freq v1\n五湖\t3.000\t${today()}\n"))
        assertFalse("旧版明文台账（没有首行）", judge("b", "五湖\twu hu\n四海\tsi hai\n"))
        assertTrue("加密台账", judge("c", LedgerCrypto.HEADER + "\n" + rec + "\n"))
        assertTrue("加密词频", judge("d", UserFrequency.ENC_HEADER + "\n" + rec + "\n"))
        assertTrue("加密自造词表", judge("e", UserPhrases.HEADER + "\n" + rec + "\n"))
        assertTrue("首行标识丢了、只剩记录行", judge("f", rec + "\n"))
        assertTrue("带 BOM 的首行标识", judge("g", "\uFEFF" + UserFrequency.ENC_HEADER + "\n"))
        assertTrue("明文里混进一条密文记录也算（宁可搬走，不许新建 DEK）", judge("h", "五湖\twu hu\n$rec\n"))
    }

    @Test
    fun `密钥件缺失时明文旧词频留在原地_建好DEK后就地加密`() {
        val dir = tmp.newFolder()
        val f = File(dir, UserFrequency.FILE_NAME)
        val plain = "# jinn user_freq v1\n五湖\t3.000\t${today()}\n四海\t2.000\t${today()}\n"
        f.writeText(plain, Charsets.UTF_8)

        // 真实路径：没有密钥件、没有密文 ⇒ 不得搬走明文（JVM 上随后生成密钥失败，返回 null）
        UserFrequency.setKeyForTest(null)
        assertEquals("密钥暂不可用时明文照读", plain, UserFrequency.readPlainOrMigrate(f))
        assertEquals("明文必须原地不动（早先这里已被搬进孤儿目录）", plain, f.readText(Charsets.UTF_8))
        assertFalse("孤儿目录里不得出现明文副本", orphanOf(dir, UserFrequency.FILE_NAME).exists())
        assertFalse("没搬任何东西就不报孤儿提示", LedgerCrypto.consumeOrphanNotice())

        // 模拟「新 DEK 已建好」：迁移路径接手，就地加密、内容不变
        UserFrequency.setKeyForTest(key)
        assertEquals(plain, UserFrequency.readPlainOrMigrate(f))
        val raw = f.readText(Charsets.UTF_8)
        assertTrue("已迁移为加密格式", raw.startsWith(UserFrequency.ENC_HEADER + "\n"))
        assertFalse("盘上不得再有词面", "五湖" in raw)
        assertEquals("迁移后内容一字不差", plain, UserFrequency.decryptDoc(raw, key))
    }

    @Test
    fun `密钥件缺失时明文旧台账留在原地`() {
        val dir = tmp.newFolder()
        val ledger = File(dir, SelectionLedger.FILE_NAME)
        val body = "五湖\twu hu\n四海\tsi hai\n"
        ledger.writeText(body, Charsets.UTF_8)

        assertNull("JVM 上没有 Keystore ⇒ 仍是 null", LedgerCrypto.dataKey(dir))
        assertEquals("明文台账必须原地不动，留给 migrateIfNeeded", body, ledger.readText(Charsets.UTF_8))
        assertFalse(orphanOf(dir, SelectionLedger.FILE_NAME).exists())

        // 建好 DEK 之后的迁移：一条不丢
        assertEquals(
            SelectionLedger.MigrateOutcome.REWRITTEN,
            SelectionLedger.migrateIfNeeded(ledger, key),
        )
        val decoded = SelectionLedger.decodeRecords(ledger.readText(Charsets.UTF_8), key)
        assertEquals(listOf("五湖" to "wu hu", "四海" to "si hai"), SelectionLedger.parse(decoded))
    }

    @Test
    fun `明文与密文并存时只搬密文_且仍fail_closed`() {
        val dir = tmp.newFolder()
        val freq = File(dir, UserFrequency.FILE_NAME)
        val plain = "# jinn user_freq v1\n五湖\t3.000\t${today()}\n"
        freq.writeText(plain, Charsets.UTF_8)
        val ledger = File(dir, SelectionLedger.FILE_NAME)
        // 首行标识被删的密文台账：判据必须靠记录形态认出来
        ledger.writeText(LedgerCrypto.encryptLine("五湖\twu hu", key) + "\n", Charsets.US_ASCII)

        assertNull("有密文而密钥件没了 ⇒ 必须 fail-closed", LedgerCrypto.dataKey(dir))
        assertFalse("绝不能新建密钥件", File(dir, LedgerCrypto.KEY_FILE).exists())
        assertTrue("密文台账搬进孤儿目录", orphanOf(dir, SelectionLedger.FILE_NAME).isFile)
        assertFalse(ledger.exists())
        assertEquals("明文词频原地不动", plain, freq.readText(Charsets.UTF_8))
        assertFalse(orphanOf(dir, UserFrequency.FILE_NAME).exists())
        assertTrue(LedgerCrypto.consumeOrphanNotice())
    }

    // ── ② 自造词表读不出 / 认不出时不得覆盖 ─────────────────────

    private fun phraseFile(): File = File(tmp.newFolder(), UserPhrases.FILE_NAME)

    private fun encPhrases(plain: String): String =
        UserPhrases.HEADER + "\n" + LedgerCrypto.encryptLine(plain, key) + "\n"

    @Test
    fun `自造词表读取失败时不得被offer覆盖`() {
        val f = phraseFile()
        val body = encPhrases("风曳\tfengye\t3.000")
        f.writeText(body, Charsets.US_ASCII)
        // Windows / root 下撤不掉读权限：注入不了失败就跳过
        assumeTrue(f.setReadable(false) && !f.canRead())
        try {
            UserPhrases.setKeyForTest(key)
            UserPhrases.loadFromFile(f, enabled = true)
            UserPhrases.offer("新词", "xinci")
            assertTrue("读不出期间不入表", UserPhrases.forPinyin("xinci").isEmpty())
        } finally {
            f.setReadable(true)
        }
        assertEquals("原表逐字节不变（早先这里被 1 条覆盖）", body, f.readText(Charsets.US_ASCII))
        // 读权限回来后自愈：补读旧表再入新词
        UserPhrases.offer("新词", "xinci")
        assertEquals(listOf("风曳"), UserPhrases.forPinyin("fengye"))
        assertEquals(listOf("新词"), UserPhrases.forPinyin("xinci"))
    }

    @Test
    fun `自造词表格式认不出时移入孤儿目录并按空表继续`() {
        val f = phraseFile()
        val body = "风曳\tfengye\t3.000\n"
        f.writeText(body, Charsets.UTF_8)
        UserPhrases.setKeyForTest(key)
        UserPhrases.loadFromFile(f, enabled = true)
        UserPhrases.offer("新词", "xinci")
        assertEquals("原文件留档不丢", body, File(f.parentFile, "ledger_orphan").resolve(f.name + ".bad").readText(Charsets.UTF_8))
        assertEquals("格式认不出不再永久阻塞", listOf("新词"), UserPhrases.forPinyin("xinci"))
        assertTrue("新表已按标准格式落盘", f.readText(Charsets.UTF_8).startsWith(UserPhrases.HEADER + "\n"))
    }

    @Test
    fun `自造词表首行标识丢了仍能读_下次写盘补回`() {
        val f = phraseFile()
        f.writeText(LedgerCrypto.encryptLine("风曳\tfengye\t3.000", key) + "\n", Charsets.US_ASCII)
        UserPhrases.setKeyForTest(key)
        UserPhrases.loadFromFile(f, enabled = true)
        assertEquals("缺头也要读出来", listOf("风曳"), UserPhrases.forPinyin("fengye"))
        UserPhrases.offer("新词", "xinci")
        assertTrue("写盘补回首行标识", f.readText(Charsets.US_ASCII).startsWith(UserPhrases.HEADER + "\n"))
        UserPhrases.loadFromFile(f, enabled = true)
        assertEquals("旧词不丢", listOf("风曳"), UserPhrases.forPinyin("fengye"))
        assertEquals(listOf("新词"), UserPhrases.forPinyin("xinci"))
    }

    @Test
    fun `自造词表只有首行或空文件时照常可写`() {
        for (body in listOf("", UserPhrases.HEADER + "\n")) {
            val f = phraseFile()
            f.writeText(body, Charsets.US_ASCII)
            UserPhrases.setKeyForTest(key)
            UserPhrases.loadFromFile(f, enabled = true)
            UserPhrases.offer("新词", "xinci")
            assertEquals("「${body.trim()}」按空表处理，可以写", listOf("新词"), UserPhrases.forPinyin("xinci"))
            UserPhrases.loadFromFile(f, enabled = true)
            assertEquals(listOf("新词"), UserPhrases.forPinyin("xinci"))
        }
    }

    // ── ③ 满额后新词不得被自己淘汰 ──────────────────────────────

    /** 写一张满额表：第 i 条是「词i / ki」，权重由 [weightOf] 给 */
    private fun fullTable(weightOf: (Int) -> Double): File {
        val f = phraseFile()
        val plain = (0 until UserPhrases.MAX_PHRASES).joinToString("\n") { i ->
            "词$i\tk$i\t" + String.format(java.util.Locale.US, "%.3f", weightOf(i))
        }
        f.writeText(encPhrases(plain), Charsets.US_ASCII)
        UserPhrases.setKeyForTest(key)
        UserPhrases.loadFromFile(f, enabled = true)
        assertEquals(UserPhrases.MAX_PHRASES, UserPhrases.sizeForTest())
        return f
    }

    @Test
    fun `满额且全表权重不低于2时新词仍能入表`() {
        val f = fullTable { 2.0 }
        UserPhrases.offer("新词", "xinci")
        assertEquals("新词必须留下（早先一进来就被自己淘汰）", listOf("新词"), UserPhrases.forPinyin("xinci"))
        assertEquals(UserPhrases.MAX_PHRASES, UserPhrases.sizeForTest())
        assertTrue("同权淘汰最早入表的那条", UserPhrases.forPinyin("k0").isEmpty())

        // 紧接着再来一个新词：上一个新词还在队尾，不得被它挤掉
        UserPhrases.offer("又一词", "youyici")
        assertEquals(listOf("新词"), UserPhrases.forPinyin("xinci"))
        assertEquals(listOf("又一词"), UserPhrases.forPinyin("youyici"))
        assertTrue(UserPhrases.forPinyin("k1").isEmpty())

        // 落盘后重启仍在
        UserPhrases.loadFromFile(f, enabled = true)
        assertEquals(listOf("新词"), UserPhrases.forPinyin("xinci"))
        assertEquals(UserPhrases.MAX_PHRASES, UserPhrases.sizeForTest())
    }

    @Test
    fun `满额淘汰时常用老词靠权重留下`() {
        fullTable { if (it == 0) 5.0 else 2.0 }
        UserPhrases.offer("新词", "xinci")
        assertEquals("权重高的老词不淘汰", listOf("词0"), UserPhrases.forPinyin("k0"))
        assertTrue("淘汰的是较早一半里权重最低、最早入表的", UserPhrases.forPinyin("k1").isEmpty())
        assertEquals(listOf("新词"), UserPhrases.forPinyin("xinci"))
    }
}
