package com.jinn.inputmethod

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.sqrt

/**
 * 构建带圆角、内缩间隙与按压水波纹的键盘按键背景（与 `PinyinKeyboardView.buildKeyBackground` 同款）。
 */
internal fun makeNineKeyBg(
    fillColor: Int,
    rippleBaseColor: Int,
    cornerPx: Float,
    insetPx: Int,
): Drawable {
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
    val isLight = (0.299 * Color.red(fillColor) +
        0.587 * Color.green(fillColor) +
        0.114 * Color.blue(fillColor)) > 140
    val ripple = if (isLight) Color.argb(26, 0, 0, 0) else rippleBaseColor
    val base = RippleDrawable(ColorStateList.valueOf(ripple), content, mask)
    return if (insetPx > 0) InsetDrawable(base, insetPx, insetPx, insetPx, insetPx) else base
}

/**
 * 通用触摸连删绑定（不碰 `btnBackspace` 的既有路径，专供九宫格数字盘 / 9 键全拼面板使用）。
 */
internal fun attachRepeatBackspaceTouch(
    view: View,
    handler: Handler,
    onStep: () -> Unit,
): () -> Unit {
    var held = false
    val repeatRunnable = object : Runnable {
        override fun run() {
            if (!held) return
            onStep()
            handler.postDelayed(this, 55L)
        }
    }
    val stop: () -> Unit = {
        held = false
        view.isPressed = false
        handler.removeCallbacks(repeatRunnable)
    }
    view.accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                onStep()
                KeyFeedback.fire(TapSound.G_ERASE)
                return true
            }
            return super.performAccessibilityAction(host, action, args)
        }
    }
    view.setOnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                held = true
                v.isPressed = true
                onStep()
                KeyFeedback.fire(TapSound.G_ERASE)
                handler.removeCallbacks(repeatRunnable)
                handler.postDelayed(repeatRunnable, 450L)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (held && (event.x < 0f || event.x > v.width || event.y < 0f || event.y > v.height)) {
                    stop()
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                stop()
                if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                true
            }
            else -> false
        }
    }
    return stop
}

/**
 * 需求 2：大号九宫格数字键盘（左列 5 算符 `+ - * / √` + 中间 3×4 数字 + 右列 `⌫ / 计算 / https:// / .com / @`，总高等于 3 行字母区高度）。
 * 26 键全拼、8 套双拼、9 键全拼共用同一数字面板，与拼音方案无关。
 */
