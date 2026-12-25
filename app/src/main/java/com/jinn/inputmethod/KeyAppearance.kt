package com.jinn.inputmethod

import java.util.Locale
import kotlin.math.roundToInt

/**
 * 26 键区（3 行 28 键）的统一外观参数：按键圆角半径 + 按键间隙 + 按键高度。
 *
 * 「26 键区」在布局上是完整连在一起的一整块区域，共 28 个按键：
 *  - 第一行 10 个字母（qwertyuiop）
 *  - 第二行 9 个字母（asdfghjkl）
 *  - 第三行 切换大写 + 7 个字母（zxcvbnm）+ 删除键
 *
 * 这 28 个键的绘制路径并不相同：26 个字母键由 [PinyinKey] 自绘圆角矩形，
 * 大写键/删除键是 XML 里的 ImageButton（外观由 drawable 背景 + 布局边距决定）。
 * 本对象把各项参数的定义域、默认值与 SeekBar 进度换算收敛到一处，
 * 让 [Prefs]、[PinyinKey]、[PinyinKeyboardView] 与键盘外观页共用同一套边界，
 * 不允许任何一处再写死圆角、间距或键高数值。
 *
 * 「间隙」的语义是相邻两键之间的空隙（左右与上下一致）：每个键四边各内缩
 * 半个间隙，两个相邻键的内缩量相加正好等于间隙值。0f 即无缝（键面连成一片）。
 *
 * 纯 JVM 逻辑，不依赖任何 Android API，可直接单测（见 KeyAppearanceTest）。
 */
object KeyAppearance {

    // ── 按键圆角半径（dp）──

    /** 圆角下界：0 为直角 */
    const val MIN_CORNER_DP = 0f

    /**
     * 圆角上界：48dp（2026-10-09 由 24dp 翻倍；外观页所有滑杆定义域同期 ×2）。
     *
     * 超过键高一半后按键会自然收成胶囊形（绘制层对半径有钳位，不会画出畸形图形，也不会崩），
     * 所以这里的安全性只与「形状是否还认得出来」有关，属用户自选的观感档。
     */
    const val MAX_CORNER_DP = 48f

    /** 圆角步进：键盘外观页 SeekBar 逐格 1dp */
    const val CORNER_STEP_DP = 1f

    /** 默认圆角：5dp（2026-09-23 定；此前的 1dp 已被取代） */
    const val DEFAULT_CORNER_DP = 5f

    // ── 按键间隙（dp）──

    /** 间隙下界：0 为无缝 */
    const val MIN_GAP_DP = 0f

    /**
     * 间隙上界：16dp（2026-10-09 由 8dp 扩两倍）。
     *
     * 代价说清楚：360dp 宽屏上最窄的字母键约 36dp，最大档每键四边各内缩 8dp，仍有 20dp 可点
     * （等于项目触控基线）；320dp 小屏的最窄键约 31dp，最大档只剩 15dp —— 那时需要用户自己拉回滑杆。
     * 越界不会崩、不会夹到负数（有钳位），属自选极端档。
     */
    const val MAX_GAP_DP = 16f

    /** 间隙步进：0.5dp（够细，且 0.5 在二进制里可精确表示，往返换算不会漂） */
    const val GAP_STEP_DP = 0.5f

    /** 默认间隙：2dp（2026-09-23 定；4 个步进，此前的 0.5dp 已被取代） */
    const val DEFAULT_GAP_DP = 2f

    /** SeekBar 最大进度（圆角：见 [MIN_CORNER_DP]~[MAX_CORNER_DP]，步进 [CORNER_STEP_DP]）。由边界与步进推导，测试守卫一致性 */
    val CORNER_PROGRESS_MAX: Int = progressSteps(MIN_CORNER_DP, MAX_CORNER_DP, CORNER_STEP_DP)

