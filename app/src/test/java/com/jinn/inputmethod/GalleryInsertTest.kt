package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 图库快贴的纯逻辑护栏。
 *
 * 真机取证（2026-10-07）确认了三条不做就会踩的约束：宿主不声明图片能力时装入口只会白点、
 * `commitContent` 返回值不可信、缺 GRANT 标志时宿主会把 URI 当纯文本。另有一批复核修出的
 * 缺口（输入框标识、清理保护面、提交前存在性、失败上报），都在下面钉住。
 */
class GalleryInsertTest {

    /**
     * 待插入桥按点击顺序排队（`BUG.md` L-1041）。
     *
     * 原先单槽被覆盖：连点两张时后一张把前一张挤掉，而 flush 只被触发一次 ⇒ 静默丢一张。
     * 队列化要保证三件事：先进先出、超出上限丢最旧的、清队返回丢掉的张数。
     */
    @Test
    fun 待插入桥按点击顺序排队() {
        // 专用目录：putPending 会按 keep 规则清理它所在目录，别拿系统临时目录去测
        val dir = java.nio.file.Files.createTempDirectory("gallery_queue").toFile()
        fun img(name: String) = File(dir, name).apply { writeBytes(byteArrayOf(1)) }
        val a = img("a.jpg")
        val b = img("b.jpg")
        val c = img("c.jpg")
        val d = img("d.jpg")

        GalleryInsert.clearPending()
        GalleryInsert.putPending(a, "image/jpeg", "host")
        GalleryInsert.putPending(b, "image/jpeg", "host")
        GalleryInsert.putPending(c, "image/jpeg", "host")
        assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), drainNames())

        // 上限：连排四张，最旧那张被丢掉，其余按序取用
        val a2 = img("a2.jpg"); val b2 = img("b2.jpg"); val c2 = img("c2.jpg"); val d2 = img("d2.jpg")
        GalleryInsert.putPending(a2, "image/jpeg", null)
        GalleryInsert.putPending(b2, "image/jpeg", null)
        GalleryInsert.putPending(c2, "image/jpeg", null)
        GalleryInsert.putPending(d2, "image/jpeg", null)
        assertEquals(listOf("b2.jpg", "c2.jpg", "d2.jpg"), drainNames())
        // 被挤掉的那张的明文件必须当场删掉：只等下次 trimCache 的话，
        // 用户此后不再选图就一直占着明文
        assertFalse("挤掉的暂存件要当场删", a2.exists())

        // 清队：返回丢掉的张数，随后取到空；明文件一并删
        val a3 = img("a3.jpg"); val b3 = img("b3.jpg")
        GalleryInsert.putPending(a3, "image/jpeg", null)
        GalleryInsert.putPending(b3, "image/jpeg", null)
        assertEquals("清队要回报张数", 2, GalleryInsert.clearPending())
        assertTrue(GalleryInsert.takePending() === GalleryInsert.TakeResult.None)
        assertFalse("清队丢弃的暂存件要删", a3.exists() || b3.exists())
        dir.deleteRecursively()
    }

    /**
     * IME 侧要一次把队列抽干（`BUG.md` L-1041）。
     *
     * 队列本身在上面那条用例里可测；「一次 flush 取空」这条只能钉源码 —— 连点两张时第二次
     * `ui.post` 可能落在队已空之后，只取一次仍会漏一张。另钉两条收尾：换框或输入会话结束时
     * 要把同批剩下的丢掉，别留到下一次 flush 落到别的框里。
     */
    @Test
    fun 一次flush要把队列抽干() {
        val src = TestSources.codeSource("JinnIme.kt")
        val body = TestSources.blockAfter(src, "private fun flushPendingGalleryImage()")
        assertTrue("要循环取用", "while (true)" in body)
        assertTrue("队首过期只丢这一张，继续取下一张", "continue" in body)
        assertTrue("换框 / 无连接时丢掉同批剩下的", "GalleryInsert.clearPending()" in body)
    }

    /** 把桥取空并返回取到的文件名顺序（过期项会让强转失败，测试即红） */
    private fun drainNames(): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val take = GalleryInsert.takePending()
            if (take === GalleryInsert.TakeResult.None) break
            out.add((take as GalleryInsert.TakeResult.Ready).picked.file.name)
        }
        return out
    }

    @Test
    fun 入口判据只认图片类型与全通配() {
        assertTrue(GalleryInsert.canHostAccept(arrayOf("image/*")))
        assertTrue(GalleryInsert.canHostAccept(arrayOf("image/png", "video/*")))
        assertTrue(GalleryInsert.canHostAccept(arrayOf("*/*")))
        assertFalse("只声明视频不算", GalleryInsert.canHostAccept(arrayOf("video/*", "audio/*")))
        assertFalse("空声明不算", GalleryInsert.canHostAccept(emptyArray()))
        assertFalse("取不到声明不算", GalleryInsert.canHostAccept(null))
    }

    private fun entry(name: String, len: Long) = File("/tmp/gallery_share/$name") to len

    @Test
    fun 清理保留最近若干张且最新一张永不删() {
        val entries = (1..8).map { entry("pick_$it", 1_000L) } // index 0 = 最新
        val stale = GalleryInsert.staleFilesForTrim(entries, keepFiles = 5, maxBytes = 1_000_000L)
        assertEquals("超出保留数的按最旧先删", listOf("pick_6", "pick_7", "pick_8"), stale.map { it.name })
        assertFalse("最新一张永不删（可能正被宿主读取）", stale.any { it.name == "pick_1" })
    }

    /**
     * 保留面是 **2** 而不是 1：最新那张刚提交，次新那张常在上一次插入后仍被宿主异步重读
     * （L-1003）。用 `keepFiles = 1` 构造能区分 1 张与 2 张保护的场景。
     */
    @Test
    fun 清理至少保留最近两张() {
        val entries = (1..6).map { entry("pick_$it", 1_000L) }
        val stale = GalleryInsert.staleFilesForTrim(entries, keepFiles = 1, maxBytes = 1_000_000L)
        assertEquals(listOf("pick_3", "pick_4", "pick_5", "pick_6"), stale.map { it.name })
        assertFalse("次新一张也受保护", stale.any { it.name == "pick_2" })
    }

    @Test
    fun 清理按总字节上限淘汰最旧() {
        val mb = 20L * 1024 * 1024 // 单张上限
        val entries = (1..5).map { entry("pick_$it", mb) } // 共 100MB
        val stale = GalleryInsert.staleFilesForTrim(entries, keepFiles = 5, maxBytes = 45L * 1024 * 1024)
        assertEquals("超总字节时从最旧开始删到落回上限", listOf("pick_3", "pick_4", "pick_5"), stale.map { it.name })
    }

    @Test
    fun 清理在双条件都满足时不删任何文件() {
        val entries = (1..3).map { entry("pick_$it", 1_000L) }
        assertTrue(GalleryInsert.staleFilesForTrim(entries, keepFiles = 5, maxBytes = 1_000_000L).isEmpty())
        assertTrue("空目录不炸", GalleryInsert.staleFilesForTrim(emptyList(), 5, 1_000L).isEmpty())
    }

    /**
     * 低内存档的折半必须在**两条入档路径**上都落定（MEM-04b / 契约 C-3）。
     *
     * 原先只有选图（`copyToCache`）落定 `effectiveCacheBytes`，`stageForInsert`（剪贴板图片的点图插入
     * 与「复制到剪贴板」回退）直接开写并 `trimCache`。只用剪贴板贴图、从不点「图库」的设备因此一直
     * 按基准 60MB 裁剪 —— 档位折半与「保留张数随之变 3」对这条链路整体不生效，而这正是低配机上
     * 最该让位的那 30MB 明文图片副本。两条路径同目录、同裁剪，落定必须同源。
     */
    @Test
    fun 两条入档路径都要落定档位预算() {
        val src = TestSources.codeSource("GalleryInsert.kt")
        for (entry in listOf("fun copyToCache(", "fun stageForInsert(")) {
            assertTrue(
                "$entry 要落定档位预算",
                "settleCacheBudget(context)" in TestSources.blockAfter(src, entry),
            )
        }
        val settle = TestSources.blockAfter(src, "private fun settleCacheBudget(")
        assertTrue(
            "落定必须走档位入口（基准值不折半）",
            "DeviceTier.budget(context, MAX_CACHE_BYTES)" in settle,
        )
        // 落定只此一处：调用点各写一遍的话，改档位口径要改多处，漏一处就是两条链路算出两个预算
        assertEquals(
            "落定实现只许一处",
            1,
            Regex("""effectiveCacheBytes = DeviceTier\.budget\(""").findAll(src).count(),
        )
    }

    /**
     * 保留张数必须由另两个常量推导（L-1007）。
     *
     * 写死 5 会掩盖「张数与字节在单张上限下互斥」这件事，后来调参的人容易以为放宽张数就能多留。
     */
    @Test
    fun 保留张数由总字节与单张上限推导() {
        val src = TestSources.codeSource("GalleryInsert.kt")
        // 上限按设备档位派生（MEM-04b）之后，保留张数仍必须由「生效字节 ÷ 单张上限 + 保护张数」推导，
        // 不许写死：低内存档折半后要自然变成 3，与 MAX_PENDING 的对齐关系才不会破
        assertTrue(
            "保留张数必须由生效字节与单张上限推导",
            "(effectiveBytes / MAX_BYTES).toInt() + PROTECTED_RECENT" in src,
        )
        assertFalse("不许写死张数", "KEEP_FILES = 3" in src)
    }

    /**
     * 队内待插入的文件必须纳入保护（折半档的字节预算装不下三张满额）。
     *
     * 保留张数只对齐了**张数**（折半后仍是 3），但生效字节只有 30MB —— 三张各 20MB 时
     * 最旧那张会被字节判掉，宿主随后报「图片已失效」。所以入队处要把队长作为额外保护位透传给清理。
     */
    @Test
    fun 队内文件要纳入清理的保护位() {
        val mb = 20L * 1024 * 1024
        val entries = (1..3).map { entry("pick_$it", mb) } // 折半档：预算 30MB，三张 60MB
        val without = GalleryInsert.staleFilesForTrim(entries, keepFiles = 3, maxBytes = 30L * 1024 * 1024)
        assertEquals("折半档下仅靠张数保护不够", listOf("pick_3"), without.map { it.name })
        // 保护位 = 默认 2 张 + 队内 3 张（PROTECTED_RECENT 是私有的，这里按语义取 5）
        val with = GalleryInsert.staleFilesForTrim(
            entries,
            keepFiles = 3,
            maxBytes = 30L * 1024 * 1024,
            protectRecent = 5,
        )
        assertTrue("队内三张都保护住后不该再删", with.isEmpty())
        // 张数保护是位置式的：队内那张被更晚的**非入队**落盘（历史页「复制」/ 面板点图 / 兜底通道）
        // 挤到第 N 位之后就失效。身份豁免才是「队内文件绝不被字节清理删掉」的正确表达（A-721）：
        // 这里构造 [新, 新, 队内] —— 队内那张已落到 idx=2，靠张数保护不到，只有 mustKeep 能救。
        val shifted = (1..3).map { entry("clip_$it", mb) }
        val byCountOnly = GalleryInsert.staleFilesForTrim(
            shifted,
            keepFiles = 3,
            maxBytes = 30L * 1024 * 1024,
            protectRecent = 2,
        )
        assertEquals("位置保护到不了第 3 张", listOf("clip_3"), byCountOnly.map { it.name })
        val byIdentity = GalleryInsert.staleFilesForTrim(
            shifted,
            keepFiles = 3,
            maxBytes = 30L * 1024 * 1024,
            protectRecent = 2,
            mustKeep = setOf("clip_3"),
        )
        assertTrue("队内文件按身份必须留下", byIdentity.isEmpty())
        val src = TestSources.codeSource("GalleryInsert.kt")
        assertTrue("入队要把队内文件名透传给清理", "trimCache(file.parentFile, queued, pendingNames())" in src)
        assertTrue(
            "清理要把额外保护位加进 protectRecent",
            "protectRecent = PROTECTED_RECENT + extraProtect" in src,
        )
        assertTrue("清理要按身份豁免 mustKeep", "file.name in mustKeep" in src)
        // 第二条入档链（`stageForInsert`：面板点图 / 「复制到剪贴板」回退 / 历史页复制）不在
        // `putPending` 里，它自己的裁剪同样要看见队列 —— 否则队列里第三张会被字节预算判掉。
        assertTrue(
            "贴图落盘时的清理也要把队内文件算进去",
            "trimCache(dir, pendingSize(), pendingNames())" in TestSources.blockAfter(src, "fun stageForInsert("),
        )
        assertTrue(
            "队长必须在锁内取（队列写侧在 IO 线程）",
            Regex("""private fun pendingSize\(\)[^\n]*synchronized\(pendingLock\)""").containsMatchIn(src),
        )
        assertTrue(
            "队内文件名同样要在锁内取",
            Regex("""private fun pendingNames\(\): Set<String> = synchronized\(pendingLock\)""")
                .containsMatchIn(src),
        )
        // 系统剪贴板持有的是 cache 文件 URI（A-746）：复制成功要刷新 mtime，让「最近两张」的
        // 位置保护把这张重新算进去；成功分支也不能删文件（宿主稍后才读）
        val export = TestSources.codeSource("ClipboardImageExport.kt")
        val copy = TestSources.blockAfter(export, "fun copyToSystemClipboard")
        assertTrue("复制成功后要刷新文件 mtime", "setLastModified(System.currentTimeMillis())" in copy)
        // 删除只许出现在失败分支（与 L-1287 同口径）：成功分支删了，宿主读到的就是裂图
        val entryAt = export.indexOf("fun copyToSystemClipboard")
        val deleteAt = export.indexOf("file.delete()", entryAt)
        val failLogAt = export.indexOf("复制图片到剪贴板失败", entryAt)
        assertTrue("失败分支要删临时件", deleteAt > entryAt && deleteAt < failLogAt)
        // 兜底粘贴必须按「投递时的输入框」判（A-722）：写盘是秒级，期间用户可能已经切走，
        // 回来后拿 currentInputConnection 直接 paste 就把图粘进了不相干的框
        val ime = TestSources.codeSource("JinnIme.kt")
        val fallback = TestSources.blockAfter(ime, "private fun fallbackToClipboard")
        assertTrue("投递前要取输入框标识", "galleryFieldKeyOf(currentInputEditorInfo)" in fallback)
        assertTrue("粘贴前要比对标识", "fieldKey == now" in fallback)
    }

    /**
     * 能力标记必须由 IME 重放（L-998）。
     *
     * 视图重建（换肤 / 反馈开关 / 符号布局变更）换掉整棵树，视图字段回落 `false`；
     * 两处重放点（`onCreateInputView` 与 `recreateKeyboardView`）都得带上它，
     * 漏一处就有一条路径会让「图库」键在本会话剩余时间里消失。
     */
    @Test
    fun 能力标记在视图重建的两处重放点都要带上() {
        val src = TestSources.codeSource("JinnIme.kt")
        val replay = Regex("""setHostImageCapable\(hostImageCapableForSession\)""").findAll(src).count()
        assertEquals("重放点应为两处（onCreateInputView + recreateKeyboardView）", 2, replay)
        assertTrue("推送处要存 IME 侧字段", "hostImageCapableForSession = capable" in src)
        // 同一声明数组只判一次：换框是主线程热路径，重复求值 canHostAccept 没有收益。
        val cap = TestSources.blockAfter(src, "private fun applyHostImageCapability(")
        assertEquals(
            "同一声明只判一次",
            1,
            Regex.fromLiteral("GalleryInsert.canHostAccept(mimes)").findAll(cap).count(),
        )
        assertTrue("单一求值点", "val capable = GalleryInsert.canHostAccept(mimes)" in cap)
        assertTrue("赋值语义不变", "hostImageMimeTypes = if (capable) mimes else null" in cap)
        assertFalse("不得退回内联二次调用", "if (GalleryInsert.canHostAccept(mimes)) mimes" in cap)
    }

    /**
     * 图库的输入框标识比粘贴暂存宽，但只取静态属性（L-1005 / L-1008）。
     *
     * `fieldKeyOf` 只有包名 + fieldId，而自绘输入框（微信聊天框等）的 fieldId 常恒为同一个值
     * ⇒ 分不出同一应用的不同会话，故多带 `inputType` / `imeOptions`。
     *
     * `hintText` 不能参与：它随输入状态变（聚焦后 placeholder 常会被宿主收起或换文案），
     * 而「点图库」与「回原应用」是两次采样，对不上就会把同一个输入框判成换了框，合法选图被丢弃。
     */
    @Test
    fun 图库输入框标识更宽但只取静态属性() {
        val src = TestSources.codeSource("GalleryInsert.kt")
        val body = TestSources.blockAfter(src, "internal fun galleryFieldKeyOf(")
        for (field in listOf("fieldId", "inputType", "imeOptions")) {
            assertTrue("标识要带 $field", field in body)
        }
        assertFalse("hint 随输入状态变，不能进标识", "hintText" in body)
        val mine = TestSources.codeSource("JinnIme.kt")
        // 7 处：发起点、落库、面板选图、兜底通道的「投递前取标识 + 粘贴前比对」（A-722），
        // 再加功能面板「粘贴」后台查库回投时的「发起采样 + 回投比对」（2026-11-11，同一套口径），
        // 以及剪贴板面板点图的「发起采样 + 回投比对」（异步解密后防止图落进已切换的输入框）
        val uses = Regex("""galleryFieldKeyOf\(currentInputEditorInfo\)""").findAll(mine).count()
        assertEquals("发起点、落库、面板选图与兜底通道都要用图库口径", 9, uses)
    }

    /**
     * 落地阶段的**本地可判定**失败要上报（L-1006 / L-1074）：文件失效、输入框已切换、本地 URI
     * 构造失败各给一次提示；宿主拒收与无连接保持静默，免得变成噪音。
     */
    @Test
    fun 落地失败的两类会上报界面() {
        val mine = TestSources.codeSource("JinnIme.kt")
        val body = TestSources.blockAfter(mine, "private fun flushPendingGalleryImage()")
        assertTrue("文件失效要提示", "toast(TEXT_GALLERY_GONE)" in body)
        assertTrue("输入框已切换要提示", "toast(TEXT_GALLERY_FIELD_CHANGED)" in body)
        // 过期丢弃也要有一句（此前只有一条 W 日志，界面与「什么都没发生」一模一样）
        val expired = TestSources.window(body, "TakeResult.Expired", "is GalleryInsert.TakeResult.Ready")
        assertTrue("过期丢弃要提示（复用「图片已失效」）", "toast(TEXT_GALLERY_GONE)" in expired)
        assertTrue("一次 flush 只提示一次，别连丢几张就刷屏", "expiredNotified" in expired)
        val rejectedTail = TestSources.window(body, "InsertResult.Rejected", "InsertResult.UriFailed")
        assertFalse("宿主拒收不弹提示", "toast" in rejectedTail)
        val gallery = TestSources.codeSource("GalleryInsert.kt")
        for (state in listOf("Submitted", "Rejected", "NoConnection", "FileMissing", "UriFailed")) {
            assertTrue("提交结果要有 $state 态", state in gallery)
        }
    }

    /**
     * 复制失败必须给可见提示（L-1000）。
     *
     * 此前只落一条泛化告警，界面表现与「选完图但键盘没弹回来」无从区分。
     */
    @Test
    fun 复制失败的两条路径都要有界面提示() {
        val src = TestSources.codeSource("GalleryPickActivity.kt")
        assertTrue("超限提示走同源函数", "GalleryInsert.tooLargeText()" in src)
        assertFalse("数字不能写死在文案里", "超过 20MB" in src)
        assertTrue("读失败提示", "TEXT_READ_FAILED" in src && "\"读取图片失败，未插入\"" in src)
        assertTrue("提示要真的弹出来", "Toast.makeText" in src)
    }

    /**
     * 提交前必须校验文件还在（L-1004）。
     *
     * 文件被系统清 cache 或清理逻辑删掉后，URI 仍能构造、`commitContent` 也可能返回 true，
     * 宿主读到空内容却没有任何提示 —— 与「假成功」叠加后从 IME 侧诊断看不出区别。
     */
    @Test
    fun 提交前拦截已消失的文件() {
        val src = TestSources.codeSource("GalleryInsert.kt")
        val body = TestSources.blockAfter(src, "fun commit(")
        assertTrue("commit 要先判文件存在与长度", "!file.exists() || file.length() == 0L" in body)
        assertTrue("并回报 FileMissing 让调用方说话", "InsertResult.FileMissing" in body)
    }

    /**
     * 类型不给通配，按文件头嗅探出具体类型（L-1009）。
     *
     * `ClipDescription` 的 mimeTypes 要求具体类型，通配属无定义行为；文件名也不能停在 `.tmp` / `.img`
     * 这类无意义后缀 —— 按后缀判类型的宿主会认不出这张图。
     *
     * 2026-10-18（L-1060）：嗅探从「声明取不到时才做」改为**总是先做**，且改用
     * `ClipboardImageCodec.sniffMimeOrNull`（认不出返回 null）—— 那个的 png 兜底只认真魔数，
     * 才能与「头都不认识」区分开。声明退为兜底。
     */
    @Test
    fun 图片类型按文件头嗅探且兜底不用通配() {
        val src = TestSources.codeSource("GalleryInsert.kt")
        // 收窄到嗅探函数本身：acceptsMime 会合法地比对 "image/*" 这条宿主声明
        val sniff = TestSources.blockAfter(src, "internal fun sniffImageMime(")
        assertFalse("类型兜底不能用通配", "\"image/*\"" in sniff)
        assertTrue("必须总先按文件头嗅探", "ClipboardImageCodec.sniffMimeOrNull(head)" in src)
        assertTrue("声明只作兜底", "sniffed ?: declared" in src)
        assertTrue("文件名带嗅探出的扩展名", "extOf(mime)" in src)

        assertEquals("JPEG", "image/jpeg", GalleryInsert.sniffImageMime(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("PNG", "image/png", GalleryInsert.sniffImageMime(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A)))
        assertEquals("GIF", "image/gif", GalleryInsert.sniffImageMime("GIF89a".toByteArray()))
        assertEquals("WebP", "image/webp", GalleryInsert.sniffImageMime("RIFF????WEBPVP8 ".toByteArray()))
        assertEquals("HEIF", "image/heic", GalleryInsert.sniffImageMime("????ftypheic".toByteArray()))
        assertEquals("HEIF 家族 mif1", "image/heic", GalleryInsert.sniffImageMime("????ftypmif1".toByteArray()))
        assertEquals("AVIF 不能被当成 HEIC", "image/avif", GalleryInsert.sniffImageMime("????ftypavif".toByteArray()))
        assertEquals("非图片的 ftyp 走兜底", "image/png", GalleryInsert.sniffImageMime("????ftypisom".toByteArray()))
        assertEquals("都不认时兜底具体类型", "image/png", GalleryInsert.sniffImageMime(bytes(0x01, 0x02)))
        assertEquals("空头不炸", "image/png", GalleryInsert.sniffImageMime(ByteArray(0)))
        assertEquals("截断的 JPEG 头不误判", "image/png", GalleryInsert.sniffImageMime(bytes(0xFF, 0xD8)))
        assertTrue("未列出的类型取 MIME 子类型当扩展名", "substringAfter('/', \"\")" in src)
    }

    /**
     * 超时丢弃要能看见（L-1014）。
     *
     * 此前 `takePending` 把「没有待插入」与「有但过期」都返回 null，超时路径既无提示也无日志，
     * 查诊断包时分不清两者。
     */
    @Test
    fun 超时丢弃要与没有待插入区分开() {
        val gallery = TestSources.codeSource("GalleryInsert.kt")
        assertTrue("取桥结果要分三态", "sealed interface TakeResult" in gallery)
        assertTrue("并回报 Expired", "TakeResult.Expired" in gallery)
        val mine = TestSources.codeSource("JinnIme.kt")
        val body = TestSources.blockAfter(mine, "private fun flushPendingGalleryImage()")
        assertTrue("过期要落日志", "TakeResult.Expired" in body && "已过期" in body)
    }

    /**
     * 图片目录与 FileProvider 配置必须一致（L-1016）。
     *
     * 目录名在代码与 `res/xml` 里各写一遍，改一处忘另一处时 `getUriForFile` 抛异常，
     * 而 `commit` 把它记成「宿主未接受本次提交」—— 排查方向跑偏，界面上还什么都没有。
     */
    @Test
    fun 图片目录与提供者配置一致() {
        val xml = listOf(
            File("src/main/res/xml/share_file_paths.xml"),
            File("app/src/main/res/xml/share_file_paths.xml"),
        ).firstOrNull { it.isFile }
        assertTrue("paths 配置要能找到（工作目录变了？）", xml != null)
        // 先剥注释再比：否则「删掉真配置、把 path 留在注释里」也能满足断言（L-1019，同 L-116）
        val text = TestSources.codeOf(xml!!.readText())
        assertTrue("配置要放行 cache 子目录", "cache-path" in text)
        assertTrue("path 要等于 DIR_NAME", "path=\"${GalleryInsert.DIR_NAME}/\"" in text)
    }

    /**
     * 超限提示的数字必须来自阈值（L-1017）。
     *
     * 写死数字时，调 `MAX_BYTES` 只改了日志、提示还在说旧值 —— 同一处代码两个口径。
     */
    @Test
    fun 超限提示的数字取自阈值() {
        val src = TestSources.codeSource("GalleryPickActivity.kt")
        assertTrue("文案由 MAX_BYTES 拼出", "MAX_BYTES / 1024 / 1024" in src)
        assertFalse("不能写死数字", "超过 20MB" in src)
    }

    /**
     * 超限提示必须真的由阈值算出来（L-1021）。
     *
     * 放在 `GalleryInsert` 而不是选图页的 `private companion`，就是为了能断言输出本身 ——
     * 只看源码里有没有那段算式，算式写错照样蒙过。
     */
    @Test
    fun 超限提示的数字与阈值同源() {
        val mb = GalleryInsert.MAX_BYTES / 1024 / 1024
        assertEquals("提示里的数字要等于阈值", "图片超过 ${mb}MB，未插入", GalleryInsert.tooLargeText())
    }

    /**
     * 功能面板到 8 键必须收窄内边距（L-1020）。
     *
     * 这段逻辑删掉、或阈值改回 6，门禁都不会红，窄屏上的标签挤压（L-1010 修的现象）会悄悄回来。
     */
    @Test
    fun 功能面板到八键要收窄内边距() {
        val src = TestSources.codeSource("PinyinKeyboardView.kt")
        val body = TestSources.blockAfter(src, "private fun renderFunctionPanel()")
        assertTrue("收窄逻辑要在面板渲染里", "PANEL_COMPACT_SLOTS" in body)
        assertTrue("按实际按钮数判断", "childCount >= PANEL_COMPACT_SLOTS" in body)
        assertTrue("内边距收到 4dp", "setPadding(dp(4), dp(4), dp(4), dp(4))" in body)
        assertTrue("阈值常量要存在", "const val PANEL_COMPACT_SLOTS = 8" in src)
    }

    /**
     * 图库面板打开后，退出口落在「图库」键本身（用户 2026-10-07 指定，参考数字层 / 剪贴板的做法）。
     *
     * 面板里只剩三个按钮：刷新 / 文件单选 / 自动返回（开关）。原先那个独立的「返回」按钮撤掉 ——
     * 面板盖住字母区，退出口要落在用户刚点过的那一键上，红色粗体一眼可见。
     */
    @Test
    fun 图库面板的退出口落在图库键上() {
        val view = TestSources.codeSource("PinyinKeyboardView.kt")
        val body = TestSources.blockAfter(view, "if (hostImageCapable && prefs.toolbarGalleryEnabled) {")
        assertTrue("构建后立即同步一次状态", "refreshGalleryButton()" in body)
        assertTrue("点击时收起面板", "hideGalleryPanel()" in body)
        val refresh = TestSources.blockAfter(view, "private fun refreshGalleryButton()")
        assertTrue("就地改文案", "\"返回\" else \"图库\"" in refresh)
        assertTrue("就地改颜色（提示红）", "skin.hintRed" in refresh)
        // 2026-10-09 用户指定：工具栏按钮的第二行小字**整条删除**（不只展开态收起），
        // 退出口仍然是这一键上的大号红字「返回」。
        assertTrue(
            "展开态只留大号「返回」（第二行小字已整条删除）",
            "\"返回\" else \"图库\"" in refresh && "hintView" !in refresh,
        )
        assertTrue(
            "展开与收起都要刷一次（定义之外至少两处调用）",
            view.split("refreshGalleryButton()").size - 1 >= 3,
        )

        val panel = TestSources.codeSource("GalleryPanelView.kt")
        assertTrue("面板按钮：刷新", "\"刷新\"" in panel)
        assertTrue("面板按钮：单选", "\"单选\"" in panel)
        // 设置类项目不再散在键盘面板里：需要「自动返回」就去设置页的「图库快贴功能」页
        assertFalse("面板里不再有自动返回开关", "galleryAutoReturn" in panel)
        val page = TestSources.codeSource("GallerySettingsActivity.kt")
        assertTrue("开关挪到了设置子页面", "galleryAutoReturn" in page)
        assertTrue("开关态用提示红与普通前景色区分", "kb_key_hint_red" in page && "text_primary" in page)
        assertTrue("页码标签", "\"%d/%d\"" in panel)
        // 2026-12-14 用户指定：去掉左右翻页按钮（网格可横滑切页），标题与按钮收进同一行
        val titleRow = TestSources.blockAfter(panel, "private fun buildTitleRow()")
        assertTrue("标题行是横向单行", "orientation = HORIZONTAL" in titleRow)
        assertFalse("不再有左右翻页按钮", "\"←\"" in panel || "\"→\"" in panel)
        assertTrue("目录名占剩余宽度", "LayoutParams(0, WRAP, 1f)" in titleRow)
        assertTrue("同一行里放页码与三个按钮", "addView(pageLabel)" in titleRow && "addView(smallButton(" in titleRow)
        assertTrue("按钮尺寸收紧一档", "textSize = 11f" in panel)
        assertFalse("面板里不再有独立的关闭按钮", "listener?.onClose()" in panel)

        // L-1024：图库面板是 init 里最后 addView 的那个，同屏时盖在最上层 ——
        // 打开其它面板必须把它收起来，否则用户看到的是「点了没反应」、键还卡在红色「返回」态
        val dir = TestSources.window(view, "private fun showDirectionPanel()", "字母区: 隐藏三行")
        val clip = TestSources.blockAfter(view, "fun showClipboardPanel()")
        val search = TestSources.blockAfter(view, "fun showSearchPanel()")
        assertTrue("方向面板要收起图库面板", "hideGalleryPanel()" in dir)
        assertTrue("剪贴板面板要收起图库面板", "hideGalleryPanel()" in clip)
        assertTrue("搜索面板要收起图库面板", "hideGalleryPanel()" in search)
    }

    /** 「自动返回」开着时，点一张图就收起面板回打字键盘（用户 2026-10-07 指定） */
    @Test
    fun 自动返回开关接在选图上() {
        val view = TestSources.codeSource("PinyinKeyboardView.kt")
        val pick = TestSources.blockAfter(view, "override fun onPick(uri: android.net.Uri)")
        assertTrue("先交付插入，再谈收不收面板", "onGalleryImagePicked(uri)" in pick)
        // MEM-25 起视图持一个 Prefs 包装（读的仍是进程内同一份 SharedPreferences，值不会滞后），
        // 判据只换取值方式，不换语义
        assertTrue("开着才收起", "if (prefs.galleryAutoReturn)" in pick)
        assertTrue("收起动作就是已有那一个", "hideGalleryPanel()" in pick)

        val prefs = TestSources.codeSource("Prefs.kt")
        assertTrue("偏好项默认关", "boolOr(KEY_GALLERY_AUTO_RETURN, false)" in prefs)
        assertTrue("导出侧带走", "put(KEY_GALLERY_AUTO_RETURN, galleryAutoReturn)" in prefs)
        assertTrue("导入侧还原", "KEY_GALLERY_AUTO_RETURN -> asBool(v)" in prefs)
    }

    /**
     * 绑定异常入口必须是**常驻行** —— 只切可见性，不再 addView（L-1025）。
     *
     * 它曾经在 render 里 addView，而 render 每次展开都跑一次，于是每进一次图库面板就多一个
     * 「去设置里绑定」按钮（用户实测进 4 次出现 4 个）。改动这一处时别改回 addView。
     */
    @Test
    fun 绑定入口行常驻不再累积() {
        val panel = TestSources.codeSource("GalleryPanelView.kt")
        val render = TestSources.blockAfter(panel, "private fun render(state: State?)")
        assertFalse("render 里不得再往面板挂入口行", "addView(row" in render)
        assertTrue("改成按状态切可见性", "rebindRow.visibility =" in render)
        assertEquals("常驻行只在 init 里挂一次", 1, panel.split("addView(rebindRow").size - 1)
    }

    /** 缩略图布局：默认一行 5 张、行高 76dp，都能从面板的「布局」键调；读数两侧都归一 */
    @Test
    fun 缩略图布局可调且默认五张() {
        val prefs = TestSources.codeSource("Prefs.kt")
        assertTrue("默认一行 5 张", "GALLERY_COLUMNS_DEFAULT = 5" in prefs)
        assertTrue("张数在 setter 里归一", "coerceIn(GALLERY_COLUMNS_MIN" in prefs)
        assertTrue("行高同样归一", "coerceIn(GALLERY_CELL_HEIGHT_MIN" in prefs)
        assertTrue("张数进导出白名单", "put(KEY_GALLERY_COLUMNS, galleryColumns)" in prefs)
        assertTrue("行高进导入白名单", "KEY_GALLERY_CELL_HEIGHT_DP -> asInt(v)" in prefs)

        val panel = TestSources.codeSource("GalleryPanelView.kt")
        assertTrue("标题行有「布局」键", "smallButton(TEXT_LAYOUT)" in panel)
        assertEquals("调节行含两组 −/+", 2, panel.split("smallButton(TEXT_MINUS)").size - 1)
        assertTrue("调完就地重排", "private fun rebuildGrid()" in panel && "fillPage()" in panel)
        assertTrue("网格按可调参数铺", "page.chunked(columns)" in panel && "dp(cellHeightDp)" in panel)

        // 「布局」是临时操作，不能永久赖在屏幕上（用户 2026-10-07 要求）：
        // 收面板时收回，且每次重新展开都从收起态开始
        val hidden = TestSources.blockAfter(panel, "fun onPanelHidden()")
        assertTrue("收起面板时把调节行收回", "tuneRow.visibility = GONE" in hidden)
        val shown = TestSources.window(panel, "fun onPanelShown()", "val tree = Prefs")
        assertTrue("每次展开也从收起态开始", "tuneRow.visibility = GONE" in shown)
    }

    /**
     * 「文件单选」必须真的走系统选择器（L-1026）。
     *
     * 它原先接的是 `onOpenGallery`（= 展开键盘内面板），而按钮自身刚把面板收起来 ⇒
     * 点了等于把面板重开一遍，什么都没发生 —— 用户直接问「这个按钮干嘛用的」。
     */
    @Test
    fun 文件单选走系统选择器() {
        val view = TestSources.codeSource("PinyinKeyboardView.kt")
        assertTrue("接口里有这个方法", "fun onPickFromSystemGallery()" in view)
        val pick = TestSources.window(view, "override fun onSystemPicker()", "visibility = View.GONE")
        assertTrue("面板里的按钮接系统选择器回调", "onPickFromSystemGallery()" in pick)
        assertFalse("不再接面板展开", "listener?.onOpenGallery()" in pick)

        val ime = TestSources.codeSource("JinnIme.kt")
        val impl = TestSources.blockAfter(ime, "override fun onPickFromSystemGallery()")
        assertTrue("实现里真的打开选图页", "openGalleryPicker()" in impl)
    }

    /**
     * 缩略图走「宁可糊、只要快」的路线（用户 2026-10-07：以最快速度优先，其他可以舍弃）。
     *
     * 这些都是刻意为之、且容易被当成「还能优化回去」的地方，逐条钉住：
     *  - 一次输入流解完（**不**探尺寸）—— 那次多出来的 SAF 开流是首屏最贵的一步；
     *  - `RGB_565` + 按每行张数两档采样；
     *  - 只解可见行、并发解、在途去重、滚动防抖；
     *  - 缓存够装整页（滚回去不重解）。
     */
    @Test
    fun 缩略图按省算路线解码() {
        val panel = TestSources.codeSource("GalleryPanelView.kt")
        assertTrue("用 RGB_565 解码", "inPreferredConfig = Bitmap.Config.RGB_565" in panel)
        assertTrue("固定档一次解完", "private fun decodeThumb(uri: Uri, sample: Int)" in panel)
        assertFalse("不许退回两段式探尺寸", "inJustDecodeBounds" in panel)
        assertTrue(
            "采样档按格子最短边（列数 × 行高）",
            "thumbSampleForEdge(minOf(cellWidthPx(cols), cellHeightPx(heightDp)))" in panel,
        )
        assertFalse("旧两档常量必须消失", "THUMB_SAMPLE_COMPACT" in panel)
        // 提交走 poolOrNew()：池在视图重建 / detach 时被关掉并置 null，下次提交按需重建 ——
        // 面板实例是缓存复用的，若关了不重建，再打开就是一屏空白格子（提交全被拒）
        assertTrue(
            "并发解 + 在途去重",
            "poolOrNew().execute" in panel && "inFlight.add(key)" in panel,
        )
        assertTrue("缓存基准 12MB（够装整页）", "THUMB_CACHE_BYTES = 12 * 1024 * 1024" in panel)
        // 低内存档折半（MEM-04b）：基准不变，生效值走档位入口
        assertTrue(
            "缓存上限按设备档位派生",
            "DeviceTier.budget(context, THUMB_CACHE_BYTES.toLong())" in panel,
        )
        assertTrue("布局变化后丢掉旧尺寸缓存", "thumbCache.evictAll()" in panel)
        assertTrue("一页就这么多张", "const val PAGE_SIZE = 24" in panel)
        assertTrue("列表只受安全阀约束", "take(MAX_LISTED)" in panel)
        assertTrue("解码范围是整页", "(pageIndex * PAGE_SIZE)" in panel)
        assertFalse("不再有滚动补解那套", "scheduleVisibleThumbs" in panel)
    }

    /**
     * 三条用户能感觉到、但不做也不会有人报警的地方（L-1031 / L-1032 / L-1027）。
     *
     *  - 插入图片的解码必须在后台：`commitContent` 的回调本来就在主线程；
     *  - 图库面板打开时要清拼音缓冲：插入走 `commitContent`，不会替用户把拼音上屏；
     *  - 缩略图档位要在任务内现算：提交时算好的那份会被「布局」改动作废。
     */
    @Test
    fun 三条可感问题不许回退() {
        val host = TestSources.codeSource("ReceivingEditText.kt")
        val insert = TestSources.blockAfter(host, "private fun insertImage(uri: Uri)")
        assertTrue("解码丢后台", "BackgroundIo.run" in insert)
        // 位置比较先各自取下标并断言非负：indexOf 未命中返回 -1，
        // 只写「indexOf(A) < indexOf(B)」在 B 缺失时是 x < -1 ⇒ 恒假，A 缺失时是 -1 < x ⇒ 恒真
        val bgAt = insert.indexOf("BackgroundIo.run")
        val decodeAt = insert.indexOf("decodeSampledBitmap")
        assertTrue("BackgroundIo.run 必须在块内: $insert", bgAt >= 0)
        assertTrue("decodeSampledBitmap 必须在块内: $insert", decodeAt >= 0)
        assertTrue("解码调用要在后台块里面", bgAt < decodeAt)
        // 回主线程必须走自带 Handler：贴图用的 `View.post` 在视图脱离窗口后要等下一次 attach，
        // 而这一份实例不会再 attach ⇒ 贴图与日志一起丢（用户只看到「选了图没反应」）
        assertTrue("回主线程贴图（与附着状态无关）", "mainHandler.post { attachDecoded(" in insert)
        // 「留一条记录」那句在 attachDecoded 里（不在 insertImage）—— 各自按自己的函数取块，
        // 别靠窗口外溢把下一条函数的实现当成上一条的证据（BUG.md L-1145 的原型）
        val attach = TestSources.blockAfter(host, "private fun attachDecoded(uri: Uri, bmp: Bitmap?)")
        assertTrue("脱离窗口时要留一条记录", "视图已脱离窗口" in attach)

        val view = TestSources.codeSource("PinyinKeyboardView.kt")
        val gallery = TestSources.window(view, "fun showGalleryPanel()", "val panelH")
        assertTrue("面板打开时清拼音缓冲", "clearComposingState()" in gallery)

        val panel = TestSources.codeSource("GalleryPanelView.kt")
        assertTrue("档位在任务内现算（含行高）", "decodeThumb(uri, sampleFor(columns, cellHeightDp))" in panel)
        assertFalse("不许退回提交时算好的档位", "val sample = sampleFor(cols)" in panel)
    }

    /**
     * 方向面板第三行是「到开头 / 到末尾」（需求：把复制粘贴换成全文跳转）。
     *
     * 两个动作必须按**绝对下标**执行：长文档下文本窗口只是光标附近一段，全文两端常在窗口之外，
     * 走 `moveCursor` 那套窗口内相对下标会被 `toWindowOffset` 判为「不在窗口内」而放弃。
     */
    @Test
    fun 方向面板的到开头到末尾走绝对下标() {
        val view = TestSources.codeSource("PinyinKeyboardView.kt")
        assertTrue("枚举含两个全文端点动作", "DOC_START" in view && "DOC_END" in view)
        assertFalse("复制粘贴不再挂方向面板", "\"复制\", DirectionAction.COPY" in view)
        val panel = TestSources.window(view, "private fun ensureDirectionPanel()", "directionPanel = panel")
        assertTrue("第三行是到开头", "\"到开头\", DirectionAction.DOC_START" in panel)
        assertTrue("第三行是到末尾", "\"到末尾\", DirectionAction.DOC_END" in panel)

        val ime = TestSources.codeSource("JinnIme.kt")
        assertTrue("分发进移动逻辑", "DirectionAction.DOC_END -> moveOrExtend(action)" in ime)
        val target = TestSources.blockAfter(ime, "private fun absoluteDocTarget(")
        assertTrue("到开头 = 绝对 0", "DirectionAction.DOC_START -> 0" in target)
        assertTrue("到末尾按剩余文本长度算", "range.end + after.length" in target)
        assertTrue("读取带上限", "getTextAfterCursor(DOC_JUMP_MAX_CHARS, 0)" in target)
        assertEquals(
            "普通模式与拖选模式都要接上",
            2,
            ime.split("absoluteDocTarget(connection, action, range)").size - 1,
        )
    }

    /**
     * 五处收敛点必须留在原位（`BUG.md` L-1034 / L-1035 / L-1038 / L-1043）。
     *
     * 这五条同型：改动本身都很小，价值全在「它必须正好在那个位置」—— 换框路径不走
     * `onFinishInputView`、视图重建走的是 `stopBackgroundWork`、搜索态早退分支要和其它
     * 清引用动作放在一起。钉住收敛点存在，而不是某次调用的结果。
     */
    @Test
    fun 图库链路的收敛点必须留在原位() {
        val view = TestSources.codeSource("PinyinKeyboardView.kt")
        // L-1034：能力翻假与收起面板在同一处
        val capable = TestSources.blockAfter(view, "fun setHostImageCapable(capable: Boolean)")
        assertTrue("翻假时要判面板状态", "if (!capable && galleryActive)" in capable)
        assertTrue("并且真的收起面板", "hideGalleryPanel()" in capable)
        // L-1038：搜索态早退分支的三个同类字段要一并清。
        // 判据用「函数体 + 位置比较」，不用 `substringBefore(日志).takeLast(500)`：那个窗口拿**日志文案**
        // 当右边界，日志一改就退化成「整个文件的末 500 字符」（锚点缺失时静默放宽，BUG.md L-1145 形态），
        // 而三条 `= null` 只要碰巧落在文件尾部就仍然通过。函数体由花括号配对断言，位置比较由 indexOf 给出。
        val panelBody = TestSources.blockAfter(view, "private fun renderFunctionPanel()")
        val earlyOutAt = panelBody.indexOf("功能面板(搜索态): 退出")
        assertTrue("renderFunctionPanel 里找不到搜索态早退的日志锚点", earlyOutAt > 0)
        for (field in listOf("translateButtonBox", "directionButtonBox", "galleryButtonBox")) {
            val clearAt = panelBody.indexOf("$field = null")
            assertTrue(
                "搜索态早退分支没清 $field（L-1038；清引用必须落在早退之前）",
                clearAt in 0 until earlyOutAt,
            )
        }

        val panel = TestSources.codeSource("GalleryPanelView.kt")
        // L-1035：视图重建要关池（只作废令牌不算完成）
        val stop = TestSources.blockAfter(panel, "fun stopBackgroundWork()")
        assertTrue("作废在途任务", "generation++" in stop)
        assertTrue("并关掉线程池", "thumbPool?.shutdownNow()" in stop)
        assertTrue("关池后置空（下次提交按需重建）", "thumbPool = null" in stop)
        // L-1043：到边界不空转、重排后复位滚动
        val cols = TestSources.blockAfter(panel, "private fun stepColumns(delta: Int)")
        assertTrue("张数到边界直接返回", "if (next == columns) return" in cols)
        val heights = TestSources.blockAfter(panel, "private fun stepHeight(delta: Int)")
        assertTrue("行高到边界直接返回", "if (next == cellHeightDp) return" in heights)
        val rebuild = TestSources.blockAfter(panel, "private fun rebuildGrid()")
        assertTrue("重排后复位滚动", "scroll.scrollTo(0, 0)" in rebuild)
    }

    /**
     * 宿主声明的**具体**类型要逐张比对（BUG.md L-1058）。
     *
     * 入口判据 [GalleryInsert.canHostAccept] 把整张声明表压成一个布尔：宿主只收 png 时它照样 true，
     * 于是选一张 WebP 会被静默拒收（图上不去、界面零反馈）。这里正向钉住解析层的契约 ——
     * 声明过的才收、没挑明的（通配）才放行，并反向钉住两条出库路径都真的问过它。
     */
    @Test
    fun 宿主声明的类型要逐张比对() {
        val onlyPng = arrayOf("image/png")
        assertTrue("声明 png 就该收 png", GalleryInsert.acceptsMime(onlyPng, "image/png"))
        assertFalse("只声明 png 不收 webp", GalleryInsert.acceptsMime(onlyPng, "image/webp"))
        assertFalse("声明为空一律不收", GalleryInsert.acceptsMime(emptyArray(), "image/png"))
        assertFalse("无声明不收", GalleryInsert.acceptsMime(null, "image/png"))
        // 宿主没挑明具体类型时无从预判 ⇒ 交回「声明了也不一定可用」的既有口径
        assertTrue("image 通配放行", GalleryInsert.acceptsMime(arrayOf("image/*"), "image/webp"))
        assertTrue("全通配放行", GalleryInsert.acceptsMime(arrayOf("*/*"), "image/heic"))
        // 非图片家族的通配不代表收图：video/*、text/* 放行会把图交给不收图的宿主
        assertFalse("video 通配不收图", GalleryInsert.acceptsMime(arrayOf("video/*"), "image/png"))
        assertFalse("text 通配不收图", GalleryInsert.acceptsMime(arrayOf("text/*"), "image/png"))
        assertFalse(
            "具体图片类型加视频通配仍不收未声明的 webp",
            GalleryInsert.acceptsMime(arrayOf("image/png", "video/*"), "image/webp"),
        )

        val src = TestSources.codeSource("JinnIme.kt")
        assertTrue("会话要留住声明列表", "hostImageMimeTypes" in src)
        val flush = TestSources.blockAfter(src, "private fun flushPendingGalleryImage()")
        // 钉**真实调用形态**而非子串：只判 `acceptsMime(` 的话，注释里写一句同样字样就能骗过
        assertTrue(
            "flush 要按具体类型过滤",
            Regex("""GalleryInsert\.acceptsMime\(hostImageMimeTypes, picked\.mime\)""").containsMatchIn(flush),
        )
        val paste = TestSources.blockAfter(src, "private fun pasteClipboardImage(item: ClipboardDb.Item)")
        assertTrue(
            "剪贴板点图也要过滤",
            Regex("""GalleryInsert\.acceptsMime\(types, mime\)""").containsMatchIn(paste),
        )
    }

    /**
     * 图库日志不得带路径与文件名（`BUG.md` L-1036）。
     *
     * `Diagnostics` 的 `sanitizeForFile` 只脱敏手机号 / 邮箱 / 长数字串，路径原样留下；
     * 而 `i` 级必然落盘、随「导出诊断数据」外带。所以这三条日志只能记 provider 维度。
     */
    @Test
    fun 图库日志不得带路径与文件名() {
        val targets = listOf(
            "JinnIme.kt" to "图库面板: 选中",
            "GalleryPanelView.kt" to "选中图片:",
            "GallerySettingsActivity.kt" to "目录: 已绑定",
            // L-1045：收图控件的失败分支漏过一次，一并纳入免得再漏
            "ReceivingEditText.kt" to "图片解码失败",
        )
        for ((file, marker) in targets) {
            val src = TestSources.codeSource(file)
            val line = src.lines().firstOrNull { marker in it && "Diagnostics" in it }
                ?: error("$file 里找不到以「$marker」开头的那条日志")
            assertTrue("$file 的日志不得带 lastPathSegment", "lastPathSegment" !in line)
            assertTrue("$file 的日志不得整条打印 uri", "uri=\$uri" !in line)
        }
    }

    /**
     * 框架自建输入视图这条路径也要给旧视图收尾（`BUG.md` L-1044）。
     *
     * `recreateKeyboardView` 会调 `stopPanelBackgroundWork`，而框架自己调
     * `JinnIme.onCreateInputView()`（窗口 / 配置变更后重建输入视图）时不经过它 ——
     * 漏掉的后果是每次重建漏三条常驻线程、在途任务还钉住旧视图树。
     * 顺序也要钉住：收尾必须在覆盖 `pinyinKeyboard` 之前，否则拿不到旧引用。
     */
    @Test
    fun 新建输入视图时要给旧视图收尾() {
        val src = TestSources.codeSource("JinnIme.kt")
        val body = src.substringAfter("override fun onCreateInputView(): View {")
        val stop = body.indexOf("stopPanelBackgroundWork()")
        val assign = body.indexOf("pinyinKeyboard = pinyin")
        assertTrue("onCreateInputView 里要调收尾", stop > 0)
        assertTrue("收尾必须在覆盖字段之前", assign > 0 && stop < assign)
    }

    /**
     * 目录授权的「还」侧（`BUG.md` L-1037）。
     *
     * 取授权只发生在图库设置页，而此前只有取没有还：换目录 / 清绑定之后旧目录仍对本应用可读，
     * 换过几次就攒下几条再也不会用到的目录读权限。判据三条 —— 要有释放调用、清绑定要释放、
     * 换目录只在**旧的不同**时释放（相同会把刚拿到的还掉）。
     */
    @Test
    fun 换目录与清绑定要交出旧授权() {
        val src = TestSources.codeSource("GallerySettingsActivity.kt")
        assertTrue("要有释放接口的调用", "releasePersistableUriPermission" in src)
        assertTrue("清绑定要一并释放", "releaseTreePermission(prefs.galleryTreeUri)" in src)
        assertTrue(
            "换目录时旧的不同才释放（相同会把刚拿到的还掉）",
            "previous != uri.toString()" in src,
        )
    }

    /**
     * 本批三条低风险的收敛点（`BUG.md` L-1039 / L-1040 / L-1042）。
     *
     * 都是「界面上说不清」型：指路的入口名对不上、解不出图没有任何痕迹、标题与状态行互相矛盾。
     */
    @Test
    fun 面板文案与解码痕迹的收敛点() {
        val panel = TestSources.codeSource("GalleryPanelView.kt")
        // L-1039：指路要指向设置页真实存在的入口名
        val binding = TestSources.lineOf(panel, "const val TEXT_NEEDS_BINDING")
        assertTrue("指路要用设置页的入口名", "图库快贴功能" in binding)
        assertFalse("不再出现已不存在的入口名", "图库快贴目录" in binding)
        // L-1040：解码失败要留痕迹（只记序号与档位，不记路径）
        val thumbs = TestSources.blockAfter(panel, "private fun loadThumbs(")
        assertTrue("失败分支要记日志", "缩略图解码失败" in thumbs)
        assertFalse("日志不得带路径", "lastPathSegment" in thumbs)
        // L-1049：取消不是失败 —— 代际不符的任务先退出，别把收起面板刷成「解码失败」
        val genCheck = thumbs.indexOf("if (gen != generation) {")
        assertTrue("代际作废要提前返回", genCheck > 0)
        assertTrue("先判代际再解码", genCheck < thumbs.indexOf("val bmp = decodeThumb("))
        // L-1042：标题回填要有代际守卫，未绑定态要复位
        val list = TestSources.blockAfter(panel, "private fun listImages(")
        assertTrue("标题回填要判代际", "if (gen == generation) title.text" in list)
        val render = TestSources.blockAfter(panel, "private fun render(state: State?)")
        assertTrue("未绑定态复位标题", "if (state == State.NeedsBinding) title.text = TEXT_TITLE_DEFAULT" in render)
    }

    /**
     * 选图中转页的重建分支必须自己收尾（BUG.md L-1062）。
     *
     * 复制进行中（上限 20MB，可达数秒）旋转屏幕或定时换色触发 `recreate()` 时，新实例若既不重拉
     * 选择器也不 finish，就留下一个透明页常驻前台；而旧实例上那句收尾 `finish()` 是空操作。
     */
    @Test
    fun `选图中转页重建后必须收尾`() {
        val src = TestSources.codeSource("GalleryPickActivity.kt")
        val create = TestSources.blockAfter(src, "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue("首次创建要拉起选择器", "picker.launch(" in create)
        // 收尾必须**受「复制在飞」约束**（BUG.md L-1381）：无条件 finish() 会收掉仍待投递的
        // 选择结果（重建发生在选择器还没返回时），把用户刚选的图静默丢掉
        // 结构式正则（BUG.md L-1384）：原先拆成「else if (copyInFlight)」+「finish()」两个独立子串，
        // 把 finish() 挪出分支（放到 onCreate 末尾无条件执行）仍会绿 —— 而那会让首次创建拉起
        // 选择器后立刻收尾、每次都丢图
        assertTrue(
            "重建分支只在复制在飞时收尾（否则会丢掉待投递的选择结果）",
            Regex(
                """else if \(copyInFlight\)[^{]*\{[^}]*finish\(\)""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(create),
        )
        assertTrue("复制开始前要置「在飞」标记", "copyInFlight = true" in src)
        assertTrue("复制收尾要清「在飞」标记", "copyInFlight = false" in src)
    }

    /**
     * 落名失败也不许把 `.tmp` 交出去。
     *
     * `FileProvider.getType` 按**后缀**查 `MimeTypeMap`，`.tmp` 一律 `application/octet-stream`
     * ⇒ 靠 MIME 分流的宿主把图当普通文件处理（回执「已复制」却粘贴不出图）。
     * 所以 temp→正式名这一步只能有两条出路：改名 / 复制成功，或者按失败报出来。
     */
    @Test
    fun 落名失败不得交出临时文件() {
        val src = TestSources.codeSource("GalleryInsert.kt")
        val finalize = TestSources.blockAfter(src, "private fun finalize(temp: File, named: File)")
        assertTrue("先试改名", "if (temp.renameTo(named)) return named" in finalize)
        assertTrue("改名失败要整份复制到正式名", "copyTo(output)" in finalize)
        assertTrue("两条路都不成要报失败（返回 null）", "return null" in finalize)
        // 反向：两条落盘路径都不得再把 temp 当结果交出去（那是 .tmp 泄漏到 MIME 的唯一入口）
        val copy = TestSources.blockAfter(src, "fun copyToCache(context: Context, uri: Uri)")
        val stage = TestSources.blockAfter(src, "fun stageForInsert(context: Context, bytes: ByteArray, mime: String)")
        for ((name, body) in listOf("copyToCache" to copy, "stageForInsert" to stage)) {
            assertFalse("$name 不得把临时件当结果", "else temp" in body)
            assertTrue("$name 必须经 finalize 落名", "finalize(temp, named)" in body)
        }
    }

    /**
     * 空目录也要露出重绑入口（BUG.md L-1076）。
     *
     * 部分 DocumentsProvider 在目录被删 / 授权失效时返回**空 cursor** 而非 null，
     * 面板落入「这个目录里没有图片」；此时若把重绑入口藏起来，用户没有任何出路。
     */
    @Test
    fun 图库空态也必须露出重绑入口() {
        val src = TestSources.codeSource("GalleryPanelView.kt")
        val render = TestSources.blockAfter(src, "private fun render(state: State?)")
        assertTrue(
            "空态必须与绑定异常态一起露出重绑入口",
            "|| state == State.Empty" in render.substringAfter("rebindRow.visibility ="),
        )
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun 缩略图采样随行高变化() {
        assertEquals("5 列 40dp 的格子", 32, thumbSampleForEdge(94))
        assertEquals("5 列默认行高的格子", 16, thumbSampleForEdge(200))
        assertEquals("极小格子封顶", 32, thumbSampleForEdge(40))
        assertEquals("大格子由内存下限兜住", 8, thumbSampleForEdge(600))
        assertTrue("行高越大采样越小（解码越大）", thumbSampleForEdge(200) < thumbSampleForEdge(94))
    }

}
