package com.jinn.inputmethod

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.min

    /**
     * 拼音键盘的单个字母键。
     *
     * 布局（对齐主流双拼键盘）：
     *  - 字母置顶：字号按键高 50% 派生（[TEXT_RATIO]），落在上方约 42% 区域（[LETTER_TOP_RATIO]）
     *  - 下方显示双拼韵母提示（如 Q 键 iu、W 键 ia ua），末行贴底（[SUB_BOTTOM_RATIO]）
     *
     * 只负责画一个圆角矩形 + 字母 + 韵母提示，点击/触摸判定交给
     * [PinyinKeyboardView] 统一分发（本类把 press 状态画出来）。
     * 自绘圆角矩形；[MicButton] 是圆形录音键，二者不共用绘制路径。
     * 圆角半径与四边内缩由设置页参数决定（见 [KeyAppearance] 与
     * [setKeyAppearance]），确保与本行的大写键/删除键完全一致。
     * 每个视觉属性 setter 改值后都调用 invalidate() 重绘。
     * 按压面色：默认皮肤取 [faceColorPressed]，皮肤态取 [KeyVisual.pressed]。
     */
    class PinyinKey @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs) {

        private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        /**
         * 复用的字形量度（MEM-21）：`paint.fontMetrics` 每次读都新建一个对象，而整屏 26 键重绘一次
         * 最多要读 5 次（一次重绘上百个短命对象）。`getFontMetrics(fm)` 是有参重载 —— 写进这个实例，零分配。
         *
         * 用法约束：必须在设完 textSize 之后立刻取（每个分支各取一次，不跨分支复用值）——
         * textSize 逐分支变（全拼 / 居中 / 长文本 / 双拼上下两段），旧值会让基线错位。
         */
        private val glyphFm = Paint.FontMetrics()
        private val subFm = Paint.FontMetrics()

        private val colorKey = context.getColor(R.color.kb_key)
        private val colorKeyPressed = context.getColor(R.color.kb_key_pressed)
        private val colorText = context.getColor(R.color.kb_key_text)
        private val colorCorner = context.getColor(R.color.kb_key_hint_red)

        /**
         * 键面填充色（普通 / 按压两态）。
         *
         * 半透明键盘只淡「面」不淡文字：由 [setFaceAlpha] 把 alpha 合进这两个颜色，
         * 绘制路径只取用它们；不透明度 1f 时与 [colorKey] / [colorKeyPressed] 逐位相等。
         */
        private var faceColor = colorKey
        private var faceColorPressed = colorKeyPressed

        /** 当前键面不透明度（1f = 不透明），见 [setFaceAlpha] */
        private var faceAlpha = 1f

        /**
         * 皮肤视觉参数（null = 默认皮肤）。
         *
         * 非空时键面走皮肤绘制路径（渐变 / 描边 / 底边厚度），颜色与 alpha 由
         * [KeyboardSkins.visualFor] 一次算好，本类不再读 Prefs、也不自行合成 alpha；
         * 为空时保持历史路径（[faceColor] + [faceColorPressed]，与半透明键盘逐像素一致）。
         */
        private var visual: KeyVisual? = null

        /**
         * 皮肤渐变 shader 缓存：按「首色 / 次色 / 角度 / 键面尺寸」四个数值字段判据复用。
         *
         * 原来用拼接字符串做 key（每次绘制都分配一个临时字符串），与绘制路径「零分配」的要求相悖。
         */
        private var skinShader: LinearGradient? = null
        private var shaderFace = 0
        private var shaderFace2 = 0
        private var shaderAngle = -1f
        private var shaderW = -1
        private var shaderH = -1

        /** 键帽面矩形：复用一个实例（原实现每次绘制都 new RectF，见 [drawKeyFace]） */
        private val faceRect = RectF()

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }

        /**
         * 套用皮肤（null = 回到默认令牌路径）。
         *
         * 由 [PinyinKeyboardView] 在每次弹键盘、改皮肤、拖动透明度滑杆时统一下发；
         * 参数未变时提前返回（[KeyVisual] 是数据类，结构相等即不重绘）。
         */
        fun applySkin(value: KeyVisual?) {
            if (visual == value) return
            visual = value
            skinShader = null
            invalidate()
        }

        /**
         * 设置键面不透明度（1f = 不透明）：只降填充色，文字与提示色不动。
         * 值没变时提前返回，避免每次弹键盘都触发一次 invalidate。
         */
        fun setFaceAlpha(alpha: Float) {
            val a = alpha.coerceIn(0f, 1f)
            if (a == faceAlpha) return
            faceAlpha = a
            faceColor = KeyTransparency.withAlpha(colorKey, a)
            faceColorPressed = KeyTransparency.withAlpha(colorKeyPressed, a)
            invalidate()
        }

        /**
         * 键面外观：圆角半径 + 四边内缩（像素）。
         *
         * 数值来自 [KeyAppearance] 参数（定义域 圆角 0~48dp / 间隙 0~16dp，见
         * `KeyAppearance.MAX_CORNER_DP` / `MAX_GAP_DP`，`KeyAppearanceTest` 钉着上界），
         * 由 [PinyinKeyboardView] 在初始化与每次弹键盘时统一套用（见
         * `applyKeyAppearance`）。这里刻意不持有默认常量：26 个字母键必须与
         * 同一行的大写键、删除键用同一组数值，任何一处自己写死就会错位。
         *
         * 初值取 [KeyAppearance] 的默认值，保证未被套用时也能正常绘制。
         */
        private var cornerPx = KeyAppearance.DEFAULT_CORNER_DP * resources.displayMetrics.density
        private var insetPx = KeyAppearance.DEFAULT_GAP_DP * resources.displayMetrics.density / 2f

        private val rect = RectF()

        /**
         * 套用键面外观（像素）。数值未变化时直接返回，避免每次弹键盘都无谓重绘。
         *
         * @param cornerPx 圆角半径（像素），0 为直角
         * @param insetPx  四边内缩（像素），等于间隙的一半，相邻两键各缩一半，
         *                 合起来正好是用户设置的间隙宽度
         */
        fun setKeyAppearance(cornerPx: Float, insetPx: Float) {
            if (this.cornerPx == cornerPx && this.insetPx == insetPx) return
            this.cornerPx = cornerPx
            this.insetPx = insetPx
            invalidate()
        }

        /** 主显示：大写字母。改动即重绘：与其它样式属性一致，别让它成为「改了不刷新」的例外 */
        var label: String = ""
            set(value) {
                field = value
                // 朗读键面 = 字母 + 绘制同源双拼提示（L-1128）；空标签交给视图层空槽描述
                contentDescription =
                    if (value.isEmpty()) null else keyDescription(value, cachedNormalLines, cachedRedLines)
                invalidate()
            }

        /**
         * 符号层样式：一律水平 + 垂直居中。
         *
         * 符号层不再沿用字母层「小字顶置 + 下方提示」的排版，符号是独立内容，
         * 顶置会显得偏上、且短符号（如「if」）与长关键字看起来不一致。
         * 长文本仍按可用宽度收缩字号（见 onDraw）。
         */
        var centeredStyle: Boolean = false
            set(value) {
                field = value
                invalidate()
            }

        /**
         * 字号统一度量的基准文本：符号层取本页最宽标签（`widestSymbolLabel`），字母层取最宽字母。
         *
         * 见 `PinyinKeyboardView.refreshKeyLabels`。空串 = 按自己的标签算字号。
         * 旧行为下同一页里 2 字标签与 4 字标签会各算各的字号，看起来「一大一小」；
         * 非空时本键字号一律按这段文本来算 ⇒ 整页同号，且仍不会溢出按键（按可用宽度算字号）。
         */
        var uniformMeasureText: String = ""
            set(value) {
                field = value
                invalidate()
            }

        /**
         * 字号统一度量的基准键宽（像素），字母层与符号层共用，见 `PinyinKeyboardView.refreshKeyLabels`。
         *
         * 0 = 按本键宽度算。不传基准宽度时，同一页里 9 键排比 10 键排宽，
         * 同一条标签会各自算出不同字号（实测墨高 25px vs 22px）。
         * 基准由视图在 [PinyinKeyboardView.onLayout] 拿到真实键宽后下发，据此补算字号。
         */
        var uniformMeasureWidth: Float = 0f
            set(value) {
                field = value
                invalidate()
            }

        /**
         * 双拼韵母提示（键下方，普通色）。多行用 `\n` 分隔，紧凑排列、末行贴底。
         * 行数由 [ShuangpinTable.finalHint] 保证（含红色行合计 ≤2 行，如 Y 键 ing / uai 两行）。
         */
        var subLabel: String = ""
            set(value) {
                field = value
                cachedNormalLines = splitHintLines(value)
                if (label.isNotEmpty()) {
                    contentDescription = keyDescription(label, cachedNormalLines, cachedRedLines)
                }
                invalidate()
            }

        /**
         * 双拼红色提示（键下方，追加在 [subLabel] 之后）。默认自然码下用于 u/i/v 键的 sh/ch/zh。
         * 多行用 `\n` 分隔。
         */
        var subLabelRed: String = ""
            set(value) {
                field = value
                cachedRedLines = splitHintLines(value)
                if (label.isNotEmpty()) {
                    contentDescription = keyDescription(label, cachedNormalLines, cachedRedLines)
                }
                invalidate()
            }

        /**
         * 提示文本的拆分缓存。
         *
         * 拆分（`split` + `filter` + `trim`）原先写在 [onDraw] 里，每次 invalidate 都要为每个
         * 按键重新分配两个 List 与若干临时 String；按键只在设置提示时变化，所以把结果缓存在
         * setter 里，绘制路径只读现成列表。行为与原地拆分完全一致（空行丢弃、去首尾空白）。
         */
        private var cachedNormalLines: List<String> = emptyList()
        private var cachedRedLines: List<String> = emptyList()

        /**
         * 全拼模式大字样式：true 时字母铺满按键居中（字号约 70% 键高，见 `FULL_TEXT_RATIO`），
         * 不绘制双拼提示；false 保持双拼布局（字母顶置 42% + 下方韵母提示）。
         */
        var fullPinyinStyle: Boolean = false
            set(value) {
                field = value
                invalidate()
            }

    /**
     * 字母主字形的**字号微调**（px，可负），由 [PinyinKeyboardView.refreshKeyLabels] 按
     * 「有没有韵母提示 × 字形是不是大写」四档下发 —— 大写字形比小写更宽更高，同号更挤。
     *
     * 只作用于字母主字形那两个分支（铺满居中的全拼样式、小字顶置样式）；韵母提示行、
     * 符号层与数字层都不受影响。默认 0f = 与历史观感逐像素一致。
     */
    var glyphSizeDeltaPx: Float = 0f
            set(value) {
                field = value
                invalidate()
            }

        private var pressed = false

        /**
         * 由外部触摸监听驱动按压视觉。
         *
         * 字母键的触摸由 [PinyinKeyboardView.handleKeyTouch] 通过 OnTouchListener 处理
         * （要兼听符号层横滑翻页），OnTouchListener 返回 true 后本 View 的
         * [onTouchEvent] 不再执行，[pressed] 也就永远不会变化，按键看起来没有反应。
         * 因此外层必须在 DOWN/UP/CANCEL 时显式调用本方法刷新按压态。
         *
         * 命名避开 [View.setPressed]，不复用系统按压态（系统态会被父容器重置）。
         */
        fun setPressedVisual(value: Boolean) {
            if (pressed == value) return
            pressed = value
            invalidate()
        }

        /** 抬手命中判定的外扩量：与系统按钮同口径（scaledTouchSlop），贴边抖动不丢点击 */
        private val touchSlop: Float =
            android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat()

        override fun onTouchEvent(event: MotionEvent): Boolean {
            // 触摸按下/抬起用于视觉反馈，抬手时通过 performClick 触发 OnClickListener。
            // ⚠ 抬手点必须仍在键内（外扩 touchSlop）才算点击：数字行与皮肤预览键走的就是这条默认路径，
            //   旧写法 UP 无条件 performClick ⇒ 按住「1」滑出键外松手仍上屏。字母键 / 分号键在外层
            //   监听里早有同款判定（isInsideKey），这里与它们对齐；滑出键外时按压态也随之熄灭。
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressed = true
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    val inside = touchInside(event)
                    if (pressed != inside) {
                        pressed = inside
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    pressed = false
                    invalidate()
                    if (touchInside(event)) performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressed = false
                    invalidate()
                }
            }
            return true // 消费事件，保证 performClick 正常分发
        }

        /** 事件点（本视图坐标）是否落在键内；几何判定与字母键共用 [isInsideKeyBounds] */
        private fun touchInside(event: MotionEvent): Boolean =
            isInsideKeyBounds(event.x, event.y, 0, 0, width, height, touchSlop)

        /**
         * 触摸路径的点击入口（ACTION_UP 时由触摸监听调用）。
         *
         * 这里不发输入：字母键的触摸由 PinyinKeyboardView.handleKeyTouch 统一分发，
         * 本方法只为让系统的点击语义完整（并保留 a11y 的点击事件）。
         */
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        /**
         * 无障碍激活回调：辅助服务的「点击」操作（TalkBack 双击）走这里。
         *
         * 只由 [performAccessibilityAction] 触发，而它只被辅助服务调用；触摸链路走的是
         * [performClick]，两条路径互斥，不会出现「触摸输入一次、辅助服务再输入一次」。
         * 为 null 时节点不声明可点击，辅助服务无处可点。
         */
        var onActivate: (() -> Unit)? = null

        /**
         * 无障碍激活的**可用性判据**：为 null 表示「恒可用」；返回 false 时节点不声明可点击。
         *
         * 符号层的空槽键用它（BUG.md L-1139）：那样的格子没有可上屏的内容，而 [onActivate] 是按
         * 物理键位统一挂上的 ⇒ 读屏里会出现一排「没有名字、双击也没反应」的按钮。判据必须与实际
         * 行为同源 —— 与「空槽不报敲击反馈」共用同一条（见 `PinyinKeyboardView.bindLetterKeys`），
         * 别在两处各判一次。
         */
        var canActivate: (() -> Boolean)? = null

        /** 当前是否允许无障碍激活：回调在，且判据（若有）放行 */
        private fun activateAvailable(): Boolean =
            onActivate != null && (canActivate?.invoke() ?: true)

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            // 声明成按钮并挂上 ACTION_CLICK，辅助服务才会把「双击」派发到
            // performAccessibilityAction —— 否则会走「注入手势」的兜底路径，
            // 而字母键的触摸被外层监听消费，注入手势的结果不可预期。
            info.className = "android.widget.Button"
            if (activateAvailable()) {
                info.isClickable = true
                // 用 AccessibilityAction 重载：addAction(Int) 自 API 21 起已弃用（编译会告警）
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            }
        }

        override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
            val activate = onActivate
            // 可点性判据这里再判一次：节点可能是切层之前建的（辅助服务手里那份还没刷新），
            // 只靠 onInitializeAccessibilityNodeInfo 的声明挡不住那一次点击
            if (action == AccessibilityNodeInfo.ACTION_CLICK && activate != null && activateAvailable()) {
                activate()
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED)
                return true
            }
            return super.performAccessibilityAction(action, args)
        }

        /**
         * 按可用宽度收缩字号：文本超宽时等比缩小，下限为 [minSize]。
         *
         * 用于编程关键字这类长文本，固定字号会让「return」「static」左右溢出、看不全。
         *
         * [minSize] 由调用方按键高比例给出（见 [MIN_LONG_TEXT_RATIO]），不用固定像素值：
         * 固定值在低密度屏（mdpi 下 9px = 9dp）会大于按宽度算出的适配字号，反而把文字
         * 顶出按键左右边界；按比例取值在任何密度下都与按键尺寸同步。
         */
        private fun fitTextSize(text: String, desiredSize: Float, maxWidth: Float, minSize: Float): Float {
            if (text.isEmpty() || maxWidth <= 0f) return desiredSize
            textPaint.textSize = desiredSize
            val measured = textPaint.measureText(text)
            if (measured <= maxWidth) return desiredSize
            return (desiredSize * maxWidth / measured).coerceAtLeast(minSize)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            // 四边等量内缩：左右间隙与上下间隙由同一个参数决定（见 KeyAppearance）。
            // 上限保护：内缩超过键尺寸一半会把矩形压没，故钳到半键尺寸减 1px，小边留 2px。
            val inset = insetPx.coerceIn(0f, (min(w, h) / 2f - 1f).coerceAtLeast(0f))
            rect.set(inset, inset, w - inset, h - inset)

            // 皮肤色：默认皮肤（visual == null）取历史令牌；皮肤路径由 [KeyVisual] 给出
            val v = visual
            val glyphColor = v?.glyph ?: colorText
            val hintColor = v?.hint ?: colorText
            val hintRedColor = v?.hintRed ?: colorCorner

            drawKeyFace(canvas, rect)

            // ── 全拼模式：字母铺满按键居中（约 70% 键高），无双拼提示 ──
            if (fullPinyinStyle) {
                textPaint.color = glyphColor
                // 铺满分支此前只按键高定字号、不按键宽收 —— 键高 70dp 时字号 49dp，而 26 键
                // 每键宽只有 36dp，字母比键还宽，看上去又大又挤（相邻字母几乎相接）。这里补上与
                // 居中 / 长文本分支同源的宽度收束，基准由视图下发（最宽字母 W + 最窄一排键宽）
                // ⇒ 整页同号，不会出现「W 收、I 不收」的同排高低不齐。
                val desired = (h * FULL_TEXT_RATIO + glyphSizeDeltaPx).coerceAtLeast(h * MIN_LETTER_RATIO)
                val measure = if (uniformMeasureText.isNotEmpty()) uniformMeasureText else label
                val refWidth = if (uniformMeasureWidth > 0f) uniformMeasureWidth else w
                textPaint.textSize = fitTextSize(
                    measure,
                    desired,
                    (refWidth - inset * 2f) * FULL_TEXT_FIT_RATIO,
                    h * MIN_LETTER_RATIO,
                )
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.getFontMetrics(glyphFm)
                val baseline = (h - glyphFm.ascent - glyphFm.descent) / 2f
                canvas.drawText(label, w / 2f, baseline, textPaint)
                return
            }

            // ── 符号层：一律水平 + 垂直居中（长文本按宽度收缩字号）──
            if (centeredStyle) {
                textPaint.color = glyphColor
                textPaint.textAlign = Paint.Align.CENTER
                // 页内统一样号：按本页最宽标签 + 最窄一排键的宽度算一次，整页所有键同号
                val measure = if (uniformMeasureText.isNotEmpty()) uniformMeasureText else label
                val refWidth = if (uniformMeasureWidth > 0f) uniformMeasureWidth else w
                textPaint.textSize = fitTextSize(measure, h * TEXT_RATIO, refWidth - inset * 2f, h * MIN_LONG_TEXT_RATIO)
                textPaint.getFontMetrics(glyphFm)
                canvas.drawText(label, w / 2f, (h - glyphFm.ascent - glyphFm.descent) / 2f, textPaint)
                return
            }

            // ── 双拼模式：大写字母置顶 + 下方韵母提示 ──
            textPaint.color = glyphColor
            textPaint.textAlign = Paint.Align.CENTER
            // 长文本（多字符符号等）按可用宽度收缩字号并垂直居中。
            // 沿用小字顶置样式会左右溢出、内容显示不完整。
            if (label.length > LONG_TEXT_THRESHOLD) {
                textPaint.textSize = fitTextSize(label, h * LONG_TEXT_RATIO, w - inset * 2f, h * MIN_LONG_TEXT_RATIO)
                textPaint.getFontMetrics(glyphFm)
                canvas.drawText(label, w / 2f, (h - glyphFm.ascent - glyphFm.descent) / 2f, textPaint)
                return
            }
            // 大写字母：置顶贴上边，落在上方约 42% 区域（LETTER_TOP_RATIO）
            // ⚠ 必须再按宽度收一次：悬浮四角拉伸让键高与键宽彻底解耦（45% 宽 × 190% 高
            // 时键宽只有 18.5dp、键高 99dp）。只按键高定字号会让相邻字母互相压字 —— 改造前
            // 整块等比缩放不会这样，这是「真实重排」带来的新形态。基准取视图下发的
            // 「最宽字母 + 最窄一排键宽」，与铺满分支同一口径，整页同号。
            val refWidth = if (uniformMeasureWidth > 0f) uniformMeasureWidth else w
            val refText = if (uniformMeasureText.isNotEmpty()) uniformMeasureText else label
            textPaint.textSize = fitTextSize(
                refText,
                (height * TEXT_RATIO + glyphSizeDeltaPx).coerceAtLeast(height * MIN_LETTER_RATIO),
                (refWidth - inset * 2f) * FULL_TEXT_FIT_RATIO,
                h * MIN_LETTER_RATIO,
            )
            textPaint.getFontMetrics(glyphFm)
            val letterBaseline = (h * LETTER_TOP_RATIO - glyphFm.ascent - glyphFm.descent) / 2f + h * LETTER_TOP_RATIO * 0.1f
            canvas.drawText(label, w / 2f, letterBaseline, textPaint)

            // 双拼提示：下半区，底部对齐（最后一行/单行贴按钮底边）。
            // 普通行在前、红色行在后，多行紧凑排布。
            // 行文本已在 setter 里拆分/去空白并缓存，绘制路径零分配（见 cachedNormalLines）
            val normalLines = cachedNormalLines
            val redLines = cachedRedLines
            val total = normalLines.size + redLines.size
            if (total > 0) {
                // 同上：提示也要按宽度收（4 个字母的「iong」在 18.5dp 的键上会横跨三格）。
                // 量最长的**那一行**、整键同一字号：逐行各自缩会让上下两行大小不一。
                // 下标循环而非 `for (line in list)`：后者每次迭代都为 ArrayList 分配一个迭代器，
                // 与本方法「绘制路径零分配」的约定相悖（26 键 × 每帧一轮）。
                var widest = ""
                var k = 0
                while (k < normalLines.size) {
                    val line = normalLines[k]
                    if (line.length > widest.length) widest = line
                    k++
                }
                k = 0
                while (k < redLines.size) {
                    val line = redLines[k]
                    if (line.length > widest.length) widest = line
                    k++
                }
                subPaint.textSize = fitTextSize(
                    widest.ifEmpty { refText },
                    height * SUB_RATIO,
                    (refWidth - inset * 2f) * FULL_TEXT_FIT_RATIO,
                    h * MIN_LONG_TEXT_RATIO,
                )
                subPaint.textAlign = Paint.Align.CENTER
                subPaint.getFontMetrics(subFm)
                // 紧凑行距：略小于完整字高
                val lineHeight = (subFm.bottom - subFm.top) * LINE_COMPACT_RATIO
                // 最后一行基线：让文字底部贴 SUB_BOTTOM_RATIO 位置（近按钮底边）
                val lastBaseline = h * SUB_BOTTOM_RATIO - subFm.descent
                var i = 0
                // 默认皮肤走历史路径（字色 + paint alpha 160）；皮肤色自带 alpha，用 255 避免二次淡化
                val normalAlpha = if (v == null) 160 else 255
                while (i < normalLines.size) {
                    subPaint.color = hintColor
                    subPaint.alpha = normalAlpha
                    canvas.drawText(
                        normalLines[i], w / 2f,
                        lastBaseline - (total - 1 - i) * lineHeight, subPaint,
                    )
                    i++
                }
                while (i < total) {
                    subPaint.color = hintRedColor
                    subPaint.alpha = 255
                    canvas.drawText(
                        redLines[i - normalLines.size], w / 2f,
                        lastBaseline - (total - 1 - i) * lineHeight, subPaint,
                    )
                    i++
                }
            }
        }

        /**
         * 绘制键面。
         *
         * 默认路径（[visual] 为空）：单色圆角矩形，与半透明键盘的历史观感逐像素一致；
         * 皮肤路径：可选的底边「键帽厚度」+ 渐变或纯色键帽面 + 可选描边，
         * 圆角与几何仍与同类键（大写/删除键）对齐。
         */
        private fun drawKeyFace(canvas: Canvas, r: RectF) {
            val v = visual
            if (v == null) {
                keyPaint.shader = null
                keyPaint.color = if (pressed) faceColorPressed else faceColor
                canvas.drawRoundRect(r, cornerPx, cornerPx, keyPaint)
                return
            }
            // 底边厚度：先整块铺厚度色，再把键帽面压在下方留出一条边（厚度上限 = 键面高的 1/3）
            val thickness = v.thicknessPx.coerceIn(0f, r.height() / 3f)
            if (thickness > 0f) {
                keyPaint.shader = null
                keyPaint.color = v.thicknessColor
                canvas.drawRoundRect(r, cornerPx, cornerPx, keyPaint)
            }
            faceRect.set(r.left, r.top, r.right, r.bottom - thickness)
            if (pressed) {
                keyPaint.shader = null
                keyPaint.color = v.pressed
            } else if (v.face != v.face2) {
                keyPaint.shader = gradientShader(v, faceRect)
                keyPaint.color = v.face
            } else {
                keyPaint.shader = null
                keyPaint.color = v.face
            }
            canvas.drawRoundRect(faceRect, cornerPx, cornerPx, keyPaint)
            keyPaint.shader = null
            if (v.strokeWidthPx > 0f) {
                strokePaint.strokeWidth = v.strokeWidthPx
                strokePaint.color = v.strokeColor
                canvas.drawRoundRect(faceRect, cornerPx, cornerPx, strokePaint)
            }
        }

        /** 皮肤渐变（缓存：首色 / 次色 / 角度 / 键面尺寸不变时复用同一实例，绘制路径零分配） */
        private fun gradientShader(v: KeyVisual, r: RectF): LinearGradient {
            val w = r.width().toInt()
            val h = r.height().toInt()
            skinShader?.let {
                if (v.face == shaderFace && v.face2 == shaderFace2 &&
                    v.gradientAngle == shaderAngle && w == shaderW && h == shaderH
                ) {
                    return it
                }
            }
            val rad = Math.toRadians(v.gradientAngle.toDouble())
            val dx = (Math.cos(rad) * r.width() / 2.0).toFloat()
            val dy = (Math.sin(rad) * r.height() / 2.0).toFloat()
            val shader = LinearGradient(
                r.centerX() - dx, r.centerY() - dy,
                r.centerX() + dx, r.centerY() + dy,
                v.face, v.face2, Shader.TileMode.CLAMP,
            )
            skinShader = shader
            shaderFace = v.face
            shaderFace2 = v.face2
            shaderAngle = v.gradientAngle
            shaderW = w
            shaderH = h
            return shader
        }

        private companion object {

            /** 表示大写字母字号占按键高度的比例（0.5f 即字母高度为键高的 50%）。值越大字母越大 */
            const val TEXT_RATIO = 0.5f

    /**
     * 字母主字形的**防御性下界比例**（相对键高）：即使最小键高叠加最大下调量（[glyphSizeDeltaPx]），
     * 字母也不该被压到看不清。正常取值远不会碰到这条。
     */
    const val MIN_LETTER_RATIO = 0.25f

            /** 超过该字符数按长文本处理：收缩字号并垂直居中（编程关键字、多字符符号） */
            const val LONG_TEXT_THRESHOLD = 2

        /**
         * 铺满字母的字形最多占键宽的比例（[fullPinyinStyle] 分支）。
         *
         * 只按键高定字号会在高键上越界：键高 70dp ⇒ 字号 49dp，而 26 键每键宽 36dp，
         * 字母比键还宽。0.8 给两侧留出可见余量，相邻字母不再相接。
         */
        const val FULL_TEXT_FIT_RATIO = 0.8f

            /** 长文本基准字号比例（比 [TEXT_RATIO] 小一号，长文本占的空间更多） */
            const val LONG_TEXT_RATIO = 0.30f

            /**
             * 长文本收缩下限（占键高比例），避免极长字符串缩到无法辨认。
             *
             * 用比例而非固定像素：旧值 9f（像素）在 2.75x 屏上约 3.3dp 尚可，但在 mdpi 上
             * 等于 9dp，比按宽度算出的适配字号还大，会把 synchronized 这类长标签顶出
             * 按键左右边界。0.06 × 54dp 键高 ≈ 3.2dp，与旧观感等效且随密度自洽。
             */
            const val MIN_LONG_TEXT_RATIO = 0.06f
            const val SUB_RATIO = 0.2f

            /** 全拼模式：字母高度占键高比例（铺满感，约 70%） */
            const val FULL_TEXT_RATIO = 0.7f

            /** 大写字母顶部起始比例 */
            const val LETTER_TOP_RATIO = 0.42f

            /** 韵母文本底部对齐位置（近按钮底边，0~1 相对键高） */
            const val SUB_BOTTOM_RATIO = 0.94f

            /** 多行紧凑行距系数（<1 收窄行距，避免超出按键） */
            const val LINE_COMPACT_RATIO = 0.8f
        }
    }

