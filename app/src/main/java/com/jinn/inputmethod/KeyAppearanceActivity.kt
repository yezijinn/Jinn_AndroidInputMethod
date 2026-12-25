package com.jinn.inputmethod

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * 「键盘外观」页（设置页入口按钮的文案见 `SettingsActivity.TEXT_KEY_APPEARANCE_ENTRY`）：
 * 26 键区（3 行 28 键）的外观参数总台 —— 圆角 / 间隙 / 键高 / 候选字距 / 候选字号 / 拼音字号 /
 * 拼音占高 / 9 键左列宽 / 9 键右列宽 / 面板透明十个滑杆，输入与显示六个开关，外加候选词行数、界面明暗切换（含定时两个时刻）
 * 与键盘皮肤；全部控件见 activity_key_appearance.xml（2026-10-09 由设置页迁入）。
 *
 * 入口：设置页那一行按钮；拖动即落盘（[Prefs.keyCornerDp] / [Prefs.keyGapDp] /
 * [Prefs.keyTransparencyPercent]），不广播、不重启进程：
 *  - 松手时调 [JinnIme.onKeyAppearanceChanged] → 键盘正显示就即时重套外观（只改外观，不动拼音串）；
 *  - 键盘未显示时不用管：[PinyinKeyboardView] 每次弹键盘（onStartInputView → configure）都会读最新配置。
 *
 * 定义域与换算一律取自 [KeyAppearance] / [KeyTransparency] / [CandidateText] / [CandidateRows]（与绘制逻辑共用一套边界），
 * 参数定义域只在换算对象里定义一次。
 */
class KeyAppearanceActivity : Activity() {

    /**
     * 定时换色的准点定时器（见 [ThemeManager.ScheduledThemeTicker]）：[onStart] 对一次表并排下一次，
     * [onStop] 撤掉。本页只持共用定时器，不再自管 Handler 与档位字段。
     */
    private val themeTicker by lazy { ThemeManager.scheduledRebuildTicker(this) }

    // ── 2026-10-09 由设置页迁入的五个控件（候选行数 / 韵母提示 / 双拼全音 / 数字行 / 明暗主题）──
    private lateinit var spinnerCandidateRows: UserAwareSpinner
    private lateinit var switchKeyHint: Switch
    private lateinit var switchPinyinQuanpin: Switch

    /** 数字行开关（26 键区第一行字母之上那排 `1234567890`） */
    private lateinit var switchNumberRow: Switch
    private lateinit var spinnerTheme: UserAwareSpinner
    private lateinit var btnThemeLightAt: Button
    private lateinit var btnThemeDarkAt: Button
    private lateinit var rowThemeSchedule: View

