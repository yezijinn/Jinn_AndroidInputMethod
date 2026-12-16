package com.jinn.inputmethod

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 硬件键盘接管时的独立半透明候选悬浮条（不使用完整输入面板 / 新权限 / 新焦点）。
 *
 * 经 [JinnIme.onCreateCandidatesView] 挂到 IME 的 candidates 窗口：框架只在
 * `setCandidatesViewShown(true)` 时显示这一小块，不顶起宿主、不抢焦点、不带编辑区。
 * 只渲染拼音提示行 + 当前页候选 + 页码；无拼音 / 选词 / 提交后由 [JinnIme] 隐藏。
 *
 * 视觉：圆角半透明底（亮 / 暗随主题），代码构建无 XML（strings.xml 禁改）。
 */
internal class HardwareCandidateBar(context: Context) : LinearLayout(context) {

    private val pinyinLine: TextView
    private val candidateRow: LinearLayout
    private val pageLabel: TextView
    private val backgroundDrawable: GradientDrawable
    private val padH = dp(10f)
    private val padV = dp(6f)
    private var navLeft = 0
    private var navRight = 0
    private var navBottom = 0
    private var dark: Boolean = ThemeManager.isDark(context)

    /** 当前避让的系统导航栏底部高度（px），供 IME 裁剪可触区。 */
    val navInsetBottomPx: Int get() = navBottom
    /** 当前避让的系统导航栏左侧宽度（px），横屏三键导航时非零。 */
    val navInsetLeftPx: Int get() = navLeft
    /** 当前避让的系统导航栏右侧宽度（px），横屏三键导航时非零。 */
    val navInsetRightPx: Int get() = navRight

    /** 候选点击回调：序号是当前页 1..10。 */
    var onCandidateClick: ((Int) -> Unit)? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )

        backgroundDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
        }
        background = backgroundDrawable
        setPadding(padH, padV, padH, padV)

        pinyinLine = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 13f
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        candidateRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }
        pageLabel = TextView(context).apply {
            textSize = 12f
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6f)
            }
        }
        addView(pinyinLine)
        addView(candidateRow)
        addView(pageLabel)
        applyColors()
    }

    /** 按当前明暗主题刷新背景、提示行、页码与已渲染候选的文字色。 */
    private fun applyColors() {
        backgroundDrawable.setColor(if (dark) 0xD4303030.toInt() else 0xD9F5F5F5.toInt())
        backgroundDrawable.setStroke(dp(1f), if (dark) 0x33FFFFFF else 0x33000000)
        pinyinLine.setTextColor(if (dark) 0xFF9E9E9E.toInt() else 0xFF616161.toInt())
        pageLabel.setTextColor(if (dark) 0xFF8A8A8A.toInt() else 0xFF757575.toInt())
        for (i in 0 until candidateRow.childCount) {
            (candidateRow.getChildAt(i) as? TextView)?.setTextColor(candidateColor())
        }
    }

    private fun candidateColor(): Int =
        if (dark) 0xFFFFFFFF.toInt() else 0xFF212121.toInt()

    /** 主题切换（明 / 暗）时由 IME 同步调用；同值幂等早退。 */
    fun setDark(value: Boolean) {
        if (dark == value) return
        dark = value
        applyColors()
        invalidate()
    }

    /**
     * 三键导航栏避让：把候选条的底色与内容统一向上抬出系统导航栏区域。
     *
     * 只加 inset / padding，不改窗口位置与 `onComputeInsets` 给宿主的整屏高；
     * 导航栏图标绘制在下层系统栏里，候选条透明留出区域不拦截触摸。
     * 全面屏手势下导航栏 inset 为 0 ⇒ 行为与原先一致。
     */
    fun setNavInsets(left: Int, right: Int, bottom: Int) {
        val l = NavInsetsMath.clamp(left)
        val r = NavInsetsMath.clamp(right)
        val b = NavInsetsMath.clamp(bottom)
        if (l == navLeft && r == navRight && b == navBottom) return
        navLeft = l
        navRight = r
        navBottom = b
        background = if (NavInsetsMath.needsInset(l, r, b)) {
            InsetDrawable(backgroundDrawable, l, 0, r, b)
        } else {
            backgroundDrawable
        }
        val p = NavInsetsMath.padding(padH, padV, l, r, b)
        setPadding(p.left, p.top, p.right, p.bottom)
        requestLayout()
    }

    /** 刷新候选条。无候选（无拼音）时 visible=false，由调用方 setCandidatesViewShown(false)。 */
    fun render(hint: String, visible: List<String>, page: Int, pageCount: Int) {
        pinyinLine.text = hint
        pinyinLine.visibility = if (hint.isEmpty()) View.GONE else View.VISIBLE
        candidateRow.removeAllViews()
        visible.forEachIndexed { idx, text ->
            val tv = TextView(context).apply {
                this.text = text
                textSize = 17f
                setTextColor(candidateColor())
                typeface = Typeface.DEFAULT
                gravity = Gravity.CENTER
                minWidth = dp(34f)
                setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
                isFocusable = false
                setOnClickListener { onCandidateClick?.invoke(idx + 1) }
            }
            candidateRow.addView(tv)
        }
        pageLabel.text = if (pageCount > 1) "${page + 1}/$pageCount" else ""
        pageLabel.visibility = if (pageCount > 1) View.VISIBLE else View.GONE
    }

    private fun dp(value: Float): Int =
        (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)).roundToInt()
}