/**
 * 键面提示文本 → 非空行列表（已去首尾空白）；空串返回空列表，绘制端按「无提示」处理。
 *
 * 提成顶层纯函数是为了能单测（`PinyinKeyTest`）：[PinyinKey] 是 `View` 子类，JVM 里实例化不了
 * （构造时就 `context.getColor`）。行为与原先的成员函数逐字一致：
 *  - 只按 `\n` 拆；`\r\n` 的行尾由 `trim()` 收掉；
 *  - 全空白行丢弃，非空行去首尾空白（`Char.isWhitespace` 覆盖 NBSP / 全角空格）；
 *  - **不截断行数**：行数上限由上游保证（`ShuangpinTable.finalHint` 强制 ≤2 行，
 *    红色声母行只出现在「韵母最多一行」的键上 —— 自然码 `i` 键就是 0 行韵母 + 1 行红 `ch`），
 *    本函数不做静默丢信息。
 */
internal fun splitHintLines(text: String): List<String> =
    if (text.isEmpty()) {
        emptyList()
    } else {
        text.split('\n').filter { it.isNotBlank() }.map { it.trim() }
    }


/**
 * 无障碍朗读：字母 + 绘制同源的提示行（L-1128）。
 *
 * 红字行恒为声母（sh / ch / zh 一类），读屏用户看不到颜色，用「声母」而非颜色词区分。
 * 不调用 [splitHintLines]：提示行已由两个 setter 拆好，重复拆会改变既有调用点契约。
 */
internal fun keyDescription(
    label: String,
    normalLines: List<String>,
    redLines: List<String>,
): String? = if (label.isEmpty()) {
    null
} else {
    (listOf(label) + normalLines + redLines.map { "声母 $it" }).joinToString(" ")
}


