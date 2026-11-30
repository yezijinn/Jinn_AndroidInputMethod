package com.jinn.inputmethod

import android.content.ClipDescription
import android.content.Context
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.core.content.FileProvider
import java.io.File

/**
 * 图库快贴：把选中的图片经 `commitContent` 插入当前宿主输入框。
 *
 * 职责：托管「选图 → 复制进私有 cache → 待插入」的桥，以及在 IME 有 `InputConnection` 时执行插入。
 * 入口显隐由 `JinnIme` 按宿主声明决定（见 [canHostAccept]）。
 *
 * 插入约束（2026-10-07）：微信 / Telegram / 豆包 / Grok 均已验证。
 * - 图片必须先复制进应用私有目录：Photo Picker 的 URI 只能授权给本应用，
 *   转授不了宿主（授权方是 MediaProvider），只有自家 FileProvider 的 URI 才能 grant 给宿主；
 * - `commitContent` **必须**带 [InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION]：
 *   缺了它微信会「假成功」—— 返回 true 却把 `content://` 当纯文本贴进输入框（实测踩到过）；
 * - **返回值不可信**：闲鱼、DeepSeek 返回 true 却毫无效果，因此入口只按声明显隐，
 *   返回值仅记日志，不作判据。
 */
internal object GalleryInsert {

    /** 选图页读取发起输入框标识的 Intent extra（值是 [galleryFieldKeyOf] 的结果） */
    const val EXTRA_HOST_KEY = "com.jinn.inputmethod.extra.GALLERY_HOST_KEY"

    /** 存放待插入图片的 cache 子目录（须与 `res/xml/share_file_paths.xml` 的 cache-path 一致，守卫对拍） */
    internal const val DIR_NAME = "gallery_share"

    /** 单张上限：超过直接放弃（避免把几百 MB 的原图复制进 cache） */
    const val MAX_BYTES = 20L * 1024 * 1024

    /**
     * 超限提示：数字由 [MAX_BYTES] 拼出，调阈值时不会与提示脱节（L-1017）。
     *
     * 放在这里而不是选图页的 `private companion`：那样守卫只能靠字符串钉，
     * 断言不到实际输出（L-1021）。
     */
    internal fun tooLargeText(): String = "图片超过 ${MAX_BYTES / 1024 / 1024}MB，未插入"

    /** cache 总字节上限（基准）：与保留张数共同约束驻留量，单张上限再大也不会无界堆积 */
    private const val MAX_CACHE_BYTES = 60L * 1024 * 1024

    /** 桥的有效期：选完图到回到原输入框之间可能隔一会儿，超时丢弃（同 `pendingPasteText` 思路） */
    private const val TTL_MS = 60_000L

    /**
     * 清理时无条件保留的最新张数。
     *
     * 取 2 而不是 1：`commitContent` 交给宿主的是文件 URI，宿主读取是异步的；用户连选多张时
     * 「正在被读的」往往是最新那张与上一次插入的那张（L-1003）。
     */
    private const val PROTECTED_RECENT = 2

    /**
     * 生效的 cache 总字节上限：基准 [MAX_CACHE_BYTES]，低内存档按 [DeviceTier] 折半（MEM-04b / 契约 C-3）。
     *
     * 由 [settleCacheBudget] 在有 Context 时落定；[trimCache] 只读它 —— 裁剪路径（putPending）手上
     * 没有 Context，而档位在进程存活期间不变，落定一次就够。
     */
    @Volatile
    private var effectiveCacheBytes = MAX_CACHE_BYTES

    /**
     * 落定生效的缓存预算（低内存档折半），每个入档入口都要调。
     *
     * 入档路径有两条：[copyToCache]（选图页）与 [stageForInsert]（剪贴板图片的两个出库路径）。
     * 只在选图那条落定时，从不用选图、只从剪贴板贴图的设备会一直按基准 60MB 裁剪 ——
     * 档位折半与「保留张数随之变 3」对这条链路整体不生效（MEM-04b 的落点漏了一半）。
     */
    private fun settleCacheBudget(context: Context) {
        effectiveCacheBytes = DeviceTier.budget(context, MAX_CACHE_BYTES)
    }