    /** SeekBar 最大进度（间隙：见 [MIN_GAP_DP]~[MAX_GAP_DP]，步进 [GAP_STEP_DP]） */
    val GAP_PROGRESS_MAX: Int = progressSteps(MIN_GAP_DP, MAX_GAP_DP, GAP_STEP_DP)

    // ── 按键高度（dp）──

    /** 高度下界：再矮就放不下「字母 + 韵母提示」两行字，触控目标也低于常用基线 */
    const val MIN_KEY_HEIGHT_DP = 40f

    /**
     * 高度上界（dp）。挑值的约束是「三行加附件后仍给宿主留出输入区」：
     * 3 × 本值 + 候选栏（46dp）+ 拼音条（18dp）+ 底栏（56dp）必须落在测试守卫的屏幕预算内
     * （见 `KeyAppearanceTest` 的留白断言，改这里先跑测试）。
     * 剪贴板 / 图库面板取字母区实高 + 底排实高并收起底排，键盘总高不变；
     * 面板另有可用高夹取，本项放大不会把面板顶出屏幕。
     */
    const val MAX_KEY_HEIGHT_DP = 90f

    /** 高度步进：2dp（观感可辨的最小变化；再细会让 SeekBar 格数过多而难以点准） */
    const val KEY_HEIGHT_STEP_DP = 2f

    /**
     * 默认键高：66dp。
     *
     * 与 `keyboard_pinyin.xml` 里三行的 66dp **刻意取同一个数**：默认值即「用户没动过滑杆时的原始观感」，
     * 两者一旦分叉，从没打开过外观页的用户会在首次 `configure()` 后看到键盘莫名变高或变矮。
     * 这条不变式由 `CandidateRowsTest` 直接对拍 XML（数字改了这里也要改，别只改注释）。
     * 三行容器的键都是 `match_parent`，行高定全行；三行套同一个值，键盘不会出现「行高参差」。
     */
    const val DEFAULT_KEY_HEIGHT_DP = 66f

    /** 底栏（符号/数字/空格/回车行）高度定义域（dp）：默认 56dp（与 keyboard_pinyin.xml 一致），步进 1dp */
    const val MIN_BOTTOM_HEIGHT_DP = 30f
    const val MAX_BOTTOM_HEIGHT_DP = 99f
    const val BOTTOM_HEIGHT_STEP_DP = 1f
    const val DEFAULT_BOTTOM_HEIGHT_DP = 56f

    /** 增高鞋垫（面板最底部空白垫高行）定义域（dp）：0 = 不显示、不绘制，步进 1dp */
    const val MIN_BOTTOM_INSET_DP = 0f
    const val MAX_BOTTOM_INSET_DP = 50f
    const val BOTTOM_INSET_STEP_DP = 1f
    const val DEFAULT_BOTTOM_INSET_DP = 0f

    /** 底栏右移（符号/数字/空格/回车行左侧留白，避开类原生系统左下角收起键）定义域（dp）：默认 0dp，步进 1dp */
    const val MIN_BOTTOM_SHIFT_DP = 0f
    const val MAX_BOTTOM_SHIFT_DP = 120f
    const val BOTTOM_SHIFT_STEP_DP = 1f
    const val DEFAULT_BOTTOM_SHIFT_DP = 0f

    /** 底栏右移最大占行宽比例（窄屏防挤压死键） */
    const val MAX_BOTTOM_SHIFT_RATIO = 0.45f

    /** 底栏文字与图标缩放下限（与悬浮模式同口径） */
    const val MIN_BOTTOM_SHIFT_SCALE = 0.72f

    // ── 9 键拼音左右列宽（dp）：0 = 自动（沿用底栏宽），自定义 24~96，彼此独立 ──

    /** 自定义列宽下限（低于此值符号与角标无法辨认）；0 保留给「自动」 */
    const val MIN_T9_COL_DP = 24f
    const val MAX_T9_COL_DP = 96f
    const val T9_COL_STEP_DP = 1f
    const val DEFAULT_T9_COL_DP = 0f

