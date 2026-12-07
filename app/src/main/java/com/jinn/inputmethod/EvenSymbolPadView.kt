package com.jinn.inputmethod

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDateTime
import kotlin.math.abs

/**
 * 均分符号网格的纯函数分页逻辑（便于 JVM 单测）。
 *
 * - 普通分组：3 行 × 8 列 = 24 格，每页放 23 个符号 + 右下角第 24 格固定删除键。
 * - 「变量」分组：4 行 × 5 列 = 20 格，放 19 个变量 + 右下角第 20 格固定删除键。
 */
internal object EvenSymbolGrid {

    const val NORMAL_ROWS = 3
    const val NORMAL_COLS = 8
    const val NORMAL_PAGE_SIZE = NORMAL_ROWS * NORMAL_COLS - 1 // 23

    const val VAR_ROWS = 4
    const val VAR_COLS = 5
    const val VAR_PAGE_SIZE = VAR_ROWS * VAR_COLS - 1 // 19

    private val KEY_ORDER = listOf(
        'q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p',
        'a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l',
        'z', 'x', 'c', 'v', 'b', 'n', 'm',
    )

    fun isVariableGroup(group: SymbolGroup): Boolean = group.label == "变量"

    fun flattenGroup(group: SymbolGroup): List<String> {
        val out = ArrayList<String>(group.pages.size * 26)
        for (page in group.pages) {
            for (c in KEY_ORDER) {
                val sym = page[c]
                if (!sym.isNullOrEmpty()) out.add(sym)
            }
        }
        return out
    }

    fun pageSize(group: SymbolGroup): Int =
        if (isVariableGroup(group)) VAR_PAGE_SIZE else NORMAL_PAGE_SIZE

    fun pageCount(group: SymbolGroup): Int {
        val items = flattenGroup(group)
        if (items.isEmpty()) return 1
        val size = pageSize(group)
        return (items.size + size - 1) / size
    }

    fun pageItems(group: SymbolGroup, pageIndex: Int): List<String> {
        val items = flattenGroup(group)
        if (items.isEmpty()) return emptyList()
        val size = pageSize(group)
        val totalPages = (items.size + size - 1) / size
        val page = pageIndex.coerceIn(0, totalPages - 1)
        val from = page * size
        val to = (from + size).coerceAtMost(items.size)
        return items.subList(from, to)
    }
}

/**
 * 均分网格单个符号格：
 * - 普通符号：居中绘制，超宽自动缩字号；
 * - 变量符号：单行直接显示实时展开内容，超宽自动缩小字号完整展示。
 */
internal class EvenSymbolCellView(context: Context) : View(context) {

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private var displayText = ""
    private var textColor = Color.BLACK
    private var insetPx = 0
    private var uniformTextSizePx = 0f

    init {
        isClickable = true
        isFocusable = true
    }

    fun bind(
        text: String,
        textColor: Int,
        insetPx: Int,
        desc: String,
    ) {
        val changed = displayText != text || this.textColor != textColor || this.insetPx != insetPx
        displayText = text
        this.textColor = textColor
        this.insetPx = insetPx
        contentDescription = desc
        if (changed) invalidate()
    }

    fun setUniformTextSizePx(sizePx: Float) {
        if (uniformTextSizePx == sizePx) return
        uniformTextSizePx = sizePx
        invalidate()
    }

    fun updateText(text: String) {
        if (displayText == text) return
        displayText = text
        invalidate()
    }