    /**
     * 保留张数上限：由**生效的**总字节上限与单张上限反推（标准档 60MB ÷ 20MB = 3），再加受保护的最近两张。
     *
     * 不写死魔数（L-1007）：三者在单张上限下互斥，写死会让后来调参的人以为「放宽张数就能多留」。
     * 折半后仍是 3（30MB ÷ 20MB = 1，再加 2）—— 注意这里只对齐了**张数**：折半档的字节预算（30MB）
     * 装不下三张满额（3×20MB），所以队内文件必须由 [putPending] 额外保护，否则最旧那张会被字节判掉。
     */
    private fun keepFiles(effectiveBytes: Long = effectiveCacheBytes): Int =
        (effectiveBytes / MAX_BYTES).toInt() + PROTECTED_RECENT

    private const val TAG = "GalleryInsert"

    /** FileProvider authority 后缀：与 `AndroidManifest.xml` 的 `android:authorities` 后缀一致（BUG.md L-1022） */
    internal const val FILE_PROVIDER_AUTHORITY_SUFFIX = ".share"

    /** 选图复制的三种结果：失败要能区分原因，界面才好给准确提示 */
    internal sealed interface CopyResult {
        class Ok(val file: File, val mime: String) : CopyResult
        object TooLarge : CopyResult
        object ReadFailed : CopyResult
    }

    /**
     * 本次提交的结果。
     *
     * `Submitted` 只代表提交调用返回 true —— 「宿主是否真的收下」仍以宿主表现为准（见类注释），
     * 调用方不可把它当成成功承诺；`FileMissing` / `NoConnection` 是本地可判定的失败，
     * 其中 `FileMissing` 弹提示、`NoConnection` 只留日志并丢弃（L-1006）。
     */
    internal enum class InsertResult { Submitted, Rejected, NoConnection, FileMissing, UriFailed }

    /**
     * 待插入的一张图。
     *
     * [hostKey] 是发起选图时的**输入框**标识（见 [galleryFieldKeyOf]），取不到时为 null、比对时放行。
     */
    internal class Picked(val file: File, val mime: String, val hostKey: String?)

    private class Pending(val picked: Picked, val atMs: Long)

    /**
     * 排队上限（`BUG.md` L-1041）。
     *
     * 与缓存裁剪对齐：最新 [PROTECTED_RECENT] 张无条件保留，第 3 张在**标准档**也必定留着 ——
     * 2 × [MAX_BYTES] + [MAX_BYTES] 正好等于 [MAX_CACHE_BYTES]，不触发字节淘汰。
     * ⚠ 折半档（低内存）下这个等式不成立：预算只有 30MB，三张满额会淘汰最旧那张 ⇒
     * 靠 [putPending] 把队内文件计入保护位来保证「队列里最多这三张对应的文件都还在」。
     */
    private const val MAX_PENDING = 3

    private val pendingLock = Any()

    /**
     * 待插入队列（`BUG.md` L-1041）。
     *
     * 原先是一个覆盖式单槽：连点两张时后一张把前一张挤掉，而 `flushPendingGalleryImage` 只被触发
     * 一次（`ui.post`）⇒ 有一张被静默丢弃、连提示都没有。改成有界队列后按点击顺序逐张落下去。
     * 写侧在 `BackgroundIo` 线程、读侧在主线程，故整体加锁。
     */
    private val pending = ArrayDeque<Pending>()

    /**
     * 宿主输入框是否声明可接收图片。
     *
     * 入口显隐的**唯一判据**（实测：声明空的宿主必定不可用；声明了也不一定可用，
     * 但没有声明就绝无可能，故按声明过滤即可避免把入口露给永不可用的宿主）。
     */
    fun canHostAccept(mimeTypes: Array<String>?): Boolean =
        mimeTypes?.any { it == "*/*" || it.startsWith("image/") } == true