    /** 侧列最小可用宽（dp）：与自定义下限同值 */
    const val MIN_ACTIVE_T9_COL_DP = MIN_T9_COL_DP

    /** SeekBar 最大进度（0 = 自动；1..73 对应 24..96dp，步进 1dp） */
    val T9_COL_PROGRESS_MAX: Int = progressSteps(MIN_T9_COL_DP, MAX_T9_COL_DP, T9_COL_STEP_DP) + 1

    /** SeekBar 最大进度（高度：见 [MIN_KEY_HEIGHT_DP]~[MAX_KEY_HEIGHT_DP]，步进 [KEY_HEIGHT_STEP_DP]） */
    val KEY_HEIGHT_PROGRESS_MAX: Int = progressSteps(MIN_KEY_HEIGHT_DP, MAX_KEY_HEIGHT_DP, KEY_HEIGHT_STEP_DP)

    /** SeekBar 最大进度（底栏高度：见 [MIN_BOTTOM_HEIGHT_DP]~[MAX_BOTTOM_HEIGHT_DP]，步进 [BOTTOM_HEIGHT_STEP_DP]） */
    val BOTTOM_HEIGHT_PROGRESS_MAX: Int = progressSteps(MIN_BOTTOM_HEIGHT_DP, MAX_BOTTOM_HEIGHT_DP, BOTTOM_HEIGHT_STEP_DP)

    /** SeekBar 最大进度（增高鞋垫：见 [MIN_BOTTOM_INSET_DP]~[MAX_BOTTOM_INSET_DP]，步进 [BOTTOM_INSET_STEP_DP]） */
    val BOTTOM_INSET_PROGRESS_MAX: Int = progressSteps(MIN_BOTTOM_INSET_DP, MAX_BOTTOM_INSET_DP, BOTTOM_INSET_STEP_DP)

    /** SeekBar 最大进度（底栏右移：见 [MIN_BOTTOM_SHIFT_DP]~[MAX_BOTTOM_SHIFT_DP]，步进 [BOTTOM_SHIFT_STEP_DP]） */
    val BOTTOM_SHIFT_PROGRESS_MAX: Int = progressSteps(MIN_BOTTOM_SHIFT_DP, MAX_BOTTOM_SHIFT_DP, BOTTOM_SHIFT_STEP_DP)

    /** 把任意输入钳到高度定义域内，并对齐到 [KEY_HEIGHT_STEP_DP] 的整数倍 */
    fun clampKeyHeightDp(dp: Float): Float =
        snap(dp, MIN_KEY_HEIGHT_DP, MAX_KEY_HEIGHT_DP, DEFAULT_KEY_HEIGHT_DP, KEY_HEIGHT_STEP_DP)

    /** 高度 dp → SeekBar 进度 */
    fun keyHeightDpToProgress(dp: Float): Int =
        ((clampKeyHeightDp(dp) - MIN_KEY_HEIGHT_DP) / KEY_HEIGHT_STEP_DP).roundToInt()
            .coerceIn(0, KEY_HEIGHT_PROGRESS_MAX)

    /** SeekBar 进度 → 高度 dp */
    fun keyHeightProgressToDp(progress: Int): Float =
        clampKeyHeightDp(MIN_KEY_HEIGHT_DP + progress.coerceIn(0, KEY_HEIGHT_PROGRESS_MAX) * KEY_HEIGHT_STEP_DP)

    /** 把任意输入钳到底栏高度定义域内，并对齐到 [BOTTOM_HEIGHT_STEP_DP] 的整数倍 */
    fun clampBottomHeightDp(dp: Float): Float =
        snap(dp, MIN_BOTTOM_HEIGHT_DP, MAX_BOTTOM_HEIGHT_DP, DEFAULT_BOTTOM_HEIGHT_DP, BOTTOM_HEIGHT_STEP_DP)

    /** 底栏高度 dp → SeekBar 进度 */
    fun bottomHeightDpToProgress(dp: Float): Int =
        ((clampBottomHeightDp(dp) - MIN_BOTTOM_HEIGHT_DP) / BOTTOM_HEIGHT_STEP_DP).roundToInt()
            .coerceIn(0, BOTTOM_HEIGHT_PROGRESS_MAX)