    private fun fitSize(paint: Paint, text: String, maxW: Float, maxSizePx: Float, minSizePx: Float): Float {
        var size = maxSizePx
        paint.textSize = size
        while (size > minSizePx && paint.measureText(text) > maxW) {
            size = (size - 1f).coerceAtLeast(minSizePx)
            paint.textSize = size
        }
        return size
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (displayText.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val density = resources.displayMetrics.density
        val padH = 4f * density + insetPx.toFloat()
        val maxW = (w - padH * 2f).coerceAtLeast(4f)
        val cx = w * 0.5f

        textPaint.typeface = Typeface.DEFAULT
        textPaint.color = textColor
        val maxSize = if (uniformTextSizePx > 0f) uniformTextSizePx else 17f * density
        fitSize(textPaint, displayText, maxW, maxSize, 5.5f * density)
        val drawn = if (textPaint.measureText(displayText) > maxW) {
            TextUtils.ellipsize(displayText, textPaint, maxW, TextUtils.TruncateAt.END).toString()
        } else {
            displayText
        }
        val fm = textPaint.fontMetrics
        val y = h * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(drawn, cx, y, textPaint)
    }
}

/**
 * 均分符号面板（3×8 普通符号 / 4×5 变量预览），支持水平滑动翻页与右下角固定连删键。
 */
internal class EvenSymbolPadView(
    context: Context,
    private val onCommitSymbol: (String) -> Unit,
    private val onBackspaceStep: () -> Unit,
    private val onBackspaceClear: () -> Unit,
    private val onSwipePage: (delta: Int) -> Unit,
) : LinearLayout(context) {

    private val uiHandler = Handler(Looper.getMainLooper())
    private var stopBackspace: (() -> Unit)? = null
    private var totalHeightPx = 0

    private var curCornerPx = 0f
    private var curInsetPx = 0
    private var curKeyFill = 0
    private var curFuncFill = 0
    private var curRipple = 0
    private var curKeyText = 0
    private var curFuncText = 0
    private var styleDirty = false

    private var currentGroup: SymbolGroup? = null
    private var currentPage = 0
    private var currentVariableMode = false
    private val variableCellTokens = ArrayList<Pair<EvenSymbolCellView, String>>()
    private val normalCells = ArrayList<Pair<EvenSymbolCellView, String>>()
    private val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeTriggered = false
    private val swipeThresholdPx: Float get() = 24f * resources.displayMetrics.density

    private val varTickRunnable = object : Runnable {
        override fun run() {
            if (!isShown || windowVisibility != VISIBLE || !currentVariableMode || !isAttachedToWindow) return
            refreshVariablePreviews()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    init {
        orientation = VERTICAL
        val padH = (4 * resources.displayMetrics.density).toInt()
        setPadding(padH, 0, padH, 0)
    }

    fun attachTo(parent: ViewGroup): EvenSymbolPadView {
        parent.addView(
            this,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return this
    }

    fun applyStyle(
        skin: KeyboardSkin,
        totalHeightPx: Int,
        cornerPx: Float,
        insetPx: Int,
        keyFaceAlpha: Float,
    ) {
        val newRipple = context.getColor(R.color.key_ripple)
        val newKeyFill = KeyTransparency.withAlpha(skinColor(context, skin.keyFill, R.color.kb_key), keyFaceAlpha)
        val newFuncFill = KeyTransparency.withAlpha(skinColor(context, skin.functionFill, R.color.key_bg), keyFaceAlpha)
        val newKeyText = skinColor(context, skin.glyph, R.color.kb_key_text)
        val newFuncText = skinColor(context, skin.functionGlyph, R.color.text_primary)
        val changed = this.totalHeightPx != totalHeightPx ||
            curCornerPx != cornerPx ||
            curInsetPx != insetPx ||
            curRipple != newRipple ||
            curKeyFill != newKeyFill ||
            curFuncFill != newFuncFill ||
            curKeyText != newKeyText ||
            curFuncText != newFuncText
        this.totalHeightPx = totalHeightPx
        if (layoutParams?.height != totalHeightPx) {
            layoutParams = layoutParams?.apply { height = totalHeightPx }
                ?: LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, totalHeightPx)
        }
        curCornerPx = cornerPx
        curInsetPx = insetPx
        curRipple = newRipple
        curKeyFill = newKeyFill
        curFuncFill = newFuncFill
        curKeyText = newKeyText
        curFuncText = newFuncText
        if (changed) {
            if (visibility == VISIBLE && currentGroup != null) {
                styleDirty = false
                currentGroup?.let { rebuildGrid(it, currentPage) }
            } else {
                styleDirty = true
            }
        }
    }

    fun renderGroup(group: SymbolGroup, pageIndex: Int) {
        val count = EvenSymbolGrid.pageCount(group)
        val safePage = pageIndex.coerceIn(0, count - 1)
        val same = !styleDirty && currentGroup === group && currentPage == safePage && childCount > 0
        currentGroup = group
        currentPage = safePage
        currentVariableMode = EvenSymbolGrid.isVariableGroup(group)
        if (!same) {
            styleDirty = false
            rebuildGrid(group, safePage)
        } else if (currentVariableMode) {
            refreshVariablePreviews()
        }
        syncVarTicker()
    }

    private fun rebuildGrid(group: SymbolGroup, pageIndex: Int) {
        stopBackspace?.invoke()
        stopBackspace = null
        removeAllViews()
        variableCellTokens.clear()
        normalCells.clear()

        val isVar = EvenSymbolGrid.isVariableGroup(group)
        val rows = if (isVar) EvenSymbolGrid.VAR_ROWS else EvenSymbolGrid.NORMAL_ROWS
        val cols = if (isVar) EvenSymbolGrid.VAR_COLS else EvenSymbolGrid.NORMAL_COLS
        val rawItems = EvenSymbolGrid.pageItems(group, pageIndex)
        val now = if (isVar) LocalDateTime.now() else null
        val items = if (isVar && now != null) {
            measurePaint.typeface = Typeface.DEFAULT
            measurePaint.textSize = 17f * resources.displayMetrics.density
            rawItems.sortedBy { measurePaint.measureText(DynamicSymbols.expand(it, now)) }
        } else {
            rawItems
        }
        val totalSlots = rows * cols

        for (r in 0 until rows) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (c in 0 until cols) {
                val idx = r * cols + c
                if (idx == totalSlots - 1) {
                    val del = TextView(context).apply {
                        text = "⌫"
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        isClickable = true
                        isFocusable = true
                        contentDescription = "删除"
                        if (curFuncFill != 0 || curRipple != 0) {
                            background = makeNineKeyBg(curFuncFill, curRipple, curCornerPx, curInsetPx)
                        }
                        setTextColor(if (curFuncText != 0) curFuncText else context.getColor(R.color.text_primary))
                        stopBackspace = attachRepeatBackspaceTouch(this, uiHandler, onBackspaceStep, onBackspaceClear)
                    }
                    row.addView(del, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                } else {
                    val raw = items.getOrNull(idx).orEmpty()
                    val cell = EvenSymbolCellView(context)
                    if (raw.isNotEmpty()) {
                        val label = DynamicSymbols.labelOf(raw)
                        val shown = if (isVar && now != null) DynamicSymbols.expand(raw, now) else label
                        if (curKeyFill != 0 || curRipple != 0) {
                            cell.background = makeNineKeyBg(curKeyFill, curRipple, curCornerPx, curInsetPx)
                        }
                        cell.bind(
                            text = shown,
                            textColor = if (curKeyText != 0) curKeyText else context.getColor(R.color.kb_key_text),
                            insetPx = curInsetPx,
                            desc = if (isVar) "$label $shown" else label,
                        )
                        cell.setOnClickListener {
                            KeyFeedback.fire(TapSound.G_SYMBOL)
                            onCommitSymbol(DynamicSymbols.expand(raw))
                        }
                        if (isVar) {
                            variableCellTokens.add(cell to raw)
                        } else {
                            normalCells.add(cell to shown)
                        }
                    } else {
                        cell.isClickable = false
                        cell.isFocusable = false
                        cell.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    row.addView(cell, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                }
            }
            addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        if (!isVar && width > 0 && height > 0) {
            applyUniformNormalFontSize()
        }
    }

    private fun applyUniformNormalFontSize() {
        if (currentVariableMode || normalCells.isEmpty() || width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val cellW = (width - paddingLeft - paddingRight).toFloat() / EvenSymbolGrid.NORMAL_COLS
        val cellH = height.toFloat() / EvenSymbolGrid.NORMAL_ROWS
        val maxW = (cellW - (4f * density + curInsetPx) * 2f).coerceAtLeast(4f)
        val maxH = (cellH - (3f * density + curInsetPx) * 2f).coerceAtLeast(4f)
        val upper = minOf(maxH * 0.72f, 26f * density)
        val lower = 8f * density
        val baseCells = normalCells.filter { (_, txt) -> txt.codePointCount(0, txt.length) <= 1 }
            .ifEmpty { normalCells }
        measurePaint.typeface = Typeface.DEFAULT
        var size = upper
        while (size > lower) {
            measurePaint.textSize = size
            if (baseCells.all { (_, txt) -> measurePaint.measureText(txt) <= maxW }) break
            size = (size - 1f).coerceAtLeast(lower)
        }
        for ((cell, _) in normalCells) {
            cell.setUniformTextSizePx(size)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!currentVariableMode && w > 0 && h > 0) {
            applyUniformNormalFontSize()
        }
    }

    private fun refreshVariablePreviews() {
        if (variableCellTokens.isEmpty()) return
        val now = LocalDateTime.now()
        for ((cell, token) in variableCellTokens) {
            cell.updateText(DynamicSymbols.expand(token, now))
        }
    }

    private fun syncVarTicker() {
        uiHandler.removeCallbacks(varTickRunnable)
        if (isShown && windowVisibility == VISIBLE && currentVariableMode && isAttachedToWindow) {
            uiHandler.postDelayed(varTickRunnable, 1000L)
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = ev.rawX
                swipeStartY = ev.rawY
                swipeTriggered = false
            }
            MotionEvent.ACTION_MOVE -> if (!swipeTriggered) {
                val dx = ev.rawX - swipeStartX
                val dy = ev.rawY - swipeStartY
                if (abs(dx) >= swipeThresholdPx && abs(dx) > abs(dy)) {
                    swipeTriggered = true
                    onSwipePage(if (dx < 0) 1 else -1)
                    return true
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = event.rawX
                swipeStartY = event.rawY
                swipeTriggered = false
                return true
            }
            MotionEvent.ACTION_MOVE -> if (!swipeTriggered) {
                val dx = event.rawX - swipeStartX
                val dy = event.rawY - swipeStartY
                if (abs(dx) >= swipeThresholdPx && abs(dx) > abs(dy)) {
                    swipeTriggered = true
                    onSwipePage(if (dx < 0) 1 else -1)
                    return true
                }
            }
        }
        return super.onTouchEvent(event) || swipeTriggered
    }

    fun stopBackgroundWork() {
        stopBackspace?.invoke()
        uiHandler.removeCallbacks(varTickRunnable)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncVarTicker()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE || !isShown || windowVisibility != VISIBLE) {
            stopBackgroundWork()
        } else {
            if (currentVariableMode) refreshVariablePreviews()
            syncVarTicker()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE || !isShown) {
            stopBackgroundWork()
        } else {
            if (currentVariableMode) refreshVariablePreviews()
            syncVarTicker()
        }
    }

    override fun onDetachedFromWindow() {
        stopBackgroundWork()
        super.onDetachedFromWindow()
    }
}
