package com.jinn.inputmethod

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * 搜索的一次解密窗口条数。
 *
 * 分块查询会把整个窗口逐条解密后才返回，故单次内存峰值 ≈ 窗口条数 × 单条上限 × 放大系数
 * （见 [ClipboardStore.decryptWindowPeakBytes]，放大是为了计入 base64 密文与 UTF-16 String）。
 * 50 条 ≈ 31.25MB（最坏情形，实测常驻约 29.8MB），早先的 300 条约 196MB。
 * 调整本值后必须让 `ClipboardLimitsTest` 的窗口预算护栏通过。
 */
internal const val SEARCH_WINDOW_ITEMS = 50

/**
 * 顶部搜索面板（挂在候选栏上方，独立于剪贴板面板与 26 键区）。
 *
 * 进入搜索时：搜索面板显示在 IME 最顶部（整体高度增加），
 * 剪贴板面板退出、下方恢复正常 26 键；26 键与候选输入经
 * [appendSearch] 路由到搜索框，TextWatcher debounce 后在后台解密过滤剪贴板历史。
 * 布局（自上而下）：命中结果列表 → 空态/截断提示行 → 搜索输入框 → 候选栏（键盘自身） → 26 键 → 空格底栏。
 *
 * 性能：
 *  - 输入只做 debounce 合并后的最终一次查询（[DEBOUNCE_MS]）；
 *  - 查库与加密字段解密均在 [BackgroundIo] 线程，主线程零阻塞；
 *  - 结果用 [ListView] 复用 item，支持独立滚动。
 *
 * 与 [ClipboardPanelView] 是平行实现：适配器 / 分页 / 空态 / 刷新令牌 / 首帧兜底
 * 各自写一份，没有共用的列表代码。改一侧的列表行为须同步另一侧，两个入口才不漂移；
 * 真正共用的是数据层原语（[ClipboardDb.recentPageAfter] 与 [ClipboardStore] 的预算常量），
 * 改这些会同时影响两边。
 *
 * 安全：不输出任何剪贴板正文日志。
 *       （隐私标记与「掩码 + 点击展开」那套展示逻辑已随 v5 迁移整体移除，
 *       本类里不存在掩码分支，阅读时不要按「有掩码」假设。）
 */
class SearchPanelView(context: Context) : LinearLayout(context) {
    interface Listener {
        /** 点击结果：IME 用当前 InputConnection commitText。返回是否成功提交。 */
        fun onPaste(text: String): Boolean
        /** 关闭搜索面板（恢复正常 26 键） */
        fun onClose()
    }

    var listener: Listener? = null

    private val db by lazy { ClipboardDb.get(context) }

    private val editSearch: EditText
    private val listView: ListView
    private val textEmpty: TextView

    private var currentItems: List<ClipboardDb.Item> = emptyList()

    /**
     * 上一次搜索的截断状态（决定列表下那一行提示说什么，见 [ClipboardSearch.Cap]）。
     *
     * 用状态而不是 Boolean：命中断在条数 / 驻留字节预算上，与「库太大、更旧的行没扫」是两回事，
     * 文案要分开说（BUG.md L-1134 / L-984）。
     */
    private var cap = ClipboardSearch.Cap.NONE

    /**
     * 分块扫描是否仍在进行（结果还没最终落地）。
     *
     * 为什么需要它：搜索是**逐块**扫的（每块 [SEARCH_WINDOW_ITEMS] 行），首块一回来就发布一次
     * 保首屏。若命中恰好落在更旧的行里，首块发布的是空集 —— 此时若直接报「未找到匹配内容」，
     * 用户会在结果到达前一两秒先看到一句否定结论，随后结果又冒出来，自相矛盾。
     *
     * 只在主线程写：所有写点都在 [View.post] 的 lambda 或主线程回调里。
     */
    private var scanning = false

    /**
     * 本次搜索的查询词形态：正文列预览要按它把窗口挪到命中点（BUG.md L-1478）。
     *
     * 与 [currentItems] **同一次** post 里赋值（同一个 lambda），所以两者永远同代；
     * 单独存一份而不是每次 `getView` 现算，是因为这里拿到的正是判出这批命中的那份形态。
     */
    private var activeForms: List<String> = emptyList()