    /** 时间选择器引用：本页退出时要撤掉，否则窗口泄漏（设置页用 showTipDialog 收口，本页单点管理） */
    private var timePicker: android.app.TimePickerDialog? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeManager.themedContext(newBase, Prefs(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 极光画在窗口底色上（根布局不再自带背景）：键盘弹起时页面内容被顶到键盘上方，
        // 键盘覆盖区背后只剩窗口底色，画在窗口上才能连成一片，且让键盘的半透明有对比可透。
        window.setBackgroundDrawableResource(R.drawable.key_appearance_bg)
        setContentView(R.layout.activity_key_appearance)
        // 本页背景是固定的深色「七彩极光」：状态栏跟着用夜空色 + 浅色图标。
        // 否则亮白主题下顶端会横一条浅色状态栏，与页面背景割裂（暗黑主题下本来也是浅色图标，无副作用）。
        @Suppress("DEPRECATION")
        window.statusBarColor = AURORA_TOP
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        val prefs = Prefs(this)

        findViewById<Button>(R.id.btn_key_appearance_close).setOnClickListener { finish() }
        // 页面大标题：布局引用 @string/key_appearance_title，运行时覆盖为 TEXT_PAGE_TITLE
        findViewById<TextView>(R.id.text_key_appearance_title).text = TEXT_PAGE_TITLE

        val seekCorner = findViewById<SeekBar>(R.id.seek_key_corner)
        val textCorner = findViewById<TextView>(R.id.text_key_corner)
        val seekGap = findViewById<SeekBar>(R.id.seek_key_gap)
        val textGap = findViewById<TextView>(R.id.text_key_gap)

        seekCorner.max = KeyAppearance.CORNER_PROGRESS_MAX
        seekGap.max = KeyAppearance.GAP_PROGRESS_MAX
        // 先写初值再挂监听：否则初始化写入也会触发一次无意义的回调
        seekCorner.progress = KeyAppearance.cornerDpToProgress(prefs.keyCornerDp)
        seekGap.progress = KeyAppearance.gapDpToProgress(prefs.keyGapDp)
        textCorner.text = KeyAppearance.formatDp(prefs.keyCornerDp)
        textGap.text = KeyAppearance.formatDp(prefs.keyGapDp)

        seekCorner.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.cornerProgressToDp(progress)
                prefs.keyCornerDp = dp
                textCorner.text = KeyAppearance.formatDp(dp)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            // 只在松手时打一条日志：拖动过程每格都写日志会变成每秒几十次文件 IO
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "键盘圆角: ${KeyAppearance.formatDp(prefs.keyCornerDp)}")
                // 键盘正显示时即时生效（否则要收起再弹出才看到，用户会以为没生效）
                JinnIme.onKeyAppearanceChanged()
            }
        })

        seekGap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.gapProgressToDp(progress)
                prefs.keyGapDp = dp
                textGap.text = KeyAppearance.formatDp(dp)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "键盘间隙: ${KeyAppearance.formatDp(prefs.keyGapDp)}")
                JinnIme.onKeyAppearanceChanged()
            }
        })

        // 键高：三行字母键（10 + 9 + 9 = 28 键）的单行高度。标题与数值同「字距」走代码下发
        // 定义域与换算一律取自 KeyAppearance，本页不写死数值。
        val labelKeyHeight = findViewById<TextView>(R.id.label_key_height)
        val seekKeyHeight = findViewById<SeekBar>(R.id.seek_key_height)
        val textKeyHeight = findViewById<TextView>(R.id.text_key_height)
        labelKeyHeight.text = TEXT_KEY_HEIGHT_TITLE
        seekKeyHeight.max = KeyAppearance.KEY_HEIGHT_PROGRESS_MAX
        seekKeyHeight.progress = KeyAppearance.keyHeightDpToProgress(prefs.keyHeightDp)
        textKeyHeight.text = KeyAppearance.formatDp(prefs.keyHeightDp)

        seekKeyHeight.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.keyHeightProgressToDp(progress)
                prefs.keyHeightDp = dp
                textKeyHeight.text = KeyAppearance.formatDp(dp)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "键高: ${KeyAppearance.formatDp(prefs.keyHeightDp)}")
                JinnIme.onKeyAppearanceChanged()
            }
        })

        val labelBottomHeight = findViewById<TextView>(R.id.label_bottom_height)
        val seekBottomHeight = findViewById<SeekBar>(R.id.seek_bottom_height)
        val textBottomHeight = findViewById<TextView>(R.id.text_bottom_height)
        labelBottomHeight.text = TEXT_BOTTOM_HEIGHT_TITLE
        seekBottomHeight.max = KeyAppearance.BOTTOM_HEIGHT_PROGRESS_MAX
        seekBottomHeight.progress = KeyAppearance.bottomHeightDpToProgress(prefs.bottomHeightDp)
        textBottomHeight.text = KeyAppearance.formatDp(prefs.bottomHeightDp)

        seekBottomHeight.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.bottomHeightProgressToDp(progress)
                prefs.bottomHeightDp = dp
                textBottomHeight.text = KeyAppearance.formatDp(dp)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "底栏高度: ${KeyAppearance.formatDp(prefs.bottomHeightDp)}")
                JinnIme.onKeyAppearanceChanged()
            }
        })

        val labelBottomInset = findViewById<TextView>(R.id.label_bottom_inset)
        val seekBottomInset = findViewById<SeekBar>(R.id.seek_bottom_inset)
        val textBottomInset = findViewById<TextView>(R.id.text_bottom_inset)
        labelBottomInset.text = TEXT_BOTTOM_INSET_TITLE
        seekBottomInset.max = KeyAppearance.BOTTOM_INSET_PROGRESS_MAX
        seekBottomInset.progress = KeyAppearance.bottomInsetDpToProgress(prefs.bottomInsetDp)
        textBottomInset.text = KeyAppearance.formatDp(prefs.bottomInsetDp)

        seekBottomInset.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.bottomInsetProgressToDp(progress)
                prefs.bottomInsetDp = dp
                textBottomInset.text = KeyAppearance.formatDp(dp)
                if (fromUser) JinnIme.onBottomInsetPreview()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "增高鞋垫: ${KeyAppearance.formatDp(prefs.bottomInsetDp)}")
                JinnIme.onKeyAppearanceChanged()
            }
        })

        val labelBottomShift = findViewById<TextView>(R.id.label_bottom_shift)
        val seekBottomShift = findViewById<SeekBar>(R.id.seek_bottom_shift)
        val textBottomShift = findViewById<TextView>(R.id.text_bottom_shift)
        labelBottomShift.text = TEXT_BOTTOM_SHIFT_TITLE
        seekBottomShift.max = KeyAppearance.BOTTOM_SHIFT_PROGRESS_MAX
        seekBottomShift.progress = KeyAppearance.bottomShiftDpToProgress(prefs.bottomShiftDp)
        textBottomShift.text = KeyAppearance.formatDp(prefs.bottomShiftDp)

        seekBottomShift.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.bottomShiftProgressToDp(progress)
                prefs.bottomShiftDp = dp
                textBottomShift.text = KeyAppearance.formatDp(dp)
                if (fromUser) JinnIme.onBottomShiftPreview()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "底栏右移: ${KeyAppearance.formatDp(prefs.bottomShiftDp)}")
                JinnIme.onKeyAppearanceChanged()
            }
        })

        // 字距：候选栏里相邻候选词之间的水平间隔（标题走代码下发，
        // 本页其余三行的标题仍在 strings.xml，属历史遗留）
        val labelSpacing = findViewById<TextView>(R.id.label_candidate_spacing)
        val seekSpacing = findViewById<SeekBar>(R.id.seek_candidate_spacing)
        val textSpacing = findViewById<TextView>(R.id.text_candidate_spacing)
        labelSpacing.text = TEXT_SPACING_TITLE
        seekSpacing.max = KeyAppearance.SPACING_PROGRESS_MAX
        seekSpacing.progress = KeyAppearance.spacingDpToProgress(prefs.candidateSpacingDp)
        textSpacing.text = KeyAppearance.formatDp(prefs.candidateSpacingDp)

        seekSpacing.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.spacingProgressToDp(progress)
                prefs.candidateSpacingDp = dp
                textSpacing.text = KeyAppearance.formatDp(dp)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "候选字距: ${KeyAppearance.formatDp(prefs.candidateSpacingDp)}")
                // 与圆角 / 间隙 / 透明度同一条即时生效路径：refreshAppearance → refreshCandidateBar
                // → 候选条目按新字距重建（键盘正显示时立刻看到）
                JinnIme.onKeyAppearanceChanged()
            }
        })

        // 拼音字号：与候选字号解耦（0 = 自动，沿用 `候选字号 × 0.7` 的派生口径）。
        // 只有拼音行三件（拼音文字 / ✕ / ▲）跟它变；栏高与顶部避让由 CandidateRows 派生。
        // ⚠ 本块必须排在候选字号块之前：候选字号监听要在「自动」档跟刷本行读数（下方
        // `textPinyinSize.text = …`）。反过来依赖就成环：拼音「自动」的读数由候选字号派生，
        // 页面创建时算一次不够，改动后会留下旧读数。
        val labelPinyinSize = findViewById<TextView>(R.id.label_pinyin_text_size)
        val seekPinyinSize = findViewById<SeekBar>(R.id.seek_pinyin_text_size)
        val textPinyinSize = findViewById<TextView>(R.id.text_pinyin_text_size)
        labelPinyinSize.text = TEXT_PINYIN_TEXT_SIZE_TITLE
        seekPinyinSize.max = CandidateText.PINYIN_PROGRESS_MAX
        val autoPinyinSp = CandidateText.pinyinSpOf(prefs.candidateTextSp)
        val rawPinyinSp = prefs.pinyinTextSp
        seekPinyinSize.progress = CandidateText.pinyinSpToProgress(
            if (rawPinyinSp > 0f) rawPinyinSp else autoPinyinSp,
        )
        textPinyinSize.text = CandidateText.formatPinyinSp(rawPinyinSp, autoPinyinSp)

        // 候选字号：候选词的字号（sp）。整个候选栏按它派生（行高 / 拼音条高度 / 栏高一起变），
        // 标题同样在代码里下发。
        val labelTextSize = findViewById<TextView>(R.id.label_candidate_text_size)
        val seekTextSize = findViewById<SeekBar>(R.id.seek_candidate_text_size)
        val textTextSize = findViewById<TextView>(R.id.text_candidate_text_size)
        labelTextSize.text = TEXT_TEXT_SIZE_TITLE
        seekTextSize.max = CandidateText.PROGRESS_MAX
        seekTextSize.progress = CandidateText.spToProgress(prefs.candidateTextSp)
        textTextSize.text = CandidateText.formatSp(prefs.candidateTextSp)

        seekTextSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sp = CandidateText.progressToSp(progress)
                prefs.candidateTextSp = sp
                textTextSize.text = CandidateText.formatSp(sp)
                // 拼音字号为「自动」（pinyinTextSp = 0）时，它的**读数与滑杆位置**都由候选字号派生
                // ⇒ 两者必须一起跟刷，否则停在页面创建时算出的旧值：候选字号改变后，
                // 拼音读数与滑杆位置仍停在旧档，同一行数字与拇指位置自相矛盾）。
                // 显式档不受影响：formatPinyinSp 对非 0 的 sp 只回显自身，滑杆位置也不动。
                // 写 progress 会回调拼音监听（`setProgress()` 走 fromUser = false）⇒ 那边第一行
                // `if (!fromUser) return` 挡住，本行绝不会把「自动」写成显式值。
                textPinyinSize.text = CandidateText.formatPinyinSp(
                    prefs.pinyinTextSp,
                    CandidateText.pinyinSpOf(sp),
                )
                if (prefs.pinyinTextSp == CandidateText.PINYIN_DEFAULT_AUTO) {
                    seekPinyinSize.progress =
                        CandidateText.pinyinSpToProgress(CandidateText.pinyinSpOf(sp))
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "候选字号: ${CandidateText.formatSp(prefs.candidateTextSp)}")
                // 与字距同一条即时生效路径：松手后 applyCandidateRows 按新字号重落栏高、候选条目重建
                JinnIme.onKeyAppearanceChanged()
            }
        })

        // 拼音字号滑杆的声明与初值在候选字号块之前（见上）；此处只接监听。
        seekPinyinSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                // 只认用户操作：候选字号在「自动」档会把本行位置跟刷过来（`setProgress()`），那条路径
                // 走 fromUser = false；放行就等于把「自动」写成一个显式值（此后不再跟候选字号联动，
                // `pinyin_text_sp` 被写脏）。触摸 / 键盘方向键 / 无障碍 ACTION_SET_PROGRESS 走 true。
                if (!fromUser) return
                val sp = CandidateText.pinyinProgressToSp(progress)
                prefs.pinyinTextSp = sp
                textPinyinSize.text = CandidateText.formatPinyinSp(
                    sp,
                    CandidateText.pinyinSpOf(prefs.candidateTextSp),
                )
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(
                    TAG,
                    "拼音字号: " + CandidateText.formatPinyinSp(
                        prefs.pinyinTextSp,
                        CandidateText.pinyinSpOf(prefs.candidateTextSp),
                    ),
                )
                // 与候选字号同一条即时生效路径：松手后 applyCandidateRows 重落拼音条与栏高
                JinnIme.onKeyAppearanceChanged()
            }
        })

        // 拼音行间隔（0~16dp）：拼音行底部到候选行之间的空隙，计入候选栏总高
        val labelPinyinGap = findViewById<TextView>(R.id.label_pinyin_line_gap)
        val seekPinyinGap = findViewById<SeekBar>(R.id.seek_pinyin_line_gap)
        val textPinyinGap = findViewById<TextView>(R.id.text_pinyin_line_gap)
        labelPinyinGap.text = TEXT_PINYIN_LINE_GAP_TITLE
        seekPinyinGap.max = CandidateRows.PINYIN_GAP_MAX_DP.toInt()
        seekPinyinGap.progress = CandidateRows.clampPinyinGapDp(prefs.pinyinLineGapDp).toInt()
        textPinyinGap.text = "${CandidateRows.clampPinyinGapDp(prefs.pinyinLineGapDp).toInt()} dp"

        seekPinyinGap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = CandidateRows.clampPinyinGapDp(progress.toFloat())
                prefs.pinyinLineGapDp = dp
                textPinyinGap.text = "${dp.toInt()} dp"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "拼音占高: ${CandidateRows.clampPinyinGapDp(prefs.pinyinLineGapDp).toInt()} dp")
                JinnIme.onKeyAppearanceChanged()
            }
        })

        // 9 键拼音左/右列宽（0~96dp，0 = 自动；两列彼此独立，中列自适应三等分）
        bindT9ColumnSlider(
            R.id.label_t9_left_col, R.id.seek_t9_left_col, R.id.text_t9_left_col,
            TEXT_T9_LEFT_COL_TITLE, { prefs.t9LeftColDp }, { prefs.t9LeftColDp = it },
        )
        bindT9ColumnSlider(
            R.id.label_t9_right_col, R.id.seek_t9_right_col, R.id.text_t9_right_col,
            TEXT_T9_RIGHT_COL_TITLE, { prefs.t9RightColDp }, { prefs.t9RightColDp = it },
        )

        findViewById<TextView>(R.id.label_key_corner).text = TEXT_CORNER_TITLE
        findViewById<TextView>(R.id.label_key_gap).text = TEXT_GAP_TITLE
        findViewById<TextView>(R.id.label_key_transparency).text = TEXT_TRANSPARENCY_TITLE
        val seekTransparency = findViewById<SeekBar>(R.id.seek_key_transparency)
        val textTransparency = findViewById<TextView>(R.id.text_key_transparency)
        seekTransparency.max = KeyTransparency.PROGRESS_MAX
        seekTransparency.progress = KeyTransparency.percentToProgress(prefs.keyTransparencyPercent)
        textTransparency.text = KeyTransparency.formatPercent(prefs.keyTransparencyPercent)

        seekTransparency.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val percent = KeyTransparency.progressToPercent(progress)
                prefs.keyTransparencyPercent = percent
                textTransparency.text = KeyTransparency.formatPercent(percent)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(
                    TAG,
                    "键盘透明度: ${KeyTransparency.formatPercent(prefs.keyTransparencyPercent)}",
                )
                JinnIme.onKeyAppearanceChanged()
            }
        })

        bindToolbarToggle(
            R.id.btn_toolbar_direction,
            TEXT_TOOLBAR_DIRECTION,
            { prefs.toolbarDirectionEnabled },
            { prefs.toolbarDirectionEnabled = it },
        )
        bindToolbarToggle(
            R.id.btn_toolbar_gallery,
            TEXT_TOOLBAR_GALLERY,
            { prefs.toolbarGalleryEnabled },
            { prefs.toolbarGalleryEnabled = it },
        )
        bindToolbarToggle(
            R.id.btn_toolbar_hide,
            TEXT_TOOLBAR_HIDE,
            { prefs.toolbarHideEnabled },
            { prefs.toolbarHideEnabled = it },
        )

        // 26 键常显大写：只改键面字形（拼音模式），不改上屏；文案同样走代码下发。
        // 开关在切换瞬间落盘并即时刷键盘 —— 与滑杆同一套即时生效口径（JinnIme.onKeyAppearanceChanged）。
        val switchLetterUpper = findViewById<Switch>(R.id.switch_letter_uppercase)
        switchLetterUpper.text = TEXT_LETTER_UPPER_TITLE
        switchLetterUpper.isChecked = prefs.keyLetterUppercase
        switchLetterUpper.setOnCheckedChangeListener { _, checked ->
            prefs.keyLetterUppercase = checked
            Diagnostics.i(TAG, "26 键大写显示: $checked")
            JinnIme.onKeyAppearanceChanged()
        }

        // 大写键「只生效一次」/ 小写英文长按转大写：同上，切换即落盘并即时刷键盘
        val switchCapsOneShot = findViewById<Switch>(R.id.switch_caps_oneshot)
        switchCapsOneShot.text = TEXT_CAPS_ONESHOT_TITLE
        switchCapsOneShot.isChecked = prefs.capsOneShot
        switchCapsOneShot.setOnCheckedChangeListener { _, checked ->
            prefs.capsOneShot = checked
            Diagnostics.i(TAG, "大写键不锁定: ${if (checked) "开启" else "关闭"}")
            JinnIme.onKeyAppearanceChanged()
        }

        val switchLongPressUpper = findViewById<Switch>(R.id.switch_longpress_lower_uppercase)
        switchLongPressUpper.text = TEXT_LONGPRESS_UPPER_TITLE
        switchLongPressUpper.isChecked = prefs.longPressLowerUppercase
        switchLongPressUpper.setOnCheckedChangeListener { _, checked ->
            prefs.longPressLowerUppercase = checked
            Diagnostics.i(TAG, "小写长按变大: ${if (checked) "开启" else "关闭"}")
            JinnIme.onKeyAppearanceChanged()
        }

        initInputDisplaySection(prefs)
        initThemeCard(prefs)

        initSkinSelector(prefs)
    }

    /**
     * 「输入与显示」四组控件（2026-10-09 由设置页迁来）。
     *
     * 全部即时生效：写盘后调 [JinnIme.onKeyAppearanceChanged] 让正显示的键盘立刻按新设置重绘
     * （与滑杆、皮肤同一套口径）；键盘未显示时不用管 —— 下次 `configure()` 会读最新配置。
     */
    private fun initInputDisplaySection(prefs: Prefs) {
        // 候选词行数：1 行（默认，横向滚动）/ 2 行（上排偶数项、下排奇数项，见 CandidateRows）
        spinnerCandidateRows = findViewById(R.id.spinner_candidate_rows)
        findViewById<TextView>(R.id.label_candidate_rows).text = TEXT_CANDIDATE_ROWS_TITLE
        spinnerCandidateRows.adapter = ArrayAdapter(
            this, R.layout.item_spinner, arrayOf("1 行", "2 行"),
        ).also { it.setDropDownViewResource(R.layout.item_spinner_dropdown) }
        spinnerCandidateRows.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long,
                ) {
                    // 同本页其他下拉：初始化 setSelection 与恢复实例状态都会回调，不挡住会把用户选择改回第 0 项
                    if (!spinnerCandidateRows.userInteracted) return
                    val rows = position + 1
                    if (rows != prefs.candidateRows) {
                        prefs.candidateRows = rows
                        Diagnostics.i(TAG, "候选词行数: $rows")
                        JinnIme.onKeyAppearanceChanged()
                    }
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
        spinnerCandidateRows.setSelection(prefs.candidateRows - 1)

        // 键面韵母提示（双拼）：关掉后键面只显示字母
        switchKeyHint = findViewById(R.id.switch_key_hint)
        switchKeyHint.text = TEXT_KEY_HINT_TITLE
        switchKeyHint.isChecked = prefs.showKeyHint
        switchKeyHint.setOnCheckedChangeListener { _, checked ->
            prefs.showKeyHint = checked
            Diagnostics.i(TAG, "键面韵母提示: ${if (checked) "开启" else "关闭"}")
            JinnIme.onKeyAppearanceChanged()
        }

        // 双拼候选全拼：关掉后候选栏显示按下的字母
        switchPinyinQuanpin = findViewById(R.id.switch_pinyin_quanpin)
        switchPinyinQuanpin.text = TEXT_QUANPIN_TITLE
        switchPinyinQuanpin.isChecked = prefs.showQuanpin
        switchPinyinQuanpin.setOnCheckedChangeListener { _, checked ->
            prefs.showQuanpin = checked
            Diagnostics.i(TAG, "拼音显示为声韵: ${if (checked) "开启" else "关闭"}")
            JinnIme.onKeyAppearanceChanged()
        }

        // 数字行（26 键区第一行字母之上那排 1234567890）：默认关 = 与重构前一致。
        // 开 / 关都走同一条即时生效路径：refreshAppearance → applyKeyAppearance → syncNumberRow
        switchNumberRow = findViewById(R.id.switch_number_row)
        switchNumberRow.text = TEXT_NUMBER_ROW_TITLE
        switchNumberRow.isChecked = prefs.numberRowEnabled
        switchNumberRow.setOnCheckedChangeListener { _, checked ->
            prefs.numberRowEnabled = checked
            Diagnostics.i(TAG, "数字行: ${if (checked) "开启" else "关闭"}")
            JinnIme.onKeyAppearanceChanged()
        }

        findViewById<Switch>(R.id.switch_ignore_system_insets).apply {
            text = TEXT_IGNORE_SYSTEM_INSETS
            isChecked = prefs.ignoreSystemInsets
            setOnCheckedChangeListener { _, checked ->
                prefs.ignoreSystemInsets = checked
                Diagnostics.i(TAG, "面板下沉置底: ${if (checked) "开启" else "关闭"}")
                JinnIme.onKeyAppearanceChanged()
            }
        }

        findViewById<Switch>(R.id.switch_symbol_grid_even).apply {
            text = TEXT_SYMBOL_GRID_EVEN
            isChecked = prefs.symbolGridEven
            setOnCheckedChangeListener { _, checked ->
                prefs.symbolGridEven = checked
                Diagnostics.i(TAG, "符号面板均分: ${if (checked) "开启" else "关闭"}")
                JinnIme.onKeyAppearanceChanged()
            }
        }
    }

    /**
     * 界面明暗切换（2026-10-09 由设置页迁来）：模式下拉 + 两档皮肤说明 + 定时档的两个切换时刻。
     *
     * 任一改动都写盘 + `recreate()`：重建页面让 `attachBaseContext` 读到新主题，整页颜色跟着换。
     * 与设置页版唯一差别是时间选择器由本页自己持有（见 [timePicker]）。
     */
    private fun initThemeCard(prefs: Prefs) {
        spinnerTheme = findViewById(R.id.spinner_theme)
        btnThemeLightAt = findViewById(R.id.btn_theme_light_at)
        btnThemeDarkAt = findViewById(R.id.btn_theme_dark_at)
        rowThemeSchedule = findViewById(R.id.row_theme_schedule)
        findViewById<TextView>(R.id.label_theme_mode).text = TEXT_THEME_TITLE

        spinnerTheme.adapter = ArrayAdapter.createFromResource(
            this, R.array.theme_mode_entries, R.layout.item_spinner
        ).also { it.setDropDownViewResource(R.layout.item_spinner_dropdown) }
        spinnerTheme.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long,
            ) {
                if (!spinnerTheme.userInteracted) return
                val values = resources.getStringArray(R.array.theme_mode_values)
                val mode = values.getOrNull(position)?.toIntOrNull() ?: return
                if (mode != prefs.themeMode) {
                    prefs.themeMode = mode
                    Diagnostics.i(TAG, "主题模式: $mode")
                    JinnIme.notifyThemeChanged() // 键盘正显示时同进程立即换肤（不必等下次弹出）
                    recreate()
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        btnThemeLightAt.setOnClickListener {
            pickThemeTime(prefs.themeLightAtMinutes, "亮起") { minutes -> prefs.themeLightAtMinutes = minutes }
        }
        btnThemeDarkAt.setOnClickListener {
            pickThemeTime(prefs.themeDarkAtMinutes, "暗起") { minutes -> prefs.themeDarkAtMinutes = minutes }
        }

        // 回填当前值（recreate 之后走的也是这里）
        val modeValues = resources.getStringArray(R.array.theme_mode_values)
        spinnerTheme.setSelection(modeValues.indexOf(prefs.themeMode.toString()).coerceAtLeast(0))
        refreshThemeScheduleRow(prefs)
        refreshSkinGroupState(prefs)
    }

    /** 定时行只在「定时」模式显示；两个按钮的文案随配置刷新 */
    private fun refreshThemeScheduleRow(prefs: Prefs) {
        if (!::rowThemeSchedule.isInitialized) return
        val scheduled = prefs.themeMode == ThemeManager.MODE_SCHEDULED
        val visibility = if (scheduled) View.VISIBLE else View.GONE
        rowThemeSchedule.visibility = visibility
        btnThemeLightAt.text = getString(R.string.theme_light_at_tpl, formatMinutes(prefs.themeLightAtMinutes))
        btnThemeDarkAt.text = getString(R.string.theme_dark_at_tpl, formatMinutes(prefs.themeDarkAtMinutes))
    }

    /**
     * 皮肤两段的标题与状态行。
     *
     * 主标题只有「亮色」「暗色」两个词，生效与否写在下面一行：生效的那段提示可以直接预览
     * （本页的「点这里唤起键盘」就能看到），另一段要等档位切过去才看得到。
     */
    @SuppressLint("SetTextI18n")
    private fun refreshSkinGroupState(prefs: Prefs) {
        val dark = ThemeManager.isDark(this, prefs)
        findViewById<TextView>(R.id.text_skin_light_title).text = SKIN_TONE_LIGHT
        findViewById<TextView>(R.id.text_skin_dark_title).text = SKIN_TONE_DARK
        findViewById<TextView>(R.id.text_skin_light_desc).text =
            if (dark) TEXT_SKIN_INACTIVE_DESC else TEXT_SKIN_ACTIVE_DESC
        findViewById<TextView>(R.id.text_skin_dark_desc).text =
            if (dark) TEXT_SKIN_ACTIVE_DESC else TEXT_SKIN_INACTIVE_DESC
    }

    /** 「当天第几分钟」→ `HH:mm`（脏值先 floorMod 归一，负值不会显示成 -1:-30） */
    private fun formatMinutes(minutes: Int): String {
        val m = Math.floorMod(minutes, ThemeManager.MINUTES_PER_DAY)
        return String.format(java.util.Locale.US, "%02d:%02d", m / 60, m % 60)
    }

    /**
     * 弹时间选择器并即时落盘（回调参数为「当天第几分钟」0..1439）。
     *
     * 写入后 `recreate()`：定时档的两个时刻决定键盘何时换肤，本页与设置页同款 —— 改完立刻按新模式重排。
     */
    private fun pickThemeTime(initialMinutes: Int, label: String, apply: (Int) -> Unit) {
        val m = Math.floorMod(initialMinutes, ThemeManager.MINUTES_PER_DAY)
        timePicker?.dismiss()
        val picker = android.app.TimePickerDialog(
            this,
            { _, hour, minute ->
                apply(hour * 60 + minute)
                Diagnostics.i(TAG, "定时切换: $label ${formatMinutes(hour * 60 + minute)}")
                JinnIme.notifyThemeChanged()
                recreate()
            },
            m / 60,
            m % 60,
            true,
        )
        timePicker = picker
        picker.setOnDismissListener { if (timePicker === picker) timePicker = null }
        picker.show()
    }

    /**
     * 定时主题到点后重建本页：色板来自 `attachBaseContext`、段标题在 [initSkinSelector] 里写死，
     * 没有这个钩子就会停在旧档（状态行与黄框都停在旧档），而键盘已经换肤。
     *
     * 接在 [onStart]（不是 `onCreate`）：从后台回来时也补一次对表 —— 在后台跨过切换点的那段时间
     * 定时器是撤着的（见 [ThemeManager.ScheduledThemeTicker.start]）。
     */
    override fun onStart() {
        super.onStart()
        themeTicker.start()
    }

    override fun onStop() {
        super.onStop()
        themeTicker.stop()
        // 页面退出时撤掉可能还开着的时间选择器（否则窗口泄漏）
        timePicker?.dismiss()
        timePicker = null
    }

    /**
     * 键盘皮肤选择器：**按明暗档分两段**，每段 16 套、每行八个（两整行，紧凑版式不横向滚动）。
     *
     * 段内顺序固定（取 [KeyboardSkins.ofTone]，即 `ALL` 的定义顺序）：亮色段首 = 原白、暗色段首 = 原黑。
     * 两段标题为「亮色」「暗色」；状态行随当前档位变化：
     * 生效段写「已激活，唤起键盘可预览」（点选即生效），另一段写「未激活，不可预览」（要等档位切换才见效）。
     * 框色仍保留：
     * 黄框 = 生效段里选中的那套，蓝框 = 另一段已选的那套。
     *
     * 预览键直接用 [PinyinKey] 自绘（同款圆角 / 渐变 / 描边 / 底边厚度），因此不引入任何图片资源；
     * 按钮内文字取 [KeyboardSkin.label]（一律两字，`fitTextSize` 会按宽度自适应字号）：
     * 不新增字符串资源，也不在 XML 里硬编码文本（避免 HardcodedText）。
     * 标题与选项文本为字面量，按项目既有做法就地抑制 lint 的 SetTextI18n。
     */
    @SuppressLint("SetTextI18n")
    private fun initSkinSelector(prefs: Prefs) {
        refreshSkinGroupState(prefs)
        val density = resources.displayMetrics.density
        // 令牌皮肤（原白 / 原黑）不覆盖键面色，色值只能从色板令牌取：预览必须固定吃自己那一档，
        // 否则在亮色页面上看「原黑」会是一块白键面（与原白看不出区别）。
        val lightCtx = ThemeManager.wrapContext(this, false)
        val darkCtx = ThemeManager.wrapContext(this, true)
        val cells = mutableListOf<SkinCell>()
        for ((tone, rowId) in SEGMENTS) {
            val grid = findViewById<LinearLayout>(rowId)
            val skins = KeyboardSkins.ofTone(tone)
            var line: LinearLayout? = null
            for ((index, skin) in skins.withIndex()) {
                if (index % SKINS_PER_ROW == 0) {
                    line = newSkinLine()
                    grid.addView(line)
                }
                val currentLine = line ?: continue
                val ctx = if (KeyboardSkins.tokenPaletteDark(skin) == true) darkCtx else lightCtx
                val key = PinyinKey(ctx).apply {
                    // 名称直接写在按钮内（两字，居中并按宽度自适应字号）—— 不再另起一行文字，行高更紧凑。
                    label = skin.label
                    centeredStyle = true
                    setKeyAppearance(dp(6).toFloat(), dp(2).toFloat())
                    applySkin(
                        KeyboardSkins.visualFor(
                            skin, 0, 1f, density,
                            ctx.getColor(R.color.kb_key),
                            ctx.getColor(R.color.kb_key_pressed),
                            ctx.getColor(R.color.kb_key_text),
                            KeyTransparency.withAlpha(ctx.getColor(R.color.kb_key_text), 160f / 255f),
                            ctx.getColor(R.color.kb_key_hint_red),
                        )
                    )
                    isClickable = true
                    // 预览键是 PinyinKey：它自身的 onTouchEvent 恒返回 true（键位手势需要），
                    // 外层容器收不到点击，所以选择逻辑就挂在这里。
                    setOnClickListener { pickSkin(prefs, skin, cells) }
                }
                // 选中框套在外层容器上：不动 KeyVisual，皮肤自身的描边 / 键帽厚度照原样展示
                val cell = FrameLayout(ctx).apply {
                    addView(
                        key,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }
                cells += SkinCell(skin, cell)
                // 宽按行等分（一行八个），高固定：屏宽 ÷ 8 恰好放下，不再横向滚动
                currentLine.addView(cell, LinearLayout.LayoutParams(0, dp(SKIN_CELL_HEIGHT_DP), 1f))
            }
            // 末行不足一行时补空占位：等分权重下，缺位会把剩下的项拉伸变宽（两段各 16 套恰两整行，
            // 这条只是兜底：将来某段数量不是 8 的倍数时仍要排齐）
            val remainder = skins.size % SKINS_PER_ROW
            if (remainder != 0) {
                repeat(SKINS_PER_ROW - remainder) {
                    line?.addView(View(this), LinearLayout.LayoutParams(0, dp(1), 1f))
                }
            }
        }
        refreshSkinSelection(cells, prefs)
    }

    /** 点选一套皮肤：按它自己的档位入槽（亮色皮肤进亮色档、暗色皮肤进暗色档），并刷新两个选中标记 */
    private fun pickSkin(prefs: Prefs, skin: KeyboardSkin, cells: List<SkinCell>) {
        // 两档皮肤决定「明暗切换时键盘换哪一套」，本页的说明行显示的就是它 —— 选完立刻刷新
        refreshSkinGroupState(prefs)
        val isLightSkin = skin.tone == SkinTone.LIGHT
        if (isLightSkin) prefs.skinLightId = skin.id else prefs.skinDarkId = skin.id
        Diagnostics.i(TAG, "键盘皮肤: ${if (isLightSkin) "亮色" else "暗色"}档 = ${skin.id}（${skin.label}）")
        // 只有「被改动的那一档正在生效」才需要即时换肤；改另一档时当前皮肤没变，重建键盘纯属白费
        if (ThemeManager.isDark(this, prefs) != isLightSkin) JinnIme.onKeyAppearanceChanged()
        refreshSkinSelection(cells, prefs)
    }

    /** 皮肤选择器的一行：横向等分容器，行间距压到 [SKIN_ROW_GAP_DP]（紧凑排布） */
    private fun newSkinLine(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(SKIN_ROW_GAP_DP) }
        }

    /**
     * 刷新选择器标记：黄框 = 当前档位正在生效的那一套，蓝框 = 另一档已选的那一套，
     * 未选中的降到 [UNSELECTED_ALPHA]（预览块自身即对应皮肤样式，只降不隐，仍可看清）。
     */
    private fun refreshSkinSelection(cells: List<SkinCell>, prefs: Prefs) {
        val active = ThemeManager.keyboardSkin(prefs, ThemeManager.isDark(this, prefs)).id
        val lightId = prefs.skinLightId
        val darkId = prefs.skinDarkId
        for (cell in cells) {
            val selected = cell.skin.id == lightId || cell.skin.id == darkId
            cell.view.alpha = if (selected) 1f else UNSELECTED_ALPHA
            cell.view.background = when {
                cell.skin.id == active -> ring(RING_ACTIVE)
                selected -> ring(RING_OTHER_SLOT)
                else -> null
            }
        }
    }

    /** 选中框：透明底 + 圆角描边（画在预览块外层，不覆盖皮肤自身的描边） */
    private fun ring(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(dp(RING_STROKE_DP), color)
        cornerRadius = dp(RING_CORNER_DP).toFloat()
    }

    /** 预览块：外层容器承载选中框，内层 [PinyinKey] 画皮肤本身 */
    private class SkinCell(val skin: KeyboardSkin, val view: FrameLayout)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun bindToolbarToggle(
        viewId: Int,
        label: String,
        read: () -> Boolean,
        write: (Boolean) -> Unit,
    ) {
        val tv = findViewById<TextView>(viewId)
        tv.text = label
        tv.isClickable = true
        tv.isFocusable = true
        fun render(enabled: Boolean) {
            tv.paintFlags = if (enabled) {
                tv.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
            } else {
                tv.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
            }
            tv.setTextColor(getColor(if (enabled) R.color.text_primary else R.color.text_secondary))
        }
        render(read())
        tv.setOnClickListener {
            val next = !read()
            write(next)
            render(next)
            Diagnostics.i(TAG, "工具栏[$label]: ${if (next) "开启" else "关闭"}")
            JinnIme.onKeyAppearanceChanged()
        }
    }

    private fun bindT9ColumnSlider(
        labelId: Int,
        seekId: Int,
        textId: Int,
        title: String,
        read: () -> Float,
        write: (Float) -> Unit,
    ) {
        val label = findViewById<TextView>(labelId)
        val seek = findViewById<SeekBar>(seekId)
        val text = findViewById<TextView>(textId)
        label.text = title
        seek.max = KeyAppearance.T9_COL_PROGRESS_MAX
        fun format(dp: Float): String = if (dp <= 0f) "0 dp（自动）" else "${dp.toInt()} dp"
        val initial = KeyAppearance.clampT9ColDp(read())
        seek.progress = KeyAppearance.t9ColDpToProgress(initial)
        text.text = format(initial)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = KeyAppearance.t9ColProgressToDp(progress)
                write(dp)
                text.text = format(dp)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                Diagnostics.i(TAG, "$title: ${format(KeyAppearance.clampT9ColDp(read()))}")
                JinnIme.onT9ColumnsChanged()
            }
        })
    }

    private companion object {
        const val TAG = "KeyAppearance"

        /**
         * 「字距」项的标题文案。
         *
         * 写在代码里而不是 strings.xml：与各页 `TEXT_*` 同做法，
         * 新项不再往资源里加标题。
         */
        const val TEXT_SPACING_TITLE = "候选字距"

        /**
         * 页面大标题。
         *
         * 布局仍引用 `@string/key_appearance_title`（保持资源被引用，不新增无用字符串），
         * 运行时由 [onCreate] 覆盖成本值。
         */
        const val TEXT_PAGE_TITLE = "键盘可视化的自定义方案"

        /** 「候选字号」项的标题文案（同上：写在代码里，不进 strings.xml） */
        const val TEXT_TEXT_SIZE_TITLE = "候选字号"

        /** 「拼音字号」项的标题文案（与候选字号解耦的独立参数，0 = 自动派生） */
        const val TEXT_PINYIN_TEXT_SIZE_TITLE = "拼音字号"

        /** 「拼音占高」项的标题文案（拼音行底部到候选行之间的空隙，计入候选栏总高） */
        const val TEXT_PINYIN_LINE_GAP_TITLE = "拼音占高"

        /** 「左列宽」项的标题文案（9 键拼音左列列宽，0 = 自动） */
        const val TEXT_T9_LEFT_COL_TITLE = "左列宽"

        /** 「右列宽」项的标题文案（9 键拼音右列列宽，0 = 自动） */
        const val TEXT_T9_RIGHT_COL_TITLE = "右列宽"

        /**
         * 「加一行数字键」开关的标题文案（26 键第一行字母之上那排 `1234567890`）。
         *
         * 标题只此一处持有，按组内其它项的 4~6 字短语风格取名。
         * 改动只改这一处常量；
         * 不拿设置键名 `number_row_enabled` 当文案，否则设置页直接显示键名。
         */
        const val TEXT_NUMBER_ROW_TITLE = "加一行数字键"
        const val TEXT_IGNORE_SYSTEM_INSETS = "面板下沉置底"
        const val TEXT_SYMBOL_GRID_EVEN = "符号面板均分"

    /** 「键高」行的标题（同上：代码下发，见 [TEXT_SPACING_TITLE] 的说明） */
    const val TEXT_KEY_HEIGHT_TITLE = "按钮键高"

    /** 「底栏高度」行的标题（同上：代码下发） */
    const val TEXT_BOTTOM_HEIGHT_TITLE = "底栏高度"

    /** 「增高鞋垫」行的标题（面板最底部空白垫高行） */
    const val TEXT_BOTTOM_INSET_TITLE = "增高鞋垫"

    /** 「底栏右移」行的标题（底栏左侧留白，整体右移） */
    const val TEXT_BOTTOM_SHIFT_TITLE = "底栏右移"

    const val TEXT_TOOLBAR_DIRECTION = "方向"
    const val TEXT_TOOLBAR_GALLERY = "图库"
    const val TEXT_TOOLBAR_HIDE = "收起"

    /**
     * 「26 键常显大写」开关的标题与说明。
     *
     * 说明里写清「上屏内容不变」：这个开关改的是键面字形，很多用户会以为打开后打出来就是大写，
     * 而拼音串本来就是小写（真正要上屏大写另有「大写锁定」键）。
     */
    const val TEXT_LETTER_UPPER_TITLE = "拼音键盘大写"

    /** 「大写键不锁定」开关标题：点一次大写键只打一个大写字母，上屏后自动回小写 */
    const val TEXT_CAPS_ONESHOT_TITLE = "大写键不锁定"

    /** 「小写长按变大」开关标题：小写英文键盘上长按字母输出大写 */
    const val TEXT_LONGPRESS_UPPER_TITLE = "小写长按变大"

    /** 2026-10-09 由设置页迁入的四组控件文案（同上：代码下发，见 [TEXT_SPACING_TITLE] 的说明） */
    const val TEXT_CANDIDATE_ROWS_TITLE = "候选词的行数"
    const val TEXT_KEY_HINT_TITLE = "键盘内显韵母"
    const val TEXT_QUANPIN_TITLE = "双拼候选全音"
    const val TEXT_THEME_TITLE = "界面明暗切换"

    /** 圆角 / 间隙 / 透明三项的标题（统一带「按钮 / 面板」前缀） */
    const val TEXT_CORNER_TITLE = "按钮圆角"
    const val TEXT_GAP_TITLE = "按钮间隙"
    const val TEXT_TRANSPARENCY_TITLE = "面板透明"

    /** 皮肤两段的主标题与状态行：生效的那段可直接预览，另一段要等档位切过去 */
    const val SKIN_TONE_LIGHT = "亮色"
    const val SKIN_TONE_DARK = "暗色"
    const val TEXT_SKIN_ACTIVE_DESC = "已激活，唤起键盘可预览"
    const val TEXT_SKIN_INACTIVE_DESC = "未激活，不可预览"

        /** 皮肤选择器每行个数（每段 16 套排成两行八个，两段共四行） */
        const val SKINS_PER_ROW = 8

        /**
         * 两段的渲染顺序与各自的容器 id（段顺序与 [KeyboardSkins.ALL] 一致：亮色在前）。
         *
         * 容器是两个 `LinearLayout`（XML 里各一个），代码只往里插行 —— 32 个预览块若写进 XML
         * 会变成一大坨重复标签，且选项名要取自 [KeyboardSkin.label]。
         */
        val SEGMENTS = listOf(
            SkinTone.LIGHT to R.id.skin_row_light,
            SkinTone.DARK to R.id.skin_row_dark,
        )

        /** 皮肤预览键的高度（宽度由行内等分给出：屏宽 ÷ 8） */
        const val SKIN_CELL_HEIGHT_DP = 30

        /** 皮肤选择器的行间距：压到最小，同时留一点缝，避免相邻两行的键面贴死 */
        const val SKIN_ROW_GAP_DP = 2

        /** 未选中皮肤框的降透明度（选中项满亮） */
        const val UNSELECTED_ALPHA = 0.55f

        /** 选中框描边宽度与圆角：圆角取得比预览块自身的 6dp 略大，框才绕得出来 */
        const val RING_STROKE_DP = 2
        const val RING_CORNER_DP = 9

        /** 当前明暗档位正在生效的皮肤：琥珀色框 */
        val RING_ACTIVE = 0xFFFFC24B.toInt()

        /** 另一档已选中的皮肤：青色框（与琥珀色分得开，深浅键面上都看得见） */
        val RING_OTHER_SLOT = 0xFF6FD3FF.toInt()

        /** 与 key_appearance_bg.xml 的夜空底色一致（状态栏只吃颜色值，取不到 drawable） */
        val AURORA_TOP = 0xFF161240.toInt()
    }
}
