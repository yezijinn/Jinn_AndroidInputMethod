package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剪贴板图片功能的守卫（2026-10-10 实施计划 §7）。
 *
 * 全部是纯 JVM 可测项：`MediaStore` / `GridView` / `commitContent` / 位图解码这些
 * 需要 Android 环境的行为靠真机验收（实施计划 §6 的十二项总表），这里钉的是
 * **纯函数、常量与源码形态**（形态钉的都是「回退之后单测依然全绿」的位置）。
 */
class ClipboardImageTest {

    // ── 哈希与文件名 ─────────────────────────────────────────

    @Test
    fun 图片哈希与文本哈希空间隔离() {
        val bytes = "hello".toByteArray()
        val img = ClipboardDb.imageHash(bytes)
        assertTrue("图片哈希必须带 img: 前缀", img.startsWith(ClipboardDb.IMAGE_HASH_PREFIX))
        // 同一字节序列：图片哈希 = 前缀 + 同一份 sha256 hex（两套哈希共用一个唯一索引，靠前缀隔离）
        assertEquals(ClipboardDb.IMAGE_HASH_PREFIX + ClipboardDb.stableHash("hello"), img)
        assertNotEquals("文本哈希是裸 hex，绝不能等于图片哈希", ClipboardDb.stableHash("hello"), img)
    }

    @Test
    fun 文件名由哈希派生且不含前缀与冒号() {
        val hash = ClipboardDb.IMAGE_HASH_PREFIX + "ab12"
        assertEquals("ab12", ClipboardImageFiles.stem(hash))
        assertEquals("ab12.enc", ClipboardImageFiles.encName(hash))
        assertEquals("ab12.thumb", ClipboardImageFiles.thumbName(hash))
        assertFalse("冒号不能进文件名", ClipboardImageFiles.encName(hash).contains(':'))
    }

    // ── 导出落点的可读路径（2026-10-11）───────────────────────

    /**
     * 回执里那句「位置：…」背后的映射（导出全部图片的落点）。
     *
     * 只有外部存储提供方的 id 是这个形态（`卷:相对路径`），所以调用方按 authority 收窄之后才用它；
     * 这里钉住两个方向：`primary` 说「内部存储」、其余卷说「外置存储」（拿不到卷标签时不猜「SD 卡」，
     * 猜错比笼统更糟 —— 用户会照着错的名字去找）。
     */
    @Test
    fun 外部存储的落点路径按卷与相对路径拼() {
        assertEquals(
            "内部存储/Download/剪贴板图片",
            ClipboardImageExport.externalStoragePath("primary:Download/剪贴板图片"),
        )
        assertEquals("内部存储", ClipboardImageExport.externalStoragePath("primary:"))
        assertEquals("外置存储/MyPhotos", ClipboardImageExport.externalStoragePath("1A2B-3C4D:MyPhotos"))
        // 相对路径两端的斜杠归一到没有
        assertEquals("内部存储/Pictures", ClipboardImageExport.externalStoragePath("primary://Pictures/"))
        // 不是这个提供方的形态（没有卷）：返回 null，让调用方回落到「提供方名 / 文件夹名」
        assertNull(ClipboardImageExport.externalStoragePath("no-volume-here"))
        assertNull(ClipboardImageExport.externalStoragePath(":leading"))
    }

    // ── 文件 GC ──────────────────────────────────────────────

    @Test
    fun 孤儿文件判定跳过保护窗内的新文件() {
        val now = 1_000_000L
        val existing = listOf(
            "a.enc" to (now - ClipboardImageFiles.GC_PROTECT_MS - 1),   // 老孤儿 ⇒ 删
            "b.thumb" to (now - 1_000),                                 // 保护窗内（可能在途写入）⇒ 留
            "c.enc" to (now - ClipboardImageFiles.GC_PROTECT_MS - 1),   // 在库内（keep）⇒ 留
        )
        assertEquals(listOf("a.enc"), ClipboardImageFiles.staleNames(existing, setOf("c.enc"), now))
    }

    // ── 预算淘汰（图片与文本各自独立） ────────────────────────

    @Test
    fun 图片预算淘汰最旧非收藏() {
        val rows = listOf(
            ClipboardRowSize(1, 10, favorite = false, image = true),
            ClipboardRowSize(2, 10, favorite = true, image = true),
            ClipboardRowSize(3, 10, favorite = false, image = true),
        )
        // 张数额度只按非收藏算（3 张里 1 张收藏、2 张非收藏，上限 2）⇒ 不删
        assertTrue(ClipboardDb.imageOverflowIds(rows, maxItems = 2, maxBytes = 0).isEmpty())
        // 非收藏 3 张、上限 2 ⇒ 从最旧开始删一条
        assertEquals(
            listOf(1L),
            ClipboardDb.imageOverflowIds(rows.map { it.copy(favorite = false) }, maxItems = 2, maxBytes = 0),
        )
        // 字节额度只按非收藏算（非收藏 10+10=20 ≤ 20）⇒ 不删；收藏的 10 不再计入额度
        assertTrue(ClipboardDb.imageOverflowIds(rows, maxItems = 0, maxBytes = 20).isEmpty())
        // 收藏自身超预算：非收藏额度不受影响（不删）
        val favHeavy = listOf(
            ClipboardRowSize(1, 100, favorite = true, image = true),
            ClipboardRowSize(2, 10, favorite = false, image = true),
            ClipboardRowSize(3, 10, favorite = false, image = true),
        )
        assertTrue(ClipboardDb.imageOverflowIds(favHeavy, maxItems = 0, maxBytes = 50).isEmpty())
        // 非收藏确实超预算（20 > 15）⇒ 只删最旧一条即落回，不得顺手删光
        assertEquals(listOf(2L), ClipboardDb.imageOverflowIds(favHeavy, maxItems = 0, maxBytes = 15))
        // 全是收藏 ⇒ 无可删（宁可超限也不删用户明确保留的内容）
        assertTrue(ClipboardDb.imageOverflowIds(rows.map { it.copy(favorite = true) }, 1, 1).isEmpty())
        // 收藏占满额度、只有刚采集那张是非收藏 ⇒ **不删**（2026-11-14 复核）：
        // 额度只按非收藏计，收藏是用户的显式保留、不占名额。原先按全部图片行计额度时，
        // 这个状态会删掉刚入库的那张，且没有任何日志 —— 用户看到「复制了，图库里没有」。
        // 上界仍然有界：非收藏 ≤ maxItems、收藏 ≤ favoriteMaxItems（硬顶 1000）。
        val filled = listOf(
            ClipboardRowSize(1, 10, favorite = true, image = true),
            ClipboardRowSize(2, 10, favorite = true, image = true),
            ClipboardRowSize(3, 10, favorite = false, image = true),
        )
        assertTrue(ClipboardDb.imageOverflowIds(filled, maxItems = 2, maxBytes = 0).isEmpty())
    }

    @Test
    fun 文本字节淘汰不碰图片行() {
        val rows = listOf(
            ClipboardRowSize(1, 10, favorite = false, image = true),   // 图片：文本预算跳过它
            ClipboardRowSize(2, 10, favorite = false),
        )
        assertEquals(listOf(2L), ClipboardDb.overflowIdsForByteBudget(rows, maxBytes = 5))
    }

    // ── 过滤维度 ─────────────────────────────────────────────

    @Test
    fun 图片过滤走内容类型维度而非分类标签() {
        val img = ClipboardFilter.of(ClipboardFilter.PSEUDO_IMAGE)
        assertNull("图片不是 category 取值（塞进 LIKE 体系会恒空）", img.category)
        assertFalse(img.favoritesOnly)
        assertEquals(ClipboardDb.CONTENT_TYPE_IMAGE, img.contentType)
        // 收藏伪分类仍走独立标签列；内容类型收窄到文本（收藏的图片在收藏分类的网格区里）
        val fav = ClipboardFilter.of(ClipboardFilter.PSEUDO_FAVORITE)
        assertTrue(fav.favoritesOnly)
        assertEquals(ClipboardDb.CONTENT_TYPE_TEXT, fav.contentType)
    }

    // ── 编解码纯函数 ─────────────────────────────────────────