    /** SeekBar 进度 → 底栏高度 dp */
    fun bottomHeightProgressToDp(progress: Int): Float =
        clampBottomHeightDp(MIN_BOTTOM_HEIGHT_DP + progress.coerceIn(0, BOTTOM_HEIGHT_PROGRESS_MAX) * BOTTOM_HEIGHT_STEP_DP)

    /** 把任意输入钳到增高鞋垫定义域内，并对齐到 [BOTTOM_INSET_STEP_DP] 的整数倍 */
    fun clampBottomInsetDp(dp: Float): Float =
        snap(dp, MIN_BOTTOM_INSET_DP, MAX_BOTTOM_INSET_DP, DEFAULT_BOTTOM_INSET_DP, BOTTOM_INSET_STEP_DP)

    /** 增高鞋垫 dp → SeekBar 进度 */
    fun bottomInsetDpToProgress(dp: Float): Int =
        ((clampBottomInsetDp(dp) - MIN_BOTTOM_INSET_DP) / BOTTOM_INSET_STEP_DP).roundToInt()
            .coerceIn(0, BOTTOM_INSET_PROGRESS_MAX)

    /** SeekBar 进度 → 增高鞋垫 dp */
    fun bottomInsetProgressToDp(progress: Int): Float =
        clampBottomInsetDp(MIN_BOTTOM_INSET_DP + progress.coerceIn(0, BOTTOM_INSET_PROGRESS_MAX) * BOTTOM_INSET_STEP_DP)

    /** 把任意输入钳到底栏右移定义域内，并对齐到 [BOTTOM_SHIFT_STEP_DP] 的整数倍 */
    fun clampBottomShiftDp(dp: Float): Float =
        snap(dp, MIN_BOTTOM_SHIFT_DP, MAX_BOTTOM_SHIFT_DP, DEFAULT_BOTTOM_SHIFT_DP, BOTTOM_SHIFT_STEP_DP)

    /** 底栏右移 dp → SeekBar 进度 */
    fun bottomShiftDpToProgress(dp: Float): Int =
        ((clampBottomShiftDp(dp) - MIN_BOTTOM_SHIFT_DP) / BOTTOM_SHIFT_STEP_DP).roundToInt()
            .coerceIn(0, BOTTOM_SHIFT_PROGRESS_MAX)

    /** SeekBar 进度 → 底栏右移 dp */
    fun bottomShiftProgressToDp(progress: Int): Float =
        clampBottomShiftDp(MIN_BOTTOM_SHIFT_DP + progress.coerceIn(0, BOTTOM_SHIFT_PROGRESS_MAX) * BOTTOM_SHIFT_STEP_DP)

    /** 按行宽上限夹取实际右移像素，避免窄屏把按键挤成 0 */
    fun effectiveBottomShiftPx(requestedShiftPx: Int, rowWidthPx: Int): Int {
        if (requestedShiftPx <= 0 || rowWidthPx <= 0) return 0
        val maxPx = (rowWidthPx * MAX_BOTTOM_SHIFT_RATIO).roundToInt().coerceAtLeast(0)
        return requestedShiftPx.coerceAtMost(maxPx)
    }

    /** 右移后剩余宽度占内宽的比例（钳到 [MIN_BOTTOM_SHIFT_SCALE]..1f，用于缩放底排字号与图标内边距） */
    fun bottomShiftWidthFactor(effectiveShiftPx: Int, innerWidthPx: Int): Float {
        if (effectiveShiftPx <= 0 || innerWidthPx <= 0) return 1f
        val remaining = (innerWidthPx - effectiveShiftPx).coerceAtLeast(1)
        return (remaining.toFloat() / innerWidthPx.toFloat()).coerceIn(MIN_BOTTOM_SHIFT_SCALE, 1f)
    }

