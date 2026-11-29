package com.jinn.inputmethod

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.ScrollView

/**
 * 候选区的**纵向**滚动层（展开态专用）。
 *
 * 展开态最多四排（`CandidateRows.MAX_EXPANDED_ROWS`），而栏高又按网格向上取整到整行字母键 ⇒
 * 内容高（拼音条 + 排数 × 行高）恒 ≤ 视口高，正常几何下本层产生不了滚动量。它留在树里是
 * 给「网格暂时高于栏高」的失配窗口兜底：展开排数缓存与当前字号不一致时栏高被
 * `MAX_COVERED_KEY_ROWS` 夹顶，被裁的末排还能拖出来看一眼（外观一改即自愈）。
 * 横向交给内层 [CandidateScrollView]（两者嵌套，按位移的主导方向决定谁消费，见
 * [onInterceptTouchEvent]）。
 *
 * 拦截判据：仅展开态、纵向位移超过 touchSlop 且超过横向时才拦；ACTION_DOWN 与横向手势一律放行给内层，
 * 候选点击监听因此照常收到事件，只有判定为纵向拖动后本层才接管。
 * 未展开时本层**不滚动也不拦截**：纵向手势直接放行（键盘整体不响应纵向拖动，行为与现状一致）。
 * 作者 2026-10-17 指定纵向为**跟手连续滚动**（不是整行步进）；边缘回弹由
 * [PinyinKeyboardView] 置 OVER_SCROLL_NEVER 关掉。
 */
class CandidateRowsScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ScrollView(context, attrs) {

    /** 展开态（PinyinKeyboardView 每帧下发）：未展开时纵向不消费 */
    var expanded: Boolean = false

    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    /** 判定「纵向拖动」的最小位移：与系统滚动容器同口径，点按时的 1~2px 抖动不算拖动 */
    private val touchSlop: Int = android.view.ViewConfiguration.get(context).scaledTouchSlop

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!expanded) return false
        // 父类的拦截必须每个事件都跑一遍（只取它的簿记、不采纳它的返回值）：它在 DOWN 里记
        // mActivePointerId / mLastMotionY，在 MOVE 里推进拖动起点、在 POINTER_UP 里换指。
        // 旧写法整个覆写不调 super ⇒ mActivePointerId 恒为 -1，接管后 ScrollView.onTouchEvent
        // 的 MOVE 找不到活动指针，自身的跟手滚动是坏的。
        // 不直接返回 super 的结果：它只看纵向位移，横向换列手势也会被它判成拖动。
        super.onInterceptTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = Math.abs(ev.x - downX)
                val dy = Math.abs(ev.y - downY)
                // 纵向位移过 touchSlop 且占主导才拦 —— 横向仍归内层（换列）。
                // 不设门槛时点按的 1px 纵向抖动就会被拦下：候选收到 CANCEL，这一下点击丢了。
                if (!dragging && dy > touchSlop && dy > dx) dragging = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return dragging
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!expanded) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return super.onTouchEvent(ev)
    }
}
