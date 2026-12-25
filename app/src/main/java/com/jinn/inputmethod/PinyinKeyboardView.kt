package com.jinn.inputmethod

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 符号分组标签的读屏名（L-1276）：组名必报，选中组再报当前页。
 *
 * 为什么不是空串：可点击容器没有名字时，读屏焦点会落到里面的子文本上，而点击落在父容器，
 * 用户听不出这是「第几组 / 是否已选中 / 第几页」。未选中组不拼「未选中」——读屏会播报
 * `isSelected` 状态；页面信息只在有（选中组才渲染页码）时补上。
 */
internal fun symbolGroupDescription(
    label: String,
    selected: Boolean,
    page: Int,
    pages: Int,
): String = when {
    label.isEmpty() -> ""
    selected && pages > 0 -> "$label，第 $page/$pages 页"
    else -> label
}

/**
 * 拼音键盘视图：候选栏 + 26 键 + 底部功能行。
 *
 * 布局（对齐主流输入法）：
 *  - 26 键：第一行 10 字母、第二行 9 字母、第三行「切换大写 + 7 字母 + 删除键」
 *  - 第四行：符号、数字、逗号、空格（长按语音）、句号、中英切换、回车确定
 *
 * 职责：
 *  - 收集字母输入（全拼或自然码双拼），实时查询 [PinyinEngine] 显示候选
 *  - 候选点选 / 空格取首候选 / 退格回删拼音
 *  - 中英文切换（大写状态影响英文字母大小写）
 *  - 符号层 / 数字层
 *  - 空格：短按取首候选 / 上屏空格；语音走候选栏「说话」键
 *
 * 输入法层调用 [commitComposing] 主动结束当前拼音串。
 */
class PinyinKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    init {
        // 注意：键位方向必须锁 LTR（2026-10-03，L-763）：manifest 声明了 supportsRtl=true，而 IME 输入视图默认跟随
        // locale 翻转 ⇒ RTL 语系下整个键盘（含 QWERTY 字母区与候选栏的功能面板）左右镜像，
        // 而「收起恒为最右端」「退格在左、删除在右」这些都是写死在代码里的约定（LTR 语义），
        // 镜像后收起到最左、翻译键换到另一侧 ⇒ 肌肉记忆失效、误触。
        // IMEs 的通行做法就是键位永不跟随 locale；设置页保持继承 RTL（它们本就该镜像）。
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }

    /**
     * 回调接口，全部在主线程调用。
     *
     * `internal`（2026-10-09）：方法参数用到 `internal` 的 [AiAction] —— 接口是 public 时
     * Kotlin 会报「public function exposes its internal parameter type」。实现方只有同模块的
     * [JinnIme]，收窄无副作用。
     */
    internal interface Listener {
        /** 上屏文本（中文字符或英文字母） */
        fun onCommitText(text: String)
        /** 上屏空格 */
        fun onCommitSpace()
        /** 执行回车（按输入框声明的动作） */
        fun onEnter()
        /** 退格（无拼音串时删除已上屏文本） */
        fun onBackspace()
        /** 删除键三击：清空已上屏的全部文本 */
        fun onDeleteAll()
        /** 9 键数字键盘「计算」按钮：对光标前末尾四则算式求值并替换 */
        fun onCalculateExpression() = Unit
        /**
         * 语音键（候选栏「说话」键）请求**开始录音**。
         *
         * 返回值 = 「真的开始录音了」：只有 true 视图才进入长按态（之后的上滑 / 松手才有意义）。
         * false 表示没连上 / 没权限 / 翻译在途 —— 那条路径由 IME 自己给提示，视图不进长按态。
         */
        fun onVoiceHoldStart(): Boolean = false

        /** 工具栏「说话」由按住转为点按连续录音态 */
        fun onVoiceTapModeEntered() {}

        /** 长按录音中上滑跨过取消阈值（true = 已武装取消，松手丢弃本次结果） */
        fun onVoiceHoldUpdate(cancelArmed: Boolean) = Unit

        /** 长按录音结束；`cancelled = true` 时丢弃本次结果（含手势被系统收走） */
        fun onVoiceHoldEnd(cancelled: Boolean) = Unit

        /**
         * 语音键按下瞬间的预热：提前建连。
         *
         * 从按下到起录只有约 500ms 的准备时间，首次起录若此刻才开始握手，触发时必然还在 CONNECTING。
         * 幂等（已在线 / 连接中都直接返回），不含任何状态机。
         */
        fun onVoicePrepare() = Unit

        /**
         * 语音入口当前是否可用。
         *
         * 只读查询，不改语音链路：语音键按下前先问一次 —— 不可用时必须让手势
         * **不消费**（返回 false），否则框架不再派发 click，用户既丢空格又听到一声确认音。
         */
        fun canVoice(): Boolean
        /** 功能面板：打开剪贴板历史页 */
        fun onOpenClipboard()
        /** 剪贴板面板：点击记录请求粘贴（IME 用当前 InputConnection commitText）。返回是否成功。 */
        fun onPasteText(text: String): Boolean

        /**
         * 剪贴板面板：点击一张图片请求上屏（IME 走 `commitContent`，宿主不支持时回退写剪贴板）。
         * 返回「是否已受理」（true = 面板收起）。默认实现返回 false：既有实现方（含测试替身）
         * 不必随接口扩展而改。
         */
        fun onPasteImage(item: ClipboardDb.Item): Boolean = false

        /** 剪贴板面板：图片条目的长按动作（复制 / 保存 / 转移到图库目录）。返回是否已处理。 */
        fun onImageAction(item: ClipboardDb.Item, action: ClipboardImageAction): Boolean = false

        /**
         * 剪贴板面板：面板侧的短提示（占位行提示等）。IME 用自己那层包过 runCatching 的 toast 出。
         * 带默认实现：既有实现方（含测试替身）不必随接口扩展而改。
         */
        fun onHint(msg: String) = Unit
        /** 剪贴板面板状态变化（开/关，IME 侧同步拖选等状态） */
        fun onClipboardStateChanged(active: Boolean)
        /** 方向面板：执行方向控制动作（光标移动/拖选/复制/粘贴） */
        fun onDirectionAction(action: DirectionAction)
        /** 方向面板：拖选模式状态变化通知（IME 侧切换后同步 UI） */
        fun onSelectionModeChanged(active: Boolean)
        /**
         * 功能面板：粘贴剪贴板历史最新一条（历史非空就必须上屏；例外只有「历史为空」与
         * 「最新条是图片而当前输入框收不了图」，两种都给提示，不允许点了没反应）
         */
        fun onPasteClipboard()
        /** 功能面板：从相册选图并插入当前输入框（仅宿主声明可接收图片时出现该键，见 `JinnIme.applyHostImageCapability`） */
        fun onOpenGallery()

        /** 图库面板：选中一张图（IME 侧复制进 cache 后插入当前输入框） */
        fun onGalleryImagePicked(uri: android.net.Uri)

        /** 图库面板：绑定缺失或授权失效时，用户要去设置里重绑 */
        fun onOpenGallerySettings()

        /**
         * 图库面板：「文件单选」—— 用系统选择器从**绑定目录之外**选图。
         *
         * 与 [onOpenGallery] 的区别是这条会跳系统相册（焦点会短暂离开），回来走同一套
         * 「复制进 cache → 校验输入框 → commitContent」链路；给「临时想贴别处的图」用。
         */
        fun onPickFromSystemGallery()
        /** 功能面板：全选当前输入框全部文本 */
        fun onSelectAll()
        /** 功能面板：复制选中文本到系统剪贴板 */
        fun onCopy()
        /** 功能面板：收起键盘（隐藏面板，非停止服务） */
        fun onHideKeyboard()
        /** 功能面板：选中了文字就翻选中的那一段（译文原地替换），没选中则按「原文范围」取光标前后的文本、译文追加在下一行（总开关打开时才出现该键） */
        fun onTranslate()

        /**
         * 功能面板：执行一个 AI 文本动作（动作排的 8 个键都走这里，2026-10-09）。
         *
         * 与 [onTranslate] 共用 IME 侧同一段闸门（搜索态 / 剪贴板面板打开都会拦下）。
         */
        fun onAiAction(action: AiAction)

        /** 功能面板：当前服务方能否执行「翻译之外」的 AI 动作（决定长按翻译键是否展开动作排） */
        fun supportsAiActions(): Boolean
    }

    /**
     * 方向控制动作（对齐 IME 侧执行逻辑）。
     * 底部栏已有的空格/回车不在此列（不重复），由 IME 内部处理拖选状态。
     */
    enum class DirectionAction { UP, DOWN, LEFT, RIGHT, LINE_START, LINE_END, DOC_START, DOC_END, TOGGLE_SELECTION }

    /** 回调方（同模块的 [JinnIme]；[Listener] 已收窄为 internal，这里必须同步） */
    internal var listener: Listener? = null

    /** 当前拼音串（全拼或双拼原文） */
    private var composing = StringBuilder()

    /** 中文模式单引号下次先出左半边 ‘（false 时出 ’）；每输出一次翻转，configure 复位 */
    private var chineseSingleQuoteLeft = true

    /** 中文模式双引号下次先出左半边 “（false 时出 ”）；每输出一次翻转，configure 复位 */
    private var chineseDoubleQuoteLeft = true

    /** 是否处于英文模式（字母直接上屏，不查候选） */
    private var englishMode = false

    /**
     * 密码模式（长按底部「数字」进入）：英文小写 26 键 + 候选栏换成数字条 0-9 + 数字键变「退出」。
     *
     * 用途：密码框里数字与字母要同屏，省去在字母层 / 数字层之间来回切。
     *
     * 这是**视图内临时态**（与方向面板同类）：进入前的语言 / 层 / 大写状态记在
     * [passwordPadRestore]，[exitPasswordPad] 按它复原 —— 会话边界（[configure]）也必须退出，
     * 否则新输入框会以「英文小写 + 数字条」弹出（见 BUG.md L-29 的同款教训）。
     */
    private var passwordPad = false

    /** 进入密码模式前的 (englishMode, layer, capsMode)；null = 当前不在密码模式 */
    private var passwordPadRestore: Triple<Boolean, Int, Boolean>? = null

    /** 是否大写锁定（影响英文模式字母大小写与键面显示） */
    private var capsMode = false

    /**
     * 「大写只生效一次」当前是否在生效（本次大写来自一次点击）。
     *
     * 只在 [Prefs.capsOneShot] 打开时置位；上屏一个大写字母后由 [releaseCapsOneShot] 复位。
     * 开关关闭时恒为 false，即历史行为（持续锁定到大写键再点一次）。
     */
    private var capsOneShotActive = false

    /**
     * 当前输入框是否应暂停用户词频学习（密码框 / 显式不联想的框）。
     *
     * 由 IME 在每次 [android.inputmethodservice.InputMethodService.onStartInputView]
     * 时按 EditorInfo 重设；跨线程读写（主线程输入 + 后台无读取），故用 @Volatile。
     * 判据见 [InputFieldPrivacy.suppressLearning]。
     */
    @Volatile
    private var suppressLearning = false

    /**
     * 符号层 / 数字层 / 字母层。
     *
     * 每次赋值都递增 [layerEpoch]：只比「当前层」挡不住 500ms 内「切走又切回字母层」，
     * 密码盘进出的同值写同样会让手势误以为层没变过。写入收敛到 setter，
     * 所有切层入口（含以后新增的）都自动计入，不必逐个写点去撤计时器。
     */
    private var layer: Int = LAYER_LETTER
        set(value) { field = value; layerEpoch++ }
    private var layerEpoch = 0L

    /** 当前输入方案（全拼 / 自然码 / 小鹤 / 搜狗 / 微软 / 紫光 / ABC / 加加 / 首道），来自设置 */
    private var scheme: ShuangpinScheme = ShuangpinScheme.QUANPIN

    /** 是否双拼方案（派生值：键位/提示/文案都由 [scheme] 决定） */
    private val shuangpinMode: Boolean get() = scheme.isShuangpin

    private val viewCandidatePinyin: TextView
    private val viewCandidateList: LinearLayout

    /**
     * `keyboard_letters` 第 0 位的固定数字行（`1`~`0` 十个键），见 [buildNumberRow]。
     *
     * 位置 = 第一行字母 `qwertyuiop` **之上**（2026-10-21 由「候选栏内嵌」重构过来）：
     * 之所以放在字母区里而不是 `keyboard_body` 里，是为了让圆角 / 间隙 / 键高 / 皮肤 /
     * 透明度 / 按压这一整条参数链**零成本继承**字母行 —— 它就是一个普通的行容器，
     * 与三行字母在同一个 LinearLayout 里由同一段代码落高度（[applyLetterRowHeight]）。
     *
     * 显隐由 [syncNumberRow] 统一裁决（开关关 = 与重构前逐像素一致；数字层 / 密码模式下也让位）：
     * 注意：关的时候它**仍在视图树里**（GONE），所以 [restoreLetterRows] 必须按开关恢复，
     * 不能无脑 VISIBLE —— 否则方向面板收起后这一行会凭空出现。
     */
    private var numberRow: LinearLayout? = null

    /**
     * 数字行的 10 个键（`1`~`0`）。
     *
     * 注意：**刻意不进 [keyViews]**：那是字母层 / 数字层 / 符号层的 26 键映射，会被 [refreshKeyLabels]
     * 按 `layer` 改标签、改字色、改 `centeredStyle`；数字行是固定内容，只吃外观类下发
     * （[applyKeyAppearance] / [applySkinToKeys] / [applyKeyTransparency]）。
     */
    private val numberRowKeys = ArrayList<PinyinKey>(10)

    /** 候选条目视图复用池：整棵重建前回收、重建时取用，省掉每次按键几十个 TextView 与闭包 */
    private val candidateViewPool = ArrayList<TextView>(64)

    /** 候选区视口：两排共用一个横滑容器（天然同步）；✕ 可见时右内边距让出按钮宽度 */
    private val candidateScroll: CandidateScrollView

    /** 候选区纵向滚动容器（展开态才消费纵向手势；正常几何下内容高 = 栏高 ⇒ 不产生滚动量） */
    private val candidateRowsScroll: CandidateRowsScrollView

    /**
     * 拼音条：**叠放层**，位于候选区之上。单行档贴顶（候选区随之下移一条），双行档垂直居中
     * （正好落在两排候选之间的中缝，不遮候选）；无拼音时 GONE，候选区占满整栏。
     * 显隐与避让统一走 [showPinyin]，高度与位置走 [applyCandidateRows]。
     */
    private val pinyinBar: View

    /** 候选栏最右侧的「✕」清空候选按钮（2026-09-20 起，绑定见 init） */
    private val btnClearCandidates: TextView

    /**
     * 「✕」左侧的展开 / 收起三角，绑定见 init。
     *
     * 文字固定 `▲`，方向由 `rotation` 表达（展开 180°）；只在**单行档**且候选多到需要展开时出现，
     * 展开态下再点即收起。
     */
    private val btnExpandCandidates: TextView

    /**
     * 候选栏是否处于展开态（会话内有效，**不落盘**）。
     *
     * 收起时机：再点三角 / 选中候选 / 按 ✕ / 候选集变化**且换了一次输入**（新一次查询）/ 输入会话结束。
     * 同一次输入下的词库加载与学习重排只改候选内容，不收展开态。
     */
    private var candidatesExpanded = false

    /**
     * 展开排数缓存：一次展开会话内固定（逐键刷新不重算，避免可用高度夹取边界跨档导致网格整排跳）。
     *
     * 注意：唯一的失效点：几何（字号 / 拼音字号 / 行间隔 / 键高）变了必须置 0 —— 见
     * [refreshAppearance]。缓存与当前几何不一致时网格会比栏高还高，`expandedBarHeightPx`
     * 按 [CandidateRows.MAX_COVERED_KEY_ROWS] 夹顶，末排被栏底裁掉。
     */
    private var expandedRowsCached = 0

    /** 上一帧收起判据用的输入串：同输入下的候选变化（词库合并、学习重排）不得收起展开态 */
    private var lastCandidatesInput: String? = null

    /**
     * **上一帧**刷新时的 `composing` 快照。
     *
     * 只给 [toggleCandidateExpanded] 判一次「当前有没有输入」（预测态下的渲染源取法要用），
     * 不承载「本帧输入串」——本帧串在 `refreshCandidateBar` 里是局部量 `inputNow`，
     * 谁在它之后改了 composing 都不会影响渲染（旧写法让「写入点与读取点之间
     * 不许写 composing」成了隐式契约，一旦有人在这中间插一句清空，拼音行就显示旧串）。
     */
    private var lastRefreshedInput: String? = null

    /**
     * 切换候选栏展开态。
     *
     * 0 帧：栏高与内容在**同一次刷新**里落定（[applyCandidateRows] 是栏高唯一写入者），
     * 无补间、无钉窗、无平移、无三角旋转（作者 2026-10-20 指定）。
     */
    private fun toggleCandidateExpanded() {
        val expand = !candidatesExpanded
        Diagnostics.i(TAG, "候选栏展开态：$expand")
        candidatesExpanded = expand
        if (expand) {
            // 渲染源只取一次：条数与取样字必须同源（预测态下取样候选列表会把列数算少）
            val renderItems = renderedItems(lastRefreshedInput.isNullOrEmpty())
            expandedRowsCached = expandedRowsFor(
                // 预测态下 `lastCandidates` 是上一次查询的残留（与三角判据同源收口，见 [renderedItems]）
                renderItems.size,
                // 用**上一帧落位**的候选字号（currentCandidateSp），不再重读 Prefs：展开排数是拿
                // 上一帧的候选列表算的，几何也必须来自同一帧，否则后台导入恰好落在两者之间就得到
                // 混合几何的排数，整场展开会话都按它裁字（失效点只有 refreshAppearance）。
                // 拼音字号 / 行间隔不参与（见 [expandedRowsFor] 的抵消说明）。
                currentCandidateSp,
                // 字距取**上一帧落位**的值（同 currentCandidateSp 的口径）：条目左右各内缩一半，
                // 是单条宽度的一部分；本函数不重读 Prefs（见 RecentFixesRegressionTest 的同源钉）。
                currentSpacingHalfPx,
                renderItems.firstOrNull(),
            )
        }
        refreshCandidateBar()
    }
    /**
     * 单行字母键的高度（px）：与 [applyLetterRowHeight] 同源（同一算式，不读布局后的 view 高度 ——
     * 首帧 / 刚改键高的那一帧 `viewLetters` 还是旧值，读它会让整行覆盖边界差一段）。
     */
    private fun letterRowPx(): Int =
        letterRowHeightOverridePx
            ?: (prefs.keyHeightDp * resources.displayMetrics.density).roundToInt()

    // ── 悬浮四角拉伸（2026-10-23） ──
    //
    // 悬浮面板的四角拉伸是**真实改布局尺寸**（键区按新宽度重排、行高按倍率变），不是各向异性
    // `scaleX/scaleY`：后者会把字与键面一起拉变形（需求：文字与按键不变形）。
    // 这里只提供两个数：可伸缩块的自然高与「按倍率改行高」，窗口侧算术全在 FloatingKeyboard。

    /** 拉伸倍率（null = 用户设定的键高，与不受浮层影响时逐像素一致） */
    private var floatingStretch: Float? = null
    private var floatingWidthFactor = 1f
    private var floatingMode = false
    private var lastBottomShiftFactor = 1f
    private var bottomRowBasePadStart = 0
    private var bottomRowBasePadTop = 0
    private var bottomRowBasePadEnd = 0
    private var bottomRowBasePadBottom = 0

    /** 字母行高的覆盖值（px；[floatingStretch] 派生，null = 用用户键高） */
    private var letterRowHeightOverridePx: Int? = null
    private var bottomRowHeightOverridePx: Int? = null

    /**
     * 参与悬浮拉伸的行数：字母三行（开着数字行就是四行）。
     *
     * 方向面板顶替字母区：它在场上时字母行全 GONE，但它一样会被拉伸
     * （[directionRowHeightPx] 读 [letterRowPx]，[applyDirectionRowHeights] 逐键落高），
     * 所以必须按它的 3 行计数 —— 否则「拉高后开方向」会让窗口判定成「没有可伸缩块」，
     * 高度突然回到自然档（一次明显的跳变）。
     */
    fun floatingLetterRowCount(): Int {
        if (directionPanelVisible) return LETTER_ROW_COUNT
        if (!clipboardActive && !galleryActive && !passwordPad &&
            (layer == LAYER_DIGIT || (layer == LAYER_LETTER && isT9Mode && !englishMode && !capsMode))
        ) {
            return LETTER_ROW_COUNT
        }
        var rows = 0
        for (i in 0 until viewLetters.childCount) {
            val row = viewLetters.getChildAt(i) ?: continue
            if (row.tag == DIRECTION_PANEL_TAG) continue
            // GONE 的行不占布局高度：算进来会让「可伸缩块」虚高一行，窗口就比内容多一条空白带
            if (row.visibility != VISIBLE) continue
            rows++
        }
        return rows
    }

    /**
     * 可伸缩块的自然高（px）= 参与拉伸的行 × 用户键高 + 底排高。
     *
     * 候选栏与上边距**不参与**（它们由字号派生、与拉伸无关），窗口侧据此反解倍率，
     * 否则拉伸幅度会被那半屏固定高吃掉。方向面板在场上时按它的 3 行计 ——
     * 面板同样被拉伸（[directionRowHeightPx] 读字母行高），不是不拉伸。
     */
    fun floatingStretchBlockPx(): Int {
        val rows = floatingLetterRowCount()
        if (rows <= 0) return 0
        val rowPx = (prefs.keyHeightDp * resources.displayMetrics.density).roundToInt()
        return rows * rowPx + bottomRowNaturalHeightPx()
    }

    /**
     * 拉伸态下可伸缩块的**实际**高（px）。
     *
     * 行高是逐行取整的，`自然块高 × 倍率` 与「取整后求和」会差几个像素；窗口侧必须用这个真值，
     * 否则容器会比内容高一条空白带（实测 45% 档差 80px 以上）。
     */
    fun floatingStretchBlockCurrentPx(): Int {
        val rows = floatingLetterRowCount()
        if (rows <= 0) return 0
        val rowPx = letterRowPx()
        val bottom = bottomRowView()?.layoutParams?.height?.takeIf { it > 0 } ?: bottomRowNaturalHeightPx()
        return rows * rowPx + bottom
    }

    /**
     * 悬浮拉伸：把可伸缩块按 [factor] 缩放，底排的字号按 [widthFactor] 跟着面板宽度走。
     *
     * 只改行容器的 LayoutParams —— 键自己都是 `match_parent`，行高定全行；
     * 字形大小由 [PinyinKey] 按键高绘制，跟着行高走，不做任何拉伸变换，所以不会变形。
     *
     * 底排是 XML 固定 dp 字号的按钮行（不是自绘），宽度变窄时「符号 / 数字」这类两字标签会
     * 顶出键框 —— 按宽度比例缩字号就是旧版整块缩放时的同一观感（45% 档字也一样小），
     * 且不引入 sp（与本行的 dp 口径一致，不受系统字体缩放影响）。
     */
    fun setFloatingStretch(factor: Float?, widthFactor: Float = 1f) {
        val next = factor?.coerceIn(FloatingKeyboard.MIN_STRETCH, FloatingKeyboard.MAX_STRETCH)
        floatingWidthFactor = widthFactor
        // 底排字与图标内边距受**两条轴**共同约束：宽度决定「两字标签会不会横向顶出键框」，
        // 高度决定「两行标签 / 回车箭头会不会被压成一条线」（100% × 60% 时行高只剩 33dp，
        // 而图标的 13dp 内边距不变 ⇒ 箭头只剩 7dp，实测已经看不见）。
        applyFloatingTextScale(minOf(floatingWidthFactor, next ?: 1f, lastBottomShiftFactor))
        if (next == floatingStretch) return
        floatingStretch = next
        val density = resources.displayMetrics.density
        letterRowHeightOverridePx = next?.let {
            ((prefs.keyHeightDp * density).roundToInt() * it).roundToInt()
        }
        bottomRowHeightOverridePx = next?.let {
            (bottomRowNaturalHeightPx() * it).roundToInt().coerceAtLeast(1)
        }
        bottomRowView()?.let { row ->
            val base = bottomRowNaturalHeightPx()
            if (base > 0) {
                row.layoutParams = (row.layoutParams ?: LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    base,
                )).apply { height = bottomRowHeightOverridePx ?: base }
            }
        }
        applyLetterRowHeight(prefs.keyHeightDp, density)
        // 方向面板在场上时也要按同一行高重排：它是「顶替字母行」的一态，
        // 只改字母行会让展开 / 收起时键盘高度跳一下（L-1290 同源）
        if (directionPanelVisible) directionPanel?.let { applyDirectionRowHeights(it) }
        styleNineKeyPads()
        requestLayout()
    }

    /** 底排各文本控件的原字号（px）；首次拉伸时抓一次快照 */
    private val bottomRowTextBase = ArrayList<Pair<TextView, Float>>()

    /** 底排各图标控件（回车）的原内边距（px）；同上 */
    private val bottomRowIconPadding = ArrayList<Pair<View, IntArray>>()

    /**
     * 底排字号与图标内边距按面板尺寸缩放（见 [setFloatingStretch] 的说明）。
     *
     * 字号捕获的是 `textSize` 的**像素值**并与 `COMPLEX_UNIT_PX` 一起写回：用 `setTextSize(float)`
     * 会被当成 sp，系统字体放大时又把这行顶出键框（L-1457 同一个坑）。
     *
     * 图标内边距也必须缩：回车键是 XML 里的 `padding=13dp` + `scaleType=fitCenter`，
     * 面板宽度一变窄（实测 54% 已复现），左右内边距就吃掉整个键宽，箭头被压成 0 像素
     * —— 改造前整块等比缩放时不会这样，这是「真实重排」带来的回归。
     *
     * [MIN_BOTTOM_ROW_FACTOR] 是「还读得清」的下限：不设的话 45% 宽时底排只有 5.85dp
     * （2 字标签在手机上退化成一条灰线），而 45% 的键宽（约 41dp）容得下 9.4dp 的两字标签，
     * 所以放大到 0.72 不会顶框。
     */
    private fun applyFloatingTextScale(widthFactor: Float) {
        val row = bottomRowView() ?: return
        if (bottomRowTextBase.isEmpty() && bottomRowIconPadding.isEmpty()) {
            val stack = ArrayDeque<View>()
            stack.addLast(row)
            while (stack.isNotEmpty()) {
                val v = stack.removeLast()
                when {
                    v is ViewGroup -> for (i in 0 until v.childCount) v.getChildAt(i)?.let { stack.addLast(it) }
                    v is TextView -> bottomRowTextBase.add(v to v.textSize)
                    v is android.widget.ImageView -> bottomRowIconPadding.add(
                        v to intArrayOf(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom),
                    )
                }
            }
        }
        val factor = widthFactor.coerceIn(MIN_BOTTOM_ROW_FACTOR, 1f)
        for ((view, base) in bottomRowTextBase) {
            view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, base * factor)
        }
        for ((view, base) in bottomRowIconPadding) {
            view.setPadding(
                (base[0] * factor).toInt(),
                (base[1] * factor).toInt(),
                (base[2] * factor).toInt(),
                (base[3] * factor).toInt(),
            )
        }
    }

    /** 当前是否处于拉伸态（调试日志用） */
    fun floatingStretchFactor(): Float? = floatingStretch

    private fun refreshBottomRowTextScale() {
        applyFloatingTextScale(minOf(floatingWidthFactor, floatingStretch ?: 1f, lastBottomShiftFactor))
    }

    fun setFloatingMode(active: Boolean) {
        if (floatingMode == active) return
        floatingMode = active
        val density = resources.displayMetrics.density
        applyBottomInset(prefs.bottomInsetDp, density)
        applyBottomShift(prefs.bottomShiftDp, density)
    }

    fun refreshBottomInset() {
        applyBottomInset(prefs.bottomInsetDp, resources.displayMetrics.density)
    }

    fun refreshBottomShift() {
        applyBottomShift(prefs.bottomShiftDp, resources.displayMetrics.density)
    }

    private fun bottomRowView(): View? = keyboardBody.getChildAt(1)

    private fun bottomRowNaturalHeightPx(): Int =
        (prefs.bottomHeightDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    /**
     * 展开态排数：候选量、栏宽估列与「可用高度允许的排数」三者夹取。
     *
     * 只用**候选字号**（行高是唯一随字号变的项）：拼音条高度与拼音行间隔在「收起档栏高 −
     * 拼音条」里逐字节抵消（同两个调用、同参数），所以排数与拼音字号无关 —— 别把拼音块
     * 再塞回来，那会让「拼音字号变了排数跟着变」的假依赖重启。
     *
     * @param spacingHalfPx 本帧候选字距的一半（px）：条目的左右内缩，计入单条宽度
     * @param sample 本帧渲染源的取样条目（[renderedItems] 的首条）：条数与宽度必须同源，
     *   预测态下取样候选列表会拿到另一批几何（见 [renderedItems]）
     */
    private fun expandedRowsFor(count: Int, candidateSp: Float, spacingHalfPx: Int, sample: String?): Int {
        val dm = resources.displayMetrics
        val rowPx = CandidateRows.rowHeightPx(dm.density, resources.configuration.fontScale, candidateSp)
        // 可用高度允许的排数（代数化简见 [CandidateRows.maxRowsByCoveredKeys]）。不读 `height`：
        // 它此刻可能是 0（首帧）或上一帧的值，读过一次就会在跨档时算出不同排数。
        val byHeight = CandidateRows.maxRowsByCoveredKeys(rowPx, letterRowPx())
        // 每列能放几条：展开态一屏显示的就是「排数 × 列数」个候选，按栏宽 ÷ 单条宽估算；
        // 取不到宽度时退化为 1（⇒ 排数 = 候选数，仍被上限夹住）。
        // 单位**必须**取本帧几何（见 [columnsPerRowForFrame]），不能读已布局的子视图宽度。
        val perColumn = columnsPerRowForFrame(candidateSp, spacingHalfPx, sample)
        return CandidateRows.visibleRows(count, perColumn, maxRowsByHeight = byHeight)
    }

    /** 候选字距的一半（px）：条目左右各内缩一半，相邻两条的内缩和 = 用户设的字距 */
    private fun candidateSpacingHalfPx(spacingDp: Float): Int = dpFloat(spacingDp / 2f).toInt()

    /** 量候选字宽用的画笔（只在 UI 线程用；字号每次现设，不缓存 —— 缓存就是又一份会过期的几何） */
    private val candidateMeasurePaint = android.graphics.Paint().apply {
        typeface = android.graphics.Typeface.DEFAULT
    }

    /**
     * 本帧「一屏横向能并排几条候选」：按**本帧字号**量取样条目的字宽，不读已布局的子视图。
     *
     * 为什么不读 `viewCandidateList.getChildAt(0).width`（`BUG.md` L-1397）：`setTextSize` /
     * `setPadding` 要等下一次布局才改 `width`，而本函数与那次 `setTextSize` 同在一次刷新里
     * ⇒ 分母是**上一帧**的字号；容器还可能在「换一批候选 / 刚清空 / 面板刚收起」时为空、
     * 或装着预测词与历史条目 —— 那些宽度都不是候选宽度（空 ⇒ 恒退化成 1，三角逢有候选就挂上）。
     * 两处都会让三角显隐与实际排布分叉。
     *
     * 口径与 [buildCandidateView] 一致：`宽度 = ceil(字宽) + 左右各半字距`（`textSize = sp × scaledDensity`，
     * 与 `setTextSize(SP)` 同一换算，真机逐 px 对得上：14sp → 49+42=91、42sp → 147+42=189）。
     *
     * ⚠ 只供排数与三角显隐。分页预取仍走 [estimateColumnsPerRow]：那里的单位是「已布局的
     * 子项宽」，展开态是列容器（一排候选的最大宽）而不是单条候选，两个口径不能合并。
     *
     * @param sample 取样条目，必须来自**本帧渲染源**（[renderedItems] 的首条）：取候选列表量预测词
     *   会把列数算少（预测词多为单字、候选首条多是两字词）⇒ 6 个词一排放得下却挂 ▲。
     */
    private fun columnsPerRowForFrame(sizeSp: Float, spacingHalfPx: Int, sample: String?): Int {
        val barWidth = candidateBar.width.takeIf { it > 0 } ?: return 1
        val text = sample?.takeIf { it.isNotEmpty() } ?: return 1
        candidateMeasurePaint.textSize = sizeSp * resources.displayMetrics.scaledDensity
        val itemPx = ceil(candidateMeasurePaint.measureText(text)).toInt() + spacingHalfPx * 2
        return CandidateRows.columnsPerRow(barWidth, itemPx)
    }

    /** 估算一屏能并排放几列候选（分页预取用：单位是已布局的子项宽；取不到就按 1） */
    private fun estimateColumnsPerRow(): Int {
        val width = candidateBar.width.takeIf { it > 0 } ?: return 1
        val child = viewCandidateList.getChildAt(0)?.width?.takeIf { it > 0 } ?: return 1
        return (width / child).coerceAtLeast(1)
    }

    /**
     * 本帧候选栏**渲染源**（条数与取样字的唯一来源）：无拼音串且预测非空 ⇒ 预测词（[lastPredictions]），
     * 否则 [lastCandidates]。
     *
     * 三条判据（三角 / 展开排数 / 预取量）都必须用它，不能直接读 `lastCandidates`：进预测态时它
     * **不清空**（只有「无输入且无预测」那一支才清）⇒ 读到的是上一次查询的条数与字宽。
     * 条数要的是全量（渲染侧另有首屏 [INITIAL_RENDERED_CANDIDATES] 条截断；预测词 ≤ `MAX_PREDICTIONS`(6)
     * 条不受影响）。
     */
    private fun renderedItems(inputEmpty: Boolean): List<String> =
        if (inputEmpty && lastPredictions.isNotEmpty()) lastPredictions else lastCandidates

    /**
     * 展开三角的显隐与朝向：仅单行档 + 有候选时可见。
     *
     * 几何全部取调用方传入的本帧值，本函数不碰 [prefs]：同帧有两次调用（栏高落位前 / 候选
     * 落定后），各自再读一遍 Prefs 就会用「上一帧的拼音字号 + 本帧的候选字号」这种混合量算
     * [expandedRowsFor]（见 [refreshCandidateBar] 里「同一个键一帧只读一次」的约定）。
     *
     * @param pinyinSp 本帧拼音字号：**不参与**排数（拼音条在化简里抵消，见 [expandedRowsFor]）；
     *   留在签名里是因为调用方按「本帧几何一次传齐」的口径下发，拆开会让下一个接入点又回去读 Prefs。
     * @param gapDp 同上（拼音行间隔，同样抵消）。
     * @param spacingHalfPx 本帧候选字距的一半（px）：**参与**单条宽度（与渲染同源，见
     *   [columnsPerRowForFrame]），漏传就会拿旧字距判三角。
     * @param itemCount 本帧候选栏**渲染源**的完整条数（[renderedItems] 的 size）：预测态是预测词条数，
     *   不是 `lastCandidates` 的残留条数。
     * @param sample 本帧渲染源的取样条目（[renderedItems] 的首条），与 [itemCount] 必须同源。
     */
    private fun updateExpandButton(
        rowsSetting: Int,
        candidateSp: Float,
        pinyinSp: Float,
        gapDp: Float,
        spacingHalfPx: Int,
        itemCount: Int,
        sample: String?,
    ) {
        // 与「展开态在这些形态下会被强制收起」同一判据：否则数字层会挂一个点了没反应的 ▲。
        // 注意：还必须「展开后排布真的会变」：候选数不超过一屏列数（通常 2~6 条）时 visibleRows 仍只
        // 算 1 排 ⇒ 栏高与排布分毫不动，只剩三角翻个身，用户会判定「展开功能坏了」。
        val wouldGrow = candidatesExpanded || expandedRowsFor(
            itemCount,
            candidateSp,
            spacingHalfPx,
            sample,
        ) > 1
        // 已展开时无条件显示 —— 否则这一刻按钮消失，用户反而收不回去。`candidatesExpanded` 这一半
        // 写在候选数判据**之前**（与 wouldGrow 同侧）：展开态下候选数若掉到 ≤1，只按候选数判会把
        // 唯一出口摘掉，留下一块收不回去的高栏（现不可达，但那是词库侧一次改动就能变成可达的缺口）。
        val show = rowsSetting == CandidateRows.SINGLE && wouldGrow &&
            (candidatesExpanded || itemCount > 1) &&
            layer == LAYER_LETTER && !hasActiveOverlay
        btnExpandCandidates.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
        // 拼音文字为可见按钮让位：✕ 恒占右端一格，▲ 出现时再退一格 —— 否则长拼音串的尾部与省略号
        // 会画进 ▲ 的按钮盒、被三角字形压住（真机：文字暗像素在 1239..1245，盒是 1132..1272）。
        // 让位必须落在**本函数**：它是 ▲ 显隐的唯一判据，第二个写者迟早与它对不齐（多让的 40dp
        // 或漏让的 40dp 都会变成「某个形态下拼音条莫名早省略 / 压字」）。XML 的 paddingEnd=40dp
        // 就是「▲ 隐藏」这一档，两者同值 ⇒ 首帧与刷新后一致，不抖。
        // 只在真的变了时才 set：`show` 翻转时 visibility 本就要 relayout，这里不新增布局次数；
        // 不变时连一次 requestLayout 都不给（本函数每帧被调两次）。
        val pinyinEndPadPx = dpExact(
            CandidateRows.CLEAR_BUTTON_WIDTH_DP +
                if (show) CandidateRows.EXPAND_BUTTON_WIDTH_DP else 0,
        )
        if (viewCandidatePinyin.paddingEnd != pinyinEndPadPx) {
            viewCandidatePinyin.setPaddingRelative(0, 0, pinyinEndPadPx, 0)
        }
        // 文字固定 ▲、方向一帧翻面（展开 180°）：本函数是 rotation 的唯一写入者
        if (btnExpandCandidates.text != "▲") btnExpandCandidates.text = "▲"
        btnExpandCandidates.rotation = if (candidatesExpanded) 180f else 0f
    }

    private fun renderExpandedRows(
        shown: List<String>,
        rows: Int,
        rowHeightPx: Int,
        sizeSp: Float,
        spacingHalfPx: Int,
        color: Int,
        onClick: (String) -> Unit,
    ) {
        fun build(text: String): TextView =
            buildCandidateView(text, sizeSp, spacingHalfPx, color, onClick, obtainCandidateView())
        for (column in CandidateRows.columnsOfN(shown, rows)) {
            val cell = FrameLayout(context)
            column.forEachIndexed { index, text ->
                // 自上而下：第 r 排的 top = r × 行高。用 topMargin 定位，避免列内 gravity 互斥
                val lp = FrameLayout.LayoutParams(
                    if (text == null) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
                    rowHeightPx,
                    android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.TOP,
                )
                lp.topMargin = index * rowHeightPx
                cell.addView(text?.let { build(it) } ?: View(context), lp)
            }
            viewCandidateList.addView(
                cell,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    rowHeightPx * CandidateRows.clampRows(rows),
                ),
            )
        }
    }

    /**
     * 收起展开态：选中候选 / 按 ✕ / 换层 / 候选集变化 / 会话结束都走这里。
     *
     * 0 帧：只翻意图态，栏高与内容由调用方紧接着那次 [refreshCandidateBar] 同帧落定
     * （旧版为补间保留「渲染态」，补间已删，双轨一并取消）。
     */
    private fun collapseCandidates() {
        if (!candidatesExpanded) return
        candidatesExpanded = false
    }
    private fun collapseCandidatesAndRelayout(
        rowsSetting: Int,
        candidateSp: Float,
        pinyinSp: Float,
        gapDp: Float,
        spacingHalfPx: Int,
    ) {
        if (!candidatesExpanded) return
        collapseCandidates()
        applyCandidateRows(rowsSetting, candidateSp, pinyinSp, gapDp)
        // 调用点都排在「候选已落定」之后（空输入清表 / 候选集为空 / 词库加载中早退）⇒ [lastCandidates]
        // 就是本帧渲染源，不需要再走 [renderedItems]。
        updateExpandButton(
            rowsSetting, candidateSp, pinyinSp, gapDp, spacingHalfPx,
            lastCandidates.size, lastCandidates.firstOrNull(),
        )
    }

    /**
     * 本帧是否「双行档 + 未展开」。
     *
     * 拼音条的居中只属于这一种形态：展开态的行数可能是 2（候选只够两排 / 屏幕只放得下两排），
     * 若按 `rows == DOUBLE` 判断，展开两排时拼音条会被居中到两排之间（2026-10-18 出现过）。
     */
    private var currentDoubleRow = false

    /**
     * 本帧生效的候选字号（sp，用户参数 [Prefs.candidateTextSp]），由 [applyCandidateRows] 落位。
     *
     * 与 [currentDoubleRow] 同款「上一帧落位量」：本帧的候选条目字号、拼音条字号与复用块最小高度
     * 都读它，保证「栏高 / 行高 / 字号」同帧同源（中途被后台导入改值也不会一半新一半旧）。
     */
    private var currentCandidateSp = CandidateText.DEFAULT_SP

    /**
     * 本帧生效的候选字距的一半（px）：条目左右各内缩一半，相邻两条的内缩和 = 用户设的字距。
     *
     * 与 [currentCandidateSp] 同款「上一帧落位量」：渲染与三角 / 排数判据共用它，
     * [toggleCandidateExpanded] 因此不必在点击时重读 Prefs（见 [renderCandidateItems] 的赋值点）。
     */
    private var currentSpacingHalfPx = 0

    /**
     * 本帧拼音条高度（px）= 拼音字号字形高 + 拼音行间隔（[applyCandidateRows] 落位）。
     *
     * 单行档候选区顶部避让直接读它（[syncCandidatePadding]），不再拿字号重算一遍 ——
     * 「栏高 / 避让 / 拼音条布局高度」三处必须同源，否则调间隔后会出现一条缝。
     */
    private var currentPinyinBarPx = 0

    /** 本帧生效的拼音字号（sp，用户参数 [Prefs.pinyinTextSp] 归一后的有效值） */
    private var currentPinyinSp = 0f

    /** 本帧生效的拼音行间隔（dp）：复用块最小高度与栏高同源用 */
    private var currentPinyinGapDp = CandidateRows.PINYIN_GAP_MIN_DP

    /** 已下发到拼音条与 ✕ 的字号（sp）：避免每次刷新重复 setTextSize（会多触发一次 requestLayout） */
    private var appliedPinyinTextSp = -1f

    private val viewLetters: LinearLayout
    private val contentArea: FrameLayout

    /**
     * 剪贴板面板（与字母区互斥显示）。首次打开才创建（MEM-05）：三棵面板树原先在键盘视图构造时
     * 无条件 new + 挂载，从不打开面板的用户白付一份常驻内存，而 `recreateKeyboardView()` 还会把
     * 三棵树全部重建一遍。改成 `null = 还没建过`，由 [ensureClipboardPanel] 在首次 show 时创建
     * 并补齐皮肤与键面档。
     */
    private var clipboardPanel: ClipboardPanelView? = null

    /** 图库快贴面板（绑定目录下的图片格子；与字母区互斥）。首次打开才创建（MEM-05），见 [ensureGalleryPanel] */
    private var galleryPanel: GalleryPanelView? = null

    /** 图库面板是否展开 */
    private var galleryActive = false

    /** 顶部搜索面板（候选栏上方）。首次打开才创建（MEM-05），见 [ensureSearchPanel] */
    private var searchPanel: SearchPanelView? = null

    /** 剪贴板面板是否激活 */
    private var clipboardActive = false

    private var digitNumpad: DigitNumpadView? = null
    private var t9PinyinPad: T9PinyinPadView? = null
    private var evenSymbolPad: EvenSymbolPadView? = null
    private val syncT9ColumnsTask = Runnable { applyT9ColumnWidths() }
    private val t9LockedSyllables = ArrayList<String>()
    private var t9KeySpanByCandidate: Map<String, Int> = emptyMap()
    private var t9PinyinByCandidate: Map<String, String> = emptyMap()
    private var lastT9DisplayPinyin: String = ""
    private val isT9Mode: Boolean get() = scheme == ShuangpinScheme.QUANPIN_T9
    private val btnSymbol: TextView
    private val btnDigit: TextView
    private val btnLang: TextView
    private val btnSpace: View
    /** 空格键顶部的小字提示（当前输入类型：小写英文/大写英文/中文全拼/中文双拼） */
    private val btnSpaceHint: TextView

    /**
     * 语音键按住录音态：true = 正在录音且按住手势仍在进行。
     *
     * 只在 [JinnIme.onVoiceHoldStart] 返回 true 后置真；置假的那一处（[endVoiceHold]）
     * 负责把键面小字还原成输入类型。它**不是**录音状态的副本 —— 录音由 IME 的 `mode` 管，
     * 这里只决定「这次 MOVE / UP 要不要转发成语音手势」。
     */
    private var voiceHoldActive = false
    private var speakTapMode = false

    /** 长按起点（rawY）与是否已跨过取消阈值；rawY 用屏幕坐标，不受键盘自身位移影响 */
    private var voiceHoldDownRawY = 0f
    private var voiceHoldCancelArmed = false
    private var voiceHoldStartUptimeMs = 0L
    private var voiceHoldModelLabel = ""
    private var voiceHoldProgressBar: VoiceHoldProgressBar? = null
    private var voiceHoldCancelButton: VoiceHoldCancelButton? = null
    private var voiceHoldRippleOverlay: VoiceHoldRippleOverlay? = null
    private val voiceHoldTickRunnable = object : Runnable {
        override fun run() {
            if (!voiceHoldActive) return
            updateVoiceHoldFeedback()
            postDelayed(this, 100L)
        }
    }

    private val btnBackspace: View
    private val btnEnter: View
    private val bottomSpacer: View
    private val btnShift: ImageButton
    private val btnComma: TextView
    private val btnPeriod: TextView

    /**
     * 分号键（第三行 m 右侧）。
     *
     * 键盘只有 26 个字母键，而搜狗/微软/紫光三套方案的 `ing` 落在分号上，没有它，
     * 应/听/明/定 这类音节的字完全打不出来。只在当前方案确实需要时才显示，
     * 其余方案与符号层/数字层一律 GONE，对现有 26 键布局零影响。
     */
    private val keySemicolon: PinyinKey

    private val keyViews = HashMap<Char, PinyinKey>()

    /**
     * 26 键区（3 行 28 键）统一外观参数，单位为像素，由 [applyKeyAppearance] 刷新。
     *
     * [keyInsetPx] 是四边各自的内缩量，等于用户设置的「间隙」的一半，相邻两键
     * 各缩一半，合起来正好是间隙宽度。大写键/删除键要用它做 LayoutParams 边距，
     * 字母键则由 [PinyinKey.setKeyAppearance] 带进自绘流程。
     */
    private var keyCornerPx = KeyAppearance.DEFAULT_CORNER_DP * dpFloat(1f)
    private var keyInsetPx = KeyAppearance.DEFAULT_GAP_DP * dpFloat(1f) / 2f

    /** 上次打印的外观参数（仅在变化时打日志，避免每次弹键盘都刷屏） */
    private var lastAppearanceDesc = ""

    /** 半透明键盘：键盘底色所在的根布局（keyboard_pinyin.xml 的根，背景 @color/kb_bg） */
    private val keyboardRoot: View

    /**
     * 键区（字母区 / 面板容器 + 底部功能行）：**永不动的那一半**（2026-10-21）。
     *
     * 候选栏是它的兄弟、叠在它上面；[applyCandidateRows] 只改它的 `topMargin`（= 收起档栏高），
     * 展开不改 ⇒ 键区顶边恒定、窗口总高恒定，展开 / 收起没有整段跳变。
     */
    private val keyboardBody: LinearLayout

    /** 半透明键盘：候选栏容器（背景 @color/kb_candidate_bg） */
    private val candidateBar: View

    /** 当前键面不透明度（1f = 不透明），见 [applyKeyTransparency]；功能键背景的缓存判据也用它 */
    private var keyFaceAlpha = 1f

    /** 上次打印的透明度（仅在变化时打日志，避免每次弹键盘都刷屏） */
    private var lastTransparencyDesc = ""

    /**
     * 上一次整树重扫面透明度时的身份键（见 [KeyTransparency.appearanceKey]；空串 = 还没扫过）。
     *
     * 只用于**跳过重复扫描**：档位与皮肤都没变时，[applyKeyTransparency] 不必再走一遍
     * `alphaFaces` 递归 + 逐键下发 + 功能键背景重建 + 三个面板重建。
     */
    private var lastTransparencyKey = ""

    /**
     * 视图级 [Prefs] 包装缓存（MEM-25）：`Prefs(context)` 每次都要「取一遍 SharedPreferences 再新建包装」，
     * 而候选刷新、外观套档、弹键盘这几条路径会反复走到。
     *
     * 缓存的是**包装**而不是值 —— 它读的仍是进程内同一份 SharedPreferences（设置页一写完立刻可见），
     * 所以设置项的即时生效语义不受影响（`Prefs` 只持 applicationContext，也不会钉住本视图）。
     */
    private val prefs = Prefs(context)

    /**
     * 候选栏底**当前生效的颜色**（缓存键；0 是「未设置过」的哨兵，保证首次一定设置）。
     *
     * 判据用**颜色**而不是「档位」：候选栏底现在固定走内容面档（与功能面板按钮同档），
     * 档位不再是变量，颜色才是 —— 皮肤 / 色板切换都会换色，用颜色比才不会被旧值挡住。
     * 见 [updateCandidateBarBackground]。
     */
    private var candidateBarColor = 0
    /**
     * 候选条目渲染指纹（2026-10-03，L-796）：内容与布局都没变时**跳过整棵重建**。
     *
     * 此前每按一次键（含退格连删 18 次/秒）都 `removeAllViews()` 后逐条新建 TextView + 闭包，
     * ≈900 个短命对象/秒；而同文件所有外观类重建都带缓存判据，唯独候选条目没有。
     *
     * 指纹用 `shown.hashCode()` —— `List.hashCode` 逐元素参与，几十个字符串的哈希远比建几十个 View 便宜，
     * 且覆盖全部候选文本（只取首项会在中间项变化时漏判）。分页追加后 `shown` 变长，指纹随之变化、照常重建。
     *
     * 注意：外观变化（字号 / 字距 / 主题色）必须复位，否则换肤后候选不重建。
     *
     * 注意：复位只有一个出口 [resetCandidateRender]：本容器（`viewCandidateList`）被**五条旁路**共用
     * （功能面板 / 密码数字条 / 符号分组 / 引擎加载提示 / 空态），它们各自 `removeAllViews()` 后重填。
     * 2026-10-03 修复 L-809：此前只有外观两处复位，于是「输入 ni → ✕ 清空候选 → 再输入 ni」
     * 时候选栏停在**功能面板**（点按钮会真的执行动作，候选无法点选上屏）——
     * 根因就是旁路不复位、而跳过判据又写在清空之前。凡是清这个容器，一律走 [clearCandidateList]。
     *
     * 注意：哨兵用 `null` 而不是 0（2026-10-03，L-818）：`renderKey` 是若干哈希的线性和，
     * 任何**取值域内**的哨兵都有极小概率被它撞上 ⇒ 误判命中、整棵重建被跳过（候选栏空白）。
     * `null` 不在取值域内，碰撞不可能发生。
     */
    private var candidateRenderKey: Long? = null

    /**
     * 候选栏分页渲染的当前窗口条数：首屏 [INITIAL_RENDERED_CANDIDATES]，用户横滑到末尾时
     * 按 [RENDERED_CANDIDATES_STEP] 递增（见 [maybeAppendMoreCandidates]）；候选集变了
     * 就复位回首屏（见 [renderCandidateItems]）。
     */
    private var candidateRenderLimit = INITIAL_RENDERED_CANDIDATES

    /** 上次渲染的完整候选源：与本次不同即说明换了一批候选，窗口条数复位首屏 */
    private var candidateRenderSource: List<String> = emptyList()

    /**
     * 上次渲染用的形态（true = 展开的多排一列，false = 收起的单排）。
     *
     * 换形态等于换了一套**排布量纲**（列宽、每列条数全变），旧横滑位落在新排布上没有语义 —— 见
     * [renderCandidateItems] 里的复位。与 [candidateRenderSource] 分开记：展开 / 收起时候选集不变。
     */
    private var lastRenderExpanded = false

    /** 上次渲染的入参：横滑到末尾追加渲染时据此重放（见 [CandidateRenderArgs]） */
    private var candidateRenderArgs: CandidateRenderArgs? = null

    /**
     * 展开态分页重建在途：重建与滚动位复原本身会发出滚动回调，
     * 不屏蔽就会被当成「又滑到末尾」而反复重建。
     */
    private var appendRebuilding = false

    /**
     * 复位候选渲染指纹（2026-10-03 修复 L-809 / L-818）：下一次 [renderCandidateItems] 必须重建整棵树。
     *
     * 两条路径需要它：① 换肤 / 改字距（外观变了）；② 本容器被**非候选形态**占用过
     * （功能面板、密码数字条、符号分组、引擎加载提示、空态）—— 指纹是「上次渲染的样子」，
     * 形态换过之后它就不再代表当前内容。
     */
    private fun resetCandidateRender() {
        candidateRenderKey = null
    }

    /**
     * 清空候选容器并复位指纹（2026-10-03 修复 L-809 的唯一出口）。
     *
     * 注意：**不要**在别处直接写 `viewCandidateList.removeAllViews()`：那正是 L-809 的成因 ——
     * 清了容器却留着「上次渲染」指纹，下一次内容恰好相同就会跳过重建，界面停在另一种形态上。
     *
     * 本函数自己**不**直接 `removeAllViews()`，而是走 [recycleCandidateViews]：既清容器、
     * 又把子项收进复用池（池不清空）。顺序不可倒：先复位指纹与分页状态，再回收。
     */
    private fun clearCandidateList() {
        resetCandidateForm()
        // 注意：必须**回收**而不是丢弃（2026-10-20）：这里原先是 `removeAllViews()` + `candidateViewPool.clear()`，
        // 于是每词首键（面板 → 候选）都要新建 32 个 TextView —— 实测 365~560µs/个，
        // 整帧 build 6.7~15.1ms，占该轮 work 约 30%，是候选渲染路径上真正的尖峰。
        // 改回收后：新建数 156~192 → 0~26，词首帧 build 15.1ms → 0.53ms，全轮 work 243.7→105.3ms。
        // 跨形态复用是安全的（功能面板的粗体标签、列容器的布局参数都会在取用时被重设，见 [buildCandidateView]），
        // 池也有 [CANDIDATE_VIEW_POOL_MAX] 封顶，不会无限增长。
        recycleCandidateViews()
    }

    /**
     * 复位「候选渲染」的指纹与分页状态，但**保留**容器里的子视图。
     *
     * 与 [clearCandidateList] 的分工：功能面板内容没变时（换输入框的常态，见 [candidatePanelReusable]）
     * 只需复位指纹 / 分页 —— 把已建好的按钮丢掉重建白付 6.1~13.9ms（真机分段计时）。
     * 指纹复位本身不能省：L-809 的形态就是「清了容器却留着指纹」。
     */
    private fun resetCandidateForm() {
        // 分页重建在途标志只能活在一次追加里：容器被旁路接管时那次的收尾 post 可能永远不会跑，
        // 不复位就会让后续所有追加入口永久失效（表现为候选再也翻不到下一页）。
        appendRebuilding = false
        resetCandidateRender()
        candidateRenderArgs = null
        candidateRenderSource = emptyList()
        candidateRenderLimit = INITIAL_RENDERED_CANDIDATES
    }

    /** 底部功能行背景的构建缓存：记下上次用过的面不透明度（NaN 保证首次一定构建） */
    private var functionBgAlpha = Float.NaN

    /**
     * [applySkinToKeys] 的构建缓存：（皮肤 id | 面不透明度）。
     *
     * null 保证首次一定下发；之后两者都不变就整段跳过 —— 逐键视觉是这两项与固定色板的纯函数，
     * 跳过不改变任何像素。
     */
    private var skinKeysBuiltToken: String? = null

    /**
     * 大写键/删除键背景的构建缓存：记下上次用过的（圆角, 大写锁定, 面不透明度）组合。
     * NaN 初值保证首次一定构建；之后参数不变就跳过，避免切层/翻页时反复分配 Drawable。
     */
    private var shiftBgCornerPx = Float.NaN
    private var shiftBgCaps: Boolean? = null
    private var shiftBgAlpha = Float.NaN
    private var backspaceBgCornerPx = Float.NaN
    private var backspaceBgAlpha = Float.NaN

    /**
     * 当前键盘皮肤（见 [KeyboardSkins]；令牌皮肤 = 全空覆盖，走历史 `R.color` 路径）。
     *
     * 取值为「当前明暗档位的槽位皮肤」（见 [ThemeManager.keyboardSkin]）：亮色阶段用亮色槽、
     * 暗色阶段用暗色槽，档位一变由 [JinnIme.applyThemeIfNeeded] 重建视图后自然换肤。
     * 皮肤只决定键面 / 功能键 / 候选栏 / 背板的基色与质感参数，面 alpha 仍由
     * [applyKeyTransparency] 统一注入；两者在 [applySkinToKeys] 里合成到每个键。
     */
    private var skin: KeyboardSkin = KeyboardSkins.XUANZHI

    /** 候选缓存：空格取第一个 */
    private var lastCandidates: List<String> = emptyList()

    /** 智能预测缓存：选中词后 PinyinEngine.predict 的结果 */
    private var lastPredictions: List<String> = emptyList()

    /** 上次上屏的词：退格回到预测态时用它重新查询预测 */
    private var lastCommittedWord: String = ""

    /** 上次上屏词的读音（合并整词时拼读音用；台账与预测共用） */
    private var lastCommittedPinyin: String = ""

    /** 连续选词自造词组：链段 = 词面 + 本段消耗的输入拼音键。 */
    private data class PhraseSegment(val word: String, val key: String)
    private val phraseChain = ArrayDeque<PhraseSegment>()
    private var phraseChainStartMs = 0L

    // ── 删除键三态：单击删一个 / 按住连续删 / 双击+长按清空输入框 ──
    /**
     * 透明度铺底诊断：延迟到布局完成再跑（否则尺寸全是 0）。提成字段是为了 detach 时能撤掉，
     * 见 [onDetachedFromWindow] —— 已附着时 `postDelayed` 的任务在 detach 后照样会执行。
     */
    private val backgroundsLogTask = Runnable { logBackgrounds() }

    private val backspaceHandler = Handler(Looper.getMainLooper())
    private var backspaceHeld = false
    private var activeBackspaceView: View? = null
    private var backspacePressStart = 0L
    /** 双击计数（双击后长按触发清空） */
    private var backspaceTapCount = 0
    private var backspaceLastTapAt = 0L

    /**
     * 退格手势与自造词链的时长判据统一用单调时钟（毫秒）。
     * 墙钟回拨会让差值变负，双击态被长期保鲜 ⇒ 一次长按误清空输入框。
     * 这几处字段只在进程内存活，0 值哨兵与原来一致。
     */
    private fun monotonicMs(): Long = android.os.SystemClock.elapsedRealtime()

    /** 按住退格超过该时长进入连续删除 */
    private val backspaceRepeatDelayMs = 380L

    /** 连续删除的间隔 */
    private val backspaceRepeatIntervalMs = 55L

    /** 双击窗口：两次短按间隔小于该值视为双击（双击后长按触发清空输入框） */
    private val doubleTapWindowMs = 350L

    /** 双击后第三次按住超过该时长触发全部清空（长按确认，杜绝误触） */
    private val longPressClearMs = 800L

    /**
     * 「双击 → 长按」清空手势的有效窗口：双击完成后，必须在该时长内再次按下
     * 退格，才会挂上清空检测。
     *
     * 没有这个窗口时双击态会一直挂着：用户快速点两下退格（删两个字，高频操作）
     * 之后，哪怕过了几分钟，任何一次长按退格都会在 [longPressClearMs] 后
     * 清空整个输入框，且不可撤销。
     */
    private val clearGestureWindowMs = 500L

    /** 方向面板的识别标记：恢复字母区时按它清理残留面板（不依赖子视图下标） */
    private val DIRECTION_PANEL_TAG = "jinn_direction_panel"

    /**
     * 字母区固定的三行字母（10 + 9 + 9 = 28 键）。
     *
     * 只用来做「行数够不够」的诊断下限：`applyLetterRowHeight` 对**所有**非面板行落同一高度，
     * 数字行（开着时是第 0 行）与三行字母因此天然同高。
     */
    private val LETTER_ROW_COUNT = 3

    /**
     * 方向面板的行数（见 `ensureDirectionPanel` 的三行九宫格）。
     *
     * 面板在场上时它顶替字母区参与悬浮拉伸，行容器自带上下各 2dp 内边距、键高按
     * 「[letterRowPx] − 4dp」落（[directionRowHeightPx]）⇒ 一行的总高恰好等于 [letterRowPx]。
     */
    /** 方向面板的行数（第 1 行 全选/复制/粘贴 + 下方 3×3 九宫格） */
    private val DIRECTION_PANEL_ROWS = 4

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (!backspaceHeld) return
            // 标准的逐字连删：拼音删空后继续删已上屏正文，直到松手。
            // （2026-09-20 起原先「按住 ≥1.2s 且拼音 ≥12 字符就整串清空」的捷径已移除，
            //  清空候选改由候选栏右侧 ✕ 按钮显式触发，见 [btnClearCandidates]；
            //  「要连输入框一起清」仍是 [clearOnLongPressRunnable] 的「双击 + 长按」手势。）
            deleteOne()
            // 按住期间**不发声**：真实键盘的连删是一次按下里的连续动作，听感上只有第一下 ——
            // 每 55ms 响一次会变成机关枪，与实物不符。发声只留在按下那一下
            // （见 [handleBackspaceTouch]）；「双击 + 长按清空」那一次仍然发，
            // 因为它是不可撤销的动作，需要确认感。
            backspaceHandler.postDelayed(this, backspaceRepeatIntervalMs)
        }
    }


    /** 当前符号分组索引（候选栏标签，仅点击切换）， 语义是在 [symbolGroups] 中的位置 */
    private var symbolGroupIndex = 0

    /**
     * 分组顺序：用户在排序页调整（持久化在 [Prefs.symbolGroupOrder]），收藏内容在 [Prefs.favoriteSymbols]。
     *
     * 视图里的所有分组索引都指这里的下标，顺序/内容变化通过重建键盘视图生效，不碰 [SYMBOL_GROUPS]。
     */
    private var symbolGroups: List<SymbolGroup> = run {
        SymbolOrder.groupsInOrder(
            prefs.symbolGroupOrder,
            favoriteGroup(FavoriteSymbols.parse(prefs.favoriteSymbols)),
            prefs.symbolDisabledGroups,
        )
    }

    /** 当前组内的符号页偏移（左滑下一页/右滑上一页，不跨组） */
    private var symbolPageInGroup = 0

    /** 当前显示的分组（供标签高亮判断） */
    private fun currentSymbolGroup(): SymbolGroup =
        symbolGroups[symbolGroupIndex.coerceIn(0, symbolGroups.lastIndex)]

    /** 当前符号分组当前页的键位映射 */
    private fun currentSymbolMap(): Map<Char, String> {
        val group = currentSymbolGroup()
        return group.pages[symbolPageInGroup.coerceIn(0, group.pages.lastIndex)]
    }

    /**
     * 当前符号组某键的实际上屏内容（未映射键为 null）。
     *
     * 「变量」组存的是动态取值（[DynamicSymbols.token]）：在这里按**点击那一刻**展开成时间/日期，
     * 其余组的静态取值原样返回。
     */
    private fun symbolValueOf(c: Char): String? =
        currentSymbolMap()[c]?.takeIf { it.isNotEmpty() }?.let { DynamicSymbols.expand(it) }

    /**
     * 该符号键在当前页上有没有内容（空槽为假）。
     *
     * 反馈判据只需要知道「有没有东西可上屏」，所以只判空、**不展开**：`symbolValueOf` 会走
     * `DynamicSymbols.expand`，而它的默认参数是 `LocalDateTime.now()` —— Kotlin 的默认参数在
     * 每个调用点都会求值，连静态符号也要白跑一次时钟读取与格式化。
     */
    private fun symbolKeyHasContent(c: Char): Boolean = currentSymbolMap()[c]?.isNotEmpty() == true

    init {
        orientation = VERTICAL
        // 必须显式 `attachToRoot = false`：attachToRoot=true 时 inflate 返回的是调用方 this
        // （不是 XML 根），直接拿它当背板引用会把背板铺成两层：视图自身一层 + XML 根一层；
        // 两层同 alpha 叠加令背板等效不透明度翻倍（实测 85,86,90 = 0.2×237 + 0.8×(0.2×237)，
        // 单层应只有 47；屏幕最底那条没有按键覆盖的背板带最明显）。
        // 这里显式 addView 并保存返回的 XML 根：语义清晰，也不依赖「根布局不能改成 <merge>」这类隐含前提。
        val root = LayoutInflater.from(context).inflate(R.layout.keyboard_pinyin, this, false)
        addView(root)
        keyboardRoot = root
        candidateBar = root.findViewById(R.id.candidate_bar)
        keyboardBody = root.findViewById(R.id.keyboard_body)
        bottomRowView()?.let { row ->
            bottomRowBasePadStart = row.paddingStart
            bottomRowBasePadTop = row.paddingTop
            bottomRowBasePadEnd = row.paddingEnd
            bottomRowBasePadBottom = row.paddingBottom
            row.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                val newW = right - left
                if (newW > 0 && newW != oldRight - oldLeft) {
                    row.post { applyBottomShift(prefs.bottomShiftDp, resources.displayMetrics.density) }
                }
            }
        }
        bottomSpacer = View(context).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        keyboardBody.addView(
            bottomSpacer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0),
        )
        // 展开态栏向下盖住字母区：被盖住的键**不得**再收到点击（否则看不见的键被误触上屏）。
        // 收起态返回 false ⇒ 事件照旧下落，行为与改造前逐帧一致。
        // 必须在子项都没消费之后才轮到它（ViewGroup 的分发顺序），所以候选点击 / 滑动手势不受影响。
        candidateBar.setOnTouchListener { _, _ -> candidatesExpanded }

        viewCandidatePinyin = root.findViewById(R.id.candidate_pinyin)
        viewCandidateList = root.findViewById(R.id.candidate_list)
        candidateScroll = root.findViewById(R.id.candidate_scroll)
        candidateRowsScroll = root.findViewById(R.id.candidate_rows_scroll)
        // 纵向层同样禁掉边缘拉伸回弹（与横向同款理由：滑到末尾那一刻正好触发追加渲染）
        candidateRowsScroll.overScrollMode = View.OVER_SCROLL_NEVER
        // 关掉内容边缘的 overscroll 效果：本机（ColorOS 等）把边缘效果做成「拉伸回弹」，
        // 而候选栏滑到末尾的那一刻正好触发追加渲染 —— 用户看到的「文字回弹 / 回退」正是它。
        // 候选栏本就 `scrollbars=none`、不靠光晕反馈，这里统一禁掉最干净，追加衔接即无感。
        candidateScroll.overScrollMode = View.OVER_SCROLL_NEVER
        // 分页渲染：横滑到末尾追加更多候选。只有「继续向前」（scrollX 增大）才判追加；
        // 换候选时容器重建会把 scrollX 夹小并发出回调，方向判据把那种情况挡在外面。
        candidateScroll.setOnScrollChangeListener { _, scrollX, _, oldScrollX, _ ->
            if (scrollX > oldScrollX && !candidatesExpanded && !appendRebuilding) {
                maybeAppendMoreCandidates()
            }
        }
        // 展开态的追加靠**纵向**触底：横向那一层此时只负责换列，纵向滚到底才是「看到末尾」。
        // 未展开时本层不滚动（内容高度 = 视口），监听不会触发，无副作用。
        candidateRowsScroll.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (scrollY > oldScrollY && candidatesExpanded && !appendRebuilding) {
                maybeAppendMoreCandidates()
            }
        }
        pinyinBar = root.findViewById(R.id.pinyin_bar)
        btnClearCandidates = root.findViewById(R.id.btn_clear_candidates)
        // 清空候选：完全清掉拼音串 / 候选 / 预测，候选栏回到默认的 6 按钮功能面板。
        // （2026-09-20 起取代「长按退格整串清空拼音」的隐式手势；✕ 仅在候选/预测/拼音串
        //  展示时可见，功能面板与符号层为 GONE，见 refreshCandidateBar 与 renderFunctionPanel。）
        btnClearCandidates.setOnClickListener {
            // 清空拼音串与退格同属「删除 / 清空」组，声音与其余键相同（六组默认统一），
            // 靠 force 跳过被「按下那一声」挡住的节流，让「已经清干净了」确实响出来
            KeyFeedback.fire(TapSound.G_ERASE, force = true)
            Diagnostics.i(
                TAG,
                "候选栏 ✕：清空候选（拼音=${composing.length} 候选=${lastCandidates.size} " +
                    "预测=${lastPredictions.size}）",
            )
            // ✕ 同时收起展开态（作者 2026-10-17 指定：选中候选或按 ✕ 都回到一行）
            collapseCandidates()
            clearComposingState()
        }
        // 展开 / 收起候选栏（文字固定 ▲、rotation 表方向）：仅在单行档、且候选多到需要展开时出现
        btnExpandCandidates = root.findViewById(R.id.btn_expand_candidates)
        btnExpandCandidates.contentDescription = TEXT_EXPAND_DESC
        btnExpandCandidates.setOnClickListener {
            KeyFeedback.fire(TapSound.G_FUNC)
            toggleCandidateExpanded()
        }
        viewLetters = root.findViewById(R.id.keyboard_letters)
        contentArea = root.findViewById(R.id.keyboard_content_area)
        // 固定数字行：字母区第 0 位（qwertyuiop 之上）。建一次，之后只切显隐 / 落高度。
        buildNumberRow()

        btnSymbol = root.findViewById(R.id.key_symbol)
        btnDigit = root.findViewById(R.id.key_digit)
        btnLang = root.findViewById(R.id.key_lang)
        btnSpace = root.findViewById(R.id.key_space)
        btnSpaceHint = root.findViewById(R.id.key_space_hint)
        btnBackspace = root.findViewById(R.id.key_backspace)
        btnEnter = root.findViewById(R.id.key_enter)
        val syncT9Columns = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (t9PinyinPad != null && (right - left) != (oldRight - oldLeft)) {
                removeCallbacks(syncT9ColumnsTask)
                post(syncT9ColumnsTask)
            }
        }
        btnSymbol.addOnLayoutChangeListener(syncT9Columns)
        btnEnter.addOnLayoutChangeListener(syncT9Columns)
        root.addOnLayoutChangeListener(syncT9Columns)
        btnShift = root.findViewById(R.id.key_shift)
        btnComma = root.findViewById(R.id.key_comma)
        btnPeriod = root.findViewById(R.id.key_period)
        keySemicolon = root.findViewById(R.id.key_semicolon)
        keySemicolon.label = SEMICOLON_KEY.toString()
        // 无障碍激活：与字母键同款；触摸路径的可见性 / 命中判定由触摸监听自己负责，
        // 辅助服务的两次双击之间键不会变可见性，无需复刻那两个判据
        keySemicolon.onActivate = {
            // 辅助服务路径不经过触摸监听，反馈要在这里补：与触摸路径（handleSemicolonTouch）
            // 同组，否则同一个键在两条路径上一条有声一条没声
            KeyFeedback.fire(TapSound.G_TEXT)
            onSemicolonPressed()
        }
        keySemicolon.setOnTouchListener { view, event ->
            val consumed = handleSemicolonTouch(event)
            // 无障碍：抬手时补 performClick（与字母键同款处理）
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            consumed
        }

        // 三个面板（剪贴板 / 图库 / 顶部搜索）改为**首次打开时创建**（MEM-05）：装配体见
        // ensureClipboardPanel / ensureGalleryPanel / ensureSearchPanel。原先在这里无条件
        // new + addView —— 从不打开面板的用户白付一份常驻内存与布局参数，而每次
        // recreateKeyboardView() 还会把三棵树整体重建一遍。

        bindLetterKeys(root)
        bindFunctionKeys()
        // 半透明键盘：首帧就按用户设置的面透明度绘制（不必等到第一次 configure）
        applyKeyTransparency()
        refreshKeyLabels()
        refreshCandidateBar()
        Log.i(TAG, "PinyinKeyboardView 初始化完成")
    }

    // ── 初始化绑定 ──

    private fun bindLetterKeys(root: View) {
        for (row in KEYBOARD_ROWS) {
            for (c in row) {
                val key = root.findViewById<PinyinKey>(letterKeyId(c)) ?: continue
                key.label = c.toString()
                keyViews[c] = key
                // 无障碍激活（TalkBack 双击）与触摸点击同走 onLetterPressed（内部按层分发，
                // 符号层复用同一批键，走的也是这里）；它只由辅助服务经 performAccessibilityAction
                // 触发，与下面的触摸监听互斥，不会双输入
                key.onActivate = {
                    // 无障碍（TalkBack 双击）走这条路径、不经过触摸监听：补一次敲击反馈，
                    // 否则辅助服务用户完全听不到 / 感觉不到按键。与触摸监听互斥，不会双发。
                    // 符号层的空槽键例外：它没有可上屏的内容（见 ACTION_UP 分支的同一判据），
                    // 报了反馈等于把「按了但什么都没有」说成「已输入」
                    if (layer != LAYER_SYMBOL || symbolKeyHasContent(c)) KeyFeedback.fire(currentTapGroup())
                    onLetterPressed(c)
                }
                // 同一个判据也决定「读屏里算不算按钮」（BUG.md L-1139）：空槽键在辅助服务里
                // 既不该可点（双击只会得到「按了但什么都没有」），也不该是一排无名按钮。
                // 判据是**惰性**求值的 —— 层与页都换得比节点重建快，取快照会读到过期结论。
                key.canActivate = { layer != LAYER_SYMBOL || symbolKeyHasContent(c) }
                // 用触摸监听统一处理「点击输入」与「符号层左右滑动翻页」
                key.setOnTouchListener { view, event ->
                    val consumed = handleKeyTouch(c, event)
                    // 无障碍：仅在确认是「点击」而非滑动时补 performClick，
                    // 否则滑动翻页结束时也会发出点击事件，反而误导 TalkBack。
                    // 必须同用 rawX：记录的按下点是 rawX，拿 event.x（键内坐标）
                    // 相减值约等于该键的屏幕左偏移，恒大于 touchSlop，除最左一列外永不触发
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        abs(event.rawX - gestureOf(c).startX) < touchSlop
                    ) {
                        view.performClick()
                    }
                    consumed
                }
            }
        }
    }

    /** 字母键手势状态：**每个键一份**（键 → 状态），见 [KeyGesture] 的说明 */
    private val keyGestures = HashMap<Char, KeyGesture>()

    /**
     * 单个字母键的手势状态。
     *
     * 为什么按**键**分开存（BUG.md L-1436）：26 个键共用一份「按下点 + 已消费标记 + 待触发长按」
     * 时，第二根手指按在**另一个键**上会把基准点覆盖成本键的、并顺手把对方待触发的长按撤掉 ——
     * 长按 `a` 的同时另一指点一下 `s`，得到的是「a 的长按被静默取消 + s 上屏」，用户看到 `sa`
     * 而不是 `A`。符号层的滑动阈值同理：按别人的基准点算 dx，轻点也会被当成翻页（L-1439）。
     *
     * 条目上限就是 26 个键，抬手只复位字段、不删条目，避免每按一次键分配一次对象。
     */
    private class KeyGesture {
        var startX = 0f
        var startY = 0f

        /** 本次按下已经做过事（长按上字 / 符号层翻页）：抬手时不许再上字 */
        var consumed = false

        /** 待触发的小写长按转大写；移动超阈值 / 抬手 / 取消 / 同键多指时移除并置 null */
        var longPress: Runnable? = null

        /** 按下瞬间的层 / 符号分组 / 页：抬手时只认同一层同一页（L-1437） */
        var layerAtDown = LAYER_LETTER
        var groupAtDown = 0
        var pageAtDown = 0

        /** 按下瞬间的层代次：层值可能切走又切回，代次不会 */
        var epochAtDown = 0L
    }

    private fun gestureOf(c: Char): KeyGesture = keyGestures[c] ?: KeyGesture().also { keyGestures[c] = it }

    /**
     * 正处于按下态的字母键指针数：DOWN / POINTER_DOWN 加一，UP / POINTER_UP / CANCEL 减一。
     *
     * 只服务 [hasPressedKey]（BUG.md L-1442）：换肤走到 `recreateKeyboardView` 会把整棵树换掉，
     * 手指按住的键收不到 UP —— 这次按键静默丢一个字符，按压高亮也随旧树消失。
     * 视图被 detach / 窗口隐藏时清零（[stopBackspaceRepeat]，两处共用的清理点）：漏发的 CANCEL
     * 不能让计数卡在非零，那会把换肤**无限延后**（方向相反的另一种坏法，且是单指就能踩到的）。
     * 代价是：清理点被误触发时保护提前失效（只丢一次延后的机会），这个方向是可接受的。
     */
    private var pressedKeyPointers = 0

    /** 系统触摸斜率阈值：位移小于它才算「点击」而非滑动（用于无障碍 performClick 判定） */
    private val touchSlop: Float =
        android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private fun dpFloat(v: Float): Float = v * resources.displayMetrics.density

    /**
     * 当前按键该归入哪个音效分组（见 [TapSound]）。
     *
     * 注意：必须按**按下瞬间的角色**判定，不能按物理键位：26 个键在字母 / 数字 / 符号 / 密码
     * 四态下是**同一批 View**，同一个键在数字层是「1」、在符号层是「，」。按物理键分组的话，
     * 打字与输入数字会响同一个音，分组就失去意义。
     *
     * 搜索面板态下字母键被路由进搜索框，仍属「文字输入」，故不需要单独分支。
     */
    private fun currentTapGroup(): Int = when {
        passwordPad -> TapSound.G_DIGIT
        layer == LAYER_DIGIT -> TapSound.G_DIGIT
        layer == LAYER_SYMBOL -> TapSound.G_SYMBOL
        else -> TapSound.G_TEXT
    }

    /**
     * 小写英文长按转大写是否对本次按下生效（[Prefs.longPressLowerUppercase]）。
     *
     * 四条判据缺一不可：字母层（符号 / 数字层没有大小写）、英文模式（中文 composing 里长按
     * 会打断拼音串）、非大写锁定（此时已是全大写）、键是 a..z。默认关闭 = 不改变历史手感。
     */
    private fun canLongPressUpper(c: Char): Boolean =
        prefs.longPressLowerUppercase &&
            layer == LAYER_LETTER && englishMode && !capsMode &&
            c in 'a'..'z'

    /** 移除待触发的小写长按转大写（未触发时什么都不做）；只作用于 [g] 这一个键 */
    private fun cancelLongPressUppercase(g: KeyGesture) {
        g.longPress?.let { removeCallbacks(it) }
        g.longPress = null
    }

    /** 撤掉全部键的待触发长按（detach 收尾用：视图没了不能再往上屏塞字母） */
    private fun cancelAllLongPresses() {
        keyGestures.values.forEach { cancelLongPressUppercase(it) }
    }

    /**
     * 字母键触摸：正常点击上屏；符号层左右滑动切换符号页。
     * 左滑（dx<0）下一页、右滑（dx>0）上一页，滑动后本次按下不再触发点击。
     *
     * 状态取**本键自己那份** [KeyGesture]：两指同时按两个键时互不影响（BUG.md L-1436）。
     */
    private fun handleKeyTouch(c: Char, event: MotionEvent): Boolean {
        val g = gestureOf(c)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // V 级埋点（不落盘）：排查「整块键失灵」时，用它区分
                // 「触摸压根没送到键上（被上层吃掉）」与「送到了但抬起判定失败」
                if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "键触摸 DOWN: $c")
                g.startX = event.rawX
                g.startY = event.rawY
                g.consumed = false
                // 按住态记账（L-1442）：换肤据此延后，别把手指按着的键换掉
                pressedKeyPointers++
                // 层 / 符号组 / 页快照：抬手时只认同一层同一页，见 ACTION_UP（L-1437）
                g.layerAtDown = layer
                g.groupAtDown = symbolGroupIndex
                g.pageAtDown = symbolPageInGroup
                g.epochAtDown = layerEpoch
                // 上一次手势残留的计时器（上次没收到 UP / CANCEL 的极端情况），只清本键
                cancelLongPressUppercase(g)
                // 小写英文长按转大写：到系统长按时长仍没抬手才上一个大写字母。
                // 只在 DOWN 起计时（符号层的滑动翻页在 MOVE 里按 24dp 判定，两条手势互不打扰）。
                if (canLongPressUpper(c)) {
                    val runnable = Runnable {
                        // 与 ACTION_UP 的 sameLayer 同源：计时未满时若另一根手指切了层，
                        // 这个键位在当前层已经不是字母了，不能把按住时的大写字母塞进来。
                        if (!g.consumed && longPressCommitAllowed(g.layerAtDown, layer)) {
                            // 层值相等不代表中途没切过：切走又切回会让层值复原，代次却已 +2。
                            if (longPressEpochUnchanged(g.epochAtDown, layerEpoch)) {
                                g.consumed = true
                                val upper = c.uppercaseChar().toString()
                                // 搜索态与点击路径同口径（见 onLetterPressed 的英文分支）：字母进搜索框。
                                // 直接 onCommitText 会把大写字母写进宿主输入框（用户在搜剪贴板，正文却多了个字母）。
                                // 到点才判（不在 DOWN 时判）：计时期间面板可能被关掉 / 打开。
                                if (isPanelSearch()) {
                                    searchPanel?.appendSearch(upper)
                                } else {
                                    listener?.onCommitText(upper)
                                }
                            }
                        }
                    }
                    g.longPress = runnable
                    postDelayed(runnable, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                }
                // 本监听器返回 true 会消费掉事件，PinyinKey.onTouchEvent 不再执行，
                // 必须显式驱动按压态，否则按键没有任何视觉反馈（按压高亮是死代码）
                keyViews[c]?.setPressedVisual(true)
                // 敲击反馈：字母 / 数字 / 密码层在 DOWN 触发，与上面的按压高亮同频（手感才「即时」）。
                // 这里是 26 个键唯一的入口，四态一次覆盖。
                //
                // 符号层例外：本层的水平滑动是「翻页」而不是输入（见下面 ACTION_MOVE），在 DOWN 响的话
                // 翻页会先响一声 —— 同一键盘的候选栏为了避开这件事刻意改用了点击语义，两套口径并存才是问题。
                // 本层的反馈因此推到 UP，条件与真正上屏对齐（没翻页、抬起点仍在键内、该键在当前页有值）。
                if (layer != LAYER_SYMBOL) KeyFeedback.fire(currentTapGroup())
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // 长按转大写只在「手指基本不动」时成立：移动超阈值即取消，
                // 免得用户其实是在划动 / 修正按错的键，却在上抬前被塞进一个大写字母
                if (g.longPress != null &&
                    (abs(event.rawX - g.startX) > touchSlop ||
                        abs(event.rawY - g.startY) > touchSlop)
                ) {
                    cancelLongPressUppercase(g)
                }
                // 符号层：水平滑动在「当前分组内」翻页（不切换分组）。
                // 基准点取本键自己按下时的位置：另一根手指按着别的键（或按在别处滑动）
                // 时，dx 不会被算成它的位移，轻点也不会被误判成翻页（BUG.md L-1439）。
                if (layer == LAYER_SYMBOL && !g.consumed) {
                    val group = currentSymbolGroup()
                    if (group.pages.size > 1) {
                        val dx = event.rawX - g.startX
                        if (Math.abs(dx) >= dpFloat(24f)) {
                            g.consumed = true
                            val base = symbolPageInGroup.coerceIn(0, group.pages.size - 1)
                            if (dx < 0) {
                                symbolPageInGroup = (base + 1) % group.pages.size
                            } else {
                                symbolPageInGroup = (base - 1 + group.pages.size) % group.pages.size
                            }
                            refreshKeyLabels()
                            refreshCandidateBar() // 同步选中组右下角的页码小字
                            Diagnostics.i(
                                TAG,
                                "符号组内翻页: ${group.label} 第 ${symbolPageInGroup + 1}/${group.pages.size} 页",
                            )
                        }
                    }
                }
                return true
            }
            // 多指：第二根手指按在同一键上是 POINTER_DOWN，先抬起的那根是 POINTER_UP。
            // 两者都不处理的话，POINTER_UP 分支既不复位按压态也不上字，键会一直高亮
            // 到下次被触摸，且该次输入被静默丢掉。
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 只撤**本键**的长按：另一根手指按在别的键上时，这行不会碰到它的状态（L-1436）
                cancelLongPressUppercase(g)
                keyViews[c]?.setPressedVisual(true)
                pressedKeyPointers++
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                keyViews[c]?.setPressedVisual(false)
                pressedKeyPointers = (pressedKeyPointers - 1).coerceAtLeast(0)
                // 不复位 g.consumed：它是「本次手势已经做过事（在符号层翻了页）、
                // 抬起时不许上字」的判据，而第二根手指抬起时手势还没结束，复位后剩下的
                // 那根手指一抬就会把新页上的符号上屏（用户只想翻页）。该标记在
                // ACTION_DOWN / ACTION_UP / ACTION_CANCEL 处复位，生命周期足够。
                return true
            }
            MotionEvent.ACTION_UP -> {
                // 抬手即作废待触发的大写：长按成功的场合 g.consumed 已被置位，
                // 下面不会再上小写；没到时长就抬手则按普通点击走
                cancelLongPressUppercase(g)
                keyViews[c]?.setPressedVisual(false)
                // 层 / 符号页在手势中途被改过（另一根手指点了「符号」或翻了页）⇒ 这个键此刻
                // 代表的内容已不是用户按下时看到的那个，上屏等于把他没按过的字符塞进去（L-1437）。
                // 判据用「层 + 组 + 页」三元组：字母层切到数字层同样作废；符号层只翻页也作废。
                val sameLayer = layer == g.layerAtDown
                val sameSymbolPage = layer != LAYER_SYMBOL ||
                    (symbolGroupIndex == g.groupAtDown && symbolPageInGroup == g.pageAtDown)
                // 未滑动（或非符号层）且抬起点仍落在本键内才输入。
                // 命中判定不可省：手指从 Q 滑到 W 抬起时，UP 依然回调到 Q 的监听器，
                // 不做判定就会把 Q 上屏（用户看到的是自己按了 W）。
                if (!g.consumed && sameLayer && sameSymbolPage && isInsideKey(keyViews[c], event)) {
                    // 符号层的反馈在这里补，条件跟「真的会上屏」对齐：没翻页、抬起点仍在键内，
                    // 且该键在当前符号页确实有值 —— 分组页不满 26 个时余下是空槽（键面空白），
                    // `symbolValueOf` 对它们返回 null、`onLetterPressed` 直接 return，
                    // 少这一个判据就会「响一声却什么都不上屏」。见 ACTION_DOWN 的说明。
                    if (layer == LAYER_SYMBOL && symbolKeyHasContent(c)) KeyFeedback.fire(TapSound.G_SYMBOL)
                    onLetterPressed(c)
                }
                g.consumed = false
                pressedKeyPointers = (pressedKeyPointers - 1).coerceAtLeast(0)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressUppercase(g)
                keyViews[c]?.setPressedVisual(false)
                g.consumed = false
                // 取消是一个手势整体作废：所有指针都不在了，计数直接归零
                pressedKeyPointers = 0
                return true
            }
        }
        return false
    }

    /**
     * 抬起点是否仍落在该键范围内（防相邻键误触）。
     *
     * 用 raw 坐标比对，与 DOWN 时记录的 [MotionEvent.getRawX] 同源。
     * 几何判定抽到文件级 [isInsideKeyBounds]（纯函数、可 JVM 单测）；
     * 这里只负责取视图坐标与 dp 换算。
     */
    private fun isInsideKey(key: View?, event: MotionEvent): Boolean {
        if (key == null) return true
        val loc = IntArray(2)
        key.getLocationOnScreen(loc)
        return isInsideKeyBounds(
            rawX = event.rawX,
            rawY = event.rawY,
            left = loc[0],
            top = loc[1],
            width = key.width,
            height = key.height,
            pad = dpFloat(KEY_HIT_PADDING_DP),
        )
    }

    private fun letterKeyId(c: Char): Int = when (c) {
        'q' -> R.id.key_q
        'w' -> R.id.key_w
        'e' -> R.id.key_e
        'r' -> R.id.key_r
        't' -> R.id.key_t
        'y' -> R.id.key_y
        'u' -> R.id.key_u
        'i' -> R.id.key_i
        'o' -> R.id.key_o
        'p' -> R.id.key_p
        'a' -> R.id.key_a
        's' -> R.id.key_s
        'd' -> R.id.key_d
        'f' -> R.id.key_f
        'g' -> R.id.key_g
        'h' -> R.id.key_h
        'j' -> R.id.key_j
        'k' -> R.id.key_k
        'l' -> R.id.key_l
        'z' -> R.id.key_z
        'x' -> R.id.key_x
        'c' -> R.id.key_c
        'v' -> R.id.key_v
        'b' -> R.id.key_b
        'n' -> R.id.key_n
        'm' -> R.id.key_m
        else -> 0
    }

    /**
     * 切层（符号 / 数字）时收起挡住键区的面板。
     *
     * 两层的键都在字母区里，而剪贴板面板显示时 `viewLetters` 整体是 GONE：不收面板就会出现
     * 「切了层却看不到键、候选栏的红色「返回」也被顶替」的无出口状态。
     */
    private fun hidePanelForLayerSwitch() {
        if (clipboardActive) hideClipboardPanel()
        // 图库面板同理：它也把字母区整个盖住，切层不收起就是「切了层仍看不到键」
        if (galleryActive) hideGalleryPanel()
        // 方向面板同样挂在字母区里（`viewLetters` 的子视图全部 GONE 后才 addView 进来），
        // 而符号/数字层的键也在字母区：不收面板就会出现「切了层却看不到键」——
        // 面板还盖在上面吃触摸，候选栏又被符号分组标签顶替，红色「返回」根本没被创建，
        // 用户没有退出口（`showDirectionPanel` 里已对剪贴板面板做了对称处理）。
        if (directionPanelVisible) hideDirectionPanel()
    }

    private fun bindFunctionKeys() {
        btnSymbol.setOnClickListener {
            // 密码模式内不做层切换：进符号层会让候选栏的数字条被符号分组标签顶掉
            // （`refreshCandidateBar` 的符号层分支在前，见 BUG.md L-105），模式前提
            // 「26 键 + 数字条」就破了。与中英切换同一条口径：点「退出」返回后再切。
            // 反例（曾考虑）是让数字条优先 —— 那会顶掉符号分组标签，而分组标签正是符号层的
            // 分组切换入口，等于用新缺口换旧缺口。
            if (passwordPad) {
                Diagnostics.i(TAG, "符号层: 密码模式内无效（点「退出」返回后再切）")
                return@setOnClickListener
            }
            // 反馈排在有效性判定**之后**：无效分支什么都不做，响了就是把「无效」报成「成功」
            // （密码模式里连点中英 / 符号层入口，用户会以为切过去了）
            KeyFeedback.fire(TapSound.G_FUNC)
            layer = if (layer == LAYER_SYMBOL) LAYER_LETTER else LAYER_SYMBOL
            // 进符号层前提交未上屏的拼音（L-1444）：与切中英 / 切数字层同口径，
            // 避免打字中途点符号把已打拼音静默丢弃。
            if (layer == LAYER_SYMBOL) {
                commitComposing()
                // 剪贴板面板打开时字母区是 GONE：符号键区被面板盖住，而候选栏上的红色
                // 「返回」也被符号分组标签顶替 —— 用户既点不到符号键、也没有退出口，
                // 只能再点一次「符号」回头。与方向面板同一条互斥规则
                // （showDirectionPanel 里已有对称处理）。
                hidePanelForLayerSwitch()
            }
            refreshKeyLabels()
            // 符号层<->字母层切换：候选栏始终回到对应状态（进入显示分组 / 退出恢复正常）
            refreshCandidateBar()
            Diagnostics.i(TAG, "符号层: ${layer == LAYER_SYMBOL}")
        }
        btnDigit.setOnClickListener {
            KeyFeedback.fire(TapSound.G_FUNC)
            // 密码模式里这个键是「退出」：点它回到进入前的状态（语言 / 层 / 大写一起复原）
            if (passwordPad) {
                exitPasswordPad()
                return@setOnClickListener
            }
            layer = if (layer == LAYER_DIGIT) LAYER_LETTER else LAYER_DIGIT
            if (layer == LAYER_DIGIT) {
                commitComposing()
            }
            // 数字键同样在字母区里，面板打开时一并收起（否则切了层却什么都看不到）
            hidePanelForLayerSwitch()
            refreshKeyLabels()
            refreshCandidateBar()
            Diagnostics.i(TAG, "数字层: ${layer == LAYER_DIGIT}")
        }
        // 长按「数字」：密码模式（数字与 26 字母同屏）。已在模式里时长按不做事 ——
        // 这个键此时是「退出」，退出只认点击（长按返回 true 会把点击一并吃掉，避免误触退出）。
        btnDigit.setOnLongClickListener {
            if (passwordPad) {
                Diagnostics.i(TAG, "密码模式: 已在该模式，长按无操作（点「退出」返回）")
            } else {
                // 长按不会触发短按的 click ⇒ 那份反馈也不会发，这里在有效分支里补一次（与短按同组）
                KeyFeedback.fire(TapSound.G_FUNC)
                enterPasswordPad()
            }
            true
        }
        btnLang.setOnClickListener {
            // 密码模式强制英文小写：此刻切中文会变成「数字条 + 拼音候选」并存，先退出再谈切换
            if (passwordPad) {
                Diagnostics.i(TAG, "中英切换: 密码模式内无效（点「退出」返回后再切）")
                return@setOnClickListener
            }
            // 大写键激活：强制锁定大写英文，任何中英切换无效
            if (capsMode) {
                Diagnostics.i(TAG, "中英切换: 大写锁定激活，切换无效")
                return@setOnClickListener
            }
            KeyFeedback.fire(TapSound.G_FUNC)
            englishMode = !englishMode
            if (englishMode) {
                // 切英文时清掉未上屏的拼音
                commitComposing()
            }
            // 两个方向都要清预测态：英文态期间没人清过它，留着的话切回中文后
            // 第一次选预测词会拿上一次上屏的词去学词频（`onPredictionSelected` 的 fullWord）。
            // 与 btnShift / btnSymbol 的清理口径保持一致。
            lastPredictions = emptyList()
            lastCommittedWord = ""
            lastCommittedPinyin = ""
            refreshKeyLabels()
            Diagnostics.i(TAG, "中英切换: ${if (englishMode) "英文" else "中文"}")
        }
        btnShift.setOnClickListener {
            // 符号层键面全是符号，没有大小写概念：大写键在此层无效
            if (layer == LAYER_SYMBOL) {
                Diagnostics.i(TAG, "符号层: 大写键无操作")
                return@setOnClickListener
            }
            KeyFeedback.fire(TapSound.G_FUNC)
            if (prefs.capsOneShot) {
                // 大写只生效一次：再点一次全关；每次开启都从「一次性」起步（上屏一个大写即回落）
                if (capsMode) {
                    capsMode = false
                    capsOneShotActive = false
                } else {
                    capsMode = true
                    capsOneShotActive = true
                }
            } else {
                capsMode = !capsMode
                capsOneShotActive = false
            }
            // 大写锁定切换的是「字母直通」模式，与切中英文同理：
            // 不清残留拼音的话，切回小写后按退格会先删这些看不见的拼音，
            // 而用户想删的是刚打出来的大写字母。
            if (composing.isNotEmpty()) {
                commitComposing()
            }
            if (lastPredictions.isNotEmpty()) {
                lastPredictions = emptyList()
                refreshCandidateBar()
            }
            refreshKeyLabels()
            Diagnostics.i(TAG, "大写锁定: $capsMode")
        }
        btnSpace.setOnClickListener {
            KeyFeedback.fire(TapSound.G_CONFIRM)
            onSpacePressed()
        }
        btnBackspace.setOnTouchListener { view, event ->
            val consumed = handleBackspaceTouch(event)
            // 无障碍：抬手时补 performClick，退格键只有「点击 / 长按连删」，
            // 没有滑动手势，所以 ACTION_UP 必定对应一次真实操作结束。
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            consumed
        }
        // 退格是 XML 键、不能覆写方法，用 delegate 提供无障碍激活：
        // ACTION_CLICK（TalkBack 双击）→ 删一个，与触摸链路（DOWN 删除 + 长按连删）互斥。
        // 不挂 OnClickListener：它会被触摸路径的 performClick 一并触发，一次触摸变成删两个。
        btnBackspace.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
                info.isClickable = true
                // 用 AccessibilityAction 重载：addAction(Int) 自 API 21 起已弃用（编译会告警）
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                    deleteOne()
                    // 辅助服务路径不经过触摸监听：与触摸路径同组补一次反馈，否则同键两套体验
                    KeyFeedback.fire(TapSound.G_ERASE)
                    return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        // 搜索模式：这三个键必须只作用于搜索框，否则回车会把原始拼音串或宿主动作
        // （输入框声明的是「发送」时就直接把消息发出去）落到宿主，逗号句号把全角标点写进
        // 用户正在编辑的正文里。搜索态下回车等价于面板自己的「退出搜索」按钮，不碰宿主。
        btnEnter.setOnClickListener {
            KeyFeedback.fire(TapSound.G_CONFIRM)
            if (isPanelSearch()) {
                hideSearchPanel()
                return@setOnClickListener
            }
            listener?.onEnter()
        }
        // 逗号/句号：默认英文模式上 ASCII，中文模式上全角；用户可在外观页自定义成任意单字符
        // ⚠ 搜索态必须留在 if 分支里、**不得**先 `commitComposing()`：[commitComposing] 在搜索态
        // 走 `clearComposingState()`，会连用户正在打的搜索词一起清掉（L-1443）。
        // 口径对齐固定数字行（同一处分支写法），不是对齐数字层 —— 后者是**无条件**调用，
        // 靠 `commitComposing()` 内部早退兜住，形态不同不可照抄。
        btnComma.setOnClickListener {
            KeyFeedback.fire(TapSound.G_SYMBOL)
            val text = if (englishMode) prefs.punctCommaEn else prefs.punctCommaCn
            if (isPanelSearch()) {
                searchPanel?.appendSearch(text)
            } else {
                // 标点是即时上屏：不先把拼音落定，标点就插到拼音前面
                // （实测：打 bi → 按「。」→ 空格取首候选，正文「。比」，L-1443）
                commitComposing()
                listener?.onCommitText(text)
            }
        }
        btnPeriod.setOnClickListener {
            KeyFeedback.fire(TapSound.G_SYMBOL)
            val text = if (englishMode) prefs.punctPeriodEn else prefs.punctPeriodCn
            if (isPanelSearch()) {
                searchPanel?.appendSearch(text)
            } else {
                commitComposing()
                listener?.onCommitText(text)
            }
        }
    }

    // ── 对外控制 ──

    /** 当前是否英文模式（供 IME 每次聚焦时同步，避免覆盖用户手动切换） */
    fun isEnglishMode(): Boolean = englishMode

    /**
     * 会话边界复位是否为**空操作**（[configure] 的另一半职责的判据）。
     *
     * [configure] 除了重套外观，还顺手复位会话内临时态：残留拼音与预测、方向面板、剪贴板面板、
     * 图库面板、动作排、密码模式。首弹刚建好的视图这几项本来就空，跳过 configure 不改变任何状态；
     * 只要有一项不是空，跳过就会把它带进下一个输入框 —— 剪贴板面板最严重
     * （BUG.md L-110：新输入框里点一下就粘进上一个框的历史内容），图库面板同型（插进上一次会话的图）。
     * 所以「跳过 configure」必须与本题同时成立。
     *
     * ⚠ 本判据必须与 [configure] 的复位清单**逐项对应**：那边加一样、这边漏一样，就是
     * BUG.md L-1531（图库面板与动作排曾同时漏在这里）。守卫
     * `首弹不得把同一套外观再套一遍` 按 `configure` 里的 `if (X) hideY()` 做闭集对拍。
     * 语音键面录音态（[cancelVoiceHold]）不受那条闭集覆盖：它由 `this.` 直写字段，形态不是
     * `if (X) hideY()` —— 漏判就等于「跳过 configure ⇒ 残留的录音态小字跨会话照旧显示」，
     * 所以单独收进来。
     */
    internal fun isSessionPristine(): Boolean =
        composing.isEmpty() && lastPredictions.isEmpty() && phraseChain.isEmpty() && !directionPanelVisible &&
            !clipboardActive && !galleryActive && !actionPanelExpanded &&
            !passwordPad && !isPanelSearch() && !voiceHoldActive && !voiceHoldCancelArmed

    /** 大写锁定态（重建重放用；字段 private，不能直接读） */
    fun capsModeForReplay(): Boolean = capsMode

    /** 当前层：字母 / 符号 / 数字（重建重放用） */
    fun layerForReplay(): Int = layer

    /**
     * 重放「用户手选的视图态」（新建视图后调用）：英文态 / 大写锁定 / 符号层。
     *
     * 三者都是 private 字段、且**不写 Prefs**（中英切换只翻 `englishMode`，见 [btnLang] 的点击回调）。
     * 而 `recreateKeyboardView()`（换肤 / 符号分组顺序变更）与框架自己的
     * `onCreateInputView()`（窗口 / 配置变更）都会换掉整个视图 ⇒ 新视图三者为初值。
     * 不重放的后果：定时换肤到点（如 19:00）时键盘正显示且用户在英文态，键面会**静默变回中文**
     * （后续按键出拼音候选）；大写锁定与符号层同样丢失，用户得重新切一遍。
     * `configure` 明说 layer / capsMode 是用户显式手选的状态、不清 —— 重建路径必须与之一致。
     */
    /** 配置变更重建视图前暂存的未上屏拼音快照（含 T9 锁定音节与方案，L-1446） */
    data class ComposingReplay(
        val text: String,
        val t9Locked: List<String>,
        val scheme: ShuangpinScheme,
    )

    /** 读取当前可重放的未上屏拼音串（配置变更重建视图时恢复用，L-1446） */
    fun composingForReplay(): ComposingReplay = if (isPanelSearch() || passwordPad) {
        ComposingReplay("", emptyList(), scheme)
    } else {
        ComposingReplay(composing.toString(), t9LockedSyllables.toList(), scheme)
    }

    /** 恢复配置变更重建视图前暂存的未上屏拼音串（L-1446） */
    fun replayComposing(saved: ComposingReplay) {
        if (saved.text.isEmpty() || saved.scheme != scheme || passwordPad || englishMode || layer != LAYER_LETTER) return
        composing.clear()
        composing.append(saved.text)
        t9LockedSyllables.clear()
        if (isT9Mode) {
            t9LockedSyllables.addAll(saved.t9Locked)
        }
        refreshCandidateBar()
    }

    fun replayViewState(english: Boolean, caps: Boolean, layer: Int) {
        englishMode = english
        capsMode = caps
        this.layer = layer
        refreshKeyLabels()
        refreshCandidateBar()
        invalidate()
    }

    /**
     * 设置「敏感输入框」标记：为 true 时不再把用户选过的候选写进用户词频。
     *
     * 密码框 / 声明 NO_SUGGESTIONS 的框里敲进去的东西属于凭据片段，学进
     * `user_freq.txt` 会变成长期明文，且在之后的普通输入框里被优先推荐出来。
     */
    fun setSuppressLearning(suppress: Boolean) {
        suppressLearning = suppress
    }

    /**
     * 学习「显式选过」的候选（点候选 / 空格首候选 / 预测词）。
     *
     * 敏感输入框直接跳过：输入行为与候选展示都不变，只是不落词频。
     */
    private fun learnChoice(word: String) {
        if (suppressLearning) return
        val pinyin = PinyinEngine.truePinyinOf(word).orEmpty()
        lastCommittedPinyin = pinyin
        // 选择台账：只追加「词 + 读音」，一行一次（与词频表分开，互不覆盖）。
        // 词按**简体**归一键（与 UserFrequency.rememberChoice 同口径）：繁体模式下同一词不会繁简两份计数
        SelectionLedger.record(PinyinEngine.toSimplified(word), pinyin)
        PinyinEngine.rememberChoice(word)
    }

    /** 设置输入方案（全拼 / 八种双拼）与初始中英文状态 */
    fun configure(scheme: ShuangpinScheme, english: Boolean) {
        // 分段计时（只在 debug 构建里真跑，见 PerfSpan）：本方法是「换输入框」这条路径上
        // 唯一的整树重套点，逐段数字是「L-1518 该不该修」的判据来源
        val perf = PerfSpan.start("configure")
        this.scheme = scheme
        englishMode = english
        // 方案切换时清掉残留的拼音与预测
        composing.clear()
        chineseSingleQuoteLeft = true
        chineseDoubleQuoteLeft = true
        t9LockedSyllables.clear()
        t9KeySpanByCandidate = emptyMap()
        t9PinyinByCandidate = emptyMap()
        lastT9DisplayPinyin = ""
        lastPredictions = emptyList()
        clearPhraseChain()   // 换输入框：连选链不得跨框残留
        // 会话边界：方向面板是「视图内临时态」——视图实例跨输入框复用，不复位就会让新输入框
        // 以展开态弹出（字母区被面板接管，用户看到的是「键盘变身」而不是正常键区）。
        // **必须走 hideDirectionPanel()**：它负责恢复字母三行、清掉 stale 面板并把
        // onSelectionModeChanged(false) 回传给 IME；裸置标志会让字母区永久失活（无触摸）。
        // 与 IME 侧每会话清掉的拖选口径一致（见 BUG.md L-29）。layer / capsMode 是用户显式手选的
        // 状态，不在这里清（那是可见的行为变化，另行拍板）。
        if (directionPanelVisible) hideDirectionPanel()
        // 剪贴板面板同属「视图内临时态」，且比方向面板更敏感（BUG.md L-110）：不复位就会让
        // 新输入框以「面板」弹出 —— 字母区被历史条目接管，误点一下就把上一个输入框的
        // 历史内容粘进来（隐私面）。搜索面板在 IME 侧同一处被明确收掉，这条原先漏了。
        // 必须走 hideClipboardPanel()：它负责恢复字母区布局（restoreLettersLayout）并把状态回传
        // IME；裸置 `clipboardActive = false` 会让字母区停在面板的 2 行高度上（键盘变形）。
        if (clipboardActive) hideClipboardPanel()
        // 密码模式同属「视图内临时态」：跨输入框必须退出，否则新输入框会以「英文小写 + 数字条」
        // 弹出（键盘变身）。语言**不**按记忆复原 —— 上面 `englishMode = english` 是 IME 按本输入框
        // 给出的值，拿上一个输入框的语言覆盖它才是错的；层与大写仍按用户手选状态复原。
        if (passwordPad) exitPasswordPad(restoreLanguage = false)
        // 图库面板与动作排是同族的视图内临时态（BUG.md L-1531）：图库面板把字母区
        // 整个盖住、动作排顶掉候选栏那排功能按钮。此前这两样只靠 IME 侧的 `onFinishInputView` 收，
        // 而该方法不保证派发（见 `JinnIme.onWindowHidden` 的 KDoc）⇒ 跨输入框残留时，新框里点一下
        // 就把上一次会话的图插进正文（图库）或把一次 AI 动作打到新框的正文上（动作排）。
        // 两者都走各自的收起入口：`hideGalleryPanel` 负责恢复字母区布局与「图库」键文案，只翻标志
        // 会把字母区留在面板的隐藏态。
        if (galleryActive) hideGalleryPanel()
        resetActionPanel()
        // 语音键面录音态同属「视图内临时态」：视图实例跨输入框复用，若上一段录音被系统收走手势
        // 而没走到 UP，新框仍要把键面复位成输入类型（小字不再承载语音语义）
        cancelVoiceHold()
        // 外观参数在这里一起重套：IME 每次输入框聚焦都会调用本方法（onStartInputView），
        // 所以在「键盘外观」页（KeyAppearanceActivity，设置页入口按钮的文案见
        // SettingsActivity.TEXT_KEY_APPEARANCE_ENTRY）改完圆角/间隙/透明度，收起键盘再弹出即生效，不必重启进程。
        // 键盘正显示时不走这里，外观页松手会直接调 [refreshAppearance]（见 JinnIme.onKeyAppearanceChanged）。
        // 顺序固定：① 同步皮肤（换皮肤时复位各「面」缓存）→ ② 定面透明度（用皮肤色重建各面）
        // → ③ 逐键下发皮肤视觉（依赖 ② 算出的面 alpha）→ ④ 套圆角/间隙。
        // ④ 会重建 shift/删除键背景，放在 ② 之后可命中其 alpha 缓存，不重复构建。
        syncKeyboardSkin()
        perf?.mark("皮肤")
        applyKeyTransparency()
        perf?.mark("透明度")
        applySkinToKeys()
        perf?.mark("键皮肤")
        // 必须先于 refreshKeyLabels，后者会重建 shift 键背景，用的是本次刷新的圆角值。
        applyKeyAppearance()
        perf?.mark("外观")
        refreshKeyLabels()
        perf?.mark("键面")
        refreshCandidateBar()
        perf?.mark("候选")
        perf?.dump("scheme=${scheme.shortName} english=$english")
    }

    /**
     * 键盘外观页松手后即时重套外观（透明度 / 圆角 / 间隙）。
     *
     * 与 [configure] 的区别：只重套外观，不动拼音串与候选 / 预测，
     * 改外观不该把用户正在打的字吞掉（configure 会清 composing 与预测）。
     */
    fun refreshAppearance() {
        // 外观变了（字号 / 字距 / 主题色）⇒ 候选必须重建，否则指纹命中会留下旧字距与旧颜色（L-796）
        resetCandidateRender()
        // 展开排数缓存同样作废：行高与拼音条高都是**当前字号**的函数（[expandedRowsFor] 每帧按
        // 现读的字号重算网格），而排数缓存在一次展开会话内固定。展开中把字号调大而不作废缓存 ⇒
        // 排数仍是旧值、网格比栏高还高 ⇒ [CandidateRows.expandedBarHeightPx] 按
        // [CandidateRows.MAX_COVERED_KEY_ROWS] 夹顶，**末排被栏底裁掉**（默认档余量仅 17px，
        // 候选字号超过 31.4sp 即裁；真机 36sp 复现）。
        expandedRowsCached = 0
        syncKeyboardSkin()
        applyKeyTransparency()
        applySkinToKeys()
        applyKeyAppearance()
        // 键面字形也要跟（「26 键常显大写」开关在现场切换；圆角 / 间隙刷新后 shift 键背景也走这里重建）
        refreshKeyLabels()
        // 候选栏里「已构建」的面（6 个功能按钮 / 符号分组标签 / 候选词容器）读的是构建时刻的
        // alpha，不重建就保持旧值，拖滑杆松手后会「只生效一半」（实测：候选栏底已透、
        // 6 个按钮仍是旧档）。
        // 无条件重建，方向面板展开态也一样：面板是运行时 addView 进字母区（`viewLetters` 的子视图），
        // 候选栏重建全链路都不碰 `viewLetters` ⇒ 不存在「重建会把它收回默认布局」的机制
        // （那句注释曾让这里漏刷，结果「面板展开时换肤 = 半屏旧配色」，BUG.md 第 15 批 M3）。
        refreshCandidateBar()
        if (directionPanelVisible) {
            // 面板里那 9 个键要就地重刷：它们的「面」是构建期按当时的皮肤色 + alpha 生成的
            // RippleDrawable，`applyKeyTransparency` 扫不到，不重刷就会出现「改完皮肤 / 拖完
            // 透明度，面板里还是上一套配色，收起再展开才自愈」（与 2026-09-23 修中心键激活态同源）。
            directionPanel?.let { applySkinToDirectionPanel(it) }
            // 行高也按当前键高重算（BUG.md L-1290）：展开期间键高也可能变（后台配置导入、
            // 外观页松手），字母行已经按新高度排好、面板仍是构建时的旧行高 ⇒ 收起面板时
            // 键盘高度会突跳。构建那条路径只覆盖「展开之前就已改好」的情形
            directionPanel?.let { applyDirectionRowHeights(it) }
        }
        applyT9ColumnWidths()
    }

    /**
     * 方向面板的每行键高：3 行均分字母区总高（每行再扣掉 2dp × 2 的行内边距）。
     *
     * 抽成函数是因为**展开期间**也要能按新键高重算（[applyDirectionRowHeights]，BUG.md L-1290）——
     * 原先这条算式只写在构建处，改键高时面板停在旧行高。
     */
    private fun directionRowHeightPx(): Int {
        // 4 行均分字母区总高（LETTER_ROW_COUNT 行 × letterRowPx()），切进/切出方向面板总高不变。
        // 悬浮拉伸改了 letterRowPx()，这里同源跟随。
        val totalPx = letterRowPx() * LETTER_ROW_COUNT
        val rowPx = totalPx / DIRECTION_PANEL_ROWS
        return (rowPx - dp(2) * 2).coerceAtLeast(1)
    }

    /** 按当前键高重排方向面板各键（BUG.md L-1290）：展开期间改键高时与字母行保持一致 */
    private fun applyDirectionRowHeights(panel: ViewGroup) {
        val rowH = directionRowHeightPx()
        for (i in 0 until panel.childCount) {
            val row = panel.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until row.childCount) {
                val key = row.getChildAt(j) ?: continue
                val lp = key.layoutParams as? LinearLayout.LayoutParams ?: continue
                if (lp.height == rowH) continue
                lp.height = rowH
                key.layoutParams = lp
            }
        }
    }

    // ── 26 键区统一外观（按键圆角 / 按键间隙） ──

    /**
     * 按设置页参数套用 26 键区（3 行 28 键：10 + 9 + 大写/7 字母/删除）的统一外观。
     *
     * 这 28 个键是一条连续的键区，但绘制路径分成两类，必须在这里对齐：
     *  - 26 个字母键：[PinyinKey] 自绘圆角矩形 → 把圆角与内缩值推给它们
     *  - 大写键 / 删除键：XML 里的 ImageButton，背景由 drawable 决定 → 动态生成
     *    同圆角的背景，并把内缩等效成四周外边距
     *
     * 参数定义域与换算见 [KeyAppearance]；本方法不校验取值，[Prefs] 读取时已钳位。
     */
    private fun applyKeyAppearance() {
        val p = prefs
        val density = resources.displayMetrics.density
        // 数字行显隐按最新开关 / 层 / 密码态落位（设置页刚改过就要跟着变）：它与三行字母同在
        // 字母区里，从「套外观」这条唯一漏斗下发，避免另开一条只被部分路径调用的口子。
        syncNumberRow()
        keyCornerPx = p.keyCornerDp * density
        // 内缩 = 间隙的一半：相邻两键各缩一半，合起来正好是用户设置的间隙
        keyInsetPx = p.keyGapDp * density / 2f
        for (key in keyViews.values) key.setKeyAppearance(keyCornerPx, keyInsetPx)
        keySemicolon.setKeyAppearance(keyCornerPx, keyInsetPx)
        // 数字行与字母键同一组圆角 / 内缩（同一行宽、同一列数，任何一处取值不同都会让整行错位）
        for (key in numberRowKeys) key.setKeyAppearance(keyCornerPx, keyInsetPx)
        refreshShiftBackground()
        refreshBackspaceBackground()
        applyKeyInsets(btnShift)
        applyKeyInsets(btnBackspace)
        applyLetterRowHeight(p.keyHeightDp, density)
        applyBottomRowHeight(p.bottomHeightDp, density)
        applyBottomInset(p.bottomInsetDp, density)
        applyBottomShift(p.bottomShiftDp, density)
        styleNineKeyPads()
        val desc = "圆角=${KeyAppearance.formatDp(p.keyCornerDp)} 间隙=${KeyAppearance.formatDp(p.keyGapDp)}" +
            " 键高=${KeyAppearance.formatDp(p.keyHeightDp)} 底栏=${KeyAppearance.formatDp(p.bottomHeightDp)}"
        if (desc != lastAppearanceDesc) {
            lastAppearanceDesc = desc
            Diagnostics.i(TAG, "键盘外观: $desc")
        }
    }

    /**
     * 字母区的行高（键盘外观页的「键高」拖动条，定义域见 [KeyAppearance]）。
     *
     * 改的是**行容器**的 LayoutParams，而不是逐个键：键自己都是 `match_parent`，行高定全行，
     * 26 键区（10 + 9 + 9 = 28 键）自然同高。数字行（`1`~`0`）是同一个容器里的第 0 行，
     * 一并按同一值落高 —— 需求是「三行字母向上长成四行」，键高必须同源。
     *
     * 两个必须守住的点：
     *  - **跳过方向面板**：它是运行时 `addView` 进字母区的（带 [DIRECTION_PANEL_TAG]），出现时各字母行已经 GONE；
     *    把它当字母行改高度，九宫格与字母区就会各占一个高度。
     *  - 面板高度跟着字母区走：剪贴板 / 图库面板取字母区实高 + 底排实高，打开时连底排一起收起，
     *    键盘总高不变；面板高度另有可用高夹取（[panelHeightPx]），键高拉满也不会把面板顶出可视区。
     */
    private fun applyLetterRowHeight(keyHeightDp: Float, density: Float) {
        val px = letterRowHeightOverridePx ?: (keyHeightDp * density).roundToInt()
        var rows = 0
        for (i in 0 until viewLetters.childCount) {
            val row = viewLetters.getChildAt(i) ?: continue
            if (row.tag == DIRECTION_PANEL_TAG) continue
            row.layoutParams = (row.layoutParams ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                px,
            )).apply { height = px }
            rows++
        }
        // 不足预期行数说明布局被改坏了：记一条 W，别静默（否则用户拖动滑杆「没反应」时无从查起）。
        // 预期值随开关走：开着数字行就该是 4 行（字母三行 + 数字行），关着是 3 行。
        val expected = LETTER_ROW_COUNT + if (prefs.numberRowEnabled) 1 else 0
        if (rows < expected) {
            Diagnostics.w(TAG, "键高: 只找到 $rows 行键区（预期 $expected）")
        }
    }

    /** 底栏（符号 / 数字 / 空格 / 回车行）高度，悬浮拉伸态保持锁定的拉伸高度避免裁剪 */
    private fun applyBottomRowHeight(bottomHeightDp: Float, density: Float) {
        val row = bottomRowView() ?: return
        val px = bottomRowHeightOverridePx ?: (bottomHeightDp * density).roundToInt().coerceAtLeast(1)
        row.layoutParams = (row.layoutParams ?: LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            px,
        )).apply { height = px }
    }

    /** 增高鞋垫（面板最底部空白垫高行）：悬浮模式或 0dp 时设为 GONE 不显示不绘制 */
    private fun applyBottomInset(bottomInsetDp: Float, density: Float) {
        if (floatingMode || bottomInsetDp <= 0f) {
            if (bottomSpacer.visibility != View.GONE) bottomSpacer.visibility = View.GONE
            return
        }
        val px = (bottomInsetDp * density).roundToInt().coerceAtLeast(1)
        if (bottomSpacer.layoutParams?.height != px) {
            bottomSpacer.layoutParams = (bottomSpacer.layoutParams ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                px,
            )).apply { height = px }
        }
        if (bottomSpacer.visibility != View.VISIBLE) bottomSpacer.visibility = View.VISIBLE
    }

    /** 底栏右移：左侧增加留白，其余按钮随 weight 比例自然缩小并按剩余宽比例缩放字号与图标内边距；悬浮模式不生效 */
    private fun applyBottomShift(bottomShiftDp: Float, density: Float) {
        val row = bottomRowView() ?: return
        if (floatingMode || bottomShiftDp <= 0f) {
            if (row.paddingStart != bottomRowBasePadStart ||
                row.paddingTop != bottomRowBasePadTop ||
                row.paddingEnd != bottomRowBasePadEnd ||
                row.paddingBottom != bottomRowBasePadBottom
            ) {
                row.setPaddingRelative(
                    bottomRowBasePadStart,
                    bottomRowBasePadTop,
                    bottomRowBasePadEnd,
                    bottomRowBasePadBottom,
                )
            }
            if (lastBottomShiftFactor != 1f) {
                lastBottomShiftFactor = 1f
                refreshBottomRowTextScale()
            }
            return
        }
        val rowWidth = row.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val requestedPx = (bottomShiftDp * density).roundToInt().coerceAtLeast(0)
        val shiftPx = KeyAppearance.effectiveBottomShiftPx(requestedPx, rowWidth)
        val targetStart = bottomRowBasePadStart + shiftPx
        if (row.paddingStart != targetStart ||
            row.paddingTop != bottomRowBasePadTop ||
            row.paddingEnd != bottomRowBasePadEnd ||
            row.paddingBottom != bottomRowBasePadBottom
        ) {
            row.setPaddingRelative(
                targetStart,
                bottomRowBasePadTop,
                bottomRowBasePadEnd,
                bottomRowBasePadBottom,
            )
        }
        val innerWidth = (rowWidth - bottomRowBasePadStart - bottomRowBasePadEnd).coerceAtLeast(1)
        val factor = KeyAppearance.bottomShiftWidthFactor(shiftPx, innerWidth)
        if (factor != lastBottomShiftFactor) {
            lastBottomShiftFactor = factor
            refreshBottomRowTextScale()
        }
    }

    /**
     * 半透明键盘：把用户设置的透明度套到键盘与内嵌面板的各层「面」（定义域见 [KeyTransparency]）。
     *
     *  - 背板类（键盘底色 kb_bg、面板底 app_bg）：面上没有文字，走 plate 档，可以做得最透；
     *  - 内容面类（条目卡 card_bg、搜索框底 surface_hi）：带文字/内容，走 surface 档；
     *  - 候选栏底**固定**走 surface 档；空白铺底时与功能按钮同色（见 [updateCandidateBarBackground]）；
     *  - 键面与面板里的按钮同上走 surface 档（键面走 [PinyinKey.setFaceAlpha]，面板按钮走各自
     *    面板的 `applySurfaceAlpha`，它们的背景是 drawable，颜色识别扫不到）；
     *  - 文字一律不变：这里只给「面」的颜色套 alpha（[KeyTransparency.withAlpha]），本功能的
     *    绘制路径不使用整键 `View.setAlpha`，那会把文字一起淡掉
     *    （例外：符号层禁用态的大写键用整键 alpha 置灰，属与透明度无关的既有视觉，见 [refreshKeyLabels]）。
     *
     * 0%（默认）时两档 alpha 都是 1f，与历史观感逐像素一致。
     */
    private fun applyKeyTransparency() {
        val percent = prefs.keyTransparencyPercent
        keyFaceAlpha = KeyTransparency.surfaceAlpha(percent)
        val plateAlpha = KeyTransparency.plateAlpha(percent)

        // 联合早退（MEM-26）：档位与皮肤都没变就不必整树重扫 —— 下面这一段是 alphaFaces 递归 +
        // 逐键 setFaceAlpha + 三个功能键背景重建 + 三个面板重建（整树/整批动作），而本方法被
        // configure / refreshAppearance 高频调用（改圆角、字距、字号、键高都走它们）。
        // 判据必须带 skin.id：只比档位时「仅换肤」会早退，而底色已被 applySkin 改过
        // （键面/面板 alpha 不刷新 = 静默外观错误）。
        val appearanceKey = KeyTransparency.appearanceKey(percent, skin.id)
        if (appearanceKey == lastTransparencyKey) return

        // 背板只铺一层：[keyboardRoot] 必须是 XML 根（见 init 的说明，attachToRoot=true 时 inflate
        // 返回的是 this）。两层同 alpha 叠加会令背板等效不透明度翻倍（80% → 等效 36%），屏幕最底那条
        // 没有按键覆盖的背板带最明显（实测 85,86,90 = 0.2×237 + 0.8×47，单层应只有 47）。
        keyboardRoot.setBackgroundColor(
            KeyTransparency.withAlpha(skinToken(skin.plate, R.color.kb_bg), plateAlpha)
        )
        updateCandidateBarBackground()
        // 兜底：本视图树（含剪贴板 / 搜索面板）里所有「纯色面」统一按档位套 alpha，
        // 面可能有多份（XML 根 / 各层容器 / 面板底 / 条目卡 / 搜索框），逐个引用容易漏；
        // 旧版只认「RGB == kb_bg」一种色，导致两个面板整块实心（与透明键盘形成割裂）。
        // 皮肤会改背板/键面的色值：皮肤色一并并入识别色集，否则这些面匹配不到、透明度对它们失效。
        alphaFaces(
            this,
            // 候选栏色（skin.candidateBar）**不并入**背板集：它固定走内容面档，由
            // updateCandidateBarBackground 专管；并进背板集会被统一压到 plate 档
            // （100% 时文字直接叠在宿主内容上），且其颜色缓存会因此不再更新。
            // （空白铺底的栏色 = 功能按钮色，本就在 surfaceRgb 集内 ⇒ 被压到同一档即预期。）
            plateRgb = faceRgb(
                context.getColor(R.color.kb_bg), context.getColor(R.color.app_bg),
                skin.plate,
            ),
            surfaceRgb = faceRgb(
                context.getColor(R.color.card_bg), context.getColor(R.color.surface_hi),
                skin.functionFill,
            ),
            plateAlpha = plateAlpha,
            surfaceAlpha = keyFaceAlpha,
        )
        for (key in keyViews.values) key.setFaceAlpha(keyFaceAlpha)
        keySemicolon.setFaceAlpha(keyFaceAlpha)
        // 数字行：与字母键同一档面透明度（文字不淡，只淡面）
        for (key in numberRowKeys) key.setFaceAlpha(keyFaceAlpha)
        // 功能键面：shift/删除键走既有动态背景（alpha 已并进其构建缓存），其余七个重建一次
        refreshShiftBackground()
        refreshBackspaceBackground()
        rebuildFunctionKeyBackgrounds()
        // 面板里的「键面」按钮（key_bg 是 drawable，颜色识别扫不到）：交给面板按当前档重建
        clipboardPanel?.applySurfaceAlpha(keyFaceAlpha)
        searchPanel?.applySurfaceAlpha(keyFaceAlpha)
        galleryPanel?.applySurfaceAlpha(keyFaceAlpha)

        // 诊断（排查「透明度不生效」）：只在档位真正变化时打印一次并做树扫描，
        // 原实现每次弹键盘都打日志、并 postDelayed 扫一遍全树（500ms 后），纯属刷屏与白扫。
        val desc = KeyTransparency.formatPercent(percent)
        if (desc != lastTransparencyDesc) {
            lastTransparencyDesc = desc
            val kbBg = context.getColor(R.color.kb_bg)
            val rootBg = (keyboardRoot.background as? android.graphics.drawable.ColorDrawable)?.color
            Diagnostics.i(
                TAG,
                "键盘透明度: $desc plate=$plateAlpha surface=$keyFaceAlpha " +
                    "kbBg=${String.format(java.util.Locale.US, "#%08X", kbBg)} " +
                    "rootBg=${rootBg?.let { String.format(java.util.Locale.US, "#%08X", it) }}",
            )
            // 布局完成后再诊断（否则尺寸全是 0）；任务提成字段，detach 时能撤掉（见 [onDetachedFromWindow]）
            postDelayed(backgroundsLogTask, 500L)
        }
        // 扫描完成才记身份键：中途抛异常时下次仍会重扫（宁可多扫一遍，不能留下没扫过的状态）
        lastTransparencyKey = appearanceKey
    }

    /**
     * ① 同步键盘皮肤并在皮肤变化时复位各「面」的构建缓存。
     *
     * 必须在 [applyKeyTransparency] **之前**调用：功能键 / 大写键 / 删除键 / 候选栏底的背景
     * 都是带缓存的（参数不变就跳过重建），缓存判据只含 alpha 与圆角，不含皮肤；
     * 皮肤换色时先复位缓存，随后的 [applyKeyTransparency] 才会用新皮肤色重建它们。
     */
    private fun syncKeyboardSkin() {
        // 换肤同样要让候选重建（颜色 token 变了）（L-796）
        resetCandidateRender()
        // 档位取本视图的色板快照（[ThemeManager.paletteIsDark]），不取此刻的决策：视图的
        // `R.color.*` 是创建时刻定死的（JinnIme.onCreateInputView 用 themedContext 建视图），
        // 而换主题的重建可能被延后（有未上屏输入 / 剪贴板面板打开，见 JinnIme.applyThemeIfNeeded）。
        // 那一刻若按现算决策换皮肤，令牌皮肤会拿着旧档色板画（暗档的原黑被画成白键面）。
        // 按快照取则「皮肤 ↔ 色板」永远同档，真正的换肤发生在重建之后（视图连同新色板一起新建）。
        val s = ThemeManager.keyboardSkin(prefs, ThemeManager.paletteIsDark(context))
        if (s.id == skin.id) return
        val from = skin.id
        skin = s
        functionBgAlpha = Float.NaN
        shiftBgAlpha = Float.NaN
        backspaceBgAlpha = Float.NaN
        candidateBarColor = 0
        // 面板（剪贴板历史 / 搜索）与键盘同属一层皮肤：一并换色。必须在这里（早于
        // applyKeyTransparency）下发，面板的纯色面才会被本次的透明度套档扫到。
        clipboardPanel?.applySkin(s)
        searchPanel?.applySkin(s)
        galleryPanel?.applySkin(s)
        Diagnostics.i(TAG, "键盘皮肤: $from -> ${s.id}（${s.label}）")
    }

    /**
     * ③ 把皮肤视觉逐键下发（必须在 [applyKeyTransparency] **之后**：最终色 = 皮肤基色 × 面不透明度）。
     *
     * 默认皮肤下发 null，键面回到历史路径（`R.color.kb_key` + [PinyinKey.setFaceAlpha]），
     * 与半透明键盘的既有实测观感逐像素一致。
     */
    private fun applySkinToKeys() {
        // 皮肤与面不透明度都没变 ⇒ 每个键拿到的视觉与上次逐像素一致，整段跳过。
        // 实测本段 1.2~2.6ms/次（真机分段计时），是换框 configure 的第二大项；
        // 而 configure 每次聚焦都会调用，绝大多数时候这两项根本没变。
        // 判据必须**同时**含 skin.id 与 keyFaceAlpha：只比其中一个时，「仅换肤」或「仅改透明度」
        // 会早退，键面停在旧色（与 applyKeyTransparency 的联合早退同一条口径）。
        val token = skin.id + "|" + keyFaceAlpha
        if (token == skinKeysBuiltToken) return
        skinKeysBuiltToken = token
        // 26 键按字母序取索引：彩虹皮肤按序取色相，而 keyViews 是 HashMap，遍历顺序不稳定
        val ordered = ('a'..'z').mapNotNull { keyViews[it] }
        if (skin.isToken) {
            // 令牌皮肤（原黑 / 原白）：键面走 R.color 令牌路径，功能键文字 / 图标回落到主题令牌。
            // 色板由 [syncKeyboardSkin] 按本视图的色板快照选档（见那里的说明），
            // 因此这里读本视图的 context 取到的令牌必定与皮肤同档。
            for (k in ordered) k.applySkin(null)
            keySemicolon.applySkin(null)
            // 数字行同走令牌路径（null = 回落到 R.color 的键面 / 字色）
            for (k in numberRowKeys) k.applySkin(null)
        } else {
            val density = resources.displayMetrics.density
            val face = context.getColor(R.color.kb_key)
            val pressed = context.getColor(R.color.kb_key_pressed)
            val glyph = context.getColor(R.color.kb_key_text)
            val hintDefault = KeyTransparency.withAlpha(glyph, 160f / 255f)
            val hintRed = context.getColor(R.color.kb_key_hint_red)
            for ((i, k) in ordered.withIndex()) {
                k.applySkin(
                    KeyboardSkins.visualFor(
                        skin, i, keyFaceAlpha, density, face, pressed, glyph, hintDefault, hintRed,
                    )
                )
            }
            // 分号键（搜狗 / 微软 / 紫光的 ing）不参与彩虹色序，取起始色相
            keySemicolon.applySkin(
                KeyboardSkins.visualFor(
                    skin, -1, keyFaceAlpha, density, face, pressed, glyph, hintDefault, hintRed,
                )
            )
            // 数字行按序取色相 `i = 0..9`（不是 26 起的续接）：彩虹色相是 `色相 + i × 360/26`，
            // 26 步正好绕满一圈 ⇒ `i = 26..35` 与 `i = 0..9` 算出的是同一组颜色，
            // 这只是「换一种写法」而不是另一种观感。真正要保证的是：换肤时这 10 个键必须一起变，
            // 漏掉就成半屏旧配色。
            for ((i, k) in numberRowKeys.withIndex()) {
                k.applySkin(
                    KeyboardSkins.visualFor(
                        skin, i, keyFaceAlpha, density, face, pressed, glyph, hintDefault, hintRed,
                    )
                )
            }
        }
        applySkinToTexts()
        styleNineKeyPads()
    }

    /**
     * 把皮肤的「功能键文字 / 图标色」套到键盘内的静态控件上。
     *
     * 功能键的「面」由皮肤接管（见 [applyKeyTransparency]），文字与图标必须同源：
     * 亮白主题下 `text_primary` 是深色，压在皮肤的深色功能键上会撞色（实测：
     * 磨砂 / 极光皮肤下空格、回车、大写、删除、候选栏按钮文字不可读）。
     *
     * 默认皮肤的两个覆盖为 null ⇒ 回落到 `text_primary` / `text_secondary`，与历史一致。
     * 动态构建的部分（候选词 / 预测词 / 符号分组标签 / 候选项 / 候选栏按钮 / 方向键）
     * 在各 render / build 方法里读同一组皮肤色，见 [KeyboardSkins.functionGlyph]。
     */
    private fun applySkinToTexts() {
        val glyph = skinToken(skin.functionGlyph, R.color.text_primary)
        val hint = skinToken(skin.functionHint, R.color.text_secondary)
        // 空格键：主文字「空格」+ 顶部输入类型小字
        (btnSpace as? ViewGroup)?.let { space ->
            (space.getChildAt(0) as? TextView)?.setTextColor(hint)
            (space.getChildAt(1) as? TextView)?.setTextColor(glyph)
        }
        btnSpaceHint.setTextColor(hint)
        // 候选栏里的拼音回显与「✕ 清空候选」：候选栏底已随皮肤变深 / 变浅，这两处必须同源
        // （2026-09-23 发现的遗漏：二者在布局里写死 text_secondary，深色皮肤下几乎看不见）
        viewCandidatePinyin.setTextColor(hint)
        btnClearCandidates.setTextColor(hint)
        // 图标键：回车 / 删除（布局里是 ImageButton，字段声明为 View，故用 as?）；
        // 大写键单独处理 —— 锁定态底色会换成强调色，图标色需随之切换（见 [refreshShiftTint]）
        for (v in listOf(btnEnter, btnBackspace)) {
            (v as? ImageButton)?.imageTintList = ColorStateList.valueOf(glyph)
        }
        refreshShiftTint()
        // 底部次级功能键（符号 / 数字 / 逗号 / 句号 / 中英）：面随皮肤变深 / 变浅（见
        // rebuildFunctionKeyBackgrounds），文字必须同源，否则默认的深色字会落在皮肤的深色面上
        for (v in listOf(btnSymbol, btnDigit, btnComma, btnPeriod, btnLang)) {
            (v as? TextView)?.setTextColor(glyph)
        }
        // 密码模式下「数字」键已变成「退出」：换肤路径也要保持提示红，
        // 否则定时换肤 / 手动换肤会把唯一的出口刷回普通色（上面那行是统一刷 glyph 的）。
        // （符号层 / 数字层的红色「返回」不在这里处理：它带 ForegroundColorSpan 随文本走，
        //   span 优先于 base color，换肤后仍是提示红 —— 见 [backLabel]。）
        if (passwordPad) btnDigit.setTextColor(skinToken(skin.hintRed, R.color.kb_key_hint_red))
        // 中英键的高亮行是 SpannableString 里的 ForegroundColorSpan（不是 base color）：上面只换了
        // base color，换肤后必须重建 span，否则高亮行仍是上一套皮肤的强调色（见 buildLangLabel）
        btnLang.text = buildLangLabel()
        // 方向按钮：未激活态用皮肤主文字色；激活态用皮肤的红色提示色（见 refreshDirectionButton）
        refreshDirectionButton()
    }

    /**
     * 大写键图标色：普通态用皮肤主文字色；大写锁定态底是皮肤的强调色（各皮肤从深蓝到浅银都有），
     * 图标改用由强调色亮度推出的对比色 —— 否则浅色 accent 上的近白图标几乎看不见
     * （2026-09-23 钛金约 1.5:1、极光约 2.3:1）。
     */
    private fun refreshShiftTint() {
        val tint = if (capsMode) {
            KeyboardSkins.accentOnColor(skinToken(skin.accent, R.color.accent))
        } else {
            skinToken(skin.functionGlyph, R.color.text_primary)
        }
        btnShift.imageTintList = ColorStateList.valueOf(tint)
    }

    /**
     * 皮肤色令牌：皮肤未覆盖（null）时回退到 `R.color` 令牌色。
     *
     * 默认皮肤与「未覆盖项」都走这个回退，保证皮肤机制不改变历史配色。
     * 面板（剪贴板 / 搜索）复用文件级的 [skinColor]。
     */
    private fun skinToken(override: Int?, tokenRes: Int): Int = skinColor(context, override, tokenRes)

    /** 组装「面」的 RGB 识别色集（默认令牌 + 可选皮肤覆盖色，null 项跳过），供 [alphaFaces] 匹配用 */
    private fun faceRgb(vararg colors: Int?): IntArray {
        val out = LinkedHashSet<Int>()
        for (c in colors) c?.let { out += it }
        return out.toIntArray()
    }

    /**
     * 候选栏底色：两态都走内容面档（[keyFaceAlpha]），并**按态选色** ——
     * 空白铺底用**功能按钮色**（`skin.functionFill`），有内容时用候选栏色（`skin.candidateBar`）。
     *
     * 为什么要按态选色：空白铺底（功能面板 / 符号层 / 搜索态）栏内只有按钮，栏若用自己的色，
     * 就会在按钮四周（含上下、间隙）留出一圈异色底；半透明下这圈还会因两档透出量不同而更显形
     * （原先空白态走 plate 档 = 80%、按钮走 surface 档 = 92%），在浅色页面上看起来像
     * 「候选栏比按钮高出一截」（2026-10-02 现象：只在设置主页这类浅底页面可见，
     * 深色页 / 会压掉它的 App 里看不见）。**同色 + 同档**后按钮与栏连成一块，那一圈消失；
     * 按钮本身仍靠自己的描边（`functionStroke`）分辨。
     *
     * 有内容时（拼音串 / 候选 / 预测）：候选词没有自己的面，直接叠在栏底上 ⇒ 用候选栏色，
     * 清晰度由 surface 档的可读性下限保证（[KeyTransparency.MIN_SURFACE_ALPHA]）。
     *
     * 带缓存：**颜色**没变就不重设，避免每次按键都白重绘一次候选栏；
     * 判据不读 Prefs，本函数挂在按键热路径上。
     */
    private fun updateCandidateBarBackground() {
        val hasContent = composing.isNotEmpty() || lastCandidates.isNotEmpty() || lastPredictions.isNotEmpty()
        val base = if (hasContent) {
            skinToken(skin.candidateBar, R.color.kb_candidate_bg)
        } else {
            skinToken(skin.functionFill, R.color.key_bg)
        }
        val color = KeyTransparency.withAlpha(base, keyFaceAlpha)
        if (color == candidateBarColor) return
        candidateBarColor = color
        candidateBar.setBackgroundColor(color)
    }

    /**
     * 把 [v] 及其整棵子树里所有「纯色面」按档位套 alpha：
     *  - RGB ∈ [plateRgb]（背板类：无文字）→ [plateAlpha]；
     *  - RGB ∈ [surfaceRgb]（内容面类：带文字/内容）→ [surfaceAlpha]。
     *
     * 其余背景（drawable / 渐变 / ripple）不动，它们要么自带纹理，要么在别处按档重建
     * （键面走 [PinyinKey.setFaceAlpha]、面板按钮走各自面板的 `applySurfaceAlpha`）。
     */
    private fun alphaFaces(
        v: View,
        plateRgb: IntArray,
        surfaceRgb: IntArray,
        plateAlpha: Float,
        surfaceAlpha: Float,
    ) {
        val c = (v.background as? android.graphics.drawable.ColorDrawable)?.color
        if (c != null) {
            val rgb = c and 0x00FFFFFF
            val target = when {
                plateRgb.any { (it and 0x00FFFFFF) == rgb } -> plateAlpha
                surfaceRgb.any { (it and 0x00FFFFFF) == rgb } -> surfaceAlpha
                else -> -1f
            }
            if (target >= 0f) v.setBackgroundColor(KeyTransparency.withAlpha(c, target))
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                alphaFaces(v.getChildAt(i), plateRgb, surfaceRgb, plateAlpha, surfaceAlpha)
            }
        }
    }

    /**
     * 诊断（布局后调用）：找出屏幕上实际在铺底的视图，屏幕下半部、可见、有面积、
     * 背景是实心色的，全部列出来并标出 alpha 与「RGB 是否等于 kb_bg」。
     * 用途：透明度不生效时，一眼看出是哪一份视图在不透明地画。
     */
    private fun logBackgrounds() {
        val kbBg = context.getColor(R.color.kb_bg)
        val sb = StringBuilder()
        fun walk(v: View, depth: Int) {
            if (depth > 9 || sb.length > 700) return
            val c = (v.background as? android.graphics.drawable.ColorDrawable)?.color
            if (c != null && v.visibility == View.VISIBLE && v.width > 0 && v.height > 40) {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                if (loc[1] > 1000) {
                    sb.append(' ').append(v.javaClass.simpleName)
                    if (v.id != View.NO_ID) {
                        sb.append('#').append(runCatching { resources.getResourceEntryName(v.id) }.getOrDefault("?"))
                    }
                    sb.append("=#").append(String.format(java.util.Locale.US, "%08X", c))
                        .append("(a=").append((c ushr 24) and 0xFF)
                        .append(" kbBgRgb=").append(c and 0x00FFFFFF == kbBg and 0x00FFFFFF)
                        .append(' ').append(v.width).append('x').append(v.height)
                        .append('@').append(loc[1]).append(')')
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(rootView ?: this, 0)
        Diagnostics.i(TAG, "铺底诊断:$sb")
    }

    /**
     * 重建底部功能行（符号 / 数字 / 逗号 / 空格 / 句号 / 中英 / 回车）的背景。
     *
     * 这几个键的背景来自 XML（`key_bg.xml` / `btn_aurora_secondary.xml`），XML 里的颜色无法
     * 动态带 alpha，所以在运行时按同款几何重建：圆角与描边宽度与 XML 保持一致
     * （改 XML 时必须同步 [KEY_BG_CORNER_DP] / [BUTTON_CORNER_DP] / [BUTTON_STROKE_DP]），
     * 只把填充色与描边色换成带 alpha 的版本；水波纹颜色沿用原配色。
     *
     * 带缓存：透明度没变就不重建，避免每次弹键盘都分配 Drawable。
     */
    private fun rebuildFunctionKeyBackgrounds() {
        if (functionBgAlpha == keyFaceAlpha) return
        functionBgAlpha = keyFaceAlpha
        val keyFill = KeyTransparency.withAlpha(skinToken(skin.functionFill, R.color.key_bg), keyFaceAlpha)
        btnSpace.background = buildKeyBackground(keyFill, dpFloat(KEY_BG_CORNER_DP))
        btnEnter.background = buildKeyBackground(keyFill, dpFloat(KEY_BG_CORNER_DP))
        // 次级功能键（符号 / 数字 / 逗号 / 句号 / 中英）的「面」：默认皮肤回落 btn_secondary_bg
        // （历史观感），其余皮肤用功能面色 —— 磨砂等深色皮肤下若仍是白底，与周围深色键面形成刺眼对比
        val fill = KeyTransparency.withAlpha(
            skinToken(skin.functionFill, R.color.btn_secondary_bg),
            keyFaceAlpha,
        )
        // 描边按原 alpha **比例缩放**（不是替换）：磨砂 / 石墨等皮肤的 functionStroke 自带 alpha
        // （0x33 / 0x1F…），替换语义会在默认档把它们抹成实色硬边（BUG.md 第 15 批 M1）。
        val stroke = KeyTransparency.scaleAlpha(skinToken(skin.functionStroke, R.color.card_stroke), keyFaceAlpha)
        for (v in listOf<View>(btnSymbol, btnDigit, btnComma, btnPeriod, btnLang)) {
            v.background = buildButtonBackground(fill, stroke)
        }
    }

    /**
     * 重建大写键背景：普通深色 / 大写锁定强调色二态，圆角跟设置页参数走。
     *
     * 原先直接引用 key_bg.xml / key_bg_active.xml（后者随后续改造失去引用已删除），圆角固定 10dp，与字母键自绘的
     * 圆角对不上（同一行两种圆角），故改为运行时按同一参数生成。
     *
     * 带缓存：本方法由 [refreshKeyLabels] 间接调用（切层、翻符号页、切大小写都会走到），
     * 参数没变就不重建，避免无谓的 Drawable 分配。
     */
    private fun refreshShiftBackground() {
        if (shiftBgCornerPx == keyCornerPx && shiftBgCaps == capsMode && shiftBgAlpha == keyFaceAlpha) return
        shiftBgCornerPx = keyCornerPx
        shiftBgCaps = capsMode
        shiftBgAlpha = keyFaceAlpha
        btnShift.background = buildKeyBackground(
            KeyTransparency.withAlpha(
                if (capsMode) skinToken(skin.accent, R.color.accent)
                else skinToken(skin.functionFill, R.color.key_bg),
                keyFaceAlpha,
            )
        )
        // 底色在锁定态换成了强调色，图标色必须同步切换（普通态回皮肤主文字色）
        refreshShiftTint()
    }

    /** 重建删除键背景（无二态，始终深色）。同样带缓存，参数没变不重建 */
    private fun refreshBackspaceBackground() {
        if (backspaceBgCornerPx == keyCornerPx && backspaceBgAlpha == keyFaceAlpha) return
        backspaceBgCornerPx = keyCornerPx
        backspaceBgAlpha = keyFaceAlpha
        btnBackspace.background = buildKeyBackground(
            KeyTransparency.withAlpha(skinToken(skin.functionFill, R.color.key_bg), keyFaceAlpha)
        )
    }

    /**
     * 生成与 key_bg.xml 同款（实心圆角 + 水波纹按压反馈）但圆角可调的按键背景。
     *
     * mask 必须单独再造一个不透明的同圆角矩形：RippleDrawable 按 mask 的 alpha
     * 裁剪波纹，拿一个无色 Drawable 当 mask 会把波纹整个裁掉（按压就没有反馈了）。
     */
    private fun buildKeyBackground(fillColor: Int, cornerPx: Float = keyCornerPx): Drawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = cornerPx
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = cornerPx
        }
        return RippleDrawable(
            ColorStateList.valueOf(rippleColor(fillColor, R.color.key_ripple)), content, mask,
        )
    }

    /**
     * 涟漪色：默认皮肤走令牌（随主题明暗），其余皮肤按 [fillColor] 的明暗推导 ——
     * 亮面用 10% 黑、暗面用 30% 白（与两套主题令牌同值）。
     *
     * 皮肤只覆盖面色与文字，涟漪若继续读令牌，「亮白主题 + 深色皮肤」会给深键面压 10% 黑
     * （几乎看不见按压反馈）、「暗黑主题 + 浅色皮肤」则在浅键面上泛白，与皮肤观感割裂
     * （2026-09-23 唯一可见的不搭配）。
     */
    private fun rippleColor(fillColor: Int, fallbackRes: Int): Int =
        if (skin.isToken) context.getColor(fallbackRes) else KeyboardSkins.rippleOn(fillColor)

    /**
     * 生成与 `btn_aurora_secondary.xml` 同款（实心 + 1dp 描边 + 水波纹）的按钮背景。
     * 几何与 XML 对齐（圆角 [BUTTON_CORNER_DP] / 描边 [BUTTON_STROKE_DP]），颜色由调用方带 alpha 传入。
     */
    private fun buildButtonBackground(fillColor: Int, strokeColor: Int): Drawable {
        val corner = dpFloat(BUTTON_CORNER_DP)
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = corner
            setStroke(dpFloat(BUTTON_STROKE_DP).toInt().coerceAtLeast(1), strokeColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = corner
        }
        return RippleDrawable(
            ColorStateList.valueOf(rippleColor(fillColor, R.color.ripple_on_surface)), content, mask,
        )
    }

    /**
     * 候选栏 / 面板里仍以 XML 静态背景（`key_bg.xml`；`key_bg_active.xml` 随后续改造失去引用已删除）
     * 构建的按钮：按同款几何在运行时重建，只把填充色换成带「面不透明度」的版本，
     * 否则这些控件会一直是不透明的，把整条候选栏/面板压成实心（透明度拉满也看不出变化）。
     *
     * [cornerDp] 与 XML 对齐：`key_bg` 为 10dp（`key_bg_active` 同值，已删除）；符号分组标签用 0（纯矩形，
     * 原先由 `key_bg_rect.xml` 提供，随本次静态背景统一改造后该 drawable 已删除）。
     */
    private fun xmlKeyBackground(cornerDp: Float = KEY_BG_CORNER_DP, useAccent: Boolean = false): Drawable =
        buildKeyBackground(
            KeyTransparency.withAlpha(
                skinToken(
                    if (useAccent) skin.accent else skin.functionFill,
                    if (useAccent) R.color.accent else R.color.key_bg,
                ),
                keyFaceAlpha,
            ),
            dpFloat(cornerDp),
        )

    /**
     * 把字母键的「四边内缩」等效成 ImageButton 的外边距。
     *
     * 字母键的内缩画在自己的 canvas 里，普通 View 只能改外边距。不跟着改的话，
     * 大写键/删除键会贴满单元格，比字母键高一圈、左右也多出一截，一眼就错位。
     */
    private fun applyKeyInsets(view: View) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        val inset = keyInsetPx.roundToInt()
        if (lp.leftMargin == inset && lp.topMargin == inset &&
            lp.rightMargin == inset && lp.bottomMargin == inset
        ) {
            return
        }
        lp.setMargins(inset, inset, inset, inset)
        view.layoutParams = lp
    }

    /** 中文输入时是否还有未上屏内容 */
    fun hasComposing(): Boolean = composing.isNotEmpty()

    // ── 硬件键盘接管（JinnIme.onKeyDown 委托；不经过键面手势与触摸反馈） ──

    /**
     * 硬件字母：与点按字母键同一套路由（搜索 / 符号层 / 英文 / 大写 / 拼音串）。
     *
     * [shifted] 只影响英文模式（临时大写）；中文模式必须把小写形态送进拼音串 ——
     * 大写字母进 [composing] 会让全拼 / 双拼的整串匹配直接失效。
     */
    internal fun onHardwareLetter(c: Char, shifted: Boolean = false) {
        val lower = c.lowercaseChar()
        if (lower !in 'a'..'z') {
            onLetterPressed(c)
            return
        }
        // 物理键盘按下字母 = 要打字母：界面停在符号 / 数字层时先回字母层（与点「符号」「数字」退出同口径），
        // 否则同一个 'a' 会被符号层映射成标点，用户看到的与打出的对不上
        ensureHardwareLetterLayer()
        onLetterPressed(if (englishMode && shifted) lower.uppercaseChar() else lower)
    }

    /** 物理键盘回到字母层（硬件字母 / 标点共用；已在字母层或密码模式不动） */
    private fun ensureHardwareLetterLayer() {
        if (layer != LAYER_LETTER && !passwordPad) {
            layer = LAYER_LETTER
            hidePanelForLayerSwitch()
            refreshKeyLabels()
            refreshCandidateBar()
        }
    }

    /**
     * 硬件标点：按标准 108 键位输出中文 / 英文标点（[PhysicalKeyMap.punctuationOf]）。
     *
     * 中文模式先上屏首候选（与软键盘数字层先 `commitComposing` 同口径），再输出标点；
     * 引号左右交替，[configure] 时复位。非标点键返回 false 交还后续分支。
     */
    internal fun onHardwarePunctuation(keyCode: Int, shifted: Boolean): Boolean {
        val ch = PhysicalKeyMap.punctuationOf(
            keyCode = keyCode,
            shifted = shifted,
            english = englishMode,
            singleQuoteLeft = chineseSingleQuoteLeft,
            doubleQuoteLeft = chineseDoubleQuoteLeft,
        ) ?: return false
        if (!englishMode) {
            when (ch) {
                '‘', '’' -> chineseSingleQuoteLeft = !chineseSingleQuoteLeft
                '“', '”' -> chineseDoubleQuoteLeft = !chineseDoubleQuoteLeft
            }
        }
        ensureHardwareLetterLayer()
        commitHardwareText(ch.toString())
        return true
    }

    /**
     * 硬件直出文本（Shift 数字/符号、小键盘数字与运算符）：英文/数字半角原样上屏。
     *
     * 中文模式先提交首候选再追加，避免半角数字插到未上屏拼音前面；搜索面板走搜索词。
     */
    internal fun onHardwareText(text: String) {
        commitHardwareText(text)
    }

    private fun commitHardwareText(text: String) {
        if (isPanelSearch()) {
            searchPanel?.appendSearch(text)
            return
        }
        if (composing.isNotEmpty()) commitComposing()
        listener?.onCommitText(text)
    }

    /** 硬件退格：与点按退格同一条删除链路（拼音串 → 预测态 → 宿主删除） */
    internal fun onHardwareBackspace() = deleteOne()

    /** 硬件空格：与点按空格同一套首候选 / 空格语义 */
    internal fun onHardwareSpace() = onSpacePressed()

    /** 硬件回车：交给 IME 的 performEnter（拼音串按原始按键上屏） */
    internal fun onHardwareEnter() = listener?.onEnter()

    /**
     * 数字键选「当前可见」候选：1..9 对应屏上第 1..9 个，0 是第 10 个。
     *
     * 与渲染同源取 [renderedItems]，起点按 [visibleCandidateStart] 的滚动位算 —— 按过
     * `-` / `=` 翻过一屏后，1 仍然是新一屏最左边那条，而不是全表的第 1 条。
     * 只在字母层、有候选的输入态生效：符号层 / 数字层 / 密码条 / 剪贴板搜索面板 /
     * 无候选（含空输入且无预测）返回 false，让数字按普通字符交还宿主。
     * 候选不足（例如只有 6 个候选却按 0）算已消费：输入过程中数字是热键，不往正文漏数字。
     */
    internal fun pickVisibleCandidate(n: Int): Boolean {
        if (n !in 1..10) return false
        if (passwordPad || isPanelSearch() || layer != LAYER_LETTER) return false
        val inputEmpty = composing.isEmpty()
        val items = renderedItems(inputEmpty)
        if (items.isEmpty()) return false
        val text = items.getOrNull(visibleCandidateStart() + n - 1) ?: return true
        if (inputEmpty) onPredictionSelected(text) else onCandidateSelected(text)
        return true
    }

    /**
     * 屏幕左缘正在显示的第一条候选（0 基）。
     *
     * 收起态 / 展开态同口径：容器每个子项是一列（单行档一列一条、双行档一列两条、展开档
     * 一列 `rows` 条），数「起点已经滑出左边」的条目数：只被左缘切掉半截的那一列也算滑出，
     * 屏上编号从第一条完整列开始，与眼睛看到的第一条一致。
     */
    private fun visibleCandidateStart(): Int {
        val scrollX = candidateScroll.scrollX
        var start = 0
        for ((column, count) in candidateColumns()) {
            if (column.left < scrollX) start += count else break
        }
        return start
    }

    /**
     * 候选容器里的列：单行档是候选本身，双行档是「上排 + 下排」的列容器，
     * 展开档是 `rows` 条一列。返回 (列视图, 列内候选条数)，跳过 0 宽占位。
     */
    private fun candidateColumns(): List<Pair<View, Int>> {
        val columns = ArrayList<Pair<View, Int>>(viewCandidateList.childCount)
        for (i in 0 until viewCandidateList.childCount) {
            val child = viewCandidateList.getChildAt(i)
            val group = child as? ViewGroup
            val count = when {
                child is TextView -> 1
                group != null -> (0 until group.childCount).count { group.getChildAt(it) is TextView }
                else -> 0
            }
            if (count > 0) columns.add(child to count)
        }
        return columns
    }

    /**
     * 硬件翻页键（`-` 左 / `=` 右，PageUp / PageDown 同义）：候选栏整屏翻一页。
     *
     * 未展开时横向翻一屏；展开态（3/4 排）纵向翻一屏。翻到末尾时先把下一批候选
     * 渲染出来（分页渲染首屏只铺 [INITIAL_RENDERED_CANDIDATES] 条）再滚过去，
     * 保证「按一次就换一屏」，而不是先空按一次触发追加。
     *
     * @return false = 当前没有候选可翻 / 视图尚未测量，键交还宿主
     */
    internal fun pageVisibleCandidates(direction: Int): Boolean {
        if (direction == 0) return false
        if (passwordPad || isPanelSearch() || layer != LAYER_LETTER) return false
        val inputEmpty = composing.isEmpty()
        if (renderedItems(inputEmpty).isEmpty()) return false
        return if (candidatesExpanded) pageExpandedCandidates(direction) else pageHorizontalCandidates(direction)
    }

    private fun pageHorizontalCandidates(direction: Int): Boolean {
        val scroll = candidateScroll
        val page = scroll.width
        if (page <= 0) return false
        val from = scroll.scrollX
        if (direction > 0 && from + page > maxCandidateScrollX()) {
            // 当前屏已经是最后一批：先把下一批候选渲染出来，布局完再翻
            val before = viewCandidateList.childCount
            renderNextCandidateBatch()
            if (viewCandidateList.childCount == before) return true
            scroll.post { pageHorizontalCandidates(1) }
            return true
        }
        val target = (from + direction * page).coerceIn(0, maxCandidateScrollX())
        if (target == from) return true
        scroll.scrollTo(target, 0)
        // scrollTo 只改位置，内层 OverScroller 的残余惯性下一帧会把位置再拉走（同 resetScrollX 的口径）
        scroll.fling(0)
        return true
    }


    private fun pageExpandedCandidates(direction: Int): Boolean {
        val rows = candidateRowsScroll
        val viewport = rows.height
        if (viewport <= 0) return false
        val maxBefore = maxCandidateScrollY()
        val next = rows.scrollY + direction * viewport
        if (direction > 0 && next > maxBefore) {
            renderNextCandidateBatch()
            rows.post {
                rows.scrollTo(0, (rows.scrollY + viewport).coerceAtMost(maxCandidateScrollY()))
                rows.fling(0)
            }
            return true
        }
        rows.scrollTo(0, next.coerceIn(0, maxBefore))
        rows.fling(0)
        return true
    }

    /** 未展开态横向可滚动上限（与 [maybeAppendMoreCandidates] 的触底判据同式） */
    private fun maxCandidateScrollX(): Int = maxOf(
        0,
        viewCandidateList.width - candidateScroll.width +
            candidateScroll.paddingLeft + candidateScroll.paddingRight,
    )

    /** 展开态纵向可滚动上限（内层按内容撑高，外层才是视口） */
    private fun maxCandidateScrollY(): Int = maxOf(0, candidateScroll.height - candidateRowsScroll.height)

    /**
     * 翻页专用：把候选渲染条数再加一批（不动 scrollX / scrollY）。
     *
     * 与 [maybeAppendMoreCandidates] 的增量追加不同，这里走整栏重建：翻页键是低频显式动作，
     * 重建代价可忽略，而两条路径共用同一条「不换候选源就不复位滚动位」的渲染规则。
     */
    private fun renderNextCandidateBatch() {
        val args = candidateRenderArgs ?: return
        if (candidateRenderLimit >= args.items.size) return
        candidateRenderLimit = minOf(args.items.size, candidateRenderLimit + RENDERED_CANDIDATES_STEP)
        candidateRenderKey = null
        refreshCandidateBar()
    }

    /** 剪贴板全文覆盖层是否打开（IME 返回键第一判） */
    fun closeClipboardFullText(): Boolean {
        val panel = clipboardPanel ?: return false
        if (!panel.isFullTextOpen()) return false
        panel.hideFullText()
        return true
    }

    /** 供 IME 调试/测试：获取某字母键的视图 */
    fun keyView(c: Char): PinyinKey? = keyViews[c]

    /** 供 IME 调试：返回功能键屏幕坐标 */
    fun getFunctionKeyPositions(): String {
        val sb = StringBuilder()
        for ((name, v) in listOf(
            "symbol" to btnSymbol, "digit" to btnDigit, "lang" to btnLang,
            "space" to btnSpace, "backspace" to btnBackspace, "enter" to btnEnter,
            "shift" to btnShift, "comma" to btnComma, "period" to btnPeriod,
        )) {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            sb.append("$name(${loc[0]},${loc[1]} ${v.width}x${v.height}) ")
        }
        return sb.toString()
    }

    /** 供 IME 调试：候选栏位置与候选数量 */
    fun getCandidateBarPosition(): String {
        val loc = IntArray(2)
        viewCandidateList.getLocationOnScreen(loc)
        return "候选栏(${loc[0]},${loc[1]} ${viewCandidateList.width}x${viewCandidateList.height}) 候选数=${viewCandidateList.childCount}"
    }

    /**
     * 是否有未上屏的内容（拼音串或预测词）。
     *
     * IME 换主题（含定时到点）与符号布局变更都会整块重建键盘视图：若有未上屏内容，
     * 重建等同于静默丢弃它们（宿主输入框毫无变化，用户却看到候选栏被清空），所以重建前必须先问这里。
     */
    val hasPendingInput: Boolean
        get() = composing.isNotEmpty() || lastPredictions.isNotEmpty()

    /**
     * 视图上是否有「不该被重建打断」的临时态（剪贴板面板 / 图库面板 / 顶部搜索面板 / 方向面板 / 密码模式）。
     *
     * 面板状态挂在视图上，重建会把它们直接关掉：用户正翻剪贴板历史时到点换肤，
     * 面板会毫无预告地消失（搜索态同）， 换肤延后判据因此要带上这一项。
     *
     * 方向面板同样要算：它也是视图内的临时状态，重建后会连同上一次的拖选一起消失，
     * 而 IME 侧的拖选 Anchor/Focus 直到下次弹键盘才复位 —— 两处状态会分裂一整个会话。
     *
     * 密码模式（`passwordPad`）同理，且更严重（BUG.md L-87）：它把键盘切成「英文小写 26 键 +
     * 数字条」，而复原三元组 `passwordPadRestore` 只存在**当前视图实例**上 —— 重建后新视图默认
     * 不在密码模式，且**回不去**（用户正输密码时键盘变回普通键盘，状态无从恢复）。
     * 定时换肤（`MODE_SCHEDULED` 的 `themeTick`）走的正是这条判据 ⇒ 漏掉它就会在打字期间静默退出。
     *
     * 不再把在途翻译算进来（2026-10-03，L-613）。原先把 `translateInFlight` 算进来，
     * 理由是「重建后视图字段恒为 false ⇒ 按钮渲染成**可点的「翻译」**、点击被在途闸门静默吞掉」——
     * 但那个理由已被视图重放消解：重放现在写在 `onCreateInputView()` 里（凡新建视图就重放，
     * 见 L-610），重建后按钮会正确显示「翻译中」。留着它的代价是用户可见的副作用：
     * 请求最长 330s，期间改主题 / 定时换肤到点 / 符号布局变更都会被**延后到会话结束**
     * —— 用户以为改主题没生效，最长要等 5 分钟。同一件事被防了两遍，其中一遍有害。
     */
    val hasActiveOverlay: Boolean
        get() = clipboardActive || galleryActive || isSearchPanelActive() || directionPanelVisible ||
            passwordPad

    /**
     * 是否有字母键正被按住（[pressedKeyPointers]）。
     *
     * 与 [hasActiveOverlay] 同类但**不是**视图内的临时状态：它只活在手指与触摸目标之间，
     * 重建后新树不知道有手指按着，旧树又收不到 UP ⇒ 这一次按键丢一个字符（BUG.md L-1442）。
     * 换肤判据因此要把它算进去，延后到下次弹出。
     */
    val hasPressedKey: Boolean
        get() = pressedKeyPointers > 0

    /**
     * 视图即将被换掉：让三个面板中止仍在跑的后台任务。
     *
     * 面板的任务靠各自的 `refreshToken` 判停，而令牌只在面板打开/收起时递增 —— 重建键盘视图
     * 不走这两个入口，不作废就会让旧面板把任务跑完、把结果 post 到已脱离视图树的列表上
     * （见 `BUG.md` L-17）。由 [JinnIme] 在重建前调用。
     */
    fun stopPanelBackgroundWork() {
        clipboardPanel?.stopBackgroundWork()
        searchPanel?.stopBackgroundWork()
        galleryPanel?.stopBackgroundWork()
    }

    /**
     * 提交当前拼音串的首候选（IME 收起键盘 / 切换中英文等场景调用）。
     *
     * 搜索模式只丢弃、不上屏：此时拼音串是搜索框的输入，宿主输入框不在用户的输入意图内。
     * 语言键（切英文时会调它）与 IME 收起都会走到这里，紧接着的 listener.onCommitText
     * 会把搜索词（或它的首候选）写进用户正在编辑的正文里。
     */
    fun commitComposing() {
        if (isPanelSearch()) {
            clearComposingState()
            return
        }
        if (composing.isNotEmpty()) {
            val candidates = lastCandidates
            if (candidates.isNotEmpty()) {
                listener?.onCommitText(candidates[0])
            } else if (!englishMode) {
                // 无候选（词库尚未就绪）：整串拼音就这么没了。原先只在 KEY_TRACE 下记一条 V 日志，
                // release 包里连痕迹都没有 ⇒ 「打的字消失」与「排障看到什么都没发生」两面都查不到
                // （BUG.md L-1448）。只记长度、不记原文：拼音串是用户输入，不该进可外发的日志。
                Diagnostics.w(TAG, "commitComposing: 无候选，丢弃拼音串（长度 ${composing.length}）")
            }
            composing.clear()
            t9LockedSyllables.clear()
            t9KeySpanByCandidate = emptyMap()
            t9PinyinByCandidate = emptyMap()
            lastT9DisplayPinyin = ""
            lastCandidates = emptyList()
            lastCommittedWord = ""
            lastCommittedPinyin = ""
            clearPhraseChain()
        }
        // 收起键盘时预测态不自动上屏，仅清空回到拼音态
        lastPredictions = emptyList()
        refreshCandidateBar()
    }

    /**
     * 取出当前拼音串的「原始按键序列」并清空输入状态（供回车键输出英文用）。
     *
     * 返回的是用户实际按下的那些键，绝不做双拼→全拼转换：
     * 全拼按 `but` 返回 `but`；双拼按 `budv` 返回 `budv`（不是转换后的 `budui`）。
     * 这正是「打了几个键就输出几个英文字母」的语义。
     *
     * 清空 `lastCandidates` / `lastPredictions`，避免下一轮输入出现陈旧候选。
     */
    fun takeRawComposing(): String {
        if (composing.isEmpty()) return ""
        val raw = if (isT9Mode && !englishMode) {
            lastT9DisplayPinyin.replace("'", "").ifEmpty { composing.toString() }
        } else {
            composing.toString()
        }
        composing.clear()
        t9LockedSyllables.clear()
        t9KeySpanByCandidate = emptyMap()
        t9PinyinByCandidate = emptyMap()
        lastT9DisplayPinyin = ""
        lastCandidates = emptyList()
        lastPredictions = emptyList()
        refreshCandidateBar()
        // 原始按键串是用户输入正文：走 V 级（默认只进 logcat 不落盘）
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "回车输出英文原文: $raw")
        return raw
    }

    // ── 按键处理 ──

    /** 是否处于顶部搜索模式（26 键输入需路由到搜索框，不 commit 宿主） */
    private fun isPanelSearch() = isSearchPanelActive()

    /**
     * 「大写只生效一次」的复位：一个大写字母上屏后立即回小写。
     *
     * 只在 [capsOneShotActive]（本次大写来自点一次大写键）时动手；持续锁定（开关关）下是空操作 ——
     * 否则会用「点一次只打一个大写」悄悄替掉用户选的历史行为。
     */
    private fun releaseCapsOneShot() {
        if (!capsOneShotActive) return
        capsOneShotActive = false
        capsMode = false
        refreshKeyLabels()
    }

    private fun onLetterPressed(c: Char) {
        // 搜索模式：符号/数字/英文/大写 → 直接追加到搜索词；中文进拼音，选词时路由
        if (isPanelSearch()) {
            when (layer) {
                LAYER_SYMBOL -> {
                    searchPanel?.appendSearch(symbolValueOf(c) ?: return)
                    return
                }
                LAYER_DIGIT -> {
                    searchPanel?.appendSearch(DIGIT_MAP[c] ?: return)
                    return
                }
                else -> Unit
            }
            if (englishMode) {
                searchPanel?.appendSearch(if (capsMode) c.uppercaseChar().toString() else c.toString())
                releaseCapsOneShot()
                return
            }
            if (capsMode) {
                searchPanel?.appendSearch(c.uppercaseChar().toString())
                releaseCapsOneShot()
                return
            }
            composing.append(c)
            refreshCandidateBar()
            return
        }
        // 符号层 / 数字层：直接上屏对应字符
        when (layer) {
            LAYER_SYMBOL -> {
                val symbol = symbolValueOf(c) ?: return
                listener?.onCommitText(symbol)
                return
            }

            LAYER_DIGIT -> {
                val digit = DIGIT_MAP[c] ?: return
                // 数字是**即时上屏**，而残留的拼音候选要等收起键盘才提交：不先确定拼音，
                // 数字就会插到它前面（实测：打拼音 → 切数字层点 1 → 收起键盘，正文是「1你」，
                // 与输入顺序相反）。与切中英同一条口径：结束拼音输入时先提交首候选。
                commitComposing()
                listener?.onCommitText(digit)
                return
            }

            else -> Unit
        }
        if (englishMode) {
            // 英文模式：按大写状态上屏
            listener?.onCommitText(if (capsMode) c.uppercaseChar().toString() else c.toString())
            releaseCapsOneShot()
            return
        }
        // 中文模式 + 大写锁定：直接上屏大写字母（等价于临时英文）
        if (capsMode) {
            listener?.onCommitText(c.uppercaseChar().toString())
            releaseCapsOneShot()
            return
        }
        // 中文模式：追加到拼音串并查候选
        composing.append(c)
        // 按键热路径唯一的一处计时：只在 debug 构建里真跑（release 下 start 返回 null，
        // 整段退化成一次空判断），用来给「按键后候选刷新」一个实测上界，见 PerfSpan
        val perf = PerfSpan.start("按键候选")
        refreshCandidateBar()
        perf?.dump("inputLen=${composing.length}")
        // 日志带上当前模式：排查时经常要先回答「这会儿到底是全拼还是双拼、哪一套」，
        // 光看 composing 判不出来（2026-09-18 连续三次在错误模式下做验证后才补上）。
        val modeTag = when {
            englishMode -> "英文"
            shuangpinMode -> "双拼·${scheme.shortName}"
            else -> "全拼"
        }
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "拼音输入[$modeTag]: ${composing}")
    }

    private fun onSpacePressed() {
        // 搜索模式：中文取首候选、英文追加空格，均路由到搜索词
        if (isPanelSearch()) {
            if (composing.isNotEmpty()) {
                if (lastCandidates.isNotEmpty()) {
                    searchPanel?.appendSearch(lastCandidates[0])
                    // 残码保留：只消费首候选的 Pinyin Span
                    consumePinyin(lastCandidates[0])
                } else {
                    composing.clear()
                }
                refreshCandidateBar()
            } else {
                searchPanel?.appendSearch(" ")
            }
            return
        }
        if (layer != LAYER_LETTER) {
            listener?.onCommitSpace()
            return
        }
        if (englishMode) {
            listener?.onCommitSpace()
            return
        }
        if (composing.isNotEmpty()) {
            // 有候选取第一个（只消费其 Pinyin Span，残码保留继续匹配），否则丢拼音上空格
            if (lastCandidates.isNotEmpty()) {
                val first = lastCandidates[0]
                if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "空格取首候选: \"$first\" (拼音=${composing})")
                // 自造词链与点选同源（BUG.md 功能总览：空格取首候选同样是明确选词）。
                // 必须在 consumePinyin 之前取全串与消耗量 —— 它会改写 composing。
                val t9MatchedKey = if (isT9Mode) t9PinyinByCandidate[first] else null
                val phraseFull = when {
                    shuangpinMode -> Shuangpin.toQuanpin(composing.toString(), scheme)
                    isT9Mode -> t9MatchedKey.orEmpty()
                    else -> composing.toString()
                }
                val phraseUse = if (isT9Mode) {
                    PinyinEngine.Consumption(phraseFull.length, 0)
                } else {
                    PinyinEngine.consumption(phraseFull, first)
                }
                learnChoice(first)                      // 空格取首候选同样是明确选择
                listener?.onCommitText(first)
                val fully = consumePinyin(first)
                if (fully) {
                    // 空格上屏同样触发智能预测（与点选候选一致）
                    lastCommittedWord = first
                    lastPredictions = if (predictionsEnabled()) PinyinEngine.predict(first) else emptyList()
                } else {
                    lastPredictions = emptyList()
                }
                trackPhrase(first, phraseFull, phraseUse, fully)
            } else {
                listener?.onCommitSpace()
                composing.clear()
                lastCommittedWord = ""
                lastCommittedPinyin = ""
                lastPredictions = emptyList()
            }
            refreshCandidateBar()
        } else if (lastPredictions.isNotEmpty() && predictionsEnabled()) {
            // 预测态：空格取第一个预测词（onPredictionSelected 内部会学习「完整词」）
            onPredictionSelected(lastPredictions[0])
        } else {
            listener?.onCommitSpace()
        }
    }

    /**
     * 删除键触摸：
     *  - 按下即删一个字符；按住超过 [backspaceRepeatDelayMs] 进入连续删除，松开停止
     *  - 按住期间滑出键面即停（[MotionEvent.ACTION_MOVE]，L-1438）
     *  - 「双击 + 长按」触发 [onTripleBackspace] 全部清空：
     *    连续两次短按（间隔 < [doubleTapWindowMs]）后，第三次按住超过 [longPressClearMs]。
     *    正常快速删除（点 3 下）第三次是短按即松，不会误触。
     */
    private fun handleBackspaceTouch(event: MotionEvent, target: View = btnBackspace): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                backspaceHeld = true
                activeBackspaceView?.takeIf { it !== target }?.isPressed = false
                activeBackspaceView = target
                backspacePressStart = monotonicMs()
                deleteOne()
                // 按下立即发声，**只有这一声**：按住不松手时连删循环不再发声
                // （一次按下 = 一次声音，与真实键盘一致，见 [backspaceRepeatRunnable]）
                KeyFeedback.fire(TapSound.G_ERASE)
                backspaceHandler.removeCallbacks(backspaceRepeatRunnable)
                backspaceHandler.postDelayed(backspaceRepeatRunnable, backspaceRepeatDelayMs)
                // 已处于「双击后」状态：本次长按到阈值触发清空。
                // 必须校验双击是否刚发生，双击态会一直残留，不校验时间的话，
                // 用户点两下退格（删两个字，高频操作）之后任何一次长按都会清空输入框。
                if (backspaceTapCount == 2 &&
                    monotonicMs() - backspaceLastTapAt <= clearGestureWindowMs
                ) {
                    backspaceHandler.removeCallbacks(clearOnLongPressRunnable)
                    backspaceHandler.postDelayed(clearOnLongPressRunnable, longPressClearMs)
                } else if (backspaceTapCount == 2) {
                    // 双击态已过期（过了窗口才按下）：立即失效，杜绝后续误触
                    backspaceTapCount = 0
                }
                target.isPressed = true
                return true
            }

            // 按住连删时滑出键面即停（BUG.md L-1438）：连续删除是 55ms 的自我重排循环，
            // 唯一的中止条件原先只有抬手 —— 手指拖到键外（用户以为已经取消）仍然一路删到底，
            // 实测 15 字被删到 1 字。用「出键面」而不是 touchSlop 作判据：退格键宽，
            // 按住时手抖几 dp 不该中止；出键面才是用户表达的「我要停」。
            // 停掉后不恢复：手指滑回来再抬也不当一次点击（stopBackspaceRepeat 已清双击计数）。
            MotionEvent.ACTION_MOVE -> {
                if (backspaceHeld && !isInsideKey(target, event)) {
                    stopBackspaceRepeat()
                    Diagnostics.i(TAG, "退格连删: 手指滑出键面，停止删除")
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                target.isPressed = false
                if (activeBackspaceView === target) activeBackspaceView = null
                if (!backspaceHeld) return true
                backspaceHeld = false
                val held = monotonicMs() - backspacePressStart
                backspaceHandler.removeCallbacks(backspaceRepeatRunnable)
                // 取消未触发的长按清空检测（第三次短按即松 → 不触发）
                backspaceHandler.removeCallbacks(clearOnLongPressRunnable)
                // 短按（未进入连续删除）才算一次点击，用于双击判定
                if (held < backspaceRepeatDelayMs) {
                    recordBackspaceTap()
                } else {
                    // 长按（进入连删或触发清空）后重置双击计数
                    backspaceTapCount = 0
                }
                return true
            }
        }
        return false
    }

    /**
     * 记录一次退格点击，维护双击状态：
     *  - 连续两次短按间隔 < [doubleTapWindowMs] → 进入「双击后」状态（count=2）
     *  - 双击后下一次长按 → 触发全部清空
     *  - 双击间隔超时或第三击为短按 → 计数重置，永不误触
     * 时长判据用单调时钟，墙钟跳变会让双击态失真。
     */
    private fun recordBackspaceTap() {
        val now = monotonicMs()
        if (backspaceTapCount == 0) {
            // 第一击
            backspaceTapCount = 1
            backspaceLastTapAt = now
        } else if (backspaceTapCount == 1) {
            // 第二击：与第一击间隔在窗口内 → 进入双击状态
            if (now - backspaceLastTapAt < doubleTapWindowMs) {
                backspaceTapCount = 2
                // 记录第二击时刻：清空手势的时间窗口由此起算。
                // 不更新的话双击态永远「新鲜」，长按清空会在很久以后被误触发。
                backspaceLastTapAt = now
                if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "退格双击已就绪，长按触发清空")
            } else {
                backspaceTapCount = 1
                backspaceLastTapAt = now
            }
        } else {
            // 双击后第三击为短按（快速点 3 下）→ 不是长按，重置
            backspaceTapCount = 0
            backspaceLastTapAt = now
        }
    }

    /** 双击后长按达到阈值：全部清空 */
    private val clearOnLongPressRunnable = Runnable {
        if (!backspaceHeld) return@Runnable
        backspaceTapCount = 0
        // 内容已全部清空：停掉仍在跑的连续删除。否则会以 55ms 间隔继续发 DEL，
        // 在部分宿主（如 WebView）里可能被解释成「返回」等其它动作。
        backspaceHandler.removeCallbacks(backspaceRepeatRunnable)
        // 清空是不可撤销的一次性动作，且与「按下那一声」间隔极短：走普通节流会被**按下那声**挡掉，
        // 而这正是最需要给出「已经清干净了」提示的时刻，故强制发一次
        KeyFeedback.fire(TapSound.G_ERASE, force = true)
        Diagnostics.i(TAG, "退格双击+长按：清空全部")
        onTripleBackspace()
    }

    /**
     * 双击+长按清空：先清拼音串与预测，再通知 IME 删除已上屏文本。
     *
     * 搜索模式下只清搜索框：该手势清的是「输入框」，而此刻用户的输入意图在搜索框上；
     * 落到 [Listener.onDeleteAll] 会把宿主（正在编辑的聊天 / 文档）内容整个删掉。
     */
    private fun onTripleBackspace() {
        clearComposingState()
        if (isPanelSearch()) {
            searchPanel?.clearSearch()
            Diagnostics.i(TAG, "退格双击+长按：清空搜索框（不动宿主输入框）")
            return
        }
        listener?.onDeleteAll()
    }

    /** 删除一个字符（有拼音串删拼音，否则删已上屏） */
    private fun deleteOne() {
        // 搜索模式：优先删拼音串末尾，否则删搜索框文本
        if (isPanelSearch()) {
            if (composing.isNotEmpty()) {
                deleteOneComposingChar()
                refreshCandidateBar()
            } else {
                searchPanel?.backspaceSearch()
            }
            return
        }
        if (composing.isNotEmpty()) {
            clearPhraseChain()   // 退格删拼音：用户改主意，连选链作废
            deleteOneComposingChar()
            refreshCandidateBar()
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "退格删拼音: ${composing}")
        } else if (lastPredictions.isNotEmpty() && predictionsEnabled()) {
            // 预测态退格：清除预测，回到拼音态
            lastPredictions = emptyList()
            refreshCandidateBar()
        } else {
            listener?.onBackspace()
        }
    }

    // ── 候选渲染 ──

    /** 设置页开关：关掉后不再产生预测，已显示的也会在下次刷新时清掉 */
    private fun predictionsEnabled(): Boolean = prefs.predictEnabled

    /**
     * 候选栏几何落位（[Prefs.candidateRows] 档位）：栏高、拼音条高度与位置、本帧档位。
     *
     * 高度全部由 [CandidateRows] 派生（同帧同源，不会出现「栏高按旧档、行高按新档」的错配）；
     * 只在真的变化时写回布局参数 —— 本方法每次刷新都调，无谓赋值会多触发一次 requestLayout，
     * 让「每次按键重建候选」再搭上一次整键盘测量。
     *
     * 拼音条的显隐与候选区避让在 [showPinyin] 里落位（本方法只落几何）。
     *
     * @return 本帧每排候选的行高（px）：同帧的 [renderCandidateItems] 直接复用，
     *   不再各算一遍（`BUG.md` L-35）。
     */
    private fun applyCandidateRows(
        rows: Int,
        candidateSp: Float,
        pinyinSp: Float,
        gapDp: Float,
    ): Int {
        val dm = resources.displayMetrics
        val fontScale = resources.configuration.fontScale
        val perRow = CandidateRows.rowHeightPx(dm.density, fontScale, candidateSp)
        val pinyinBarPx = CandidateRows.pinyinBarHeightPx(dm.density, fontScale, pinyinSp)
        // 拼音条居中与「展开态在这些形态下会被收起」同判据：用意图态，避免补间中途读到半截值
        currentDoubleRow = !candidatesExpanded && rows == CandidateRows.DOUBLE
        currentCandidateSp = candidateSp
        currentPinyinSp = pinyinSp
        currentPinyinGapDp = gapDp
        // 拼音条自身高度 = 字形高 + 行间隔：间隔落在条内，单行档的顶部避让（syncCandidatePadding）
        // 与双行档的中缝高度都自动跟着涨，不会出现「栏高了但拼音条没长」的缝。
        currentPinyinBarPx = pinyinBarPx + CandidateRows.pinyinGapPx(dm.density, gapDp)
        applyPinyinTextSize(pinyinSp)

        // 栏高**只按档位**算（单行 = 拼音条 + 一排；双行 = 拼音条 + 两排；默认档 65 / 104dp），
        // 与「当前有没有候选」无关 —— 双行档必须恒定增高。
        // 注意：别改成「按本帧实际内容排数」：曾按功能面板态收缩到单排，结果是键盘高度随
        // 「有候选 ↔ 功能面板」来回变；2026-10-02 定为不要这种动态变化。
        // 算式走 CandidateRows 的派生函数（BUG.md L-1331）：这里原先手写了同一个加法，
        // 与 [CandidateRows.barHeightPx] 是两份实现，改系数时会分叉
        // 收起档栏高 = 键区顶边的让位（展开时键区**不动**，窗口总高因此恒定，见 keyboardBody）。
        // 展开只在单行档出现，故收起档恒按 SINGLE 取 —— 别用 rows（展开态它是网格排数）。
        val baseRows = if (candidatesExpanded) CandidateRows.SINGLE else rows
        val baseBarHeight = CandidateRows.barHeightPx(
            baseRows,
            dm.density,
            fontScale,
            candidateSp,
            pinyinSp,
            gapDp,
        )
        // 本帧栏高：收起 = baseBarHeight；展开 = 网格够用即可，且按**整行字母键**向上取整
        // （栏底落在行缝上，不把某行键拦腰截断）
        val barHeight = if (candidatesExpanded) {
            CandidateRows.expandedBarHeightPx(
                gridHeightPx = currentPinyinBarPx + perRow * CandidateRows.clampRows(rows),
                baseBarHeightPx = baseBarHeight,
                keyRowHeightPx = letterRowPx(),
            )
        } else {
            baseBarHeight
        }
        (candidateBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            // 栏高唯一写入者：真变化才写，且一次写终值（0 帧，作者 2026-10-20 指定）
            if (lp.height != barHeight) {
                lp.height = barHeight
                candidateBar.layoutParams = lp
            }
        }
        // 键区让位：永远停在收起档栏高处（展开只是候选栏向下盖住它）—— 窗口高度不变的另一半
        (keyboardBody.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.topMargin != baseBarHeight) {
                lp.topMargin = baseBarHeight
                keyboardBody.layoutParams = lp
            }
        }
        // 展开态候选容器顶对齐：判据就是本帧意图态（无补间，不存在「中途态」）
        val wantGravity = if (candidatesExpanded) {
            android.view.Gravity.TOP
        } else {
            android.view.Gravity.CENTER_VERTICAL
        }
        if (viewCandidateList.gravity != wantGravity) {
            viewCandidateList.gravity = wantGravity
        }
        // 拼音条位置：单行档贴顶；双行档垂直居中 —— 两排候选各贴上下边，中缝恰好等于拼音条高。
        (pinyinBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            // 只有「双行档且未展开」才居中；展开态无论几排都置顶
            val gravity = if (currentDoubleRow) {
                android.view.Gravity.CENTER_VERTICAL
            } else {
                android.view.Gravity.TOP
            }
            if (lp.height != currentPinyinBarPx || lp.gravity != gravity) {
                lp.height = currentPinyinBarPx
                lp.gravity = gravity
                pinyinBar.layoutParams = lp
            }
        }
        // 档位切换后避让要按新档重落（显隐状态未变，单靠 showPinyin 不会重算）
        applyPinyinInset()
        return perRow
    }

    /**
     * 拼音行三件的字号（拼音文字 / ✕ / ▲）按本帧拼音字号落位（[Prefs.pinyinTextSp]，
     * 0 = 自动时由调用方派生出 [CandidateText.pinyinSpOf] 的值传入）：三者同处一行，字号必须同步。
     *
     * 只在真的变了时才写：`setTextSize` 会触发一次 requestLayout，而本方法每次刷新都调。
     */
    private fun applyPinyinTextSize(pinyinSp: Float) {
        // 显式值原样下发（自动档的派生值也走这里，保留 29.4 这类小数，观感与改造前逐像素一致）；
        // 只有缺省（≤0，理论上不会出现）才回落到默认派生值
        val sp = if (pinyinSp > 0f) pinyinSp else CandidateText.pinyinSpOf(CandidateText.DEFAULT_SP)
        if (sp == appliedPinyinTextSp) return
        appliedPinyinTextSp = sp
        viewCandidatePinyin.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
        btnClearCandidates.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
        btnExpandCandidates.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
    }

    /** 与 XML 资源同口径的 dp → px（[dp] 是截断，资源走 `complexToDimensionPixelSize` 的四舍五入） */
    private fun dpExact(v: Int): Int = android.util.TypedValue.applyDimension(
        android.util.TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics,
    ).toInt()

    /**
     * 拼音条显隐 + 候选区避让（唯一入口）。
     *
     * 有拼音串：拼音条可见 —— 单行档贴顶，候选区顶部让出一条（内容区 = 栏高 − 拼音条高，
     * 单排候选在其中居中 ⇒「上拼音、下汉字」）；双行档垂直居中，候选区不动（两排各贴上下边，
     * 中缝恰好等于拼音条高，拼音条不遮候选）。
     * 无拼音串（null / 空）：拼音条 GONE，候选区占满整栏（功能面板 / 符号分组）。
     * 预测态没有拼音串但仍有可清空的内容，走 [showPinyinBarOnly]。
     */
    private fun showPinyin(text: String?) {
        pinyinBar.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        viewCandidatePinyin.text = text.orEmpty()
        applyPinyinInset()
    }

    /**
     * 只留拼音条、不写拼音串（预测态专用）：✕ 清空按钮是拼音条的子树，
     * 拼音条 GONE 会让它一起消失 —— 预测词便只剩退格一条清法。
     *
     * 留空条不影响「✕ 不遮候选」：单行档候选区照旧让出拼音条那一条（✕ 在顶部那行），
     * 双行档拼音条本就在两排之间的中缝。
     */
    private fun showPinyinBarOnly() {
        pinyinBar.visibility = View.VISIBLE
        viewCandidatePinyin.text = ""
        applyPinyinInset()
    }

    /** 按「当前档位 + 拼音条显隐」落候选区让位：仅单行档且拼音可见时顶部让出一条 */
    private fun applyPinyinInset() = syncCandidatePadding()

    /** 「✕ 清空候选」显隐（唯一入口）：按钮与拼音条同高、贴其右端，候选区不需要为它让位 */
    private fun setClearButtonVisible(visible: Boolean) {
        btnClearCandidates.visibility = if (visible) View.VISIBLE else View.GONE
        // 三角与 ✕ 同生同灭：没有候选可清时也就没有可展开的内容 ——
        // 否则会出现「空候选栏上挂着一个 ▲」，用户点它得到一个什么都没有的展开态。
        // 真正的显隐判据仍由 [updateExpandButton] 每帧按「单行档 + 候选多到需要展开」重算。
        if (!visible) btnExpandCandidates.visibility = View.GONE
    }

    /**
     * 候选区（横滑视口）的内边距落位 —— **唯一入口**，两处来源：
     *  - 左：与编辑区对齐的 8dp（原候选栏内边距，拼音条同值）
     *  - 上：单行档拼音条可见时让出一条（[applyPinyinInset]）
     * 右不让位：✕ 与拼音条同高、叠在拼音行右端（见 `keyboard_pinyin.xml`），不遮候选，
     * 因此候选可以直接顶到栏右缘。分开 setPadding 会互相覆盖，故集中在一处算。
     */
    private fun syncCandidatePadding() {
        val left = dpExact(CandidateRows.SIDE_PAD_DP)
        // 单行档让出一条拼音条（含拼音行间隔，与栏高同源）；双行档的拼音条叠在中缝上，不让位
        val top = if (pinyinBar.visibility == View.VISIBLE && !currentDoubleRow) {
            currentPinyinBarPx
        } else {
            0
        }
        if (candidateScroll.paddingLeft != left ||
            candidateScroll.paddingTop != top ||
            candidateScroll.paddingRight != 0
        ) {
            candidateScroll.setPadding(left, top, 0, 0)
        }
    }

    /** [renderCandidateItems] 的入参快照：追加渲染时据此增量补齐尾部若干条（见 [maybeAppendMoreCandidates]） */
    private data class CandidateRenderArgs(
        val items: List<String>,
        val rows: Int,
        val rowHeightPx: Int,
        val colorToken: Int?,
        val colorRes: Int,
        val sizeSp: Float,
        val spacingHalfPx: Int,
        val appearanceKey: Long,
        val onClick: (String) -> Unit,
    )

    /**
     * 渲染候选 / 预测条目：两者只差字色与点击回调。
     *
     * - 单行档：每条一个 TextView 横向排列（历史形态）；
     * - 双行档：每列 = 上排偶数项 + 下排奇数项（[CandidateRows.columnsOf]），
     *   上排缺项时用等高占位补齐，各列候选的垂直位置才不会错位。
     *
     * 两档共用 [viewCandidateList] 作容器：横滑由外层那一个 HorizontalScrollView
     * 承担（两排天然同步），功能面板 / 符号分组 / 内联提示对该容器的复用不受影响。
     *
     * 双行档的列用 FrameLayout + gravity 定位置，列内先加下排、后加上排：视图树顺序即
     * 无障碍遍历顺序，TalkBack 因此按 1、2、3、4… 朗读，与「第 1 个候选在下排首列」一致。
     *
     * 渲染条数是分页的：首屏 [INITIAL_RENDERED_CANDIDATES] 条，余下的由
     * [maybeAppendMoreCandidates] 在用户滑到末尾（未展开 = 横滑 / 展开 = 纵滑）时追加 —— `items` 传**完整**候选，
     * 截断只发生在本函数内；[CandidateRenderArgs] 记下完整入参供追加时重放。
     *
     * @param rows 本帧档位，由 [refreshCandidateBar] 读出后传入（与候选栏高度同源）
     * @param rowHeightPx 本帧每排行高，取自 [applyCandidateRows] 的返回值（同源、不重算）
     * @param spacingHalfPx 本帧候选字距的一半（px）：由 [refreshCandidateBar] 读一次后下发，
     *   与三角判据（[columnsPerRowForFrame]）共用同一个值 —— 本函数不再自己读 Prefs。
     */
    private fun renderCandidateItems(
        items: List<String>,
        rows: Int,
        rowHeightPx: Int,
        spacingHalfPx: Int,
        colorToken: Int?,
        colorRes: Int,
        onClick: (String) -> Unit,
    ) {
        // 候选形态与数字行无关（数字行属 26 键区，显隐见 [syncNumberRow]，不参与候选排布）。
        // 分页渲染：候选集变了就复位首屏条数；否则沿用当前窗口（用户已滑到底追加过的条数）。
        // 用**结构相等**比对：同一串拼音被重复查询时引擎会给出一份内容相同的新 list，
        // 按引用比对会把它当「新候选」复位 —— 用户滑到底刚展开的候选会被打回收起。
        if (items != candidateRenderSource) {
            candidateRenderSource = items
            candidateRenderLimit = INITIAL_RENDERED_CANDIDATES
            // 换了一批候选：横滑位置也回到最左。否则新候选会停在旧滚动位（前一批更长时尤其明显），
            // 第一个候选被推到屏外，看起来像「候选没刷新」。
            candidateScroll.resetScrollX()
        }
        // 展开 / 收起换了排布：收起的单排与展开的「N 排一列」列宽量纲完全不同，沿用旧 scrollX
        // 既不是「接着看刚才那条」也不是「从头看」—— 首屏会落在候选列表中段，词频最高的几条
        // （展开的主要动机）反而在屏外。与上面「换候选回最左」同一条原则，故一并回零。
        // 注意：必须在下面的指纹早退**之前**：同内容刷新（连点三角、拖完字号松手）会走早退分支，
        //   放在早退之后就永远轮不到。
        // 只复位横轴：正常几何下纵轴内容高恒 ≤ 栏高（[applyCandidateRows] 按
        // [CandidateRows.expandedBarHeightPx] 向上取整到栏高），`candidateRowsScroll` 的 maxScrollY
        // 恒 0，复位它是死代码；失配窗口（缓存与字号不一致）里那点残余可滚量也不该替用户回顶。
        if (candidatesExpanded != lastRenderExpanded) {
            lastRenderExpanded = candidatesExpanded
            candidateScroll.resetScrollX()
        }
        val shown = if (items.size > candidateRenderLimit) items.subList(0, candidateRenderLimit) else items

        // 候选字距（水平，用户可在键盘外观页调）：由调用方按「本帧只读一次 Prefs」的口径下发 ——
        // 与三角判据（[columnsPerRowForFrame]）共用同一个值，两处各读一遍会得到混合字距的判据。
        // 每个候选左右各内缩「字距的一半」—— 相邻两个候选的内缩相加正好等于用户设的字距
        // （语义与按键「间隙」一致；定义域见 KeyAppearance.MIN_SPACING_DP~MAX_SPACING_DP，
        // 不写死数字 —— BUG.md L-1291：定义域翻倍后旧数字会变成错依据）；垂直方向不受影响。
        // 落位到字段：点三角时按它算排数（[toggleCandidateExpanded]），不必重读 Prefs。
        currentSpacingHalfPx = spacingHalfPx
        // 指纹命中就跳过整棵重建（2026-10-03，L-796）：退格连删时 items 往往不变，只是选中项在移，
        // 而重建要付几十个 TextView + 几十个闭包的代价。旧 View 仍在树上，其点击闭包捕获的文本与当前
        // items 一致（指纹已覆盖全部文本），所以跳过是安全的。
        // 注意：用 Long 做线性和（L-818）：Int 线性和的取值域与「无缓存」哨兵重叠，改为 `Long? = null` 后
        // 碰撞不可能发生 —— 指纹相等就跳过重建，撞上就是候选栏空白。
        // 候选字号也算进指纹：字号变了而候选文本没变（外观页拖滑杆 / 导入配置）时同样要重建，
        // 否则命中旧指纹会留下旧字号（与 L-809 同族：指纹必须覆盖全部影响渲染的入参）
        // 注意：系统字体缩放同样要进指纹（2026-10-04，L-824）：双行档两排的**行高是写死的 px**
        // （下方 LayoutParams EXACTLY，由 applyCandidateRows 按 fontScale 派生），fontScale 变了而
        // items / 字号 / 字距都没变时命中旧指纹 ⇒ 子项保留旧行高、与已重算的栏高错配（放大即裁字）。
        val sizeSp = currentCandidateSp
        val fontScaleToken = (resources.configuration.fontScale * 100f).toInt()
        // 外观相关的指纹部分（不含候选文本）：追加渲染后据此把指纹更新成「新窗口」的样子，
        // 下一次同内容刷新因此仍能命中、不整棵重建。
        val appearanceKey = rows * 7L + spacingHalfPx * 13 +
            (colorToken?.hashCode()?.toLong() ?: 0L) + colorRes + sizeSp.toInt() * 17 +
            fontScaleToken * 23 + skin.id.hashCode().toLong() * 29
        candidateRenderArgs = CandidateRenderArgs(
            items, rows, rowHeightPx, colorToken, colorRes, sizeSp, spacingHalfPx, appearanceKey, onClick,
        )
        val renderKey = shown.hashCode().toLong() * 31 + appearanceKey
        if (renderKey == candidateRenderKey) return
        candidateRenderKey = renderKey
        // 先回收旧条目（进复用池）再重建：退格连删时池子命中率高，省掉几十个 TextView 的分配与测量
        recycleCandidateViews()
        // 布局完成后兜一次「内容没撑满、但还有候选没渲染」的情况（见 [maybeAppendMoreCandidates]）：
        // 这时滚不动、触发不了滚动回调，必须主动补足，否则后面的候选永远不可达。
        // 加条件：已经把全部候选都渲染出来时没有「继续补」的必要 —— 省掉一次 Runnable 分配与
        // 一次消息派发（µs 级，但零风险）。[maybeAppendMoreCandidates] 自己也会早退，这里是提前挡。
        if (candidateRenderLimit < items.size) {
            candidateScroll.post { maybeAppendMoreCandidates() }
        }
        // 行高被固定成 EXACTLY 后，TextView 默认的 TOP 对齐会让文字贴在行顶（两排在栏内
        // 整体偏上），故显式居中；单行档宽高都是 wrap_content，加它不改变现状。
        val candidateColor = skinToken(colorToken, colorRes)
        fun build(text: String): TextView =
            buildCandidateView(text, sizeSp, spacingHalfPx, candidateColor, onClick, obtainCandidateView())
        // 展开态：按 N 排一列分组（列内自上而下 = 候选原序 ⇒ 第一列第一条仍是最高词频）。
        // 每列占满整栏高（行高 × 排数），排数由调用方按可用高度夹取后传进来。
        if (candidatesExpanded) {
            renderExpandedRows(shown, rows, rowHeightPx, sizeSp, spacingHalfPx, candidateColor, onClick)
            return
        }
        if (rows != CandidateRows.DOUBLE) {
            // 单行档条目高同样取本排行高（[applyCandidateRows] 已按同密度/字号算过），
            // 与双行档的列内条目同源：只给 wrap_content 时 TextView 按自己的字体行框
            // （20sp ≈ 1.33em = 93px @3.5）长，比行高（28dp = 98px）矮一截，
            // 中文字形在行框内又因字体度量偏下 ⇒ 候选整体观感下沉、底部贴栏底
            // （真机 GEO：list 98 / first 93，字形带相对行框下移，2026-10-20 实测）。
            val itemLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                rowHeightPx,
            )
            for (text in shown) {
                viewCandidateList.addView(build(text), itemLp)
            }
            return
        }
        // 行高与候选栏高度同源（[applyCandidateRows] 已按同一密度/字号算过），两排各贴上下边、
        // 中缝恰好 = 拼音条高；这里直接用本帧传进来的值，不重复计算
        val rowHeight = rowHeightPx
        for ((top, bottom) in CandidateRows.columnsOf(shown)) {
            // 列用 FrameLayout + gravity 定位置，添加顺序因此可以先「下排」后「上排」：
            // 无障碍遍历默认按视图树顺序，这样 TalkBack 的朗读 / 焦点顺序是 1、2、3、4…，
            // 与语义一致（第 1 个候选在下排首列，空格取的就是它）；视觉位置由 gravity 决定，
            // 不随添加顺序变化。原先用垂直 LinearLayout 只能先加上排，顺序成了 2、1、4、3…。
            val column = FrameLayout(context)
            // 下排（第 1/3/5… 个候选）：列宽取上下两条的较宽者，列内水平居中 ⇒ 相邻序号的候选中线对齐
            column.addView(
                build(bottom),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, rowHeight,
                    android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM),
            )
            // 上排（第 2/4/6… 个候选）；缺项（候选总数为奇数）也要占位，否则那半列会塌缩、
            // 列内另一条贴到栏中间。占位宽度必须是 0：裸 View 没有固有宽度，在 AT_MOST 下会
            // 吃掉「本列剩余宽度」（实测单候选时宽达半屏），把候选顶到栏中间。
            column.addView(
                top?.let { build(it) } ?: View(context),
                FrameLayout.LayoutParams(
                    if (top == null) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, rowHeight,
                    android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.TOP),
            )
            viewCandidateList.addView(
                column,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
        }
    }

    /**
     * 单个候选条目视图（[renderCandidateItems] 与 [appendCandidateViews] 共用；字色 / 字号 / 回调由调用方给）。
     *
     * [reuse] 来自 [candidateViewPool]：复用**必须**重设全部可变属性（文本 / 字号 / 字色 / 内边距 / 点击闭包 /
     * 布局参数），否则会残留上一个候选的样式 —— 尤其是双行档留下的 `EXACTLY` 行高，拿来当单行档会裁字。
     */
    private fun buildCandidateView(
        text: String,
        sizeSp: Float,
        spacingHalfPx: Int,
        color: Int,
        onClick: (String) -> Unit,
        reuse: TextView? = null,
    ): TextView = (reuse ?: TextView(context)).apply {
        this.text = text
        textSize = sizeSp
        gravity = android.view.Gravity.CENTER
        setTextColor(color)
        // 复用池会收进功能面板的粗体标签（同一容器里的 TextView）：每次取用必须把字重与残留样式清干净，
        // 否则前 6~8 个候选会变成粗体（2026-10-18）
        typeface = android.graphics.Typeface.DEFAULT
        minimumHeight = 0
        background = null
        contentDescription = null
        // 只缩水平两端（RTL 下 start/end 自动镜像），垂直内边距保持 0
        setPaddingRelative(spacingHalfPx, 0, spacingHalfPx, 0)
        // 旧条目可能带着列容器的 FrameLayout.LayoutParams（含固定行高）：换成默认的 wrap_content
        // 布局参数，由新容器按需重新下发。
        // 注意：**不能**写成 `layoutParams = null`：`View.setLayoutParams` 拒绝 null，会抛
        // `NullPointerException: Layout parameters cannot be null`，每次按键必崩（2026-10-18 实测）。
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        isClickable = true
        // 候选词 / 预测词走 Click 语义（**不是** ACTION_DOWN）：候选栏是横向滚动容器，
        // 在 DOWN 触发的话，用户横滑候选列表会先响一声。走点击则只有真正选中才响。
        setOnClickListener {
            KeyFeedback.fire(TapSound.G_TEXT)
            onClick(text)
        }
    }

    /** 把候选容器里的子项全部回收进 [candidateViewPool]（整棵重建前调用） */
    private fun recycleCandidateViews() {
        for (i in 0 until viewCandidateList.childCount) {
            if (candidateViewPool.size >= CANDIDATE_VIEW_POOL_MAX) break
            val child = viewCandidateList.getChildAt(i)
            if (child is TextView) {
                candidateViewPool.add(child)
                continue
            }
            // 双行档 / 展开档的子项是列容器（FrameLayout），逐条候选在里面；列容器不复用，只回收叶子。
            // 叶子必须先摘下来：带着 parent 进池，下次 addView 会抛「already has a parent」。
            if (child is android.view.ViewGroup) {
                val leaves = ArrayList<TextView>(child.childCount)
                for (j in 0 until child.childCount) {
                    (child.getChildAt(j) as? TextView)?.let { leaves.add(it) }
                }
                child.removeAllViews()
                for (leaf in leaves) {
                    if (candidateViewPool.size >= CANDIDATE_VIEW_POOL_MAX) break
                    candidateViewPool.add(leaf)
                }
            }
        }
        viewCandidateList.removeAllViews()
        // 容器已空：功能面板的按钮不在了（见 [candidatePanelLive]）
        candidatePanelLive = false
    }

    /** 取一个候选条目视图：池里有就复用并重设，没有才新建 */
    private fun obtainCandidateView(): TextView = candidateViewPool.removeLastOrNull() ?: TextView(context)

    /**
     * **增量**把 [CandidateRenderArgs.items] 的 `[from, to)` 区间接到候选容器尾部
     * （追加渲染用，见 [maybeAppendMoreCandidates]）。
     *
     * 只 `addView`、不 clear、不动滚动位置 —— 这正是「划到末尾追加候选」不再整栏重建 +
     * 回滚 scrollX（用户看到的就是回弹抖动）的关键。双行档按**绝对序号**成列：`from` 恒为偶数
     * （初值 [INITIAL_RENDERED_CANDIDATES]、步长 [RENDERED_CANDIDATES_STEP] 皆为偶，到末尾封顶后
     * 不再追加），故 `(from, from+1), (from+2, from+3)…` 的配对与整棵渲染 `columnsOf` 完全一致。
     */
    private fun appendCandidateViews(args: CandidateRenderArgs, from: Int, to: Int) {
        val color = skinToken(args.colorToken, args.colorRes)
        if (args.rows != CandidateRows.DOUBLE) {
            for (i in from until to) {
                viewCandidateList.addView(
                    buildCandidateView(
                        args.items[i], args.sizeSp, args.spacingHalfPx, color, args.onClick,
                        obtainCandidateView(),
                    ),
                )
            }
            return
        }
        // 双行档的配对要求起点恒偶。这里直接对齐，不再依赖两个常量「恰好都是偶数」：
        // 初值或步长一旦被改成奇数，按奇数起点配对会让两排错开一列。
        var i = from - (from and 1)
        val rowHeight = args.rowHeightPx
        while (i < to) {
            val bottom = args.items[i]
            val top = if (i + 1 < to) args.items[i + 1] else null
            // 列内先下排后上排：视图树顺序即无障碍顺序（与 renderCandidateItems 的说明一致）
            val column = FrameLayout(context)
            column.addView(
                buildCandidateView(
                    bottom, args.sizeSp, args.spacingHalfPx, color, args.onClick, obtainCandidateView(),
                ),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, rowHeight,
                    android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM),
            )
            column.addView(
                top?.let {
                    buildCandidateView(
                        it, args.sizeSp, args.spacingHalfPx, color, args.onClick, obtainCandidateView(),
                    )
                } ?: View(context),
                FrameLayout.LayoutParams(
                    if (top == null) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, rowHeight,
                    android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.TOP),
            )
            viewCandidateList.addView(
                column,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            i += 2
        }
    }

    /**
     * 候选栏滑到末尾时追加渲染更多候选（分页渲染的「翻页」动作，见 [INITIAL_RENDERED_CANDIDATES]）。
     *
     * 滑到末尾追加一批 [RENDERED_CANDIDATES_STEP] 条；内容没撑满时补到撑满
     * （不补的话后面的候选既滚不到、也触发不了本方法）。
     *
     * 触底判据按展开态分轴：未展开看横向（[candidateScroll] 的 scrollX，距末尾 [RENDER_EDGE_DP] 以内）；
     * 展开态（3/4 排）看纵向（[candidateRowsScroll] 的 scrollY），内容高度取内层滚动视图的高度
     * （[candidateScroll] 在展开态按内容撑高，外层才是视口）。
     *
     * 未展开时追加是**增量**的（[appendCandidateViews] 只往尾部接视图）：不动已有子项、不动 scrollX
     * ⇒ 候选栏平滑衔接，不出现回弹抖动。展开态则整栏重建（列数按排数重算，见下方说明）。
     *
     * 注意：只由**正向**的用户滚动触发（横向 `scrollX > oldScrollX` / 纵向 `scrollY > oldScrollY`）：
     *   换一批候选时先 removeAllViews 再重填，旧内容若较短会把滚动位置夹回、发出一次**变小**的回调 ——
     *   若不加方向判据，这里会凭空把首屏铺到满。
     *
     * 另一入口是 [renderCandidateItems] 末尾的 `post`：内容没撑满视口（滚不动）时也得补足。
     *
     * @param force 由追加自身的重入链带入：跳过「已在末尾」判据，只在内容没撑满时继续补
     */
    private fun maybeAppendMoreCandidates(force: Boolean = false) {
        // 容器被非候选形态接管过（[clearCandidateList] 会清掉 args、[resetCandidateRender] 会置空指纹）：
        // 此时绝不能再往容器尾部追加候选视图 —— 那会把候选插到功能面板 / 符号 / 密码条上。
        val args = candidateRenderArgs ?: return
        if (candidateRenderKey == null) return
        if (candidateRenderLimit >= args.items.size) return
        // 滚动度量：展开态是纵轴（内层 = 内容、外层 = 视口），未展开是横轴（容器宽 - 视口宽）
        val maxScroll: Int
        val pos: Int
        if (candidatesExpanded) {
            maxScroll = candidateScroll.height - candidateRowsScroll.height
            pos = candidateRowsScroll.scrollY
        } else {
            maxScroll = viewCandidateList.width - candidateScroll.width +
                candidateScroll.paddingLeft + candidateScroll.paddingRight
            pos = candidateScroll.scrollX
        }
        // 内容还没撑满视口（maxScroll ≤ 0）时不判「是否到末尾」：这种情况滚不动，触发不了滚动回调，
        // 否则后面的候选会永久不可达（小字号 + 小字距 + 双行档时 16 列可能一屏放得下）。
        if (!force && maxScroll > 0 && pos < maxScroll - dp(RENDER_EDGE_DP)) return
        // 续补（force）：只在内容仍没撑满时继续 —— 这就是「补到撑满」的停止条件。
        if (force && maxScroll > 0) return
        val filledBefore = maxScroll <= 0
        val from = candidateRenderLimit
        val to = minOf(args.items.size, from + RENDERED_CANDIDATES_STEP)
        // 展开态（3/4 排）不能走增量追加：`appendCandidateViews` 只认「逐条」与
        // 「两排一列」，展开态按 3/4 排成列，`from` 又未必是排数的整数倍 —— 增量拼出来的列会
        // **整体竖向错位**（实测：第 9 列四个字被当成一列裸 TextView，落成竖直居中的错块）。
        // 故展开态整栏重建（只重排几十个 TextView，且不在逐键热路径上），并保住纵向滚动位。
        if (candidatesExpanded) {
            val keepY = candidateRowsScroll.scrollY
            appendRebuilding = true
            candidateRenderLimit = to
            candidateRenderKey = null
            refreshCandidateBar()
            // 复原滚动位本身会发一次纵向回调；屏蔽到复原完成，避免被当成「又滑到末尾」重复重建。
            candidateRowsScroll.post {
                candidateRowsScroll.scrollTo(0, keepY)
                appendRebuilding = false
            }
            Diagnostics.i(TAG, "候选分页(展开态): 重建至 $to/${args.items.size} 条")
            if (to < args.items.size && filledBefore) {
                candidateRowsScroll.post { maybeAppendMoreCandidates(force = true) }
            }
            return
        }
        appendCandidateViews(args, from, to)
        candidateRenderLimit = to
        // 指纹更新成「新窗口」的样子：下一次同内容刷新仍命中、不整棵重建
        val shownNew = if (args.items.size > to) args.items.subList(0, to) else args.items
        candidateRenderKey = shownNew.hashCode().toLong() * 31 + args.appearanceKey
        Diagnostics.i(TAG, "候选分页: 追加渲染至 $to/${args.items.size} 条")
        // 续补：force=true 跳过「已在末尾」判据，只在追加前没撑满时继续（补到撑满即止）。
        if (to < args.items.size && filledBefore) {
            candidateScroll.post { maybeAppendMoreCandidates(force = true) }
        }
    }

    private fun refreshCandidateBar() {
        // 动作排只活在「功能面板态」：本帧要渲染的是符号层 / 密码数字条 / 候选 / 预测 / 拼音串时
        // 顺手收起（2026-10-09）。判据按「本帧实际要渲染什么」—— 符号层与数字层都是
        // `layer != LAYER_LETTER`，与 composing 长度无关。
        // 注意：这条兜底**覆盖不到**英文 / 符号 / 数字层的 `onCommitText` 直出上屏（那条路不刷候选栏）
        //   —— 它由 `JinnIme.onUpdateSelection` 里的 resetActionPanel 兜住。
        if (actionPanelExpanded &&
            (layer != LAYER_LETTER || passwordPad || composing.isNotEmpty() || lastPredictions.isNotEmpty())
        ) {
            actionPanelExpanded = false
        }
        // 本帧用到的开关与外观参数共用一次 Prefs 实例（省掉多次实例化），并各自**只读一次**：
        // 要防的是同一个键在一帧内被读两遍 —— 后台导入线程若恰在两次读取之间改键，
        // 会出现「高度按旧档、结构按新档」的一帧错配（列底被裁），要到下次刷新才自愈。
        // 注意：别把这里读成「几个键是同一瞬间的快照」：Prefs 只是 SharedPreferences 的薄封装，
        // 不提供快照语义（BUG.md L-68 的 ②）。
        val rowsSetting = prefs.candidateRows
        // 档位 / 层 / 面板一变，三角可能直接消失（它只在单行档显示），展开态就没了收起入口：
        // 在落栏高之前统一收起，避免留一块无法退出的高栏
        if (candidatesExpanded &&
            (rowsSetting != CandidateRows.SINGLE || layer != LAYER_LETTER || hasActiveOverlay)
        ) {
            collapseCandidates()
        }
        val candidateSp = prefs.candidateTextSp
        // 拼音字号 / 行间隔本帧各只读一次；0 = 自动，沿用候选字号的派生口径（老用户观感不变）
        val rawPinyinSp = prefs.pinyinTextSp
        val pinyinGap = prefs.pinyinLineGapDp
        val pinyinSp = if (rawPinyinSp > 0f) {
            CandidateText.clampPinyinSp(rawPinyinSp)
        } else {
            CandidateText.pinyinSpOf(candidateSp)
        }
        // 候选字距（水平）同样本帧只读一次：渲染与三角判据共用这一个值（见 [renderCandidateItems]）
        val spacingHalfPx = candidateSpacingHalfPx(prefs.candidateSpacingDp)
        // 输入串变了才收起（同输入下的词库合并、学习重排不得收起展开态 —— 作者 2026-10-17 指定，
        // 这条语义输入串已足以表达）。「新一次查询 / 选词上屏 / 清空 / 会话结束」输入串都会变或清空，
        // 收起语义不变。
        // 注意：判据**只看输入串**，不看候选指纹：本判据在查询之前执行，此刻 `lastCandidates` 还是
        // 上一次查询的列表，拿它配本次输入串会错位一帧 ⇒ 收起按奇偶漏判（2026-10-21 实测：展开态
        // 按 n 不收、再按一次改变了输入的键才收）。判据收在 [CandidateRows.shouldCollapseExpanded]。
        // 本帧输入串只拷一次：下面的 `input` 直接取这个局部量（早先靠「两者之间不写 composing」
        // 的巧合来保证内容相同 —— 那是隐式契约），且早先每键要拷两次。
        val inputNow = composing.toString()
        lastRefreshedInput = inputNow
        // 本帧渲染源（候选 / 预测词）的条数与取样字：三角、展开排数、预取量三条路径必须同源。
        // 预测态下 `lastCandidates` 是上一次查询的残留（实测 40 条，本帧只渲染 6 个预测词），
        // 读它会把 2 排算成 4 排；拿它量字宽又会把 6 个单词的列数算少（挂出本该没有的 ▲）。
        // ▲ 在预测态出场需 `6 > perCol` ⇒ 取样字宽 ≥199px：28sp 的两字词是 196px，差 3px 擦过；
        // 29sp 起即落进本缺口（真机复现：挂 ▲、点开 2 排，修前按 40 条算 4 排）。
        val renderSource = renderedItems(inputNow.isEmpty())
        val renderItemCount = renderSource.size
        val renderSample = renderSource.firstOrNull()
        if (CandidateRows.shouldCollapseExpanded(lastCandidatesInput, inputNow)) {
            // 注意：这里**不能**再插值 composing / lastCandidatesInput：I 级无条件落盘并进诊断包，
            // 等于把用户敲的拼音（含密码框内）长期留在可分享的诊断包里；且每键一次主线程写盘
            // （PinyinEngine 里同型的一处早已注明这一点）。只记长度，排障够用。
            if (Diagnostics.KEY_TRACE) {
                Diagnostics.v(
                    TAG,
                    "输入已变，收起展开态: ${lastCandidatesInput?.length} → ${inputNow.length}",
                )
            }
            collapseCandidates()
        }
        lastCandidatesInput = inputNow
        // 展开态：横向仍走列滑动（CandidateScrollView 自己不消费纵向），纵向交给父级
        // 「换行浏览」，横竖两个手势不能互相抢。
        candidateScroll.expanded = candidatesExpanded
        candidateRowsScroll.expanded = candidatesExpanded
        // 展开态：排数按实际候选量算（上限四排，屏幕不够时静默按可用高度夹取）；三角只在单行档
        // 且候选多到需要展开时才出现 —— 候选不满一行时给个死按钮是噪音。
        // 展开排数在一次展开会话内固定：逐键刷新不重算，避免「可用高度」这个夹取瓶颈
        // 在字号变大时刚好跨档 ⇒ 网格中途整排跳一次（42sp + 系统字体 1.3 实测踩过）。
        val rows = if (candidatesExpanded) {
            if (expandedRowsCached > 0) {
                expandedRowsCached
            } else {
                expandedRowsFor(renderItemCount, candidateSp, spacingHalfPx, renderSample)
            }
        } else {
            rowsSetting
        }
        // 展开态一次性把窗口放大到「够铺满可见网格」的量：否则首次只渲染 32 条，
        // 余下的全走追加路径 —— 而那正是列错位的来源（见 maybeAppendMoreCandidates）。
        if (candidatesExpanded) {
            val perCol = estimateColumnsPerRow().coerceAtLeast(1)
            val need = rows * perCol * 2 // 两屏的量：一次滚动/一次上滑都够用
            val target = minOf(renderItemCount, maxOf(CandidateRows.MAX_EXPANDED_ROWS * perCol, need))
            if (candidateRenderLimit < target) candidateRenderLimit = target
        }
        updateExpandButton(
            rowsSetting,
            candidateSp,
            pinyinSp,
            pinyinGap,
            spacingHalfPx,
            // 唯一可能在**预测态**执行的判据（无拼音串、只有预测词）⇒ 与展开排数、预取量同一个值
            renderItemCount,
            renderSample,
        )
        val perRow = applyCandidateRows(rows, candidateSp, pinyinSp, pinyinGap)
        // 候选栏底色按「当前是否有内容」选档（有候选/预测/拼音串 → surface，空白 → plate）
        updateCandidateBarBackground()
        // 开关刚被关掉时，把上一次留下的预测清掉，否则已显示的预测会一直挂在候选栏
        if (!prefs.predictEnabled && lastPredictions.isNotEmpty()) {
            lastPredictions = emptyList()
        }
        // 符号层：候选栏显示符号分组标签（可横向滚动切换）；「✕ 清空候选」不适用 → 隐藏
        if (layer == LAYER_SYMBOL) {
            setClearButtonVisible(false)
            renderSymbolGroups()
            return
        }
        // 密码模式：候选栏换成 0-9 数字条（该模式强制字母层，与上面的符号层分支互斥）
        if (passwordPad) {
            setClearButtonVisible(false)
            renderPasswordDigits()
            return
        }
        // 本帧已拷好的串（见上面的 `inputNow`）：**直接复用局部量**，不再经字段中转 ——
        // 中转会让「这中间不许写 composing」变成隐式契约
        val input = inputNow
        // 拼音行：双拼由「双拼候选全音」总控 —— 关 = 显示按下的英文字母（原样，不打标）；
        // 开 = 展开成全拼并按音节打标（残码逐键展开）。全拼模式恒按音节打标。
        // 只改显示，composing / 查询 / 上屏都用未打标的串。
        // 查询串先算一次：双拼下每键只跑一遍码表转换。
        val queryInput = if (shuangpinMode) Shuangpin.toQuanpin(input, scheme) else input
        val displayText = when {
            shuangpinMode && !prefs.showQuanpin -> input
            // 双拼「声韵」档必须走 displayQuanpin 而不是查询串：后者（toQuanpin）刻意丢弃非字母键，
            // 分号键（搜狗 / 微软 / 紫光的 ing 键位）一按就把显示串打成空白（BUG.md L-1461）。
            // displayQuanpin 的职责就是「绝不丢键」，字母输入下与 toQuanpin 逐字节一致。
            shuangpinMode -> PinyinEngine.markSyllables(Shuangpin.displayQuanpin(input, scheme))
            else -> PinyinEngine.markSyllables(input)
        }
        // 无候选、无拼音串、无预测 ⇒ 功能面板态。
        // 注意：这里**不再**重落栏高：栏高只由档位决定（见 [applyCandidateRows]），
        // 双行档的面板态也保持整栏高度（默认档 104dp）—— 2026-10-02 定为「2 行候选恒定增高，
        // 不随内容变化」。（曾按单排收缩，导致键盘高度来回跳，已撤销。）
        if (input.isEmpty() && lastPredictions.isEmpty()) {
            t9LockedSyllables.clear()
            t9KeySpanByCandidate = emptyMap()
            lastT9DisplayPinyin = ""
            t9PinyinPad?.updateSidebar(true, emptyList(), emptyList())
            lastCandidates = emptyList()
            // 无内容 ⇒ 收起展开态（输入会话结束 / 清空都走这里；作者 2026-10-17 指定）
            // 并重落栏高：否则展开时落下的 3~4 排高度会留成一块空栏（选完候选后必然走到这里）
            collapseCandidatesAndRelayout(rowsSetting, candidateSp, pinyinSp, pinyinGap, spacingHalfPx)
            showPinyin(null)
            // 注意：必须复位指纹（L-809）：下面紧接着就是功能面板形态，
            // 若不复位，「清空后再打同一串拼音」会命中旧指纹而跳过重建。
            // 面板内容 / 配色没变时（换输入框的常态）只复位状态、保留已建好的按钮；
            // 变了才整清重建 —— clearCandidateList 仍是「清容器」的唯一出口。
            if (candidatePanelReusable()) resetCandidateForm() else clearCandidateList()
            // 内容刚全部清空：上面那次选档读到的 lastCandidates 还是旧值，这里清空后再判一次
            updateCandidateBarBackground()
            // 无候选、无拼音串、无预测：候选栏展示功能面板按钮（✕ 在 renderFunctionPanel 里隐藏）
            renderFunctionPanel()
            return
        }
        // 以下各分支都会展示「候选 / 预测 / 拼音串」：显示 ✕ 清空按钮，
        // 有内容可清时才出现，功能面板与符号层都不显示。
        setClearButtonVisible(true)

        if (input.isEmpty()) {
            t9PinyinPad?.updateSidebar(true, emptyList(), emptyList())
            // 智能预测模式：候选栏显示预测词（如选「你好」后显示 吗/像/不好…）。
            // 没有拼音串，但预测词同样属于「可清空」的内容：拼音条留空显示，✕ 才在
            showPinyinBarOnly()
            renderCandidateItems(
                items = lastPredictions,
                rows = rows,
                rowHeightPx = perRow,
                spacingHalfPx = spacingHalfPx,
                colorToken = skin.accent,
                colorRes = R.color.kb_candidate_sel_text,
                onClick = { onPredictionSelected(it) },
            )
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "智能预测: ${lastPredictions.take(4)}")
            return
        }

        // 词库尚未就绪（2026-09-27 起单段加载，冷启动约 0.5~0.7s）：
        // 明确提示，而不是给一个「看起来像坏了」的空白候选栏。IME 内禁弹窗，改用内联提示。
        if (!PinyinEngine.isLoaded) {
            showPinyin(displayText)
            renderCandidateHint(context.getString(R.string.engine_dict_loading))
            return
        }

        val tQuery0 = if (Diagnostics.KEY_TRACE) System.nanoTime() else 0L
        val activeDisplay: String
        val result: PinyinEngine.Result
        if (isT9Mode && !englishMode) {
            val t9 = PinyinEngine.queryT9(input, t9LockedSyllables)
            t9KeySpanByCandidate = t9.keySpanByCandidate
            t9PinyinByCandidate = t9.pinyinByCandidate
            lastT9DisplayPinyin = t9.displayPinyin
            t9PinyinPad?.updateSidebar(false, t9LockedSyllables, t9.sidebarSyllables)
            activeDisplay = t9.displayPinyin.ifEmpty { input }
            result = PinyinEngine.Result(t9.candidates, emptyList(), "")
        } else {
            activeDisplay = displayText
            result = PinyinEngine.query(queryInput)
        }
        val tQuery1 = if (Diagnostics.KEY_TRACE) System.nanoTime() else 0L
        // 候选集口径：size + 末尾几条，用于判定「长词够不着」是**没生成**还是
        // **渲染追加不续**。只在 KEY_TRACE（debug 构建）下打印，release 静默。
        if (Diagnostics.KEY_TRACE) {
            Diagnostics.v(
                TAG,
                "候选集: input=$queryInput size=${result.candidates.size} " +
                    "tail=${result.candidates.takeLast(10)}",
            )
        }
        // 补全诊断：只在末尾存在不完整音节时记录。
        // 绝不在这里再调一次 queryWithCompletion，PinyinEngine.query() 内部
        // 已经跑过补全召回，重复调用等于每次按键双倍查询，纯粹为了打日志。
        if (!shuangpinMode && !isT9Mode && result.partialSyllable.isNotEmpty()) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(
                TAG,
                "补全诊断: input=$queryInput syllables=${result.syllables} " +
                    "partial=${result.partialSyllable} candidates=${result.candidates.take(3)}",
            )
        }
        // 全量基础包还在后台 merge：此刻查不到候选的词，几秒后就会出现，明确告知，
        // 否则用户会以为「这个字打不出来」。
        if (result.candidates.isEmpty() && !PinyinEngine.isFullyLoaded) {
            lastCandidates = emptyList()
            collapseCandidatesAndRelayout(rowsSetting, candidateSp, pinyinSp, pinyinGap, spacingHalfPx)
            // 与上面「无内容」/ 下面「候选集为空」两处同口径：展开态下只剩一行
            // 「词库加载中」提示却仍占 3~4 排高度 ⇒ 收起并落回档位高度，否则是一块空高栏。
            showPinyin(activeDisplay)
            renderCandidateHint(context.getString(R.string.engine_dict_filling))
            return
        }
        lastCandidates = result.candidates
        // 候选已选完（拼写行还留着或刚被删空）：展开网格没有内容，收起并落回档位高度
        if (result.candidates.isEmpty()) {
            collapseCandidatesAndRelayout(rowsSetting, candidateSp, pinyinSp, pinyinGap, spacingHalfPx)
        }
        // 候选集落定后要重判一次三角：本函数开头那次用的是**上一帧**的候选列表，
        // 新的一次输入首帧会读到空表 ⇒ 三角要等第二次按键才出现（实测）。
        // 本条路径一定在「有拼音串」分支内 ⇒ 渲染源就是刚赋值的 [lastCandidates]。
        updateExpandButton(rowsSetting, candidateSp, pinyinSp, pinyinGap, spacingHalfPx, lastCandidates.size, lastCandidates.firstOrNull())
        // 拼音行显示什么：全拼档 / 双拼「声韵」档 —— 后者走 [Shuangpin.displayQuanpin]（逐键展开不丢键），
        // 前者就是用户按下的键本身。两者都不显示查询串 queryInput：它是 toQuanpin 的结果，
        // 残码会被转换截断（2026-09-18 曾出现「按键没反应」），且分号键被整键丢弃。
        showPinyin(activeDisplay)
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "候选: ${if (shuangpinMode) "双拼[$input]→" else ""}$queryInput → ${result.candidates.take(3)}")

        // 分页渲染：首屏只铺 INITIAL_RENDERED_CANDIDATES 条（单字候选可达 MAX_CHARS(60) 条，
        // 真实单字表里 `yi` 有 326 字、93 个音节超过 60 字；这里是「每条一个 TextView」且
        // 每次按键全量重建，一次铺几十个 View 在低端机会掉帧），横滑到末尾时再自动追加。
        // 截断在 renderCandidateItems 内完成 —— 这里传**完整**候选，追加时才能取到后面的条目。
        // 这只影响渲染，[lastCandidates] 仍保存完整候选，空格/回车取首候选不受影响。
        renderCandidateItems(
            items = result.candidates,
            rows = rows,
            rowHeightPx = perRow,
            spacingHalfPx = spacingHalfPx,
            colorToken = skin.functionGlyph,
            colorRes = R.color.text_primary,
            onClick = { onCandidateSelected(it) },
        )
        if (Diagnostics.KEY_TRACE) {
            Diagnostics.v(
                PerfSpan.TAG,
                "按键候选分段 查询=${(tQuery1 - tQuery0) / 1000}us " +
                    "渲染=${(System.nanoTime() - tQuery1) / 1000}us n=${result.candidates.size}",
            )
        }
    }


    // ── 密码模式（长按「数字」） ──

    /**
     * 进入密码模式：切到英文小写 26 键，候选栏换成数字条 0-9，底部「数字」键变成「退出」。
     *
     * 做三件事，缺一不可：
     *  1. 先把未上屏的拼音落定（[commitComposing]）：数字是即时上屏，残留拼音会让数字插到
     *     它前面（与数字层点数字同口径，见 `onLetterPressed` 的 LAYER_DIGIT 分支）；
     *  2. 记下进入前的 (语言 / 层 / 大写)，供 [exitPasswordPad] 复原；
     *  3. 强制英文小写 + 字母层：密码是 ASCII 场景，字母层才有 26 键。
     */
    private fun enterPasswordPad() {
        if (passwordPad) return
        commitComposing()
        hidePanelForLayerSwitch()
        passwordPadRestore = Triple(englishMode, layer, capsMode)
        passwordPad = true
        englishMode = true
        capsMode = false
        capsOneShotActive = false
        layer = LAYER_LETTER
        // 与切中英 / 切符号层同一条清理口径：残留预测会在退出后第一次选词时学错词频
        lastPredictions = emptyList()
        lastCommittedWord = ""
        lastCommittedPinyin = ""
        refreshKeyLabels()
        refreshCandidateBar()
        Diagnostics.i(TAG, "密码模式: 进入（英文小写 + 候选栏数字条）")
    }

    /**
     * 退出密码模式并复原进入前的状态。
     *
     * @param restoreLanguage 会话边界传 false：那一刻 IME 已经通过 [configure] 给出了「本输入框该用
     *   中文还是英文」，再拿**上一个输入框**的语言覆盖它才是错的（层与大写仍按用户手选状态复原）。
     */
    private fun exitPasswordPad(restoreLanguage: Boolean = true) {
        if (!passwordPad) return
        val saved = passwordPadRestore
        passwordPad = false
        passwordPadRestore = null
        // 一次性大写的计时态不进密码模式的「复原」三元组：复原只还原锁定本身，
        // 「只生效一次」永远从复位状态重新起步，免得退出后打出第一个字母就无声回小写
        capsOneShotActive = false
        if (saved != null) {
            if (restoreLanguage) englishMode = saved.first
            layer = saved.second
            capsMode = saved.third
        }
        refreshKeyLabels()
        refreshCandidateBar()
        Diagnostics.i(
            TAG,
            "密码模式: 退出" + if (restoreLanguage) "，已复原进入前的语言 / 层 / 大写" else "（会话边界，语言交给新输入框）",
        )
    }

    /**
     * 密码模式的候选栏：0-9 十个数字键（点上屏该数字）。
     *
     * 放在候选栏而不是字母区：这里正是「工具栏」，替换掉候选 / 预测后**键盘高度不变**，
     * 数字与 26 键同屏 —— 密码框不必在字母层与数字层之间来回切。
     * 样式对齐符号分组（同款矩形键面、等宽分栏），数字加粗居中便于点按。
     */
    private fun renderPasswordDigits() {
        showPinyin(null)
        clearCandidateList()
        for (digit in PASSWORD_DIGIT_ORDER) {
            val item = TextView(context).apply {
                text = digit
                textSize = PASSWORD_DIGIT_TEXT_SP
                setTextColor(skinToken(skin.functionGlyph, R.color.text_primary))
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                isClickable = true
                // 无障碍：读数字本身（键面就是数字，无需额外描述）
                contentDescription = digit
                background = xmlKeyBackground(0f)
                setOnClickListener {
                    // 密码模式数字条：与数字层同一组（用户在凭据框里按数字，听感应一致）
                    KeyFeedback.fire(TapSound.G_DIGIT)
                    commitPasswordDigit(digit)
                }
            }
            item.minimumHeight = reuseBlockMinPx()
            viewCandidateList.addView(
                item,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dpFloat(2f).toInt()
                    marginEnd = dpFloat(2f).toInt()
                },
            )
        }
    }

    /**
     * 密码模式的数字键上屏（与数字层同口径）：搜索态进搜索框，否则先落定拼音再即时上屏。
     */
    private fun commitPasswordDigit(digit: String) {
        if (isPanelSearch()) {
            searchPanel?.appendSearch(digit)
            return
        }
        commitComposing()
        listener?.onCommitText(digit)
    }
    private fun symbolPageCount(group: SymbolGroup): Int =
        if (prefs.symbolGridEven || EvenSymbolGrid.isVariableGroup(group)) EvenSymbolGrid.pageCount(group) else group.pages.size

    /** 符号层：候选栏渲染符号分组标签（横向可滚动），点击切换当前符号分组（不滑动切组） */
    private fun renderSymbolGroups() {
        showPinyin(null)
        clearCandidateList()
        val labelSize = 13f // 分组主文本字号（sp）
        for ((idx, group) in symbolGroups.withIndex()) {
            val sel = idx == symbolGroupIndex
            // 矩形按钮 + 主文本 + 选中组的右下角页码小字
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                // 纯矩形（无圆角）+ 填充色带面 alpha（原 key_bg_rect.xml 的几何）
                background = xmlKeyBackground(0f)
                setPadding(dpFloat(8f).toInt(), dpFloat(2f).toInt(), dpFloat(8f).toInt(), dpFloat(2f).toInt())
                isClickable = true
                // 可点击容器必须自报名字（L-764 / L-1276）：焦点与点击都落在这个容器上，
                // 名字里带组名，选中组再带当前页；未选中态交给 isSelected 播报。
                isSelected = sel
                val totalPages = symbolPageCount(group)
                contentDescription = symbolGroupDescription(
                    group.label,
                    sel,
                    symbolPageInGroup.coerceIn(0, (totalPages - 1).coerceAtLeast(0)) + 1,
                    totalPages,
                )
            }
            // 符号分组标签：切分组属「功能切换」组（与符号层入口同一个语义）
            item.setOnClickListener {
                KeyFeedback.fire(TapSound.G_FUNC)
                selectGroup(idx)
            }
            // 主文本（矩形样式，字体放大 30%）
            val label = TextView(context).apply {
                text = group.label
                textSize = labelSize
                setTextColor(
                    if (sel) skinToken(skin.hintRed, R.color.kb_key_hint_red)
                    else skinToken(skin.functionGlyph, R.color.text_primary)
                )
                gravity = android.view.Gravity.CENTER
                // 子文本只是视觉：读屏由父容器的 contentDescription 统一播报，避免重复进焦点
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            item.addView(label, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // 选中组：右下角显示「当前页/总页数」小字
            if (sel) {
                val totalPages = symbolPageCount(group)
                val pageText = TextView(context).apply {
                    text = "${symbolPageInGroup.coerceIn(0, (totalPages - 1).coerceAtLeast(0)) + 1}/$totalPages"
                    textSize = 9f // sp
                    setTextColor(skinToken(skin.functionHint, R.color.text_secondary))
                    gravity = android.view.Gravity.END or android.view.Gravity.BOTTOM
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                item.addView(pageText, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            // 高度同功能按钮：内容与复用块最小高度取大（双行档居中、字体放大不裁）
            item.minimumHeight = reuseBlockMinPx()
            viewCandidateList.addView(item, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpFloat(2f).toInt()
                marginEnd = dpFloat(2f).toInt()
            })
        }
    }

    // ── 符号分组：点击切换（顺序在设置页「符号分组顺序」卡片调整，见 [SymbolOrder]） ──

    /** 切换当前分组（并回到该组第一页） */
    private fun selectGroup(idx: Int) {
        if (symbolGroupIndex == idx || idx !in symbolGroups.indices) return
        symbolGroupIndex = idx
        symbolPageInGroup = 0
        refreshKeyLabels()
        refreshCandidateBar()
        Diagnostics.i(TAG, "符号分组切换: ${symbolGroups[idx].label} (${idx + 1}/${symbolGroups.size})")
    }

    private fun onCandidateSelected(candidate: String) {
        // 选中候选要收起展开态（作者 2026-10-17 指定：选中候选或按 ✕ 都回到一行状态）
        collapseCandidates()
        // 搜索模式：候选上屏路由到剪贴板搜索词（不 commit 宿主）
        if (isPanelSearch()) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "搜索候选: \"$candidate\" (拼音=${composing})")
            searchPanel?.appendSearch(candidate)
            consumePinyin(candidate)
            clearPhraseChain()
            refreshCandidateBar()
            return
        }
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "候选上屏: \"$candidate\" (拼音=${composing})")
        val t9MatchedKey = if (isT9Mode) t9PinyinByCandidate[candidate] else null
        val phraseFull = when {
            shuangpinMode -> Shuangpin.toQuanpin(composing.toString(), scheme)
            isT9Mode -> t9MatchedKey.orEmpty()
            else -> composing.toString()
        }
        val phraseUse = if (isT9Mode) {
            PinyinEngine.Consumption(phraseFull.length, 0)
        } else {
            PinyinEngine.consumption(phraseFull, candidate)
        }
        learnChoice(candidate)          // 用户词频：这是**明确选择**，学习它
        listener?.onCommitText(candidate)
        // 残码重匹配：全部消费才进入智能预测态，否则候选栏立即显示残码的新候选
        val fully = consumePinyin(candidate)
        if (fully) {
            lastCommittedWord = candidate
            lastPredictions = if (predictionsEnabled()) PinyinEngine.predict(candidate) else emptyList()
        } else {
            lastPredictions = emptyList()
        }
        trackPhrase(candidate, phraseFull, phraseUse, fully)
        refreshCandidateBar()
    }

    private fun clearPhraseChain() {
        phraseChain.clear()
        phraseChainStartMs = 0L
    }

    /**
     * 连选成链：同一组合会话内相邻两段（及以上）拼成自造词组。
     * 段键取本段实际消耗的输入音节，不用 truePinyinOf（多音字会造错音）。
     */
    private fun trackPhrase(
        word: String,
        full: String,
        use: PinyinEngine.Consumption,
        fully: Boolean,
    ) {
        if (suppressLearning || englishMode || !prefs.userPhraseEnabled) {
            clearPhraseChain()
            return
        }
        val n = use.quanpinChars
        // 段键取**当前串**从头消费的 n 个字符（选完首字后 composing 已缩短为残码，
        // 旧版用相对原串的绝对偏移会越界误清链 ⇒ 妮皓永远学不到）。
        if (n <= 0 || n > full.length) {
            clearPhraseChain()
            return
        }
        val now = monotonicMs()
        // 超时 / 超长：丢弃旧链，以本段重新起链。
        // ⚠ 清链会把 phraseChainStartMs 归零；必须紧接下面 `isEmpty → now` 重设，
        //   否则 now-0>8000 恒真，之后每次都清链，链永远建不起来（终审发现的隐藏 bug）。
        if (phraseChain.isNotEmpty() && (now - phraseChainStartMs > 8_000L || phraseChain.size >= 8)) {
            clearPhraseChain()
        }
        if (phraseChain.isEmpty()) phraseChainStartMs = now
        phraseChain.addLast(PhraseSegment(word, full.substring(0, n)))
        if (fully) {
            if (phraseChain.size >= 2) {
                UserPhrases.offer(
                    phraseChain.joinToString("") { it.word },
                    phraseChain.joinToString("") { it.key },
                )
            }
            clearPhraseChain()
        }
    }

    /**
     * 只消费候选词实际对应的拼音区间（Pinyin Span），剩余拼音保留在
     * [composing] 中继续参与候选匹配（Residual Pinyin Rematching）。
     *
     * 双拼按键换算：按 [Shuangpin.toQuanpin] 的两键分组，把消费的全拼字符数映射回按键数。
     *
     * @return true 表示拼音已全部消费；false 表示存在残码，候选栏应立即重查
     */
    private fun consumePinyin(candidate: String): Boolean {
        if (isT9Mode && !englishMode) {
            val span = (t9KeySpanByCandidate[candidate] ?: composing.length).coerceIn(1, composing.length.coerceAtLeast(1))
            if (span >= composing.length) {
                composing.clear()
                t9LockedSyllables.clear()
                t9KeySpanByCandidate = emptyMap()
                t9PinyinByCandidate = emptyMap()
                lastT9DisplayPinyin = ""
                return true
            }
            var rem = span
            while (rem > 0 && t9LockedSyllables.isNotEmpty()) {
                val firstDigits = T9Pinyin.digitsOf(t9LockedSyllables[0])
                var step = 0
                var matched = 0
                while (step < composing.length && (composing[step] == '\'' || composing[step] == '1')) step++
                while (step < composing.length && matched < firstDigits.length) {
                    step++
                    matched++
                }
                while (step < composing.length && (composing[step] == '\'' || composing[step] == '1')) step++
                if (step in 1..rem) {
                    rem -= step
                    composing.delete(0, step)
                    t9LockedSyllables.removeAt(0)
                } else {
                    break
                }
            }
            if (rem > 0) {
                composing.delete(0, rem.coerceAtMost(composing.length))
                t9LockedSyllables.clear()
            }
            return composing.isEmpty()
        }
        val fullInput = if (shuangpinMode) Shuangpin.toQuanpin(composing.toString(), scheme) else composing.toString()
        val consumption = PinyinEngine.consumption(fullInput, candidate)
        if (consumption.quanpinChars >= fullInput.length) {
            composing.clear()
            return true
        }
        if (shuangpinMode) {
            // 按 toQuanpin 的两键分组把全拼消费量换回按键数（两个双拼音节可能被重切成一个全拼音节，
            // 不能用「音节数 × 2」，见 Shuangpin.keysForQuanpinChars）
            val keys = Shuangpin.keysForQuanpinChars(composing.toString(), scheme, consumption.quanpinChars)
                .coerceAtMost(composing.length)
            composing.delete(0, keys)
        } else {
            composing.delete(0, consumption.quanpinChars)
        }
        if (Diagnostics.KEY_TRACE) Diagnostics.v(
            TAG,
            "残码保留: 消费=\"${fullInput.take(consumption.quanpinChars)}\" " +
                "剩余拼音=${if (shuangpinMode) Shuangpin.toQuanpin(composing.toString(), scheme) else composing}",
        )
        return false
    }
    /**
     * 候选栏内联提示（词库加载中 / 补全中）。
     *
     * 只是候选栏里的一条文本：不改键盘高度、不弹窗（IME 内禁用 AlertDialog）。
     */
    private fun renderCandidateHint(text: String) {
        clearCandidateList()
        viewCandidateList.addView(
            TextView(context).apply {
                this.text = text
                textSize = 15f
                setTextColor(skinToken(skin.functionHint, R.color.text_secondary))
                setPadding(dp(6), 0, dp(6), 0)
            },
        )
    }

    private fun onPredictionSelected(pred: String) {
        // 与 onCandidateSelected 保持一致：搜索模式下路由到搜索框。
        // 漏掉这个分支的话，搜索态里点预测词会把文本直接提交到宿主输入框（串到聊天内容里）
        if (isPanelSearch()) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "搜索预测: \"$pred\"")
            searchPanel?.appendSearch(pred)
            lastPredictions = emptyList()
            refreshCandidateBar()
            return
        }
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "预测上屏: \"$pred\" (基于 ${lastCommittedWord})")
        // 用户词频：学习完整词（librime 的 UserDictionary 也是按整条 entry 记），
        // 这样「你好」+「吗」→ 记「你好吗」，下次打 nihaoma 它就在前面
        val fullWord = lastCommittedWord + pred
        val predPinyin = PinyinEngine.truePinyinOf(pred).orEmpty()
        // 两段读音必须都拿到才拼：缺一段时宁可按「未知」记空，也不写一条截断的错读音
        val fullPinyin = if (lastCommittedPinyin.isEmpty() || predPinyin.isEmpty()) {
            // 缺任一段就按未知记空：只写后半截会让「词与音节数对不上」，导进词库直接被丢弃
            ""
        } else {
            "$lastCommittedPinyin $predPinyin"
        }
        if (!suppressLearning) {
            // 选择台账记两行：被点的那一节（四海）+ 合并后的整词（五湖四海）。
            // 词频表仍只学整词（排序语义不变），台账是词库原料，两者分开。
            SelectionLedger.record(PinyinEngine.toSimplified(pred), predPinyin)
            // 合并词与 pred 相同（没有前一个词）时不再记第二行，否则同一「词+读音」频次翻倍
            if (fullWord.isNotEmpty() && fullWord != pred) {
                SelectionLedger.record(PinyinEngine.toSimplified(fullWord), fullPinyin)
            }
            PinyinEngine.rememberChoice(fullWord.ifEmpty { pred })
        }
        lastCommittedPinyin = ""
        listener?.onCommitText(pred)
        lastPredictions = emptyList()
        refreshCandidateBar()
    }

    // ── 键面显示 ──

    /**
     * 布局完成后按真实键宽再统一一次键面字号（符号层与字母层）。
     *
     * 键宽要等布局才知道，而首次刷新发生在新视图 `configure()` 里 —— 那时还没测量，
     * `keyViews['q'].width` 是 0，下发的 `PinyinKey.uniformMeasureWidth` 也就是 0
     * ⇒ 字母退回「按**各键自宽**收字号」。而 `refreshKeyLabels` 只在切层 / 换肤 / 外向设置变动时被调，
     * **打字过程中不调**（唯一例外：「大写只生效一次」开启时，点一次大写键后的首个字母会走
     * `releaseCapsOneShot`，那次刷新顺带把本条自愈）：字母层一旦停在这次刷新上，
     * 整场会话都是各键各号，直到切一次层。
     * 符号层每次布局变化都重算；其余层只在「基准键宽与上次刷新时不同」时补一发，补完即停。
     *
     * 差多少：触顶判据 = 字母前进宽 > `FULL_TEXT_FIT_RATIO × (键宽 − 间隙)`，与**渲染出来的键高**
     * 成正比（悬浮窗口还会按行高倍率压缩键高）。按 Roboto 前进宽（W = 0.887em）、density 3.5 /
     * 间隙 2.5dp / 大写且显韵母（−3sp）换算，本机现值是悬浮 80% 宽 ⇒ 键宽 112px：
     *  - 现档（52dp、行高倍率 0.91 ⇒ 渲染键高 ≈166px）：期望字号 ≈72px，W 前进宽 ≈64px
     *    远小于上限 ≈83px ⇒ **不触发**（与真机截图一致；即便按未压缩的 182px 算也不触发）；
     *  - 触顶要渲染键高 > ≈208px（设置页约 65dp；停靠全宽 1440 时键宽 141px、要 ≈74dp）；
     *  - 到 90dp：W 只剩约 0.7 倍同屏字号，q 排另有 4 个宽字母（Q / O / U / P）也过线 ——
     *    键越窄、行高被压得越少，过线的就越多，所以这一条到了 90dp 并不只是「W 一个人小」。
     *
     * 无循环的判据是下面这个标记，不是「本方法不动布局参数」：`refreshKeyLabels` 里
     * 确实有会 `requestLayout` 的调用（`refreshShiftBackground` 的 `setBackground`、
     * `syncNumberRow` 的可见性）：前者自带参数比较，值没变就 return；后者无条件赋值，
     * 靠框架 `View.setFlags` 在值未变时早退。两者稳态都不触发布局；
     * 真触发时那一轮 `changed == false`（帧没变，`View.layout` 不会把 changed 传成 true）直接
     * 返回；即便 changed 为 true，标记也已经等于基准宽 ⇒ 不再重算。收敛在两轮内。
     * （`btnLang.text` 这类**固定宽高的 setText** 只 `invalidate`，不触发布局 —— 别拿它当
     * requestLayout 的例子：`TextView.checkForRelayout` 只在 WRAP_CONTENT 或高度变化时才请求布局。）
     */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!changed) return
        // 基准键宽取 q（第 1 排 10 键，全键盘最窄的一排），见 refreshKeyLabels
        val baseWidth = (keyViews['q']?.width ?: 0).toFloat()
        if (layer == LAYER_SYMBOL || baseWidth != labelBaseWidth) refreshKeyLabels()
    }

    /**
     * 上次 [refreshKeyLabels] 时的基准键宽（像素）：0 = 那次刷新发生在测量之前，
     * 各键只能按自身宽度算字号（见 [onLayout]）。
     */
    private var labelBaseWidth = 0f

    private fun refreshKeyLabels() {
        // 数字行显隐跟「层 / 密码态」走：这两个状态每变一次都会走到这里（切符号 / 切数字层 /
        // 进 / 退密码模式），而且它自己也要按开关与方向面板重判 —— 收在这里就不必在每个切换点
        // 各加一行（漏一处就是「切了数字层仍看到两排数字」）。
        syncNumberRow()
        // 大写锁定激活时强制 26 键全大写英文（不依赖 englishMode），大写优先级最高。
        // 其次看外观页的「26 键常显大写」：只改字形、不改上屏（拼音串本来就是小写），
        // 但**英文模式除外** —— 那里字母就是正文，显示大写而按出来是小写会前后不一致。
        val showUpper = layer == LAYER_LETTER && (capsMode || (prefs.keyLetterUppercase && !englishMode))
        // 全拼模式：字母大字铺满；双拼模式：小字顶置 + 韵母提示；双拼关掉键面提示后同样铺满。
        // 大写键激活：统一全拼大字铺满。
        // 小写英文：统一「双拼切英文」的小字顶置样式（不随来源全拼/双拼变化）。
        // 开关在本帧只读一次并向下传，字母键与分号键不会出现两档错配。
        val showKeyHint = prefs.showKeyHint
        val fullPinyin = KeyHint.fillLetter(
            english = englishMode,
            caps = capsMode,
            shuangpin = shuangpinMode,
            enabled = showKeyHint,
        )
        // 符号层：整页共用一个字号 —— 文字基准取本页最宽的显示标签（否则同页「2 字大、4 字小」），
        // 宽度基准取最窄那一排键（第 1 排 q..p 共 10 键；否则 9 键排的键更宽，同一条标签又算出另一号）
        val uniformSymbolText = if (layer == LAYER_SYMBOL) {
            widestSymbolLabel(currentSymbolMap().values.map(DynamicSymbols::labelOf))
        } else {
            ""
        }
        val uniformSymbolWidth = if (layer == LAYER_SYMBOL) {
            (keyViews['q']?.width ?: 0).toFloat()
        } else {
            0f
        }
        // 字母层同款：铺满字形的宽度收束（见 PinyinKey.FULL_TEXT_FIT_RATIO）也整页同号 ——
        // 基准取最宽字母与最窄一排键（q 所在排），否则 W/M 比 I 先收，同排高低不齐。
        val uniformLetterMeasure = if (layer == LAYER_LETTER) LETTER_FIT_SAMPLE else ""
        val uniformLetterWidth = if (layer == LAYER_LETTER) {
            (keyViews['q']?.width ?: 0).toFloat()
        } else {
            0f
        }
        // 键面提示：仅中文双拼的字母层显示（英文态、大写锁定、关掉开关都不显示）
        val showHint = KeyHint.visible(
            letterLayer = layer == LAYER_LETTER,
            english = englishMode,
            caps = capsMode,
            shuangpin = shuangpinMode,
            enabled = showKeyHint,
        )
        // 字母主字形字号微调（2026-10-09 指定）：大写字形比小写更宽更高，同号更挤，按「有无韵母提示 × 大小写」四档下调：
        //   显示韵母 + A-Z ⇒ −3sp；显示韵母 + a-z ⇒ 不变；
        //   不显示韵母 + A-Z ⇒ −10sp；不显示韵母 + a-z ⇒ −2sp。
        //   2026-10-09 再收 5sp：显韵母关闭时（26 键常态）A-Z 仍嫌撑满，按「当前显示字号 −5」下调。
        // 只调主字形（提示行字号不动、也不加粗 —— 用加粗补偿会让字面变脏）；符号层 / 数字层显式归零。
        // 按 sp 语义换算（乘 scaledDensity）而不是按键高比例：需求是「字号减少 3」，随系统字体缩放才一致。
        val glyphDeltaPx = when {
            showUpper && showHint -> -3f
            showUpper -> -10f
            showHint -> 0f
            else -> -2f
        } * resources.displayMetrics.scaledDensity
        for (c in 'a'..'z') {
            val key = keyViews[c] ?: continue
            key.glyphSizeDeltaPx = if (layer == LAYER_LETTER) glyphDeltaPx else 0f
            key.fullPinyinStyle = fullPinyin && layer == LAYER_LETTER
            // 符号层 / 数字层一律水平 + 垂直居中（不用字母层的小字顶置样式）
            key.uniformMeasureText = if (layer == LAYER_LETTER) uniformLetterMeasure else uniformSymbolText
            key.uniformMeasureWidth = if (layer == LAYER_LETTER) uniformLetterWidth else uniformSymbolWidth
            key.centeredStyle = layer == LAYER_SYMBOL || layer == LAYER_DIGIT
            key.label = when (layer) {
                // 变量组是动态取值：键面只显示短名（去掉标记），上屏时才展开成时间
                LAYER_SYMBOL -> currentSymbolMap()[c]?.let(DynamicSymbols::labelOf) ?: ""
                LAYER_DIGIT -> DIGIT_MAP[c] ?: c.toString()
                else ->
                    if (showUpper) c.uppercaseChar().toString() else c.toString()
            }
            // 空槽键（本页这一格没内容）给读屏一个名字（BUG.md L-1139）：标签的 setter 对空串
            // 一律置 null（免得读出空白），于是它成了「无名按钮」；可点性那边已由 canActivate
            // 关掉，这里补的是「它存在但没内容」这件事。非空标签走 setter 的赋值，不进这个分支。
            if (layer == LAYER_SYMBOL && key.label.isEmpty()) key.contentDescription = TEXT_EMPTY_SLOT
            key.subLabel = if (showHint) shuangpinHint(c) else ""
            // u/i/v 键的 sh/ch/zh 用红色显示在下方（与韵母同区域，追加在后）
            key.subLabelRed = if (showHint) shuangpinRedHint(c) else ""
        }
        refreshSemicolonKey(showKeyHint)
        // 中英切换键：上下两行「中文 / 英文」，把当前语言那一行染成主题紫并加粗。
        // 必须用 SpannableString 做部分着色，拆成两个 TextView 会各自居中，看起来像两个按钮。
        // 字号按 dp 派生（L-1457）：两行各 12dp 才塞得进固定 56dp 的底行；用 sp 时 font 2.0
        // 下两行共 2×24sp，行框比键还高，「英文」下半截被键底裁掉。
        btnLang.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, LANG_LABEL_DP)
        btnLang.maxLines = 2
        btnLang.setLineSpacing(0f, 0.9f)
        btnLang.text = buildLangLabel()
        btnSymbol.text = if (layer == LAYER_SYMBOL) {
            // 已进入符号层，此键的作用是回到字母页，用「返回」比「ABC」更直白。
            // 红色粗体：提示这一键现在切换的是整层（键面已全是符号），样式见 [backLabel]。
            backLabel()
        } else {
            context.getString(R.string.key_symbol)
        }
        btnDigit.text = when {
            // 密码模式：这个键是退出口（点击回进入前的状态，见 exitPasswordPad）
            passwordPad -> TEXT_PASSWORD_EXIT
            // 数字层：与符号层同一条口径 —— 键面已全是数字，此键的作用是回字母页，
            // 用同一枚红色粗体「返回」提示（2026-09-29 统一；原先写的是「ABC」，
            // 同一枚键在两个层里一个说「返回」一个说「ABC」，同一功能两种说法）。
            layer == LAYER_DIGIT -> backLabel()
            else -> context.getString(R.string.key_digit)
        }
        // 退出口必须一眼可见（2026-09-28）：加粗 + 提示红 —— 与候选栏的红色「返回」同一套令牌。
        // 退出后要**还原**成底部功能键的常规样式，否则「数字」两字会一直红着。
        if (passwordPad) {
            btnDigit.setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
            btnDigit.setTextColor(skinToken(skin.hintRed, R.color.kb_key_hint_red))
        } else {
            btnDigit.setTypeface(android.graphics.Typeface.DEFAULT)
            btnDigit.setTextColor(skinToken(skin.functionGlyph, R.color.text_primary))
        }
        // 底部逗号 / 句号：默认拼音态全角（，。）、英文态半角（,.），用户可在「键盘外观自选」页
        // 自定义成任意单字符（中文 / 英文两套分开，见 [Prefs] 的四个标点键）；样式见 applyPunctuationLabel
        applyPunctuationLabel(btnComma, cn = prefs.punctCommaCn, en = prefs.punctCommaEn)
        applyPunctuationLabel(btnPeriod, cn = prefs.punctPeriodCn, en = prefs.punctPeriodEn)
        // 大写锁定：shift 键高亮（背景按设置页的圆角参数动态重建）；
        // 符号层大写键不参与操作：isEnabled=false（无障碍也报「不可用」）+ 置灰，
        // 点击路径另有层守卫（见 bindFunctionKeys），二者互为兜底。
        refreshShiftBackground()
        btnShift.isEnabled = layer != LAYER_SYMBOL
        btnShift.alpha = if (layer == LAYER_SYMBOL) 0.4f else 1f
        // 空格键顶部小字：同步当前输入类型
        updateSpaceHint()
        // 记下本次刷新用的基准键宽（[onLayout] 据此判断要不要在布局后补一次：
        // 测量之前它是 0，各键只能按自身宽度收字号 ⇒ q 排与 a 排字高不齐）
        labelBaseWidth = (keyViews['q']?.width ?: 0).toFloat()
        syncKeyboardContentMode()
    }

    /**
     * 底部逗号 / 句号键的标签与样式（2026-09-28）。
     *
     *  - 字形：拼音态全角（`，` / `。`）、英文态半角（`，` 变 `,`、`。` 变 `.`）——
     *    与点击上屏的字符同源（见 `bindFunctionKeys` 里两个键的 onClick），键面必须跟着变，
     *    否则英文态看到的是全角、打出来却是半角；
     *  - 样式：居中（水平 + 垂直）+ 粗体 + 字号 = 同排功能键基础 13dp + 3 = [PUNCTUATION_TEXT_DP]。
     *    单位是 **dp**（不随 fontScale）：同排的「符号 / 数字」键标也在 XML 里写 13dp，26 键更是
     *    px 自绘 —— 这一行只有一套口径，font_scale 放大时键标不动（L-1457）。
     *    垂直居中的关键是 `includeFontPadding = false`：默认的字体上下留白会让单个标点看起来偏下。
     */
    private fun applyPunctuationLabel(key: TextView, cn: String, en: String) {
        key.text = if (englishMode) en else cn
        key.gravity = android.view.Gravity.CENTER
        key.typeface = android.graphics.Typeface.DEFAULT_BOLD
        key.includeFontPadding = false
        key.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, PUNCTUATION_TEXT_DP)
    }

    /**
     * 层切换键的「返回」标签：红色粗体，与候选栏的红色「返回」、密码模式的「退出」同一套令牌。
     *
     * 用在「键面已经被别的层占满、这一键的作用是回字母页」的两处：符号层（「符号」→「返回」）
     * 与数字层（「数字」→「返回」）。两处**共用同一枚标签**，避免同一功能漂出两种说法
     * （数字层原先写「ABC」，与符号层的「返回」不一致 —— 2026-09-29 统一）。
     *
     * 用 SpannableString 而不是 `setTextColor` / `setTypeface`：键面文本换回普通串时样式自动还原，
     * 省掉「退出这一层时必须记得复原字色 / 字重」的隐性契约（换肤也不受影响，span 优先于 base color）。
     */
    private fun backLabel(): CharSequence =
        android.text.SpannableString(context.getString(R.string.key_back)).apply {
            setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                android.text.style.ForegroundColorSpan(
                    skinToken(skin.hintRed, R.color.kb_key_hint_red)
                ),
                0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

    /**
     * 中英切换键的富文本标签。
     *
     * 上下两行「中文 / 英文」，把当前生效的那一行染成主题紫并加粗，另一行保持普通样式，
     * 一眼就能看出当前处于哪种输入状态。
     */
    private fun buildLangLabel(): CharSequence {
        val cn = "中文"
        val en = "英文"
        val full = "$cn\n$en"
        val active = if (englishMode) en else cn
        val start = full.indexOf(active)
        if (start < 0) return full
        return android.text.SpannableString(full).apply {
            val end = start + active.length
            setSpan(
                android.text.style.ForegroundColorSpan(
                    skinToken(skin.accent, R.color.aurora_purple)),
                start, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                start, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    /** 当前输入类型文案：大写锁定激活时强制「大写英文」，任何方案切换均无效 */
    private fun currentInputTypeLabel(): String = when {
        capsMode -> "大写英文"
        englishMode -> "小写英文"
        shuangpinMode -> "中文双拼"
        isT9Mode -> "9键全拼"
        else -> "中文全拼"
    }

    /**
     * 刷新空格键顶部小字：恒显当前输入类型（[currentInputTypeLabel]）。
     *
     * 键盘只在这里写 `btnSpaceHint`，语音状态反馈由候选栏水柱 / 水波纹与提示文案承接，
     * 空格键面不承载任何语音语义。[btnSpaceHint] 是构造期赋值的非空 val，无需 isInitialized 守卫。
     */
    private fun updateSpaceHint() {
        btnSpaceHint.text = currentInputTypeLabel()
    }

    /** 上滑取消阈值（px）：与语音键盘的麦克风手势共用同一个 dp 值，两个入口手感必须一致 */
    private fun voiceCancelSlidePx(): Float =
        JinnIme.CANCEL_SLIDE_DP * resources.displayMetrics.density

    /**
     * 只复位**键面**：把空格小字还原成输入类型，不动 IME 的录音状态。
     *
     * 两条路径调用它 —— [endVoiceHold]（手势自己收尾）与 `JinnIme.stopRecording`
     * （录音被**外部**终止：录音器报错 / 音频焦点被抢 / 换输入框 / 键盘收起）。
     * 后者原先没人通知这一侧：键面录音态会挂到下一次弹键盘，且 `configure()` 会整盘刷键面；
     * 这里统一收口。
     *
     * 幂等、**不回调** [Listener]：外部终止时再回调一次 `onVoiceHoldEnd` 会二次收尾。
     */
    fun cancelVoiceHold() {
        if (!voiceHoldActive && !voiceHoldCancelArmed) return
        voiceHoldActive = false
        speakTapMode = false
        voiceHoldCancelArmed = false
        updateSpaceHint()
        stopVoiceHoldFeedback()
    }

    private fun startVoiceHoldFeedback() {
        if (candidatesExpanded) {
            collapseCandidates()
            refreshCandidateBar()
        }
        val barContainer = candidateBar as? FrameLayout
        val barH = candidateBar.layoutParams?.height?.takeIf { it > 0 }
            ?: candidateBar.height.takeIf { it > 0 }
            ?: ViewGroup.LayoutParams.WRAP_CONTENT
        val bar = voiceHoldProgressBar ?: barContainer?.let {
            VoiceHoldProgressBar(context).attachTo(it, barH).also { v -> voiceHoldProgressBar = v }
        }
        val cancel = voiceHoldCancelButton ?: barContainer?.let {
            VoiceHoldCancelButton(context).attachTo(it, barH).also { v -> voiceHoldCancelButton = v }
        }
        val padH = contentArea.height.takeIf { it > 0 } ?: viewLetters.height.takeIf { it > 0 } ?: 1
        val ripple = voiceHoldRippleOverlay ?: VoiceHoldRippleOverlay(context).attachTo(contentArea, padH).also {
            voiceHoldRippleOverlay = it
        }
        bar?.setOnClickListener { stopVoiceTapRecording() }
        cancel?.setOnClickListener { cancelVoiceTapRecording() }
        ripple.setOnClickListener { stopVoiceTapRecording() }
        bar?.syncHeight(barH)
        bar?.bringToFront()
        bar?.visibility = View.VISIBLE
        cancel?.syncHeight(barH)
        cancel?.bringToFront()
        ripple.syncHeight(padH)
        ripple.bringToFront()
        val red = skinToken(skin.hintRed, R.color.kb_key_hint_red)
        ripple.start(red)
        voiceHoldModelLabel = SpeechClients.activeModelLabel(prefs)
        voiceHoldStartUptimeMs = SystemClock.uptimeMillis()
        removeCallbacks(voiceHoldTickRunnable)
        updateVoiceHoldFeedback()
        postDelayed(voiceHoldTickRunnable, 100L)
    }

    private fun updateVoiceHoldFeedback() {
        val elapsedSec = ((SystemClock.uptimeMillis() - voiceHoldStartUptimeMs).coerceAtLeast(0L)) / 1000f
        val red = skinToken(skin.hintRed, R.color.kb_key_hint_red)
        val plate = skinToken(skin.plate, R.color.kb_bg)
        voiceHoldProgressBar?.updateState(
            elapsedSec,
            voiceHoldCancelArmed,
            voiceHoldModelLabel,
            red,
            plate,
            speakTapMode,
        )
        voiceHoldCancelButton?.update(speakTapMode, plate)
        voiceHoldRippleOverlay?.update(elapsedSec, voiceHoldCancelArmed, speakTapMode)
    }

    private fun stopVoiceHoldFeedback() {
        removeCallbacks(voiceHoldTickRunnable)
        voiceHoldProgressBar?.setTapMode(false)
        voiceHoldCancelButton?.hide()
        voiceHoldProgressBar?.visibility = View.GONE
        voiceHoldRippleOverlay?.stop()
    }

    /**
     * 连续录音态点按候选栏录音条 / 键区遮罩：立即停止录音并提交当前结果。
     * 只认 [speakTapMode]，按住态（手指未抬）仍由 OnTouchListener 处理。
     */
    private fun stopVoiceTapRecording() {
        if (!voiceHoldActive || !speakTapMode) return
        speakTapMode = false
        endVoiceHold(cancelled = false)
    }

    /**
     * 连续录音态点按录音条右侧「取消」：立即结束录音并丢弃本次识别结果，不上屏。
     * 只认 [speakTapMode]；取消按钮仅在该态可见可点。
     */
    private fun cancelVoiceTapRecording() {
        if (!voiceHoldActive || !speakTapMode) return
        speakTapMode = false
        endVoiceHold(cancelled = true)
    }

    /**
     * 结束语音键按住录音：复位键面小字后通知 IME 收尾（提交或丢弃）。
     *
     * 复位**无条件**做 —— 丢弃路径同样要回到正常键面，否则「上滑取消」会一直挂在那儿，
     * 用户以为键盘卡在录音态。幂等：重复调用（UP 之后又来 CANCEL）不会二次收尾。
     */
    private fun endVoiceHold(cancelled: Boolean) {
        if (!voiceHoldActive) return
        cancelVoiceHold()
        listener?.onVoiceHoldEnd(cancelled)
    }

    /** 分号键上屏（触摸抬起与无障碍激活共用；可见性 / 命中判定由各自入口负责） */
    private fun onSemicolonPressed() {
        composing.append(SEMICOLON_KEY)
        refreshCandidateBar()
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "分号键(ing): 拼音串=$composing")
    }

    /**
     * 分号键触摸：按压态由外部触摸驱动（OnTouchListener 返回 true 后 PinyinKey.onTouchEvent
     * 不再执行），因此这里显式调 setPressedVisual；抬起且命中时走 [onSemicolonPressed] 上屏。
     * 它是搜狗/微软/紫光方案里 `ing` 的韵母键（键面提示见 [refreshSemicolonKey]）。
     */
    private fun handleSemicolonTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                keySemicolon.setPressedVisual(true)
                // 分号键是 `ing` 韵母键，与 26 个字母键同为「文字输入」组
                KeyFeedback.fire(TapSound.G_TEXT)
                return true
            }

            MotionEvent.ACTION_UP -> {
                keySemicolon.setPressedVisual(false)
                // 分号键是全键盘唯一会随状态 GONE 的字母键（切层 / 切中英 / 大写锁定 / 换方案），
                // 而按下后变 GONE 的键仍会收到本次手势的 ACTION_UP（框架对已缓存目标不复检可见性）：
                // 不判可见性就会追加一个「看不见来源」的分号 —— 英文态下拼音串凭空多出 `;`
                if (keySemicolon.visibility != View.VISIBLE) {
                    if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "分号键: 抬起时已隐藏，忽略")
                    return true
                }
                // 命中判定不可省（与字母键一致，见 isInsideKey 的 KDoc）：
                // 手指从 `;` 滑到相邻字母键再抬起时，不应把用户并未按下的分号追加进拼音串。
                if (!isInsideKey(keySemicolon, event)) {
                    if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "分号键: 抬起在键外，忽略")
                    return true
                }
                onSemicolonPressed()
                return true
            }

            // 与字母键一致：多指场景下不复位会让分号键卡在高亮态
            MotionEvent.ACTION_POINTER_DOWN -> {
                keySemicolon.setPressedVisual(true)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                keySemicolon.setPressedVisual(false)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                keySemicolon.setPressedVisual(false)
                return true
            }
        }
        return false
    }

    /**
     * 刷新分号键：只在「当前方案用到分号键 + 字母层 + 非英文 + 非大写锁定」时显示。
     *
     * 键面与字母键同款：主文本 `;`、下方韵母提示（同样取自方案表，因此显示的就是该方案的
     * 键位含义）；提示随 [showKeyHint] 开关收起时改为铺满居中，与字母键一致。
     * 不需要它的方案与符号层/数字层一律 GONE，GONE 不参与测量，
     * 26 键布局与已调好的圆角/间隙参数完全不受影响。
     */
    private fun refreshSemicolonKey(showKeyHint: Boolean) {
        val visible = layer == LAYER_LETTER && !englishMode && !capsMode &&
            Shuangpin.needsSemicolon(scheme)
        keySemicolon.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        keySemicolon.fullPinyinStyle = !showKeyHint
        keySemicolon.centeredStyle = false
        keySemicolon.label = SEMICOLON_KEY.toString()
        keySemicolon.subLabel = if (showKeyHint) scheme.table?.finalHint(SEMICOLON_KEY).orEmpty() else ""
        keySemicolon.subLabelRed = ""
    }

    /**
     * 键面韵母提示（字母键下方的小字）。
     *
     * 不手写键位表，直接从当前方案的码表反推（见 [ShuangpinTable.finalHint]），
     * 因此提示与引擎永远一致，切换方案时自动跟着变。
     * 旧实现是另手写一份 `when` 表，已经漂移出错（'o' 键写成 "ou"，实际应为 o / uo）。
     */
    private fun shuangpinHint(c: Char): String = scheme.table?.finalHint(c).orEmpty()

    /** 键面红色提示：该键承担 zh/ch/sh 中的哪一个（各方案不同：ABC 是 a/e/v、加加是 v/u/i） */
    private fun shuangpinRedHint(c: Char): String =
        scheme.table?.initialOf(c)?.takeIf { it.length > 1 }.orEmpty()

    // ── 功能面板（无候选时展示） ──

    /**
     * 上次构建功能面板时的渲染签名（null = 还没建过）。
     *
     * 见 [renderFunctionPanel] 的复用早退：换输入框时这一排按钮几乎从不变化，重建一次
     * 实测 6.1~13.9ms（真机分段计时），是「换框」耗时里最大的一笔。
     */
    private var candidatePanelBuiltSignature: String? = null

    /**
     * 容器里现在装的是不是 [renderFunctionPanel] 建的那排按钮。
     *
     * 不能拿「容器非空」当判据：候选词、符号分组标签、密码数字条、加载提示都会往同一个容器里塞子视图，
     * 而这些形态一旦落进容器，面板按钮就不在了 —— 只数 childCount 会把它们误判成「按钮还在」，
     * 于是面板不复建，候选栏停在上一形态（符号层切回字母层时最常撞上）。
     * 置真只有一处（面板建完），置假收在 [recycleCandidateViews] —— 它是容器被清空的唯一出口。
     */
    private var candidatePanelLive = false

    /**
     * 功能面板的渲染签名：只收真正影响这一排按钮的状态。
     *
     * 形态（动作排 / 搜索态 / 剪贴板面板）、图库键与翻译键的有无、翻译中、皮肤与面不透明度
     * （按钮底 `xmlKeyBackground()` 与字色都按它们生成）、复用块最小高。任何一项变化都必须重建，
     * 所以这里宁可多收一项，也不要为了省几微秒漏掉一个（漏掉 = 界面停在旧配色 / 旧键集）。
     */
    private fun candidatePanelSignature(): String = buildString(64) {
        append(if (actionPanelExpanded) 'A' else '-')
        append(if (isPanelSearch()) 'S' else '-')
        append(if (clipboardActive) 'C' else '-')
        append(if (hostImageCapable) 'I' else '-')
        append(if (galleryActive) 'G' else '-')
        append(if (prefs.translateEnabled) 'T' else '-')
        append(if (translateInFlight) 'F' else '-')
        append(if (prefs.toolbarDirectionEnabled) 'D' else '-')
        append(if (prefs.toolbarGalleryEnabled) 'L' else '-')
        append(if (prefs.toolbarHideEnabled) 'H' else '-')
        append(if (prefs.voiceInputEnabled) 'V' else '-')
        append('|').append(skin.id)
        append('|').append(keyFaceAlpha)
        append('|').append(reuseBlockMinPx())
    }

    /**
     * 候选栏里那排功能按钮能不能原地留着（见 [renderFunctionPanel] 与 [resetCandidateForm]）。
     *
     * 两个条件缺一不可：容器里装的确实是上次建的按钮（[candidatePanelLive]，否则留下的是候选词 /
     * 符号标签 = 空白或错位的候选栏）、签名与上次构建时一致。
     */
    private fun candidatePanelReusable(): Boolean =
        candidatePanelLive && candidatePanelBuiltSignature == candidatePanelSignature()

    /**
     * 无候选 / 无拼音串 / 无预测时，候选栏切换为功能面板（顺序固定，恒以「收起」结尾）：
     *  - 剪贴板：打开安全剪贴板历史页
     *  - 方向：打开方向控制面板（上下左右/空格/回车/行首/行末）
     *  - 全选：选中输入框全部文本
     *  - 复制：复制选中文本到系统剪贴板
     *  - 粘贴：粘贴剪贴板最新内容
     *  - 翻译：把选中的文字（或按「原文范围」取出的那段文本）译成目标语言；选中时原地替换选区，
     *    没选中时追加在下一行（仅总开关打开时出现，固定位于「收起」左侧）
     *  - 收起：隐藏输入法面板（重新点击输入框再唤醒）—— **恒为最右端**（2026-09-30）
     *
     * 「全拼 / 双拼」切换按钮已于 2026-09-20 移除：输入方案统一在设置页
     * 「输入方案」下拉里改（全拼 + 8 套双拼，全局生效），面板不再承担方案切换。
     *
     * 复用候选栏的 [candidate_list] 区域，高度与候选栏一致（见 [CandidateRows.heightDp]），
     * 不改变键盘整体高度；按钮横向排列，小屏自动可横向滚动。
     */
    private fun renderFunctionPanel() {
        // 26 键用户每次换输入框都会走到这里（无候选态）。内容与配色都没变时**直接复用**既有按钮：
        // 重建这一排按钮实测 6.1~13.9ms（真机分段计时），占换框 configure 的 60% 以上。
        // 复用只需补两处会被外部状态就地改掉的文案（方向 / 图库的「返回」红字），它们都是幂等的
        // 纯文本 setter。签名见 [candidatePanelSignature]，任一项变化都照旧整清重建。
        if (candidatePanelReusable()) {
            setClearButtonVisible(false)
            refreshDirectionButton()
            refreshGalleryButton()
            return
        }
        clearCandidateList()
        candidatePanelBuiltSignature = candidatePanelSignature()
        candidatePanelLive = true
        // 「✕ 清空候选」只在有候选时出现：功能面板（含搜索态「退出搜索」）一律隐藏
        setClearButtonVisible(false)
        // 动作排（长按翻译键展开，2026-10-09）：本帧整条切换为动作排，其余分支全不参与。
        // 注意：renderActionPanel 的定义必须在 buildFunctionButton **之后** —— DocsReferenceTest 用
        //   「renderFunctionPanel → buildFunctionButton」之间的切片解析常驻按钮顺序并与
        //   「功能总览.md」对拍，把动作排定义插进那段切片会污染常驻清单。
        if (actionPanelExpanded) {
            renderActionPanel()
            return
        }
        // 搜索态：功能面板只保留「退出搜索」。
        // 其余按钮都不能出现，历史/收起会打断搜索；而 全选/复制/方向/粘贴 都是
        // 作用于宿主输入框的动作：搜索态下 26 键只作用于搜索框（见 isPanelSearch 的各路由），
        // 面板动作必须一致。「全选」会让退出搜索后的下一次输入替换整段正文，
        // 「粘贴」会把剪贴板正文注入宿主，「方向」会移动宿主光标。
        if (isPanelSearch()) {
            viewCandidateList.addView(buildFunctionButton(
                label = "退出",
                hint = "搜索",
                onClick = {
                    Diagnostics.i(TAG, "功能面板: 退出搜索")
                    hideSearchPanel()
                },
            ))
            // 早退前清掉上帧的按钮引用（2026-10-01，L-228）：`removeAllViews` 只是把视图从
            // 容器摘下来，字段还指着旧按钮 —— `setTranslating` 之后会去改一个已脱离视图树的 View
            translateButtonBox = null
            directionButtonBox = null
            // 图库键是第三个同类字段，早退分支原先漏了它（L-1038）
            galleryButtonBox = null
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "功能面板(搜索态): 退出")
            return
        }
        // 剪贴板面板打开时这个键就是退出口：红色加粗「返回」，点击收起面板回键盘
        // （面板内已不放「返回」，见 ClipboardPanelView.buildUi）
        viewCandidateList.addView(buildFunctionButton(
            label = if (clipboardActive) "返回" else "历史",
            hint = "剪贴板",
            red = clipboardActive,
            onClick = {
                if (clipboardActive) {
                    Diagnostics.i(TAG, "功能面板: 点击剪贴板面板的返回")
                    hideClipboardPanel()
                } else {
                    Diagnostics.i(TAG, "功能面板: 点击剪贴板按钮")
                    listener?.onOpenClipboard()
                }
            },
        ))
        if (prefs.toolbarDirectionEnabled) {
            directionButtonBox = buildFunctionButton(
                label = "方向",
                hint = "控制",
                onClick = {
                    if (directionPanelVisible) hideDirectionPanel() else showDirectionPanel()
                },
            )
            viewCandidateList.addView(directionButtonBox)
            // 面板可能是重建的（候选栏刷新），而方向面板状态仍为激活，立即同步一次文案
            refreshDirectionButton()
        } else {
            directionButtonBox = null
        }
        // 「图库」键（2026-10-07 图库快贴）：宿主声明可接收图片且开关开启时出现
        if (hostImageCapable && prefs.toolbarGalleryEnabled) {
            galleryButtonBox = buildFunctionButton(
                label = "图库",
                hint = "快贴",
                onClick = {
                    if (galleryActive) {
                        Diagnostics.i(TAG, "功能面板: 点击图库面板的返回")
                        hideGalleryPanel()
                    } else {
                        listener?.onOpenGallery()
                    }
                },
            )
            viewCandidateList.addView(galleryButtonBox)
            // 面板可能是重建的（候选栏刷新），而图库面板仍在展开 ⇒ 立即同步一次文案与红字
            refreshGalleryButton()
        } else {
            galleryButtonBox = null
        }
        // 「翻译」键：只由总开关控制（2026-09-30），关掉后这个键不存在。
        // 位置固定在「收起」左侧 —— 顺序恒为 历史/方向/全选/复制/粘贴/[图库]/[翻译]/收起，**「收起」恒为最右端**
        // （2026-09-30 追加，两个键的先后不可颠倒）。
        // 本帧只读一次 translate_enabled（与 refreshCandidateBar 的「同键只读一遍」约定一致）。
        if (prefs.translateEnabled) {
            translateButtonBox = buildFunctionButton(
                label = if (translateInFlight) LABEL_TRANSLATING else LABEL_TRANSLATE,
                // hint 只进 contentDescription（第二行小字早已删）⇒ 可发现性靠设置页说明，别当视觉提示
                hint = "长按更多",
                onLongClick = {
                    when {
                        // 在途：吃掉长按，不给第二个入口。
                        // 注意：在途按钮只被置 isClickable=false（L-764：不能用 isEnabled，读屏会失去状态），
                        //    而 setOnLongClickListener 会把 longClickable 置真 ⇒ 长按仍会触发，必须显式拦。
                        translateInFlight -> true
                        // 剪贴板面板打开：与 IME 侧 requestTranslate 的拦截口径一致（键还在，但点了会被拒）
                        clipboardActive -> true
                        listener?.supportsAiActions() != true -> {
                            // 注意：必须返回 true：返回 false 时抬手会走 onClick ⇒ 用户「长按看看」
                            //    直接发起一次真实（计费）的翻译，与「长按无效」的直觉完全相反。
                            Toast.makeText(context, TEXT_ONLY_OPENAI_ACTIONS, Toast.LENGTH_SHORT).show()
                            true
                        }
                        else -> {
                            actionPanelExpanded = true
                            refreshCandidateBar()   // 重画 → 走展开分支
                            true
                        }
                    }
                },
                // 注意：面板上也记一笔（2026-10-03，L-759）：同面板的「历史 / 方向 / 退出搜索」都有 i 级日志，
                // 唯独翻译键没有 ⇒ 用户报「点了没反应」时，诊断包**证明不了他点过**。
                onClick = {
                    Diagnostics.i("PinyinKeyboardView", "功能面板: 点翻译 inFlight=$translateInFlight")
                    listener?.onTranslate()
                },
            ).also { applyTranslatingVisuals(it, translateInFlight) }
            viewCandidateList.addView(translateButtonBox)
        } else {
            translateButtonBox = null
        }
        if (prefs.voiceInputEnabled) {
            val speakBtn = buildFunctionButton(
                label = "说话",
                hint = "按住",
                onClick = {},
            )
            var speakDownAt = 0L
            var speakStoppingTap = false
            speakBtn.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        if (voiceHoldActive && speakTapMode) {
                            speakStoppingTap = true
                            speakTapMode = false
                            endVoiceHold(cancelled = false)
                            return@setOnTouchListener true
                        }
                        speakStoppingTap = false
                        speakDownAt = SystemClock.uptimeMillis()
                        voiceHoldDownRawY = event.rawY
                        cancelVoiceHold()
                        listener?.onVoicePrepare()
                        if (listener?.canVoice() == true && listener?.onVoiceHoldStart() == true) {
                            voiceHoldActive = true
                            voiceHoldCancelArmed = false
                            speakTapMode = false
                            KeyFeedback.fire(TapSound.G_CONFIRM)
                            startVoiceHoldFeedback()
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (voiceHoldActive && !speakTapMode && !speakStoppingTap) {
                            val armed = voiceHoldDownRawY - event.rawY > voiceCancelSlidePx()
                            if (armed != voiceHoldCancelArmed) {
                                voiceHoldCancelArmed = armed
                                updateSpaceHint()
                                updateVoiceHoldFeedback()
                                listener?.onVoiceHoldUpdate(armed)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        v.isPressed = false
                        if (speakStoppingTap) {
                            speakStoppingTap = false
                            return@setOnTouchListener true
                        }
                        if (voiceHoldActive) {
                            val heldMs = SystemClock.uptimeMillis() - speakDownAt
                            if (heldMs < 350L && !voiceHoldCancelArmed) {
                                speakTapMode = true
                                updateSpaceHint()
                                listener?.onVoiceTapModeEntered()
                                updateVoiceHoldFeedback()
                            } else {
                                speakTapMode = false
                                endVoiceHold(cancelled = voiceHoldCancelArmed)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        speakStoppingTap = false
                        if (voiceHoldActive && !speakTapMode) {
                            endVoiceHold(cancelled = true)
                        }
                        true
                    }
                    else -> false
                }
            }
            viewCandidateList.addView(speakBtn)
        }
        if (prefs.toolbarHideEnabled) {
            viewCandidateList.addView(buildFunctionButton(
                label = "收起",
                hint = "键盘",
                onClick = { listener?.onHideKeyboard() },
            ))
        }
        // 8 键（图库 + 翻译同开）时按钮会被压到标签放不下：weight 均分下 360dp 屏每键内容区
        // 只剩 25dp，而 13sp 的两个汉字约 26dp；容器宽度是 match_parent，横向滚动条这时不介入
        // （L-1010）。内边距从 8dp 收到 4dp，320dp 屏也能给到 28dp。
        if (viewCandidateList.childCount >= PANEL_COMPACT_SLOTS) {
            for (i in 0 until viewCandidateList.childCount) {
                viewCandidateList.getChildAt(i).setPadding(dp(4), dp(4), dp(4), dp(4))
            }
        }
        if (Diagnostics.KEY_TRACE) Diagnostics.v(
            TAG,
            "功能面板(${viewCandidateList.childCount} 按钮): 历史/方向/全选/复制/粘贴" +
                (if (hostImageCapable) "/图库" else "") +
                (if (translateButtonBox != null) "/翻译" else "") + "/收起" +
                "（当前方案=${scheme.displayName}）",
        )
    }

    /**
     * 构建单个功能按钮：候选栏同高，现有键盘风格（深色圆角 + 主文字，主文字恒粗体）。
     *
     * [red] = true 时主文字改用红色提示色（皮肤可覆盖），用于「面板打开态的退出口」，
     * 与「方向」键进入面板后的处理同款（见 [refreshDirectionButton]）。
     */
    private fun buildFunctionButton(
        label: String,
        hint: String,
        red: Boolean = false,
        /**
         * 长按回调（2026-10-09）：返回 true = 吃掉事件（不触发 [onClick]）；
         * 返回 false = 抬手仍会走 [onClick] —— 「长按无效果」的场景**必须**返回 true，
         * 否则用户「长按看看」会直接触发一次真实动作（翻译 = 一次计费请求）。
         */
        onLongClick: (() -> Boolean)? = null,
        onClick: () -> Unit,
    ): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            // key_bg 同款（10dp 圆角），但填充色带面 alpha，功能面板按钮占满候选栏
            background = xmlKeyBackground()
            // 高度取「内容」与复用块最小高度的较大者（见 reuseBlockMinPx 的说明）。
            // 2026-10-21 起候选栏回到单行几何：数字行搬去 26 键区，这里不再需要按形态收缩。
            minimumHeight = reuseBlockMinPx()
            isClickable = true
            isFocusable = true
            // 注意：无障碍：可点击的 ViewGroup 必须自报名字，否则读屏只念得到一个空节点（L-764）
            contentDescription = "$label $hint"
            // 功能面板按钮（历史 / 方向 / 全选 / 复制 / 粘贴 / 图库 / 翻译 / 收起）统一归「功能切换」组：
            // 这里是它们唯一的构建出口，挂一处即全覆盖
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_FUNC)
                onClick()
            }
            // 长按反馈与单击同源：长按后抬手不会再触发 onClick（回调返回 true 时）
            onLongClick?.let { handler ->
                setOnLongClickListener {
                    KeyFeedback.fire(TapSound.G_FUNC)
                    handler()
                }
            }
        }
        // 百分比均分：每个按钮 weight=1，均分候选栏宽度（基础 6 个，图库键按宿主声明增减、翻译键按总开关增减；
        // 到 8 个时内边距在 renderFunctionPanel 里收窄，见 L-1010）
        val lp = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        }
        box.addView(TextView(context).apply {
            text = label
            // 字号按 dp 派生（不随 fontScale）：见 FUNCTION_LABEL_DP 的说明 —— 主标是 13sp 时，
            // font 2.0 下每个按钮的内容宽翻倍，7 键总宽超过屏宽后 HorizontalScrollView 的
            // fillViewport 不再介入（它只在内容比视口窄时补宽），最右的「收起」被推出屏外
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, FUNCTION_LABEL_DP)
            setTextColor(
                if (red) skinToken(skin.hintRed, R.color.kb_key_hint_red)
                else skinToken(skin.functionGlyph, R.color.text_primary),
            )
            setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // 第二行小字（9f 的「控制 / 文本 / 编辑 / 网络 / 快贴」等）已按需求整条去掉：
        // 按钮只留主标一行。hint 不再上屏，但仍进 contentDescription —— 读屏用户听得到
        // 「方向 控制」这种完整语义，视觉上则只剩大字。
        box.layoutParams = lp
        return box
    }

    /**
     * 动作排（长按翻译键展开，2026-10-09）。9 键：8 个动作 + 末尾「返回」红键。
     *
     * 槽位：各键 weight=1 平均分配；内边距统一收到 2dp 兜底窄屏溢出
     * （9 键均分 + 8dp 内边距在 320dp 屏上只剩 ≈15dp 内容区，放不下 13sp 两字）。
     *
     * 注意：定义位置固定在 [buildFunctionButton] **之后**：守卫测试 DocsReferenceTest 先按
     * `substringAfter("private fun renderFunctionPanel()")` 取尾段，再按
     * `substringBefore("private fun buildFunctionButton(")` 截头，用这段切片解析常驻按钮顺序
     * 与《功能总览.md》对拍 —— 插进那段切片会把动作排的 label 算进常驻清单。
     * 注意：本函数只 addView，不得出现 `viewCandidateList.removeAllViews()`（L-809 守卫：字面调用
     *   全仓只允许 1 处，在 recycleCandidateViews 内；清容器由 renderFunctionPanel 开头的
     *   clearCandidateList() 负责）。
     */
    private fun renderActionPanel() {
        // 清掉上帧的按钮引用（与搜索态早退同款）：置 null 后 setTranslating 不会去改已脱离视图树的 View
        translateButtonBox = null
        directionButtonBox = null
        galleryButtonBox = null
        for (action in AiAction.EXPANDABLE) {
            viewCandidateList.addView(buildFunctionButton(
                label = action.label,
                hint = "AI",
                onClick = {
                    Diagnostics.i(TAG, "动作面板: 点击 ${action.id}")
                    actionPanelExpanded = false
                    listener?.onAiAction(action)
                    refreshCandidateBar()   // 显式重画：回到常规面板（不依赖 setTranslating 的时序）
                },
            ))
        }
        // 末尾「返回」红键：只收回，不执行任何动作
        viewCandidateList.addView(buildFunctionButton(
            label = "返回",
            hint = "取消",
            red = true,
            onClick = {
                Diagnostics.i(TAG, "动作面板: 返回")
                actionPanelExpanded = false
                refreshCandidateBar()
            },
        ))
        // 9 键收 2dp（见本函数 KDoc）：4dp 档归 8 键的 PANEL_COMPACT_SLOTS 逻辑，两者不能互相顶替
        for (i in 0 until viewCandidateList.childCount) {
            viewCandidateList.getChildAt(i).setPadding(dp(2), dp(4), dp(2), dp(4))
        }
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "动作面板(${viewCandidateList.childCount} 按钮)")
    }

    /**
     * 建字母区第 0 位的固定数字行（`1`~`0`）—— **只在 init 建一次**，之后只切显隐 / 落高度。
     *
     * 为什么用 [PinyinKey] 而不是 TextView：需求是「三行字母向上长成四行」—— 圆角、间隙、
     * 键高、皮肤、面透明度、按压反馈必须与 qwertyuiop 那一行**逐项同源**。这些参数全部由
     * `PinyinKey` 自绘，换成 TextView 就得把整套外观再抄一遍，两处迟早分叉（这正是重构前
     * 候选栏内嵌数字行「字号 / 行框 / 栏高」互相牵连的成因）。
     *
     * 为什么在代码里建而不是写进 XML：十个键完全同构，写进 XML 就是十份重复；而标签与
     * 无障碍名要跟着 [NumberRowLabels.effective] 一处下发（用户可在符号自定义页改文本，
     * 空槽回落默认数字）。开关关时它仍在视图树里、只是 GONE
     * （不占高度、不参与绘制），见 [syncNumberRow] 与 [restoreLetterRows]。
     *
     * 点击 = 上屏该键的**当前文本**（[TapSound.G_DIGIT]，与数字层同组音效）：
     * 搜索态进搜索词、否则先落定拼音再上屏，与 26 键各条路径同口径（见 [buildNumberRow] 内注释）。
     * 本行不挂 `OnTouchListener`，按压视觉由 `PinyinKey.onTouchEvent` 自己驱动。
     *
     * 线程：主线程（init 与点击回调都在主线程）。
     */
    private fun buildNumberRow() {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        // 键面文本 = [NumberRowLabels.effective]（空槽已在这里填回默认数字 ⇒ 无空槽键）。
        // 默认顺序的真源在模型层（NumberRowLabels.DEFAULT_KEYS），不在这里留一份可变副本。
        val labels = NumberRowLabels.effective(prefs.numberRowLabels)
        for (i in 0 until NumberRowLabels.COUNT) {
            // 先建键、后挂监听：commit 要读 key.label（上屏文本与键面同一来源），
            // 在 apply 块里引用后声明的闭包编译不过。
            val key = PinyinKey(context).apply {
                label = labels[i]
                // 数字 / 符号层的居中口径：不套用字母层的小字顶置样式
                centeredStyle = true
            }
            // 点击 = 即时上屏，与数字层（`onLetterPressed` 的 LAYER_DIGIT）和密码数字条
            // （[commitPasswordDigit]）**同一条口径**，三件事都不能省：
            //  - 搜索态：26 键此刻路由到搜索框，文本也必须进搜索词。不判就会把它 `commit`
            //    给宿主 —— 用户在翻剪贴板历史，正文却被插入字符。
            //  - 有拼音串：`commitText` 会**替换**宿主的 composing 区。不先 [commitComposing]，
            //    打「ni」再点一下，正文只剩刚上屏的那个字（2026-10-21 实测；守卫
            //    `数字行点数字前必须先提交拼音` 按位置钉着）。
            //  - 上屏文本读 **key.label**（而不是构造期的默认数字）：用户把按钮改成「甲」，
            //    点它就得上屏「甲」。读构造期的值会让「改文本」只改外观、不改上屏。
            val commit = {
                KeyFeedback.fire(TapSound.G_DIGIT)
                val text = key.label
                if (isPanelSearch()) {
                    searchPanel?.appendSearch(text)
                } else {
                    commitComposing()
                    listener?.onCommitText(text)
                }
            }
            key.setOnClickListener { commit() }
            // 读屏双击不经过 OnTouchListener，动作必须在这里补一遍（同字母键的做法）
            key.onActivate = { commit() }
            // 10 键等宽权重：与 qwertyuiop 那一行同为 10 列，列宽逐一对齐
            row.addView(key, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            numberRowKeys += key
        }
        // 先按当前键高落高度：init 不走 applyKeyAppearance（那是 configure / refreshAppearance 的路径），
        // 不在这里给值就会以 0 高量出来，首帧看着像「没有这一行」
        val px = (prefs.keyHeightDp * resources.displayMetrics.density).roundToInt()
        viewLetters.addView(
            row, 0, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px),
        )
        numberRow = row
        syncNumberRow()
    }

    /**
     * 就地刷新数字行 10 个键的文本（符号自定义页改完即调；配置备份导入后由
     * [JinnIme.onStartInputView] 补调一次）。
     *
     * **不重建视图**：视图树不变，只改 label —— `PinyinKey.label` 的 setter 已自带
     * `contentDescription` 与 `invalidate()`，读屏名与重绘都跟着走。
     *
     * 与 [applyKeyAppearance] 刻意**不同址**：那是外观参数（圆角 / 间隙 / 键高 / 皮肤 /
     * 面透明度）的下发点，拖滑杆会走；文本与外观无关，塞进去只会多一条
     * 「拖滑杆也重下标签」的假耦合，还把「谁负责标签」拆到四个方法里。
     *
     * 取值口恒为 [NumberRowLabels.effective]：空槽在那一层被填回默认数字，
     * 所以这里落下去的值永不为空（不会出现「按了没反应」的空槽键）。
     *
     * 线程：主线程。
     */
    fun applyNumberRowLabels() {
        if (numberRowKeys.isEmpty()) return
        val labels = NumberRowLabels.effective(prefs.numberRowLabels)
        for (i in numberRowKeys.indices) {
            numberRowKeys[i].label = labels.getOrElse(i) { NumberRowLabels.DEFAULT_KEYS[i] }
        }
    }

    /** 即时刷新 9 键拼音左右两列自定义符号、副符号与行数档位（主线程）。 */
    fun applyT9SideSymbols() {
        t9PinyinPad?.updateSideSymbols(
            T9SideSymbols.effective(prefs.t9SideSymbols),
            prefs.t9SideRows,
            T9SideSymbols.effectiveSub(prefs.t9SideSubSymbols),
        )
    }

    /** 即时重算 9 键左右侧列像素宽：0dp 自动取底栏宽，自定义值钳到总宽 1/3 以内。 */
    fun applyT9ColumnWidths() {
        val pad = t9PinyinPad ?: return
        val density = resources.displayMetrics.density
        val minSidePx = (KeyAppearance.MIN_ACTIVE_T9_COL_DP * density).toInt()
        val totalPx = if (width > 0) width else contentArea.width
        val leftDp = prefs.t9LeftColDp
        val rightDp = prefs.t9RightColDp
        val reqLeftPx = if (leftDp > 0f) (leftDp * density).roundToInt() else btnSymbol.width
        val reqRightPx = if (rightDp > 0f) (rightDp * density).roundToInt() else btnEnter.width
        val (leftPx, rightPx) = KeyAppearance.clampT9SideWidthPx(reqLeftPx, reqRightPx, totalPx, minSidePx)
        pad.applyColumnWidths(leftPx, rightPx)
    }

    /**
     * 数字行显隐（**唯一入口**）：唯一数据源 = [Prefs.numberRowEnabled]，另有三条互斥判据。
     *
     * 四条判据各自对应一处「不挡就同屏」的冲突面：
     *  - 开关关 ⇒ GONE。且是 GONE 而不是 `removeView`：`removeView` 会让「谁把子视图藏了、
     *    谁恢复」这条既有约定多出一个特例（见 [restoreLetterRows]），而 GONE 不参与测量与绘制，
     *    几何上与「没有这一行」完全等价。
     *  - 方向面板展开期间 ⇒ GONE：面板是把字母区各子视图 GONE 后 `addView` 进来的，此刻把这行
     *    点亮就会与九宫格同屏。`refreshAppearance` 可能正好在面板展开时被调用（拖滑杆）。
     *  - 数字层（[LAYER_DIGIT]）⇒ GONE：该层把 26 键整体切成数字，首行 `q..p` 正是 `1`~`0`，
     *    固定在它上面再放一排同样的数字 = 屏幕上是两排一模一样的键（同一个数字有两个位置）。
     *  - 密码模式（`passwordPad`）⇒ GONE：候选栏已换成 0~9 数字条（[renderPasswordDigits]，
     *    它存在的理由就是「数字与 26 键同屏而不改键盘高度」），固定行再排一遍同样是两排重复。
     *    这也回答了「用户主动开的行凭什么被收」：该模式下另有一处等价的数字入口，
     *    重复的一份只会挤掉一行字母的高度，不增加任何能力。
     *
     * 调用点：[buildNumberRow]（建完立即落位）、[applyKeyAppearance]（外观页改完即生效）、
     * [refreshKeyLabels]（层 / 密码态每一次变化都经过它）。
     */
    private fun syncNumberRow() {
        val row = numberRow ?: return
        val visible = prefs.numberRowEnabled && !directionPanelVisible &&
            layer != LAYER_DIGIT && !passwordPad
        row.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * 收起动作排（幂等，2026-10-09）：IME 在会话边界（`JinnIme.cancelTranslate`）与宿主
     * 文本 / 光标变化（`JinnIme.onUpdateSelection`，覆盖英文 / 符号 / 数字层直出上屏）时调用；
     * 键盘内部开面板时也调。换肤**不**调 —— 那会重刷候选栏，展开态原样保留并重渲染。
     */
    fun resetActionPanel() {
        if (!actionPanelExpanded) return
        actionPanelExpanded = false
        refreshCandidateBar()
    }

    /**
     * 就地更新「方向」按钮的文案与颜色。
     *
     * 未进入方向面板时显示「方向 / 控制」；进入后改为红色粗体「返回 / 退出控制」，
     * 让用户一眼看到退出口（该按钮此时的作用就是关闭面板）。
     * 只改两个 TextView 的文本与颜色，不重建整个功能面板。
     */
    private fun refreshDirectionButton() {
        val box = directionButtonBox as? android.view.ViewGroup ?: return
        val active = directionPanelVisible
        val labelView = box.getChildAt(0) as? TextView ?: return
        labelView.text = if (active) "返回" else "方向"
        labelView.setTextColor(
            if (active) skinToken(skin.hintRed, R.color.kb_key_hint_red)
            else skinToken(skin.functionGlyph, R.color.text_primary)
        )
        labelView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        // 小字已删（只留主标）；无障碍名跟着主标走，面板态仍是「返回 退出控制」
        box.contentDescription = if (active) "返回 退出控制" else "方向 控制"
    }

    /**
     * 就地更新「图库」按钮的文案与颜色（[refreshDirectionButton] 的同一套做法）。
     *
     * 未展开时显示「图库 / 快贴」；面板展开后只留一个大号红色粗体「返回」，底部那行小字
     * 整条收掉（需求：退出口一眼可见，不夹带其它信息）。只改两个 TextView，不重建功能面板。
     */
    private fun refreshGalleryButton() {
        val box = galleryButtonBox as? android.view.ViewGroup ?: return
        val active = galleryActive
        val labelView = box.getChildAt(0) as? TextView ?: return
        labelView.text = if (active) "返回" else "图库"
        labelView.setTextColor(
            if (active) skinToken(skin.hintRed, R.color.kb_key_hint_red)
            else skinToken(skin.functionGlyph, R.color.text_primary)
        )
        labelView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        // 小字已删（只留主标）；面板态与静止态都不再需要「整条收掉」那一步
        box.contentDescription = if (active) "返回 退出快贴" else "图库 快贴"
    }

    /**
     * 翻译状态切换（IME 侧发起请求 / 收尾时调用）：就地改按钮文案与可用性，不重建面板。
     *
     * 「翻译中」期间按钮置灰 + 不可点，从 UI 层挡住连点；请求代际校验是 IME 侧的第二道闸门。
     */
    fun setTranslating(on: Boolean) {
        translateInFlight = on
        applyTranslatingVisuals(translateButtonBox, on)
    }

    /**
     * 宿主图片能力变化（IME 在每次 `onStartInputView` 后调用）：功能面板上「图库」键随之增删。
     *
     * 幂等（值没变直接返回）。与 [setTranslating] 的就地改字不同，这个键是**增删**，
     * 只能让候选栏重画一帧（[refreshCandidateBar] 在无候选时即渲染功能面板）。
     */
    fun setHostImageCapable(capable: Boolean) {
        if (hostImageCapable == capable) return
        hostImageCapable = capable
        // 能力翻假要先把面板收掉（L-1034）：图库键是那个面板唯一的退出口，
        // 键被删而面板留着，用户看到的就是「面板盖住字母区、退不出去」。
        // 触发路径是同会话换输入框（宿主声明逐框变化），那条路径不走 onFinishInputView。
        if (!capable && galleryActive) hideGalleryPanel()
        refreshCandidateBar()
    }

    /**
     * 把「翻译中」的视觉状态刷到按钮上（文案 / 可点 / 透明度）。
     *
     * 抽出共用：[renderFunctionPanel] 重建按钮与 [setTranslating] 就地切换必须**同款** ——
     * 否则面板一重建就会出现「文案写着翻译中、按钮却全亮可点」的缝，点下去被 IME 侧
     * 的 in-flight 闸门静默吞掉（用户视角＝按钮没反应）。
     */
    private fun applyTranslatingVisuals(box: View?, on: Boolean) {
        val group = box as? ViewGroup ?: return
        val labelView = group.getChildAt(0) as? TextView ?: return
        labelView.text = if (on) LABEL_TRANSLATING else LABEL_TRANSLATE
        // 注意：不用 isEnabled 表达「在途」（2026-10-03，L-764）：`isEnabled=false` 会把控件从无障碍树里
        // 摘掉 ⇒ 读屏用户在 60~300s 的大模型请求期间既听不到「翻译中」，也失去了这个唯一状态。
        // 改为「不可点 + 半透明」，并把状态写进 contentDescription 与主动播报。
        group.isClickable = !on
        group.isFocusable = true
        group.alpha = if (on) 0.5f else 1f
        // 小字已删：无障碍名直接由主标与状态拼出（原先是 label + 小字文本）
        group.contentDescription = if (on) LABEL_TRANSLATING else "$LABEL_TRANSLATE 网络"
        if (on) group.announceForAccessibility(LABEL_TRANSLATING)
    }

    /**
     * 方向面板内 9 个键按当前皮肤与透明度重刷「面 + 字色」。
     *
     * 面板视图懒加载且复用（[ensureDirectionPanel] 只在首次构建），键面与字色都在构建期取当时的
     * 皮肤色 —— 不重刷的话，换肤色或拖透明度后再次打开仍是上一套配色（2026-09-23 
     * 中心键 ◉ 的激活态底色与字色也会一起过期）。
     */
    private fun applySkinToDirectionPanel(panel: ViewGroup) {
        val glyph = skinToken(skin.functionGlyph, R.color.text_primary)
        for (i in 0 until panel.childCount) {
            val row = panel.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until row.childCount) {
                val child = row.getChildAt(j)
                if (child is TextView) {
                    val accent = child === centerSelectionKey && selectionActive
                    child.background = xmlKeyBackground(useAccent = accent)
                    child.setTextColor(
                        if (accent) KeyboardSkins.accentOnColor(skinToken(skin.accent, R.color.accent))
                        else glyph,
                    )
                } else if (child is android.widget.ImageButton) {
                    child.background = xmlKeyBackground()
                    child.imageTintList = ColorStateList.valueOf(glyph)
                }
            }
        }
    }



    // ── 键盘内方向面板（占 26 键的字母区域） ──

    /** 方向面板根视图（懒加载）；null 表示未构建 */
    private var directionPanel: LinearLayout? = null

    /** 是否处于方向面板模式（字母区被替换） */
    private var directionPanelVisible = false

    /**
     * 候选栏「方向」按钮的引用。
     *
     * 该按钮本身是开关（进入/退出方向面板），但用户进入后往往找不到退出口，
     * 所以进入时把它改成红色粗体的「返回」提示。这里保存引用以便就地更新文案，
     * 不必重建整个功能面板。
     */
    private var directionButtonBox: View? = null

    /**
     * 候选栏「图库」按钮的引用（宿主不声明收图时该键不存在，引用为 null）。
     *
     * 与 [directionButtonBox] 同一个理由：图库面板打开时它要就地变成红色粗体「返回」，
     * 而面板的开关并不重建功能面板 —— [showGalleryPanel] / [hideGalleryPanel] 就地刷新。
     */
    private var galleryButtonBox: View? = null

    /**
     * 候选栏「翻译」按钮的引用（总开关关闭时该键不存在，引用为 null）。
     *
     * 翻译是在途网络请求：按钮要能就地变「翻译中」并置灰（防连点），不重建整个功能面板 ——
     * 与 [refreshDirectionButton] 同款，只改两个 TextView。
     */
    private var translateButtonBox: View? = null

    /**
     * 动作排是否展开（2026-10-09）：长按翻译键进入；任何输入 / 换层 / 面板切换 / 会话边界都会收起
     * （见 [resetActionPanel] 与 [refreshCandidateBar] 的兜底判据）。
     */
    private var actionPanelExpanded = false

    /** 是否有在途翻译请求（本视图的显示态；请求代际校验在 IME 侧，见 JinnIme.startTranslate） */
    private var translateInFlight = false

    /**
     * 宿主是否声明可接收图片（`EditorInfo.contentMimeTypes` 里有以 `image/` 开头的类型）：决定功能面板
     * 「图库」键的显隐。由 IME 每次输入会话推送 —— 声明**逐输入框变化**（微信进聊天页时
     * 先后出现不声明与声明的两个框），跨会话缓存会导致键显示错误。
     */
    private var hostImageCapable = false

    /** 中心拖选开关按钮（●/◉）与当前状态 */
    private var centerSelectionKey: TextView? = null
    private var selectionActive = false

    /** 拖选模式是否激活（由 IME 侧状态机驱动） */
    fun isSelectionActive(): Boolean = selectionActive

    /**
     * IME 侧拖选状态变化时同步中心按钮视觉：
     * ●（普通）→ ◉（激活，加边框高亮），不依赖颜色作为唯一标识。
     */
    fun setSelectionActive(active: Boolean) {
        selectionActive = active
        val key = centerSelectionKey
        key?.text = if (active) "◉" else "●"
        // key_bg 同款（10dp 圆角；原 key_bg_active 同值、已删除），填充色带面 alpha（激活态用强调色）
        key?.background = xmlKeyBackground(useAccent = active)
        // 激活态底色是各皮肤 accent（浅到钛金 #B8C4D6、深到雪原 #3A6EA5）：字色按该色亮度取深/浅，
        // 与 shift 键一致；否则近白字压浅 accent 仅约 1.5:1，等于看不见
        key?.setTextColor(
            if (active) KeyboardSkins.accentOnColor(skinToken(skin.accent, R.color.accent))
            else skinToken(skin.functionGlyph, R.color.text_primary),
        )
        // 激活态下副文字提示（放在按钮文字下方）
        key?.contentDescription = if (active) "文字拖选模式开启" else "文字拖选模式关闭"
    }

    /**
     * 显示方向控制面板：复用 26 键字母区域，候选栏与底部栏保持不变。
     * 面板含：行首/上/行末、左/●拖选开关/右、到开头/下/到末尾（末行走全文跳转，见枚举键位）。
     */
    private fun showDirectionPanel() {
        // 与候选栏的语义一致（2026-10-09）：动作排展开时面板照旧可开，但先把候选栏收回常规态
        resetActionPanel()
        if (directionPanelVisible) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "showDirectionPanel: 已显示，跳过")
            return
        }
        ensureDirectionPanel()
        val panel = directionPanel ?: run {
            Diagnostics.e(TAG, "showDirectionPanel: panel 构建失败")
            return
        }
        // 与剪贴板面板互斥（反向也要做，showClipboardPanel 里已有对称处理）：
        // 剪贴板打开时 viewLetters 整体是 GONE，方向面板加进去根本看不见，
        // 而 directionPanelVisible 已置 true，用户点方向键毫无反应。
        if (clipboardActive) hideClipboardPanel()
        // 图库面板同理，且它是最上层（init 里最后 addView）：不收就是「点了方向键没反应」。
        // 注意：反向由 showGalleryPanel 里那一段负责，两处必须成对（L-1024）。
        hideGalleryPanel()
        // 字母区隐藏，方向面板显示
        Diagnostics.i(TAG, "字母区: 隐藏三行（原因=方向面板显示）")
        for (i in 0 until viewLetters.childCount) {
            viewLetters.getChildAt(i).visibility = View.GONE
        }
        panel.tag = DIRECTION_PANEL_TAG
        viewLetters.addView(panel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        panel.visibility = View.VISIBLE
        directionPanelVisible = true
        // 进入方向面板时重置拖选状态。
        // 必须同时回传 IME：否则视图认为未拖选（中心键画 ●）、IME 仍以为在拖选，
        // 用户点中心键会先「取消」再「激活」，出现「点一次没反应、要点两次」的错位。
        // 当前只有 hideDirectionPanel 会回传，这条路径虽然暂时不可达（面板只能经它隐藏），
        // 但两处不对称迟早会被将来的改动踩到，这里补齐成对称实现。
        selectionActive = false
        listener?.onSelectionModeChanged(false)
        refreshDirectionButton()
        // 面板对象复用：换皮肤 / 改透明度后必须重刷键面与字色（否则仍是上一套配色）。
        // 放在 selectionActive 归零之后：中心键的 ◉/● 底色与字色要和刷新时的状态一致
        applySkinToDirectionPanel(panel)
        syncKeyboardContentMode()
        Diagnostics.i(TAG, "方向面板: 显示（候选栏/底部栏保持）")
    }

    /**
     * 恢复字母区的行（把 viewLetters 的子视图设回 VISIBLE）。
     *
     * 单独抽出来是必须的：原先这段恢复只写在 [hideDirectionPanel] 里，且被
     * `if (!directionPanelVisible) return` 挡在前面，也就是说「字母三行的可见性」完全被那个 flag 托管。
     * 只要有任何路径把三行设成 GONE 而 flag 没置位（或 flag 被清掉却跳过恢复），
     * 三行就会永久失活：键面看着还在，但整块不再响应触摸，而底栏是另一个容器照常可用。
     * 所以这里改成「谁把子视图藏了，恢复时一律无条件恢复」。
     *
     * 注意：唯一的例外是数字行（2026-10-21）：它的显隐归 [syncNumberRow] 管（开关 / 方向面板 /
     * 数字层 / 密码模式四项合判），这里只把**其它**行点亮、再交给它自己裁决。
     * 两个反例都在真机上出现过：无脑 VISIBLE 会让「方向面板收起」变成开关被偷偷打开；
     * 只按开关恢复则会让「数字层收面板」之后同屏两排数字。
     */
    private fun restoreLetterRows() {
        val row = numberRow
        for (i in 0 until viewLetters.childCount) {
            val child = viewLetters.getChildAt(i)
            // 数字行跳过：它由 syncNumberRow 按下文四项判据裁决，不在「无条件恢复」之列
            if (child === row) continue
            child.visibility = View.VISIBLE
        }
        syncNumberRow()
    }

    /**
     * 清掉残留在字母区里的方向面板。
     *
     * 按 tag 识别而不是按下标：字母区现在的子视图是「数字行（可能 GONE）+ 三行字母」，
     * 行数随开关变（3 或 4），任何「按下标 ≥N 一律删」的写法都会在开关切换后误删真键 ——
     * 那是没必要背的风险。面板是运行时 addView 进去的，一旦出现「面板还挂着但 directionPanel
     * 引用已丢」，它就永远留在那儿盖住键区（它排在字母行之后，会先吃到触摸）。
     */
    private fun dropStaleDirectionPanel() {
        for (i in viewLetters.childCount - 1 downTo 0) {
            if (viewLetters.getChildAt(i).tag == DIRECTION_PANEL_TAG) {
                viewLetters.removeViewAt(i)
            }
        }
    }

    /** 恢复 26 键字母布局 */
    fun hideDirectionPanel() {
        if (!directionPanelVisible) {
            // flag 已为 false 时也要把子视图恢复一遍：不能再假设「flag 为 false ⇒ 字母区是好的」。
            // 同时清掉可能残留的方向面板，它 addView 在字母行之后，会盖在键区上面吃触摸。
            directionPanel = null
            centerSelectionKey = null
            dropStaleDirectionPanel()
            restoreLetterRows()
            // 早退也要回传（L-1113）：调用点的契约是「隐藏方向面板即退出拖选态」，
            // 只管激活分支会让契约在「已经隐藏」时失效；`clearSelectionState` 可重复调用。
            listener?.onSelectionModeChanged(false)
            syncKeyboardContentMode()
            return
        }
        directionPanel = null
        centerSelectionKey = null
        dropStaleDirectionPanel()
        // 先落 flag 再恢复行：restoreLetterRows 末尾的 syncNumberRow 要读这个 flag，
        // 顺序反了会让数字行停在 GONE（面板已收、数字行不回来）
        directionPanelVisible = false
        restoreLetterRows()
        selectionActive = false
        // 通知 IME 清除拖选状态（JinnIme 的 anchor/focus 同步重置）
        listener?.onSelectionModeChanged(false)
        refreshDirectionButton()
        syncKeyboardContentMode()
        Diagnostics.i(TAG, "方向面板: 隐藏，恢复字母键盘")
    }

    // ── 键盘内剪贴板面板（占内容区，候选栏/底部栏保持） ──

    /** 当前是否处于剪贴板面板模式（字母区被替换） */
    fun isClipboardActive(): Boolean = clipboardActive

    /** 是否有面板正占着字母区（剪贴板 / 图库任一） */
    fun isPanelActive(): Boolean = clipboardActive || galleryActive

    /**
     * 剪贴板面板是否已开（含「已请求打开、正在等首屏揭示」的 pending 态）。
     * 面板真实状态唯一事实源在本视图；IME 的 BACK / 硬件键闸门都查这里，不再维护镜像字段。
     */
    fun hasClipboardPanelOpen(): Boolean =
        clipboardActive || (pendingPanelReveal != null && pendingPanelKind == PANEL_CLIPBOARD)

    /** 图库面板是否已开（含 pending 态），口径同 [hasClipboardPanelOpen]。 */
    fun hasGalleryPanelOpen(): Boolean =
        galleryActive || (pendingPanelReveal != null && pendingPanelKind == PANEL_GALLERY)

    /** 是否有任何弹出面板打开或待揭示（供硬件键直通闸门）。 */
    fun hasOpenPanelOrPending(): Boolean = hasClipboardPanelOpen() || hasGalleryPanelOpen()

    /** 底排全宽态的历史首选高度（px）：只在量不到字母区实高时兜底，正常路径见 [panelHeightPx] */
    private fun panelPreferredHeightPx(): Int =
        (PANEL_PREFERRED_HEIGHT_DP * 2 * resources.displayMetrics.density).toInt()

    /**
     * 面板可用高度（px）；返回 0 = 不受限（底部全宽态）。
     *
     * 判据只有一条：容器的高度参数是不是确定值。悬浮态由 [JinnIme.applyGeometryToWindow]
     * 把容器写成固定内容高（922−把手 92 = 830），其余形态恒为 WRAP_CONTENT。
     * 不按「是否悬浮」这个布尔量判，是因为窗口真值只有 layoutParams 说得准 ——
     * 旋转、拖动、换档之后布尔量与像素可能不同步，而这里要的正是像素。
     *
     * 扣掉的两块都必须扣：键区顶边的让位（候选栏收起档栏高，也是功能面板所在行）与底排 ——
     * 只扣其中一块，另一样东西照样会被窗口裁掉。
     */
    private fun panelAvailableHeightPx(): Int {
        val parentH = (parent as? View)?.let { it.layoutParams?.height ?: 0 } ?: 0
        if (parentH <= 0) return 0
        val bodyTop = (keyboardBody.layoutParams as? FrameLayout.LayoutParams)?.topMargin
            ?: keyboardBody.top
        val bottomH = bottomRowView()?.let { row ->
            row.layoutParams?.height?.takeIf { it > 0 } ?: row.height
        } ?: 0
        return parentH - bodyTop - bottomH
    }

    /**
     * 面板高度 = 字母区实高 + 底排高：面板打开时连底排（符号/空格/回车）一起盖住，
     * 键盘总高仍与平时一致（底排 GONE 后由面板补上同样高度，不撑高）。
     *
     * 字母区实高在面板未激活时量；面板激活期间用打开时记下的值（此时 contentArea
     * 已是面板高，再量会把底排高度算两遍）。冷启动第一帧还没量到时退回
     * [FloatingKeyboard.panelHeightPx] 夹取的值。
     */
    private fun panelHeightPx(): Int {
        val bottom = bottomRowMeasuredHeightPx()
        if (!isPanelActive()) {
            val letters = naturalLettersHeightPx()
            if (letters > 0) panelLettersHeightPx = letters
        }
        if (panelLettersHeightPx > 0) {
            val target = panelLettersHeightPx + bottom
            val avail = panelAvailableHeightPx()
            return if (avail > 0) target.coerceAtMost(avail + bottom) else target
        }
        return FloatingKeyboard.panelHeightPx(panelPreferredHeightPx(), panelAvailableHeightPx())
    }

    /** 字母区自然高（量不到返回 0） */
    private fun naturalLettersHeightPx(): Int =
        viewLetters.height.takeIf { it > 0 }
            ?: contentArea.height.takeIf { it > 0 }
            ?: 0

    /** 底排（符号/空格/回车）实高（量不到返回 0） */
    private fun bottomRowMeasuredHeightPx(): Int {
        val row = bottomRowView() ?: return 0
        return row.layoutParams?.height?.takeIf { it > 0 } ?: row.height.takeIf { it > 0 } ?: 0
    }

    /** 打开时记下的字母区实高（面板激活期间据此算面板高，避免把底排算两遍） */
    private var panelLettersHeightPx = 0

    /**
     * 容器窗口高变过之后按新的可用高重设面板高度（幂等）。
     *
     * 悬浮态的窗口高会被换档、四角拖动、「回到底部」改写；不重算的话面板要么被新窗口裁掉一截，
     * 要么在窗口变矮后把底排顶出窗外。高度没变时这里一个字节都不写（拖动时每帧都会调）。
     */
    fun refitActivePanelHeight() {
        if (!isPanelActive()) return
        val target = panelHeightPx()
        if (contentArea.layoutParams?.height == target) return
        contentArea.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            target,
        )
        Diagnostics.i(TAG, "面板高度重算: $target（可用 ${panelAvailableHeightPx()}）")
    }

    /** [suspendPanelForMeasure] 起的临时还原是否还没收尾 */
    private var panelSuspendedForMeasure = false

    /**
     * 量自然高前把字母区摆回原位。
     *
     * 面板会把 contentArea 撑成面板态高度，此时量到的「自然高」是 1533 而不是 945；
     * 换档若在面板打开时发生，落盘的百分比就以 1533 为基准 —— 窗口直接涨 44% 且关面板不回收。
     *
     * 只改布局参数与可见性：`clipboardActive` / `galleryActive` 一个都不动。测量是只读操作，
     * 用户看到的仍是面板。
     *
     * @return true = 确实临时还原过，量完必须调 [resumePanelAfterMeasure]
     */
    fun suspendPanelForMeasure(): Boolean {
        if (!isPanelActive()) return false
        panelSuspendedForMeasure = true
        runCatching { restoreLettersLayout() }
            .onFailure { Diagnostics.w(TAG, "测量前还原字母区失败: ${it.message}") }
        return true
    }

    /** 量完自然高把面板摆回去（高度按新的窗口可用高重算） */
    fun resumePanelAfterMeasure() {
        if (!panelSuspendedForMeasure) return
        panelSuspendedForMeasure = false
        runCatching {
            contentArea.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                panelHeightPx(),
            )
            viewLetters.visibility = View.GONE
            bottomRowView()?.visibility = View.GONE
            digitNumpad?.visibility = View.GONE
            t9PinyinPad?.visibility = View.GONE
            (if (clipboardActive) clipboardPanel else galleryPanel)?.visibility = View.VISIBLE
        }.onFailure { Diagnostics.w(TAG, "测量后恢复面板失败: ${it.message}") }
    }

    /**
     * 显示剪贴板面板：候选栏与底部功能行固定不动，面板占用二者之间全部空间。
     *
     * 布局机制（真机验证结论）：
     * - 会修改 layoutParams：contentArea 被改成「字母区 + 底排」实高（底排同时收起，键盘总高不变）
     *   面板 MATCH_PARENT 填满它。固定高度让面板不受 IME 窗口初始测量影响（冷启动稳定）。
     * - viewLetters 实际用 GONE 而非 INVISIBLE：contentArea 已是固定高度，
     *   GONE 不会导致塌缩。
     * - layoutParams 类型必须匹配父容器：contentArea 的父是 LinearLayout
     *   （PinyinKeyboardView 根），面板的父 contentArea 是 FrameLayout。用错
     *   FrameLayout.LayoutParams 会 ClassCastException，曾导致键盘收起循环。
     */
    fun showClipboardPanel() {
        // 动作排与面板互斥（2026-10-09）：面板盖住字母区，动作排留着会让候选栏语义错位
        resetActionPanel()
        Diagnostics.i(TAG, "showClipboardPanel called, clipboardActive=$clipboardActive")
        if (clipboardActive) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "showClipboardPanel: 已显示，跳过")
            return
        }
        // 上一次还没揭示的打开请求作废：新的一次打开说了算（连点、与图库来回切都会撞上）
        cancelPendingPanelReveal()
        try {
            // 与方向面板、顶部搜索面板互斥：搜索面板挂在根布局 index 0（显示时 IME 变高），
            // 剪贴板面板替换字母区，两者同屏时上下两个列表都在，而底栏的空格/退格/回车
            // 仍会被 isPanelSearch() 路由到搜索框，按键实际作用的对象与用户看到的不一致。
            if (directionPanelVisible) hideDirectionPanel()
            hideSearchPanel()
            // 图库面板也要收：它是 init 里最后 addView 的那个，同屏时盖在最上层，
            // 不收就是「点了历史没反应」；键盘上「图库」键也会卡在红色「返回」态（L-1024）
            hideGalleryPanel()

            // contentArea 高度 = 字母区 + 底排实高（底排同时收起，键盘总高不变）。
            // 关键：contentArea 的父是 LinearLayout（PinyinKeyboardView 根），
            // 必须用 LinearLayout.LayoutParams；用 FrameLayout.LayoutParams
            // 会 ClassCastException（键盘收起循环）。
            // 固定确定高度：面板不受 IME 窗口初始测量影响（冷启动稳定）。
            // 悬浮态 / 底部全宽态同一口径：都取字母区实高（[panelHeightPx]）。
            // ⚠ 高度到**揭示那一刻**才算（见 reveal 内）：取数可能等上 PANEL_REVEAL_TIMEOUT_MS，
            //   其间换档 / 拖动 / 旋转改了窗口高，先算的高度就成了旧值（面板要么被裁一截，
            //   要么在底下留一条空白带），且下一次几何变化之前不会自愈。
            // 面板 MATCH_PARENT 填满 contentArea 固定高度。
            // 到这里才建面板（MEM-05）：上面的互斥处理与高度计算都不需要面板存在
            val panel = ensureClipboardPanel()
            panel.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // 取数照常先跑起来（面板此刻还不可见）：首屏就绪或超时后再整块切过去
            panel.onPanelShown()
            val reveal = {
                val panelH = panelHeightPx()
                // 高度与可见性必须**同一帧**改（BUG.md L-1320）：只改高度会先露出空面板一瞬
                contentArea.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    panelH,
                )
                // viewLetters GONE（contentArea 已是固定高度，不塌缩）
                viewLetters.visibility = View.GONE
                // 底排也收起来：面板要把「符号 / 空格 / 回车」那一行一起盖住（面板高度已含它）
                bottomRowView()?.visibility = View.GONE
                panel.visibility = View.VISIBLE
                clipboardActive = true
                syncKeyboardContentMode()
                listener?.onClipboardStateChanged(true)
                // 功能面板的「历史」键此刻要变成红色「返回」（面板内没有退出口了）
                refreshCandidateBar()
                Diagnostics.i(
                    TAG,
                    "剪贴板面板: 显示 panelH=$panelH contentArea=${contentArea.height}",
                )
            }
            if (panel.hasCachedContent()) {
                // 上次打开留下的列表还在（可见性静置时不清）：直接切，不必为一次取数等一帧
                reveal()
            } else {
                panel.onFirstContentReady = { revealSafely(pendingPanelReveal) }
                armPanelReveal(PANEL_CLIPBOARD, reveal)
            }
        } catch (t: Throwable) {
            Diagnostics.e(TAG, "showClipboardPanel 异常: ${t.message}")
            // 异常回滚：上面的代码可能已经隐藏了字母区、显示了面板。
            // 不恢复的话，hideClipboardPanel 又会因 clipboardActive 仍为 false 直接 return，
            // 26 键就永久消失了（只能重启 IME 才能恢复）。
            runCatching { restoreLettersLayout() }
                .onFailure { Diagnostics.e(TAG, "showClipboardPanel 回滚失败: ${it.message}") }
            clipboardActive = false
            listener?.onClipboardStateChanged(false)
        }
    }

    /**
     * 剪贴板面板：首次打开才创建（MEM-05），建完补齐皮肤与键面档。
     *
     * 为什么要补 `applySkin` / `applySurfaceAlpha`：那两项平时由 [syncKeyboardSkin] 与
     * [applyKeyTransparency] 在会话开始时下发，而面板是在那之后才出生的 —— 不补的话，
     * 用户第一次打开面板看到的是默认配色，要等下一次换肤或改透明度才对上。
     */
    private fun ensureClipboardPanel(): ClipboardPanelView {
        clipboardPanel?.let { return it }
        val panel = ClipboardPanelView(context).apply {
            listener = object : ClipboardPanelView.Listener {
                override fun onPaste(text: String): Boolean =
                    this@PinyinKeyboardView.listener?.onPasteText(text) ?: false
                override fun onPasteImage(item: ClipboardDb.Item): Boolean =
                    this@PinyinKeyboardView.listener?.onPasteImage(item) ?: false
                override fun onImageAction(item: ClipboardDb.Item, action: ClipboardImageAction): Boolean =
                    this@PinyinKeyboardView.listener?.onImageAction(item, action) ?: false
                override fun onHint(msg: String) {
                    this@PinyinKeyboardView.listener?.onHint(msg)
                }
                override fun onClose() {
                    hideClipboardPanel()
                }
                override fun onSearch() {
                    // 请求搜索：退出剪贴板（恢复下方 26 键），顶部显示搜索面板
                    hideClipboardPanel()
                    showSearchPanel()
                }
            }
            visibility = View.GONE
        }
        contentArea.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        panel.applySkin(skin)
        panel.applySurfaceAlpha(keyFaceAlpha)
        clipboardPanel = panel
        Diagnostics.i(TAG, "剪贴板面板: 已按需创建")
        return panel
    }

    /** 图库快贴面板：首次打开才创建（MEM-05），补齐说明见 [ensureClipboardPanel] */
    private fun ensureGalleryPanel(): GalleryPanelView {
        galleryPanel?.let { return it }
        val panel = GalleryPanelView(context).apply {
            listener = object : GalleryPanelView.Listener {
                override fun onPick(uri: android.net.Uri) {
                    this@PinyinKeyboardView.listener?.onGalleryImagePicked(uri)
                    // 「自动返回」开着时点一张就回打字键盘（2026-10-07）：
                    // 插入是 IME 侧的独立流程，不依赖面板是否还在，所以这里立即收起即可
                    if (prefs.galleryAutoReturn) {
                        Diagnostics.i(TAG, "图库面板: 自动返回已开，收起面板")
                        hideGalleryPanel()
                    }
                }
                override fun onRebindRequested() {
                    hideGalleryPanel()
                    this@PinyinKeyboardView.listener?.onOpenGallerySettings()
                }
                override fun onSystemPicker() {
                    hideGalleryPanel()
                    // 「文件单选」走系统选择器，不是把面板重开一遍（L-1026）
                    this@PinyinKeyboardView.listener?.onPickFromSystemGallery()
                }
            }
            visibility = View.GONE
        }
        contentArea.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        panel.applySkin(skin)
        panel.applySurfaceAlpha(keyFaceAlpha)
        galleryPanel = panel
        Diagnostics.i(TAG, "图库面板: 已按需创建")
        return panel
    }

    /**
     * 顶部搜索面板：首次打开才创建（MEM-05）。
     *
     * 挂载位置仍是根布局的 index 0（最顶部）—— 显示时 IME 整体高度增加，
     * 隐藏 GONE 后不占空间，不影响 IME 的 relayout 流程。
     */
    private fun ensureSearchPanel(): SearchPanelView {
        searchPanel?.let { return it }
        val panel = SearchPanelView(context).apply {
            listener = object : SearchPanelView.Listener {
                override fun onPaste(text: String): Boolean =
                    this@PinyinKeyboardView.listener?.onPasteText(text) ?: false
                override fun onClose() {
                    hideSearchPanel()
                }
            }
            visibility = View.GONE
        }
        addView(
            panel,
            0,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        panel.applySkin(skin)
        panel.applySurfaceAlpha(keyFaceAlpha)
        searchPanel = panel
        Diagnostics.i(TAG, "顶部搜索面板: 已按需创建")
        return panel
    }

    /**
     * 恢复 26 键字母区布局（关闭面板与异常回滚共用）。
     *
     * contentArea 的父容器是 LinearLayout，layoutParams 必须匹配，
     * 用 FrameLayout.LayoutParams 会 ClassCastException。
     */
    private fun restoreLettersLayout() {
        viewLetters.visibility = View.VISIBLE
        restoreLetterRows()
        // 面板打开时收起来的底排（符号/空格/回车）在这里还原
        bottomRowView()?.visibility = View.VISIBLE
        clipboardPanel?.visibility = View.GONE
        galleryPanel?.visibility = View.GONE
        digitNumpad?.visibility = View.GONE
        t9PinyinPad?.visibility = View.GONE
        contentArea.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        syncKeyboardContentMode()
    }

    private fun styleNineKeyPads() {
        val density = resources.displayMetrics.density
        val rowPx = letterRowHeightOverridePx ?: (prefs.keyHeightDp * density).roundToInt()
        val insetPx = keyInsetPx.roundToInt()
        digitNumpad?.applyStyle(skin, rowPx * 3, keyCornerPx, insetPx, keyFaceAlpha)
        t9PinyinPad?.let { pad ->
            pad.applyStyle(skin, rowPx, keyCornerPx, insetPx, keyFaceAlpha)
            applyT9ColumnWidths()
        }
        evenSymbolPad?.applyStyle(skin, rowPx * 3, keyCornerPx, insetPx, keyFaceAlpha)
    }

    private fun ensureEvenSymbolPad(): EvenSymbolPadView {
        evenSymbolPad?.let { return it }
        val pad = EvenSymbolPadView(
            context = context,
            onCommitSymbol = { text ->
                if (isPanelSearch()) {
                    searchPanel?.appendSearch(text)
                } else {
                    commitComposing()
                    listener?.onCommitText(text)
                }
            },
            onBackspaceStep = { deleteOne() },
            onBackspaceClear = { onTripleBackspace() },
            onSwipePage = { delta ->
                val group = currentSymbolGroup()
                val total = symbolPageCount(group)
                if (total > 1) {
                    val base = symbolPageInGroup.coerceIn(0, total - 1)
                    symbolPageInGroup = (base + delta + total) % total
                    evenSymbolPad?.renderGroup(group, symbolPageInGroup)
                    refreshCandidateBar()
                }
            },
        ).apply { visibility = View.GONE }.attachTo(contentArea)
        evenSymbolPad = pad
        styleNineKeyPads()
        return pad
    }

    private fun ensureDigitNumpad(): DigitNumpadView {
        digitNumpad?.let { return it }
        val pad = DigitNumpadView(
            context = context,
            onCommitDigit = { ch ->
                if (isPanelSearch()) {
                    searchPanel?.appendSearch(ch)
                } else {
                    commitComposing()
                    listener?.onCommitText(ch)
                }
            },
            onBackspaceStep = { deleteOne() },
            onBackspaceClear = { onTripleBackspace() },
            onCalculate = {
                if (isPanelSearch()) {
                    searchPanel?.calculateSearch()
                } else {
                    commitComposing()
                    listener?.onCalculateExpression()
                }
            },
        ).apply { visibility = View.GONE }
        contentArea.addView(
            pad,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        digitNumpad = pad
        styleNineKeyPads()
        return pad
    }

    private fun ensureT9PinyinPad(): T9PinyinPadView {
        t9PinyinPad?.let { return it }
        val pad = T9PinyinPadView(
            context = context,
            onT9DigitTap = { digit -> onT9KeyTapped(digit) },
            onT9DigitLongPress = { digit ->
                val text = digit.toString()
                if (isPanelSearch()) {
                    searchPanel?.appendSearch(text)
                } else {
                    commitComposing()
                    listener?.onCommitText(text)
                }
            },
            onLockSyllable = { syl ->
                if (PinyinEngine.t9IsValidSyllable(syl)) {
                    t9LockedSyllables.add(syl)
                    refreshCandidateBar()
                }
            },
            onUnlockLastSyllable = {
                if (t9LockedSyllables.isNotEmpty()) {
                    t9LockedSyllables.removeAt(t9LockedSyllables.lastIndex)
                    refreshCandidateBar()
                }
            },
            onQuickPunct = { p ->
                if (isPanelSearch()) {
                    searchPanel?.appendSearch(p)
                } else {
                    commitComposing()
                    listener?.onCommitText(p)
                }
            },
            onBackspaceStep = { deleteOne() },
            onBackspaceClear = { onTripleBackspace() },
        ).apply {
            visibility = View.GONE
            updateSideSymbols(
                T9SideSymbols.effective(prefs.t9SideSymbols),
                prefs.t9SideRows,
                T9SideSymbols.effectiveSub(prefs.t9SideSubSymbols),
            )
        }
        contentArea.addView(
            pad,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        t9PinyinPad = pad
        styleNineKeyPads()
        post(syncT9ColumnsTask)
        return pad
    }

    private fun t9LockedSpanInComposing(): Int {
        var cursor = 0
        for (syl in t9LockedSyllables) {
            val sd = T9Pinyin.digitsOf(syl)
            if (sd.isEmpty()) continue
            var p = cursor
            var matched = 0
            while (p < composing.length && (composing[p] == '\'' || composing[p] == '1')) p++
            while (p < composing.length && matched < sd.length) {
                if (composing[p] == '\'' || composing[p] == '1') break
                if (composing[p] != sd[matched]) break
                p++
                matched++
            }
            if (matched != sd.length) break
            while (p < composing.length && (composing[p] == '\'' || composing[p] == '1')) p++
            cursor = p
        }
        return cursor
    }

    private fun deleteOneComposingChar() {
        if (isT9Mode && !englishMode && t9LockedSyllables.isNotEmpty()) {
            val lockedEnd = t9LockedSpanInComposing()
            if (composing.length <= lockedEnd) {
                t9LockedSyllables.removeAt(t9LockedSyllables.lastIndex)
            } else {
                composing.deleteCharAt(composing.length - 1)
            }
        } else {
            composing.deleteCharAt(composing.length - 1)
        }
    }

    private fun onT9KeyTapped(digit: Char) {
        if (digit == '1') {
            if (composing.isEmpty()) {
                val p = prefs.punctCommaCn
                if (isPanelSearch()) {
                    searchPanel?.appendSearch(p)
                } else {
                    commitComposing()
                    listener?.onCommitText(p)
                }
            } else if (composing.last() != '\'' && composing.length < T9Pinyin.MAX_T9_KEYS) {
                composing.append('\'')
                refreshCandidateBar()
            }
            return
        }
        if (composing.length >= T9Pinyin.MAX_T9_KEYS) return
        lastPredictions = emptyList()
        composing.append(digit)
        refreshCandidateBar()
    }

    /** 统一裁决内容区显示：剪贴板/图库 > 方向/密码 > 九宫格数字盘 > 9 键全拼 > 26 键（双拼恒走 26 键） */
    private fun syncKeyboardContentMode() {
        if (!panelSuspendedForMeasure && (clipboardActive || galleryActive)) {
            digitNumpad?.visibility = View.GONE
            t9PinyinPad?.visibility = View.GONE
            evenSymbolPad?.visibility = View.GONE
            viewLetters.visibility = View.GONE
            return
        }
        if (directionPanelVisible || passwordPad) {
            digitNumpad?.visibility = View.GONE
            t9PinyinPad?.visibility = View.GONE
            evenSymbolPad?.visibility = View.GONE
            viewLetters.visibility = View.VISIBLE
            return
        }
        if (layer == LAYER_DIGIT) {
            val pad = ensureDigitNumpad()
            styleNineKeyPads()
            viewLetters.visibility = View.GONE
            t9PinyinPad?.visibility = View.GONE
            evenSymbolPad?.visibility = View.GONE
            pad.visibility = View.VISIBLE
            return
        }
        if (layer == LAYER_SYMBOL) {
            val group = currentSymbolGroup()
            val maxPage = (symbolPageCount(group) - 1).coerceAtLeast(0)
            symbolPageInGroup = symbolPageInGroup.coerceIn(0, maxPage)
            if (prefs.symbolGridEven || EvenSymbolGrid.isVariableGroup(group)) {
                val pad = ensureEvenSymbolPad()
                styleNineKeyPads()
                pad.renderGroup(group, symbolPageInGroup)
                viewLetters.visibility = View.GONE
                digitNumpad?.visibility = View.GONE
                t9PinyinPad?.visibility = View.GONE
                pad.visibility = View.VISIBLE
                return
            }
        }
        if (layer == LAYER_LETTER && isT9Mode && !englishMode && !capsMode) {
            val pad = ensureT9PinyinPad()
            styleNineKeyPads()
            if (composing.isEmpty()) pad.updateSidebar(true, emptyList(), emptyList())
            viewLetters.visibility = View.GONE
            digitNumpad?.visibility = View.GONE
            evenSymbolPad?.visibility = View.GONE
            pad.visibility = View.VISIBLE
            return
        }
        digitNumpad?.visibility = View.GONE
        t9PinyinPad?.visibility = View.GONE
        evenSymbolPad?.visibility = View.GONE
        viewLetters.visibility = View.VISIBLE
    }

    /** 关闭剪贴板面板，恢复 26 键字母布局（contentArea 恢复字母区高度） */
    fun hideClipboardPanel() {
        // 全文覆盖层挂在面板的父容器上，先摘掉（否则恢复字母布局后它会留在键盘上）
        clipboardPanel?.hideFullText()
        // 还没揭示的打开请求一并作废（面板都没亮出来，没有「恢复字母布局」这回事）
        cancelPendingPanelReveal()
        if (!clipboardActive) return
        restoreLettersLayout()
        clipboardActive = false
        syncKeyboardContentMode()
        listener?.onClipboardStateChanged(false)
        // 红色「返回」还原成「历史」
        refreshCandidateBar()
        Diagnostics.i(TAG, "剪贴板面板: 隐藏，恢复字母键盘")
    }

    /**
     * 待揭示的面板显示动作（首屏就绪 / 超时后执行）；见 [armPanelReveal]。
     *
     * 只有一个：「同时打开两个面板」在这套互斥里不存在，新开的那次先 [cancelPendingPanelReveal]。
     * [pendingPanelKind] 标明这一槽等待揭示的是哪个面板，供 IME 查询「逻辑已开、视觉未揭示」。
     */
    private var pendingPanelReveal: (() -> Unit)? = null

    /** 待揭示面板种类（[PANEL_NONE] / [PANEL_CLIPBOARD] / [PANEL_GALLERY]） */
    private var pendingPanelKind = PANEL_NONE

    /** 首屏等待上限：到点还没就绪就照常揭示（面板自己会显示「载入中 / 读取失败」这类状态） */
    private val panelRevealTimeout = Runnable {
        if (pendingPanelReveal != null) {
            Diagnostics.i(TAG, "面板首屏等待超时，先揭示（面板显示自身的载入态）")
        }
        revealSafely(pendingPanelReveal)
    }

    /**
     * 记下「面板怎么切到可见」并按上限起一个超时（BUG.md L-1320）。
     *
     * 面板区是字母区的两倍高：原来把可见性与高度一起改完之后才去取数，于是键盘先长高
     * 432px、面板里还是空的（冷开历史面板整块为空、图库面板只剩表头），要等一次后台
     * 取数 / 解码才有内容 —— 那一瞬就是「输入法的面板全屏化」。现在改成：面板照常准备、
     * 取数也照常先跑，但揭示动作等首屏就绪（或到 [PANEL_REVEAL_TIMEOUT_MS]）再执行，
     * 于是高度变化与首屏内容出现在同一帧里，用户看不到空面板。
     */
    private fun armPanelReveal(kind: Int, reveal: () -> Unit) {
        pendingPanelReveal = reveal
        pendingPanelKind = kind
        postDelayed(panelRevealTimeout, PANEL_REVEAL_TIMEOUT_MS)
    }

    /** 执行待揭示动作（幂等：执行过或没有待办时什么都不做） */
    private fun revealSafely(reveal: (() -> Unit)?) {
        removeCallbacks(panelRevealTimeout)
        pendingPanelReveal = null
        pendingPanelKind = PANEL_NONE
        if (reveal == null) return
        runCatching { reveal() }
            .onFailure { Diagnostics.e(TAG, "面板揭示失败: ${it.message}") }
    }

    /** 作废待揭示的打开请求（收起面板 / 换开另一个面板 / 键盘收起时都要走一次） */
    private fun cancelPendingPanelReveal() {
        removeCallbacks(panelRevealTimeout)
        pendingPanelReveal = null
        pendingPanelKind = PANEL_NONE
        clipboardPanel?.onFirstContentReady = null
        galleryPanel?.onFirstContentReady = null
    }

    /**
     * 展开图库快贴面板：绑定目录（见 [Prefs.galleryTreeUri]）下的图片格子，点一下直接插入。
     *
     * 与 [showClipboardPanel] 同一套机制：字母区让位、contentArea 取固定高度、与其它面板互斥。
     * 目录未绑定或授权失效时面板自己会说明，并给出「去设置里绑定 / 文件单选」两个出口。
     */
    fun showGalleryPanel() {
        if (galleryActive) return
        // 动作排与面板互斥（2026-10-09）：面板盖住字母区，动作排留着会让候选栏语义错位
        resetActionPanel()
        // 未上屏的拼音串先清掉（L-1032）：插入图片走的是 commitContent，不会像 commitText 那样
        // 把它上屏或清掉，留着会在插完图后继续输入时被上屏到图片后面（与 showSearchPanel 同款）
        clearComposingState()
        try {
            if (clipboardActive) hideClipboardPanel()
            cancelPendingPanelReveal()
            if (directionPanelVisible) hideDirectionPanel()
            hideSearchPanel()

            // 高度按窗口实际可用高取（与 showClipboardPanel 同一算式，见 [panelHeightPx]）：
            // 悬浮态写死 1134 会被窗口裁掉一半、底排整排消失。
            // 与剪贴板面板同理，高度在揭示那一刻才算（取数期间窗口可能已改高）
            // 到这里才建面板（MEM-05）
            val panel = ensureGalleryPanel()
            panel.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // 列目录与首图解码先跑起来（面板此刻还不可见）：首屏能看或超时后再揭示。
            // 图库的格子是异步解码的，先把面板亮出来只会看到「有表头、没图」的空块（BUG.md L-1320）
            panel.onPanelShown()
            val reveal = {
                val panelH = panelHeightPx()
                contentArea.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    panelH,
                )
                viewLetters.visibility = View.GONE
                // 底排也收起来：面板要把「符号 / 空格 / 回车」那一行一起盖住（面板高度已含它）
                bottomRowView()?.visibility = View.GONE
                panel.visibility = View.VISIBLE
                galleryActive = true
                syncKeyboardContentMode()
                refreshGalleryButton()
                refreshCandidateBar()
                Diagnostics.i(TAG, "图库面板: 显示 panelH=$panelH")
            }
            panel.onFirstContentReady = { revealSafely(pendingPanelReveal) }
            armPanelReveal(PANEL_GALLERY, reveal)
        } catch (t: Throwable) {
            Diagnostics.e(TAG, "showGalleryPanel 异常: ${t.message}")
            // 与剪贴板面板同款回滚：不回滚会让 26 键永久消失（只能重启 IME 恢复）
            runCatching { restoreLettersLayout() }
                .onFailure { Diagnostics.e(TAG, "showGalleryPanel 回滚失败: ${it.message}") }
            galleryActive = false
        }
    }

    /** 收起图库面板，恢复 26 键字母布局 */
    fun hideGalleryPanel() {
        // 还没揭示的打开请求一并作废（BUG.md L-1321）：面板没亮出来时 galleryActive 仍是 false，
        // 上面那句早退会放行 —— 留着待揭示动作会在 300ms 后把面板自己亮出来（刚点开方向面板、
        // 或键盘已收起时），且 onPanelHidden 没跑 ⇒ 下一会话带着旧目录与格子弹出
        cancelPendingPanelReveal()
        if (!galleryActive) return
        galleryPanel?.onPanelHidden()
        restoreLettersLayout()
        galleryActive = false
        syncKeyboardContentMode()
        refreshGalleryButton()
        refreshCandidateBar()
        Diagnostics.i(TAG, "图库面板: 隐藏，恢复字母键盘")
    }

    // ── 顶部搜索面板（挂在根布局候选栏上方） ──

    /** 是否处于顶部搜索模式 */
    fun isSearchActive(): Boolean = isSearchPanelActive()

    /**
     * 顶部搜索面板是否处于活跃态（MEM-05：面板按需创建，读之前先判存在）。
     *
     * 抽成函数而不是在 [hasActiveOverlay] 的 getter 里写 `?.isActive() == true`：那条 getter
     * 有一条「只读状态、里面不许出现赋值」的守卫，`==` 会被它判成赋值形态。
     */
    private fun isSearchPanelActive(): Boolean = searchPanel?.isActive() == true

    /**
     * 清空拼音输入缓冲与候选 / 预测 / 已上屏词残留。
     *
     * 进入或退出搜索模式时必须调用：残留的拼音串虽不可见却仍然生效，
     * 按退格会先删这些看不见的拼音（要按 N 次才轮到搜索框），
     * 按空格则会把上一次的候选词直接塞进搜索框。
     */
    private fun clearComposingState() {
        if (composing.isEmpty() && lastCandidates.isEmpty() &&
            lastPredictions.isEmpty() && lastCommittedWord.isEmpty() &&
            t9LockedSyllables.isEmpty()
        ) return
        composing.clear()
        t9LockedSyllables.clear()
        t9KeySpanByCandidate = emptyMap()
        t9PinyinByCandidate = emptyMap()
        lastT9DisplayPinyin = ""
        lastCandidates = emptyList()
        lastPredictions = emptyList()
        lastCommittedWord = ""
        lastCommittedPinyin = ""
        clearPhraseChain()
        refreshCandidateBar()
    }

    /** 显示顶部搜索面板：候选栏上方整体高度增加，下方 26 键恢复为可用输入 */
    fun showSearchPanel() {
        // 动作排与面板互斥（2026-10-09）：搜索面板改的是键盘高度与 26 键路由，候选栏不能停在动作排
        resetActionPanel()
        // 与剪贴板面板互斥（BUG.md L-1419）：剪贴板面板占着字母区，且它自己打开搜索时会先收自己；
        // 这里补同款纵向闸，第二个入口进来也不会「搜索框 + 历史列表」同屏、
        // 让底栏按键路由到搜索框而画面还停在列表上。
        if (clipboardActive) hideClipboardPanel()
        // 到这里才建面板（MEM-05）：搜索面板是三个里最轻的，但同样不必为从不用它的用户常驻
        val panel = ensureSearchPanel()
        if (panel.isActive()) return
        clearComposingState()
        panel.visibility = View.VISIBLE
        panel.onShown()
        // 与方向面板互斥：两者同屏时方向键（箭头/复制/粘贴）会落到宿主输入框上，
        // 与「搜索态只作用于搜索框」的前提冲突（同 showClipboardPanel 的对称处理）。
        if (directionPanelVisible) hideDirectionPanel()
        // 同一条口径：图库面板占着字母区且在最上层，不收就盖住搜索的输入区（L-1024）
        hideGalleryPanel()
        // 必须在面板可见之后再刷一次候选栏：clearComposingState 内部那次刷新发生在
        // visibility 置位之前，isPanelSearch() 仍为 false，会渲染出宿主功能面板并残留。
        refreshCandidateBar()
        Diagnostics.i(TAG, "顶部搜索面板: 显示（IME 高度增高）")
    }

    /** 隐藏顶部搜索面板，恢复正常 26 键键盘 */
    fun hideSearchPanel() {
        val panel = searchPanel ?: return
        if (!panel.isActive()) return
        clearComposingState()
        panel.visibility = View.GONE
        panel.onHidden()
        // 对称于显示：置 GONE 之后再刷一次，候选栏从「退出搜索」恢复为常规功能面板
        refreshCandidateBar()
        Diagnostics.i(TAG, "顶部搜索面板: 隐藏")
    }

    /** 构建方向面板（3×3 九宫格，与字母区总高一致） */
    private fun ensureDirectionPanel() {
        if (directionPanel != null) {
            if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "ensureDirectionPanel: 已存在，跳过")
            return
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        // 3 行均分字母区总高：跟随「键高」拖动条 —— 九宫格顶替字母区，高度不一致的话
        // 切到方向面板时键盘会突然变矮或变高（原为固定的 3 × 54dp = 162dp）。
        // 算式见 [directionRowHeightPx]；展开期间键高变了由 [applyDirectionRowHeights] 补
        val rowH = directionRowHeightPx()
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "ensureDirectionPanel: rowH=$rowH")

        // 行1（新增）：全选 复制 粘贴 删除（从候选栏迁入，最右侧复用主面板删除键行为）
        panel.addView(directionRow(rowH, listOf(
            directionActionKey("全选") { listener?.onSelectAll() } to 1f,
            directionActionKey("复制") { listener?.onCopy() } to 1f,
            directionActionKey("粘贴") { listener?.onPasteClipboard() } to 1f,
            directionBackspaceKey() to 1f,
        )))
        // 行2：行首 上 行末
        panel.addView(directionRow(rowH, listOf(
            directionKey("│←", DirectionAction.LINE_START) to 1f,
            directionKey("↑", DirectionAction.UP) to 1f,
            directionKey("→│", DirectionAction.LINE_END) to 1f,
        )))
        // 行3：左 ●(拖选开关) 右
        val center = directionKey("●", DirectionAction.TOGGLE_SELECTION, selectionKey = true)
        centerSelectionKey = center
        panel.addView(directionRow(rowH, listOf(
            directionKey("←", DirectionAction.LEFT) to 1f,
            center to 1f,
            directionKey("→", DirectionAction.RIGHT) to 1f,
        )))
        // 行4：到开头 下 到末尾
        panel.addView(directionRow(rowH, listOf(
            directionKey("到开头", DirectionAction.DOC_START) to 1f,
            directionKey("↓", DirectionAction.DOWN) to 1f,
            directionKey("到末尾", DirectionAction.DOC_END) to 1f,
        )))
        directionPanel = panel
        if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "ensureDirectionPanel: 构建完成 childCount=${panel.childCount}")
    }

    /** 构建一行方向键 */
    private fun directionRow(rowH: Int, items: List<Pair<View, Float>>): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }
        for ((key, weight) in items) {
            row.addView(key, LinearLayout.LayoutParams(0, rowH, weight).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            })
        }
        return row
    }

    /**
     * 构建单个方向键：深色圆角，居中文字。
     * [selectionKey] 为中心拖选开关（●/◉ 双状态），由 [setSelectionActive] 驱动。
     * 无障碍名称（contentDescription）只在 [setSelectionActive] 里设；面板打开时经
     * onSelectionModeChanged(false) 回调回到该方法才会补上。新增不经该回调的创建路径
     * 须显式补设，否则读屏只念到 ●/◉ 符号，与视觉状态不同源。
     */
    /** 构建方向面板顶行删除键：完全复用主面板删除键的点击 / 连删 / 滑出即停 / 双击长按清空逻辑 */
    private fun directionBackspaceKey(): android.widget.ImageButton =
        android.widget.ImageButton(context).apply {
            setImageResource(R.drawable.ic_backspace)
            contentDescription = context.getString(R.string.cd_backspace)
            minimumWidth = 0
            setPadding(dp(8), dp(8), dp(8), dp(8))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            background = xmlKeyBackground()
            imageTintList = ColorStateList.valueOf(skinToken(skin.functionGlyph, R.color.text_primary))
            setOnTouchListener { view, event ->
                val consumed = handleBackspaceTouch(event, view)
                if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                consumed
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"
                    info.isClickable = true
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                        deleteOne()
                        KeyFeedback.fire(TapSound.G_ERASE)
                        return true
                    }
                    return super.performAccessibilityAction(host, action, args)
                }
            }
        }

    /** 构建方向面板顶行动作键（全选 / 复制 / 粘贴），复用功能键外观与音效 */
    private fun directionActionKey(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setTextColor(skinToken(skin.functionGlyph, R.color.text_primary))
            background = xmlKeyBackground()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_FUNC)
                Diagnostics.i(TAG, "方向动作键: $label")
                onClick()
            }
        }

    private fun directionKey(
        label: String,
        action: DirectionAction,
        selectionKey: Boolean = false,
    ): TextView {
        val key = TextView(context).apply {
            text = label
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setTextColor(skinToken(skin.functionGlyph, R.color.text_primary))
            // key_bg 同款（10dp 圆角），填充色带面 alpha
            background = xmlKeyBackground()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                // 方向面板的 9 个键（箭头 / 行首行尾 / 拖选开关 / 复制粘贴）与功能面板同组
                KeyFeedback.fire(TapSound.G_FUNC)
                Diagnostics.i(TAG, "方向按键: $action")
                listener?.onDirectionAction(action)
            }
        }
        if (selectionKey) key.text = if (selectionActive) "◉" else "●"
        return key
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 复用块（功能按钮 / 符号分组标签 / 密码数字条）的最小高度（px）：与当前字号下单行档的整栏高度同值。
     *
     * 实际高度取「内容与本值」的较大者：用 `MATCH_PARENT` 会被双行档的整栏高度拉成瘦高长条，
     * 固定成一个死值又会在系统字体放大时裁掉第二行小字（实测 1.5 倍即已裁）。三处构建点共用本方法，
     * 避免规则漂移；字号由用户参数决定，故跟着 [currentCandidateSp]（本帧值）走。
     *
     * 走 px 派生、与候选栏同一处取值（BUG.md L-1331）：原先用 `dp(singleBarHeightDp(...))` ——
     * 那是「先四舍五入到 dp、再截断到 px」另一条路径，还不含字体缩放，与候选栏实算能差约 2px，
     * 与「与整栏高度同值」的承诺不符。
     */
    private fun reuseBlockMinPx(): Int {
        val dm = resources.displayMetrics
        return CandidateRows.barHeightPx(
            CandidateRows.SINGLE,
            dm.density,
            resources.configuration.fontScale,
            currentCandidateSp,
            currentPinyinSp,
            currentPinyinGapDp,
        )
    }

    /**
     * 视图被移除时的收尾。
     *
     * 必须做：连删是一个自我重排的 55ms 循环（[backspaceRepeatRunnable]），唯一的
     * 停止条件是 ACTION_UP / ACTION_CANCEL 把 [backspaceHeld] 复位，而视图被 detach 时
     * Android 不保证补发 ACTION_CANCEL（移除视图不派发取消事件是已知行为）。
     * 一旦在按住删除键期间视图被销毁（IME 重建输入视图 / 服务销毁 / 宿主收起），循环就
     * 再也停不下来：它永久持有已销毁的视图，并每 55ms 回调一次 [Listener.onBackspace]，
     * 也就是持续给当前输入框发 DEL，用户没碰键盘，字却一直在被删。
     */
    override fun onDetachedFromWindow() {
        stopBackspaceRepeat()
        // 待触发的小写长按转大写也要撤：detach 不保证补发 ACTION_CANCEL，留着会**在视图没了
        // 之后**照样回调 `onCommitText`（把一个大写字母塞进后来的输入框）。
        // 状态按键分槽存放（L-1436），所以要逐个撤。
        cancelAllLongPresses()
        // 撤掉那条 500ms 的铺底诊断：view 已附着时 `postDelayed` 的任务在 detach 后照样会跑，
        // 而那时整棵树尺寸已归零，扫出来的是「一条视图都没有」的假结论 —— 恰好把排查
        // 「透明度不生效」的人带偏；顺带让这棵旧树能尽早回收，不必为空跑的任务再挂 500ms。
        removeCallbacks(backgroundsLogTask)
        removeCallbacks(syncT9ColumnsTask)
        stopVoiceHoldFeedback()
        evenSymbolPad?.stopBackgroundWork()
        // 待揭示的面板请求同理（BUG.md L-1320）：键盘视图被换掉后还去揭示，操作的是旧树，
        // 而且会把 contentArea 的高度改到没人看的视图上
        cancelPendingPanelReveal()
        super.onDetachedFromWindow()
    }

    /**
     * 停掉退格连删循环（含双击后的长按清空），并复位全部触摸态（退格按下态、字母键按住计数、
     * 待触发的长按转大写）。
     * 名字只说了退格，是因为这是它最早的职责；改名会造出新的悬空引用（守卫锚点与本册历史原文都按名引用），
     * 故按既有判例保留旧名，职责以本段为准（命名债的处置见附录 B 的 `B-259`）。
     *
     * detach 之外还要一个入口：[JinnIme.onFinishInputView] 收起键盘时只撤了自己那份退格
     * runnable，本视图这份不归它管。窗口隐藏时若平台没派发 ACTION_CANCEL、且 inputView
     * 被跨会话复用（不 detach），循环会带着 DEL 与敲击反馈一起继续跑到下次触摸；
     * 两处共用同一条清理，避免只堵住一半。
     */
    fun stopBackspaceRepeat() {
        backspaceHandler.removeCallbacksAndMessages(null)
        backspaceHeld = false
        backspaceTapCount = 0
        digitNumpad?.stopBackspaceRepeat()
        t9PinyinPad?.stopBackspaceRepeat()
        evenSymbolPad?.stopBackgroundWork()
        // 按下态也要复位：清理点里的「键盘收起」不保证收到 ACTION_CANCEL（那条路径才会关掉它），
        // 不复位的话退格键会停在按下外观，直到用户再点它一次
        btnBackspace.isPressed = false
        activeBackspaceView?.isPressed = false
        activeBackspaceView = null
        // 字母键的按住态同理（BUG.md L-1442 的第二面）：本函数是「视图被换掉 / 窗口隐藏而
        // 平台没补发 ACTION_CANCEL」的**唯一共享清理点**，计数若留在这里，`hasPressedKey` 会
        // 一直为真 ⇒ 定时换肤每一拍都判「用户按着键」静默延后，直到视图哪天被 detach。
        // 这与本条要修的方向相反：那边怕延后不够，这边怕延后到永远。
        pressedKeyPointers = 0
        // 待触发的小写长按转大写同属「按住态」：收起键盘（onFinishInputView）只走到这里、不 detach，
        // 计时器留着会在键盘收起后照样回调，把一个大写字母塞进当时的输入框。
        cancelAllLongPresses()
    }

    private companion object {

        const val TAG = "PinyinKeyboard"

        /**
         * 面板首屏就绪的等待上限（毫秒）：到点就照常揭示面板（[panelRevealTimeout]）。
         *
         * 取值按「肉眼可感的等待」定：健康库上剪贴板首屏 10~30ms、图库首图解码 50~200ms，
         * 都在这条线内；而目录在云盘 / 大目录时 SAF 列目录可能到秒级 —— 那时不能再等，
         * 得让面板先带着自己的「载入中」状态出现。
         */
        const val PANEL_REVEAL_TIMEOUT_MS = 300L

        /** 待揭示面板种类：无 / 剪贴板 / 图库 */
        const val PANEL_NONE = 0
        const val PANEL_CLIPBOARD = 1
        const val PANEL_GALLERY = 2

        /**
         * 字母层宽度收束的**基准字形**（[PinyinKey.FULL_TEXT_FIT_RATIO]）。
         *
         * 取最宽的大写字母：整排按它收，「I」这类窄字母自然留出更大边距，
         * 但同一排的字号一致（逐键各自量宽会出现同排高低不齐）。
         */
        const val LETTER_FIT_SAMPLE = "W"

        /** 功能面板按钮数达到此值即收窄内边距（8 = 基础 6 + 图库 + 翻译，见 renderFunctionPanel） */
        const val PANEL_COMPACT_SLOTS = 8

        /**
         * 面板兜底高度（dp，两倍系数用在调用点）：量不到字母区实高时才用。
         *
         * 正常路径是「字母区实高 + 底排实高」，见 [panelHeightPx]；悬浮态窗口比它矮时再由
         * [FloatingKeyboard.panelHeightPx] 按窗口可用高收窄。
         */
        const val PANEL_PREFERRED_HEIGHT_DP = 162f

        /**
         * 底排文字与图标内边距的**缩放下限**（相对自然尺寸）。
         *
         * 45% 宽度时底排字号只有 5.85dp（2 字标签退化成灰线，实测已不可读）；0.72 让它停在
         * 约 9.4dp —— 45% 的键宽（约 41dp）仍放得下两字标签，而箭头图标也留得下可见面积。
         */
        const val MIN_BOTTOM_ROW_FACTOR = 0.72f

        /**
         * 候选条目复用池的容量上限（条）：首屏 32 条 + 一次追加 32 条覆盖常见一轮按键，
         * 到顶就不再收，防止长列表滑到底后把几百个视图一直养在池里。
         */
        const val CANDIDATE_VIEW_POOL_MAX = 64

        /**
         * 符号层空槽键的读屏名（BUG.md L-1139）。
         *
         * 不能叫「空」或「空格」：前者信息太少、后者会被听成空格键；「空槽」说的是「这一格没有内容」，
         * 与「按下去会有输出」区分得开。字形仍是空的 —— 这一句只进 contentDescription。
         */
        const val TEXT_EMPTY_SLOT = "空槽"

        /** 功能面板「翻译」键的两种文案（在途请求时切换并置灰防连点） */
        const val LABEL_TRANSLATE = "翻译"

        /**
         * 在途态文案（2026-10-09 由「翻译中」改）：在途的可能是润色 / 提炼等动作，不再是纯翻译。
         */
        const val LABEL_TRANSLATING = "处理中"

        /** 长按翻译键但不支持 AI 动作时的提示（只有 OpenAI 兼容能承载自定义提示词） */
        const val TEXT_ONLY_OPENAI_ACTIONS = "AI 动作仅支持 OpenAI 兼容服务方"

        /**
         * 底部功能行的背景几何：与 XML 对齐，改 XML 时必须同步这里，
         * 空格/回车走 `key_bg.xml`（圆角 10dp）；
         * 其余五个走 `btn_aurora_secondary.xml`（12dp 圆角 + 1dp 描边）。
         * 半透明模式下这几个背景要在运行时重建（XML 颜色带不了动态 alpha）。
         */
        const val KEY_BG_CORNER_DP = 10f
        const val BUTTON_CORNER_DP = 12f
        const val BUTTON_STROKE_DP = 1f

        /**
         * 候选栏**分页渲染**：首屏渲染条数、每次追加条数。
         *
         * 候选数由引擎的 MAX_CHARS(60) 决定上限，真实单字表里 `yi` 有 326 字、
         * 93 个音节超过 60 字，常用音节经常给出满额候选；渲染是「每条一个 TextView」
         * 且每次按键全量重建，一次创建几十个 View 在低端机会掉帧。
         *
         * 早先按固定条数硬截（36）：靠后的候选在滚动区里**根本不存在**（点不到），
         * 且换一个词库规模这个数字就没了依据。现改为分页：首屏
         * [INITIAL_RENDERED_CANDIDATES] 条，用户横滑到末尾（[RENDER_EDGE_DP] 内）时按
         * [RENDERED_CANDIDATES_STEP] 追加，直到候选全部可达 —— 既守住首屏渲染量，
         * 又让任何候选都点得到。仅影响渲染，不影响 [lastCandidates] 中保存的完整候选与上屏行为。
         */
        const val INITIAL_RENDERED_CANDIDATES = 32

        /** 横滑到末尾时每次追加渲染的候选条数（见 [INITIAL_RENDERED_CANDIDATES]） */
        const val RENDERED_CANDIDATES_STEP = 32

        /** 距候选滚动区右端多少 dp 内算「已滑到末尾」，触发追加渲染 */
        const val RENDER_EDGE_DP = 24

        /** 按键命中判定的边界外扩（dp）：贴边点击时手指会有小幅抖动 */
        const val KEY_HIT_PADDING_DP = 8f

        /** 分号键：搜狗 / 微软 / 紫光 方案里 `ing` 的韵母键 */
        const val SEMICOLON_KEY = ';'

        /**
         * 展开 / 收起三角的读屏描述（文案在代码里下发）。
         *
         * 不写具体朝向：展开 / 收起是同一键的两态，读屏念固定名字比念会变的 ▲/▾ 更稳定。
         */
        const val TEXT_EXPAND_DESC = "展开或收起候选栏"

        const val LAYER_LETTER = 0
        const val LAYER_SYMBOL = 1
        const val LAYER_DIGIT = 2

        /**
         * 密码模式下「数字」键改成这个标签（点击即退出，见 [exitPasswordPad]）。
         *
         * 文案写在代码里（与词库页 / 生僻字页 / 模糊音页的 `TEXT_*` 同做法）。
         */
        const val TEXT_PASSWORD_EXIT = "退出"

        /** 密码模式数字条的字号（sp）：比候选正文大一档，密码框里点得更准 */
        const val PASSWORD_DIGIT_TEXT_SP = 18f

        /**
         * 功能面板键标（历史 / 方向 / … 收起）的字号（dp，不随 fontScale）。
         *
         * 键盘面上所有键标一律**按 dp 派生**（= density，不含 fontScale）：26 键的字母 / 韵母 /
         * 符号层字形是 px 自绘（见 [PinyinKey]），本就不随系统字体缩放；同一个键盘里若还有几处
         * 走 sp，font_scale 2.0 时它们会变成 26sp —— 两字标签宽过键宽 ⇒ 折两行、第二行被 56dp
         * 的固定行高裁掉（L-1457）；功能面板的键标总宽超屏后 `fillViewport` 不再介入 ⇒
         * 「收起」被挤出屏外（L-1456）。用 dp：font_scale 1.0 时 dp 与 sp 的换算结果逐像素相同
         * （density == scaledDensity），放大字体时键标保持不变 —— 键盘是固定几何面，放大的应是
         * 候选栏文字，不是键。
         */
        const val FUNCTION_LABEL_DP = 13f

        /** 「中文 / 英文」两行键标的字号（dp，不随 fontScale；两行各 12dp 才塞得进 56dp 行） */
        const val LANG_LABEL_DP = 12f

        /**
         * 底部逗号 / 句号键的字号（dp）＝同排功能键基础字号 13dp（`keyboard_pinyin.xml` 的
         * `key_symbol` / `key_digit`）+ 3（2026-09-28）。
         *
         * 标点是长句 / 密码里最常用的键，要比同排的「符号 / 数字 / 中英」更醒目。
         * 改这里必须同步 `keyboard_pinyin.xml` 里两个键的 `android:textSize`（13dp）与
         * [applyPunctuationLabel] 的 KDoc。
         */
        const val PUNCTUATION_TEXT_DP = 16f
    }
}

/**
 * 密码模式数字条的排列（2026-09-28）：1 放最左、0 放最右、中间 2~9。
 *
 * 不用 `0..9` 的自然序 —— 密码 / 验证码里 1 与 0 是最常点的两个键，放两端更靠近拇指。
 * 顺序是契约：`RecentFixesRegressionTest.密码模式数字条顺序与退出口醒目标记` 直接断言它的取值，
 * 所以放在文件级（internal）而不是私有 companion 里。
 */
internal val PASSWORD_DIGIT_ORDER = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

/**
 * 皮肤覆盖色优先，未定义（null）时回落到 `R.color` 令牌色。键盘视图与面板共用同一套，
 * 使默认皮肤（全部覆盖为 null）与历史配色逐像素一致。
 */
internal fun skinColor(context: android.content.Context, override: Int?, tokenRes: Int): Int =
    override ?: context.getColor(tokenRes)

/**
 * 构建与 `R.drawable.key_bg` 同款（圆角 [cornerDp] + `R.color.key_bg` 填充 + `R.color.key_ripple`
 * 涟漪）的键面背景；[alpha] 只作用于填充色，文字/图标不动（与 [KeyTransparency] 的
 * 「只淡面不淡文字」一致）。
 *
 * 用途：面板里的分类按钮用的是 `key_bg` drawable，带不了动态 alpha，键盘侧的「纯色面」
 * 识别也扫不到它；透明度 > 0 时由面板按当前档重建（见 `ClipboardPanelView.applySurfaceAlpha`）。
 * [cornerDp] 默认值与 `key_bg.xml` 的圆角对齐（改动 XML 时必须同步，与键盘侧的
 * `KEY_BG_CORNER_DP` 同值）。
 */
internal fun buildKeyFaceBackground(
    context: android.content.Context,
    alpha: Float,
    cornerDp: Float = 10f,
    fillColor: Int = context.getColor(R.color.key_bg),
    rippleColor: Int = context.getColor(R.color.key_ripple),
): android.graphics.drawable.Drawable {
    val corner = cornerDp * context.resources.displayMetrics.density
    val content = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        setColor(KeyTransparency.withAlpha(fillColor, alpha))
        cornerRadius = corner
    }
    val mask = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        setColor(android.graphics.Color.WHITE)
        cornerRadius = corner
    }
    return android.graphics.drawable.RippleDrawable(
        android.content.res.ColorStateList.valueOf(rippleColor),
        content,
        mask,
    )
}

/**
 * 圆角纯色面（如 `mic_area_bg`：16dp 圆角的 `surface_hi` 底盘）；[alpha] 只作用于填充色。
 * 与 [buildKeyFaceBackground] 同类，差别是没有涟漪，对应 XML shape 的重建。
 * [cornerDp] 必须与对应 XML 的圆角对齐（改 XML 时必须同步）。
 */
internal fun buildRoundedFaceBackground(context: android.content.Context, colorRes: Int, alpha: Float, cornerDp: Float): android.graphics.drawable.Drawable =
    android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        cornerRadius = cornerDp * context.resources.displayMetrics.density
        setColor(KeyTransparency.withAlpha(context.getColor(colorRes), alpha))
    }

/**
 * 按键命中判定的几何部分（文件级纯函数，便于 JVM 单测；调用方见 `PinyinKeyboardView.isInsideKey`）。
 *
 * - 边界外扩 [pad]（dp 换算后的像素）：贴边点击时手指常有 1~2 像素抖动，
 *   完全不放宽会让边缘键变得难点中；
 * - 取不到布局信息（未测量/已分离，width/height ≤ 0）时返回 true，保守退回
 *   「照常输入」：宁可保留旧行为，也不能因为拿不到坐标而让用户按不出字。
 *
 * 字母键与分号键的 `ACTION_UP` 命中判定共用本函数（分号键曾漏掉该判定，
 * 按下后滑到相邻键抬起仍会上 `;`）。
 */
internal fun isInsideKeyBounds(
    rawX: Float,
    rawY: Float,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    pad: Float,
): Boolean {
    if (width <= 0 || height <= 0) return true
    return rawX >= left - pad &&
        rawX <= left + width + pad &&
        rawY >= top - pad &&
        rawY <= top + height + pad
}

/**
 * 长按转大写是否允许落地（纯函数，便于单测）。
 *
 * 按下时记录 [layerAtDown]，到点再看当前层：中途另一根手指点了符号/数字层后，
 * 同一个物理键位已经不再是字母，长按上屏会插进一个用户根本没按过的字符。
 * 点击侧 ACTION_UP 早有同款判定，这里补齐长按这一条路径。
 */
internal fun longPressCommitAllowed(layerAtDown: Int, currentLayer: Int): Boolean =
    layerAtDown == currentLayer

/**
 * 长按计时期间层是否一次都没换过（纯函数，便于单测）。
 *
 * 层值会切走又切回，代次只增不减；只比层值挡不住这种往返，到点仍会插入大写字母。
 * 命中后不置 consumed，抬手按既有点击路径补小写，不引入新的上屏分支。
 */
internal fun longPressEpochUnchanged(epochAtDown: Long, currentEpoch: Long): Boolean =
    epochAtDown == currentEpoch
