package com.jinn.inputmethod

/**
 * 候选条导航栏避让的纯数学（无 Android 运行时依赖，供 JVM 单测直接对拍）。
 *
 * 只负责数值：归一化负数 inset、判是否需要留透明区、由基础 padding 算出四边 padding。
 * 真正的背景 / padding 施加仍由 [HardwareCandidateBar.setNavInsets] 完成（那里需要 View）。
 */
internal object NavInsetsMath {

    /** 四边 padding（px），顺序与 View.setPadding 一致。 */
    data class Padding(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** 负数 inset 视为 0（系统不会给负值，防御外部写坏的值）。 */
    fun clamp(value: Int): Int = if (value < 0) 0 else value

    /** 任一边 inset > 0 就需要在底色上留出透明区，让下层导航栏图标可见。 */
    fun needsInset(left: Int, right: Int, bottom: Int): Boolean = left > 0 || right > 0 || bottom > 0

    /**
     * 由基础 padding 与三边系统栏 inset 算出最终四边 padding。
     *
     * 左 / 右 inset 分别叠到左右，底部 inset 叠到底部，顶部不受影响。
     * [left] / [right] / [bottom] 必须先经 [clamp] 归一化。
     */
    fun padding(baseH: Int, baseV: Int, left: Int, right: Int, bottom: Int): Padding =
        Padding(baseH + left, baseV, baseH + right, baseV + bottom)
}