    /**
     * 声明列表里**是否收得下**某一种具体类型（[canHostAccept] 只回答「有没有声明过任一种」，
     * 判不了某张具体图 —— 宿主只声明 png 时它照样 true，L-1058）。
     *
     * 全通配与 image 通配视作放行：宿主自己没挑明具体类型，无从预判，
     * 交回「声明了也不一定可用」的口径。其余按**精确相等**比对 —— 这一层是收紧过滤
     * （多挡一次并给出可见提示，好过图上不去而毫无反应），不做家族推断。
     */
    fun acceptsMime(mimeTypes: Array<String>?, mime: String): Boolean {
        if (mimeTypes.isNullOrEmpty()) return false
        // 宿主没挑明具体类型（全通配 / image 通配）：不写通配字面量 —— 「提交出去的类型必须是具体的」
        // 是另一条口径（GalleryInsertTest.图片类型按文件头嗅探且兜底不用通配 钉着提交侧）
        // 只认全通配与 image 通配；video/*、text/* 等非图片家族不代表收图，不能据此放行
        // （入口 canHostAccept 同口径：只认 */* 或 image/ 开头，避免把图交给不收图的宿主）
        if (mimeTypes.any { it == "*/*" || it == "image/*" }) return true
        return mimeTypes.any { it == mime }
    }

    /**
     * **图库专用**的输入框标识：包名 + `fieldId` + 输入类型 + `imeOptions`，全部取自宿主给的静态属性。
     *
     * 为什么不与粘贴暂存（`fieldKeyOf`，只有包名 + fieldId）共用：`EditorInfo.fieldId` 由宿主自定，
     * 自绘输入框（微信聊天框等）常恒为同一个值 ⇒ 单靠包名 + fieldId 区分不出同一应用的不同会话，
     * 图片会被插进用户刚切过去的那个（L-1005）。图库的误插代价（图片进了别的会话，落在收到即发的
     * 宿主上等于发出去）高于文本粘贴，故这里用更宽的判据。
     *
     * `hintText` **不参与**（L-1008）：它随输入状态变 —— 点「图库」时输入框已聚焦，placeholder 多半
     * 已被宿主收起或换过文案，选完图回来是重新聚焦的一刻，两次采样对不上就会把同一个输入框判成
     * 「换了框」，合法选图被丢弃。签名两侧一个在上面取、一个在 `flushPendingGalleryImage` 里取，
     * 只能比稳定量。
     */
    internal fun galleryFieldKeyOf(info: EditorInfo?): String? {
        val i = info ?: return null
        val pkg = i.packageName ?: return null
        if (pkg.isEmpty()) return null
        return "$pkg#${i.fieldId}#${i.inputType}#${i.imeOptions}"
    }

    /**
     * 发起时与提交时是否仍是同一个输入框（两侧都是 [galleryFieldKeyOf] 的结果）。
     *
     * 口径与粘贴键 / 图库快贴一致：两侧都取到且不相等才判「换了框」；任一侧取不到时放行，
     * 不因缺信息丢掉用户的一次点击。
     */
    internal fun sameField(origin: String?, current: String?): Boolean =
        origin == null || current == null || origin == current

    /** 待插入张数（锁内取）：裁剪时要按它把队内文件计入保护位，见 [trimCache] 的 `extraProtect` */
    private fun pendingSize(): Int = synchronized(pendingLock) { pending.size }

    /**
     * 待插入队列里那几个**文件名**（锁内取）。
     *
     * 张数保护是位置式的（「最近 N 位」），队内那张一旦被更晚的非入队落盘挤到后面就失效 ——
     * 剪贴板历史页的「复制」、面板点图、兜底通道都会往同一目录写新文件却**不入队**。
     * 按身份豁免才是「队内文件绝不被字节清理删掉」这条不变量的正确表达。
     */
    private fun pendingNames(): Set<String> = synchronized(pendingLock) {
        pending.mapTo(HashSet(pending.size)) { it.picked.file.name }
    }