    /** 把任意输入钳到 9 键侧列宽定义域内（0 = 自动；非零抬到 [MIN_T9_COL_DP] 并逐步进对齐） */
    fun clampT9ColDp(dp: Float): Float {
        if (dp.isNaN() || dp.isInfinite()) return DEFAULT_T9_COL_DP
        if (dp <= 0f) return DEFAULT_T9_COL_DP
        return snap(dp, MIN_T9_COL_DP, MAX_T9_COL_DP, DEFAULT_T9_COL_DP, T9_COL_STEP_DP)
    }

    /** 9 键侧列宽 dp → SeekBar 进度（0 = 自动） */
    fun t9ColDpToProgress(dp: Float): Int {
        val v = clampT9ColDp(dp)
        if (v <= 0f) return 0
        return (((v - MIN_T9_COL_DP) / T9_COL_STEP_DP).roundToInt() + 1)
            .coerceIn(0, T9_COL_PROGRESS_MAX)
    }

    /** SeekBar 进度 → 9 键侧列宽 dp（0 = 自动，其余 24..96dp） */
    fun t9ColProgressToDp(progress: Int): Float {
        val p = progress.coerceIn(0, T9_COL_PROGRESS_MAX)
        if (p == 0) return DEFAULT_T9_COL_DP
        return clampT9ColDp(MIN_T9_COL_DP + (p - 1) * T9_COL_STEP_DP)
    }

    /**
     * 钳位左右侧列像素宽：各不超总宽 1/3（中列至少占 1/3 且不小于任一侧列），
     * 且不小于 [minSidePx]（窄屏自动让位于 1/3 上限）。总宽非正时原样返回，等 layout 回调。
     */
    fun clampT9SideWidthPx(
        reqLeftPx: Int,
        reqRightPx: Int,
        totalWidthPx: Int,
        minSidePx: Int,
    ): Pair<Int, Int> {
        if (totalWidthPx <= 0) return reqLeftPx to reqRightPx
        val cap = totalWidthPx / 3
        val minSide = minSidePx.coerceAtMost(cap)
        return reqLeftPx.coerceIn(minSide, cap) to reqRightPx.coerceIn(minSide, cap)
    }

    // ── 候选栏字距（dp）──

    /**
     * 候选词之间的**水平间隔**（2026-10-02 定：只调水平方向，垂直行高不动）。
     *
     * 语义与「按键间隙」一致：[DEFAULT_SPACING_DP] 指的是相邻两个候选之间的空隙 ——
     * 实现上每个候选左右各内缩「字距的一半」，两个相邻候选的内缩相加正好等于字距。
     */
    const val MIN_SPACING_DP = 5f

    /**
     * 字距上界：55dp（2026-10-09 由 30dp 上调，跨度 25→50 格翻倍）。
     *
     * 只影响候选之间的水平间隔：越大候选越疏、越依赖横向滚动，行高与栏高都不变，
     * 也不会把候选挤出屏幕外（容器是横向滚动的）。
     */
    const val MAX_SPACING_DP = 55f

    /** 字距步进：1dp（间隔是观感量，半格在候选栏上看不出来） */
    const val SPACING_STEP_DP = 1f

    /** 默认字距：12dp */
    const val DEFAULT_SPACING_DP = 12f

    /**
     * SeekBar 最大进度：[MIN_SPACING_DP]~[MAX_SPACING_DP]、每格 [SPACING_STEP_DP]。
     *
     * 写法从常量推导、不写死数字（BUG.md L-1291）：定义域 2026-10-09 翻倍过一次，
     * 而注释里的旧数字没跟着改，反而成了后续估预算的错依据。
     */
    val SPACING_PROGRESS_MAX: Int = progressSteps(MIN_SPACING_DP, MAX_SPACING_DP, SPACING_STEP_DP)

