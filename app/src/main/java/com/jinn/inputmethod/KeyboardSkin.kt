package com.jinn.inputmethod

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 皮肤的亮色 / 暗色归属。
 *
 * 这是**显式声明**的审美分组，不按键面亮度推导（见文件头说明）：它同时充当
 * 「只能选进哪一档槽位」的约束与「令牌皮肤吃哪档色板」的依据。
 */
enum class SkinTone {
    /** 亮色系：浅键面 + 深字 */
    LIGHT,

    /** 暗色系：深键面 + 浅字 */
    DARK,
}

/**
 * 键盘皮肤定义与解析（现役 32 套：原黑 / 原白 + 30 套配色皮肤）。
 *
 * 约束（改动前先读）：
 *  - **零位图**：皮肤只用色值与渐变参数表达，绘制由 [PinyinKey] 自绘完成 ——
 *    Release APK 约 3.1MiB / 上限 5MiB，新增贴图/字体仍会明显增压；
 *  - 两套令牌皮肤（[LEGACY_DARK] 原黑 / [LEGACY_LIGHT] 原白）是全空覆盖：字段为 null 表示
 *    沿用 `R.color.*` 令牌，`KeyTransparency` 0% 时的历史观感必须逐像素保持（[isToken] 与
 *    `KeyboardSkinTest` 守卫这一点）。它们固定吃自己那一档色板（见 [tokenPaletteDark]），
 *    不再跟随当前主题 —— 否则「原白」在夜间会自己变黑，与「用户选定的皮肤」语义冲突；
 *  - 亮色 / 暗色归属由 [KeyboardSkin.tone] 显式声明，不按键面亮度推导：彩虹的首键亮度
 *    0.543 低于 [BRIGHT_THRESHOLD]，推导会把它判成暗色；分组还是审美判断，不该被排序算法改；
 *  - 与半透明 / 圆角 / 间隙正交：皮肤只提供基色与质感参数，面 alpha 仍由
 *    [KeyTransparency] 统一注入（[visualFor] 负责把 alpha 合成进最终色）；
 *  - 配色皮肤自带色值，不随亮色 / 暗色主题切换（与键盘外观页的固定极光同思路）；
 *  - 色值一律 8 位 ARGB：**填充色**要求 alpha = 255（不透明度交给透明度滑杆统一控制），
 *    描边色允许自带 alpha（半透明高光是有意设计，滑杆按比例缩放它，见 [KeyTransparency.scaleAlpha]）。
 */
data class KeyboardSkin(
    val id: String,
    val label: String,
    /**
     * 亮色系 / 暗色系归属（见 [SkinTone]）。
     *
     * 决定两件事：① 该皮肤只能被选进对应档位的槽位（亮色槽见 `Prefs.skinLightId`、
     * 暗色槽见 `Prefs.skinDarkId`），
     * ② 令牌皮肤按哪一档色板解析 `R.color.*`（见 [tokenPaletteDark]）。
     */
    val tone: SkinTone,
    /** 键面填充首色；null = `R.color.kb_key` */
    val keyFill: Int? = null,
    /** 键面填充次色：与首色不同即绘制线性渐变；null = 纯色 */
    val keyFill2: Int? = null,
    /** 渐变角度（度，0 = 左→右，90 = 上→下） */
    val gradientAngle: Float = 90f,
    /** 按压态填充；null = 由首色加深推导（纯色键面下等价于压暗） */
    val keyPressed: Int? = null,
    /** 键面描边宽度（dp，0 = 无描边） */
    val strokeWidthDp: Float = 0f,
    /** 键面描边色；null = 无描边 */
    val strokeColor: Int? = null,
    /** 底边「键帽厚度」（dp，0 = 无）—— 复古机械键的立体感来源 */
    val bottomThicknessDp: Float = 0f,
    /** 底边厚度色；null = 描边色，缺省再退化为首色加深 */
    val bottomThicknessColor: Int? = null,
    /** 字色；null = `R.color.kb_key_text` */
    val glyph: Int? = null,
    /**
     * 功能键与候选区的主文字 / 图标色；null = `R.color.text_primary`。
     *
     * 功能键（空格 / 回车 / 大写 / 删除）、候选词、符号分组标签、候选项、候选栏按钮、方向键
     * 的「面」都由本皮肤接管；若文字仍用主题色，亮白主题下会出现「深底 + 深字」撞色
     * （磨砂 / 极光的深色功能键上文字不可读），因此必须一并覆盖。
     */
    val functionGlyph: Int? = null,
    /** 功能键次要文字（空格键顶部小字、页码、候选提示）；null = `R.color.text_secondary`，允许带 alpha */
    val functionHint: Int? = null,
    /** 双拼提示字色；null = 字色 + alpha 160（现状） */
    val hint: Int? = null,
    /** 红色提示色；null = `R.color.kb_key_hint_red` */
    val hintRed: Int? = null,
    /** 彩虹皮肤：26 键按序取色的起始色相（0~360）；null = 不用逐键取色 */
    val rainbowHue: Float? = null,
    /** 彩虹皮肤：相邻键的色相步长（度） */
    val rainbowStep: Float = 360f / 26f,
    /** 功能键（空格 / 回车 / 符号…）填充；null = `R.color.key_bg` */
    val functionFill: Int? = null,
    /** 功能键描边；null = `R.color.card_stroke` */
    val functionStroke: Int? = null,
    /** 候选栏底色；null = `R.color.kb_candidate_bg` */
    val candidateBar: Int? = null,
    /** 键盘背板底色；null = `R.color.kb_bg` */
    val plate: Int? = null,
    /** 强调色（大写锁定 / 分组标签选中）；null = `R.color.accent` */
    val accent: Int? = null,
) {

    /**
     * 是否为令牌皮肤：全部色覆盖为空即沿用 `R.color.*` 令牌。
     *
     * 只要有一个覆盖（或启用彩虹取色）就不再是令牌皮肤 —— 绘制路径据此在
     * 「历史纯色路径」与「皮肤路径」之间二选一。当前仅 [LEGACY_DARK] / [LEGACY_LIGHT] 为 true。
     */
    val isToken: Boolean
        get() = keyFill == null && keyFill2 == null && keyPressed == null &&
            strokeColor == null && bottomThicknessColor == null && glyph == null &&
            hint == null && hintRed == null && functionFill == null &&
            functionStroke == null && candidateBar == null && plate == null &&
            accent == null && rainbowHue == null &&
            functionGlyph == null && functionHint == null
}

/**
 * 单个键的运行时视觉参数（已按当前面透明度合成完毕）。
 *
 * [PinyinKey] 只读本结构，不再自己读 Prefs 或算 alpha：颜色来源单点收敛在
 * [KeyboardSkins.visualFor]，便于单测与「透明度 × 皮肤」正交性的验证。
 */
data class KeyVisual(
    /** 键面首色（已含 alpha） */
    val face: Int,
    /** 键面次色（已含 alpha）；与 [face] 相等表示纯色 */
    val face2: Int,
    /** 按压态填充（已含 alpha） */
    val pressed: Int,
    /** 渐变角度（度） */
    val gradientAngle: Float,
    /** 描边宽度（px，0 = 无） */
    val strokeWidthPx: Float,
    /** 描边色（已含 alpha） */
    val strokeColor: Int,
    /** 底边厚度（px，0 = 无） */
    val thicknessPx: Float,
    /** 底边厚度色 */
    val thicknessColor: Int,
    /** 字色 */
    val glyph: Int,
    /** 双拼提示字色 */
    val hint: Int,
    /** 红色提示色 */
    val hintRed: Int,
)

