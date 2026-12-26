package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-28 审查的剪贴板四项修复：
 *
 * 1. 系统敏感标记（`EXTRA_IS_SENSITIVE`）不再只在 API 33+ 才读 —— 密码管理器在各版本都会写；
 * 2. 收藏字节软上限文本 / 图片分账：收藏几张照片不得把文本收藏挤光；
 * 3. 图库目录与导出目录指向同一棵树时，改其中一项不得还掉共用的持久授权；
 * 4. 语音识别凭据进「凭据不留痕」清单（备份导入后清历史）。
 */
class ReviewFixClipboardTest {

    private fun text(id: Long, bytes: Long) = ClipboardRowSize(id, bytes, favorite = true)
    private fun image(id: Long, bytes: Long) = ClipboardRowSize(id, bytes, favorite = true, image = true)

    private val mb = 1024L * 1024L

    // ── 2. 收藏字节分账 ─────────────────────────────────────────────────────

    @Test
    fun 收藏图片字节不得挤掉文本收藏() {
        // 最旧在前：五条文本收藏（各 1KB），之后收藏了三张 20MB 照片
        val rows = listOf(
            text(1, 1024), text(2, 1024), text(3, 1024), text(4, 1024), text(5, 1024),
            image(6, 20 * mb), image(7, 20 * mb), image(8, 20 * mb),
        )
        // 文本预算 25MB、图片预算 200MB：都没超 ⇒ 一条不删（旧口径合算 60MB > 25MB 会删光文本再删两张图）
        assertEquals(
            emptyList<Long>(),
            ClipboardDb.favoriteOverflowIds(rows, maxItems = 1000, maxBytes = 25 * mb, maxImageBytes = 200 * mb),
        )
    }

    @Test
    fun 收藏图片超图片预算只淘汰最旧图片() {
        val rows = listOf(
            text(1, 1024), image(2, 20 * mb), text(3, 1024), image(4, 20 * mb), image(5, 20 * mb),
        )
        // 图片预算 45MB：三张 60MB ⇒ 只删最旧那张图片，文本收藏一条不动
        assertEquals(
            listOf(2L),
            ClipboardDb.favoriteOverflowIds(rows, maxItems = 1000, maxBytes = 25 * mb, maxImageBytes = 45 * mb),
        )
    }

    @Test
    fun 文本收藏超文本预算只淘汰最旧文本() {
        val rows = listOf(image(1, 20 * mb), text(2, 100), text(3, 100), text(4, 100))
        assertEquals(
            "图片行再旧也不因文本超限被删",
            listOf(2L),
            ClipboardDb.favoriteOverflowIds(rows, maxItems = 1000, maxBytes = 250, maxImageBytes = 200 * mb),
        )
    }

    @Test
    fun 条数上限仍按文本图片合计且从最旧删() {
        val rows = listOf(image(1, 10), text(2, 10), image(3, 10), text(4, 10))
        assertEquals(
            "条数超 2 ⇒ 最旧两条，不分类型",
            listOf(1L, 2L),
            ClipboardDb.favoriteOverflowIds(rows, maxItems = 2, maxBytes = 1000, maxImageBytes = 1000),
        )
    }

    @Test
    fun 条数与字节同时超限各自回落() {
        // 条数上限 4（超 1）+ 文本字节上限 150（文本 300）：最旧的图片满足条数，随后只删文本
        val rows = listOf(image(1, 10), text(2, 100), image(3, 10), text(4, 100), text(5, 100))
        assertEquals(
            listOf(1L, 2L, 4L),
            ClipboardDb.favoriteOverflowIds(rows, maxItems = 4, maxBytes = 150, maxImageBytes = 1000),
        )
    }

    @Test
    fun 非正上限视为不限制() {
        val rows = listOf(image(1, 50 * mb), text(2, 50 * mb))
        assertEquals(emptyList<Long>(), ClipboardDb.favoriteOverflowIds(rows, 0, 0, 0))
        assertEquals(
            "省略图片上限 = 不按图片字节淘汰（只为纯文本用例保留）",
            emptyList<Long>(),
            ClipboardDb.favoriteOverflowIds(listOf(image(1, 50 * mb)), 0, 1),
        )
    }

    @Test
    fun 收藏裁剪按两本账查询并传入图片预算() {
        val body = TestSources.blockAfter(TestSources.codeSource("ClipboardDb.kt"), "private fun trimFavorites(): Int")
        assertTrue(
            "淘汰必须带上图片预算（漏传 = 收藏图片无字节上界）",
            "favoriteOverflowIds(favRows, maxItems, maxBytes, maxImageBytes)" in body,
        )
        assertTrue(
            "图片预算取图片体积上限与收藏总量/4 的较小者",
            "val maxImageBytes = minOf(prefs.imageMaxBytes, prefs.favoriteMaxBytes)" in body,
        )
        assertTrue(
            "聚合快筛的文本字节不得再含图片体积",
            "SUM(CASE WHEN content_type = ? THEN 0 ELSE LENGTH(encrypted_content) END)" in body,
        )
        assertTrue(
            "聚合快筛要单独汇总图片字节",
            "SUM(CASE WHEN content_type = ? THEN image_bytes ELSE 0 END)" in body,
        )

        // L-1564：冷启动首见只记 timestamp 基线，不读取或补录旧剪贴板内容
        val ctrlSrc = TestSources.codeSource("ClipboardController.kt")
        assertTrue(
            "ClipboardController 须维护 baselineCaptured 标记",
            "private var baselineCaptured = false" in ctrlSrc,
        )
        val startBody = TestSources.blockAfter(ctrlSrc, "fun start()")
        assertTrue(
            "start() 须尝试记录 primaryClipDescription 基线时间戳",
            "clipboard.primaryClipDescription" in startBody && "baselineCaptured = true" in startBody,
        )
        val stopBody = TestSources.blockAfter(ctrlSrc, "fun stop()")
        assertTrue(
            "stop() 须重置 baselineCaptured 与 lastSeenTimestamp",
            "baselineCaptured = false" in stopBody && "lastSeenTimestamp = 0L" in stopBody,
        )
        val catchUpBody = TestSources.blockAfter(ctrlSrc, "fun catchUpIfMissed()")
        assertTrue(
            "catchUpIfMissed() 未建基线且无漏采标记时只记录 timestamp 并提前返回",
            "if (!baselineCaptured)" in catchUpBody && "if (!missedClipPending) return" in catchUpBody,
        )
    }