    /** 把任意输入钳到字距定义域内，并对齐到 [SPACING_STEP_DP] 的整数倍 */
    fun clampSpacingDp(dp: Float): Float =
        snap(dp, MIN_SPACING_DP, MAX_SPACING_DP, DEFAULT_SPACING_DP, SPACING_STEP_DP)

    /** 字距 dp → SeekBar 进度 */
    fun spacingDpToProgress(dp: Float): Int =
        ((clampSpacingDp(dp) - MIN_SPACING_DP) / SPACING_STEP_DP).roundToInt()
            .coerceIn(0, SPACING_PROGRESS_MAX)

    /** SeekBar 进度 → 字距 dp */
    fun spacingProgressToDp(progress: Int): Float =
        clampSpacingDp(MIN_SPACING_DP + progress.coerceIn(0, SPACING_PROGRESS_MAX) * SPACING_STEP_DP)

    /** 把任意输入钳到圆角定义域内，并对齐到 [CORNER_STEP_DP] 的整数倍 */
    fun clampCornerDp(dp: Float): Float = snap(dp, MIN_CORNER_DP, MAX_CORNER_DP, DEFAULT_CORNER_DP, CORNER_STEP_DP)

    /** 把任意输入钳到间隙定义域内，并对齐到 [GAP_STEP_DP] 的整数倍 */
    fun clampGapDp(dp: Float): Float = snap(dp, MIN_GAP_DP, MAX_GAP_DP, DEFAULT_GAP_DP, GAP_STEP_DP)

    /** 圆角 dp → SeekBar 进度 */
    fun cornerDpToProgress(dp: Float): Int =
        ((clampCornerDp(dp) - MIN_CORNER_DP) / CORNER_STEP_DP).roundToInt().coerceIn(0, CORNER_PROGRESS_MAX)

    /** SeekBar 进度 → 圆角 dp */
    fun cornerProgressToDp(progress: Int): Float =
        clampCornerDp(MIN_CORNER_DP + progress.coerceIn(0, CORNER_PROGRESS_MAX) * CORNER_STEP_DP)

    /** 间隙 dp → SeekBar 进度 */
    fun gapDpToProgress(dp: Float): Int =
        ((clampGapDp(dp) - MIN_GAP_DP) / GAP_STEP_DP).roundToInt().coerceIn(0, GAP_PROGRESS_MAX)

    /** SeekBar 进度 → 间隙 dp */
    fun gapProgressToDp(progress: Int): Float =
        clampGapDp(MIN_GAP_DP + progress.coerceIn(0, GAP_PROGRESS_MAX) * GAP_STEP_DP)

    /**
     * 键盘外观页数值文案：整数值不带小数（「6 dp」），半格值保留一位（「1.5 dp」）。
     *
     * 固定 Locale.US：与项目其他数值展示一致，避免某些区域设置把小数点渲染成逗号。
     */
    fun formatDp(dp: Float): String {
        // 非有限值退回 0：调用方理应传钳位后的值，这里只做最后一道防线
        val v = if (dp.isFinite()) dp else 0f
        return if (v == v.roundToInt().toFloat()) "${v.roundToInt()} dp"
        else String.format(Locale.US, "%.1f dp", v)
    }

    /** 进度格数 = 定义域跨度 / 步进（跨度不足一格时至少 1 格，避免 SeekBar 无意义） */
    private fun progressSteps(min: Float, max: Float, step: Float): Int {
        if (step <= 0f) return 0
        return ((max - min) / step).roundToInt().coerceAtLeast(1)
    }

    /**
     * 钳位 + 对齐步进。
     *
     * NaN / Infinity 一律退回 [fallback]：`coerceIn` 对 NaN 的比较恒为 false，
     * 直接放行会让 NaN 一路传到 `drawRoundRect`（把整个键面画空），必须在这里拦住。
     */
    private fun snap(value: Float, min: Float, max: Float, fallback: Float, step: Float): Float {
        if (value.isNaN() || value.isInfinite()) return fallback
        val snapped = (value / step).roundToInt() * step
        return snapped.coerceIn(min, max)
    }
}