/**
 * 皮肤清单与解析（纯函数，见 `KeyboardSkinTest`）。
 *
 * 解析职责：把「皮肤 + 键序号 + 面透明度 + 密度」换算成 [KeyVisual]；
 * 未覆盖的项由调用方传入的默认令牌色兜底（默认皮肤因此与历史逐像素一致）。
 */
object KeyboardSkins {

    /** 暗色档首位兼出厂预设：松烟（松烟墨韵） */
    const val SONGYAN_ID = "songyan"

    /** 亮色档首位兼出厂预设：宣纸（宣纸素笺） */
    const val XUANZHI_ID = "xuanzhi"

    /**
     * 新用户两档槽位的缺省皮肤：亮色宣纸、暗色松烟。
     */
    const val INITIAL_LIGHT_ID = XUANZHI_ID
    const val INITIAL_DARK_ID = SONGYAN_ID

    /** 彩虹皮肤：HSV 饱和度与明度（固定值，保证键面文字对比度达标） */
    private const val RAINBOW_SATURATION = 0.62f
    private const val RAINBOW_VALUE = 0.96f

    /** 松烟：暗色档首位兼出厂预设（暖炭墨背板 + 微立体暖岩灰键帽 + 琥珀金强调） */
    val SONGYAN = KeyboardSkin(
        id = SONGYAN_ID,
        label = "松烟",
        tone = SkinTone.DARK,
        keyFill = 0xFF282522.toInt(),
        keyFill2 = 0xFF211F1C.toInt(),
        gradientAngle = 90f,
        keyPressed = 0xFF36322D.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x1FFFFFFF.toInt(),
        bottomThicknessDp = 1.5f,
        bottomThicknessColor = 0xFF0D0C0B.toInt(),
        glyph = 0xFFF2EDE4.toInt(),
        functionGlyph = 0xFFEAE5DC.toInt(),
        functionHint = 0xA8B5ACA0.toInt(),
        hint = 0xB39B948A.toInt(),
        hintRed = 0xFFE8835C.toInt(),
        functionFill = 0xFF1C1A18.toInt(),
        functionStroke = 0x1AFFFFFF.toInt(),
        candidateBar = 0xFF181615.toInt(),
        plate = 0xFF141312.toInt(),
        accent = 0xFFD99B43.toInt(),
    )

    /** 宣纸：亮色档首位兼出厂预设（暖白宣纸底 + 瓷白微立体键帽 + 朱砂强调） */
    val XUANZHI = KeyboardSkin(
        id = XUANZHI_ID,
        label = "宣纸",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFDFBF7.toInt(),
        keyFill2 = 0xFFF6F1E7.toInt(),
        gradientAngle = 90f,
        keyPressed = 0xFFE6DEC9.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x24000000.toInt(),
        bottomThicknessDp = 1.5f,
        bottomThicknessColor = 0xFFD5CCB9.toInt(),
        glyph = 0xFF23201D.toInt(),
        functionGlyph = 0xFF2A2622.toInt(),
        functionHint = 0xA86B6359.toInt(),
        hint = 0xB36B6359.toInt(),
        hintRed = 0xFFB83B28.toInt(),
        functionFill = 0xFFE8E1D3.toInt(),
        functionStroke = 0x1F000000.toInt(),
        candidateBar = 0xFFF8F4EC.toInt(),
        plate = 0xFFF2EEE4.toInt(),
        accent = 0xFFC84B31.toInt(),
    )

    /** 磨砂：深灰蓝渐变键面 + 半透明高光描边（模拟磨砂面受光） */
    val FROST = KeyboardSkin(
        id = "frost",
        label = "磨砂",
        tone = SkinTone.DARK,
        keyFill = 0xFF2B3140.toInt(),
        keyFill2 = 0xFF3C455A.toInt(),
        keyPressed = 0xFF20252F.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x33FFFFFF,
        glyph = 0xFFE8ECF5.toInt(),
        hint = 0x8CE8ECF5.toInt(),
        hintRed = 0xFFFF8A80.toInt(),
        functionGlyph = 0xFFE8ECF5.toInt(),
        functionHint = 0x99E8ECF5.toInt(),
        functionFill = 0xFF232833.toInt(),
        functionStroke = 0x33FFFFFF,
        candidateBar = 0xFF1C2029.toInt(),
        plate = 0xFF14171E.toInt(),
        accent = 0xFF5AA9FF.toInt(),
    )

    /** 彩虹：26 键按字母序取色相，整体成谱；字色用深墨以适配高明度键面 */
    val RAINBOW = KeyboardSkin(
        id = "rainbow",
        label = "彩虹",
        tone = SkinTone.LIGHT,
        rainbowHue = 0f,
        glyph = 0xFF1B1B1F.toInt(),
        hint = 0xB31B1B1F.toInt(),
        hintRed = 0xFFB3141A.toInt(),
        functionGlyph = 0xFF1B1B1F.toInt(),
        functionHint = 0xB31B1B1F.toInt(),
        functionFill = 0xFFF2F3F7.toInt(),
        functionStroke = 0x33000000,
        candidateBar = 0xFFF7F8FB.toInt(),
        plate = 0xFFEDEEF3.toInt(),
        accent = 0xFF7C4DFF.toInt(),
    )

    /** 极光：青绿→紫的冷色渐变 + 青色描边（呼应外观页的极光背景） */
    val AURORA = KeyboardSkin(
        id = "aurora",
        label = "极光",
        tone = SkinTone.DARK,
        keyFill = 0xFF14243A.toInt(),
        keyFill2 = 0xFF2A1B4D.toInt(),
        gradientAngle = 45f,
        keyPressed = 0xFF0F1B2C.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x6622D3EE.toInt(),
        glyph = 0xFFE6FBFF.toInt(),
        hint = 0x99E6FBFF.toInt(),
        hintRed = 0xFFFF7AB6.toInt(),
        functionGlyph = 0xFFE6FBFF.toInt(),
        functionHint = 0x99E6FBFF.toInt(),
        functionFill = 0xFF1B2A3E.toInt(),
        functionStroke = 0x4D22D3EE,
        candidateBar = 0xFF16223A.toInt(),
        plate = 0xFF0C1424.toInt(),
        accent = 0xFF22D3EE.toInt(),
    )

    /** 复古机械：米白键帽 + 深棕描边 + 2dp 底边厚度 + 深墨字（仿打字机键） */
    val RETRO = KeyboardSkin(
        id = "retro",
        label = "复古",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFEDE6D6.toInt(),
        keyFill2 = 0xFFDFD7C4.toInt(),
        keyPressed = 0xFFCFC6B0.toInt(),
        strokeWidthDp = 1f,
        strokeColor = 0xFF8C8471.toInt(),
        bottomThicknessDp = 2f,
        bottomThicknessColor = 0xFFB3A98F.toInt(),
        glyph = 0xFF2B2A26.toInt(),
        hint = 0x992B2A26.toInt(),
        hintRed = 0xFFA3352B.toInt(),
        functionGlyph = 0xFF2B2A26.toInt(),
        functionHint = 0x992B2A26.toInt(),
        functionFill = 0xFFE4DCC9.toInt(),
        functionStroke = 0xFF8C8471.toInt(),
        candidateBar = 0xFFF4EFE2.toInt(),
        plate = 0xFFC9C1AB.toInt(),
        accent = 0xFFB07D2B.toInt(),
    )

