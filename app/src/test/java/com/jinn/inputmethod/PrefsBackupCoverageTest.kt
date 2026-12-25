package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 备份覆盖面守卫（源码对拍）：`Prefs` 里每新增一个持久化键，都必须同时出现在导出与导入白名单里。
 *
 * 为什么需要它：用户对这项功能的验收标准是「**所有**配置与设置参数都能导出/导入」，漏一个键
 * 就等于备份不完整；而键名是字符串常量，编译器不报、普通单测也看不见（真实读写要 Android Context）。
 * 所以这里直接读 `Prefs.kt` 源码做静态对拍：提取全部 `KEY_* = "..."` 常量，逐个核对两个白名单方法体
 * 是否都提到了它。以后加键忘了加进备份，这条会先红。
 */
class PrefsBackupCoverageTest {

    /**
     * 已退役的持久化键：只被迁移逻辑读取，既不写也不再进备份白名单。
     *
     *  - `KEY_KEYBOARD_SKIN`：旧版单值皮肤 → 双槽位（`Prefs.ensureSkinSlotsMigrated`）
     *  - `KEY_SHOW_RARE_CHARS_LEGACY`：旧「显示生僻字」→ 档 2 / 档 3 两开关（2026-09-27），
     *    只保留读取迁移与旧备份导入兼容
     *
     * 它们留在常量表里是为了让本守卫仍能清点，因此必须显式列出而不是悄悄改名绕过。
     */
    private val retiredKeys = setOf("KEY_KEYBOARD_SKIN", "KEY_SHOW_RARE_CHARS_LEGACY")

    /**
     * 有意不进备份的键：状态本身属于「必须当场同意」的隐私开关。
     *
     * 恢复到新机后必须重新看说明并手输「我明白」，不能因为导入一份配置文件被静默打开
     * （`user_picks.txt` 本身也已排除系统备份，见 backup_rules / data_extraction_rules）。
     */
    private val excludedFromBackup = setOf(
        "KEY_USER_DICT_ENABLED",
        // 百度 access_token 与它的过期时刻是**派生缓存**（过期就重取，见 `Prefs.baiduToken`）：
        // 带进备份没有意义（换机后可能因源 IP / 账户变更失效），还会把一个会过期的凭据副本
        // 多传一份到新机器上。读写仍走 CredentialCrypto，只是不随配置走。
        "KEY_BAIDU_TOKEN",
        "KEY_BAIDU_TOKEN_EXPIRE_AT",
    )

    private val sourceFile: File = listOf(
        File("src/main/java/com/jinn/inputmethod/Prefs.kt"),
        File("app/src/main/java/com/jinn/inputmethod/Prefs.kt"),
    ).firstOrNull { it.isFile } ?: error("找不到 Prefs.kt（当前工作目录=${File("").absolutePath}）")

    /**
     * 源码文本（**剥注释**后再对拍）：注释里的同名字符串不该能满足任何判据 —— 把 `put(KEY_X, …)`
     * 注释掉时本文件全部用例都必须变红（L-116 / L-128 的纪律）。剥注释走仓库的共用助手，
     * 别在这里自建（元守卫按实现形态点名，自建形态会被漏掉）。
     */
    private val source: String = TestSources.codeOf(sourceFile.readText())