    /** 复制完成后调用：按点击顺序排队，超出 [MAX_PENDING] 丢最旧的（连带删掉它的明文暂存件） */
    fun putPending(file: File, mime: String, hostKey: String?) {
        val dropped = ArrayList<File>(1)
        var queued = 0
        synchronized(pendingLock) {
            pending.addLast(Pending(Picked(file, mime, hostKey), System.currentTimeMillis()))
            while (pending.size > MAX_PENDING) {
                pending.removeFirst().picked.file.let { dropped.add(it) }
            }
            queued = pending.size
        }
        // 丢弃即删：队列里的图还没提交给宿主，留着没人会用；
        // 只等下次选图的 trimCache 回收的话，用户此后不再选图就一直占着明文。
        dropped.forEach { runCatching { it.delete() } }
        // 队内文件一并保护：否则折半档的字节预算会把最旧那张判掉，宿主随后读到「图片已失效」
        trimCache(file.parentFile, queued, pendingNames())
    }

    /**
     * 取桥的结果（三态）。
     *
     * 别把「没有待插入」与「有但过期」合并成一个 null：过期丢弃是**本地可判定**的失败，
     * 调用方要能区分并留痕（L-1014）。
     */
    internal sealed interface TakeResult {
        /** 桥里没有东西（用户没选图，或已被上一次取走） */
        object None : TakeResult

        /** 有待插入的图片且未过期 */
        class Ready(val picked: Picked) : TakeResult

        /** 有图片但已超过有效期，已丢弃 */
        object Expired : TakeResult
    }

    /**
     * 取队首（一次性：无论哪种结果都把**这一项**移出）。
     *
     * 队首过期只代表这一张该丢，后面的照旧可取 —— 调用方拿到 [TakeResult.Expired] 后应当继续取
     * （`flushPendingGalleryImage` 的循环就是这么做的），别把它当成「整队作废」。
     */
    fun takePending(): TakeResult {
        val p = synchronized(pendingLock) { pending.removeFirstOrNull() } ?: return TakeResult.None
        return if (System.currentTimeMillis() - p.atMs <= TTL_MS) {
            TakeResult.Ready(p.picked)
        } else {
            // 过期丢弃同样是「这张再也不用了」，明文件一并删（与 putPending / clearPending 同口径）
            runCatching { p.picked.file.delete() }
            TakeResult.Expired
        }
    }

    /**
     * 丢掉队列里剩下的，返回丢掉的张数（供调用方留痕）。
     *
     * 用在「这批图已经不该插了」的两个场合：输入框已变更、输入会话已结束 ——
     * 剩下那几张同属那个旧框 / 旧会话，留着只会在下一次 flush 落到别处。
     */
    internal fun clearPending(): Int {
        val dropped = ArrayList<File>()
        val n = synchronized(pendingLock) {
            val size = pending.size
            while (pending.isNotEmpty()) dropped.add(pending.removeFirst().picked.file)
            size
        }
        // 同 [putPending]：整队作废时明文件一并删掉，不留给下一次 trimCache
        dropped.forEach { runCatching { it.delete() } }
        return n
    }