    // ── 3. 共用目录树的授权 ─────────────────────────────────────────────────

    @Test
    fun 目录授权只在无人引用时才还() {
        assertTrue("换目录、另一项不同 ⇒ 还", Prefs.shouldReleaseTree("A", "B", "C"))
        assertTrue("清除、另一项为空 ⇒ 还", Prefs.shouldReleaseTree("A", "", ""))
        assertFalse("另一项仍指向同一棵树 ⇒ 不还", Prefs.shouldReleaseTree("A", "B", "A"))
        assertFalse("清除但另一项仍用 ⇒ 不还", Prefs.shouldReleaseTree("A", "", "A"))
        assertFalse("没换 ⇒ 不还（会撤掉刚拿到的授权）", Prefs.shouldReleaseTree("A", "A", ""))
        assertFalse("旧值为空 ⇒ 无可还", Prefs.shouldReleaseTree("", "B", ""))
    }

    @Test
    fun 两个目录setter与设置页都查另一项引用() {
        val prefs = TestSources.codeSource("Prefs.kt")
        assertTrue(
            "图库目录 setter 要看导出目录",
            "if (shouldReleaseTree(old, value, clipExportTreeUri)) releaseTreePermission(old)" in prefs,
        )
        assertTrue(
            "导出目录 setter 要看图库目录",
            "if (shouldReleaseTree(old, value, galleryTreeUri)) releaseTreePermission(old)" in prefs,
        )
        assertFalse(
            "不得留下无条件释放的旧判据",
            "if (old.isNotEmpty() && old != value) releaseTreePermission(old)" in prefs,
        )
        val gallery = TestSources.blockAfter(
            TestSources.codeSource("GallerySettingsActivity.kt"),
            "private fun releaseTreePermission(raw: String)",
        )
        assertTrue("设置页自己的释放也要看导出目录", "Prefs.shouldReleaseTree(raw, \"\", Prefs(this).clipExportTreeUri)" in gallery)
        // 「第一张写不进 ⇒ 清导出目录」必须走 setter（setter 里才有引用判据），不得自己释放
        val history = TestSources.codeSource("ClipboardHistoryActivity.kt")
        assertTrue("清导出目录走 setter", "Prefs(this).clipExportTreeUri = \"\"" in history)
        assertFalse("历史页不得直接释放目录授权", "releasePersistableUriPermission" in history)
    }

    // ── 1. 敏感标记不设版本门 ───────────────────────────────────────────────

    @Test
    fun 敏感标记在所有系统版本上都要读() {
        val body = TestSources.blockAfter(
            TestSources.codeSource("ClipboardController.kt"),
            "private fun extractAndSave(",
        )
        assertTrue(
            "空安全读取 extras",
            "clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true" in body,
        )
        assertFalse("不得再按 API 33 设门", "SDK_INT" in body)
        val skipAt = body.indexOf("EXTRA_IS_SENSITIVE")
        val saveAt = body.indexOf("ClipboardStore.save(")
        assertTrue("敏感判断必须在写库之前", skipAt >= 0 && saveAt > skipAt)
    }

    // ── 4. 凭据不留痕清单覆盖全部加密凭据 ───────────────────────────────────

    @Test
    fun 不留痕清单覆盖全部用户凭据() {
        val prefs = TestSources.codeSource("Prefs.kt")
        val credentialProps = Regex("""var (\w+): String\s*\n\s*get\(\) = readCredential\(""")
            .findAll(prefs).map { it.groupValues[1] }.toList()
        // 自检：语音 11 + 翻译 9 + 百度 access_token
        assertTrue("应扫到 ≥21 个凭据属性，实际 ${credentialProps.size}", credentialProps.size >= 21)
        // 表达式体（`= listOf(...)`）没有花括号可配对：取到下一个函数为止
        val body = TestSources.window(
            TestSources.codeSource("CredentialTrace.kt"),
            "fun configuredValues(prefs: Prefs)",
            "fun purge(",
        )
        fun listed(prop: String) = Regex("""\bprefs\.$prop\b""").containsMatchIn(body)
        // 百度 access_token 是换取所得、用户不会复制它，不进清单
        val missing = credentialProps.filter { it != "baiduToken" && !listed(it) }
        assertEquals("这些凭据没进不留痕清单", emptyList<String>(), missing)
        for (voice in listOf(
            "xfAppId", "xfApiKey", "xfApiSecret", "oaiApiKey", "aliApiKey", "tencentSecretId",
            "tencentSecretKey", "azureSpeechKey", "baiduSpeechApiKey", "baiduSpeechSecretKey", "deepgramApiKey",
        )) {
            assertTrue("语音凭据 $voice 要进清单", listed(voice))
        }
    }
}