    /**
     * 常量名 → 键名字符串。
     *
     * 字符集放宽到大小写与数字：原正则只认小写+下划线，将来出现 `KEY_API_V2 = "apiV2"` 这类命名
     * 会**静默漏检**（数量断言照样通过），守卫就失效了。
     */
    private val keyConstants: Map<String, String> =
        Regex("""private const val (KEY_[A-Z0-9_]+) = "([A-Za-z0-9_]+)"""").findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2] }

    /**
     * 截取某个方法体的源码文本：从方法签名起，到下一个同级成员（`internal fun` / `private fun` /
     * `internal class`）为止。只用来做「键名是否出现」的文本核对，不追求语法级精确。
     */
    private fun bodyOf(funName: String): String {
        val start = source.indexOf("internal fun $funName(")
        assertTrue("源码里没找到 $funName", start > 0)
        val tail = source.substring(start + 1)
        val cuts = listOf("\n    internal fun ", "\n    private fun ", "\n    internal class ")
            .map { tail.indexOf(it) }
            .filter { it > 0 }
        // 注释在 [source] 那一层就剥掉了（L-50：当初用「注释掉」做变异没变红、改用「删掉整行」才变红），
        // 这里只管截取范围。
        return tail.substring(0, cuts.minOrNull() ?: tail.length)
    }

    @Test
    fun `每个持久化键都必须同时在导出与导入白名单里`() {
        // 精确 76：用「>=」时，新增键被正则漏检或键被误删都不会报警，守卫价值被高估。
        // 改键数是正常维护，改完同步这个数（35 个旧键 + 41 个翻译键，含 2 个退役键）。
        // 2026-09-30 起 64 → 76：新增「原文范围」12 键（6 家 × 范围模式 / 字节上限）。
        // 2026-10-03 起 77 → 78：新增「候选字号」1 键（外观参数，整个候选栏按它派生）。
        // 2026-10-05 起 78 → 84：新增「敲击音效反馈」6 键（音效开关 / 强度 / 静音仍播 / 分组映射
        //                        + 震动开关 / 档位）—— 音色与档位是用户偏好，换机必须带走。
        // 2026-10-07 起 84 → 85：新增「图库快贴目录」1 键（SAF 目录树 URI；换机后授权通常失效，
        //                        导入侧仍原样还原，由键盘面板检测并提示重绑）
        // 2026-10-07 起 85 → 86：新增「图库快贴自动返回」1 键（面板里那个开关的用户偏好）
        // 2026-10-07 起 86 → 88：新增「图库缩略图每行张数」「图库缩略图行高」2 键（「布局」调节）
        // 2026-10-09 起 88 → 90：新增「键高」「26 键常显大写」2 键（外观参数；换机要带走）
        // 2026-10-11 起 90 → 91：新增「导出全部图片的目标目录」1 键（与图库目录同款：带走后由
        //                      导出侧的第一张探针检测失效并请用户重选）
        // 2026-10-14 起 91 → 92：新增「候选浏览方式（滑动 / 翻页）」1 键（外观页控件，换机要带走）
        // 2026-10-16 起 92 → 98：新增「符号分组禁用」1 键、「底栏标点输出」4 键、「空格左右滑动移动
        //                       光标」1 键（都是用户偏好，换机必须带走）
        // 2026-10-16 起 98 → 97：移除「空格左右滑动移动光标」1 键（该功能整体下线）
        // 2026-10-17 起 97 → 98：新增「候选追加方式」1 键（一次 / 无限，外观页控件，换机要带走）
        // 2026-10-17 起 98 → 100：新增「拼音字号」「拼音行间隔」2 键（外观页滑杆，换机要带走）
        // 2026-10-17 起 100 → 102：新增「大写仅一次」「长按小写转大写」2 键（外观页开关，换机要带走）
        // 2026-10-17 起 102 → 103：新增「拼音打标」1 键（外观页开关，换机要带走）
        // 2026-10-17 起 103 → 101：移除「候选追加方式」「拼音打标」2 键（前者固定为追加一次，
        //                       后者改为内置常开，均无开关可存）
        // 2026-10-19 起 102 → 103：新增「功能面板数字字号」1 键（外观页滑杆，换机要带走）
        // 2026-10-21 起 103 → 103：删「功能面板数字字号」1 键（该行整条移除）、
        //                       增「数字行开关」1 键（26 键区第四行，换机要带走）—— 净零
        // 2026-10-21 起 104 → 103：移除「候选浏览方式」1 键（翻页模式取消，恒跟手滑动）
        // 2026-10-23 起 103 → 107：新增悬浮键盘 4 键（总开关 / 绑定包名 / 竖屏几何 / 横屏几何）
        // 2026-11-01 起 107 → 111：新增语音后端 1 键（caps / xf）+ 讯飞听写三件凭据
        //                       （APPID / APIKey / APISecret，加密落盘；换机要带走，否则重填）
        // 2026-11-01 起 111 → 114：新增 OpenAI 兼容转写 3 键（Base URL / 模型名 / API Key）
        // 2026-11-01 起 114 → 117：新增阿里云百炼实时识别 3 键（WS 地址 / 模型名 / API Key）
        // 2026-11-02 起 117 → 123：新增腾讯云一句话识别 3 键（SecretId / SecretKey / 引擎型号）
        //                       + Azure 短音频识别 3 键（Base URL / 语言码 / 订阅密钥）
        // 2026-11-02 起 123 → 131：新增百度短语音识别 5 键（AK / SK / dev_pid / token / token 过期时刻，
        //                       后两个是派生缓存、刻意不进包）+ Deepgram 3 键（Key / 模型 / 语言）
        // 2026-11-22 起 131 → 132：新增自造词组开关 1 键（换机保留开关）
        // 2026-12-04 起 132 → 133：新增 9 键全拼布局开关 1 键（t9_quanpin，换机保留）
        // 2026-12-04 起 133 → 136：新增本地离线语音模型 3 键（模型 ID / 线程数 / 语种提示）
        // 2026-12-05 起 136 → 137：新增底栏高度 1 键（bottom_height_dp）
        // 2026-12-06 起 137 → 138：新增 9 键拼音左右符号 1 键（t9_side_symbols）
        // 2026-12-07 起 138 → 140：新增面板下沉置底（ignore_system_insets）、符号面板均分（symbol_grid_even）
        // 2026-12-07 起 140 → 141：新增增高鞋垫 1 键（bottom_inset_dp）
        // 2026-12-09 起 141 → 145：新增工具栏 4 个显隐开关（方向 / 全选 / 收起 / 说话）
        // 2026-12-14 起 145 → 146：新增硬件键盘接管 1 键（hardware_keyboard，换机保留）
        // 2026-12-17 起 146 → 147：移除工具栏说话开关 1 键（说话改随语音总开关）、
        //                       新增复制 / 粘贴 2 个显隐开关
        // 2026-12-21 起 147 → 145：全选 / 复制 / 粘贴迁入方向面板，移除对应 3 个开关，
        //                       新增工具栏「图库」显隐开关（toolbar_gallery_enabled）
        // 2026-12-21 起 145 → 146：新增底栏右移 1 键（bottom_shift_dp）
        // 2026-12-25 起 146 → 148：新增 9 键侧边布局行数（t9_side_rows）与成对符号光标位置（paired_symbol_cursor_inside）
        // 2026-12-25 起 148 → 149：新增 9 键侧边右上角副符号（t9_side_sub_symbols）
        // 2026-12-25 起 149 → 151：新增 9 键左右列宽（t9_left_col_dp / t9_right_col_dp）
        assertEquals("提取到的键常量应是 151 个（改键数请同步本断言）", 151, keyConstants.size)

        val export = bodyOf("exportForBackup")
        val import = bodyOf("importFromBackup")

        val liveKeys = keyConstants.keys - retiredKeys - excludedFromBackup
        val missingExport = liveKeys.filterNot { export.contains(it) }
        val missingImport = liveKeys.filterNot { import.contains(it) }

        assertTrue("这些键没进导出白名单：$missingExport", missingExport.isEmpty())
        assertTrue("这些键没进导入白名单：$missingImport", missingImport.isEmpty())
        // 说话键改随语音总开关（voiceInputEnabled）显隐，旧的独立开关不得残留为死键
        assertTrue("toolbarSpeakEnabled 已移除，不得再残留", "toolbarSpeakEnabled" !in source)
        assertTrue("KEY_TOOLBAR_SPEAK 已移除，不得再残留", "KEY_TOOLBAR_SPEAK" !in source)
        assertTrue("toolbarSelectAllEnabled 已移除，不得再残留", "toolbarSelectAllEnabled" !in source)
        assertTrue("toolbarCopyEnabled 已移除，不得再残留", "toolbarCopyEnabled" !in source)
        assertTrue("toolbarPasteEnabled 已移除，不得再残留", "toolbarPasteEnabled" !in source)
    }

    @Test
    fun `键名常量不重复（同名键会让两个配置互相覆盖）`() {
        val names = keyConstants.values
        assertTrue("存在重复键名：${names.groupingBy { it }.eachCount().filter { it.value > 1 }}", names.size == names.toSet().size)
    }

    @Test
    fun `类型键与取值工具必须配对`() {
        // 只核对「键名是否出现」会漏掉这类错误：把 KEY_PORT 写成 asString(v) 照样绿，
        // 但导入后这项设置会静默丢失（类型不符 → 计入忽略）。压缩空白以容忍换行写法。
        val import = bodyOf("importFromBackup").replace(Regex("\\s+"), " ")
        // 下表全部「普通」键（数量见 :61 的 32 个常量：30 个现有键 + skin_light/skin_dark，其中 1 个退役）
        // → 期望的取值工具（`KEY_FAVORITE_SYMBOLS` 走归一分支，单列在下面）。
        // 只钉少数几对时，剩下的键把 Int 写成 asString 这类错误不会被发现（导入时类型不符 = 静默丢失）
        val pairs = mapOf(
            "KEY_HOST" to "asString(v)",
            "KEY_PORT" to "asInt(v)",
            "KEY_LOCK_SERVER" to "asBool(v)",
            "KEY_LANGUAGE" to "asString(v)",
            "KEY_PROMPT" to "asString(v)",
            "KEY_STRIP_PUNC" to "asBool(v)",
            "KEY_COMPOSING" to "asBool(v)",
            "KEY_SHUANGPIN" to "asBool(v)",
            "KEY_T9_QUANPIN" to "asBool(v)",
            "KEY_T9_SIDE_ROWS" to "asInt(v)",
            "KEY_PAIRED_SYMBOL_CURSOR_INSIDE" to "asBool(v)",
            "KEY_SHUANGPIN_SCHEME" to "asInt(v)",
            "KEY_KB_ENGLISH" to "asBool(v)",
            "KEY_AUTO_SHOW_KB" to "asBool(v)",
            "KEY_HARDWARE_KB" to "asBool(v)",
            "KEY_DEFAULT_MODE" to "asInt(v)",
            "KEY_PREDICT_ENABLED" to "asBool(v)",
            "KEY_CANDIDATE_ROWS" to "asInt(v)",
            "KEY_SHOW_KEY_HINT" to "asBool(v)",
            "KEY_SHOW_QUANPIN" to "asBool(v)",
            "KEY_NUMBER_ROW_ENABLED" to "asBool(v)",
            "KEY_IGNORE_SYSTEM_INSETS" to "asBool(v)",
            "KEY_SYMBOL_GRID_EVEN" to "asBool(v)",
            "KEY_TOOLBAR_DIRECTION" to "asBool(v)",
            "KEY_TOOLBAR_GALLERY" to "asBool(v)",
            "KEY_TOOLBAR_HIDE" to "asBool(v)",
            "KEY_USER_LEARNING" to "asBool(v)",
            "KEY_USER_PHRASE_ENABLED" to "asBool(v)",
            "KEY_RARE_TIER2" to "asBool(v)",
            "KEY_RARE_TIER3" to "asBool(v)",
            "KEY_USE_TRADITIONAL" to "asBool(v)",
            "KEY_FUZZY_PINYIN" to "asInt(v)",
            "KEY_VOICE_INPUT" to "asBool(v)",
            // 语音识别后端（caps / xf / oai）是字符串，未知取值由 setter 归一回 caps
            "KEY_VOICE_BACKEND" to "asString(v)",
            // OpenAI 兼容转写：地址与模型名是普通字符串（setter 做 trim / 默认回落）
            "KEY_OAI_BASE_URL" to "asString(v)",
            "KEY_OAI_MODEL" to "asString(v)",
            "KEY_TRANSLATE_ENABLED" to "asBool(v)",
            "KEY_TRANSLATE_PROVIDER" to "asString(v)",
            "KEY_TRANSLATE_TARGET" to "asString(v)",
            // 「哪些算原文」12 键：范围模式是字符串（走 of() 归一），字节上限是整数（走 coerceIn 钳位）
            "KEY_TRANSLATE_SCOPE_ALIYUN" to "asString(v)",
            "KEY_TRANSLATE_MAX_BYTES_ALIYUN" to "asInt(v)",
            "KEY_TRANSLATE_SCOPE_AZURE" to "asString(v)",
            "KEY_TRANSLATE_MAX_BYTES_AZURE" to "asInt(v)",
            "KEY_TRANSLATE_SCOPE_BAIDU" to "asString(v)",
            "KEY_TRANSLATE_MAX_BYTES_BAIDU" to "asInt(v)",
            "KEY_TRANSLATE_SCOPE_BAIDU_LLM" to "asString(v)",
            "KEY_TRANSLATE_MAX_BYTES_BAIDU_LLM" to "asInt(v)",
            "KEY_TRANSLATE_SCOPE_DEEPL" to "asString(v)",
            "KEY_TRANSLATE_MAX_BYTES_DEEPL" to "asInt(v)",
            "KEY_TRANSLATE_SCOPE_OPENAI" to "asString(v)",
            "KEY_TRANSLATE_MAX_BYTES_OPENAI" to "asInt(v)",
            "KEY_AZURE_API_KEY" to "asString(v)",
            "KEY_AZURE_REGION" to "asString(v)",
            "KEY_BAIDU_APP_ID" to "asString(v)",
            "KEY_BAIDU_SECRET_KEY" to "asString(v)",
            "KEY_ALIYUN_ACCESS_KEY_ID" to "asString(v)",
            "KEY_ALIYUN_ACCESS_KEY_SECRET" to "asString(v)",
            "KEY_DEEPL_API_KEY" to "asString(v)",
            "KEY_BAIDU_LLM_APP_ID" to "asString(v)",
            "KEY_BAIDU_LLM_API_KEY" to "asString(v)",
            "KEY_OPENAI_NAME" to "asString(v)",
            "KEY_OPENAI_BASE_URL" to "asString(v)",
            "KEY_OPENAI_API_KEY" to "asString(v)",
            "KEY_OPENAI_MODEL" to "asString(v)",
            "KEY_OPENAI_CHAT_PATH" to "asString(v)",
            "KEY_OPENAI_MODELS_PATH" to "asString(v)",
            "KEY_OPENAI_TARGET_LANGUAGE" to "asString(v)",
            "KEY_OPENAI_SYSTEM_PROMPT" to "asString(v)",
            "KEY_OPENAI_USER_PROMPT" to "asString(v)",
            "KEY_OPENAI_TEMPERATURE" to "asString(v)",
            "KEY_OPENAI_TOP_P" to "asString(v)",
            "KEY_OPENAI_MAX_TOKENS" to "asString(v)",
            "KEY_OPENAI_EXTRA_HEADERS" to "asString(v)",
            "KEY_OPENAI_EXTRA_JSON" to "asString(v)",
            "KEY_OPENAI_RESPONSE_PATH" to "asString(v)",
            "KEY_OPENAI_TIMEOUT_SEC" to "asInt(v)",
            "KEY_OPENAI_MODELS_CACHE" to "asString(v)",
            "KEY_KEY_CORNER_DP" to "asFloat(v)",
            "KEY_KEY_GAP_DP" to "asFloat(v)",
            "KEY_CANDIDATE_SPACING_DP" to "asFloat(v)",
            "KEY_CANDIDATE_TEXT_SP" to "asFloat(v)",
            // 拼音字号（0 = 自动）/ 拼音行间隔：外观页滑杆，两个浮点
            "KEY_PINYIN_TEXT_SP" to "asFloat(v)",
            "KEY_PINYIN_LINE_GAP_DP" to "asFloat(v)",
            "KEY_KEY_TRANSPARENCY_PERCENT" to "asInt(v)",
            "KEY_SKIN_LIGHT" to "asString(v)",
            "KEY_SKIN_DARK" to "asString(v)",
            "KEY_THEME_MODE" to "asInt(v)",
            "KEY_SYMBOL_ORDER" to "asString(v)",
            "KEY_THEME_LIGHT_AT" to "asInt(v)",
            "KEY_THEME_DARK_AT" to "asInt(v)",
            "KEY_UPDATE_LAST_CHECK_AT" to "asLong(v)",
            // 敲击音效反馈 6 键（2026-10-05）：三个布尔 / 两个整型 + 一个分组映射串
            "KEY_TAP_SOUND_ENABLED" to "asBool(v)",
            "KEY_TAP_SOUND_VOLUME" to "asInt(v)",
            "KEY_TAP_SOUND_ON_SILENT" to "asBool(v)",
            "KEY_TAP_SOUND_MAP" to "asString(v)",
            "KEY_TAP_VIBRATE_ENABLED" to "asBool(v)",
            "KEY_TAP_VIBRATE_STRENGTH" to "asInt(v)",
            // 键高 / 26 键大写 / 图库四键：这六项此前从未进过本表（BUG.md L-1148 的键集合断言
            // 一落地就报出来）；取值工具逐一核对过类型，与各自 setter 的语义一致。
            "KEY_KEY_HEIGHT_DP" to "asFloat(v)",
            "KEY_BOTTOM_HEIGHT_DP" to "asFloat(v)",
            "KEY_BOTTOM_INSET_DP" to "asFloat(v)",
            "KEY_BOTTOM_SHIFT_DP" to "asFloat(v)",
            "KEY_KEY_LETTER_UPPERCASE" to "asBool(v)",
            // 数字行开关（26 键区第一行字母之上那排 1234567890，默认关）
            "KEY_NUMBER_ROW_ENABLED" to "asBool(v)",
            "KEY_IGNORE_SYSTEM_INSETS" to "asBool(v)",
            "KEY_SYMBOL_GRID_EVEN" to "asBool(v)",
            "KEY_TOOLBAR_DIRECTION" to "asBool(v)",
            "KEY_TOOLBAR_GALLERY" to "asBool(v)",
            "KEY_TOOLBAR_HIDE" to "asBool(v)",
            // KEY_NUMBER_ROW_LABELS 走归一分支，与 KEY_FAVORITE_SYMBOLS 同款单列在下面，
            //   不进本表（本表的判据是 `-> asXxx(v)` 形态）
            // 大写仅一次 / 长按小写转大写：外观页两个开关
            "KEY_CAPS_ONE_SHOT" to "asBool(v)",
            "KEY_LONGPRESS_LOWER_UPPERCASE" to "asBool(v)",
            "KEY_GALLERY_TREE_URI" to "asString(v)",
            "KEY_CLIP_EXPORT_TREE_URI" to "asString(v)",
            "KEY_GALLERY_AUTO_RETURN" to "asBool(v)",
            "KEY_GALLERY_COLUMNS" to "asInt(v)",
            "KEY_GALLERY_CELL_HEIGHT_DP" to "asInt(v)",
            // 2026-10-16：符号分组禁用（串）/ 底栏标点输出四键（串）
            "KEY_SYMBOL_DISABLED_GROUPS" to "asString(v)",
            "KEY_PUNCT_COMMA_CN" to "asString(v)",
            "KEY_PUNCT_COMMA_EN" to "asString(v)",
            "KEY_PUNCT_PERIOD_CN" to "asString(v)",
            "KEY_PUNCT_PERIOD_EN" to "asString(v)",
            // 悬浮键盘 4 键（2026-10-23）：总开关是布尔，绑定列表与两份几何是字符串
            "KEY_FLOATING_ENABLED" to "asBool(v)",
            "KEY_FLOATING_APPS" to "asString(v)",
            "KEY_FLOATING_GEOMETRY_PORTRAIT" to "asString(v)",
            "KEY_FLOATING_GEOMETRY_LANDSCAPE" to "asString(v)",
            // 阿里云百炼 2 个普通键（2026-11-01）：WS 地址与模型名（Key 走凭据口径，单列在下面）
            "KEY_ALI_WS_URL" to "asString(v)",
            "KEY_ALI_MODEL" to "asString(v)",
            // 腾讯云 1 个普通键（引擎型号）+ Azure 2 个普通键（Base URL / 语言码），2026-11-02
            "KEY_TENCENT_ENGINE" to "asString(v)",
            "KEY_AZURE_BASE_URL" to "asString(v)",
            "KEY_AZURE_LANGUAGE" to "asString(v)",
            // 百度 1 个普通键（dev_pid 是整数枚举）+ Deepgram 2 个普通键（模型 / 语言），2026-11-02
            "KEY_BAIDU_DEV_PID" to "asInt(v)",
            "KEY_DEEPGRAM_MODEL" to "asString(v)",
            "KEY_DEEPGRAM_LANGUAGE" to "asString(v)",
            "KEY_LOCAL_ASR_MODEL" to "asString(v)",
            "KEY_LOCAL_ASR_THREADS" to "asInt(v)",
            "KEY_LOCAL_ASR_LANG" to "asString(v)",
        )
        for ((key, tool) in pairs) {
            assertTrue(
                "$key 的取值工具不是 $tool（写错会让这项设置导入后静默丢失）",
                import.contains("$key -> $tool"),
            )
        }
        // 收藏符号走「归一 + 限长」分支，形态不是 `-> asXxx(v)`，单独钉住
        assertTrue("KEY_FAVORITE_SYMBOLS 分支丢失", import.contains("KEY_FAVORITE_SYMBOLS ->"))
        assertTrue(
            "KEY_FAVORITE_SYMBOLS 未做归一（会绕过长度上限，导致主线程解析超大 JSON）",
            import.contains("FavoriteSymbols.serialize(FavoriteSymbols.parse("),
        )
        // 数字行按钮文本同款归一分支
        assertTrue("KEY_NUMBER_ROW_LABELS 分支丢失", import.contains("KEY_NUMBER_ROW_LABELS ->"))
        assertTrue(
            "KEY_NUMBER_ROW_LABELS 未做归一（脏 JSON 会绕过长度上限）",
            import.contains("NumberRowLabels.serialize(NumberRowLabels.parse("),
        )
        // 9 键拼音左右符号同款归一分支
        assertTrue("KEY_T9_SIDE_SYMBOLS 分支丢失", import.contains("KEY_T9_SIDE_SYMBOLS ->"))
        assertTrue(
            "KEY_T9_SIDE_SYMBOLS 未做归一（脏 JSON 会绕过长度上限）",
            import.contains("T9SideSymbols.serialize(T9SideSymbols.parse("),
        )
        assertTrue("KEY_T9_SIDE_SUB_SYMBOLS 分支丢失", import.contains("KEY_T9_SIDE_SUB_SYMBOLS ->"))
        assertTrue(
            "KEY_T9_SIDE_SUB_SYMBOLS 未做归一（脏 JSON 会绕过长度上限）",
            import.contains("T9SideSymbols.serializeSub(T9SideSymbols.parseSub("),
        )
        // 键集合必须覆盖导入侧：新增键时漏补这张表、或把类型写错，此前不会有任何断言报出来
        // （BUG.md L-1148）。例外只有三类 —— 退役键、单独钉住的收藏与数字行文本、凭据
        // （凭据不进备份，只在导入侧兼容旧包）。
        val importKeys = Regex("""(KEY_\w+)\s*->\s*as""").findAll(import).map { it.groupValues[1] }.toSet()
        val credentialKeys = setOf(
            "KEY_AZURE_API_KEY", "KEY_BAIDU_APP_ID", "KEY_BAIDU_SECRET_KEY",
            "KEY_ALIYUN_ACCESS_KEY_ID", "KEY_ALIYUN_ACCESS_KEY_SECRET", "KEY_DEEPL_API_KEY",
            "KEY_BAIDU_LLM_APP_ID", "KEY_BAIDU_LLM_API_KEY", "KEY_OPENAI_API_KEY",
            // 讯飞听写三件凭据（同一套 CredentialCrypto）
            "KEY_XF_APP_ID", "KEY_XF_API_KEY", "KEY_XF_API_SECRET",
            // OpenAI 兼容转写的 API Key（同一套 CredentialCrypto）
            "KEY_OAI_API_KEY",
            // 阿里云百炼转写的 API Key（同一套 CredentialCrypto）
            "KEY_ALI_API_KEY",
            // 腾讯云一句话识别的两件凭据（同一套 CredentialCrypto）
            "KEY_TENCENT_SECRET_ID", "KEY_TENCENT_SECRET_KEY",
            // Azure 短音频识别的订阅密钥（同一套 CredentialCrypto）
            "KEY_AZURE_ASR_API_KEY",
            // 百度短语音识别的两件凭据（同一套 CredentialCrypto）
            "KEY_BAIDU_ASR_API_KEY", "KEY_BAIDU_ASR_SECRET_KEY",
            // Deepgram 的 API Key（同一套 CredentialCrypto）
            "KEY_DEEPGRAM_API_KEY",
        )
        val allowed = pairs.keys + "KEY_FAVORITE_SYMBOLS" + "KEY_NUMBER_ROW_LABELS" +
            "KEY_T9_SIDE_SYMBOLS" + "KEY_T9_SIDE_SUB_SYMBOLS" +
            "KEY_T9_LEFT_COL_DP" + "KEY_T9_RIGHT_COL_DP" + retiredKeys + credentialKeys
        assertEquals(
            "导入分支里有键没进配对表（新增键要在 pairs 里声明取值工具）",
            emptySet<String>(),
            importKeys - allowed,
        )
    }

    /**
     * 提取属性定义块：`var 名字:` 起，到下一个同级属性/函数/注释块为止。
     *
     * 归一调用都写在属性的 getter/setter 里，用块内包含来判断「这个键有归一」比全局搜字符串可靠
     * （全局搜会因别处的同类调用而误判为有守卫）。
     */
    private fun propertyBlock(propName: String): String {
        val start = source.indexOf("var $propName:")
        assertTrue("源码里没找到属性 $propName", start > 0)
        val tail = source.substring(start + 1)
        val cuts = listOf("\n    var ", "\n    val ", "\n    internal fun ", "\n    private fun ", "\n    /**")
            .map { tail.indexOf(it) }
            .filter { it > 0 }
        return tail.substring(0, cuts.minOrNull() ?: tail.length)
    }

    @Test
    fun `取值可能有越界的键必须在读写路径上有归一`() {
        // 导入的是一份外部文件，可以被手工构造。下面这些键一旦放进越界值就会进运行期，
        // 最坏是主线程崩溃（wsUrl 会被直接送进 OkHttp，非法端口/主机头会让 HttpUrl 抛异常）。
        // 归一分散在 setter（写入即规范化）或 getter（读出来一定合法）—— 两种都算守住，
        // 本测试只钉「这个键的块里存在归一调用」，避免今后有人把钳位当成冗余删掉。
        val guards = listOf(
            Triple("host", "normalizeHost", "越界 host 会让 wsUrl 进 OkHttp 时抛异常"),
            Triple("port", "in 1..65535", "越界端口同样会让 HttpUrl 抛异常"),
            Triple("defaultKeyboardMode", "coerceIn", "未知模式编号会落到无效键盘模式"),
            Triple("shuangpinScheme", "ShuangpinScheme.of", "未知方案编号会取不到键位表"),
            Triple("keyCornerDp", "KeyAppearance.clampCornerDp", "越界圆角会进绘制流程"),
            Triple("keyGapDp", "KeyAppearance.clampGapDp", "越界间隙会进绘制流程"),
            Triple("keyTransparencyPercent", "KeyTransparency.clampPercent", "越界透明度会算出非法 alpha"),
            Triple("candidateTextSp", "CandidateText.clampSp", "越界字号会把候选栏撑满整屏或缩到点不中"),
            Triple("skinLightId", "KeyboardSkins.byId", "未知皮肤 id 会取不到色板"),
            Triple("skinDarkId", "KeyboardSkins.byId", "未知皮肤 id 会取不到色板"),
            Triple("fuzzyPinyinMask", "FuzzyPinyin.clampMask", "越界掩码会派生出未定义的模糊音组"),
            Triple("candidateRows", "coerceIn", "越界行数会让候选栏高度算不出合法档位"),
            Triple("symbolGroupOrder", "SymbolOrder.serialize", "脏顺序串会缺分组"),
            Triple("themeMode", "MODE_SYSTEM..", "未知模式编号会落到无效主题"),
            Triple("themeLightAtMinutes", "floorMod", "负值/超 24h 会显示成 -1:-30 这类非法时刻"),
            Triple("themeDarkAtMinutes", "floorMod", "同上"),
            Triple("translateProvider", "TranslationProviderId.of", "未知 id 会取不到 Provider 实现"),
            Triple("translateTarget", "TranslationLanguage.of", "未知语言码会被服务端直接拒（400 / 58001）"),
            Triple("tapSoundVolume", "TapSound.clampVolume", "越界音量会算出非法播放增益"),
            Triple("tapSoundMap", "TapSound.parseMap", "越界音效索引会让数组访问直接崩"),
            Triple("tapVibrateStrength", "TapSound.clampVibrationTier", "未知档位会让震动规格取不到值"),
            Triple("galleryColumns", "coerceIn", "越界张数会让每行格子宽度算出非法值"),
            Triple("galleryCellHeightDp", "coerceIn", "越界行高会把面板撑破或缩成点不中"),
        )
        for ((prop, marker, why) in guards) {
            assertTrue("$prop 的归一（$marker）不见了：$why", propertyBlock(prop).contains(marker))
        }
    }

    /**
     * 钳位不只是「有」，区间必须等于定义域（BUG.md L-1147）。
     *
     * 上一条只断言「实现里出现了钳位调用」—— 把上界从 3 改成 30 同样绿，而钳错界正是会出事的那种改法
     * （脏备份的越界值照样进运行期）。这里改成行为判据：喂进远超定义域的值，回读必须落在定义域常量上；
     * 期望值一律从常量读，不写死数字 —— 改定义域时两条一起动，改钳位区间而没动定义域才红。
     */
    @Test
    fun `钳位区间必须等于定义域常量`() {
        assertEquals(KeyAppearance.MIN_CORNER_DP, KeyAppearance.clampCornerDp(-1_000f), 0.001f)
        assertEquals(KeyAppearance.MAX_CORNER_DP, KeyAppearance.clampCornerDp(1_000f), 0.001f)
        assertEquals(KeyAppearance.MIN_GAP_DP, KeyAppearance.clampGapDp(-1_000f), 0.001f)
        assertEquals(KeyAppearance.MAX_GAP_DP, KeyAppearance.clampGapDp(1_000f), 0.001f)
        assertEquals(KeyAppearance.MIN_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(-1_000f), 0.001f)
        assertEquals(KeyAppearance.MAX_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(1_000f), 0.001f)
        assertEquals(KeyAppearance.MIN_BOTTOM_HEIGHT_DP, KeyAppearance.clampBottomHeightDp(-1_000f), 0.001f)
        assertEquals(KeyAppearance.MAX_BOTTOM_HEIGHT_DP, KeyAppearance.clampBottomHeightDp(1_000f), 0.001f)
        assertEquals(KeyAppearance.MIN_BOTTOM_INSET_DP, KeyAppearance.clampBottomInsetDp(-1_000f), 0.001f)
        assertEquals(KeyAppearance.MAX_BOTTOM_INSET_DP, KeyAppearance.clampBottomInsetDp(1_000f), 0.001f)
        assertEquals(KeyAppearance.MIN_BOTTOM_SHIFT_DP, KeyAppearance.clampBottomShiftDp(-1_000f), 0.001f)
        assertEquals(KeyAppearance.MAX_BOTTOM_SHIFT_DP, KeyAppearance.clampBottomShiftDp(1_000f), 0.001f)
        assertEquals(KeyTransparency.MIN_PERCENT, KeyTransparency.clampPercent(-500))
        assertEquals(KeyTransparency.MAX_PERCENT, KeyTransparency.clampPercent(500))
        assertEquals(CandidateText.MIN_SP, CandidateText.clampSp(0f), 0.001f)
        assertEquals(CandidateText.MAX_SP, CandidateText.clampSp(1_000f), 0.001f)
        assertEquals(TapSound.VOLUME_MIN, TapSound.clampVolume(-500))
        assertEquals(TapSound.VOLUME_MAX, TapSound.clampVolume(500))
        // 掩码是位集合，区间即「只留已定义的位」：全 1 与带高位脏值的输入都必须归到 MASK_ALL
        assertEquals(FuzzyPinyin.MASK_ALL, FuzzyPinyin.clampMask(-1))
        assertEquals(FuzzyPinyin.MASK_ALL, FuzzyPinyin.clampMask(FuzzyPinyin.MASK_ALL or (1 shl 20)))
    }

    @Test
    fun `非平凡默认值的键导出前必须问「用户改过没有」`() {
        // 下面这些键的 getter 在缺键时回落的不是平凡默认（音量 50 / 六组统一用 kbd_10 / 中档 /
        // 皮肤 / 主题 / 符号分组顺序）：无条件导出会把「当时的默认」固化成显式值，将来调默认值
        // 这批人（恰恰是从没改过的那批）永远拿不到。两个开关的默认是 false，导出与否等价，故不在其列。
        val export = bodyOf("exportForBackup")
        for (key in listOf(
            "KEY_TAP_SOUND_VOLUME", "KEY_TAP_SOUND_MAP", "KEY_TAP_VIBRATE_STRENGTH",
            "KEY_SKIN_LIGHT", "KEY_SKIN_DARK", "KEY_THEME_MODE",
            // 2026-10-24（L-1481）：缺键时 getter 回落空串，而无条件导出会让导入侧把空串喂给
            // setter ⇒ 归一成 13 组默认顺序，等于把当时的默认固化成用户值（包还不幂等）。
            // 守卫内还要按**值**判 `SymbolOrder.isDefault`：点过「恢复默认顺序」的落盘值就是整串默认
            "KEY_SYMBOL_ORDER",
        )) {
            // 判据是「守卫**罩住**这次写入」，不是「文本里出现过 if (…)」—— 后者在「空守卫体 +
            // 另起一行无条件写入」下仍然成立。换成 `sp.all` 快照写法（putIfSetXxx）同样算数。
            assertTrue(
                "$key 的导出没有守卫（缺键时会把当时的默认值写进备份）",
                Regex("""if \(sp\.contains\($key\)\)[\s\S]{0,160}?put\($key""")
                    .containsMatchIn(export) ||
                    Regex("""putIfSet\w+\($key""").containsMatchIn(export),
            )
        }
        // 顺序串的守卫里必须再按**值**判一次：只判 `contains` 会把「恢复默认顺序」的落盘结果
        // （整串默认，键在）当成用户值带走 —— 实测过的同一缺陷另一个入口（L-1481 复核）。
        val start = export.indexOf("if (sp.contains(KEY_SYMBOL_ORDER))")
        assertTrue("导出的顺序串守卫不见了", start > 0)
        val guard = export.substring(start, (start + 200).coerceAtMost(export.length))
        assertTrue(
            "顺序串的导出守卫只判了 contains：点过「恢复默认顺序」的用户仍会把整串默认带走",
            guard.contains("SymbolOrder.isDefault("),
        )
    }

    /**
     * 导入侧必须把「默认顺序」认成「未设置」而不是走 setter（2026-10-24，L-1481）。
     *
     * 缺键时导出侧写的是空串（旧包恒如此），而 `symbolGroupOrder` 的 setter 契约是「写入即归一为
     * 完整序列串」⇒ 空串一过 setter 就被物化成 13 组默认顺序：同一包再导出内容已变（哈希核对
     * 备份失效），将来调整默认顺序时这批用户也被钉在旧顺序上。整串默认（排序页「恢复默认顺序」
     * 的落盘结果 / 旧版导入造出的状态）同理，判据是 `SymbolOrder.isDefault` 而不是判空白。
     * 行为判据要 SharedPreferences，JVM 单测里不存在（同 [CredentialStorageTest] 的口径）
     * ⇒ 按源码形态钉。
     */
    @Test
    fun `导入空顺序串必须按未设置还原`() {
        val import = bodyOf("importFromBackup")
        val start = import.indexOf("KEY_SYMBOL_ORDER ->")
        assertTrue("导入侧缺 KEY_SYMBOL_ORDER 分支", start > 0)
        val branch = import.substring(start, (start + 400).coerceAtMost(import.length))
        assertTrue(
            "空顺序串未按「未设置」还原（`remove(KEY_SYMBOL_ORDER)` 不见了）—— setter 会把默认顺序物化",
            branch.contains("remove(KEY_SYMBOL_ORDER)"),
        )
        assertTrue(
            "判据必须是 `SymbolOrder.isDefault`：只判空白会漏掉旧包 / 「恢复默认顺序」的整串默认",
            branch.contains("SymbolOrder.isDefault("),
        )
        assertTrue("非空顺序串的赋值丢了（用户排过的顺序会导入不到）", branch.contains("symbolGroupOrder = raw"))
    }

    @Test
    fun `导出与导入两侧都必须覆盖全部键`() {
        // 比逐项类型更强的兜底：新增一个键时，只加进导出、或只加进导入，都会在这里被抓住
        val export = bodyOf("exportForBackup")
        val import = bodyOf("importFromBackup")
        val exportKeys = Regex("KEY_[A-Z0-9_]+").findAll(export).map { it.value }.toSet()
        val importKeys = Regex("KEY_[A-Z0-9_]+").findAll(import).map { it.value }.toSet()
        val liveKeys = keyConstants.keys - retiredKeys - excludedFromBackup

        assertEquals(
            "导出侧漏掉的键：${liveKeys - exportKeys}",
            emptySet<String>(),
            liveKeys - exportKeys,
        )
        assertEquals(
            "导入侧漏掉的键：${liveKeys - importKeys}",
            emptySet<String>(),
            liveKeys - importKeys,
        )
    }

    /**
     * 退役键的方向守卫：**导出侧不得再出现它**（新版本不再写这个键），**导入侧必须保留兼容分支**
     * （否则「新机器导入旧版备份」会丢掉用户选过的皮肤，静默落回出厂默认）。
     *
     * 上面那条「liveKeys ⊆ 白名单」抓不到这两个方向：把退役键加回导出、或删掉导入兼容分支，
     * 它都不会变红。
     */
    @Test
    fun `退役键只在导入侧作为兼容分支出现`() {
        val export = bodyOf("exportForBackup")
        val import = bodyOf("importFromBackup")
        for (key in retiredKeys) {
            assertTrue("$key 已退役，不得再写进导出", !export.contains(key))
            assertTrue("$key 的导入兼容分支不见了（旧版备份会丢皮肤）", import.contains(key))
        }
    }

    @Test
    fun `剪贴板白名单只认容量键：总开关是产品不变量，不进备份`() {
        // 走共用装载器（剥注释）：直接 readText 时，注释里写一句含某个键名的说明就能满足正向钉，
        // 也能把「总开关不得进白名单」这条负向钉判红（BUG.md L-1149）
        val text = TestSources.codeSource("ClipboardPrefs.kt")
        // ⚠ 只看 importFromBackup 的**函数体**：`substringAfter("importFromBackup")` 会一路吃到
        // companion object，而那里仍有 `private const val KEY_ENABLED`（声明，不是白名单）⇒
        // 用它判「导入白名单里没有 KEY_ENABLED」永远为假（2026-10-03 实测）。
        val importBody = TestSources.blockAfter(text, "internal fun importFromBackup")
        for (key in listOf("KEY_ENABLED", "KEY_MAX_ITEMS")) {
            assertTrue("$key 未在 ClipboardPrefs 中声明", text.contains("private const val $key"))
        }
        // 容量键是用户偏好，必须往返都进白名单
        assertTrue("KEY_MAX_ITEMS 未进导出白名单", text.contains("out[KEY_MAX_ITEMS] = it"))
        assertTrue(
            "KEY_MAX_ITEMS 未进导入白名单",
            importBody.contains("KEY_MAX_ITEMS"),
        )
        // ⚠ 总开关**必须不在**往返里（2026-10-03 修复 L-751）：它是产品不变量（设置页每次进页面都
        // 强制 true），而导入侧曾无条件写回 ⇒ 「覆盖还原」一份带 false 的包会静默停止剪贴板采集，
        // 导入摘要与完成提示都不提它，且该状态会在包与本机之间自我传播。
        assertTrue(
            "KEY_ENABLED 不得进导出白名单（否则覆盖还原会静默停采集）",
            !text.contains("out[KEY_ENABLED] = it"),
        )
        assertTrue(
            "KEY_ENABLED 不得进导入白名单（旧包里的 false 也必须忽略）",
            !importBody.contains("KEY_ENABLED"),
        )
        // 与另一条运行态标记口径一致（reclassified 早已以同样理由剔除）
        assertTrue(
            "剪贴板的运行态标记应一致地都不进备份",
            !text.contains("out[KEY_RECLASSIFIED] = it"),
        )
    }

    /**
     * 旧「加更多生僻字」开关的迁移口径：**两档的回落必须一致**（旧 true = 两档全开）。
     *
     * 迁移读的是 `show_rare_chars`（[retiredKeys] 之一），只能靠源码对拍钉住：
     * `rare_tier2` 写了回落、`rare_tier3` 漏写时，原生升级（旧开关 true + 覆盖安装 + 不导入备份）
     * 只得到档 2 —— 三级字 2,923 个与含三级字的词条整体消失，而**导出**又把这个回落值写进备份并把
     * 旧键丢掉，于是「升级丢档 3 → 备份固化 → 换机永久丢」（2026-09-27 修，BUG.md L-41）。
     *
     * ⚠ 判据先剥 `//` 注释再匹配：`PrefsBackupCoverageTest` 的 `bodyOf` 曾因不剥注释而“看起来绿”
     * （BUG.md L-50），属性块里现在也有讲述这条迁移的注释，别让注释自己满足断言。
     */
    @Test
    fun `旧生僻字开关必须同时回落到两个档位`() {
        for (prop in listOf("rareTier2", "rareTier3")) {
            val code = propertyBlock(prop).lineSequence()
                .joinToString("\n") { it.substringBefore("//") }
            assertTrue(
                "$prop 的 getter 未回落旧键：`rare_tier*` 缺失时应读 KEY_SHOW_RARE_CHARS_LEGACY" +
                    "（否则原生升级只开档 2，三级字与含三级字的词条消失）",
                // 读侧收口后（BUG.md L-653）是 `else boolOr(…, false)`；两种形态都认，
                // 否则「把裸读换成收口助手」这种纯加固会把本条守卫打红
                code.contains("else sp.getBoolean(KEY_SHOW_RARE_CHARS_LEGACY, false)") ||
                    code.contains("else boolOr(KEY_SHOW_RARE_CHARS_LEGACY, false)"),
            )
        }
    }

    /**
     * 「哪些算原文」两项（2026-09-30）的**归一守卫**：它们按 Provider 存，是 `fun` 而非 `var`，
     * 上面那条 `取值可能有越界的键必须在读写路径上有归一` 的 `propertyBlock` 覆盖不到。
     *
     * 字节上限是 Int，导入的备份可以是任意数值：`0` 不钳位会让原文恒为空（翻译永远提示
     * 「没有可翻译的文字」），`Int.MAX_VALUE` 则绕过读取上限。范围模式走 `of()` 同理 ——
     * 未知 id 会取不到对应的取值分支。
     */
    @Test
    fun `原文范围与字节上限的读写两侧都必须归一`() {
        val scopeGuard = "TranslationScope.of("
        for ((marker, guard) in listOf(
            "fun translateScopeOf" to scopeGuard,
            "fun setTranslateScopeOf" to scopeGuard,
        )) {
            val start = source.indexOf(marker)
            assertTrue("源码里没找到 $marker", start > 0)
            val body = source.substring(start, (start + 400).coerceAtMost(source.length))
            assertTrue("$marker 缺少归一（$guard）—— 脏备份的越界值会进运行期", body.contains(guard))
        }
        // 字节上限两侧（2026-10-02 改判据，见 L-434）：下界不再是 `coerceIn` 而是「回落该家默认」——
        // 界面里「清空 / 0」的语义是恢复出厂默认，钳成 1 会让该家变成「每次只翻 1 字节」；
        // 上界仍是钳制。两侧都必须有，缺哪边都放脏值进运行期。
        for (marker in listOf("fun translateMaxBytesOf", "fun setTranslateMaxBytesOf")) {
            val start = source.indexOf(marker)
            assertTrue("源码里没找到 $marker", start > 0)
            val body = source.substring(start, (start + 600).coerceAtMost(source.length))
            assertTrue(
                "$marker 缺少下界归一（MIN_MAX_BYTES ⇒ 回落该家默认）",
                "TranslationText.MIN_MAX_BYTES" in body,
            )
            assertTrue(
                "$marker 缺少上界归一（coerceAtMost(MAX_MAX_BYTES)）—— 脏备份的越界值会进运行期",
                "coerceAtMost(TranslationText.MAX_MAX_BYTES)" in body,
            )
        }
    }

    /**
     * 高价值键的**键名不得改**（2026-10-09）。
     *
     * 键名就是用户数据的地址：把某个键的值改个写法（`"candidate_rows"` → 别的），等于「老用户那一项设置
     * 清零」，同时旧备份里的同项被当未知键丢掉。编译器不报错，本类的备份覆盖面守卫也看不见 —— 它只比
     * 常量名集合，常量与字符串一起改照样绿。
     *
     * 这张表是这些地址的登记册：确要改键，必须显式改本表**并**写一次性迁移（读旧键 → 写新键）。
     *
     * 取表口径：「用户调过一次就不希望丢」的设置 —— 键盘外观页一整套（六个滑杆 + 三个开关 + 两个下拉，
     * 2026-10-09 由设置页迁入，键名刻意一个没动，见提交 `2629fbb`）+ 图库格子高 + 主题定时的三个键；
     * `KEY_KEYBOARD_SKIN` 虽已退役，但旧用户的皮肤迁移仍读它，改名会让迁移读不到。
     */
    @Test
    fun 高价值键的名字不得改() {
        val golden = linkedMapOf(
            // 2026-10-09 迁入外观页的四个开关 / 下拉（迁入时键名保持不变，老用户设置不受影响）
            "KEY_CANDIDATE_ROWS" to "candidate_rows",
            "KEY_SHOW_KEY_HINT" to "show_key_hint",
            "KEY_SHOW_QUANPIN" to "show_quanpin",
            "KEY_KEY_LETTER_UPPERCASE" to "key_letter_uppercase",
            "KEY_NUMBER_ROW_ENABLED" to "number_row_enabled",
            "KEY_IGNORE_SYSTEM_INSETS" to "ignore_system_insets",
            "KEY_SYMBOL_GRID_EVEN" to "symbol_grid_even",
            "KEY_NUMBER_ROW_LABELS" to "number_row_labels",
            "KEY_T9_SIDE_SYMBOLS" to "t9_side_symbols",
            "KEY_T9_SIDE_SUB_SYMBOLS" to "t9_side_sub_symbols",
            "KEY_T9_SIDE_ROWS" to "t9_side_rows",
            "KEY_T9_LEFT_COL_DP" to "t9_left_col_dp",
            "KEY_T9_RIGHT_COL_DP" to "t9_right_col_dp",
            "KEY_PAIRED_SYMBOL_CURSOR_INSIDE" to "paired_symbol_cursor_inside",
            "KEY_CAPS_ONE_SHOT" to "caps_one_shot",
            "KEY_LONGPRESS_LOWER_UPPERCASE" to "longpress_lower_uppercase",
            // 外观页的滑杆
            "KEY_KEY_CORNER_DP" to "key_corner_dp",
            "KEY_KEY_GAP_DP" to "key_gap_dp",
            "KEY_KEY_HEIGHT_DP" to "key_height_dp",
            "KEY_BOTTOM_HEIGHT_DP" to "bottom_height_dp",
            "KEY_BOTTOM_SHIFT_DP" to "bottom_shift_dp",
            "KEY_CANDIDATE_SPACING_DP" to "candidate_spacing_dp",
            "KEY_CANDIDATE_TEXT_SP" to "candidate_text_sp",
            "KEY_PINYIN_TEXT_SP" to "pinyin_text_sp",
            "KEY_PINYIN_LINE_GAP_DP" to "pinyin_line_gap_dp",
            "KEY_KEY_TRANSPARENCY_PERCENT" to "key_transparency_percent",
            // 皮肤与主题
            "KEY_KEYBOARD_SKIN" to "keyboard_skin",
            "KEY_SKIN_LIGHT" to "skin_light",
            "KEY_SKIN_DARK" to "skin_dark",
            "KEY_THEME_MODE" to "theme_mode",
            "KEY_THEME_LIGHT_AT" to "theme_light_at",
            "KEY_THEME_DARK_AT" to "theme_dark_at",
            // 图库
            "KEY_GALLERY_CELL_HEIGHT_DP" to "gallery_cell_height_dp",
        )
        val wrong = golden.filter { (name, value) -> keyConstants[name] != value }
            .map { (name, value) -> "$name 期望 \"$value\"，实际 \"${keyConstants[name] ?: "（未定义）"}\"" }
        assertTrue(
            "这些键的名字变了 —— 等于老用户那项设置清零、旧备份里的同项被丢弃：\n    ${wrong.joinToString("\n    ")}\n" +
                "确要改键，请同时改本表并写「读旧键 → 写新键」的一次性迁移。",
            wrong.isEmpty(),
        )
    }
}