    /**
     * 执行插入。返回值见 [InsertResult] —— 它是**本地**判定（文件还在不在、有没有连接、调用是否被接受），
     * 不代表宿主真的收下了（见类注释）。
     */
    fun commit(ime: JinnIme, file: File, mime: String): InsertResult {
        // 文件可能已被系统清 cache 或清理逻辑删掉：URI 仍能构造、commitContent 也可能返回 true，
        // 宿主却读到空内容且没有提示 —— 显式拦下并让调用方说话（L-1004 / L-1006）
        if (!file.exists() || file.length() == 0L) {
            Diagnostics.w(TAG, "待插入图片已不存在（${file.name}），跳过提交")
            return InsertResult.FileMissing
        }
        val ic: InputConnection = ime.currentInputConnection ?: return InsertResult.NoConnection
        val uri = runCatching {
            FileProvider.getUriForFile(ime, "${ime.packageName}$FILE_PROVIDER_AUTHORITY_SUFFIX", file)
        }.getOrNull() ?: run {
            // 本地构造失败（文件落在 cache 外 / authority 不匹配）：与「宿主拒收」分开成一档 ——
            // 混在一起时两种原因在诊断包里长得一样、界面也无提示（BUG.md L-1074）
            Diagnostics.w(TAG, "图片 URI 构造失败: ${file.name}")
            return InsertResult.UriFailed
        }
        val item = InputContentInfo(uri, ClipDescription("jinn-gallery", arrayOf(mime)), null)
        val flags = InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
        val submitted = runCatching { ic.commitContent(item, flags, null) }.getOrDefault(false)
        return if (submitted) InsertResult.Submitted else InsertResult.Rejected
    }