internal class DigitNumpadView(
    context: Context,
    private val onCommitDigit: (String) -> Unit,
    private val onBackspaceStep: () -> Unit,
    private val onCalculate: () -> Unit,
) : LinearLayout(context) {

    private val uiHandler = Handler(Looper.getMainLooper())
    private var stopBackspace: (() -> Unit)? = null
    private val symbolButtons = ArrayList<TextView>(5)
    private val digitButtons = ArrayList<TextView>(12)
    private val btnBackspace: TextView
    private val btnCalc: TextView
    private val btnHttps: TextView
    private val btnDotCom: TextView
    private val btnAt: TextView
    private val leftRows = ArrayList<TextView>(5)
    private val centerRows = ArrayList<LinearLayout>(4)
    private val rightRows = ArrayList<TextView>(5)

    init {
        orientation = HORIZONTAL
        val density = resources.displayMetrics.density
        val padH = (4 * density).toInt()
        setPadding(padH, 0, padH, 0)

        val leftCol = LinearLayout(context).apply { orientation = VERTICAL }
        for (sym in listOf("+", "-", "*", "/", "√")) {
            val desc = if (sym == "√") "根号" else sym
            val tv = createKeyView(sym, desc).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
                setOnClickListener {
                    KeyFeedback.fire(TapSound.G_DIGIT)
                    onCommitDigit(sym)
                }
            }
            symbolButtons.add(tv)
            leftRows.add(tv)
            leftCol.addView(tv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        addView(leftCol, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.85f))

        val centerCol = LinearLayout(context).apply { orientation = VERTICAL }
        val digitRows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf(".", "0", ":"),
        )
        for (rowLabels in digitRows) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (label in rowLabels) {
                val tv = createKeyView(label, label).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21f)
                    typeface = Typeface.DEFAULT_BOLD
                    setOnClickListener {
                        KeyFeedback.fire(TapSound.G_DIGIT)
                        onCommitDigit(label)
                    }
                }
                digitButtons.add(tv)
                row.addView(tv, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
            centerRows.add(row)
            centerCol.addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        addView(centerCol, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3.60f))

        val rightCol = LinearLayout(context).apply { orientation = VERTICAL }
        val smallPadH = (2 * density).toInt()
        btnBackspace = createKeyView("⌫", "删除").apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            stopBackspace = attachRepeatBackspaceTouch(this, uiHandler, onBackspaceStep)
        }
        btnCalc = createKeyView("计算", "计算").apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_FUNC)
                onCalculate()
            }
        }
        btnHttps = createKeyView("https://", "https://").apply {
            isSingleLine = true
            setPadding(smallPadH, 0, smallPadH, 0)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setAutoSizeTextTypeUniformWithConfiguration(8, 12, 1, TypedValue.COMPLEX_UNIT_DIP)
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_TEXT)
                onCommitDigit("https://")
            }
        }
        btnDotCom = createKeyView(".com", ".com").apply {
            isSingleLine = true
            setPadding(smallPadH, 0, smallPadH, 0)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_TEXT)
                onCommitDigit(".com")
            }
        }
        btnAt = createKeyView("@", "@").apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_DIGIT)
                onCommitDigit("@")
            }
        }
        for (tv in listOf(btnBackspace, btnCalc, btnHttps, btnDotCom, btnAt)) {
            rightRows.add(tv)
            rightCol.addView(tv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        addView(rightCol, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.95f))
    }

    private fun createKeyView(label: String, desc: String): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        includeFontPadding = false
        isClickable = true
        isFocusable = true
        contentDescription = desc
    }

    private fun distributeHeights(views: List<View>, totalHeightPx: Int) {
        val count = views.size.coerceAtLeast(1)
        val baseH = (totalHeightPx / count).coerceAtLeast(1)
        val extra = totalHeightPx - baseH * count
        for ((i, v) in views.withIndex()) {
            val h = baseH + if (i < extra) 1 else 0
            v.layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
        }
    }

    fun applyStyle(
        skin: KeyboardSkin,
        totalHeightPx: Int,
        cornerPx: Float,
        insetPx: Int,
        keyFaceAlpha: Float,
    ) {
        distributeHeights(leftRows, totalHeightPx)
        distributeHeights(centerRows, totalHeightPx)
        distributeHeights(rightRows, totalHeightPx)

        val ripple = context.getColor(R.color.key_ripple)
        val digitFill = KeyTransparency.withAlpha(skinToken(skin.keyFill, R.color.kb_key), keyFaceAlpha)
        val funcFill = KeyTransparency.withAlpha(skinToken(skin.functionFill, R.color.key_bg), keyFaceAlpha)
        val digitText = skinToken(skin.glyph, R.color.kb_key_text)
        val funcText = skinToken(skin.functionGlyph, R.color.text_primary)
        val accentText = skinToken(skin.accent, R.color.accent)

        for (tv in digitButtons) {
            tv.background = makeNineKeyBg(digitFill, ripple, cornerPx, insetPx)
            tv.setTextColor(digitText)
        }
        for (tv in symbolButtons) {
            tv.background = makeNineKeyBg(funcFill, ripple, cornerPx, insetPx)
            tv.setTextColor(funcText)
        }
        for (tv in listOf(btnBackspace, btnHttps, btnDotCom, btnAt)) {
            tv.background = makeNineKeyBg(funcFill, ripple, cornerPx, insetPx)
            tv.setTextColor(funcText)
        }
        btnCalc.background = makeNineKeyBg(funcFill, ripple, cornerPx, insetPx)
        btnCalc.setTextColor(accentText)
    }

    fun stopBackspaceRepeat() {
        stopBackspace?.invoke()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) stopBackspaceRepeat()
    }

    override fun onDetachedFromWindow() {
        stopBackspaceRepeat()
        super.onDetachedFromWindow()
    }

    private fun skinToken(override: Int?, tokenRes: Int): Int = skinColor(context, override, tokenRes)
}