    /** 暗黑：近黑键面 + 冷白字（夜间低亮度；不用纯黑，避免键面与背板糊成一片） */
    val DARK = KeyboardSkin(
        id = "dark",
        label = "暗黑",
        tone = SkinTone.DARK,
        keyFill = 0xFF1A1A1F.toInt(),
        keyFill2 = 0xFF26262E.toInt(),
        keyPressed = 0xFF121216.toInt(),
        strokeWidthDp = 0.5f,
        strokeColor = 0x22FFFFFF,
        glyph = 0xFFEDEDF2.toInt(),
        hint = 0x8CEDEDF2.toInt(),
        hintRed = 0xFFFF6B6B.toInt(),
        functionGlyph = 0xFFEDEDF2.toInt(),
        functionHint = 0x8CEDEDF2.toInt(),
        functionFill = 0xFF141418.toInt(),
        functionStroke = 0x22FFFFFF,
        candidateBar = 0xFF0E0E12.toInt(),
        plate = 0xFF050506.toInt(),
        accent = 0xFF8AB4F8.toInt(),
    )

    /** 霓虹：黑底 + 洋红发光描边，功能键换青色描边区分主次（夜间街景气质） */
    val NEON = KeyboardSkin(
        id = "neon",
        label = "霓虹",
        tone = SkinTone.DARK,
        keyFill = 0xFF0B0B14.toInt(),
        keyFill2 = 0xFF1A1030.toInt(),
        gradientAngle = 45f,
        keyPressed = 0xFF07070E.toInt(),
        strokeWidthDp = 1f,
        strokeColor = 0x99FF2ED1.toInt(),
        bottomThicknessDp = 1.5f,
        bottomThicknessColor = 0xFFFF2ED1.toInt(),
        glyph = 0xFFF5EFFF.toInt(),
        hint = 0x99F5EFFF.toInt(),
        hintRed = 0xFFFF3B6B.toInt(),
        functionGlyph = 0xFFEAF9FF.toInt(),
        functionHint = 0x99EAF9FF.toInt(),
        functionFill = 0xFF120B1E.toInt(),
        functionStroke = 0x6600E5FF,
        candidateBar = 0xFF0D0818.toInt(),
        plate = 0xFF06040C.toInt(),
        accent = 0xFFFF2ED1.toInt(),
    )

    /** 樱花：浅粉渐变 + 深枣字（浅色系，日光下也保持可读） */
    val SAKURA = KeyboardSkin(
        id = "sakura",
        label = "樱花",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFFF3F6.toInt(),
        keyFill2 = 0xFFFFE1EA.toInt(),
        keyPressed = 0xFFF6CFDA.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x33B4636F,
        glyph = 0xFF4A2B33.toInt(),
        hint = 0x994A2B33.toInt(),
        hintRed = 0xFFC2185B.toInt(),
        functionGlyph = 0xFF4A2B33.toInt(),
        functionHint = 0x994A2B33.toInt(),
        functionFill = 0xFFFCE4EC.toInt(),
        functionStroke = 0x33B4636F,
        candidateBar = 0xFFFFF7F9.toInt(),
        plate = 0xFFF7DCE4.toInt(),
        accent = 0xFFE04A78.toInt(),
    )

    /** 海洋：深青蓝渐变 + 浅水蓝字（冷色深色系，介于极光与暗黑之间的低饱和选择） */
    val OCEAN = KeyboardSkin(
        id = "ocean",
        label = "海洋",
        tone = SkinTone.DARK,
        keyFill = 0xFF0E2A3F.toInt(),
        keyFill2 = 0xFF0F3D57.toInt(),
        keyPressed = 0xFF0A2132.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x4D4FC3F7,
        glyph = 0xFFE1F5FE.toInt(),
        hint = 0x99E1F5FE.toInt(),
        hintRed = 0xFFFF8A65.toInt(),
        functionGlyph = 0xFFE1F5FE.toInt(),
        functionHint = 0x99E1F5FE.toInt(),
        functionFill = 0xFF0B2434.toInt(),
        functionStroke = 0x334FC3F7,
        candidateBar = 0xFF0A1F2E.toInt(),
        plate = 0xFF061520.toInt(),
        accent = 0xFF4FC3F7.toInt(),
    )

    /** 薄荷：浅薄荷渐变 + 墨绿字（浅色系，绿色调） */
    val MINT = KeyboardSkin(
        id = "mint",
        label = "薄荷",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFE8F7EF.toInt(),
        keyFill2 = 0xFFD2EFE0.toInt(),
        keyPressed = 0xFFBFE3D0.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x33528A6E,
        glyph = 0xFF1F4636.toInt(),
        hint = 0x991F4636.toInt(),
        hintRed = 0xFFC0392B.toInt(),
        functionGlyph = 0xFF1F4636.toInt(),
        functionHint = 0x991F4636.toInt(),
        functionFill = 0xFFDCF2E6.toInt(),
        functionStroke = 0x33528A6E,
        candidateBar = 0xFFF1FAF4.toInt(),
        plate = 0xFFC8E6D4.toInt(),
        accent = 0xFF2E9E6B.toInt(),
    )

    /** 石墨：中性深灰 + 银灰蓝强调（商务风，低饱和、不挑背景） */
    val GRAPHITE = KeyboardSkin(
        id = "graphite",
        label = "石墨",
        tone = SkinTone.DARK,
        keyFill = 0xFF2A2D33.toInt(),
        keyFill2 = 0xFF383C44.toInt(),
        keyPressed = 0xFF22252A.toInt(),
        strokeWidthDp = 0.5f,
        strokeColor = 0x1FFFFFFF,
        glyph = 0xFFE6E8EC.toInt(),
        hint = 0x99E6E8EC.toInt(),
        hintRed = 0xFFFF7A6B.toInt(),
        functionGlyph = 0xFFE6E8EC.toInt(),
        functionHint = 0x99E6E8EC.toInt(),
        functionFill = 0xFF23262B.toInt(),
        functionStroke = 0x1FFFFFFF,
        candidateBar = 0xFF1E2126.toInt(),
        plate = 0xFF131519.toInt(),
        accent = 0xFF9AA7B8.toInt(),
    )

    /** 日落：深紫→暖橙渐变 + 暖白字（黄昏色调） */
    val SUNSET = KeyboardSkin(
        id = "sunset",
        label = "日落",
        tone = SkinTone.DARK,
        keyFill = 0xFF4A2148.toInt(),
        keyFill2 = 0xFF8A4A2A.toInt(),
        gradientAngle = 45f,
        keyPressed = 0xFF361A3E.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x66FFA45C,
        glyph = 0xFFFFF4EB.toInt(),
        hint = 0x99FFF4EB.toInt(),
        hintRed = 0xFFFF6B8A.toInt(),
        functionGlyph = 0xFFFFF4EB.toInt(),
        functionHint = 0x99FFF4EB.toInt(),
        functionFill = 0xFF341A42.toInt(),
        functionStroke = 0x4DFFA45C,
        candidateBar = 0xFF2C1638.toInt(),
        plate = 0xFF1E0F27.toInt(),
        accent = 0xFFFFA45C.toInt(),
    )