    @Test
    fun 方向标记映射为顺时针旋转角度() {
        assertEquals(0, ClipboardImageCodec.rotationDegreesFor(0))
        assertEquals(0, ClipboardImageCodec.rotationDegreesFor(1))    // NORMAL
        assertEquals(180, ClipboardImageCodec.rotationDegreesFor(3))  // 倒置
        assertEquals(180, ClipboardImageCodec.rotationDegreesFor(4))
        assertEquals(90, ClipboardImageCodec.rotationDegreesFor(6))   // 竖拍最常见
        assertEquals(270, ClipboardImageCodec.rotationDegreesFor(8))
        assertEquals(0, ClipboardImageCodec.rotationDegreesFor(99))   // 非法值不崩
        val codec = TestSources.codeSource("ClipboardImageCodec.kt")
        assertTrue("入库宽高要按方向横竖对调",
            "rotationDegreesFor(exifOrientation(bytes)) % 180 == 90" in codec)
        assertTrue("缩略图要按方向摆正",
            "rotate(decoded, rotationDegreesFor(exifOrientation(bytes)))" in codec)
    }

    @Test
    fun 缩略图采样率是二的幂且不小于目标() {
        assertEquals(1, ClipboardImageCodec.sampleSizeFor(512, 384, 512))
        assertEquals(2, ClipboardImageCodec.sampleSizeFor(1024, 768, 512))
        // 4000 长边：/2=2000 ≥512 →2，/2=1000 ≥512 →4，/2=500 <512 停 ⇒ 4（解码后 1000px，∈[512,1024)）
        assertEquals(4, ClipboardImageCodec.sampleSizeFor(4000, 3000, 512))
        assertEquals("非法尺寸给 1（不崩）", 1, ClipboardImageCodec.sampleSizeFor(0, 0, 512))
        assertEquals("非法目标给 1", 1, ClipboardImageCodec.sampleSizeFor(100, 100, 0))
        // 采样路径只需原始宽高（sampleSizeFor 取长边，横竖对调无影响），不必解析 EXIF；
        // bounds() 保留方向对调给写 DB 宽高用，rotate 仍独立解析 EXIF。
        val codec = TestSources.codeSource("ClipboardImageCodec.kt")
        assertEquals("两条采样路径须走 rawBounds", 2, Regex.fromLiteral("= rawBounds(bytes)").findAll(codec).count())
        assertEquals("采样路径不得残留带 EXIF 的 bounds", 0, Regex.fromLiteral("= bounds(bytes)").findAll(codec).count())
        assertEquals("rawBounds 不得自带 EXIF", 3, Regex.fromLiteral("exifOrientation").findAll(codec).count())
    }

    // ── 数据层形态（读路径与裁剪口径） ────────────────────────

    @Test
    fun 图片行读路径不解密且内容为空串() {
        val src = TestSources.codeSource("ClipboardDb.kt")
        assertTrue("图片行必须有独立分支（不解密占位密文）", "if (contentType == CONTENT_TYPE_IMAGE)" in src)
        assertTrue("图片行的 content 恒为空串（搜索/渲染/备份/预算都当文本读它）", "content = \"\"," in src)
        assertTrue("图片分支必须填 ImageMeta", "image = ImageMeta(" in src)
        assertTrue("分页列清单必须带图片元数据列", "image_bytes, image_w, image_h, image_mime" in src)
    }

    @Test
    fun 文本裁剪只统计文本行且图片预算独立() {
        val src = TestSources.codeSource("ClipboardDb.kt")
        assertTrue(
            "条数裁剪按**非收藏**文本计数（额度只按非收藏算，收藏不占名额）",
            "countByContentType(CONTENT_TYPE_TEXT, TRIM_PRIORITY.first())" in src,
        )
        assertTrue("字节候选集跳过图片行", "if (row.image) continue" in src)
        assertTrue("图片预算独立成段", "private fun trimImages()" in src)
        assertTrue("收藏字节按行类型取真实体积", "CASE WHEN content_type = ?" in src)
        // 图片裁剪必须**只扫图片行**：这两条是「预算分离」的落脚点，缺一条就会退化成
        // 「文本/图片互相淘汰」（未来重构最容易被合并掉的地方）
        assertTrue("图片裁剪 SQL 必须限定内容类型", "WHERE content_type = ? " in src)
        assertTrue("图片裁剪必须绑定 IMAGE 常量", "arrayOf(CONTENT_TYPE_IMAGE)" in src)
    }

    @Test
    fun 图片入库失败要清文件且不留死行() {
        val src = TestSources.codeSource("ClipboardController.kt")
        assertTrue("入库失败必须删掉已写的文件", "ClipboardImageFiles.deleteFor(context, hash)" in src)
        assertTrue("入库成功后收孤儿", "ClipboardImageFiles.gc(context, db)" in src)
        // BUG.md L-1228：尺寸读不出（HEIC / AVIF）不再整条丢弃，与「缩略图写失败仍存原图」同一降级口径
        assertTrue(
            "尺寸读不出要按原字节入库",
            "if (size == null) Diagnostics.w(TAG, \"图片解不出尺寸，按原字节入库（网格显示灰块）\")" in src &&
                "width = size?.get(0) ?: 0" in src,
        )
        // 声明类型（可能为 null）一并传下去：判定与嗅探都在后台同一处做（BUG.md L-1288）
        assertTrue(
            "图片采集走长活池（不占短活队列）",
            "BackgroundIo.runLong { saveImageFromUri(uri, declared, skipIfExists) }" in src,
        )
        // 原子写不得先删目标：同一文件系统内 rename 直接替换已存在的目录项，先删会制造
        // 「目标不存在」的窗口，改名失败时旧图与新 tmp 同时失去（与索引缓存同一口径）。
        val files = TestSources.codeSource("ClipboardImageFiles.kt")
        assertTrue("图片原子写必须直接 renameTo 覆盖", "tmp.renameTo(file)" in files)
        assertFalse("图片原子写不得先删目标", "file.delete()" in files)
    }

    @Test
    fun 删除路径必须立即回收文件() {
        // 单条删除/转移：走 deleteFor（精准），**不能**只走 gc —— 10 分钟保护窗会把刚入的图
        // 当「在途写入」留在盘上（2026-10-10 真机实证：转移成功后 .enc/.thumb 仍在）
        val hist = TestSources.codeSource("ClipboardHistoryActivity.kt")
        assertTrue("历史页单条删除要精准删", "ClipboardImageFiles.deleteFor(this@ClipboardHistoryActivity, item.contentHash)" in hist)
        assertTrue("历史页转移成功要精准删", "ClipboardImageFiles.deleteFor(this, item.contentHash)" in hist)
        assertTrue(
            "历史页批量删除要用短保护窗",
            "ClipboardImageFiles.DELETE_GC_PROTECT_MS" in hist,
        )
        val panel = TestSources.codeSource("ClipboardPanelView.kt")
        assertTrue("面板单条删除要精准删", "ClipboardImageFiles.deleteFor(context, item.contentHash)" in panel)
        assertTrue("面板清空要用短保护窗", "ClipboardImageFiles.gc(context, db, ClipboardImageFiles.DELETE_GC_PROTECT_MS)" in panel)
        val ime = TestSources.codeSource("JinnIme.kt")
        assertTrue("IME 转移成功要精准删", "ClipboardImageFiles.deleteFor(this, item.contentHash)" in ime)
        assertTrue("启动 GC 保持长保护窗（在途写入兜底）", "ClipboardImageFiles.gc(this, db)" in ime)
    }

    @Test
    fun 存储占用页要单列剪贴板图片() {
        val src = TestSources.codeSource("StorageUsage.kt")
        assertTrue(
            "图片目录要单列（否则混进「其他」，用户看不到也管不了）",
            "ClipboardImageFiles.DIR_NAME" in src && "\"剪贴板图片\"" in src,
        )
    }

    @Test
    fun 采集分支前置于文本取文() {
        val src = TestSources.codeSource("ClipboardController.kt")
        val img = src.indexOf("handleImageClip(first, skipIfExists)")
        val txt = src.indexOf("ClipboardStore.itemTextResult(")
        assertTrue("两个分支都要在（图片分支 + 共用取文入口）", img in 0 until txt && txt > 0)
        // URI 与 text 可同时非空（文件管理器复制文件、部分应用复制文本给 content://）：
        // 有文本时必须先走文本，否则这类条目的可用文本被图片分支截走、非图片还会
        // 以 image/png 兜底落一条永久脏图片行。
        assertTrue(
            "有文本的条目不得进图片分支（文本优先）",
            "val hasText = !first.text.isNullOrEmpty() || !first.htmlText.isNullOrEmpty()" in src &&
                "if (!hasText && handleImageClip(first, skipIfExists)) return" in src,
        )
        // 只有 uri 的条目（文件管理器「复制」一个 .txt / .md）：声明为文本必须**交回文本路径**，
        // 否则历史里一条都不进，而同一份内容用功能面板「粘贴」却读得到 —— 两个入口结论相反。
        // 判据是**顺序**：若这段落在「记录图片已关闭」之后，关掉图片记录时仍会吞掉文本条目。
        val body = TestSources.blockAfter(src, "private fun handleImageClip(item: android.content.ClipData.Item, skipIfExists: Boolean = false)")
        val textual = body.indexOf("ClipboardStore.textualMime(declared) == true")
        val disabled = body.indexOf("imageCaptureEnabled")
        assertTrue("声明为文本的 URI 条目要交回文本路径", textual >= 0)
        assertTrue(
            "文本判定必须前置于「记录图片已关闭」（否则关图时连文本条目也吞掉）",
            textual in 0 until disabled,
        )
        assertTrue("采集侧读流必须走字节版带预算入口", "ClipboardStore.readBytesWithBudget(" in src)
    }