/**
 * 9 键数字键盘「计算」按钮使用的轻量算术求值器（支持 `+ - * × / ÷ √`、小数、括号与一元正负号）。
 */
internal object SimpleCalculator {

    private val WORK_MC = MathContext(28, RoundingMode.HALF_UP)
    private val OUT_MC = MathContext(12, RoundingMode.HALF_UP)
    private val TWO = BigDecimal.valueOf(2)

    data class EvalMatch(val exprLength: Int, val result: String)

    fun evaluateTrailing(beforeCursor: CharSequence): EvalMatch? {
        val len = beforeCursor.length
        if (len == 0 || beforeCursor[len - 1].isWhitespace()) return null
        val scanEnd = if (beforeCursor[len - 1] == '=') len - 1 else len
        var scanStart = scanEnd
        while (scanStart > 0 && isExprBodyChar(beforeCursor[scanStart - 1])) {
            scanStart--
        }
        if (scanStart >= scanEnd) return null

        // 从最左侧候选起点逐步右移到合法后缀起点，避免吞入前缀数字/标点（如 "合计=12+3"、"100 2+3"、"完成.1+2"、"item- 1+2"）
        var pos = scanStart
        while (pos < scanEnd) {
            while (pos < scanEnd && beforeCursor[pos].isWhitespace()) pos++
            if (pos >= scanEnd) return null
            val ch = beforeCursor[pos]
            val prevNonWs = if (pos > 0) beforeCursor[pos - 1] else null
            // 紧跟在文字/标点后面的孤立小数点（如 "完成.1+2"）或连字符加空格（如 "item- 1+2"）不作为算式开头
            val badLeadingDot = ch == '.' && prevNonWs != null && !prevNonWs.isWhitespace() && !isExprBodyChar(prevNonWs)
            val badLeadingDash = (ch == '-' || ch == '+') && pos + 1 < scanEnd && beforeCursor[pos + 1].isWhitespace() &&
                prevNonWs != null && !prevNonWs.isWhitespace() && !isExprBodyChar(prevNonWs)
            if (!badLeadingDot && !badLeadingDash) {
                val slice = beforeCursor.subSequence(pos, len).toString()
                val res = evaluate(slice)
                if (res != null) return EvalMatch(len - pos, res)
            }
            // 推进到下一个可能的算式起点（跳过当前片段直到空白或运算符之后）
            if (badLeadingDot || badLeadingDash) {
                pos++
            } else {
                while (pos < scanEnd && !beforeCursor[pos].isWhitespace()) pos++
            }
        }
        return null
    }

    fun evaluate(rawExpr: String): String? {
        val cleaned = rawExpr.trim().removeSuffix("=").trim()
        if (cleaned.isEmpty()) return null
        val parser = Parser(cleaned)
        val value = parser.parseExpression() ?: return null
        if (!parser.isAtEnd()) return null
        val rounded = value.round(OUT_MC).stripTrailingZeros()
        return if (rounded.compareTo(BigDecimal.ZERO) == 0) "0" else rounded.toPlainString()
    }

    private fun isExprBodyChar(c: Char): Boolean =
        c in '0'..'9' || c == '.' || c == '+' || c == '-' || c == '*' || c == '/' ||
            c == '×' || c == '÷' || c == '√' || c == '(' || c == ')' || c == ' '