    /** 岩浆：深红渐变 + 暖黄字，橙色底边厚度（熔岩感）；卷舌提示用亮黄而非红，红底上才看得清 */
    val MAGMA = KeyboardSkin(
        id = "magma",
        label = "岩浆",
        tone = SkinTone.DARK,
        keyFill = 0xFF3B1210.toInt(),
        keyFill2 = 0xFF6A1F12.toInt(),
        keyPressed = 0xFF2E0D0B.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x66FF7043,
        bottomThicknessDp = 1f,
        bottomThicknessColor = 0xFFFF7043.toInt(),
        glyph = 0xFFFFE9D6.toInt(),
        hint = 0x99FFE9D6.toInt(),
        hintRed = 0xFFFFD54F.toInt(),
        functionGlyph = 0xFFFFE9D6.toInt(),
        functionHint = 0x99FFE9D6.toInt(),
        functionFill = 0xFF2E0F0C.toInt(),
        functionStroke = 0x4DFF7043,
        candidateBar = 0xFF260B09.toInt(),
        plate = 0xFF170605.toInt(),
        accent = 0xFFFF7043.toInt(),
    )

    /** 墨玉：墨绿渐变 + 玉白字 + 玉色微光描边（低亮度绿，久看不刺眼） */
    val JADE = KeyboardSkin(
        id = "jade",
        label = "墨玉",
        tone = SkinTone.DARK,
        keyFill = 0xFF12241E.toInt(),
        keyFill2 = 0xFF1B3A2E.toInt(),
        keyPressed = 0xFF0E1D18.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x4D7FD1A8,
        glyph = 0xFFE4F5EC.toInt(),
        hint = 0x99E4F5EC.toInt(),
        hintRed = 0xFFFF9E80.toInt(),
        functionGlyph = 0xFFE4F5EC.toInt(),
        functionHint = 0x99E4F5EC.toInt(),
        functionFill = 0xFF0F1F1A.toInt(),
        functionStroke = 0x337FD1A8,
        candidateBar = 0xFF0D1B16.toInt(),
        plate = 0xFF071210.toInt(),
        accent = 0xFF7FD1A8.toInt(),
    )

    /** 皮革：棕调键帽 + 暖色缝线描边 + 2dp 底边厚度 + 米白字（仿皮面按键） */
    val LEATHER = KeyboardSkin(
        id = "leather",
        label = "皮革",
        tone = SkinTone.DARK,
        keyFill = 0xFF4A3428.toInt(),
        keyFill2 = 0xFF5C4232.toInt(),
        keyPressed = 0xFF3C2A20.toInt(),
        strokeWidthDp = 1f,
        strokeColor = 0x66D9B08C,
        bottomThicknessDp = 2f,
        bottomThicknessColor = 0xFF7A5C3E.toInt(),
        glyph = 0xFFF3E4D3.toInt(),
        hint = 0x99F3E4D3.toInt(),
        hintRed = 0xFFFFAB91.toInt(),
        functionGlyph = 0xFFF3E4D3.toInt(),
        functionHint = 0x99F3E4D3.toInt(),
        functionFill = 0xFF3E2C22.toInt(),
        functionStroke = 0x66D9B08C,
        candidateBar = 0xFF33241C.toInt(),
        plate = 0xFF241A14.toInt(),
        accent = 0xFFD9A05B.toInt(),
    )

    /** 钛金：冷银灰 + 高光描边 + 银色底边厚度（金属质感） */
    val TITANIUM = KeyboardSkin(
        id = "titanium",
        label = "钛金",
        tone = SkinTone.DARK,
        keyFill = 0xFF3A3E46.toInt(),
        keyFill2 = 0xFF4C525C.toInt(),
        keyPressed = 0xFF2F333A.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x66D8DEE8,
        bottomThicknessDp = 1f,
        bottomThicknessColor = 0xFF8A93A0.toInt(),
        glyph = 0xFFF2F5FA.toInt(),
        hint = 0x99F2F5FA.toInt(),
        hintRed = 0xFFFF8A80.toInt(),
        functionGlyph = 0xFFF2F5FA.toInt(),
        functionHint = 0x99F2F5FA.toInt(),
        functionFill = 0xFF303439.toInt(),
        functionStroke = 0x4DD8DEE8,
        candidateBar = 0xFF282C32.toInt(),
        plate = 0xFF1B1E22.toInt(),
        accent = 0xFFB8C4D6.toInt(),
    )

    /** 夜蓝：深靛蓝 + 淡蓝字（低亮度蓝，比海洋更冷更沉） */
    val NAVY = KeyboardSkin(
        id = "navy",
        label = "夜蓝",
        tone = SkinTone.DARK,
        keyFill = 0xFF16233F.toInt(),
        keyFill2 = 0xFF1E3157.toInt(),
        keyPressed = 0xFF111A30.toInt(),
        strokeWidthDp = 0.5f,
        strokeColor = 0x337C9BE8,
        glyph = 0xFFDCE7FF.toInt(),
        hint = 0x99DCE7FF.toInt(),
        hintRed = 0xFFFF8A9B.toInt(),
        functionGlyph = 0xFFDCE7FF.toInt(),
        functionHint = 0x99DCE7FF.toInt(),
        functionFill = 0xFF131E36.toInt(),
        functionStroke = 0x337C9BE8,
        candidateBar = 0xFF101A2E.toInt(),
        plate = 0xFF0A1120.toInt(),
        accent = 0xFF7C9BE8.toInt(),
    )

    /** 夜空：深蓝紫渐变 + 星白字 + 紫色微光描边 */
    val NIGHT = KeyboardSkin(
        id = "night",
        label = "夜空",
        tone = SkinTone.DARK,
        keyFill = 0xFF1A1733.toInt(),
        keyFill2 = 0xFF2A2350.toInt(),
        gradientAngle = 45f,
        keyPressed = 0xFF141126.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x66A78BFA,
        glyph = 0xFFEDE9FF.toInt(),
        hint = 0x99EDE9FF.toInt(),
        hintRed = 0xFFFF9BB0.toInt(),
        functionGlyph = 0xFFEDE9FF.toInt(),
        functionHint = 0x99EDE9FF.toInt(),
        functionFill = 0xFF161327.toInt(),
        functionStroke = 0x4DA78BFA,
        candidateBar = 0xFF12102A.toInt(),
        plate = 0xFF0B0918.toInt(),
        accent = 0xFFA78BFA.toInt(),
    )

