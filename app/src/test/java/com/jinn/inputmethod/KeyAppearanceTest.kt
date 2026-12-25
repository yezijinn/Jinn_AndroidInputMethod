package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * 键盘外观参数（圆角 / 间隙 / 键高）定义域测试，纯 JVM。
 *
 * 这些值会被三方共用：设置页滑杆、[Prefs] 持久化、[PinyinKeyboardView] 换算成像素，
 * 任何一处越界都会直接进到 `drawRoundRect`（圆角为 NaN 时整个键面会画不出来，
 * 内缩过大则把按键压没）。因此把定义域、步进与进度往返钉死在测试里。
 */
class KeyAppearanceTest {

    @Test
    fun corner_clampsToDomain() {
        assertEquals(KeyAppearance.MIN_CORNER_DP, KeyAppearance.clampCornerDp(-5f), 0f)
        assertEquals(KeyAppearance.MAX_CORNER_DP, KeyAppearance.clampCornerDp(99f), 0f)
        assertEquals(6f, KeyAppearance.clampCornerDp(6f), 0f)
    }

    @Test
    fun gap_clampsToDomain() {
        assertEquals(KeyAppearance.MIN_GAP_DP, KeyAppearance.clampGapDp(-0.5f), 0f)
        assertEquals(KeyAppearance.MAX_GAP_DP, KeyAppearance.clampGapDp(20f), 0f)
    }

    @Test
    fun gap_snapsToHalfStep() {
        assertEquals(3.5f, KeyAppearance.clampGapDp(3.3f), 0f)
        assertEquals(3.5f, KeyAppearance.clampGapDp(3.7f), 0f)
        assertEquals(3.0f, KeyAppearance.clampGapDp(3.1f), 0f)
    }

    /**
     * 键高（「键高」滑动条）：定义域 40~90dp、步进 2dp。
     *
     * 上下界是「还能用」的边界而不是美观边界：下界以下装不下韵母提示、上界以上 3 行会把键盘顶出小屏。
     */
    @Test
    fun keyHeight_clampsToDomainAndSnapsToStep() {
        assertEquals(KeyAppearance.MIN_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(-10f), 0f)
        assertEquals(KeyAppearance.MAX_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(240f), 0f)
        // 奇数对齐到最近的一格（步进 2dp）：53 → 54，55 → 56
        assertEquals(54f, KeyAppearance.clampKeyHeightDp(53f), 0f)
        assertEquals(56f, KeyAppearance.clampKeyHeightDp(55f), 0f)
        // 越界优先于步进：39 落到下界 40（下界本身就在网格上）
        assertEquals(40f, KeyAppearance.clampKeyHeightDp(39f), 0f)
    }