    private fun sqrtBigDecimal(x: BigDecimal): BigDecimal? {
        val sig = x.signum()
        if (sig < 0) return null
        if (sig == 0) return BigDecimal.ZERO
        val approx = sqrt(x.toDouble())
        var g = if (approx.isFinite() && approx > 0.0) {
            BigDecimal.valueOf(approx)
        } else {
            BigDecimal.TEN.pow((x.precision() - x.scale()) / 2, WORK_MC)
        }
        repeat(8) {
            val next = g.add(x.divide(g, WORK_MC), WORK_MC).divide(TWO, WORK_MC)
            if (next.compareTo(g) == 0) {
                g = next
                return@repeat
            }
            g = next
        }
        return g
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun isAtEnd(): Boolean {
            skipSpaces()
            return pos >= s.length
        }

        fun parseExpression(): BigDecimal? {
            var left = parseTerm() ?: return null
            while (true) {
                skipSpaces()
                val op = peek() ?: break
                if (op != '+' && op != '-') break
                pos++
                val right = parseTerm() ?: return null
                left = if (op == '+') left.add(right, WORK_MC) else left.subtract(right, WORK_MC)
            }
            return left
        }

        fun parseTerm(): BigDecimal? {
            var left = parseFactor() ?: return null
            while (true) {
                skipSpaces()
                val op = peek() ?: break
                if (op == '*' || op == '×' || op == '/' || op == '÷') {
                    pos++
                    val right = parseFactor() ?: return null
                    left = if (op == '*' || op == '×') {
                        left.multiply(right, WORK_MC)
                    } else {
                        if (right.compareTo(BigDecimal.ZERO) == 0) return null
                        left.divide(right, WORK_MC)
                    }
                } else if (op == '√' || op == '(') {
                    val right = parseFactor() ?: return null
                    left = left.multiply(right, WORK_MC)
                } else {
                    break
                }
            }
            return left
        }

        private fun parseFactor(): BigDecimal? {
            skipSpaces()
            val c = peek() ?: return null
            if (c == '+') {
                pos++
                return parseFactor()
            }
            if (c == '-') {
                pos++
                return parseFactor()?.negate()
            }
            if (c == '√') {
                pos++
                val operand = parseFactor() ?: return null
                return sqrtBigDecimal(operand)
            }
            if (c == '(') {
                pos++
                val inner = parseExpression() ?: return null
                skipSpaces()
                if (peek() != ')') return null
                pos++
                return inner
            }
            val start = pos
            var hasDigit = false
            var dots = 0
            while (pos < s.length) {
                val ch = s[pos]
                if (ch in '0'..'9') {
                    hasDigit = true
                    pos++
                } else if (ch == '.') {
                    dots++
                    if (dots > 1) return null
                    pos++
                } else {
                    break
                }
            }
            if (!hasDigit) return null
            return runCatching { BigDecimal(s.substring(start, pos)) }.getOrNull()
        }

        private fun skipSpaces() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun peek(): Char? = if (pos < s.length) s[pos] else null
    }
}

/**
 * 需求 1：9 键全拼面板（标准 T9 布局：左侧拼音筛选/快捷标点 + 中间 3×3 九宫格 + 右侧退格/重输/省略号）。
 * 仅在「9 键全拼」方案的中文模式下使用；双拼始终走 26 键。
 * 底栏已有「，」「。」「回车」，本面板不再重复出现。
 */