    /** 紫晶：紫渐变 + 浅紫字（比夜空更亮的紫，偏晶体感） */
    val AMETHYST = KeyboardSkin(
        id = "amethyst",
        label = "紫晶",
        tone = SkinTone.DARK,
        keyFill = 0xFF2E1B47.toInt(),
        keyFill2 = 0xFF472A6B.toInt(),
        keyPressed = 0xFF251539.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x66C4A0FF.toInt(),
        glyph = 0xFFF3E9FF.toInt(),
        hint = 0x99F3E9FF.toInt(),
        hintRed = 0xFFFF9BB0.toInt(),
        functionGlyph = 0xFFF3E9FF.toInt(),
        functionHint = 0x99F3E9FF.toInt(),
        functionFill = 0xFF271640.toInt(),
        functionStroke = 0x4DC4A0FF,
        candidateBar = 0xFF221338.toInt(),
        plate = 0xFF150C24.toInt(),
        accent = 0xFFC4A0FF.toInt(),
    )

    /** 雪原：极冷白 + 深蓝字（浅色系，冷调） */
    val SNOW = KeyboardSkin(
        id = "snow",
        label = "雪原",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFF7FAFF.toInt(),
        keyFill2 = 0xFFE6EFFB.toInt(),
        keyPressed = 0xFFD8E4F5.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x336B87B8,
        glyph = 0xFF1E3350.toInt(),
        hint = 0x991E3350.toInt(),
        hintRed = 0xFFC62828.toInt(),
        functionGlyph = 0xFF1E3350.toInt(),
        functionHint = 0x991E3350.toInt(),
        functionFill = 0xFFEDF3FC.toInt(),
        functionStroke = 0x336B87B8,
        candidateBar = 0xFFFAFCFF.toInt(),
        plate = 0xFFDCE7F5.toInt(),
        accent = 0xFF3A6EA5.toInt(),
    )

    /** 青瓷：浅青白 + 墨青字 + 青瓷描边（浅色系的冷绿过渡） */
    val CELADON = KeyboardSkin(
        id = "celadon",
        label = "青瓷",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFF0F7F5.toInt(),
        keyFill2 = 0xFFDCEDE9.toInt(),
        keyPressed = 0xFFCBE3DE.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x335E8C82,
        glyph = 0xFF20403A.toInt(),
        hint = 0x9920403A.toInt(),
        hintRed = 0xFFC0392B.toInt(),
        functionGlyph = 0xFF20403A.toInt(),
        functionHint = 0x9920403A.toInt(),
        functionFill = 0xFFE4F2EE.toInt(),
        functionStroke = 0x335E8C82,
        candidateBar = 0xFFF6FBFA.toInt(),
        plate = 0xFFCDE3DD.toInt(),
        accent = 0xFF3E8C7A.toInt(),
    )

    /** 蜜桃：浅粉橙 + 深棕字（暖浅色系） */
    val PEACH = KeyboardSkin(
        id = "peach",
        label = "蜜桃",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFFF4EE.toInt(),
        keyFill2 = 0xFFFFE3D4.toInt(),
        keyPressed = 0xFFFBD2BD.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x33B87355,
        glyph = 0xFF5A2E1E.toInt(),
        hint = 0x995A2E1E.toInt(),
        hintRed = 0xFFC2410C.toInt(),
        functionGlyph = 0xFF5A2E1E.toInt(),
        functionHint = 0x995A2E1E.toInt(),
        functionFill = 0xFFFDE7DA.toInt(),
        functionStroke = 0x33B87355,
        candidateBar = 0xFFFFF8F4.toInt(),
        plate = 0xFFF6D9C6.toInt(),
        accent = 0xFFE8804C.toInt(),
    )

    /** 抹茶：浅抹茶绿 + 深茶字 */
    val MATCHA = KeyboardSkin(
        id = "matcha",
        label = "抹茶",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFF3F7E9.toInt(),
        keyFill2 = 0xFFE2EDCB.toInt(),
        keyPressed = 0xFFD3E2B4.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x336C8A3C,
        glyph = 0xFF31421C.toInt(),
        hint = 0x9931421C.toInt(),
        hintRed = 0xFFC0392B.toInt(),
        functionGlyph = 0xFF31421C.toInt(),
        functionHint = 0x9931421C.toInt(),
        functionFill = 0xFFEAF2D8.toInt(),
        functionStroke = 0x336C8A3C,
        candidateBar = 0xFFF8FBF0.toInt(),
        plate = 0xFFD8E6BC.toInt(),
        accent = 0xFF7A9A38.toInt(),
    )

    /** 珊瑚：珊瑚粉橙 + 深红棕字 */
    val CORAL = KeyboardSkin(
        id = "coral",
        label = "珊瑚",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFFEFEA.toInt(),
        keyFill2 = 0xFFFFD6C9.toInt(),
        keyPressed = 0xFFFFBFAE.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x33A85445,
        glyph = 0xFF5C2620.toInt(),
        hint = 0x995C2620.toInt(),
        hintRed = 0xFFB71C1C.toInt(),
        functionGlyph = 0xFF5C2620.toInt(),
        functionHint = 0x995C2620.toInt(),
        functionFill = 0xFFFFDCD0.toInt(),
        functionStroke = 0x33A85445,
        candidateBar = 0xFFFFF5F2.toInt(),
        plate = 0xFFF7C9BC.toInt(),
        accent = 0xFFE85A4F.toInt(),
    )

    /** 奶油：暖白键面 + 焦糖描边 + 深褐字（暖色系里最白的一套） */
    val CREAM = KeyboardSkin(
        id = "cream",
        label = "奶油",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFFFBF2.toInt(),
        keyFill2 = 0xFFF7EBD8.toInt(),
        keyPressed = 0xFFEDDCC2.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x33A88B5C,
        glyph = 0xFF4A3A22.toInt(),
        hint = 0x994A3A22.toInt(),
        hintRed = 0xFFC2410C.toInt(),
        functionGlyph = 0xFF4A3A22.toInt(),
        functionHint = 0x994A3A22.toInt(),
        functionFill = 0xFFFDF3E3.toInt(),
        functionStroke = 0x33A88B5C,
        candidateBar = 0xFFFFFDF8.toInt(),
        plate = 0xFFF3E3CB.toInt(),
        accent = 0xFFC08A34.toInt(),
    )

    /** 柠檬：浅黄键面 + 橄榄字（高明度黄色，暗环境下也不刺眼） */
    val LEMON = KeyboardSkin(
        id = "lemon",
        label = "柠檬",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFFFCE8.toInt(),
        keyFill2 = 0xFFF8F2C8.toInt(),
        keyPressed = 0xFFEFE6AC.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x33A08C2E,
        glyph = 0xFF454018.toInt(),
        hint = 0x99454018.toInt(),
        hintRed = 0xFFC62828.toInt(),
        functionGlyph = 0xFF454018.toInt(),
        functionHint = 0x99454018.toInt(),
        functionFill = 0xFFFDF8D9.toInt(),
        functionStroke = 0x33A08C2E,
        candidateBar = 0xFFFFFEF2.toInt(),
        plate = 0xFFF1EAC0.toInt(),
        accent = 0xFF9C7A10.toInt(),
    )