    /**
     * 把选中的图片复制进私有 cache。在后台线程调用（原图可能几十 MB）。
     *
     * 类型按文件头嗅探（`ClipboardImageCodec.sniffMimeOrNull`），认不出时才退回宿主声明
     * （`ContentResolver.getType`），两者都没有时用 [sniffImageMime] 的具体兜底；**不回退通配类型**
     * —— `ClipDescription` 要求具体类型，通配属未定义用法（L-1009 / L-1060）。文件名带最终类型的扩展名，
     * 供按后缀判类型的宿主使用。
     */
    fun copyToCache(context: Context, uri: Uri): CopyResult {
        // 落定生效的 cache 上限（MEM-04b）：低内存档折半，裁剪与保留张数都跟着它走
        settleCacheBudget(context)
        val resolver = context.contentResolver
        val declared = resolver.getType(uri)?.takeIf { it.startsWith("image/") }
        val dir = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val temp = File(dir, "pick_$stamp.tmp")
        return try {
            resolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    // 空读闸：`read()` 返回 0 与 -1 不是一回事。本地 FileInputStream 不会返回 0，
                    // 但系统相册 / 云盘走的是 ContentProvider（可能非阻塞、可能代理），契约不成立 ——
                    // 把 0 当 EOF 会把**读了一半的图**当成完整件交给宿主（半张图/灰块，界面无提示），
                    // 同时 total 预算与「≤ MAX_BYTES」判定一起失真。同 ConfigCrypto.readFully 口径。
                    var emptyReads = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) {
                            if (++emptyReads > MAX_EMPTY_READS) {
                                temp.delete()
                                return CopyResult.ReadFailed
                            }
                            continue
                        }
                        emptyReads = 0
                        total += n
                        if (total > MAX_BYTES) {
                            temp.delete()
                            return CopyResult.TooLarge
                        }
                        output.write(buf, 0, n)
                    }
                }
            } ?: return CopyResult.ReadFailed
            if (temp.length() == 0L) {
                temp.delete()
                return CopyResult.ReadFailed
            }
            // 头部嗅探优先于声明（BUG.md L-1060）：SAF 源常按扩展名报类型（改名文件同理），
            // 声明是 image/* 与内容是什么之间原本没有任何核对，任意二进制都能以「图片」名义
            // 被交给收到即发的宿主。这里读一次 12 字节头：嗅探得出具体类型就以它为准，
            // 声明只在嗅探认不出时兜底（BMP / TIFF 等本项目不嗅探的真实图片仍走得通）。
            val head = readHead(temp)
            val sniffed = ClipboardImageCodec.sniffMimeOrNull(head)
            if (sniffed != null && declared != null && sniffed != declared) {
                Diagnostics.w(TAG, "选图类型不一致：声明=$declared 字节=$sniffed，按字节为准")
            }
            // 嗅探认不出、而字节明显是别的东西（PDF / ZIP / 可执行等）时拒收 —— 声明为
            // image/* 不足以放行，入口是 ImageOnly 选择器，这种「名实不符」只会来自不可信源
            if (sniffed == null && looksLikeNonImage(head)) {
                temp.delete()
                Diagnostics.w(TAG, "选图内容不是图片（声明=$declared），已拒收")
                return CopyResult.ReadFailed
            }
            val mime = sniffed ?: declared ?: sniffImageMime(head)
            val named = File(dir, "pick_$stamp.${extOf(mime)}")
            // 落名失败宁可报错也不交 .tmp 出去：`FileProvider.getType` 按**后缀**判类型，
            // `.tmp` 一律 `application/octet-stream`，靠 MIME 分流的宿主就把图当文件处理了。
            val staged = finalize(temp, named) ?: return CopyResult.ReadFailed
            CopyResult.Ok(staged, mime)
        } catch (t: Throwable) {
            temp.delete()
            Diagnostics.w(TAG, "选图复制失败: ${t.javaClass.simpleName}:${t.message}")
            CopyResult.ReadFailed
        }
    }

    /**
     * 把一份**已在内存里**的图片字节落进 cache（剪贴板图片的两个出库路径用：点图插入、
     * 「复制到剪贴板」的回退文件）。返回落盘文件；失败返回 null。
     *
     * 与 [copyToCache] 的分工：那条从外层 URI 拷贝（选图页场景，带 20MB 闸）；这条的字节来自
     * 库内解密，体积在入库时已受过单张上限约束，不再设闸。落点与保留策略沿用同一目录
     * （`share_file_paths.xml` 已暴露、`trimCache` 保护最近几张），命名用 `clip_` 前缀与选图不撞名。
     *
     * 预算同样按档位落定（[settleCacheBudget]）：只从剪贴板贴图、从不用选图页的设备，
     * 不能因此一直按基准预算裁剪。
     *
     * 调用方必须在后台线程（写盘是 IO）。
     */
    fun stageForInsert(context: Context, bytes: ByteArray, mime: String): File? {
        if (bytes.isEmpty()) return null
        settleCacheBudget(context)
        val dir = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val temp = File(dir, "clip_$stamp.tmp")
        return try {
            temp.outputStream().use { it.write(bytes) }
            if (temp.length() == 0L) {
                temp.delete()
                return null
            }
            val named = File(dir, "clip_$stamp.${extOf(mime)}")
            val staged = finalize(temp, named) ?: return null
            // 裁剪必须看得见待插入队列：这条入档链与 `putPending` 不是同一个调用点
            // （`fallbackToClipboard` / 剪贴板历史页都在这里落盘），只按「最近两张」保护时，
            // 队列里第三张会被字节预算判掉，随后 `commit` 报「图片已失效」。
            trimCache(dir, pendingSize(), pendingNames())
            staged
        } catch (t: Throwable) {
            temp.delete()
            Diagnostics.w(TAG, "剪贴板图片落 cache 失败: ${t.javaClass.simpleName}")
            null
        }
    }

    /**
     * 把写完的临时件落成 [named]，返回最终文件；两种落名手段都失败时返回 null。
     *
     * **绝不把 `.tmp` 交出去**：`FileProvider.getType` 按后缀查 `MimeTypeMap`，
     * `.tmp` 不在表里 ⇒ 提交出去的条目类型变 `application/octet-stream`，靠 MIME 分流的宿主
     * 就把图当普通文件处理（「已复制」却粘贴不出图）。内容已经在 temp 里，改名不行就整份复制到
     * 正确名字，比丢弃省事；复制也不成才报失败。
     */
    private fun finalize(temp: File, named: File): File? {
        if (temp.renameTo(named)) return named
        val copied = runCatching {
            temp.inputStream().use { input -> named.outputStream().use { output -> input.copyTo(output) } }
            named.length() == temp.length()
        }.getOrDefault(false)
        if (copied) {
            temp.delete()
            Diagnostics.w(TAG, "改名失败，已复制到 ${named.name}")
            return named
        }
        named.delete()
        temp.delete()
        Diagnostics.w(TAG, "图片落名失败（改名与复制都不成），按失败处理")
        return null
    }

    /**
     * 字节头是否明显**不是**图片（纯函数，供守卫枚举格式）。
     *
     * 只列「一眼能认出的非图片容器」：PDF / ZIP 系（含 docx、apk、jar）/ RAR / 7z / gzip /
     * PE（MZ）/ ELF。BMP（"BM"）、TIFF 等真图片**不在此列** —— 它们只是本项目不嗅探，
     * 声明为图片类型时仍照常放行（[sniffImageMime] 的 png 兜底不参与这里的分支）。
     */
    internal fun looksLikeNonImage(head: ByteArray): Boolean {
        fun at(i: Int): Int = if (i < head.size) head[i].toInt() and 0xFF else -1
        return when {
            // %PDF
            at(0) == 0x25 && at(1) == 0x50 && at(2) == 0x44 && at(3) == 0x46 -> true
            // PK\x03\x04（ZIP / jar / docx / apk）
            at(0) == 0x50 && at(1) == 0x4B && at(2) == 0x03 && at(3) == 0x04 -> true
            // Rar!
            at(0) == 0x52 && at(1) == 0x61 && at(2) == 0x72 && at(3) == 0x21 -> true
            // 7z\xBC\xAF
            at(0) == 0x37 && at(1) == 0x7A && at(2) == 0xBC && at(3) == 0xAF -> true
            // \x1f\x8b（gzip）
            at(0) == 0x1F && at(1) == 0x8B -> true
            // MZ（PE 可执行）
            at(0) == 0x4D && at(1) == 0x5A -> true
            // \x7fELF
            at(0) == 0x7F && at(1) == 0x45 && at(2) == 0x4C && at(3) == 0x46 -> true
            else -> false
        }
    }

    /**
     * 读文件头供嗅探用（[sniffImageMime] / [looksLikeNonImage] / `ClipboardImageCodec.sniffMimeOrNull`）。
     * 读不到给空数组，嗅探自然走兜底。
     */
    private fun readHead(file: File): ByteArray = runCatching {
        val head = ByteArray(12)
        var filled = 0
        java.io.FileInputStream(file).use { input ->
            // 单次 read 允许短读，循环读到 12 字节或 EOF（L-1012）
            while (filled < head.size) {
                val n = input.read(head, filled, head.size - filled)
                if (n <= 0) break
                filled += n
            }
        }
        if (filled == 0) ByteArray(0) else head.copyOf(filled)
    }.getOrDefault(ByteArray(0))

    /**
     * 按文件头判图片类型（纯函数，供守卫枚举格式）。
     *
     * 认 JPEG / PNG / GIF / WebP / HEIF 家族 / AVIF 六种形态，都不是时兜底 `image/png` ——
     * 兜底必须是**具体**类型：通配属性在 `ClipDescription` 里是无定义行为，严格解析的宿主会直接认不出。
     * ISO-BMFF 的 brand 决定 HEIF 家族还是 AVIF，只判偏移 4 的 `ftyp` 会把 AVIF 当成 HEIC（L-1011）；
     * 两者都不是（MP4 的 `isom` 等）同样走兜底 —— 入口是 `PickVisualMedia.ImageOnly`，正常拿不到视频。
     */
    internal fun sniffImageMime(head: ByteArray): String {
        fun at(i: Int): Int = if (i < head.size) head[i].toInt() and 0xFF else -1
        fun tag4(from: Int): String = buildString {
            for (k in from until from + 4) {
                val b = at(k)
                if (b < 0) return ""
                append(b.toChar())
            }
        }
        return when {
            at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> "image/jpeg"
            at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 -> "image/png"
            at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 -> "image/gif"
            at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
                at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50 -> "image/webp"
            tag4(4) == "ftyp" -> when (val brand = tag4(8)) {
                "avif", "avis" -> "image/avif"
                "mif1", "msf1" -> "image/heic"
                // 其余 HEIF 家族 brand（heic / heix / hevc / hevx / heim / heis …）都以 he 起头
                else -> if (brand.startsWith("he")) "image/heic" else "image/png"
            }
            else -> "image/png"
        }
    }

    /**
     * 与 [sniffImageMime] 结果对应的扩展名（internal：剪贴板图片的导出/转移命名同用，见
     * `ClipboardImageExport`；两处必须同源，否则同一张图在图库链路与剪贴板链路的后缀可能不同）。
     *
     * 未列出的类型（`image/bmp`、`image/tiff` 等）取 MIME 子类型当扩展名，滤掉非字母数字 ——
     * 固定给 `png` 会让后缀与内容不符（L-1011）。
     */
    internal fun extOf(mime: String): String = when (mime) {
        "image/jpeg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/avif" -> "avif"
        else -> mime.substringAfter('/', "").filter { it.isLetterOrDigit() }.ifEmpty { "png" }
    }

    /**
     * 应清理的文件（纯函数，供守卫枚举场景）。
     *
     * 入参按**最近使用在前**排序。最新 [protectRecent] 张无条件保留 —— 宿主读取是异步的，
     * 刚提交与上一次提交的都可能仍在被重读，删掉在界面上表现为「发出去的图裂了」（L-1003）；
     * [mustKeep] 里的文件名按身份无条件保留（队内待插入队列）：位置保护只看「最近几位」，
     * 而队列里的文件可能被更晚的非入队落盘挤到后面，那时只有身份能救它。
     * 其余按「保留 [keepFiles] 张 + 保留集总字节不超过 [maxBytes]」淘汰，超出即删最旧。
     */
    internal fun staleFilesForTrim(
        entries: List<Pair<File, Long>>,
        keepFiles: Int,
        maxBytes: Long,
        protectRecent: Int = PROTECTED_RECENT,
        mustKeep: Set<String> = emptySet(),
    ): List<File> {
        val out = ArrayList<File>()
        var keptBytes = 0L
        entries.forEachIndexed { idx, (file, len) ->
            if (idx < protectRecent || file.name in mustKeep) {
                keptBytes += len
                return@forEachIndexed
            }
            val tooMany = idx >= keepFiles
            val tooBig = keptBytes + len > maxBytes
            if (tooMany || tooBig) out.add(file) else keptBytes += len
        }
        return out
    }

    /**
     * 目录内按「保护最近若干张 + 保留张数 + 总字节」清理（判据见 [staleFilesForTrim]）。
     *
     * [extraProtect] / [mustKeep] 都是把**队内待插入**的文件纳入保护：清理按字节预算淘汰，而折半档
     * 的预算与 [MAX_PENDING] 互斥 —— 三张都在队里时，最旧那张会被预算判掉，`commit` 随即报
     * 「图片已失效」（队内文件本该由队列自己管理，不该被字节清理顺手删掉）。
     * 张数是粗保护（最新 N 位），[mustKeep] 才是精确的那一条；两者并存是因为前者还承担
     * 「最近提交过、宿主可能仍在异步读」的语义（L-1003）。
     */
    private fun trimCache(dir: File?, extraProtect: Int = 0, mustKeep: Set<String> = emptySet()) {
        val files = dir?.listFiles() ?: return
        val entries = files.sortedByDescending { it.lastModified() }.map { it to it.length() }
        staleFilesForTrim(
            entries,
            keepFiles(),
            effectiveCacheBytes,
            protectRecent = PROTECTED_RECENT + extraProtect,
            mustKeep = mustKeep,
        ).forEach { it.delete() }
    }

    /**
     * 连续空读上限（与 `ConfigCrypto.readFully` 同值同口径）。
     *
     * `InputStream.read` 返回 0 在本地文件上不会出现，但 ContentProvider（系统相册 /
     * 云盘 / 第三方 DocumentsProvider）可能是非阻塞或代理流，契约不保证 `len > 0` 时
     * 不返回 0。把 0 当 EOF 会把读了一半的图当成完整件交给宿主；不处理则是空转死循环。
     */
    private const val MAX_EMPTY_READS = 64
}