internal class T9PinyinPadView(
    context: Context,
    private val onT9DigitTap: (Char) -> Unit,
    private val onT9DigitLongPress: (Char) -> Unit,
    private val onLockSyllable: (String) -> Unit,
    private val onUnlockLastSyllable: () -> Unit,
    private val onQuickPunct: (String) -> Unit,
    private val onBackspaceStep: () -> Unit,
    private val onResetComposing: () -> Unit,
) : LinearLayout(context) {

    private data class T9Cell(
        val digit: Char,
        val primary: TextView,
        val sub: TextView,
        val box: LinearLayout,
    )

    private val uiHandler = Handler(Looper.getMainLooper())
    private var stopBackspace: (() -> Unit)? = null
    private val sidebarScroll: ScrollView
    private val sidebarList: LinearLayout
    private val centerCol: LinearLayout
    private val rightCol: LinearLayout
    private val gridRows = ArrayList<LinearLayout>(3)
    private val cells = ArrayList<T9Cell>(9)
    private val btnBackspace: TextView
    private val btnReset: TextView
    private val btnEllipsis: TextView

    private var curCornerPx = 0f
    private var curInsetPx = 0
    private var curFuncFill = 0
    private var curDigitFill = 0
    private var curRipple = 0
    private var curKeyText = 0
    private var curHintText = 0
    private var curAccentText = 0
    private var curRedText = 0

    private var lastComposingEmpty = true
    private var lastLocked: List<String> = emptyList()
    private var lastSidebar: List<String> = emptyList()

    init {
        orientation = HORIZONTAL
        val padH = (4 * resources.displayMetrics.density).toInt()
        setPadding(padH, 0, padH, 0)

        // 左栏：拼音筛选 / 快捷标点（可垂直滚动）
        sidebarList = LinearLayout(context).apply { orientation = VERTICAL }
        sidebarScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(
                sidebarList,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        addView(sidebarScroll, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.95f))

        // 中栏：3 × 3 九宫格
        centerCol = LinearLayout(context).apply { orientation = VERTICAL }
        val specs = listOf(
            listOf('1' to ("分词" to "'"), '2' to ("ABC" to "2"), '3' to ("DEF" to "3")),
            listOf('4' to ("GHI" to "4"), '5' to ("JKL" to "5"), '6' to ("MNO" to "6")),
            listOf('7' to ("PQRS" to "7"), '8' to ("TUV" to "8"), '9' to ("WXYZ" to "9")),
        )
        for (rowSpec in specs) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for ((digit, labels) in rowSpec) {
                val primaryTv = TextView(context).apply {
                    text = labels.first
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (digit == '1') 15f else 17f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                val subTv = TextView(context).apply {
                    text = labels.second
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                val box = LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    contentDescription = if (digit == '1') "分词" else "${labels.first} $digit"
                    addView(primaryTv)
                    addView(subTv)
                }
                box.setOnClickListener {
                    KeyFeedback.fire(TapSound.G_TEXT)
                    onT9DigitTap(digit)
                }
                box.setOnLongClickListener {
                    KeyFeedback.fire(TapSound.G_DIGIT)
                    onT9DigitLongPress(digit)
                    true
                }
                cells.add(T9Cell(digit, primaryTv, subTv, box))
                row.addView(box, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
            gridRows.add(row)
            centerCol.addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        addView(centerCol, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3.0f))

        // 右栏：退格 / 重输 / 省略号（不重复底栏的回车）
        rightCol = LinearLayout(context).apply { orientation = VERTICAL }
        btnBackspace = TextView(context).apply {
            text = "⌫"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            contentDescription = "删除"
            stopBackspace = attachRepeatBackspaceTouch(this, uiHandler, onBackspaceStep)
        }
        btnReset = TextView(context).apply {
            text = "重输"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            contentDescription = "重新输入"
            setOnClickListener {
                if (!lastComposingEmpty) {
                    KeyFeedback.fire(TapSound.G_ERASE)
                    onResetComposing()
                }
            }
        }
        btnEllipsis = TextView(context).apply {
            text = "……"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            contentDescription = "省略号"
            setOnClickListener {
                KeyFeedback.fire(TapSound.G_TEXT)
                onQuickPunct("……")
            }
        }
        rightCol.addView(btnBackspace, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        rightCol.addView(btnReset, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        rightCol.addView(btnEllipsis, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        addView(rightCol, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.95f))
    }

    fun applyStyle(
        skin: KeyboardSkin,
        rowHeightPx: Int,
        cornerPx: Float,
        insetPx: Int,
        keyFaceAlpha: Float,
    ) {
        val totalH = rowHeightPx * 3
        sidebarScroll.layoutParams = LayoutParams(0, totalH, 0.95f)
        centerCol.layoutParams = LayoutParams(0, totalH, 3.0f)
        rightCol.layoutParams = LayoutParams(0, totalH, 0.95f)
        for (row in gridRows) {
            row.layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeightPx)
        }
        for (v in listOf(btnBackspace, btnReset, btnEllipsis)) {
            v.layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeightPx)
        }

        curCornerPx = cornerPx
        curInsetPx = insetPx
        curRipple = context.getColor(R.color.key_ripple)
        curDigitFill = KeyTransparency.withAlpha(skinToken(skin.keyFill, R.color.kb_key), keyFaceAlpha)
        curFuncFill = KeyTransparency.withAlpha(skinToken(skin.functionFill, R.color.key_bg), keyFaceAlpha)
        curKeyText = skinToken(skin.glyph, R.color.kb_key_text)
        curHintText = KeyTransparency.withAlpha(curKeyText, 170f / 255f)
        val funcText = skinToken(skin.functionGlyph, R.color.text_primary)
        curAccentText = skinToken(skin.accent, R.color.aurora_purple)
        curRedText = skinToken(skin.hintRed, R.color.kb_key_hint_red)

        for (cell in cells) {
            cell.box.background = makeNineKeyBg(curDigitFill, curRipple, curCornerPx, curInsetPx)
            cell.primary.setTextColor(curKeyText)
            cell.sub.setTextColor(curHintText)
        }
        for (v in listOf(btnBackspace, btnReset, btnEllipsis)) {
            v.background = makeNineKeyBg(curFuncFill, curRipple, curCornerPx, curInsetPx)
            v.setTextColor(funcText)
        }
        btnReset.alpha = if (lastComposingEmpty) 0.45f else 1f
        sidebarScroll.background = makeNineKeyBg(curFuncFill, curRipple, curCornerPx, curInsetPx)
        rebuildSidebar()
    }

    fun updateSidebar(
        composingEmpty: Boolean,
        lockedSyllables: List<String>,
        sidebarSyllables: List<String>,
    ) {
        if (composingEmpty == lastComposingEmpty &&
            lockedSyllables == lastLocked &&
            sidebarSyllables == lastSidebar
        ) {
            return
        }
        lastComposingEmpty = composingEmpty
        lastLocked = lockedSyllables.toList()
        lastSidebar = sidebarSyllables.toList()
        btnReset.alpha = if (composingEmpty) 0.45f else 1f
        rebuildSidebar()
    }

    private fun rebuildSidebar() {
        sidebarList.removeAllViews()
        sidebarScroll.scrollTo(0, 0)
        val density = resources.displayMetrics.density
        val itemH = (38 * density).toInt()
        val pad = (4 * density).toInt()
        if (lastComposingEmpty) {
            val puncts = listOf("？", "！", "、", "：")
            val punctH = (46 * density).toInt()
            for (p in puncts) {
                val tv = TextView(context).apply {
                    text = p
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(if (curKeyText != 0) curKeyText else context.getColor(R.color.text_primary))
                    setPadding(pad, 0, pad, 0)
                    isClickable = true
                    isFocusable = true
                    background = if (curRipple != 0) {
                        makeNineKeyBg(Color.TRANSPARENT, curRipple, curCornerPx, 0)
                    } else null
                    setOnClickListener {
                        KeyFeedback.fire(TapSound.G_TEXT)
                        onQuickPunct(p)
                    }
                }
                sidebarList.addView(tv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, punctH))
            }
            return
        }

        if (lastLocked.isNotEmpty()) {
            val lockTv = TextView(context).apply {
                text = "✓ ${lastLocked.joinToString("'")}"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.START
                setTextColor(if (curRedText != 0) curRedText else context.getColor(R.color.kb_key_hint_red))
                setPadding(pad, 0, pad, 0)
                isClickable = true
                isFocusable = true
                contentDescription = "取消已锁定音节"
                setOnClickListener {
                    KeyFeedback.fire(TapSound.G_FUNC)
                    onUnlockLastSyllable()
                }
            }
            sidebarList.addView(lockTv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, itemH))
        }

        for (syl in lastSidebar) {
            val tv = TextView(context).apply {
                text = syl
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(if (curAccentText != 0) curAccentText else context.getColor(R.color.text_primary))
                setPadding(pad, 0, pad, 0)
                isClickable = true
                isFocusable = true
                background = if (curRipple != 0) {
                    makeNineKeyBg(Color.TRANSPARENT, curRipple, curCornerPx, 0)
                } else null
                setOnClickListener {
                    KeyFeedback.fire(TapSound.G_TEXT)
                    onLockSyllable(syl)
                }
            }
            sidebarList.addView(tv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, itemH))
        }
    }

    fun stopBackspaceRepeat() {
        stopBackspace?.invoke()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) stopBackspaceRepeat()
    }

    override fun onDetachedFromWindow() {
        stopBackspaceRepeat()
        super.onDetachedFromWindow()
    }

    private fun skinToken(override: Int?, tokenRes: Int): Int = skinColor(context, override, tokenRes)
}