    /** 天青：浅蓝键面 + 藏青字（冷色浅系，比雪原更饱和） */
    val SKY = KeyboardSkin(
        id = "sky",
        label = "天青",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFEEF6FF.toInt(),
        keyFill2 = 0xFFD8E8FC.toInt(),
        keyPressed = 0xFFC3DAF5.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x335577A8,
        glyph = 0xFF1B3A5C.toInt(),
        hint = 0x991B3A5C.toInt(),
        hintRed = 0xFFC62828.toInt(),
        functionGlyph = 0xFF1B3A5C.toInt(),
        functionHint = 0x991B3A5C.toInt(),
        functionFill = 0xFFE4F0FE.toInt(),
        functionStroke = 0x335577A8,
        candidateBar = 0xFFF6FAFF.toInt(),
        plate = 0xFFCFE3F8.toInt(),
        accent = 0xFF2E77C9.toInt(),
    )

    /** 藕荷：浅紫粉键面 + 深紫字（冷紫浅系） */
    val LILAC = KeyboardSkin(
        id = "lilac",
        label = "藕荷",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFF8F1FB.toInt(),
        keyFill2 = 0xFFE9DAF5.toInt(),
        keyPressed = 0xFFD9C5EC.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x337A5B96,
        glyph = 0xFF43285C.toInt(),
        hint = 0x9943285C.toInt(),
        hintRed = 0xFFC2185B.toInt(),
        functionGlyph = 0xFF43285C.toInt(),
        functionHint = 0x9943285C.toInt(),
        functionFill = 0xFFF1E7F8.toInt(),
        functionStroke = 0x337A5B96,
        candidateBar = 0xFFFBF6FE.toInt(),
        plate = 0xFFE1D0F0.toInt(),
        accent = 0xFF8E4FC9.toInt(),
    )

    /** 雾灰：中性灰白键面 + 石墨字（商务浅色，最不挑背景的一套） */
    val MIST = KeyboardSkin(
        id = "mist",
        label = "雾灰",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFF5F6F8.toInt(),
        keyFill2 = 0xFFE4E6EB.toInt(),
        keyPressed = 0xFFD3D7DE.toInt(),
        strokeWidthDp = 0.6f,
        strokeColor = 0x33595F6B,
        glyph = 0xFF2A2F3A.toInt(),
        hint = 0x992A2F3A.toInt(),
        hintRed = 0xFFC62828.toInt(),
        functionGlyph = 0xFF2A2F3A.toInt(),
        functionHint = 0x992A2F3A.toInt(),
        functionFill = 0xFFEDEFF2.toInt(),
        functionStroke = 0x33595F6B,
        candidateBar = 0xFFFAFBFC.toInt(),
        plate = 0xFFDDE0E6.toInt(),
        accent = 0xFF5A6474.toInt(),
    )

    /** 沙丘：米沙键面 + 陶土字（暖沙色，比奶油更沉、比复古更素） */
    val DUNE = KeyboardSkin(
        id = "dune",
        label = "沙丘",
        tone = SkinTone.LIGHT,
        keyFill = 0xFFFBF5EA.toInt(),
        keyFill2 = 0xFFEDE0C9.toInt(),
        keyPressed = 0xFFDFCEB0.toInt(),
        strokeWidthDp = 0.8f,
        strokeColor = 0x338A7350,
        glyph = 0xFF4A3B22.toInt(),
        hint = 0x994A3B22.toInt(),
        hintRed = 0xFFB45309.toInt(),
        functionGlyph = 0xFF4A3B22.toInt(),
        functionHint = 0x994A3B22.toInt(),
        functionFill = 0xFFF4EAD8.toInt(),
        functionStroke = 0x338A7350,
        candidateBar = 0xFFFDF9F1.toInt(),
        plate = 0xFFE6D7BC.toInt(),
        accent = 0xFFA8792C.toInt(),
    )

    /** 午夜：近黑深蓝渐变 + 星灰字（比夜蓝更暗、比暗黑更冷，低亮度夜间首选） */
    val MIDNIGHT = KeyboardSkin(
        id = "midnight",
        label = "午夜",
        tone = SkinTone.DARK,
        keyFill = 0xFF12161F.toInt(),
        keyFill2 = 0xFF1C2431.toInt(),
        keyPressed = 0xFF0D1017.toInt(),
        strokeWidthDp = 0.5f,
        strokeColor = 0x334C6EA8,
        glyph = 0xFFDDE5F2.toInt(),
        hint = 0x99DDE5F2.toInt(),
        hintRed = 0xFFFF7A7A.toInt(),
        functionGlyph = 0xFFDDE5F2.toInt(),
        functionHint = 0x99DDE5F2.toInt(),
        functionFill = 0xFF0F131B.toInt(),
        functionStroke = 0x334C6EA8,
        candidateBar = 0xFF0B0E15.toInt(),
        plate = 0xFF06080D.toInt(),
        accent = 0xFF6C8FD6.toInt(),
    )

    /**
     * 全部皮肤，**顺序即展示顺序**（2026-09-24 定的固定顺序，不再按键面亮度重排）：
     *
     * ```
     * 亮色（16）: 原白 柠檬 奶油 雪原 樱花 蜜桃 青瓷 雾灰 · 天青 抹茶 沙丘 薄荷 藕荷 珊瑚 复古 彩虹
     * 暗色（16）: 松烟 钛金 日落 皮革 磨砂 石墨 紫晶 海洋 · 岩浆 夜蓝 墨玉 极光 夜空 暗黑 午夜 霓虹
     * ```
     *
     * 外观页每行八个 ⇒ 每段恰两整行。新增皮肤要显式插进某一段的指定位置（顺序不再自动落位），
     * 并同步 `KeyboardSkinTest.展示顺序两段固定` 的期望值。
     * 段内顺序由用户定、不按亮度排。
     * 标签一律两字（守卫见 `KeyboardSkinTest.皮肤标签一律两字`）。
     */
    val ALL: List<KeyboardSkin> = listOf(
        XUANZHI, LEMON, CREAM, SNOW, SAKURA, PEACH, CELADON, MIST,
        SKY, MATCHA, DUNE, MINT, LILAC, CORAL, RETRO, RAINBOW,
        SONGYAN, TITANIUM, SUNSET, LEATHER, FROST, GRAPHITE, AMETHYST, OCEAN,
        MAGMA, NAVY, JADE, AURORA, NIGHT, DARK, MIDNIGHT, NEON,
    )

    /** 按 id 精确查找（不做回退、不看档位）：预览与单测用 */
    fun find(id: String?): KeyboardSkin? = ALL.firstOrNull { it.id == id }

    /**
     * 按档位取皮肤：未知 / 空值 / **跨档脏值**一律回退该档的令牌基线（亮档 → 原白，暗档 → 原黑）。
     *
     * 跨档回退是必须的：配置可被外部写入（备份导入、手工改 prefs），若把一套暗色皮肤塞进亮色槽，
     * 就会出现「浅色页面 + 深色键盘」的割裂观感。
     */
    fun byId(id: String?, tone: SkinTone): KeyboardSkin =
        find(id)?.takeIf { it.tone == tone } ?: legacyOf(tone)

    /** 该档的默认回退皮肤（亮档 → 宣纸，暗档 → 松烟） */
    fun legacyOf(tone: SkinTone): KeyboardSkin =
        if (tone == SkinTone.DARK) SONGYAN else XUANZHI