    /** 快速点击去重：一次粘贴完成前忽略后续点击 */
    private var isPasting = false

    /** debounce + 刷新令牌：合并连续输入，丢弃过期回调 */
    private val searchHandler = Handler(Looper.getMainLooper())

    /**
     * 刷新令牌：主线程写（`++refreshToken`），分块搜索在**后台线程**的循环体内读它判停。
     *
     * ⚠ `@Volatile` 是必需项（BUG.md L-79）：缺它时 JMM 允许后台线程一直读到陈旧值，
     * 旧任务不会提前收工、白扫余下窗口（每块 50 行还要解密）。结果本身仍安全 ——
     * `post{}` 走 Handler（内存屏障）、令牌比较在主线程执行，过期结果永远被丢弃。
     */
    @Volatile
    private var refreshToken = 0

    private val adapter = object : BaseAdapter() {
        override fun getCount() = currentItems.size
        override fun getItem(pos: Int) = currentItems[pos]
        override fun getItemId(pos: Int) = currentItems[pos].id
        override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
            val item = currentItems[pos]
            val recycledHolder = convertView?.tag as? Holder
            val (root, holder) = if (convertView != null && recycledHolder != null) {
                convertView to recycledHolder
            } else {
                val v = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                }
                val row = LinearLayout(context).apply { orientation = HORIZONTAL }
                val content = TextView(context).apply {
                    textSize = 15f
                    setTextColor(context.getColor(R.color.text_primary))
                    setMaxLines(1)
                    setEllipsize(android.text.TextUtils.TruncateAt.END)
                }
                val meta = TextView(context).apply {
                    textSize = 11f
                    setTextColor(context.getColor(R.color.text_secondary))
                    setPadding(0, dp(3), 0, 0)
                    // 分类字段来自数据库（备份包可写入）：单行 + 省略号，防超长文本拖垮主线程布局
                    setMaxLines(1)
                    setEllipsize(android.text.TextUtils.TruncateAt.END)
                }
                row.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                v.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                v.addView(meta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val newHolder = Holder(content, meta)
                v.tag = newHolder
                v to newHolder
            }
            // 条目卡按当前透明度档 + 皮肤面色设色（ListView 复用 convertView，不每次重设会混新旧两档）
            // 复用已有 ColorDrawable（MEM-24）：ListView 复用 convertView 时每次绑定都会走到这里，
            // 原先每次都新建一个；只有背景不是纯色（被皮肤换成 drawable）时才重建
            val cardColor = KeyTransparency.withAlpha(
                skinColor(context, skin.functionFill, R.color.card_bg), surfaceAlpha,
            )
            val cardFace = root.background
            if (cardFace is android.graphics.drawable.ColorDrawable) {
                cardFace.color = cardColor
            } else {
                root.background = android.graphics.drawable.ColorDrawable(cardColor)
            }
            // 条目文字同理：换皮肤后已渲染的行必须跟着变
            holder.content.setTextColor(skinColor(context, skin.functionGlyph, R.color.text_primary))
            holder.meta.setTextColor(skinColor(context, skin.functionHint, R.color.text_secondary))
            holder.itemId = item.id
            // 搜索是全库结果、没有分组上下文，因此始终显示原文（分组里才显示提取片段）；
            // 但原文要按码点截成预览：256KB 无断点单行会让最优断行吃掉 GB 级内存
            // （ClipboardClassifier.PREVIEW_MAX_CODE_POINTS）。窗口从**命中点**起算，
            // 否则命中落在开头 200 码点之外时行内看不到那个词（BUG.md L-1478）
            holder.content.text = ClipboardSearch.previewFor(item.content, activeForms)
            holder.meta.text = buildString {
                append(PanelTimes.entryStamp(item.createdAt))
                val labels = ClipboardClassifier.labelText(item.category)
                if (labels.isNotEmpty()) append(" · ").append(labels)
                if (item.isFavorite) append(" · 收藏")
            }
            return root
        }
    }

    private class Holder(val content: TextView, val meta: TextView) {
        var itemId: Long = -1L
    }

    /** 当前键盘皮肤（默认皮肤 ⇒ 全部走 `R.color` 令牌，配色与历史一致）。必须在 [init] 之前声明 */
    private var skin: KeyboardSkin = KeyboardSkins.LEGACY_LIGHT

    /** [init] 建完 UI 后置 true：本视图控件是 val，未建完就套皮肤色会碰到未初始化字段 */
    private var uiReady = false

    /** 半透明键盘：本面板内容面（条目卡）的当前档位（1f = 不透明） */
    private var surfaceAlpha = 1f

    /**
     * 半透明键盘：本面板没有 drawable 键面按钮（根/列表 `app_bg`、搜索框 `surface_hi` 由键盘侧的
     * 纯色面扫描统一套档）；条目卡在 [adapter] 的 getView 里按档设色，故这里只记录档位并通知
     * 列表重建，与 [ClipboardPanelView.applySurfaceAlpha] 同款。
     */
    fun applySurfaceAlpha(alpha: Float) {
        if (alpha == surfaceAlpha) return
        surfaceAlpha = alpha
        adapter.notifyDataSetChanged()
    }

    /** 切换键盘皮肤：面板底、空态、搜索框与条目卡一并换色（默认皮肤回落 `R.color` 令牌） */
    fun applySkin(newSkin: KeyboardSkin) {
        if (newSkin.id == skin.id) return
        skin = newSkin
        applyPanelColors()
    }

    /** 按当前皮肤重设面板静态配色（条目卡 / 条目文字在 [adapter] 的 getView 里逐次读取） */
    private fun applyPanelColors() {
        if (!uiReady) return
        val plate = skinColor(context, skin.plate, R.color.app_bg)
        setBackgroundColor(plate)
        listView.setBackgroundColor(plate)
        textEmpty.setTextColor(skinColor(context, skin.functionHint, R.color.text_secondary))
        editSearch.setTextColor(skinColor(context, skin.functionGlyph, R.color.text_primary))
        editSearch.setHintTextColor(skinColor(context, skin.functionHint, R.color.text_secondary))
        editSearch.setBackgroundColor(skinColor(context, skin.functionFill, R.color.surface_hi))
        adapter.notifyDataSetChanged()
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(skinColor(context, skin.plate, R.color.app_bg))
        setPadding(dp(10), dp(8), dp(10), dp(8))

        // 结果列表（可滚动，固定高度保证在 wrap_content 父下可滚动）
        listView = ListView(context).apply {
            divider = null
            setBackgroundColor(skinColor(context, skin.plate, R.color.app_bg))
            adapter = this@SearchPanelView.adapter
        }
        // 与 ClipboardPanelView 同款身份取值：优先用被点中那行渲染时的稳定 id，
        // 只按下标取会在「结果已被新一次搜索替换、这一帧还没重绘」的窗口里粘错条目。
        fun itemAt(pos: Int, view: View?): ClipboardDb.Item? {
            val renderedId = (view?.tag as? Holder)?.itemId ?: -1L
            return currentItems.firstOrNull { it.id == renderedId } ?: currentItems.getOrNull(pos)
        }
        listView.setOnItemClickListener { _, view, pos, _ ->
            itemAt(pos, view)?.let { handleItemClick(it) }
        }
        addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(RESULT_HEIGHT_DP)))

        // 空态
        textEmpty = TextView(context).apply {
            text = TEXT_EMPTY_IDLE
            gravity = android.view.Gravity.CENTER
            setTextColor(skinColor(context, skin.functionHint, R.color.text_secondary))
            textSize = 13f
        }
        addView(textEmpty, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(RESULT_EMPTY_HEIGHT_DP)))

        // 搜索输入框（独占一行）。
        // 退出搜索的入口都在键盘侧，本面板内不放按钮：候选栏「退出」按钮 / 搜索态回车 /
        // BACK 收起键盘；粘贴结果成功后由 [handleItemClick] 走 [Listener.onClose] 自动关闭。
        editSearch = EditText(context).apply {
            hint = "搜索剪贴板历史"
            setSingleLine(true)
            setIncludeFontPadding(false)
            textSize = 13f
            isFocusableInTouchMode = true
            setTextColor(skinColor(context, skin.functionGlyph, R.color.text_primary))
            setHintTextColor(skinColor(context, skin.functionHint, R.color.text_secondary))
            setBackgroundColor(skinColor(context, skin.functionFill, R.color.surface_hi))
            setPadding(dp(10), 0, dp(10), 0)
            gravity = android.view.Gravity.CENTER_VERTICAL
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    // 构造期 TextWatcher 可能先于视图装配完成触发，updateEmpty 会碰 listView/textEmpty
                    if (!uiReady) return
                    // 输入一变就进「搜索中」：debounce 还有 150ms，若等结果落地才改状态，
                    // 用户会先看到上一次查询的空态结论（「未找到匹配内容」）挂在那里 —— 正是被报的现象。
                    // 清掉上一次查询的截断状态：新查询还没得出任何结论，别让旧提示接着说话。
                    cap = ClipboardSearch.Cap.NONE
                    scanning = !s.isNullOrBlank()
                    updateEmpty()
                    // debounce：取消未执行的上一次查询，合并连续输入只执行最终一次
                    searchHandler.removeCallbacksAndMessages(null)
                    searchHandler.postDelayed({ runSearch() }, DEBOUNCE_MS)
                }
            })
        }
        addView(editSearch, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        uiReady = true
    }

    /** 显示搜索面板：清空输入、对齐结果列表/空态可见性、聚焦输入框 */
    fun onShown() {
        isPasting = false
        // 打开面板即撤掉尚未执行的 debounce 查询，避免上次会话的输入回调在新会话里冒出来
        searchHandler.removeCallbacksAndMessages(null)
        // 作废上一次会话可能仍在解密的搜索
        refreshToken++
        editSearch.setText("")
        // 再撤一次：设置输入框文本本身会触发 TextWatcher 排一次查询，这里一并清掉
        searchHandler.removeCallbacksAndMessages(null)
        // 上次搜完后空态文案被改成了「未找到匹配内容」/ 截断提示，这里要退回提示语
        cap = ClipboardSearch.Cap.NONE
        scanning = false
        textEmpty.text = TEXT_EMPTY_IDLE
        textEmpty.visibility = View.VISIBLE
        listView.visibility = View.GONE
        currentItems = emptyList()
        // 布局稳定后聚焦输入框；IME 内不强拨系统软键盘
        post {
            editSearch.requestFocus()
            hideSystemSoftKeyboard()
        }
        Diagnostics.i(TAG, "搜索面板: 显示并聚焦")
    }

    /** 面板隐藏：作废进行中的刷新（refreshToken 自增）、清空搜索框与焦点，并清掉所有待执行回调 */
    fun onHidden() {
        isPasting = false
        searchHandler.removeCallbacksAndMessages(null)
        // 作废旧 worker：面板隐藏后不得再把结果回填进列表
        refreshToken++
        editSearch.clearFocus()
        editSearch.setText("")
        // 设置文本会再次触发 TextWatcher 排查询，一并清掉
        searchHandler.removeCallbacksAndMessages(null)
        currentItems = emptyList()
        scanning = false
        Diagnostics.i(TAG, "搜索面板: 隐藏")
    }

    /** 是否激活（PinyinKeyboardView 据此把 26 键输入路由到搜索框） */
    fun isActive(): Boolean = visibility == View.VISIBLE

    /**
     * 视图即将被换掉（换肤 / 符号顺序变更重建键盘）时中止仍在跑的后台任务。
     *
     * 分块搜索靠 [refreshToken] 判停：每次 [runSearch] 都会递增令牌，面板开关时 [onShown] /
     * [onHidden] 也各递增一次。但重建键盘视图不走这两个生命周期入口，旧面板会把整库扫完
     * （每块 [SEARCH_WINDOW_ITEMS] 行解密）、把结果 post 到已脱离视图树的列表上，
     * 并一直占着 [BackgroundIo.runLong] 的长活线程。本函数补一次递增让在飞扫描尽早收工（BUG.md L-17）。
     */
    fun stopBackgroundWork() {
        searchHandler.removeCallbacksAndMessages(null)
        refreshToken++
        // 中止后不会再有人来退「搜索中」，这里直接复位（视图即将被换掉，但同实例仍可能被读到）
        scanning = false
        Diagnostics.i(TAG, "搜索面板: 视图重建，中止后台搜索")
    }

    /** 键盘输入路由：向搜索框追加文本（走 TextWatcher → debounce 查询） */
    fun appendSearch(text: String) {
        val cur = editSearch.text ?: return
        cur.append(text)
        editSearch.setSelection(cur.length)
    }

    /** 键盘输入路由：删搜索框末尾一个字符 */
    fun backspaceSearch() {
        val cur = editSearch.text ?: return
        if (cur.isNotEmpty()) {
            // 按**码点**删（复用 [TextSelection.stepByCodePoint]）：符号层会把 emoji 追加进
            // 搜索框，按 UTF-16 码元删会留下孤立代理项 —— 搜索框渲染成豆腐块，此后每次退格只删一个码元，
            // 搜索词永远匹配不到任何条目也删不干净（BUG.md L-1123）。
            cur.delete(TextSelection.stepByCodePoint(cur.toString(), cur.length, -1), cur.length)
        }
    }

    /** 键盘输入路由：清空搜索框（顶部的清空手势落在搜索框上，绝不碰宿主输入框） */
    fun clearSearch() {
        val cur = editSearch.text ?: return
        if (cur.isNotEmpty()) cur.clear()
    }

    /** 键盘输入路由：对搜索框末尾算式就地求值并替换 */
    fun calculateSearch() {
        val cur = editSearch.text ?: return
        val match = SimpleCalculator.evaluateTrailing(cur.toString()) ?: return
        val start = (cur.length - match.exprLength).coerceAtLeast(0)
        cur.replace(start, cur.length, match.result)
        editSearch.setSelection(cur.length)
    }

    private fun handleItemClick(item: ClipboardDb.Item) {
        if (isPasting) return
        isPasting = true
        // 粘贴是「把文字送进宿主」，与候选词上屏同一语义（文字输入组）。放在 isPasting 判据之后：
        // 连点第二下不动作，也就不该响
        KeyFeedback.fire(TapSound.G_TEXT)
        // try/finally：宿主上屏抛异常时也照常复位 isPasting，不依赖 onPaste 正常返回。
        // 复位共三处：本 finally，以及 [onShown] / [onHidden] 各一处。
        val ok = try {
            listener?.onPaste(item.content) ?: false
        } finally {
            isPasting = false
        }
        if (ok) {
            listener?.onClose()
        } else {
            Diagnostics.w(TAG, "搜索结果粘贴: id=${item.id} 失败")
        }
    }

    /**
     * 分块渐进搜索：按块解密扫描（新→旧），每块命中立即发布到 UI。
     * 首块结果即刻可见，大库下无需等全部解密完成；令牌失效即中止。
     */
    private fun runSearch() {
        val q = ClipboardSearch.clampQuery(editSearch.text?.toString() ?: "")
        val reqToken = ++refreshToken
        // 全库扫描可能扫到 [ClipboardSearch.SCAN_LIMIT] 行（逐行解密，实测约 16ms/行）：放**长活池**，
        // 别占交互短活池 —— 短活池还排着剪贴板采集入库、面板首屏、粘贴取正文，被长任务顶住时
        // 用户看到的是「复制了没反应 / 面板白屏」（BUG.md L-1389）。[BackgroundIo.runLong] 同样是
        // 单线程 FIFO、后台优先级；作废靠 [reqToken] 判停，旧任务不会覆盖新状态。
        BackgroundIo.runLong {
            // 查询词的所有等价写法（全半角、零宽都归一到同一组里比对，BUG.md L-1135）
            val forms = ClipboardSearch.queryForms(q)
            // 空查询与纯零宽/不可见查询归一后都一个形态不剩（L-1222）：`matches` 恒 false，
            // 扫满上限也找不到，却会白占长活池、把空态说成「只扫描了一部分」。直接收尾。
            if (forms.isEmpty()) {
                post {
                    if (reqToken != refreshToken) return@post
                    currentItems = emptyList()
                    activeForms = emptyList()
                    cap = ClipboardSearch.Cap.NONE
                    scanning = false
                    adapter.notifyDataSetChanged()
                    updateEmpty()
                }
                return@runLong
            }
            val matches = ArrayList<ClipboardDb.Item>()
            // 扫描上限取真实行数：maxItems 只是配置项，而 trimTo 只裁非收藏，
            // 收藏多时实际行数会超过它，拿配置值当上限会漏搜尾部条目。
            // count 是纯 SQL 计数、不解密，成本可忽略；再叠一个硬保护防超大库拖慢。
            // 必须只数**文本行**（L-1218）：循环只扫文本（recentPageAfter 带 contentType），
            // 而全表 COUNT(*) 含图片行 —— 图片行会把总数撑到上限之上，文本恰好扫完时误报
            // 「只扫描了最近一部分」。计数与扫描集必须同口径。
            val dbTotal = db.count(contentType = ClipboardDb.CONTENT_TYPE_TEXT)
            val total = dbTotal.coerceAtMost(ClipboardSearch.SCAN_LIMIT)
            var lastPublishAt = 0L
            var publishedCount = -1
            var publishedCap = ClipboardSearch.Cap.NONE

            /** 发布一次结果快照（主线程）。截断状态一并带过去：要显示，别让用户以为「就这些」 */
            fun publish(
                items: List<ClipboardDb.Item>,
                relayout: Boolean,
                cap: ClipboardSearch.Cap,
                scanning: Boolean,
            ) {
                publishedCount = items.size
                publishedCap = cap
                post {
                    if (reqToken != refreshToken) return@post
                    currentItems = items
                    activeForms = forms
                    this@SearchPanelView.cap = cap
                    // 扫描中/已结束一并落地：空态据此决定说「搜索中」还是「未找到」
                    this@SearchPanelView.scanning = scanning
                    adapter.notifyDataSetChanged()
                    updateEmpty()
                    // 首帧布局竞态兜底（与历史页一致）
                    if (relayout) listView.post { forceRelayout(reqToken) }
                }
            }

            var retainedBytes = 0L
            val maxResults = ClipboardPrefs.of(context).maxSearchResults
            var retainReached = false
            // 扫到「这一窗一行都没扫到」= 库里没有再旧的行了。收尾判「扫描止损」要靠它区分
            // 「被上界掐停」与「扫完了」（BUG.md L-1134）。
            var exhausted = false
            var cursor: ClipboardCursor? = null
            var scannedTotal = 0
            // 上界仍是「扫描过的行数」，不是位置：total 里含 ClipboardSearch.SCAN_LIMIT 的止损（别丢它）
            while (scannedTotal < total) {
                // 键集游标（BUG.md L-92）：只认「上一块最后扫描过的行」。
                // 不能用 SQL OFFSET —— 搜索期间别的应用改一次剪贴板（头部插一条 + 尾部裁一条，
                // 总条数不变）就会让行位置整体位移，下一块重复扫描 / 永久漏掉尾部行。
                // 只搜文本：图片条目的 content 恒为空串（搜不到任何关键词），但它的行会白占
                // 一次解密窗口的额度 —— 在 SQL 层排除比事后过滤更省（实施计划 §D2）
                val page = db.recentPageAfter(
                    cursor, SEARCH_WINDOW_ITEMS,
                    contentType = ClipboardDb.CONTENT_TYPE_TEXT,
                )
                for (item in page.items) {
                    if (ClipboardSearch.matches(item.content, forms)) {
                        if (ClipboardStore.searchRetainLimitReached(matches.size, retainedBytes, maxResults = maxResults)) {
                            retainReached = true
                            break
                        }
                        matches.add(item)
                        // 条数与字节双闸任一触顶即停：条数取 [ClipboardPrefs.maxSearchResults]（默认 200），
                        // 字节取 [ClipboardStore.SEARCH_RETAIN_BUDGET_BYTES]（24MB）。
                        // 按 UTF-8 字节计（不是字符数）：中文 1 字符 = 3 字节，
                        // 用 length 会让 24MB 预算在中文下被低估到 1/3，护栏失效。
                        retainedBytes += ClipboardStore.utf8ByteSize(item.content)
                    }
                }
                // 判停只看扫描行数：整窗解密失败时 items 为空、但游标仍在推进，
                // 用 items.isEmpty() 判停会静默漏掉后面的有效条目。
                if (page.scanned == 0) {
                    exhausted = true
                    break
                }
                cursor = page.last
                scannedTotal += page.scanned
                if (retainReached) break
                if (reqToken != refreshToken) return@runLong
                // 首帧兜底的判据必须在 post 之前提前取成值：lambda 捕获的是变量本身，
                // 等它延迟执行时 cursor / scannedTotal 早已推进，「首块」永远判不成立。
                val isFirstChunk = scannedTotal <= SEARCH_WINDOW_ITEMS
                val now = System.currentTimeMillis()
                // 发布节流：窗口细化到 50 条后，逐块发布会让大库搜索产生数百次布局
                // （每次 updateEmpty 都会 requestLayout）。首块必发保首屏，其余按间隔合并。
                // 「扫描止损」要等收尾才知道，中途只可能报「命中截断」，别提前下结论。
                if (isFirstChunk || now - lastPublishAt >= PUBLISH_MIN_INTERVAL_MS) {
                    lastPublishAt = now
                    val midCap = if (retainReached) ClipboardSearch.Cap.RETAIN else ClipboardSearch.Cap.NONE
                    // 中途发布一律标「仍在扫」：空集时说的是「搜索中」而不是「未找到」
                    publish(matches.toList(), relayout = isFirstChunk, cap = midCap, scanning = true)
                }
            }
            // 收尾判一次真实状态：命中截断优先，其次是「库比止损上限大且没扫完」（L-1134）
            val finalCap = ClipboardSearch.capState(retainReached, exhausted, dbTotal)
            // 收尾补发：节流可能吞掉最后一块，这里保证「最终结果一定落地」，否则用户会看到少于实际
            // 命中的结果（静默少给）。命中数与截断状态都没变时跳过，避免重复布局 —— 但两者任一变了
            // 都得发：截断状态决定提示行显不显示。
            if (publishedCount != matches.size || publishedCap != finalCap) {
                publish(matches.toList(), relayout = false, cap = finalCap, scanning = false)
            } else {
                // 结果与截断都没变 ⇒ 上面那次发布被跳过，但「搜索中」必须退掉：
                // 否则空态会一直停在「搜索中，请稍等」，而扫描其实早已结束（比报错更误导）。
                post {
                    if (reqToken != refreshToken) return@post
                    scanning = false
                    updateEmpty()
                }
            }
            // 关键词是用户输入正文：走 V 级（默认只进 logcat 不落盘），与「日志禁出正文」一致
            Diagnostics.v(TAG, "搜索完成: \"$q\" 命中=${matches.size} 截断=${finalCap.name}")
        }
    }

    /** 首帧兜底用的强制重绘：等布局稳定后再刷一次，令牌过期则跳过 */
    private fun forceRelayout(reqToken: Int) {
        if (reqToken != refreshToken) return
        adapter.notifyDataSetChanged()
        listView.requestLayout()
        listView.invalidate()
    }

    private fun updateEmpty() {
        val empty = currentItems.isEmpty()
        // 同一个 TextView 三种用途：真·空态（整块占位）/ 截断提示（列表下一行）/ 隐藏。
        // 「找到 N 条」一类正计数无处显示（非空时它是 GONE），故不给它留逻辑。
        val lp = textEmpty.layoutParams as LinearLayout.LayoutParams
        when {
            empty -> {
                // 文案按「有没有输入」分三种：清空查询框回调到这里时是「还没开始搜」，
                // 一律报「未找到匹配内容」会让人以为库里没有内容（与打开时的提示语矛盾）；
                // 而「库太大、更旧的行没扫」时连「没有」都不成立，单独一句话（BUG.md L-1134）。
                textEmpty.text = when {
                    editSearch.text.isNullOrBlank() -> TEXT_EMPTY_IDLE
                    // 扫描未结束时不能下「没有」的结论：命中可能落在还没扫到的旧行里，
                    // 先说「未找到」再冒出来是自相矛盾（作者报的现象）
                    scanning && cap == ClipboardSearch.Cap.NONE -> TEXT_EMPTY_SEARCHING
                    cap == ClipboardSearch.Cap.SCAN -> TEXT_EMPTY_NO_MATCH_SCAN
                    else -> TEXT_EMPTY_NO_MATCH
                }
                lp.height = dp(RESULT_EMPTY_HEIGHT_DP)
                textEmpty.visibility = View.VISIBLE
            }
            cap != ClipboardSearch.Cap.NONE -> {
                // 截断要留一行说明，否则用户以为「就这些」。两种截断分开说（L-1134 / L-984），
                // 且**不写死上限数字**：真正先触顶的可能是条数，也可能是驻留字节预算。
                // 高度改成一行，不按空态整块占位（结果已经很长，提示再占 120dp 会把键盘顶掉一截）
                textEmpty.text = if (cap == ClipboardSearch.Cap.SCAN) TEXT_CAP_SCAN else TEXT_CAP_RETAIN
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                textEmpty.visibility = View.VISIBLE
            }
            else -> textEmpty.visibility = View.GONE
        }
        textEmpty.layoutParams = lp
        listView.visibility = if (empty) View.GONE else View.VISIBLE
        listView.requestLayout()
        listView.invalidate()
    }

    private fun hideSystemSoftKeyboard() {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(editSearch.windowToken, 0)
        }.onFailure {
            // 窗口 token 失效（面板正被收起 / 宿主已换窗）会抛 Binder 异常；空 onFailure 会让
            // 「搜索框盖着系统软键盘」查无实据（BUG.md L-1452）
            Diagnostics.w(TAG, "收起系统软键盘失败: ${it.javaClass.simpleName}")
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "SearchPanel"
        /** 空态：面板打开、还没输入时的提示 */
        const val TEXT_EMPTY_IDLE = "输入关键词搜索剪贴板历史"
        /** 空态：有输入但没搜到 */
        const val TEXT_EMPTY_NO_MATCH = "未找到匹配内容\n换个关键词试试"
        /** 空态：还在扫、暂时没命中 —— 不能提前下「未找到」的结论（作者指定文案） */
        const val TEXT_EMPTY_SEARCHING = "搜索中,请稍等......"
        /** 空态：没搜到，但库比扫描止损大 —— 更旧的那批根本没查，不能说成「没有」 */
        const val TEXT_EMPTY_NO_MATCH_SCAN = "最近的内容里没找到\n库里内容较多，只扫描了最近的一部分"
        /** 截断提示：命中断在条数 / 驻留字节预算上（不写上限值：先触顶的可能是两者之一） */
        const val TEXT_CAP_RETAIN = "命中太多，已截断；缩小关键词可看全"
        /** 截断提示：库比扫描止损大，更旧的内容这次没查 */
        const val TEXT_CAP_SCAN = "库里内容较多，只扫描了最近一部分，缩小关键词可看全"
        const val DEBOUNCE_MS = 150L
        /** 结果发布的最小间隔：窗口细化后逐块发布会产生数百次布局，按此间隔合并 */
        const val PUBLISH_MIN_INTERVAL_MS = 120L
        /** 结果列表固定高度（wrap_content 父下保证可滚动） */
        const val RESULT_HEIGHT_DP = 220
        /** 空态占位高度 */
        const val RESULT_EMPTY_HEIGHT_DP = 120
    }
}