    /**
     * NaN / Infinity 必须退回默认值：`coerceIn` 对 NaN 的比较恒为 false，
     * 直接放行会让 NaN 一路传到绘制层。
     */
    @Test
    fun nonFiniteValues_fallBackToDefault() {
        assertEquals(KeyAppearance.DEFAULT_CORNER_DP, KeyAppearance.clampCornerDp(Float.NaN), 0f)
        assertEquals(KeyAppearance.DEFAULT_CORNER_DP, KeyAppearance.clampCornerDp(Float.POSITIVE_INFINITY), 0f)
        assertEquals(KeyAppearance.DEFAULT_GAP_DP, KeyAppearance.clampGapDp(Float.NaN), 0f)
        assertEquals(KeyAppearance.DEFAULT_GAP_DP, KeyAppearance.clampGapDp(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(KeyAppearance.DEFAULT_SPACING_DP, KeyAppearance.clampSpacingDp(Float.NaN), 0f)
        assertEquals(KeyAppearance.DEFAULT_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(Float.NaN), 0f)
        assertEquals(KeyAppearance.DEFAULT_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(Float.NEGATIVE_INFINITY), 0f)
    }

    /**
     * 候选字距（键盘外观页的「字距」滑杆，控制候选词之间的水平间隔）：
     * 与圆角 / 间隙同一套边界约定 —— 定义域 **5~55dp**（2026-10-02 定 5~30dp，2026-10-09 扩两倍）、整格 1dp。
     */
    @Test
    fun spacing_clampsToDomainAndSnapsToStep() {
        assertEquals(KeyAppearance.MIN_SPACING_DP, KeyAppearance.clampSpacingDp(-3f), 0f)
        // 下界外侧一律抬到下界：旧的 4dp（老定义域里的默认值）也要落到 5dp
        assertEquals(KeyAppearance.MIN_SPACING_DP, KeyAppearance.clampSpacingDp(4.4f), 0f)
        assertEquals(KeyAppearance.MAX_SPACING_DP, KeyAppearance.clampSpacingDp(99f), 0f)
        assertEquals(6f, KeyAppearance.clampSpacingDp(5.6f), 0f)
    }

    /** 默认值（圆角 5dp / 间隙 2dp / 字距 12dp / 键高 66dp）落在定义域内且恰在步进网格上 */
    @Test
    fun defaults_areInsideDomainAndOnStepGrid() {
        assertEquals(5f, KeyAppearance.DEFAULT_CORNER_DP, 0f)
        assertEquals(2f, KeyAppearance.DEFAULT_GAP_DP, 0f)
        // 字距默认 12dp（2026-10-02 定 10dp，2026-10-21 随默认键高一起调档）
        assertEquals(12f, KeyAppearance.DEFAULT_SPACING_DP, 0f)
        // 键高默认 66dp：XML 三个行容器必须同值。XML 只是默认档占位（configure() 在视图入窗口
        // 之前就按 prefs 落过行高，当前路径不会拿它测量），但占位与真源分叉后「两份值一致」这条
        // 约定就失效了。XML 那一半由 `CandidateRowsTest.布局尺寸与代码常量逐项一致` 机械对拍，
        // 这里只钉常量本身。
        assertEquals(66f, KeyAppearance.DEFAULT_KEY_HEIGHT_DP, 0f)
        assertEquals(90f, KeyAppearance.MAX_KEY_HEIGHT_DP, 0f)
        assertEquals(56f, KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP, 0f)
        assertEquals(30f, KeyAppearance.MIN_BOTTOM_HEIGHT_DP, 0f)
        assertEquals(99f, KeyAppearance.MAX_BOTTOM_HEIGHT_DP, 0f)
        assertEquals(0f, KeyAppearance.MIN_BOTTOM_INSET_DP, 0f)
        assertEquals(50f, KeyAppearance.MAX_BOTTOM_INSET_DP, 0f)
        assertTrue(KeyAppearance.DEFAULT_KEY_HEIGHT_DP in KeyAppearance.MIN_KEY_HEIGHT_DP..KeyAppearance.MAX_KEY_HEIGHT_DP)
        assertTrue(KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP in KeyAppearance.MIN_BOTTOM_HEIGHT_DP..KeyAppearance.MAX_BOTTOM_HEIGHT_DP)
        assertTrue(KeyAppearance.DEFAULT_CORNER_DP in KeyAppearance.MIN_CORNER_DP..KeyAppearance.MAX_CORNER_DP)
        assertTrue(KeyAppearance.DEFAULT_GAP_DP in KeyAppearance.MIN_GAP_DP..KeyAppearance.MAX_GAP_DP)
        assertTrue(KeyAppearance.DEFAULT_SPACING_DP in KeyAppearance.MIN_SPACING_DP..KeyAppearance.MAX_SPACING_DP)
        // 默认值必须能被钳位原样保留：否则「默认值」在读取时就会被改写，设置页显示与实际不一致
        assertEquals(KeyAppearance.DEFAULT_CORNER_DP, KeyAppearance.clampCornerDp(KeyAppearance.DEFAULT_CORNER_DP), 0f)
        assertEquals(KeyAppearance.DEFAULT_GAP_DP, KeyAppearance.clampGapDp(KeyAppearance.DEFAULT_GAP_DP), 0f)
        assertEquals(KeyAppearance.DEFAULT_SPACING_DP, KeyAppearance.clampSpacingDp(KeyAppearance.DEFAULT_SPACING_DP), 0f)
        assertEquals(KeyAppearance.DEFAULT_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(KeyAppearance.DEFAULT_KEY_HEIGHT_DP), 0f)
        assertEquals(KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP, KeyAppearance.clampBottomHeightDp(KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP), 0f)
        assertEquals(KeyAppearance.DEFAULT_BOTTOM_SHIFT_DP, KeyAppearance.clampBottomShiftDp(KeyAppearance.DEFAULT_BOTTOM_SHIFT_DP), 0f)
    }

    /**
     * SeekBar 上限 = 定义域跨度 / 步进。
     *
     * 2026-10-09（用户指定：外观页所有滑杆定义域 ×2）——圆角 24→48 格、间隙 16→32 格、
     * 字距 25→50 格、键高 20→40 格。数值变化必须同步这条，否则滑杆要么拖不到上界、要么越界。
     */
    @Test
    fun progressMax_matchesDomainAndStep() {
        assertEquals(48, KeyAppearance.CORNER_PROGRESS_MAX)
        assertEquals(32, KeyAppearance.GAP_PROGRESS_MAX)
        assertEquals(50, KeyAppearance.SPACING_PROGRESS_MAX)
        // 键高定义域 40~90dp、步进 2 ⇒ (90-40)/2 = 25 格（2026-10-09 上界由 120 收到 90）
        assertEquals(25, KeyAppearance.KEY_HEIGHT_PROGRESS_MAX)
        // 底栏高度定义域 30~99dp、步进 1 ⇒ (99-30)/1 = 69 格
        assertEquals(69, KeyAppearance.BOTTOM_HEIGHT_PROGRESS_MAX)
        assertEquals(50, KeyAppearance.BOTTOM_INSET_PROGRESS_MAX)
        assertEquals(120, KeyAppearance.BOTTOM_SHIFT_PROGRESS_MAX)
        assertEquals(73, KeyAppearance.T9_COL_PROGRESS_MAX)
        assertEquals(0f, KeyAppearance.clampT9ColDp(-5f), 0f)
        assertEquals(0f, KeyAppearance.clampT9ColDp(0f), 0f)
        assertEquals(24f, KeyAppearance.clampT9ColDp(10f), 0f)
        assertEquals(96f, KeyAppearance.clampT9ColDp(999f), 0f)
        assertEquals(0f, KeyAppearance.t9ColProgressToDp(0), 0f)
        assertEquals(24f, KeyAppearance.t9ColProgressToDp(1), 0f)
        assertEquals(48f, KeyAppearance.t9ColProgressToDp(25), 0f)
        assertEquals(96f, KeyAppearance.t9ColProgressToDp(73), 0f)
        assertEquals(0, KeyAppearance.t9ColDpToProgress(0f))
        assertEquals(1, KeyAppearance.t9ColDpToProgress(24f))
        assertEquals(25, KeyAppearance.t9ColDpToProgress(48f))
        assertEquals(73, KeyAppearance.t9ColDpToProgress(96f))
        assertEquals(360 to 360, KeyAppearance.clampT9SideWidthPx(400, 400, 1080, 24 * 3))
        assertEquals(72 to 72, KeyAppearance.clampT9SideWidthPx(0, 0, 1080, 72))
        assertEquals(400 to 400, KeyAppearance.clampT9SideWidthPx(400, 400, 0, 72))
        assertEquals(72 to 72, KeyAppearance.clampT9SideWidthPx(96 * 3, 96 * 3, 216, 72))
        assertEquals(
            KeyAppearance.MAX_BOTTOM_SHIFT_DP,
            KeyAppearance.bottomShiftProgressToDp(KeyAppearance.BOTTOM_SHIFT_PROGRESS_MAX),
            0f,
        )
        assertEquals(
            KeyAppearance.DEFAULT_BOTTOM_SHIFT_DP,
            KeyAppearance.bottomShiftProgressToDp(KeyAppearance.bottomShiftDpToProgress(KeyAppearance.DEFAULT_BOTTOM_SHIFT_DP)),
            0f,
        )
        assertEquals(0, KeyAppearance.effectiveBottomShiftPx(0, 1080))
        assertEquals(120, KeyAppearance.effectiveBottomShiftPx(120, 1080))
        assertEquals(324, KeyAppearance.effectiveBottomShiftPx(500, 720))
        assertEquals(1f, KeyAppearance.bottomShiftWidthFactor(0, 1000), 0.001f)
        assertEquals(0.8f, KeyAppearance.bottomShiftWidthFactor(200, 1000), 0.001f)
        assertEquals(KeyAppearance.MIN_BOTTOM_SHIFT_SCALE, KeyAppearance.bottomShiftWidthFactor(500, 1000), 0.001f)
        assertEquals(
            KeyAppearance.MAX_BOTTOM_HEIGHT_DP,
            KeyAppearance.bottomHeightProgressToDp(KeyAppearance.BOTTOM_HEIGHT_PROGRESS_MAX),
            0f,
        )
        assertEquals(
            KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP,
            KeyAppearance.bottomHeightProgressToDp(KeyAppearance.bottomHeightDpToProgress(KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP)),
            0f,
        )
        assertEquals(
            KeyAppearance.MAX_CORNER_DP,
            KeyAppearance.cornerProgressToDp(KeyAppearance.CORNER_PROGRESS_MAX),
            0f,
        )
        assertEquals(
            KeyAppearance.MAX_GAP_DP,
            KeyAppearance.gapProgressToDp(KeyAppearance.GAP_PROGRESS_MAX),
            0f,
        )
        assertEquals(
            KeyAppearance.MAX_SPACING_DP,
            KeyAppearance.spacingProgressToDp(KeyAppearance.SPACING_PROGRESS_MAX),
            0f,
        )
        assertEquals(
            KeyAppearance.MAX_KEY_HEIGHT_DP,
            KeyAppearance.keyHeightProgressToDp(KeyAppearance.KEY_HEIGHT_PROGRESS_MAX),
            0f,
        )
        // 往返换算不漂：进度 → dp → 进度 必须回到原值（整数步进，不应有累积误差）
        for (p in 0..KeyAppearance.SPACING_PROGRESS_MAX) {
            assertEquals(p, KeyAppearance.spacingDpToProgress(KeyAppearance.spacingProgressToDp(p)))
        }
    }

    /** 圆角：进度 ↔ dp 全量往返不漂移 */
    @Test
    fun cornerProgress_roundTripIsStable() {
        for (p in 0..KeyAppearance.CORNER_PROGRESS_MAX) {
            val dp = KeyAppearance.cornerProgressToDp(p)
            assertEquals("进度 $p 往返", p, KeyAppearance.cornerDpToProgress(dp))
        }
    }

    /** 间隙：进度 ↔ dp 全量往返不漂移（0.5 步进在二进制里可精确表示） */
    @Test
    fun gapProgress_roundTripIsStable() {
        for (p in 0..KeyAppearance.GAP_PROGRESS_MAX) {
            val dp = KeyAppearance.gapProgressToDp(p)
            assertEquals("进度 $p 往返", p, KeyAppearance.gapDpToProgress(dp))
        }
    }

    /** 键高：进度 ↔ dp 全量往返不漂移（步进 2dp，整数运算不应有累积误差） */
    @Test
    fun keyHeightProgress_roundTripIsStable() {
        for (p in 0..KeyAppearance.KEY_HEIGHT_PROGRESS_MAX) {
            val dp = KeyAppearance.keyHeightProgressToDp(p)
            assertEquals("进度 $p 往返", p, KeyAppearance.keyHeightDpToProgress(dp))
        }
    }

    @Test
    fun progress_outOfRangeIsClamped() {
        assertEquals(KeyAppearance.MAX_CORNER_DP, KeyAppearance.cornerProgressToDp(999), 0f)
        assertEquals(KeyAppearance.MIN_CORNER_DP, KeyAppearance.cornerProgressToDp(-3), 0f)
        assertEquals(KeyAppearance.MAX_GAP_DP, KeyAppearance.gapProgressToDp(999), 0f)
        assertEquals(KeyAppearance.MIN_GAP_DP, KeyAppearance.gapProgressToDp(-1), 0f)
        assertEquals(KeyAppearance.MAX_KEY_HEIGHT_DP, KeyAppearance.keyHeightProgressToDp(999), 0f)
        assertEquals(KeyAppearance.MIN_KEY_HEIGHT_DP, KeyAppearance.keyHeightProgressToDp(-2), 0f)
    }

    @Test
    fun formatDp_keepsIntegerAndHalfForms() {
        assertEquals("0 dp", KeyAppearance.formatDp(0f))
        assertEquals("6 dp", KeyAppearance.formatDp(6f))
        assertEquals("24 dp", KeyAppearance.formatDp(24f))
        assertEquals("1.5 dp", KeyAppearance.formatDp(1.5f))
        assertEquals("0 dp", KeyAppearance.formatDp(Float.NaN))
    }

    /**
     * 间隙上界要「按得动」：每键四边各内缩一半（= 间隙 / 2）。
     *
     * 2026-10-09 上界由 8dp 扩到 16dp（用户指定外观页滑杆定义域 ×2）。代价写清楚：
     * 360dp 宽屏上最窄的字母键约 36dp，最大档内缩 8dp 后仍有 **20dp**（等于项目触控基线）；
     * 而 320dp 宽的小屏（最窄键约 31dp）在最大档只剩 15dp —— 那时要用户自己把滑杆拉回。
     * 本用例保证的是「常见宽度下不缺斤少两」，不是「任意宽度下都好用」，后者靠钳位保证不出负数。
     */
    @Test
    fun maxGap_keepsNarrowestKeyTappable() {
        val insetDp = KeyAppearance.MAX_GAP_DP / 2f
        assertEquals(8f, insetDp, 0f)
        val narrowestKeyDp = 36f
        assertTrue("360dp 屏上最窄键被间隙压没", narrowestKeyDp - insetDp * 2f >= 20f)
        assertTrue("320dp 屏的最窄键宽度应为正（钳位不许出现负宽）", 31f - insetDp * 2f > 0f)
    }

    /** 键高上界 90dp 不能把键盘顶满屏：三行 + 候选栏 + 拼音条 + 底栏 ≤ 490dp */
    @Test
    fun maxKeyHeight_leavesRoomForHost() {
        val totalDp = KeyAppearance.MAX_KEY_HEIGHT_DP * 3 + 46 + 18 + 56
        assertTrue("键高上界会把键盘顶满屏：$totalDp dp", totalDp <= 490f)
    }

    /**
     * 默认值的说明文字必须跟着常量走（BUG.md L-1425，与 L-1291 同型）。
     *
     * 「54dp」是上一档的值：常量改成 66f / 28f 后注释没跟，代码照跑、测试照绿 —— 只有把说明文字
     * 从常量拼出来对拍才拦得住。这类旧数字会变成后续估预算、判「注释与常量是否分叉」的错依据。
     */
    @Test
    fun 默认值的说明必须与常量一致() {
        val heightDp = KeyAppearance.DEFAULT_KEY_HEIGHT_DP.roundToInt()
        val keyAppearance = TestSources.rawSourceOfShortName("KeyAppearance.kt")
        assertTrue(
            "键高 KDoc 必须写当前默认值 ${heightDp}dp",
            "默认键高：${heightDp}dp" in keyAppearance,
        )
        assertTrue(
            "键高 KDoc 里「与 XML 同值」那句必须写当前默认值 ${heightDp}dp",
            "三行的 ${heightDp}dp" in keyAppearance,
        )
        val candidateSp = CandidateText.DEFAULT_SP.roundToInt()
        // 窗口收在「候选字号的 KDoc 到属性声明之间」，免得别的段落里一句同样的措辞蒙混过关
        val prefsDoc = TestSources.window(
            TestSources.rawSourceOfShortName("Prefs.kt"),
            "候选文字字号（sp，",
            "var candidateTextSp: Float",
        )
        assertTrue("候选字号 KDoc 必须写当前默认值 ${candidateSp}sp", "默认 ${candidateSp}sp" in prefsDoc)
    }

    /**
     * 六个外观参数（+ 拼音字号）的**读取侧**必须钳位。
     *
     * 写入侧有 setter 兜着，读取侧只靠 getter：历史配置 / 外部写入越界时，圆角与字号会直达绘制 ——
     * 巨大字距把每个候选撑到屏幕外、字号过大把候选栏撑满整屏、过小连字都点不中。
     * 这里不另建判据，只把「getter 调的是哪个钳位函数」与常量侧对拍。
     */
    @Test
    fun 外观参数的读取侧必须钳位() {
        val src = TestSources.codeSource("Prefs.kt")
        val want = listOf(
            "keyCornerDp" to "KeyAppearance.clampCornerDp",
            "keyGapDp" to "KeyAppearance.clampGapDp",
            "keyHeightDp" to "KeyAppearance.clampKeyHeightDp",
            "bottomHeightDp" to "KeyAppearance.clampBottomHeightDp",
            "bottomInsetDp" to "KeyAppearance.clampBottomInsetDp",
            "bottomShiftDp" to "KeyAppearance.clampBottomShiftDp",
            "candidateTextSp" to "CandidateText.clampSp",
            "candidateSpacingDp" to "KeyAppearance.clampSpacingDp",
            "pinyinTextSp" to "CandidateText.clampPinyinSp",
            "keyTransparencyPercent" to "KeyTransparency.clampPercent",
        )
        for ((prop, clamp) in want) {
            val getter = Regex("""(?s)var $prop\s*:\s*\w+\s*\n\s*get\(\) = ([\w.]+)\(""")
                .find(src)?.groupValues?.get(1)
                ?: error("找不到 $prop 的 getter（改名 / 换了写法 ⇒ 同步本用例）")
            assertEquals("$prop 的读取侧必须钳位", clamp, getter)
        }
    }

    @Test
    fun simpleCalculator_evaluatesArithmeticAndTrailingExpressions() {
        assertEquals("24", SimpleCalculator.evaluate("12+3*4"))
        assertEquals("60", SimpleCalculator.evaluate("(12+3)*4"))
        assertEquals("2.5", SimpleCalculator.evaluate("10/4"))
        assertEquals("0.3", SimpleCalculator.evaluate("0.1+0.2"))
        assertEquals("3", SimpleCalculator.evaluate("-5+8"))
        assertEquals("14", SimpleCalculator.evaluate("2*3+8="))
        assertEquals("3", SimpleCalculator.evaluate("√9"))
        assertEquals("5", SimpleCalculator.evaluate("√(9+16)"))
        assertEquals("5", SimpleCalculator.evaluate("1+√16"))
        assertEquals("6", SimpleCalculator.evaluate("2√9"))
        assertEquals("-3", SimpleCalculator.evaluate("-√9"))
        assertEquals("1.5", SimpleCalculator.evaluate("√2.25"))
        assertEquals("2", SimpleCalculator.evaluate("2/3*3"))
        assertEquals("1", SimpleCalculator.evaluate("1/3*3"))
        assertEquals("2", SimpleCalculator.evaluate("√2*√2"))
        assertNull(SimpleCalculator.evaluate("√-4"))
        assertNull(SimpleCalculator.evaluate("5/0"))
        assertNull(SimpleCalculator.evaluate("12+"))

        val trailing = SimpleCalculator.evaluateTrailing("价格 12+3*4")
        assertNotNull(trailing)
        assertEquals(6, trailing!!.exprLength)
        assertEquals("24", trailing.result)

        val trailingEq = SimpleCalculator.evaluateTrailing("合计=12+3")
        assertEquals(4, trailingEq?.exprLength)
        assertEquals("15", trailingEq?.result)

        val trailingNumPrefix = SimpleCalculator.evaluateTrailing("100 2+3")
        assertEquals(3, trailingNumPrefix?.exprLength)
        assertEquals("5", trailingNumPrefix?.result)

        val trailingDot = SimpleCalculator.evaluateTrailing("完成.1+2")
        assertEquals(3, trailingDot?.exprLength)
        assertEquals("3", trailingDot?.result)

        val trailingDash = SimpleCalculator.evaluateTrailing("item- 1+2")
        assertEquals(3, trailingDash?.exprLength)
        assertEquals("3", trailingDash?.result)

        assertNull(SimpleCalculator.evaluateTrailing("1+2 "))

        val trailingSqrt = SimpleCalculator.evaluateTrailing("结果 √(9+16)")
        assertNotNull(trailingSqrt)
        assertEquals(7, trailingSqrt!!.exprLength)
        assertEquals("5", trailingSqrt.result)
    }

    @Test
    fun digitNumpad_hasFiveSymbolsAndCalculateButton() {
        val src = TestSources.codeSource("NineKeyBoards.kt")
        val pad = TestSources.window(src, "internal class DigitNumpadView(", "internal object SimpleCalculator")
        assertTrue("左列应包含 + - * / √ 五个算符", "listOf(\"+\", \"-\", \"*\", \"/\", \"√\")" in pad)
        assertTrue("右列应包含计算按钮", "createKeyView(\"计算\", \"计算\")" in pad)
        assertTrue("右列应包含 https:// 按钮", "createKeyView(\"https://\", \"https://\")" in pad)
        assertTrue("右列应包含 .com 按钮", "createKeyView(\".com\", \".com\")" in pad)
        assertTrue("右列应包含 @ 按钮", "createKeyView(\"@\", \"@\")" in pad)
        assertFalse("九宫格右列不再重复底栏空格", "createKeyView(\"空格\"" in pad)
        assertFalse("九宫格右列不再重复底栏回车", "createKeyView(\"回车\"" in pad)
        assertFalse("九宫格右列不再重复底栏返回", "createKeyView(\"返回\"" in pad)
    }
}