    /**
     * 令牌皮肤该按哪一档色板解析 `R.color.*`：配色皮肤（自带色值）返回 null ——
     * 它们与视图主题无关，调用方不必包 Context。
     *
     * 原黑 / 原白因此不再「跟随当前主题」：原白在暗色阶段也是白键面深字 ——
     * 用户选定的是「这套皮肤」，不该随明暗自己变色。
     */
    fun tokenPaletteDark(skin: KeyboardSkin): Boolean? =
        if (skin.isToken) skin.tone == SkinTone.DARK else null

    /**
     * 旧单值皮肤（`keyboard_skin`）→ 双槽位的一次性迁移规则（纯函数，见 `KeyboardSkinTest`）。
     *
     * 返回 (亮色槽, 暗色槽)。语义：旧皮肤按**自己的档位**归入对应槽，另一槽取该档令牌基线。
     * 为什么不用「当前明暗档位」：迁移结果会落盘，依赖时刻的规则会让同一份配置在不同时间
     * 迁移出不同结果。
     *
     * 旧版「默认」皮肤（id = `default`，全空覆盖、跟随主题）在新清单里已不存在 ⇒ [find] 返回 null
     * ⇒ 双槽都落令牌基线，正是历史观感的等价物。
     */
    fun migrateLegacySkin(oldId: String?): Pair<String, String> {
        val light = legacyOf(SkinTone.LIGHT).id
        val dark = legacyOf(SkinTone.DARK).id
        val old = find(oldId) ?: return light to dark
        return if (old.tone == SkinTone.LIGHT) old.id to dark else light to old.id
    }

    /**
     * 某一段（亮色 / 暗色）的皮肤，顺序即 [ALL] 里的定义顺序（2026-09-24 定的固定顺序，
     * 不排序）。外观页用它各渲染一段：亮色段首是原白、暗色段首是原黑。
     *
     * 段内不再按键面亮度自动排：那套规则会让新增皮肤改变已有布局，而令牌皮肤不覆盖键面色、
     * 亮度随色板漂（色板一换名次就变），本来就排不出稳定结果。
     */
    fun ofTone(tone: SkinTone): List<KeyboardSkin> = ALL.filter { it.tone == tone }

    /**
     * 键面感知亮度（0~1）：取键面首色与次色的均值。
     *
     * 彩虹皮肤没有 `keyFill`（键面按色相逐键生成），按其起始色相的实际生成色计算 ——
     * 否则会落 0.0 被当成暗色，在亮度方向守卫 `KeyboardSkinTest` 里判错。
     *
     * 只对配色皮肤有意义：令牌皮肤（原黑 / 原白）不覆盖键面色，亮度随色板变化，
     * 且段内顺序由用户固定（见 [ALL]）、不参与任何排序 —— 这里返回 0.0。
     */
    fun faceBrightness(skin: KeyboardSkin): Double {
        val hue = skin.rainbowHue
        if (hue != null) return perceivedBrightness(rainbowColor(hue, 0))
        val first = skin.keyFill ?: return 0.0
        val second = skin.keyFill2 ?: first
        return (perceivedBrightness(first) + perceivedBrightness(second)) / 2.0
    }

    /** 感知亮度（BT.601 加权，与人眼对「深浅」的直觉一致，比 RGB 算术平均更接近观感） */
    private fun perceivedBrightness(color: Int): Double {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
    }

    /**
     * 压在强调色（[KeyboardSkin.accent]）上的图标 / 文字色：按该色的感知亮度自动取深或浅。
     *
     * 用途是大写锁定态的大写键 —— 它的底色是各皮肤的 accent，从深蓝（雪原 `#3A6EA5`）到浅银
     * （钛金 `#B8C4D6`）都有，单一固定色无法在 30 套配色皮肤上都保住对比（浅 accent 配近白图标
     * 实测约 1.5:1，等于看不见）。阈值 0.55 与 [faceBrightness] 同一套 BT.601 算法，即
     * 「这块颜色在人眼里算亮还是暗」的分界。
     */
    internal fun accentOnColor(accent: Int): Int =
        if (perceivedBrightness(accent) > BRIGHT_THRESHOLD) ON_LIGHT_FG else ON_DARK_FG

    /**
     * 涟漪色：亮底 → 10% 黑、暗底 → 30% 白（与两套主题令牌 `key_ripple` 同值）。
     *
     * 皮肤只覆盖面色与文字，涟漪若仍读主题令牌：「亮白主题 + 深色皮肤」会给深键面压 10% 黑
     * （几乎看不见按压反馈）、「暗黑主题 + 浅色皮肤」则在浅键面上泛白 —— 与皮肤观感割裂
     * （2026-09-23 唯一可见的不搭配）。这里按 [baseColor] 的明暗取相反侧。
     */
    internal fun rippleOn(baseColor: Int): Int =
        if (perceivedBrightness(baseColor) > BRIGHT_THRESHOLD) withAlpha(0xFF000000.toInt(), 0.10f)
        else withAlpha(0xFFFFFFFF.toInt(), 0.30f)

    /** 亮底上的前景色（深墨），见 [accentOnColor] 与 [rippleOn] */
    val ON_LIGHT_FG = 0xFF1A1F2B.toInt()

    /** 暗底上的前景色（近白），见 [accentOnColor] 与 [rippleOn] */
    val ON_DARK_FG = 0xFFF2F5FA.toInt()

    /** 「亮底」分界（BT.601 感知亮度，与 [faceBrightness] 一致） */
    private const val BRIGHT_THRESHOLD = 0.55

    /**
     * 键面首色：彩虹皮肤按 [keyIndex] 取色相，其余皮肤用 [keyFill]，未覆盖时回退 [fallback]。
     *
     * [keyIndex] 为 26 键字母序（0 = a），负数表示无索引（如分号键），此时取起始色相。
     */
    fun keyFill(skin: KeyboardSkin, keyIndex: Int, fallback: Int): Int {
        val hue = skin.rainbowHue ?: return skin.keyFill ?: fallback
        return rainbowColor(hue, keyIndex)
    }

    /** 键面次色：彩虹皮肤用相邻色相（形成逐键微渐变），其余同上；等于首色即纯色 */
    fun keyFill2(skin: KeyboardSkin, keyIndex: Int, first: Int): Int {
        val hue = skin.rainbowHue ?: return skin.keyFill2 ?: first
        return rainbowColor(hue + skin.rainbowStep * 0.5f, keyIndex)
    }

    /** 按压态：未覆盖时由首色压暗约 12%（保持皮肤观感一致） */
    fun keyPressed(skin: KeyboardSkin, first: Int): Int = skin.keyPressed ?: darken(first, 0.88f)

    /** 底边厚度色：未覆盖时依次退化到描边色、首色压暗 */
    fun thicknessColor(skin: KeyboardSkin, first: Int): Int =
        skin.bottomThicknessColor ?: skin.strokeColor ?: darken(first, 0.78f)

    /** 色相取色（HSV → ARGB） */
    private fun rainbowColor(startHue: Float, keyIndex: Int): Int {
        val idx = keyIndex.coerceAtLeast(0)
        return hsvToColor(startHue + idx * (360f / 26f), RAINBOW_SATURATION, RAINBOW_VALUE)
    }