    // ── 界面层形态 ───────────────────────────────────────────

    @Test
    fun 面板与历史页的图片入口就位() {
        val panel = TestSources.codeSource("ClipboardPanelView.kt")
        assertTrue("面板要有图片分类键", "btnCategoryImage" in panel)
        // 图片不进文本列表（2026-10-11）：文本分类按 content_type='text' 取数，图片只在「图片」分类的网格里
        assertTrue("文本列表不再渲染图片占位行", "TEXT_IMAGE_PLACEHOLDER" !in panel)
        // 图片长按只出三个动作（转图库 / 收藏 / 删除）：复制与保存从菜单撤掉 ——
        // 点条目即上屏、转移已覆盖「存到相册」
        assertTrue(
            "面板图片长按只留转图库",
            "actionMove.visibility = if (isImage) View.VISIBLE else View.GONE" in panel,
        )
        assertTrue(
            "面板不再有复制 / 保存两个图片按钮",
            "actionCopy" !in panel && "actionSave" !in panel,
        )
        assertTrue(
            "面板四个动作的顺序：转图库、收藏、全文、删除",
            "val actions = listOf(actionMove, actionFavorite, actionFullText, actionDelete)" in panel,
        )
        val histMenu = TestSources.codeSource("ClipboardHistoryActivity.kt")
        // BUG.md L-1336：两处菜单**不同源是有意的** —— 面板三项（贴着输入法、点条目即上屏，复制 / 保存留在预览对话框），
        // 历史管理页五项（管理界面，多「复制到剪贴板 / 保存到相册」）。改动时别互相「对齐」。
        assertTrue(
            "历史页图片长按菜单要含复制 / 保存 / 转移",
            "entries.add(TEXT_IMAGE_COPY)" in histMenu &&
                "entries.add(TEXT_IMAGE_SAVE)" in histMenu &&
                "entries.add(TEXT_IMAGE_MOVE)" in histMenu,
        )
        assertTrue(
            "历史页的复制 / 保存要真的派发（不能只挂菜单）",
            "TEXT_IMAGE_COPY -> imageAction(item, ClipboardImageAction.Copy)" in histMenu &&
                "TEXT_IMAGE_SAVE -> imageAction(item, ClipboardImageAction.Save)" in histMenu,
        )
        // 「布局」键：图片分类下取代搜索（图片不进搜索，键位让给布局调节），可在面板内改每行张数 / 行高
        assertTrue("面板要有布局键", "btnLayout = tabButton(\"布局\")" in panel)
        assertTrue(
            "布局键只在图片分类露面",
            "btnLayout.visibility = if (imageMode) View.VISIBLE else View.GONE" in panel,
        )
        assertTrue("调节行改每行张数", "Prefs(context).galleryColumns = next" in panel)
        assertTrue("调节行改行高", "Prefs(context).galleryCellHeightDp = next" in panel)
        // BUG.md L-1239：分页取数必须与首屏同源过滤 —— 漏 contentType 会让第二页起图片混回文本列表
        assertTrue(
            "面板分页取数必须带内容类型",
            "cursor, ClipboardPrefs.of(context).panelPageItems," in panel &&
                "filter.category, filter.favoritesOnly, filter.contentType," in panel,
        )
        // BUG.md L-1240：收藏分类排除图片行后，网格必须能按收藏筛选，且有可见的切换入口
        assertTrue("网格取数要能吃收藏筛选", "null, favoritesOnly, ClipboardDb.CONTENT_TYPE_IMAGE" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        assertTrue("面板要有只看收藏切换", "toggleFavOnly()" in panel)
        assertTrue(
            "历史页也要有只看收藏切换",
            "text = if (imageFavOnly) TEXT_IMAGE_FAV_ALL else TEXT_IMAGE_FAV_ONLY" in
                TestSources.codeSource("ClipboardHistoryActivity.kt"),
        )
        // BUG.md L-1229 / L-1248 / L-1464：裁剪删掉图片行后回收密文文件；判据只看**实删的图片行数**
        // （trimImages 只淘汰非收藏图片，trimFavorites 只交回其中被实删的图片行），且跳出写锁异步跑
        val dbSrc = TestSources.codeSource("ClipboardDb.kt")
        assertTrue(
            "裁剪回收判据只看实删的图片行（两条淘汰路径之和）",
            "if (trimImages() + favImages > 0) scheduleImageGc()" in dbSrc,
        )
        assertTrue("回收跳出写锁异步跑", "BackgroundIo.runLong {" in dbSrc)
        assertTrue(
            "裁剪后要收孤儿文件",
            "ClipboardImageFiles.gc(" in dbSrc && "DELETE_GC_PROTECT_MS" in dbSrc,
        )
        // BUG.md L-1242：网格重载必须作废在飞查询（否则上一页结果并入新列表）
        // 同文件 stopWork() 也有 generation++（另有专门守卫），故只钉 show() 函数体；
        // 否则删掉 show() 的那处，本断言仍绿
        assertTrue(
            "网格重载要推进世代",
            "generation++" in TestSources.blockAfter(
                TestSources.codeSource("ClipboardImageGridView.kt"), "fun show(",
            ),
        )
        // BUG.md L-1249：写盘前登记在途哈希、gc 保留它，不再靠时间窗猜
        val filesSrc = TestSources.codeSource("ClipboardImageFiles.kt")
        assertTrue(
            "写盘要有在途登记与注销",
            "fun beginWrite(hash: String)" in filesSrc && "fun endWrite(hash: String)" in filesSrc,
        )
        assertTrue("gc 要保留在途文件", "for (hash in inFlight)" in filesSrc)
        assertTrue(
            "写盘流程成对注销",
            "ClipboardImageFiles.endWrite(hash)" in TestSources.codeSource("ClipboardController.kt"),
        )
        // BUG.md L-1244：历史页回前台要重读布局参数（列数原先只在 onCreate 读一次）
        assertTrue(
            "历史页回前台重读布局",
            "applyGridTuning()" in TestSources.codeSource("ClipboardHistoryActivity.kt"),
        )
        // BUG.md L-1251 / L-1299：空态按真因分文案（筛选态 / 取数失败），不能一律「暂无图片」
        assertTrue("空态按筛选态分文案", "favoritesOnly -> TEXT_EMPTY_FAV" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        assertTrue("失败态独立文案", "loadFailed && empty -> TEXT_LOAD_FAILED" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1255：空态文案不得点名该分支下隐藏的控件（「布局」只在图片分类可见）
        assertTrue("空态不点名隐藏控件", "点上方「布局」" !in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1254：先清空 items 再读布局（否则 applyTuning 按旧数据重建、白解一屏）
        assertTrue("先清空再读布局", "items = ArrayList()\n        applyTuning()" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1243：布局 ± 只重排（rerender），不重新取数
        assertTrue("布局调节只重排", "imageGrid.rerender()" in
            TestSources.codeSource("ClipboardPanelView.kt"))
        // BUG.md L-1256：切到收藏分类不重复 show 条带
        assertTrue("切分类不重复取条带", "refreshFavStrip = false" in
            TestSources.codeSource("ClipboardPanelView.kt"))
        // BUG.md L-1253：历史页停止时收尾收藏条带
        assertTrue("历史页停止要收尾条带", "favImageGrid.stopWork()" in
            TestSources.codeSource("ClipboardHistoryActivity.kt"))
        // BUG.md L-1245：缩略图缓存键要含目标尺寸
        assertTrue("缓存键带目标尺寸", "private fun keyOf(hash: String, targetPx: Int)" in
            TestSources.codeSource("ClipboardThumbLoader.kt"))
        // BUG.md L-1390：剪贴板缩略图池对齐图库池 —— 在途去重 + 提交被拒也要清标记
        // ⚠ 必须钉「移除」：只加不删会让该 key 永远排不进去（比重复解码更糟）
        val thumb = TestSources.codeSource("ClipboardThumbLoader.kt")
        assertTrue("同张图要防重复提交", "inFlight.add(key)" in thumb)
        assertTrue("解码完成要清在途标记", "inFlight.remove(key)" in thumb)
        assertTrue("提交被拒也要清在途标记", "inFlight.remove(key)\n" in thumb ||
            Regex("""onFailure[\s\S]{0,200}inFlight\.remove\(key\)""").containsMatchIn(thumb))
        // 失败收尾也必须回主线程：登记在 UI 线程，跨线程清表会与 computeIfAbsent 交错，
        // 留下一条永不投递的回调（第 77 轮审计）
        assertTrue(
            "失败分支必须回主线程收尾",
            Regex("""else \{[\s\S]{0,200}uiHandler\.post \{""").containsMatchIn(thumb),
        )
        // 解码线程要降后台优先级（与图库池同款），且低内存档把缓存折半
        assertTrue("解码线程降后台优先级", "THREAD_PRIORITY_BACKGROUND" in thumb)
        assertTrue("缓存按机型折半", "DeviceTier.budget(context, THUMB_CACHE_BYTES" in thumb)
        // BUG.md L-1257：回收按待跑计数合并，跑完再判一次
        assertTrue("回收按计数合并", "pendingGc.getAndSet(0)" in
            TestSources.codeSource("ClipboardDb.kt"))
        // BUG.md L-1259：过期回调只 return（不复位共享 loading）；游标在主线程抓快照
        assertTrue("过期回调不复位共享状态", "if (gen != generation) return@post" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        assertTrue("游标抓快照", "val cursorNow = cursor" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1262：stopWork 不再清共享缓存（缓存按字节上限自淘汰）
        assertTrue("停止工作不清共享缓存", "ClipboardThumbLoader.clearCache()" !in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1263：解码目标用实测格宽（与布局同源）
        assertTrue("解码目标用实测格宽", "minOf(cellWidthPx(), cellHeightPx)" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1260：写操作后重取条带（判据不再借用「是否重置页码」）
        assertTrue("条带写操作后重取", "if (stripMode) favImageGrid.show(favGridTraceId, favoritesOnly = favMode)" in
            TestSources.codeSource("ClipboardHistoryActivity.kt"))
        // 离开条带分类必须作废在途网格加载：onDataChanged 读的是**回调时刻**的分类字段，
        // 切到「全部」（偏好关）时命中 null 守卫，会把刚隐掉的条带又翻回 VISIBLE。
        // stopWork 只升代际 + 放开 loading，不清共享缓存（L-1262）。
        val panelCode = TestSources.codeSource("ClipboardPanelView.kt")
        val selectBody = TestSources.blockAfter(panelCode, "private fun selectCategory(category: String?)")
        val panelStrip = TestSources.window(selectBody, "if (stripMode)", "refresh(resetScroll = true")
        assertTrue(
            "面板离开条带分类要作废在途网格加载",
            "imageGrid.stopWork()" in panelStrip,
        )
        assertTrue("面板条带分支仍要正常 show", "imageGrid.show(" in panelStrip)
        val histCode = TestSources.codeSource("ClipboardHistoryActivity.kt")
        val histStrip = TestSources.window(
            histCode,
            "favImageGrid.visibility = if (stripMode) View.VISIBLE else View.GONE",
            "clampPageIndex()",
        )
        assertTrue(
            "历史页离开条带分类要作废在途网格加载",
            "favImageGrid.stopWork()" in histStrip,
        )
        assertTrue("历史页条带分支仍要正常 show", "favImageGrid.show(" in histStrip)
        // 「全部」分组的条带由偏好决定（设置项「图片显示在「全部」分组」，默认关）：
        // 关时图片行以序号占位留在列表里，条带不再露面（2026-10-12）
        assertTrue("历史页全部分组条带受偏好控制",
            "val stripMode = favMode || (category == null && imageInAll)" in
                TestSources.codeSource("ClipboardHistoryActivity.kt"))
        assertTrue("面板全部分组条带受偏好控制",
            "val stripMode = favMode || (category == null && !imageRowsInAll())" in
                TestSources.codeSource("ClipboardPanelView.kt"))
        assertTrue("面板条带重取同受偏好控制",
            "category == null && !imageRowsInAll()" in TestSources.codeSource("ClipboardPanelView.kt"))
        // 「有图片、无文本」时列表空态要与图片网格同源：说「暂无记录」会和眼前的网格自相矛盾
        assertTrue("历史页空态要区分只有图片的情形",
            "TEXT_EMPTY_TEXT_ONLY" in TestSources.codeSource("ClipboardHistoryActivity.kt"))
        assertTrue("面板空态要区分只有图片的情形",
            "TEXT_EMPTY_TEXT_ONLY" in TestSources.codeSource("ClipboardPanelView.kt"))
        // 「是否有图」必须与列表同一次取数：放网格的异步回调里更新，空态会先读到上一次的旧值
        assertTrue("历史页的图片有无与列表同源",
            "val stripImages = when (category)" in TestSources.codeSource("ClipboardHistoryActivity.kt"))
        // 「是否有图」必须与列表同一次取数；且面板侧这两次 count 落在列表 runCatching 之外，
        // 必须自己兜住异常 —— 否则 loadingPage 永久卡 true，翻页与续扫全被静默拦死
        assertTrue("面板的图片有无与列表同源且自兜异常",
            "val stripImages = runCatching {" in TestSources.codeSource("ClipboardPanelView.kt"))
        // ── 「图片显示在「全部」分组」偏好（2026-10-12）──
        // 默认关 ⇒ 「全部」列表里图片行以**序号占位**出现（点它不弹框 / 不粘贴），条带让位
        val prefsSrc = TestSources.codeSource("ClipboardPrefs.kt")
        assertTrue("偏好必须默认关（仅「图片」分组）",
            "boolOr(KEY_IMAGE_IN_ALL_GROUP, false)" in prefsSrc)
        val histSrc = TestSources.codeSource("ClipboardHistoryActivity.kt")
        val panelSrc = TestSources.codeSource("ClipboardPanelView.kt")
        // 偏好**关闭**（默认）时列表要含图片行 → 渲染成占位；条带让位。方向钉死：
        // 写反了占位行根本不出现，而「有图片行」正是这条偏好的默认口径
        assertTrue("历史页全部分组在偏好关闭时纳入图片行",
            "category == null && !imageInAll -> null" in histSrc)
        assertTrue("历史页图片行渲染占位", "holder.content.text = TEXT_IMAGE_ROW_PLACEHOLDER" in histSrc)
        // 图片行不做文本动作：点击只提示（多选态下只切换勾选），绝不走到内容对话框
        assertTrue(
            "历史页图片行不做文本动作",
            "if (item.image != null) {" in histSrc &&
                "return@setOnClickListener" in histSrc &&
                "showContentDialog(item)" in histSrc,
        )
        // 占位行不给任何操作：点与长按都只提示「去「图片」分组操作」，长按必须消费事件
        assertTrue("历史页占位行点 / 长按只提示", "message(TEXT_IMAGE_ROW_HINT)" in histSrc)
        assertTrue("历史页占位行长按要消费事件", "return@setOnLongClickListener true" in histSrc)
        assertTrue("面板占位行点 / 长按只提示", "TEXT_IMAGE_ROW_HINT" in panelSrc)
        assertTrue(
            "两处占位行提示文案必须同名同值",
            "const val TEXT_IMAGE_ROW_HINT = \"请在「图片」分组里操作\"" in histSrc &&
                "const val TEXT_IMAGE_ROW_HINT = \"请在「图片」分组里操作\"" in panelSrc,
        )
        assertTrue("面板图片行渲染占位", "holder.content.text = TEXT_IMAGE_ROW_PLACEHOLDER" in panelSrc)
        // 占位行：点击与长按都不给操作，只走宿主提示（hint → Listener.onHint → IME.toast）
        assertTrue(
            "面板占位行点击 / 长按都只提示",
            "hint(TEXT_IMAGE_ROW_HINT)" in panelSrc && "private fun hint(msg: String)" in panelSrc,
        )
        // 防回归：占位行的防护必须留在**列表入口** —— 写进 showItemMenu 会把「图片」分类网格的
        // 长按一起挡掉（2026-10-12 修过的真缺陷：菜单整个不弹）
        assertTrue(
            "面板占位行防护在列表入口",
            "if (it.image != null) {" in panelSrc &&
                "return@setOnItemLongClickListener true" in panelSrc,
        )
        assertFalse(
            "防护不得回到 showItemMenu（那会连图片网格的长按一起挡掉）",
            "private fun showItemMenu(item: ClipboardDb.Item) {\n        if (item.image != null)" in panelSrc,
        )
        // 提示必须走宿主通道：面板裸弹 Toast 会在窗口切换瞬间抛 BadTokenException（L-686）；
        // listener 缺失时的本地兜底也必须包 runCatching
        assertTrue(
            "面板本地兜底 Toast 必须包 runCatching",
            "runCatching {" in panelSrc && "android.widget.Toast.makeText(context, msg" in panelSrc,
        )
        assertTrue(
            "键盘 View 要把提示转发给 IME",
            "override fun onHint(msg: String)" in TestSources.codeSource("PinyinKeyboardView.kt"),
        )
        assertTrue(
            "IME 要用自己那层 toast 出提示",
            "override fun onHint(msg: String)" in TestSources.codeSource("JinnIme.kt"),
        )
        // 面板三处取数（首屏 / 分页 / 续扫）必须同源：BUG-1239 的教训 —— 漏一处会让
        // 第二页起图片行混回文本列表。全部调用都过 filterFor 才算同源
        assertEquals("面板三处取数都走 filterFor", 3, Regex("filterFor\\(category\\)").findAll(panelSrc).count())
        assertTrue("两处占位文案必须同名同值",
            "const val TEXT_IMAGE_ROW_PLACEHOLDER = \"图片仅显示在「图片」分组\"" in histSrc &&
                "const val TEXT_IMAGE_ROW_PLACEHOLDER = \"图片仅显示在「图片」分组\"" in panelSrc)
        // ── 「收藏图片时移到图库目录」偏好（2026-10-12）──
        assertTrue("收藏移出偏好必须默认关（默认加密存储）",
            "boolOr(KEY_FAV_IMAGE_MOVE_OUT, false)" in prefsSrc)
        val exportSrc = TestSources.codeSource("ClipboardImageExport.kt")
        // 关键不变量：写外部**成功**才删历史（行 + 两个文件）—— 没写成功就删是不可恢复的数据丢失
        assertTrue("移出成功才删历史行", "db.deleteAnyByIds(listOf(item.id))" in histSrc)
        assertTrue(
            "移出成功才删历史文件",
            "ClipboardImageFiles.deleteFor(this, item.contentHash)" in histSrc,
        )
        assertTrue("没移成要按加密方式收藏（动作不白做）", "db.setFavorite(item.id, true)" in histSrc)
        assertTrue("不得再保留「只删密文、留行」的旧路径", "moveOutForFavorite" !in exportSrc)
        // 图片上屏兜底：写剪贴板后替宿主触发一次粘贴（只认系统级粘贴的宿主才能一步到位），
        // 提示同时给长按出口 —— performContextMenuAction 的返回值多数宿主恒为 true，不可当成功
        val imeSrc = TestSources.codeSource("JinnIme.kt")
        assertTrue("兜底要替宿主触发粘贴", "performContextMenuAction(android.R.id.paste)" in imeSrc)
        assertTrue(
            "兜底提示要给出长按出口",
            "TEXT_IMAGE_COPIED = \"已复制到剪贴板（未自动上屏时请在输入框长按粘贴）\"" in imeSrc,
        )
        assertTrue("宿主拒收也要兜底", "宿主拒收，退回剪贴板" in imeSrc)
        assertTrue("历史页收藏图片走移出路径", "toggleImageFavorite(item)" in histSrc)
        // 预览框（showImageDialog）的「收藏」也必须同源（2026-10-12）：原先直连 setFavorite ——
        // 开着「收藏图片时移到图库目录」时，同一个「收藏」在预览框里不移出、在长按菜单里才移出
        val previewFav = histSrc.indexOf(
            "addBtn(rowManage, if (item.isFavorite) TEXT_UNFAVORITE else TEXT_FAVORITE) {",
        )
        assertTrue("预览框收藏按钮必须还在（防误删）", previewFav > 0)
        assertTrue(
            "预览框收藏必须走 toggleImageFavorite（不得直连 setFavorite）",
            histSrc.substring(previewFav, (previewFav + 400).coerceAtMost(histSrc.length))
                .contains("toggleImageFavorite(item)"),
        )
        assertTrue("面板收藏图片走移出路径",
            "ClipboardPrefs.of(context).favoriteImageMoveOut" in panelSrc &&
                "favoriteImageMoveOut(item)" in panelSrc)
        assertTrue("未绑定要引导去绑定（历史页有弹框、去向是图库设置页）",
            "TEXT_IMAGE_FAV_NEED_BIND" in histSrc && "GallerySettingsActivity::class.java" in histSrc)
        // 原图读不出一律报「不可用」（BUG.md L-1363 / L-1532）：真移出成功时行会被删，
        // 存活行只可能是半删损坏态；历史页两处读图失败提示都必须走 TEXT_IMAGE_UNAVAILABLE。
        val movedOutSrc = TestSources.codeSource("ClipboardImageFiles.kt")
        assertFalse("损坏态不得再冒充已移出（isMovedOut 判据必须移除）",
            "fun isMovedOut" in movedOutSrc)
        assertFalse("历史页不得再出现「已移出」死分支常量",
            "TEXT_IMAGE_MOVED_OUT" in histSrc)
        assertTrue("历史页读图失败必须报不可用",
            "message(TEXT_IMAGE_UNAVAILABLE)" in histSrc)
        // 只钉「至少一处」不够：三处失败出口任一改回「已移出」语义（哪怕换成新常量名）仍会绿。
        // 钉死三处全走不可用，旧判据以任何名字复活都会让计数掉到 2 而红。
        assertEquals("历史页三处读图失败出口必须全报不可用（含收藏移出失败）",
            3, Regex("message\\(TEXT_IMAGE_UNAVAILABLE\\)").findAll(histSrc).count())
        // BUG.md L-1261：条带随布局重排（同一屏两个网格同源）
        assertTrue("条带随布局重排", "favImageGrid.rerender()" in
            TestSources.codeSource("ClipboardHistoryActivity.kt"))
        // BUG.md L-1264：解码失败要留痕（灰块的三种原因分得清）
        assertTrue("解码失败留痕", "缩略图解码失败" in
            TestSources.codeSource("ClipboardThumbLoader.kt"))
        // BUG.md L-1265：首屏装不满时要自动续取（否则滚动事件不产生 ⇒ 第二页永远不取）
        assertTrue("首屏装不满自动续取", "column.height <= scroll.height" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1266：宽度变化要按新宽度重算列数（并走 rerender 保滚动位置）
        assertTrue("宽度变化重算列数", "applyTuning()\n                if (items.isNotEmpty()) rerender()" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1267：「只看收藏」筛选态要随实例状态一起存
        assertTrue("筛选态随实例保存", "outState.putBoolean(STATE_IMAGE_FAV, imageFavOnly)" in
            TestSources.codeSource("ClipboardHistoryActivity.kt"))
        // stopWork 作废在飞任务时，必须一并放开「正在取数」的闸。
        // 在飞的取数回调判到代际过期就 return（那条纪律不能破），不复位的话这个实例在下次
        // show() 之前一直停在 loading=true，滚动续取与 fillViewport 全被挡住 ——
        // 「下次 show() 会复位」是隐式依赖，show() 一旦加早退就变成「后面的图够不着」
        val grid = TestSources.codeSource("ClipboardImageGridView.kt")
        val stopWork = TestSources.blockAfter(grid, "fun stopWork()")
        assertTrue("stopWork 必须推进代际", "generation++" in stopWork)
        assertTrue("stopWork 必须放开 loading 闸", "loading = false" in stopWork)
        assertFalse("stopWork 仍不得清缩略图缓存（缓存是进程级共享的，见 L-1262）", "clearThumbCache" in stopWork ||
            "ThumbLoader.clear(" in stopWork)
        // BUG.md L-1268：页面停止后到达的回调要丢弃
        // BUG.md L-1268：页面停止后到达的回调要丢弃
        // （判据取意图 —— 条件里必须仍含 `stopped` 与同一返回标签，允许并列世代令牌等新增条件）
        assertTrue(
            "停止后丢弃回调",
            Regex("""if \(stopped(\s*\|\|[^\n]*)?\) return@runOnUiThread""")
                .containsMatchIn(TestSources.codeSource("ClipboardHistoryActivity.kt")),
        )
        // BUG.md L-1269：重排后同样要复检「是否填满」（同一根因的第二条路径）
        assertTrue("重排后复检填满", "fillViewportIfNeeded(generation)" in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1270：续页判据不得再用「已加载集合为空」（与取数侧「扫过的行数」同源）
        assertTrue("续页判据不用集合为空", "exhausted || loading || items.isEmpty()" !in
            TestSources.codeSource("ClipboardImageGridView.kt"))
        // BUG.md L-1271：ClipboardPrefs 的读侧一律走 *Or 收口（裸读只允许出现在收口函数内部）
        val cp = TestSources.codeSource("ClipboardPrefs.kt")
        assertTrue("偏好读侧收口函数就位", "private fun intOr(key: String, def: Int): Int" in cp &&
            "private fun boolOr(key: String, def: Boolean): Boolean" in cp)
        assertTrue(
            "裸读只剩收口函数内部",
            cp.split("sp.getInt(").size == 2 && cp.split("sp.getBoolean(").size == 2,
        )
        // BUG.md L-1272：后台任务被拒要留痕
        assertTrue("任务被拒留痕", "private fun rejected(pool: String" in
            TestSources.codeSource("BackgroundIo.kt"))
        // BUG.md L-1273：端口写侧也要钳位（与其余数值项同口径）
        assertTrue("端口写侧钳位", "putInt(KEY_PORT, value.coerceIn(1, 65535))" in
            TestSources.codeSource("Prefs.kt"))
        val hist = TestSources.codeSource("ClipboardHistoryActivity.kt")
        assertTrue("历史页要有图片 chips", "FILTER_IMAGE to \"图片\"" in hist)
        assertTrue("历史页要有网格", "R.id.hist_grid" in hist)
        assertTrue("历史页文本列表不再渲染图片占位行", "TEXT_IMAGE_PLACEHOLDER" !in hist)
        assertTrue("历史页要有导出全部图片", "TEXT_IMAGE_EXPORT_ALL" in hist)
        assertTrue("历史页要有删图片", "deleteByContentType" in hist)
        assertTrue("删图片后要收文件", "ClipboardImageFiles.gc" in hist)
    }

    @Test
    fun 图片视图都已挂载到各自容器() {
        val panel = TestSources.codeSource("ClipboardPanelView.kt")
        // 网格挂到列表**之前**：收藏分组是「网格在上、文本列表在下」（BUG.md L-1250）
        assertTrue("网格要挂进面板且位于列表之前", "imageGrid, indexOfChild(listView)," in panel)
        assertTrue("网格回调要绑定", "ClipboardImageGridView.Listener" in panel)
        val hist = TestSources.codeSource("ClipboardHistoryActivity.kt")
        assertTrue("历史页网格要绑定适配器", "grid.adapter = gridAdapter" in hist)
        assertTrue("历史页图片动作组就位", "private fun imageAction(" in hist)
        assertTrue("历史页预览与菜单就位", "private fun showImageDialog(" in hist && "private fun showImageMenu(" in hist)
        assertTrue("历史页导出全部图片就位", "private fun exportAllImages()" in hist)
        val page = TestSources.codeSource("ClipboardCustomizeActivity.kt")
        assertTrue("图片容量卡片要挂上", "PageStyle.addCard(list, card4)" in page)
        assertTrue("记录图片开关要挂上", "makeSwitch(TEXT_IMAGE_ENABLED" in page)
        val ime = TestSources.codeSource("JinnIme.kt")
        assertTrue("IME 图片上屏就位", "private fun pasteClipboardImage(" in ime)
        assertTrue("IME 图片动作就位", "private fun handleClipboardImageAction(" in ime)
        assertTrue("启动 GC 就位", "ClipboardImageFiles.deleteMissingRows(this, db)" in ime)
    }

    @Test
    fun 网格走共享缩略图加载器并做身份校验() {
        val grid = TestSources.codeSource("ClipboardImageGridView.kt")
        assertTrue("要复用图库布局偏好", "prefs.galleryColumns" in grid && "galleryCellHeightDp" in grid)
        assertTrue("缩略图走共享加载器", "ClipboardThumbLoader.load(context, key, targetPx)" in grid)
        assertTrue("回调要按 hash 校验（cell 复用会串图）", "cell.tag == hash" in grid)
        assertTrue("网格要有收藏角标", "TEXT_FAVORITE" in grid)
        assertTrue("取数只看图片", "ClipboardDb.CONTENT_TYPE_IMAGE" in grid)
        val hist = TestSources.codeSource("ClipboardHistoryActivity.kt")
        assertTrue("历史页网格也要校验身份", "cell.tag == hash" in hist)
        assertTrue("历史页网格也走共享加载器", "ClipboardThumbLoader.load(" in hist)
        assertTrue(
            "历史页网格的点击/长按必须走 GridView 的 item 监听（cell 自己 clickable 时本机收不到手势）",
            "grid.setOnItemClickListener" in hist && "grid.setOnItemLongClickListener" in hist,
        )
        assertTrue("网格 cell 不得自挂点击监听", "cell.setOnClickListener" !in hist)
        val loader = TestSources.codeSource("ClipboardThumbLoader.kt")
        assertTrue("缩略图必须先解密（密文落盘）", "ClipboardCrypto.decryptBytes(enc)" in loader)
    }

    /**
     * 图片网格重载必须显式声明筛选态（`BUG.md` L-1258）。
     *
     * `show()` 一旦保留默认值 `favoritesOnly = false`，写操作（删除 / 收藏 / 清空）的回调漏传
     * 就会把「只看收藏」悄悄切回全部图片，而调用点的意图在签名里看不出来 —— 默认值在多入口控件上
     * 最容易漏，去掉默认值让编译器逼每个调用点表态。
     */
    @Test
    fun 图片网格重载必须显式声明筛选态() {
        val grid = TestSources.codeSource("ClipboardImageGridView.kt")
        assertTrue(
            "show() 的 favoritesOnly 不得留默认值",
            "fun show(traceId: String, favoritesOnly: Boolean) {" in grid,
        )
        assertFalse(
            "show() 签名里不得再出现 favoritesOnly 的默认值",
            "favoritesOnly: Boolean = false" in grid,
        )
    }

    @Test
    fun 图片模式不被文本列表路径抢回前台() {
        val panel = TestSources.codeSource("ClipboardPanelView.kt")
        assertTrue(
            "面板空态在图片模式下必须让位（收藏/删除的异步回调会走 updateEmpty）",
            "if (inImageMode()) return" in panel,
        )
        assertTrue(
            "面板清空在图片模式下要刷新网格并收文件（refresh 只刷文本列表）",
            "if (imageMode) imageGrid.show(tid, favoritesOnly = imageFavOnly)" in panel,
        )
        assertTrue(
            "布局调节行只在图片分类展开（切走要收起）",
            "if (!imageMode) tuneRow.visibility = View.GONE" in panel,
        )
        val page = TestSources.codeSource("ClipboardCustomizeActivity.kt")
        assertTrue(
            "自定义页要有缩略图布局项（与图库 / 面板同一对参数，走草稿）",
            "TEXT_LAYOUT_COLUMNS" in page && "draft = draft.copy(galleryColumns = it)" in page,
        )
        val hist = TestSources.codeSource("ClipboardHistoryActivity.kt")
        assertTrue(
            "历史页要按分类切网格可见性",
            "grid.visibility = if (imageMode) View.VISIBLE else View.GONE" in hist,
        )
        assertTrue("历史页进图片分类要退出多选（图片分类不提供多选）", "multiSelect = false" in hist)
        assertTrue(
            "图片分类要收起搜索行（搜索范围只有文本，留着只会给出「暂无图片」）",
            "searchRow.visibility = if (imageMode) View.GONE else View.VISIBLE" in hist,
        )
        assertTrue(
            "切进图片分类要清掉残留关键词（否则图片全被关键词滤掉）",
            "if (category == FILTER_IMAGE && keyword.isNotEmpty())" in hist,
        )
    }

    @Test
    fun 搜索与配置备份都排除图片() {
        val searchSrc = TestSources.codeSource("SearchPanelView.kt")
        val pageCall = TestSources.window(
            searchSrc,
            "val page = db.recentPageAfter(",
            "for (item in page.items)",
        )
        assertTrue(
            "搜索窗口必须按文本类型取页（结构钉，L-1241）",
            "contentType = ClipboardDb.CONTENT_TYPE_TEXT" in pageCall,
        )
        assertTrue(
            "判据串必须仍能在剥注释源码里找到（L-1241 自检）",
            "contentType = ClipboardDb.CONTENT_TYPE_TEXT" in searchSrc,
        )
        assertTrue(
            "配置备份只导文本（图片不进备份）",
            "ClipboardDb.CONTENT_TYPE_TEXT," in TestSources.codeSource("ConfigBackupManager.kt"),
        )
    }

    @Test
    fun 自动备份三域都排除图片目录() {
        for (name in listOf("backup_rules.xml", "data_extraction_rules.xml")) {
            val xml = TestSources.codeOf(
                TestSources.rawSource("src/main/res/xml/$name", "app/src/main/res/xml/$name"),
            )
            assertTrue("$name 必须排除 filesDir/clipboard/", "path=\"clipboard/\"" in xml)
        }
        // data_extraction_rules 里云备份与设备迁移两个域各有一份清单
        val extraction = TestSources.codeOf(
            TestSources.rawSource(
                "src/main/res/xml/data_extraction_rules.xml",
                "app/src/main/res/xml/data_extraction_rules.xml",
            ),
        )
        assertEquals(
            "云备份 + 设备迁移都要排（只排一处会让敏感图上云）",
            2,
            Regex("""path="clipboard/" """.trim()).findAll(extraction).count(),
        )
    }

    // ── 偏好与动作能力 ───────────────────────────────────────

    @Test
    fun 图片偏好常量与键就位() {
        assertEquals(300, ClipboardPrefs.DEFAULT_IMAGE_MAX_ITEMS)
        assertEquals(20, ClipboardPrefs.DEFAULT_IMAGE_ITEM_MB)
        assertEquals(200, ClipboardPrefs.DEFAULT_IMAGE_TOTAL_MB)
        assertTrue(
            "上界必须容得下默认值",
            ClipboardPrefs.MAX_IMAGE_ITEMS_CAP > ClipboardPrefs.DEFAULT_IMAGE_MAX_ITEMS,
        )
        val prefs = TestSources.codeSource("ClipboardPrefs.kt")
        // 三项都要钳位（读侧 + 写侧 + 备份导入侧同一组上下界）：漏钳位会让备份包里的越界值
        // 直接进库（导入是他机文件，属不可信输入）
        assertTrue("张数上限必须钳位", "coerceIn(1, MAX_IMAGE_ITEMS_CAP)" in prefs)
        assertTrue("体积上限必须钳位", "coerceIn(MIN_IMAGE_TOTAL_MB, MAX_IMAGE_TOTAL_MB)" in prefs)
        assertTrue("单张上限必须钳位", "coerceIn(MIN_IMAGE_ITEM_MB, MAX_IMAGE_ITEM_MB)" in prefs)
        for (key in listOf(
            "KEY_IMAGE_ENABLED", "KEY_IMAGE_MAX_ITEMS", "KEY_IMAGE_MAX_TOTAL_MB", "KEY_IMAGE_MAX_ITEM_MB",
        )) {
            assertTrue("$key 必须进备份导出", "out[$key]" in prefs)
            assertTrue("$key 必须进备份导入", "KEY_IMAGE_MAX_TOTAL_MB ->" in prefs || "$key ->" in prefs)
        }
        assertTrue("原子保存要含图片键", "editor.putBoolean(KEY_IMAGE_ENABLED" in prefs)
    }

    @Test
    fun 自定义页只写草稿不直接落盘() {
        val page = TestSources.codeSource("ClipboardCustomizeActivity.kt")
        assertTrue("图片参数要有卡片与开关", "TEXT_IMAGE_TITLE" in page && "TEXT_IMAGE_ENABLED" in page)
        assertTrue("图片参数要进草稿模型", "val imageMaxItemMb: Int," in page)
        assertTrue("保存仍走原子入口", "imageMaxTotalMb = target.imageMaxTotalMb," in page)
        assertTrue("收紧判定要含图片预算（保存会真删）", "draft.imageMaxTotalMb < snapshot.imageMaxTotalMb" in page)
    }

    /**
     * 收藏移出的三处回执文案（成功 / 失败 / 未绑定）各只允许有一处字面量（`BUG.md` L-1335 / L-1346）。
     *
     * 面板与历史页各写一份时「改一处漏一处」：成功句、失败句、引导句任一处修订只改一面，
     * 两处反馈就脱节。现在三处都引用 `ClipboardImageExport` 的共享常量，字面量只留在导出模块。
     */
    @Test
    fun 收藏移出的回执文案只允许一处字面量() {
        // 导出模块常量名 → 面板 / 历史页别名 → 字面量
        val cases = listOf(
            Triple("TEXT_FAV_MOVED", "TEXT_IMAGE_FAV_MOVED", "已收藏，原图已移到图库目录（明文），并从历史移除"),
            Triple("TEXT_FAV_MOVE_FAILED", "TEXT_IMAGE_FAV_MOVE_FAILED", "已收藏，但移到图库目录失败（原图仍加密保存在历史里）"),
            Triple("TEXT_FAV_NEED_BIND", "TEXT_IMAGE_FAV_NEED_BIND", "已收藏（加密保存）。要按设置把原图移到图库目录，请先绑定目录。"),
        )
        val export = TestSources.codeSource("ClipboardImageExport.kt")
        for ((exportName, _, literal) in cases) {
            assertTrue("回执文案 $exportName 的字面量必须定义在 ClipboardImageExport", literal in export)
        }
        for (f in listOf("ClipboardPanelView.kt", "ClipboardHistoryActivity.kt")) {
            val src = TestSources.codeSource(f)
            for ((exportName, uiName, literal) in cases) {
                assertFalse("$f 又写了一份回执文案字面量（改用 ClipboardImageExport.$exportName）", literal in src)
                assertTrue("$f 的 $uiName 应引用共享常量", "$uiName = ClipboardImageExport.$exportName" in src)
            }
        }
    }

    /**
     * 普通图片动作（复制 / 保存到相册 / 转移到图库目录）的回执同样只允许一处字面量
     * （与收藏移出同类，`BUG.md` L-1346 的处理口径）。
     *
     * IME 的图片动作与历史管理页的图片动作是同一套语义：任一句修订只改一面就会两处脱节，
     * 而这两句在改动前各写一份、逐字相同，靠人工比对迟早漏。现在都引用
     * `ClipboardImageExport.TEXT_ACTION_*`。
     */
    @Test
    fun 普通图片动作回执文案只允许一处字面量() {
        val cases = listOf(
            "TEXT_ACTION_COPIED" to "已复制到剪贴板，请在输入框长按粘贴",
            "TEXT_ACTION_COPY_FAILED" to "复制图片失败，请重试",
            "TEXT_ACTION_SAVED" to "已保存到相册",
            "TEXT_ACTION_SAVE_FAILED" to "保存失败（图片已损坏或系统拒绝写入）",
            "TEXT_ACTION_MOVED" to "已转移到图库目录，并从历史删除",
            "TEXT_ACTION_MOVE_FAILED" to "转移失败，图片仍在历史中",
            "TEXT_ACTION_NEED_BIND" to "未绑定图库目录：设置 → 图库快贴",
        )
        val export = TestSources.codeSource("ClipboardImageExport.kt")
        for ((name, literal) in cases) {
            assertTrue("$name 的字面量必须定义在 ClipboardImageExport", literal in export)
        }
        for (f in listOf("JinnIme.kt", "ClipboardHistoryActivity.kt")) {
            val src = TestSources.codeSource(f)
            for ((name, literal) in cases) {
                assertFalse("$f 又写了一份普通图片动作回执字面量（改用 ClipboardImageExport.$name）", literal in src)
            }
        }
    }

    /**
     * 图片「单张上限」必须受「总量上限」压制，且**压制只许算在读侧**（BUG.md L-1463）。
     *
     * 两项各调各的会凑出矛盾组合（单张 50MB + 总量 10MB）⇒ 生效单张上限被压到 10MB，
     * 一张 20MB 的图读入即止跳过、根本不入库。
     *
     * 压制原先在**保存时**写回盘上 —— 那会把用户设的原值改成钳制值：之后把总量调大也再回不到 50，
     * 备份包带出去的也是那个残值。收藏体积早就相反（存原值、读侧 `effectiveFavoriteMaxMb`，
     * BUG.md L-982 / L-988 就是这么定的），本条与它对齐。
     */
    @Test
    fun imageItemCapIsClampedByTotal() {
        val src = TestSources.codeSource("ClipboardCustomizeActivity.kt")
        assertTrue(
            "单张必须有生效值（受总量钳制）",
            "private fun effectiveImageItemMb(d: Draft): Int" in src &&
                "ClipboardPrefs.effectiveImageMaxItemMbOf(d.imageMaxItemMb, d.imageMaxTotalMb)" in src,
        )
        assertTrue(
            "保存必须写原值（写生效值 = 用户原值真丢）",
            "imageMaxItemMb = target.imageMaxItemMb," in src,
        )
        assertTrue(
            "页面必须回显实际生效值",
            "val effItem = effectiveImageItemMb(draft)" in src,
        )
        // 纯函数真跑：压制在、原值不被写坏、越界值按定义域收口
        assertEquals(10, ClipboardPrefs.effectiveImageMaxItemMbOf(50, 10))
        assertEquals(50, ClipboardPrefs.effectiveImageMaxItemMbOf(50, 500))
        assertEquals(2, ClipboardPrefs.effectiveImageMaxItemMbOf(2, 200))
        // 采集侧读入即止的字节上限必须走生效值，否则压制只剩回显、实际仍收 50MB 的图
        val prefs = TestSources.codeSource("ClipboardPrefs.kt")
        assertTrue(
            "imageMaxItemBytes 必须按生效值算",
            "val imageMaxItemBytes: Long get() = effectiveImageMaxItemMb * 1024L * 1024L" in prefs,
        )
        // 「跳过超上限」那条 W 日志同理要报生效值（2026-10-27 独立审计）：
        // 报原值会把「图片总量设小了」说成「单张设小了」，与 L-1475 同型的归因错
        val save = TestSources.blockAfter(
            TestSources.codeSource("ClipboardController.kt"),
            "private fun saveImageFromUri(",
        )
        assertTrue("跳过日志必须报生效上限", "生效上限 \${prefs.effectiveImageMaxItemMb}MB" in save)
        assertFalse("跳过日志不得只报原值", "上限 \${prefs.imageMaxItemMb}MB" in save)
    }

    /**
     * BUG.md L-1464：收藏软上限淘汰收藏**图片**时，`.enc`/`.thumb` 两份密文会变成孤儿。
     *
     * 真机复现（2026-10-26，HEAD `ea7b79c`，40 张收藏图片 / 收藏条数上限 5）：保存参数触发 `trimTo`
     * ⇒ 实删 35 行、`clipboard/` 文件数一个不少（70 个孤儿文件），要等杀掉 IME 进程重启后的启动
     * gc 才收走。修法：判据取「两条淘汰路径的**实删图片行数**之和」。
     */
    @Test
    fun 收藏软上限淘汰收藏图片也要调度孤儿回收() {
        val db = TestSources.codeSource("ClipboardDb.kt")
        val trimTo = TestSources.blockAfter(db, "fun trimTo(maxItems: Int, maxTotalBytes: Long)")
        assertEquals(
            "判据必须是两条淘汰路径的实删图片行数之和",
            1,
            Regex("""if \(trimImages\(\) \+ favImages > 0\) scheduleImageGc\(\)""")
                .findAll(trimTo).count(),
        )
        // 全类只能有「定义 + 这一个调用点」：多出来的调用点必是绕过判据调度的（L-1248 的形态）
        assertEquals("scheduleImageGc 只能有一个调用点", 2, Regex("""scheduleImageGc\(\)""").findAll(db).count())
        val fav = TestSources.blockAfter(db, "private fun trimFavorites(): Int")
        assertTrue("候选查询要取回内容类型", "content_type FROM \$TABLE_ITEMS WHERE is_favorite = 1" in fav)
        assertTrue("图片行按 content_type 判定", "image = c.getString(2) == CONTENT_TYPE_IMAGE," in fav)
        assertTrue("要交回图片行实删数", "return imagesDeleted" in fav)
        assertFalse("不得把总实删数当孤儿判据", Regex("""\breturn deleted\b""").containsMatchIn(fav))
    }

    /**
     * BUG.md L-1248：收藏淘汰大多是**文本**收藏，一个孤儿文件都不产生。
     * 若把「这轮删没删收藏」当孤儿判据，收藏常年超限的库里每次入库都会跑一轮完整 gc。
     *
     * 真机实证（2026-10-26，修后同款造数）：30 条收藏文本行 / 上限 5 ⇒ 一次淘汰实删 25 条、
     * 日志 `收藏软上限淘汰: 候选 25 条，实删 25 条（其中图片 0 条）`，同轮 logcat 无任何
     * `GC: 清理孤儿图片文件`。
     */
    @Test
    fun 收藏只淘汰文本时不得调度整轮gc() {
        val db = TestSources.codeSource("ClipboardDb.kt")
        assertFalse("不得把总实删数当孤儿判据", "if (deleted > 0) scheduleImageGc()" in db)
        assertFalse("不得无条件调度", Regex("""\n\s*scheduleImageGc\(\)""").containsMatchIn(db))
        val fav = TestSources.blockAfter(db, "private fun trimFavorites(): Int")
        assertTrue("日志要把图片条数单独报出来", "（其中图片 \$imagesDeleted 条）" in fav)
    }

    /**
     * BUG.md L-1489：常驻 IME 进程原先不响应系统内存回调，`ClipboardThumbLoader` 那份
     * 12MB 解码位图缓存**没有第二个释放点**（`stopWork()` 明确不清缓存，见 L-1262）。
     *
     * 档位白名单（只认真紧张的 `RUNNING_LOW` / `RUNNING_CRITICAL` / `COMPLETE`）已收敛成
     * `ClipboardThumbLoader.shouldReleaseForTrim` 一处可执行判据，两个入口共用 ——
     * 那部分（含「IME 侧判中就要真的释放」）由 `PowerResidencyTest.缩略图缓存要有服务之外的让位入口`
     * 与 `PowerResidencyTest.内存档位判据只认真紧张的三档` 钉。本用例只钉释放函数本身与去重投递。
     */
    @Test
    fun 内存紧张时要释放缩略图缓存() {
        val ime = TestSources.codeSource("JinnIme.kt")
        assertTrue(
            "onTrimMemory 走共用判据",
            "ClipboardThumbLoader.shouldReleaseForTrim(level)" in
                TestSources.blockAfter(ime, "override fun onTrimMemory(level: Int)"),
        )
        assertTrue(
            "onLowMemory 同样让位",
            "ClipboardThumbLoader.releaseMemory()" in
                TestSources.blockAfter(ime, "override fun onLowMemory()"),
        )
        assertTrue(
            "低内存也要释放空闲识别连接",
            "(asr as? LocalAsrClient)?.releaseIfIdle()" in
                TestSources.blockAfter(ime, "override fun onLowMemory()"),
        )
        val loader = TestSources.codeSource("ClipboardThumbLoader.kt")
        val rel = TestSources.blockAfter(loader, "fun releaseMemory()")
        assertTrue("释放要清空位图缓存", "cache.evictAll()" in rel)
        assertFalse("负缓存不含位图、不动", "failedAt" in rel)
        assertFalse("在途登记不动", "inFlight" in rel)
        // 清缓存后整屏都是「miss + 重新排队」，去重那一步必须把后来的回调挂上，不能空手返回
        // （真机上清缓存 + 切一次分类，首格就长期空白，日志里同一 key 1ms 内连提两次）
        assertFalse("不得静默丢弃重复请求", Regex("""if \(!inFlight\.add\(key\)\) return""").containsMatchIn(loader))
        assertTrue("重复请求要挂到在解的那次上", "waiters.computeIfAbsent(key)" in loader)
        assertTrue("解码完成要把等待者一起喂", "waiters.remove(key)?.forEach" in loader)
        // 等待者容器必须是写时复制：遍历中途有人登记不能抛 ConcurrentModificationException
        // （异常会从主线程的 Handler.post 冒出去，等于崩进程）
        assertTrue("等待者容器用写时复制", "CopyOnWriteArrayList<(String, Bitmap) -> Unit>" in loader)
        // 解码抛异常也必须走收尾分支：否则该 key 永久留在 inFlight 里（这张图再也排不进去）、
        // 挂上的等待者永远收不到图
        assertTrue(
            "解码异常要兜住并落到收尾分支",
            "runCatching { cache.get(key) ?: decode(context, hash, key, targetPx) }" in loader &&
                "缩略图解码异常" in loader,
        )
        // BUG.md L-1262 仍然是约束：按实例的退出路径不许清这份共享缓存
        for (f in listOf("ClipboardImageGridView.kt", "ClipboardPanelView.kt", "ClipboardHistoryActivity.kt")) {
            assertFalse("$f 不得按实例清共享缓存", "releaseMemory()" in TestSources.codeSource(f))
        }
    }

}