    /**
     * HSV → ARGB（纯 Kotlin 实现）。
     *
     * 刻意不用 `android.graphics.Color.HSVToColor`：本对象是纯逻辑，单测跑在 JVM 上，
     * 引用 Android 图形类会在测试里抛未实现异常。
     */
    private fun hsvToColor(hue: Float, saturation: Float, value: Float): Int {
        val h = ((hue % 360f + 360f) % 360f) / 60f
        val c = value * saturation.coerceIn(0f, 1f)
        val x = c * (1f - abs(h % 2f - 1f))
        val m = value.coerceIn(0f, 1f) - c
        val (r1, g1, b1) = when (h.toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun channel(v: Float): Int = ((v + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (channel(r1) shl 16) or (channel(g1) shl 8) or channel(b1)
    }

    /** 按比例压暗（保持 alpha 不变） */
    fun darken(color: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        val r = ((color shr 16) and 0xFF) * f
        val g = ((color shr 8) and 0xFF) * f
        val b = (color and 0xFF) * f
        return (color and 0xFF000000.toInt()) or
            (r.roundToInt().coerceIn(0, 255) shl 16) or
            (g.roundToInt().coerceIn(0, 255) shl 8) or
            b.roundToInt().coerceIn(0, 255)
    }

    /** 给颜色套 0..1 不透明度：只改 alpha 通道（与 [KeyTransparency.withAlpha] 一致） */
    fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    /**
     * 解析一个键的运行时视觉参数。
     *
     * @param faceAlpha 当前面不透明度（来自 [KeyTransparency.surfaceAlpha]）：作用于「面」（填充 /
     *                  底边厚度）与**描边** —— 两者的色值都可能自带 alpha（描边是半透明高光、
     *                  厚度色在未覆盖时退化到描边色），因此按原 alpha 比例缩放
     *                  （[KeyTransparency.scaleAlpha]）而非替换，否则默认档会把它们抹成实色；
     *                  字色与提示色原样保留 —— 与半透明键盘的既有做法一致
     * @param density   屏幕密度（dp → px）
     */
    fun visualFor(
        skin: KeyboardSkin,
        keyIndex: Int,
        faceAlpha: Float,
        density: Float,
        fallbackFace: Int,
        fallbackPressed: Int,
        fallbackGlyph: Int,
        fallbackHint: Int,
        fallbackHintRed: Int,
    ): KeyVisual {
        val first = keyFill(skin, keyIndex, fallbackFace)
        val second = keyFill2(skin, keyIndex, first)
        // 未覆盖按压/提示色时：令牌皮肤沿用历史令牌色，皮肤路径由首色/字色推导。
        // 判据必须用 isToken 而非 keyFill == null：彩虹皮肤同样没有 keyFill，
        // 用后者会把按压态取成主题深灰（按键一按就从彩色闪成暗块）。
        val pressed = skin.keyPressed
            ?: if (skin.isToken) fallbackPressed else darken(first, 0.88f)
        val glyph = skin.glyph ?: fallbackGlyph
        val hint = skin.hint
            ?: if (skin.glyph == null) fallbackHint else withAlpha(glyph, 160f / 255f)
        return KeyVisual(
            face = withAlpha(first, faceAlpha),
            face2 = withAlpha(second, faceAlpha),
            pressed = withAlpha(pressed, faceAlpha),
            gradientAngle = skin.gradientAngle,
            strokeWidthPx = skin.strokeWidthDp * density,
            strokeColor = skin.strokeColor?.let { KeyTransparency.scaleAlpha(it, faceAlpha) } ?: 0,
            thicknessPx = skin.bottomThicknessDp * density,
            // 与描边同口径：厚度色可能走退化路径取到自带 alpha 的 strokeColor（BUG.md L-1162）
            thicknessColor = KeyTransparency.scaleAlpha(thicknessColor(skin, first), faceAlpha),
            glyph = glyph,
            hint = hint,
            hintRed = skin.hintRed ?: fallbackHintRed,
        )
    }

    /**
     * 定义域自检（单测守卫，不在运行期调用）。
     *
     * 返回违规描述列表，空列表表示合法。判据：
     *  - id / label 非空，且非默认皮肤的**填充色**必须 alpha = 255（不透明度由滑杆统一控制；
     *    描边色允许自带 alpha（由 [visualFor] 按比例缩放）；厚度色则必须不透明且显式给出
     *    （有厚度宽度却没给 `bottomThicknessColor` 属配置错误：退化路径会取到描边色）；
     *  - 渐变角度在 [0, 360)，描边与厚度在 [0, 4]dp；
     *  - 彩虹起始色相在 [0, 360) 且步长 > 0；
     *  - 首色与次色不同（相同则「渐变」实际是纯色，属配置错误）。
     */
    fun issues(skin: KeyboardSkin): List<String> {
        val out = mutableListOf<String>()
        if (skin.id.isBlank()) out += "id 为空"
        if (skin.label.isBlank()) out += "label 为空"
        if (skin.gradientAngle < 0f || skin.gradientAngle >= 360f) out += "gradientAngle 越界: ${skin.gradientAngle}"
        if (skin.strokeWidthDp < 0f || skin.strokeWidthDp > 4f) out += "strokeWidthDp 越界: ${skin.strokeWidthDp}"
        if (skin.bottomThicknessDp < 0f || skin.bottomThicknessDp > 4f) out += "bottomThicknessDp 越界: ${skin.bottomThicknessDp}"
        skin.rainbowHue?.let {
            if (it < 0f || it >= 360f) out += "rainbowHue 越界: $it"
            if (skin.rainbowStep <= 0f) out += "rainbowStep 必须为正: ${skin.rainbowStep}"
        }
        if (!skin.isToken) {
            // 填充/底色（面上没有叠加语义）必须不透明：不透明度统一交给透明度滑杆控制；
            // 描边与字色允许自带 alpha（磨砂高光描边、半透明提示色是有意设计）。
            listOf(
                "keyFill" to skin.keyFill, "keyFill2" to skin.keyFill2,
                "keyPressed" to skin.keyPressed, "bottomThicknessColor" to skin.bottomThicknessColor,
                "functionFill" to skin.functionFill, "candidateBar" to skin.candidateBar,
                "plate" to skin.plate, "accent" to skin.accent,
                "functionGlyph" to skin.functionGlyph,
            ).forEach { (name, color) ->
                color?.let { if ((it ushr 24) and 0xFF != 0xFF) out += "$name 需为不透明色: ${String.format(java.util.Locale.US, "#%08X", it)}" }
            }
            if (skin.keyFill != null && skin.keyFill2 == skin.keyFill) {
                out += "keyFill 与 keyFill2 相同（渐变退化为纯色，应留空 keyFill2）"
            }
            if (skin.strokeColor != null && skin.strokeWidthDp <= 0f) out += "有描边色但 strokeWidthDp = 0"
            if (skin.strokeColor == null && skin.strokeWidthDp > 0f) out += "有描边宽度但未给 strokeColor"
            // 与描边对称：有厚度就必须自带厚度色，否则退化路径会取到（可能半透明的）描边色（BUG.md L-1162）
            if (skin.bottomThicknessColor == null && skin.bottomThicknessDp > 0f) {
                out += "有厚度宽度但未给 bottomThicknessColor"
            }
        }
        return out
    }
}
