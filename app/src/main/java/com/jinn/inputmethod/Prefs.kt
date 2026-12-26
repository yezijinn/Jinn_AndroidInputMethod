package com.jinn.inputmethod

import android.content.Context
import androidx.core.content.edit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 输入法默认启动模式（对齐 Prefs.defaultKeyboardMode 的取值）。
 */
object DefaultKeyboardMode {
    const val VOICE = 0
    const val PINYIN_CN = 1
    const val PINYIN_EN = 2
}

/**
 * 语音识别后端（见 [Prefs.voiceBackend]）。
 *
 *  - [CAPS]：自建 CapsWriter（家用 NAS，`ws://host:port`，长连接常驻）；
 *  - [XF]：讯飞在线听写（语音听写大模型 V2.0，一次会话一条连接）；
 *  - [OAI]：OpenAI 兼容转写（`POST {base}/audio/transcriptions`，本地缓冲后整段上传）；
 *  - [ALI]：阿里云百炼实时语音识别（`wss://…/api-ws/v1/inference`，双向流式，一次会话一条连接）；
 *  - [TENCENT]：腾讯云一句话识别（`POST asr.tencentcloudapi.com`，TC3 签名，本地缓冲后整段上传）；
 *  - [AZURE]：Azure AI Speech 短音频识别 REST（本地缓冲后整段上传）；
 *  - [BAIDU]：百度智能云短语音识别标准版（先取 access_token，再 POST JSON）；
 *  - [DEEPGRAM]：Deepgram Pre-recorded（单次 POST，裸 WAV + `Authorization: Token`）。
 *
 * 存的是字符串而不是布尔：将来再加后端时旧机器上的取值仍能解析（非法值一律回落 [CAPS]）。
 */
object VoiceBackend {
    const val CAPS = "caps"
    const val XF = "xf"
    const val OAI = "oai"
    const val ALI = "ali"
    const val TENCENT = "tencent"
    const val AZURE = "azure"
    const val BAIDU = "baidu"
    const val DEEPGRAM = "deepgram"
    const val LOCAL = "local"

    /** 出厂默认：自建服务端（在线后端要求用户自带凭据，不能默认开） */
    const val DEFAULT = CAPS

    /** 归一：除下列九个合法取值之外的一切（脏配置 / 手改 prefs / 更高版本）都落回 [CAPS] */
    fun of(raw: String?): String = when (raw) {
        XF -> XF
        OAI -> OAI
        ALI -> ALI
        TENCENT -> TENCENT
        AZURE -> AZURE
        BAIDU -> BAIDU
        DEEPGRAM -> DEEPGRAM
        LOCAL -> LOCAL
        else -> CAPS
    }

    /**
     * 是否**在线后端**（讯飞 / OpenAI 兼容 / 阿里百炼 / 腾讯云 / Azure / 百度 / Deepgram）。
     * 单次音频都有 60 秒级上限，到点必须自动收尾（见 `JinnIme.autoStopDelayMs`）；
     * 自建服务端与本地离线模型不走在线配额限流。
     */
    fun isOnline(raw: String?): Boolean {
        val v = of(raw)
        return v != CAPS && v != LOCAL
    }
}

/**
 * 备份里**单个字符串值**的长度上限（导入侧闸与写入侧闸共用同一来源，2026-10-02 修复 L-375）。
 *
 * 取 64 KB：它本是 `asString` 的既有阈值（对抗性防护 —— 外部包塞一个巨大字符串），此前
 * **只用在导入侧**，于是出现「自产的包不一定导得回来」：导出不设限 ⇒ 该键被自己的导入端拒收，
 * 而清单说「包含」、导入说「忽略 N 项」，两个数字互相矛盾。
 * 两侧共用同一常量后，改这个数字只需改一处，也不会再出现「一边放行、一边拒收」。
 */
internal const val MAX_BACKUP_STRING_CHARS = 64 * 1024

/**
 * 配置存储。只暴露真正需要用户改的项，其余走协议默认值。
 */
class Prefs(private val appContext: Context) {

    internal val context: Context get() = appContext.applicationContext

    private val sp = appContext.applicationContext
        .getSharedPreferences("jinn_inputmethod", Context.MODE_PRIVATE)

    /**
     * 读侧类型防御（收口，见 BUG.md L-638 / L-653）：`SharedPreferences` 对**类型不符**的键是
     * `(Integer) mMap.get(key)` 强转 ⇒ 抛 `ClassCastException`（**不是**返回默认值）。
     * 配置被手改 / 第三方克隆工具恢复 / `adb restore` 旧 prefs 时就会命中，而抛点在
     * 主线程点击回调里、未捕获即崩溃。
     *
     * **全部读点**都走这五个助手（2026-10-04，L-653）：L-638 只收了翻译相关的字符串 / 整型，
     * 凭据键、布尔总开关与更新检查时间戳仍是裸读 —— 「打开设置页就崩」比「点翻译才崩」更早暴露。
     * 备份导出 / 导入那几条走变量键、自带类型门（`as? Int` 等），不经这里。
     *
     * 写侧（`putInt` 等）类型由自己决定，不需要这层。
     */
    private fun intOr(key: String, def: Int): Int = runCatching { sp.getInt(key, def) }.getOrDefault(def)

    private fun strOr(key: String, def: String? = null): String? =
        runCatching { sp.getString(key, def) }.getOrNull() ?: def

    private fun boolOr(key: String, def: Boolean): Boolean =
        runCatching { sp.getBoolean(key, def) }.getOrDefault(def)

    private fun longOr(key: String, def: Long): Long =
        runCatching { sp.getLong(key, def) }.getOrDefault(def)

    private fun floatOr(key: String, def: Float): Float =
        runCatching { sp.getFloat(key, def) }.getOrDefault(def).takeIf { it.isFinite() } ?: def

    /**
     * 飞牛 NAS 的局域网地址。
     *
     * getter 做一次合法性兜底：存档里的非法值（旧版本写入、手动改 prefs）一律回落到默认地址。
     * 这是崩不崩的边界，[wsUrl] 会被直接送进 OkHttp，而 `HttpUrl` 对含空格或重复端口的
     * host 会抛 `IllegalArgumentException`，调用点又都在主线程（整个 IME 会崩）。
     * 校验放在配置层，保证交出去的 URL 一定是合法形式；语音链路本身不改。
     */
    var host: String
        get() = normalizeHost(strOr(KEY_HOST, DEFAULT_HOST).orEmpty()) ?: DEFAULT_HOST
        set(value) = sp.edit { putString(KEY_HOST, value.trim()) }

    /**
     * 服务端口，对齐 config_server.py 的 6016。
     * getter 钳到合法端口区间：越界端口同样会让 `HttpUrl` 抛异常。
     */
    var port: Int
        get() = intOr(KEY_PORT, DEFAULT_PORT).takeIf { it in 1..65535 } ?: DEFAULT_PORT
        // 写侧同样钳位（BUG.md L-1273）：读侧兜底只保证「生效值合法」，非法值仍会落在盘上 ——
        // 备份导出会把它带到另一台机器，排查时看到的偏好也与实际生效值不一致
        set(value) = sp.edit { putInt(KEY_PORT, value.coerceIn(1, 65535)) }

    /** 固定 NAS 地址与端口：勾选后设置页编辑框变灰不可编辑，防误触乱改（默认勾选） */
    var lockServer: Boolean
        get() = boolOr(KEY_LOCK_SERVER, true)
        set(value) = sp.edit { putBoolean(KEY_LOCK_SERVER, value) }

    /** 统一语言代码，取值见服务端 engines/language.py */
    var language: String
        get() = strOr(KEY_LANGUAGE, DEFAULT_LANGUAGE).orEmpty().ifBlank { DEFAULT_LANGUAGE }
        // 等于默认值就**删键**（2026-10-01，L-255）：否则「打开过一次设置页」就把当时的默认
        // 语言固化进 prefs，将来改默认语言对该用户无效（口径同 [defaulted]）
        set(value) = sp.edit {
            if (value == DEFAULT_LANGUAGE) remove(KEY_LANGUAGE) else putString(KEY_LANGUAGE, value)
        }

    /** 识别提示词，人名/地名/术语写在这里能提升准确率 */
    var prompt: String
        get() = strOr(KEY_PROMPT, "").orEmpty()
        set(value) = sp.edit { putString(KEY_PROMPT, value) }

    /** 去掉句尾逗号句号，对齐桌面端 trash_punc 的习惯 */
    var stripTrailingPunc: Boolean
        get() = boolOr(KEY_STRIP_PUNC, true)
        set(value) = sp.edit { putBoolean(KEY_STRIP_PUNC, value) }

    /**
     * 用预编辑（composing）文本实时回显。
     * 少数输入框对长预编辑串兼容不好，关掉后改为识别完成一次性提交。
     * 默认关闭：识别完成一次性提交更稳，避免长串兼容问题。
     */
    var useComposing: Boolean
        get() = boolOr(KEY_COMPOSING, false)
        set(value) = sp.edit { putBoolean(KEY_COMPOSING, value) }

    /**
     * 是否启用双拼。
     *
     * 2026-09-20 起由设置页「输入方案」下拉写（选全拼 = false / 选某套双拼 = true；
     * 按键面板的「全拼 / 双拼」按钮已移除）。老版本即用此键，故无需迁移。
     */
    var useShuangpin: Boolean
        get() = boolOr(KEY_SHUANGPIN, false)
        set(value) = sp.edit { putBoolean(KEY_SHUANGPIN, value) }

    /**
     * 选定的双拼方案，取值见 [ShuangpinScheme]（1 自然码 … 7 加加、8 首道，不存 0）。
     *
     * 只在设置页「输入方案」下拉里改（选双拼项时写入；面板已无方案切换入口）。
     * 选全拼不清除本键：下次选回双拼时回到上次那套，不会丢用户的选择。
     */
    var shuangpinScheme: Int
        get() {
            val v = intOr(KEY_SHUANGPIN_SCHEME, ShuangpinScheme.ZIRANMA.prefsValue)
            // 历史/异常值（含 0 全拼、未知编号）一律落到自然码：本键的语义就是「双拼用哪套」。
            // 回写的必须是 of() 规范化之后的取值：of() 对未知编号会兜底成自然码，
            // 此时原值 v 仍是个脏编号，判据成立却把脏值原样返回，与上面的说明不符。
            val scheme = ShuangpinScheme.of(v)
            return if (scheme.isShuangpin) scheme.prefsValue else ShuangpinScheme.ZIRANMA.prefsValue
        }
        set(value) = sp.edit { putInt(KEY_SHUANGPIN_SCHEME, value) }

    /** 全拼下是否使用 9 键布局（false = 26 键全拼，true = 9 键全拼；双拼开启时本项不生效） */
    var useT9Quanpin: Boolean
        get() = boolOr(KEY_T9_QUANPIN, false)
        set(value) = sp.edit { putBoolean(KEY_T9_QUANPIN, value) }

    /** 当前生效的输入方案：启用双拼则取设置页选定的双拼方案；否则按全拼布局选 9 键或 26 键全拼 */
    val effectiveShuangpinScheme: ShuangpinScheme
        get() = when {
            useShuangpin -> ShuangpinScheme.of(shuangpinScheme)
            useT9Quanpin -> ShuangpinScheme.QUANPIN_T9
            else -> ShuangpinScheme.QUANPIN
        }

    /** 键盘是否默认英文模式（字母直通，不查候选） */
    var keyboardEnglish: Boolean
        get() = boolOr(KEY_KB_ENGLISH, false)
        set(value) = sp.edit { putBoolean(KEY_KB_ENGLISH, value) }

    /**
     * 自动唤起键盘：true 编辑框聚焦时正常自动显示；false 永久禁止本输入法
     * 主动唤起（不受编辑框焦点、APP 切换、IME 生命周期重启影响），
     * 直到用户在设置页重新开启。拦截点在 [JinnIme.onShowInputRequested]。
     */
    var autoShowKeyboard: Boolean
        get() = boolOr(KEY_AUTO_SHOW_KB, true)
        set(value) = sp.edit { putBoolean(KEY_AUTO_SHOW_KB, value) }

    /**
     * 硬件键盘接管：外接键盘的字母 / 数字 / 空格 / 回车 / 退格直接走本输入法的
     * 拼音与候选链路（[JinnIme.onKeyDown]）。
     *
     * **默认开启**：投屏（Escrcpy / scrcpy 一类）、扩展坞、蓝牙键盘接入后开箱即可用拼音，
     * 不必先摸到设置页 —— 这些场景下系统默认连软键盘都不弹，用户只会看到「打不了字」。
     * 关掉即恢复系统原生行为（按键直通宿主）；密码框与组合键始终直通。
     */
    var hardwareKeyboardEnabled: Boolean
        get() = boolOr(KEY_HARDWARE_KB, true)
        set(value) = sp.edit { putBoolean(KEY_HARDWARE_KB, value) }

    /**
     * 输入法启动时的默认键盘模式：
     *  - [DefaultKeyboardMode.VOICE] 语音键盘
     *  - [DefaultKeyboardMode.PINYIN_CN] 26 键全拼中文
     *  - [DefaultKeyboardMode.PINYIN_EN] 26 键英文
     *
     * 默认 26 键全拼中文（需求：初始布局为 26 键全拼）。
     */
    var defaultKeyboardMode: Int
        get() {
            // 越界值（旧版本/外部写入）会让 JinnIme 建视图时的 when 落到 else 分支，
            // 默认键盘变成语音键盘，与「默认 26 键全拼」的预期正好相反。
            val v = intOr(KEY_DEFAULT_MODE, DefaultKeyboardMode.PINYIN_CN)
            return v.takeIf { it in DefaultKeyboardMode.VOICE..DefaultKeyboardMode.PINYIN_EN }
                ?: DefaultKeyboardMode.PINYIN_CN
        }
        set(value) = sp.edit {
            putInt(KEY_DEFAULT_MODE, value.coerceIn(DefaultKeyboardMode.VOICE, DefaultKeyboardMode.PINYIN_EN))
        }

    /**
     * 可选字档 2（`单字注音_二级简体.txt`，837 字）是否放行，**默认关**。
     *
     * 2026-09-27 起「加更多生僻字」从开关改为设置页按钮 + 独立页面（[RareCharsActivity]）里的
     * 两个档位开关：档 2 / 档 3 都按查询期判据放行（`isLoadableChar`），**改完即时生效**，
     * 不再需要重启输入法（旧 [KEY_SHOW_RARE_CHARS_LEGACY] 的「重启生效」语义随两档开关一起退场）。
     *
     * 旧键只作读取回落（并非一次性迁移，键永不删除）：新键没写过时回落到旧值，保证升级用户不丢设置。
     * ⚠ 回落口径 = 旧 true 即两档全开（旧版语义是「放行表外字」，而旧版默认本就放行三级字）——
     * 与 `importFromBackup` 的旧键分支同款；两档的回落**必须一致**，否则原生升级用户会只得到档 2，
     * 三级字（2,923 字）与含三级字的词条整体消失（2026-09-27 修，BUG.md L-41）。
     */
    var rareTier2: Boolean
        get() = if (sp.contains(KEY_RARE_TIER2)) boolOr(KEY_RARE_TIER2, false)
        else boolOr(KEY_SHOW_RARE_CHARS_LEGACY, false)
        set(value) = sp.edit { putBoolean(KEY_RARE_TIER2, value) }

    /**
     * 可选字档 3（`单字注音_三级简体.txt`，2,923 字）是否放行，**默认关，且依赖 [rareTier2]**。
     *
     * 「不能只开档 3」由设置页强制（[RareCharsActivity] 里档 2 关闭时档 3 不可点），
     * 引擎侧再兜一次（`setRareTiers` 内 `rareTier3 = tier2 && tier3`），
     * 避免从导入的备份或测试注入里混进非法组合。
     *
     * 旧键回落与 [rareTier2] **同口径**（见其 KDoc）：`rare_tier3` 缺失但旧 `show_rare_chars` 为 true 时
     * 也返回 true。这条曾经缺失 ⇒ 原生升级（旧开关 true + 覆盖安装 + 不导入备份）只开档 2，
     * 而导出又把这个回落值写进备份、把旧键丢掉，于是「升级丢档 3 → 备份固化 → 换机永久丢」。
     * 修法两种都可行：① 这里补回落（本处采用，getter / 导入 / 导出三条路径自然一致）；
     * ② 改成一次性迁移（按旧键写入两个新键，写法同 [ensureSkinSlotsMigrated]）
     * —— 真值只剩一份，但要新增调用点，留待将来真加档位时一并做。
     */
    var rareTier3: Boolean
        get() = if (sp.contains(KEY_RARE_TIER3)) boolOr(KEY_RARE_TIER3, false)
        else boolOr(KEY_SHOW_RARE_CHARS_LEGACY, false)
        set(value) = sp.edit { putBoolean(KEY_RARE_TIER3, value) }

    /**
     * 「只使用繁体字」（默认关）：候选里的简体字按简繁映射表替换为繁体字。
     *
     * 查询期转换（`PinyinEngine.toDisplay`），**改完即时生效**：不改词库数据、不改拼音键；
     * 用户词频恒按简体存储（`rememberChoice`），两种模式共享同一份学习结果。
     */
    var useTraditional: Boolean
        get() = boolOr(KEY_USE_TRADITIONAL, false)
        set(value) = sp.edit { putBoolean(KEY_USE_TRADITIONAL, value) }

    /**
     * 模糊音容错：按 [FuzzyPinyin] 的分组位掩码存，**默认 [FuzzyPinyin.NONE]（关闭）**。
     *
     * 默认关是刻意选择：打开才派生变体候选，关闭时查询结果与历史逐候选一致。
     * 读写两端都过 [FuzzyPinyin.clampMask]：导入的备份里可能带未定义的位。
     */
    var fuzzyPinyinMask: Int
        get() = FuzzyPinyin.clampMask(intOr(KEY_FUZZY_PINYIN, FuzzyPinyin.NONE))
        set(value) = sp.edit { putInt(KEY_FUZZY_PINYIN, FuzzyPinyin.clampMask(value)) }

    /** 用户词频学习：记录「实际选过」的候选并提到前面（默认开；本地存储，不上传） */
    var userLearning: Boolean
        get() = boolOr(KEY_USER_LEARNING, true)
        set(value) = sp.edit { putBoolean(KEY_USER_LEARNING, value) }

    /** 连续选词自造词组记忆：默认开，跟随用户词频的手感。 */
    var userPhraseEnabled: Boolean
        get() = boolOr(KEY_USER_PHRASE_ENABLED, true)
        set(value) = sp.edit { putBoolean(KEY_USER_PHRASE_ENABLED, value) }

    /**
     * 选择台账（用户词库原料）：把 26 键上屏的候选按「词 + 读音」只追加记录。
     *
     * **默认关**：属于会长期留痕的隐私数据，必须用户在说明弹框里逐字输入「我明白」才开启；
     * 关闭时连同 `user_picks.txt` 一起删除（见 [SelectionLedger.deleteFile]）。
     */
    var userDictEnabled: Boolean
        get() = boolOr(KEY_USER_DICT_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_USER_DICT_ENABLED, value) }

    /**
     * 候选的智能预测词：选完一个词后，在候选栏预告下一个字词（默认关）。
     * 打开后选完文字才会出现预测候选；关掉时完全不产生预测。
     */
    var predictEnabled: Boolean
        get() = boolOr(KEY_PREDICT_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_PREDICT_ENABLED, value) }

    /**
     * 候选词行数：1 = 单行横向（默认），2 = 双行（上排偶数项、下排奇数项，上下成列）。
     *
     * 只影响候选栏的结构与高度（见 [CandidateRows]），不改候选顺序：
     * 空格 / 回车仍取第 1 个候选（= 下排首项）。越界值一律落回 1 行。
     */
    var candidateRows: Int
        get() = intOr(KEY_CANDIDATE_ROWS, CandidateRows.SINGLE).takeIf { it in CandidateRows.SINGLE..CandidateRows.DOUBLE }
            ?: CandidateRows.SINGLE
        set(value) = sp.edit { putInt(KEY_CANDIDATE_ROWS, value.coerceIn(CandidateRows.SINGLE, CandidateRows.DOUBLE)) }

    /**
     * 键面韵母提示（仅双拼有意义）：字母键下方显示各键对应的韵母 / 声母小字，**默认开**（保持历史观感）。
     *
     * 关闭后键面只显示字母，字母改为铺满居中（见 [KeyHint]）。与候选词行数一样，
     * 键盘下次弹出即按新设置渲染，不必重启输入法。
     */
    var showKeyHint: Boolean
        get() = boolOr(KEY_SHOW_KEY_HINT, true)
        set(value) = sp.edit { putBoolean(KEY_SHOW_KEY_HINT, value) }

    /**
     * 双拼候选栏拼音行的显示方式：true（默认）= 按声母 / 韵母展开成全拼；false = 显示按下的英文字母。
     *
     * 只影响候选栏显示，不改输入、查询与上屏；残码逐键展开、绝不丢键（见 [Shuangpin.displayQuanpin]）。
     * 与 [showKeyHint] 一样，键盘下次弹出即按新设置渲染。
     */
    var showQuanpin: Boolean
        get() = boolOr(KEY_SHOW_QUANPIN, true)
        set(value) = sp.edit { putBoolean(KEY_SHOW_QUANPIN, value) }

    /**
     * 上次「检查更新」成功的时刻（epoch ms，0 = 从未成功检查过）。
     *
     * 只由设置页在拿到有效结果（有更新 / 已最新）时写入：失败不写，下次打开设置页仍会静默重试；
     * 成功则 [UpdateChecker.AUTO_CHECK_INTERVAL_MS] 内不再自动检查，避免反复打扰。
     */
    var updateLastCheckAt: Long
        get() = longOr(KEY_UPDATE_LAST_CHECK_AT, 0L)
        set(value) = sp.edit { putLong(KEY_UPDATE_LAST_CHECK_AT, value) }

    /**
     * 主题模式（见 [ThemeManager]）：0 跟随系统 / 1 亮白 / 2 暗黑 / 3 定时。
     *
     * 默认跟随系统（2026-09-21）：系统深浅色即 App 主题；越界值同样退回该默认。
     */
    var themeMode: Int
        get() = intOr(KEY_THEME_MODE, ThemeManager.MODE_SYSTEM)
            .takeIf { it in ThemeManager.MODE_SYSTEM..ThemeManager.MODE_SCHEDULED }
            ?: ThemeManager.MODE_SYSTEM
        set(value) = sp.edit {
            // 与读取端一致：非法值一律落「跟随系统」。
            // 用 coerceIn 会把 9 钳成「定时」（最接近的合法值），与 isDarkNow 的 else 分支语义相左。
            val mode = value.takeIf { it in ThemeManager.MODE_SYSTEM..ThemeManager.MODE_SCHEDULED }
                ?: ThemeManager.MODE_SYSTEM
            putInt(KEY_THEME_MODE, mode)
        }

    /**
     * 符号分组顺序（label 的逗号分隔串；空串 = 默认次序，见 [SymbolOrder]）。
     *
     * 由排序页（[SymbolOrderActivity]）写入；只存顺序不存内容，版本新增的分组自动落到末尾。
     * 写入即归一（[SymbolOrder.serialize]）：落盘的恒为完整序列串，不会是空串。
     */
    var symbolGroupOrder: String
        get() = strOr(KEY_SYMBOL_ORDER, "").orEmpty()
        set(value) = sp.edit { putString(KEY_SYMBOL_ORDER, SymbolOrder.serialize(SymbolOrder.parse(value))) }

    /**
     * 被禁用的符号分组 label 串（逗号分隔；空串 = 全部启用，见 [SymbolOrder]）。
     *
     * 由排序页（[SymbolOrderActivity]）的「X」键写入；键盘视图构造时读它过滤 [SymbolOrder]，
     * 因此禁用 / 恢复都靠重建键盘视图生效（与顺序改动同一条路径）。
     * 写入即归一（[SymbolOrder.disabledSerialize]）：落盘的恒为干净串。
     */
    var symbolDisabledGroups: String
        get() = strOr(KEY_SYMBOL_DISABLED_GROUPS, "").orEmpty()
        set(value) = sp.edit {
            putString(
                KEY_SYMBOL_DISABLED_GROUPS,
                SymbolOrder.disabledSerialize(SymbolOrder.disabledParse(value)),
            )
        }

    /**
     * 底栏逗号键在**中文态**的输出内容（限一个字符；空 / 空白回落全角逗号，见 [PunctOutput]）。
     *
     * 只改「逗号 / 句号」这两个固定键上屏的字符，不改其余键位；四套取值（中英 × 逗句）互相独立。
     * 键盘每次弹出（`configure`）都会重读，因此改完收起再弹出即生效。
     */
    var punctCommaCn: String
        get() = PunctOutput.sanitize(strOr(KEY_PUNCT_COMMA_CN, null), PunctOutput.DEFAULT_COMMA_CN)
        set(value) = sp.edit {
            putString(KEY_PUNCT_COMMA_CN, PunctOutput.sanitize(value, PunctOutput.DEFAULT_COMMA_CN))
        }

    /** 底栏逗号键在**英文态**的输出内容（限一个字符；空 / 空白回落半角逗号） */
    var punctCommaEn: String
        get() = PunctOutput.sanitize(strOr(KEY_PUNCT_COMMA_EN, null), PunctOutput.DEFAULT_COMMA_EN)
        set(value) = sp.edit {
            putString(KEY_PUNCT_COMMA_EN, PunctOutput.sanitize(value, PunctOutput.DEFAULT_COMMA_EN))
        }

    /** 底栏句号键在**中文态**的输出内容（限一个字符；空 / 空白回落全角句号） */
    var punctPeriodCn: String
        get() = PunctOutput.sanitize(strOr(KEY_PUNCT_PERIOD_CN, null), PunctOutput.DEFAULT_PERIOD_CN)
        set(value) = sp.edit {
            putString(KEY_PUNCT_PERIOD_CN, PunctOutput.sanitize(value, PunctOutput.DEFAULT_PERIOD_CN))
        }

    /** 底栏句号键在**英文态**的输出内容（限一个字符；空 / 空白回落半角句号） */
    var punctPeriodEn: String
        get() = PunctOutput.sanitize(strOr(KEY_PUNCT_PERIOD_EN, null), PunctOutput.DEFAULT_PERIOD_EN)
        set(value) = sp.edit {
            putString(KEY_PUNCT_PERIOD_EN, PunctOutput.sanitize(value, PunctOutput.DEFAULT_PERIOD_EN))
        }

    /**
     * 图库快贴绑定的相册目录（SAF 目录树 URI；空串 = 未绑定）。
     *
     * 由设置页经 `ACTION_OPEN_DOCUMENT_TREE` 取得并持久化授权后写入；键盘内的图库面板直接列这个目录，
     * 不再每次跳系统选择器。授权被撤销或换机恢复后取不到内容，面板侧提示重绑并退回系统选择器。
     */
    var galleryTreeUri: String
        get() = strOr(KEY_GALLERY_TREE_URI, "").orEmpty()
        set(value) {
            // 替换前先还旧授权（BUG.md L-1056）：写这个键原先有三条路径（设置页换目录 / 清除绑定 /
            // 配置导入），释放授权只写在设置页那两条上 —— 导入一份带目录的配置会直接覆盖字段，
            // 旧目录的持久授权永久挂着，而用户以为早就不读它了。收敛到 setter 后三条路径自动一致。
            // 另一项（导出目录）仍指向同一棵树时不还：持久授权按 URI 记、不计引用数，
            // 还掉就连那一项一起撤（判据见 [shouldReleaseTree]）。
            val old = strOr(KEY_GALLERY_TREE_URI, "").orEmpty()
            if (shouldReleaseTree(old, value, clipExportTreeUri)) releaseTreePermission(old)
            sp.edit { putString(KEY_GALLERY_TREE_URI, value) }
        }

    /**
     * 「导出全部图片」的目标目录（SAF 目录树 URI；空串 = 还没选过）。
     *
     * 与 [galleryTreeUri] 分开：那个是键盘内图库面板的**工作目录**，这个是导出落点，互不影响。
     * 空串时点导出先弹系统选择器；选过一次就记住并直接导，回执弹框里带「改目录」出口。
     *
     * 与 [galleryTreeUri] 一样进配置备份（换机带走一条多半已失效的授权）：新机上第一次点导出
     * 会以「第一张写不进」暴露出来 —— 那时清掉记住的目录并请用户重选，不会静默写错地方。
     */
    var clipExportTreeUri: String
        get() = strOr(KEY_CLIP_EXPORT_TREE_URI, "").orEmpty()
        set(value) {
            // 与 [galleryTreeUri] 同款：替换前先还旧授权，否则旧目录的持久授权永久挂着；
            // 图库目录仍指向同一棵树时不还（「第一张写不进 ⇒ 清导出目录」那条路径也走这里）
            val old = strOr(KEY_CLIP_EXPORT_TREE_URI, "").orEmpty()
            if (shouldReleaseTree(old, value, galleryTreeUri)) releaseTreePermission(old)
            sp.edit { putString(KEY_CLIP_EXPORT_TREE_URI, value) }
        }

    /**
     * 释放一条目录的持久读授权（换目录 / 清除绑定时调用）。
     *
     * 释放失败多半是这条授权本来就不在（或已被系统回收）：留痕即可，不必打扰用户。
     */
    private fun releaseTreePermission(raw: String) {
        if (raw.isEmpty()) return
        val uri = runCatching { android.net.Uri.parse(raw) }.getOrNull() ?: return
        // 读 + 写两个位都释放（BUG.md L-1322）：绑定侧现在两个位都 take，只释放读位会留下写授权；
        // 老绑定只有读位时整体释放会抛 ⇒ 回落单读位
        val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val released = runCatching {
            appContext.contentResolver.releasePersistableUriPermission(uri, rwFlags)
        }.isSuccess || runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.isSuccess
        if (!released) Diagnostics.w(TAG, "释放图库目录授权失败（可能本就不在）")
    }

    /**
     * 图库快贴：点一张图插入后自动收起面板、回到打字键盘（默认关）。
     *
     * 宿主收到图之后的行为差别很大 —— 实测 Telegram 类直接发送、微信类只进草稿 —— 从输入法侧统一不了，
     * 所以交给用户按习惯定：开着就是「点一张，回到键盘接着打字」，关着就留在面板里方便连贴几张。
     */
    var galleryAutoReturn: Boolean
        get() = boolOr(KEY_GALLERY_AUTO_RETURN, false)
        set(value) = sp.edit { putBoolean(KEY_GALLERY_AUTO_RETURN, value) }

    /**
     * 图库面板缩略图：每行张数（3..8，默认 5）。
     *
     * 面板宽度固定，张数越少每张越宽 —— 所以这一项同时就是「缩略图宽度」的档位，不必另设一项。
     * 与其它外观参数同一条纪律：读写两侧都归一，外部构造的备份放什么值进来都只落进合法区间。
     */
    var galleryColumns: Int
        get() = intOr(KEY_GALLERY_COLUMNS, GALLERY_COLUMNS_DEFAULT)
            .coerceIn(GALLERY_COLUMNS_MIN, GALLERY_COLUMNS_MAX)
        set(value) = sp.edit {
            putInt(KEY_GALLERY_COLUMNS, value.coerceIn(GALLERY_COLUMNS_MIN, GALLERY_COLUMNS_MAX))
        }

    /** 图库面板缩略图行高（dp，40..120，默认 76）：面板高度固定，行高超限会在纵向溢出 */
    var galleryCellHeightDp: Int
        get() = intOr(KEY_GALLERY_CELL_HEIGHT_DP, GALLERY_CELL_HEIGHT_DEFAULT)
            .coerceIn(GALLERY_CELL_HEIGHT_MIN, GALLERY_CELL_HEIGHT_MAX)
        set(value) = sp.edit {
            putInt(KEY_GALLERY_CELL_HEIGHT_DP, value.coerceIn(GALLERY_CELL_HEIGHT_MIN, GALLERY_CELL_HEIGHT_MAX))
        }

    /**
     * 「收藏」分组的内容（JSON 二维数组，见 [FavoriteSymbols]）。
     *
     * null（键不存在 = 从未编辑过）→ 上层按出厂预置（D I Y）处理；`"[]"` = 用户删光了，尊重之。
     *
     * 写入即归一（与导入路径同款）：解析发生在键盘视图构造的**主线程**上，超长或非规范的 JSON
     * 会让每次重建键盘都做百万级解析，而值已落盘、重启输入法也无效。超过上限直接不写
     * （保留原值），调用方自己要把内容收敛后再来。
     */
    var favoriteSymbols: String?
        get() = strOr(KEY_FAVORITE_SYMBOLS, null)
        set(value) = sp.edit {
            when {
                value == null -> putString(KEY_FAVORITE_SYMBOLS, null)
                value.length <= MAX_FAVORITE_SYMBOLS_CHARS ->
                    putString(KEY_FAVORITE_SYMBOLS, FavoriteSymbols.serialize(FavoriteSymbols.parse(value)))
            }
        }

    /** 定时模式：切到亮白的时刻（当天第几分钟），默认 07:00 */
    var themeLightAtMinutes: Int
        get() = intOr(KEY_THEME_LIGHT_AT, DEFAULT_THEME_LIGHT_AT_MIN)
            .takeIf { it in 0 until ThemeManager.MINUTES_PER_DAY } ?: DEFAULT_THEME_LIGHT_AT_MIN
        set(value) = sp.edit {
            // 写入即归一：读取端虽已兜底，但存进配置里的脏值（负数 / 超 24h）会坑到绕过 Prefs 的读方
            putInt(KEY_THEME_LIGHT_AT, Math.floorMod(value, ThemeManager.MINUTES_PER_DAY))
        }

    /** 定时模式：切到暗黑的时刻（当天第几分钟），默认 19:00 */
    var themeDarkAtMinutes: Int
        get() = intOr(KEY_THEME_DARK_AT, DEFAULT_THEME_DARK_AT_MIN)
            .takeIf { it in 0 until ThemeManager.MINUTES_PER_DAY } ?: DEFAULT_THEME_DARK_AT_MIN
        set(value) = sp.edit {
            putInt(KEY_THEME_DARK_AT, Math.floorMod(value, ThemeManager.MINUTES_PER_DAY))
        }

    /**
     * 26 键区（3 行 28 键：字母 + 大写 + 删除）的统一按键圆角半径（dp）。
     *
     * 定义域与默认值**一律见 [KeyAppearance]**（不在这里复述数字：本仓有过注释与常量分叉的先例）。
     * 历史配置或外部写入可能带越界值，读出来必须是合法值才允许进绘制流程。
     */
    var keyCornerDp: Float
        get() = KeyAppearance.clampCornerDp(
            floatOr(KEY_KEY_CORNER_DP, KeyAppearance.DEFAULT_CORNER_DP)
        )
        set(value) = sp.edit { putFloat(KEY_KEY_CORNER_DP, KeyAppearance.clampCornerDp(value)) }

    /**
     * 26 键区（3 行 28 键）的统一按键间隙（dp），相邻两键之间的空隙，左右与上下一致。
     *
     * 定义域与默认值一律见 [KeyAppearance]。
     */
    var keyGapDp: Float
        get() = KeyAppearance.clampGapDp(
            floatOr(KEY_KEY_GAP_DP, KeyAppearance.DEFAULT_GAP_DP)
        )
        set(value) = sp.edit { putFloat(KEY_KEY_GAP_DP, KeyAppearance.clampGapDp(value)) }

    /**
     * 26 键区字母键的**单行高度**（dp），见 [KeyAppearance] 的键高段。
     *
     * 定义域与默认值一律见 [KeyAppearance]（默认值刻意等于布局原始高度）；getter 也做一次钳位（与圆角 / 间隙 / 透明度同款）：
     * 越界值会直达 `layoutParams.height` —— 过小把三行压成一条线、过大把键盘顶出屏幕。
     *
     * 作用于字母区**每一行**：三行字母（28 键）、开着 [numberRowEnabled] 时的第一行数字，
     * 以及「方向」九宫格（它顶替字母区，跟随同高）；
     * 底栏、候选栏与剪贴板 / 图库面板各有自己的高度规则，不随本项变化。
     */
    var keyHeightDp: Float
        get() = KeyAppearance.clampKeyHeightDp(
            floatOr(KEY_KEY_HEIGHT_DP, KeyAppearance.DEFAULT_KEY_HEIGHT_DP)
        )
        set(value) = sp.edit { putFloat(KEY_KEY_HEIGHT_DP, KeyAppearance.clampKeyHeightDp(value)) }

    /**
     * 底栏（符号 / 数字 / 空格 / 回车那一行）高度（dp），默认 56dp（与 `keyboard_pinyin.xml` 一致）。
     */
    var bottomHeightDp: Float
        get() = KeyAppearance.clampBottomHeightDp(
            floatOr(KEY_BOTTOM_HEIGHT_DP, KeyAppearance.DEFAULT_BOTTOM_HEIGHT_DP)
        )
        set(value) = sp.edit { putFloat(KEY_BOTTOM_HEIGHT_DP, KeyAppearance.clampBottomHeightDp(value)) }

    var bottomInsetDp: Float
        get() = KeyAppearance.clampBottomInsetDp(
            floatOr(KEY_BOTTOM_INSET_DP, KeyAppearance.DEFAULT_BOTTOM_INSET_DP)
        )
        set(value) = sp.edit { putFloat(KEY_BOTTOM_INSET_DP, KeyAppearance.clampBottomInsetDp(value)) }

    var bottomShiftDp: Float
        get() = KeyAppearance.clampBottomShiftDp(
            floatOr(KEY_BOTTOM_SHIFT_DP, KeyAppearance.DEFAULT_BOTTOM_SHIFT_DP)
        )
        set(value) = sp.edit { putFloat(KEY_BOTTOM_SHIFT_DP, KeyAppearance.clampBottomShiftDp(value)) }

    /**
     * 拼音输入时 26 键是否**常显大写字母**（默认开）。
     *
     * 只改键面字形，不改上屏内容：按 A 键上屏的仍是小写 a（拼音串本来就是小写），
     * 与「大写锁定」（capsMode，真上屏大写）是两件事。英文模式不套用本项 ——
     * 那里字母就是正文，显示大写而上屏小写会变成「看到的与打出来的不一致」。
     */
    var keyLetterUppercase: Boolean
        get() = boolOr(KEY_KEY_LETTER_UPPERCASE, true)
        set(value) = sp.edit { putBoolean(KEY_KEY_LETTER_UPPERCASE, value) }

    /**
     * 大写键「只生效一次」（默认关 = 历史行为：持续锁定，再点大写键才解锁）。
     *
     * 开着时点一次大写键只锁一个大写字母，上屏后自动回小写；已锁定时再点则全关。
     * 英文模式与中文模式（caps 直出大写）同口径，见 PinyinKeyboardView 的 releaseCapsOneShot。
     */
    var capsOneShot: Boolean
        get() = boolOr(KEY_CAPS_ONE_SHOT, false)
        set(value) = sp.edit { putBoolean(KEY_CAPS_ONE_SHOT, value) }

    /**
     * 小写英文键盘上长按字母输出大写（默认关）。
     *
     * 只在字母层 + 英文模式 + 非大写锁定 + 键为 a..z 时生效：中文拼音 composing 里长按会打断
     * 拼音串，符号 / 数字层没有大小写。上屏一个大写字母，不改变之后按键的大小写状态。
     */
    var longPressLowerUppercase: Boolean
        get() = boolOr(KEY_LONGPRESS_LOWER_UPPERCASE, false)
        set(value) = sp.edit { putBoolean(KEY_LONGPRESS_LOWER_UPPERCASE, value) }

    /**
     * 候选栏字距（dp）：相邻两个候选词之间的水平间隔（只影响水平方向，行高不动）。
     *
     * 与按键「间隙」同语义：实现上每个候选左右各内缩本值的一半（见 PinyinKeyboardView
     * 的候选渲染）。定义域与默认值见 [KeyAppearance.MIN_SPACING_DP] / [KeyAppearance.MAX_SPACING_DP] /
     * [KeyAppearance.DEFAULT_SPACING_DP]（不写死数字：BUG.md L-1291，定义域翻倍后旧数字会变成错依据）。
     */
    var candidateSpacingDp: Float
        // getter 也要钳位（与圆角 / 间隙 / 透明度三个兄弟键同款，2026-10-02）：
        // 手改 prefs、第三方写入或将来某条绕过 setter 的路径写进越界值时会**直达绘制** ——
        // 值越大候选项左右内缩越多，巨大值会把每个候选撑到屏幕外（跨行溢出型布局异常）。
        get() = KeyAppearance.clampSpacingDp(
            floatOr(KEY_CANDIDATE_SPACING_DP, KeyAppearance.DEFAULT_SPACING_DP),
        )
        set(value) = sp.edit { putFloat(KEY_CANDIDATE_SPACING_DP, KeyAppearance.clampSpacingDp(value)) }

    /**
     * 候选文字字号（sp，默认 28sp）：整个候选栏按它派生 —— 行高、拼音条高度、栏高
     * 都由 [CandidateRows] 按本值算（见 [CandidateText] 的定义域说明）。
     *
     * getter 也做一次钳位（与圆角 / 间隙 / 字距 / 透明度四个兄弟键同款）：手改 prefs、
     * 第三方写入或将来某条绕过 setter 的路径写进越界值时会直达布局 —— 字号过大把候选栏撑满
     * 整屏、过小则连字都点不中。
     */
    var candidateTextSp: Float
        get() = CandidateText.clampSp(floatOr(KEY_CANDIDATE_TEXT_SP, CandidateText.DEFAULT_SP))
        set(value) = sp.edit { putFloat(KEY_CANDIDATE_TEXT_SP, CandidateText.clampSp(value)) }

    /**
     * 拼音字号（sp，默认 0 = 自动）：**与候选字号解耦**的独立参数。
     *
     * 0 沿用 [CandidateText.pinyinSpOf] 的派生口径（老用户观感不变）；用户动过滑杆后写具体值，
     * 归一在 [CandidateText.clampPinyinSp]（12~30sp、1sp 对齐）。读写两侧同一套边界。
     */
    var pinyinTextSp: Float
        get() = CandidateText.clampPinyinSp(floatOr(KEY_PINYIN_TEXT_SP, CandidateText.PINYIN_DEFAULT_AUTO))
        set(value) = sp.edit { putFloat(KEY_PINYIN_TEXT_SP, CandidateText.clampPinyinSp(value)) }

    /**
     * 拼音行间隔（dp，默认 0）：拼音行底部到候选行之间的空隙，计入候选栏总高。
     *
     * 定义域与默认值在 [CandidateRows]（[CandidateRows.PINYIN_GAP_MIN_DP]~[CandidateRows.PINYIN_GAP_MAX_DP]），
     * 不在这里写死数字。
     */
    var pinyinLineGapDp: Float
        get() = CandidateRows.clampPinyinGapDp(
            floatOr(KEY_PINYIN_LINE_GAP_DP, CandidateRows.PINYIN_GAP_MIN_DP),
        )
        set(value) = sp.edit {
            putFloat(KEY_PINYIN_LINE_GAP_DP, CandidateRows.clampPinyinGapDp(value))
        }

    /**
     * 26 键区第一行字母 `qwertyuiop` 之上是否显示固定数字行 `1234567890`（默认**关** = 与重构前一致）。
     *
     * 开着时它是字母区的第 0 行：**完全继承**字母键的圆角 / 间隙 / 键高 / 皮肤 / 面透明度
     * （见 [PinyinKeyboardView.buildNumberRow]），点一下直接上屏对应数字。
     * 与「数字层」（整块键盘切成数字，[PinyinKeyboardView] 的 LAYER_DIGIT）是两件事，两者并存。
     *
     * 默认取 false：需求是「关闭就是维持现状」⇒ 不把新行强加给已经习惯三行的人，
     * 需要的人自己去外观页打开。
     */
    var numberRowEnabled: Boolean
        get() = boolOr(KEY_NUMBER_ROW_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_NUMBER_ROW_ENABLED, value) }

    /** 面板下沉置底（忽略系统底部 WindowInsets，仅贴底模式生效；默认关闭） */
    var ignoreSystemInsets: Boolean
        get() = boolOr(KEY_IGNORE_SYSTEM_INSETS, false)
        set(value) = sp.edit { putBoolean(KEY_IGNORE_SYSTEM_INSETS, value) }

    /** 符号面板均分（普通分组 3×8、变量分组 4×5 + 实时预览小字；默认关闭走 26 键位） */
    var symbolGridEven: Boolean
        get() = boolOr(KEY_SYMBOL_GRID_EVEN, true)
        set(value) = sp.edit { putBoolean(KEY_SYMBOL_GRID_EVEN, value) }

    var toolbarDirectionEnabled: Boolean
        get() = boolOr(KEY_TOOLBAR_DIRECTION, true)
        set(value) = sp.edit { putBoolean(KEY_TOOLBAR_DIRECTION, value) }

    var toolbarGalleryEnabled: Boolean
        get() = boolOr(KEY_TOOLBAR_GALLERY, true)
        set(value) = sp.edit { putBoolean(KEY_TOOLBAR_GALLERY, value) }

    var toolbarHideEnabled: Boolean
        get() = boolOr(KEY_TOOLBAR_HIDE, true)
        set(value) = sp.edit { putBoolean(KEY_TOOLBAR_HIDE, value) }

    /**
     * 数字行 10 个按钮的文本（见 [NumberRowLabels]）。null = 从未自定义。
     *
     * 「显示即上屏」：键面显示什么，点它就上屏什么；空槽回落默认数字。
     * 编辑入口在符号自定义页（[FavoriteSymbolsActivity]），数字行开关关时该分区不渲染。
     *
     * 写入即归一（与 [favoriteSymbols] 同款）：解析发生在键盘视图构造的**主线程**上，
     * 非规范 JSON 会让每次建键盘都做一次解析，而值已落盘、重启输入法也无效。
     * 超过上限直接不写（保留原值），调用方自己要把内容收敛后再来。
     */
    var numberRowLabels: String?
        get() = strOr(KEY_NUMBER_ROW_LABELS, null)
        set(value) = sp.edit {
            when {
                value == null -> putString(KEY_NUMBER_ROW_LABELS, null)
                value.length <= MAX_NUMBER_ROW_LABELS_CHARS ->
                    putString(KEY_NUMBER_ROW_LABELS, NumberRowLabels.serialize(NumberRowLabels.parse(value)))
            }
        }

    /**
     * 9 键拼音左右两列 9 个符号按钮的自定义输出（见 [T9SideSymbols]）。null = 从未自定义。
     *
     * 编辑入口在符号自定义页（[FavoriteSymbolsActivity]），写入即归一并限长 [T9SideSymbols.MAX_CHARS]。
     */
    var t9SideSymbols: String?
        get() = strOr(KEY_T9_SIDE_SYMBOLS, null)
        set(value) = sp.edit {
            when {
                value == null -> putString(KEY_T9_SIDE_SYMBOLS, null)
                value.length <= MAX_NUMBER_ROW_LABELS_CHARS ->
                    putString(KEY_T9_SIDE_SYMBOLS, T9SideSymbols.serialize(T9SideSymbols.parse(value)))
            }
        }

    /** 9 键拼音左右侧边按钮行数档位（3 / 4 / 5，出厂预设 [T9SideSymbols.DEFAULT_ROWS] = 4） */
    var t9SideRows: Int
        get() = T9SideSymbols.clampRows(intOr(KEY_T9_SIDE_ROWS, T9SideSymbols.DEFAULT_ROWS))
        set(value) = sp.edit { putInt(KEY_T9_SIDE_ROWS, T9SideSymbols.clampRows(value)) }

    /** 9 键拼音左右两列 9 个符号按钮右上角副符号（长按输出，最多 1 码点；出厂 `| / \`） */
    var t9SideSubSymbols: String?
        get() = strOr(KEY_T9_SIDE_SUB_SYMBOLS, null)
        set(value) = sp.edit {
            when {
                value == null -> putString(KEY_T9_SIDE_SUB_SYMBOLS, null)
                value.length <= MAX_NUMBER_ROW_LABELS_CHARS ->
                    putString(KEY_T9_SIDE_SUB_SYMBOLS, T9SideSymbols.serializeSub(T9SideSymbols.parseSub(value)))
            }
        }

    /** 9 键拼音左列宽（dp，0 = 自动；定义域见 [KeyAppearance.clampT9ColDp]） */
    var t9LeftColDp: Float
        get() = KeyAppearance.clampT9ColDp(floatOr(KEY_T9_LEFT_COL_DP, KeyAppearance.DEFAULT_T9_COL_DP))
        set(value) = sp.edit { putFloat(KEY_T9_LEFT_COL_DP, KeyAppearance.clampT9ColDp(value)) }

    /** 9 键拼音右列宽（dp，0 = 自动；与左列独立） */
    var t9RightColDp: Float
        get() = KeyAppearance.clampT9ColDp(floatOr(KEY_T9_RIGHT_COL_DP, KeyAppearance.DEFAULT_T9_COL_DP))
        set(value) = sp.edit { putFloat(KEY_T9_RIGHT_COL_DP, KeyAppearance.clampT9ColDp(value)) }

    /** 成对符号输出时光标是否自动定位到中间（false = 末尾《》|，出厂默认；true = 中间《|》） */
    var pairedSymbolCursorInside: Boolean
        get() = boolOr(KEY_PAIRED_SYMBOL_CURSOR_INSIDE, false)
        set(value) = sp.edit { putBoolean(KEY_PAIRED_SYMBOL_CURSOR_INSIDE, value) }

    /**
     * 键盘透明度（百分比；0 = 完全不透明，上界与两档 alpha 换算见 [KeyTransparency]）。
     *
     * 只影响「面」（背板 / 键面 / 候选栏），文字始终不透明。getter 也做一次钳位：
     * 历史配置或外部写入可能带越界值，读出来必须是合法值才允许进绘制流程。
     */
    var keyTransparencyPercent: Int
        get() = KeyTransparency.clampPercent(
            intOr(KEY_KEY_TRANSPARENCY_PERCENT, KeyTransparency.DEFAULT_PERCENT)
        )
        set(value) = sp.edit {
            putInt(KEY_KEY_TRANSPARENCY_PERCENT, KeyTransparency.clampPercent(value))
        }

    // ── 敲击音效反馈（设置页「敲击音效反馈」，2026-10-05 起） ──
    //
    // 出厂默认**音效关 / 震动关**：按键发声与震动都是打扰性反馈，必须由用户主动开启。
    // 本组只表达「用户意愿」；系统侧的闸门（静音模式 / 触摸提示音 / 触摸时振动）在播放侧
    // 另行判断（见 [KeyFeedback]），两者是 AND 关系 —— 用户开了但如果系统关了，仍然不出声/不震。

    /** 敲击音效总开关（默认关，见 [KeyFeedback]） */
    var tapSoundEnabled: Boolean
        get() = boolOr(KEY_TAP_SOUND_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_TAP_SOUND_ENABLED, value) }

    /**
     * 音效强度（0–100，默认 50）。
     *
     * 为什么要它：按键音走 `USAGE_ASSISTANCE_SONIFICATION`（= 系统音效音量），
     * 而系统音效音量在多数 ROM 上**没有**给用户的可见滑杆，只能靠 SoundPool 的
     * 单次播放音量做独立调节。getter 也钳位：脏配置不能把音量算成非法值。
     */
    var tapSoundVolume: Int
        get() = TapSound.clampVolume(intOr(KEY_TAP_SOUND_VOLUME, TapSound.VOLUME_DEFAULT))
        set(value) = sp.edit { putInt(KEY_TAP_SOUND_VOLUME, TapSound.clampVolume(value)) }

    /** 静音（含仅震动）时是否仍然播放按键音（默认关 = 严格跟随系统响铃模式） */
    var tapSoundOnSilent: Boolean
        get() = boolOr(KEY_TAP_SOUND_ON_SILENT, false)
        set(value) = sp.edit { putBoolean(KEY_TAP_SOUND_ON_SILENT, value) }

    /**
     * 分组 → 音效索引映射（`"7,3,0,14,13,2"` 形式，分组顺序见 [TapSound.GROUP_LABELS]，
     * 索引 -1 = 该组不播放）。
     *
     * 读写两侧都过 [TapSound.parseMap] / [TapSound.formatMap]：备份导入允许外部文件写进
     * 任意字符串，没有这层钳位就是一次数组越界崩溃。归一后落盘的永远是规范串。
     */
    var tapSoundMap: String
        get() = TapSound.formatMap(TapSound.parseMap(strOr(KEY_TAP_SOUND_MAP, null)))
        set(value) = sp.edit { putString(KEY_TAP_SOUND_MAP, TapSound.formatMap(TapSound.parseMap(value))) }

    /** 按键震动总开关（默认关） */
    var tapVibrateEnabled: Boolean
        get() = boolOr(KEY_TAP_VIBRATE_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_TAP_VIBRATE_ENABLED, value) }

    /** 震动强度档（0 关 / 1 弱 / 2 中 / 3 强，见 [TapSound.vibrationSpec]） */
    var tapVibrateStrength: Int
        get() = TapSound.clampVibrationTier(intOr(KEY_TAP_VIBRATE_STRENGTH, TapSound.VIB_DEFAULT))
        set(value) = sp.edit { putInt(KEY_TAP_VIBRATE_STRENGTH, TapSound.clampVibrationTier(value)) }

    /**
     * 亮色档的键盘皮肤 id（见 [KeyboardSkins]）。
     *
     * 两档槽位 + 明暗判定 = 当前生效皮肤（见 [ThemeManager.keyboardSkin]）：亮色阶段用本槽，
     * 暗色阶段用 [skinDarkId]。皮肤只覆盖键盘自身的色值（键面 / 功能键 / 候选栏 / 背板）与质感参数，
     * 与「半透明 / 圆角 / 间隙」正交。
     *
     * 缺省值取 [KeyboardSkins.INITIAL_LIGHT_ID]（雪原，2026-09-24 定）；
     * 未知 / 脏值 / 跨档值由 `byId` 归一为本档令牌基线（原白），不改历史观感。
     */
    var skinLightId: String
        get() {
            ensureSkinSlotsMigrated()
            val raw = strOr(KEY_SKIN_LIGHT, null) ?: return KeyboardSkins.INITIAL_LIGHT_ID
            return KeyboardSkins.byId(raw, SkinTone.LIGHT).id
        }
        set(value) = sp.edit { putString(KEY_SKIN_LIGHT, KeyboardSkins.byId(value, SkinTone.LIGHT).id) }

    /**
     * 暗色档的键盘皮肤 id。语义与读写规则同 [skinLightId]，缺省值为
     * [KeyboardSkins.INITIAL_DARK_ID]（紫晶，2026-09-24 定）。
     */
    var skinDarkId: String
        get() {
            ensureSkinSlotsMigrated()
            val raw = strOr(KEY_SKIN_DARK, null) ?: return KeyboardSkins.INITIAL_DARK_ID
            return KeyboardSkins.byId(raw, SkinTone.DARK).id
        }
        set(value) = sp.edit { putString(KEY_SKIN_DARK, KeyboardSkins.byId(value, SkinTone.DARK).id) }

    /**
     * 旧单值皮肤键（`keyboard_skin`）→ 双槽位的一次性迁移。
     *
     * 只在两个新键都缺失、且旧键存在时执行：[KeyboardSkins.migrateLegacySkin] 把旧值按档位拆成
     * 两份并落盘，旧键**原样保留**（回滚到旧版 APK 仍读得到，配置不丢）。
     * 放在 getter 而不是初始化里：配置可能在本次进程启动**之后**才被写入（备份导入、先回滚旧版
     * 再升级回来），只认启动时刻会漏掉这些路径。
     *
     * 反向不成立：两个新键已在时旧键不再参与判断 —— 「升级 → 回滚旧版改皮肤 → 再升级」会忽略
     * 回滚期的改动。这是把单值拆成双槽位的固有代价，不是漏改。
     */
    private fun ensureSkinSlotsMigrated() {
        if (sp.contains(KEY_SKIN_LIGHT) || sp.contains(KEY_SKIN_DARK)) return
        val legacy = strOr(KEY_KEYBOARD_SKIN, null) ?: return
        val (light, dark) = KeyboardSkins.migrateLegacySkin(legacy)
        sp.edit {
            putString(KEY_SKIN_LIGHT, light)
            putString(KEY_SKIN_DARK, dark)
        }
    }

    /**
     * 语音输入总开关，默认禁用。
     *
     * 禁用时语音功能完全沉寂：不创建 [AsrClient]/[MicRecorder]、不发起 WebSocket 连接，
     * 语音各入口一律置空，因此不占用任何语音相关内存。
     * 启用后才在 IME 重建（设置页保存会重启进程）时装配语音组件。
     */
    var voiceInputEnabled: Boolean
        get() = boolOr(KEY_VOICE_INPUT, false)
        set(value) = sp.edit { putBoolean(KEY_VOICE_INPUT, value) }

    /**
     * 语音识别后端（见 [VoiceBackend]），默认 [VoiceBackend.CAPS]。
     *
     * 读写两侧都过 [VoiceBackend.of]：手改 prefs / 更高版本写进未知取值时，
     * IME 侧永远只看到八个合法值，不必在每个使用点再兜一次。
     */
    var voiceBackend: String
        get() = VoiceBackend.of(strOr(KEY_VOICE_BACKEND, VoiceBackend.DEFAULT))
        set(value) = sp.edit { putString(KEY_VOICE_BACKEND, VoiceBackend.of(value)) }

    /**
     * 讯飞开放平台 APPID（**加密落盘**，见 [readCredential]）。
     *
     * 三件凭据与翻译那批走同一套 [CredentialCrypto]：Keystore AES-256-GCM、旧明文首次读取
     * 自动迁移、解不开等价「未配置」。它们只在打开讯飞在线后端时才被读取/写入。
     */
    var xfAppId: String
        get() = readCredential(KEY_XF_APP_ID)
        set(value) = writeCredential(KEY_XF_APP_ID, value)

    /** 讯飞 APIKey（进鉴权 URL 的 `api_key=`；**加密落盘**，绝不进日志） */
    var xfApiKey: String
        get() = readCredential(KEY_XF_API_KEY)
        set(value) = writeCredential(KEY_XF_API_KEY, value)

    /** 讯飞 APISecret（本地 HMAC-SHA256 签名的密钥；加密落盘，绝不进日志） */
    var xfApiSecret: String
        get() = readCredential(KEY_XF_API_SECRET)
        set(value) = writeCredential(KEY_XF_API_SECRET, value)

    /**
     * OpenAI 兼容转写的 Base URL（普通字符串，可含路径，例 `https://api.groq.com/openai/v1`）。
     *
     * 只存用户填的原值（去首尾空白）；合法性校验统一走 `OpenAiEndpoint.normalize`
     * （https 放行、http 仅回环 / 私网），不在这里做——保存页要把拒绝原因原样显示给用户。
     */
    var oaiBaseUrl: String
        get() = strOr(KEY_OAI_BASE_URL, "").orEmpty()
        set(value) = sp.edit { putString(KEY_OAI_BASE_URL, value.trim()) }

    /** OpenAI 兼容转写的模型名（默认 `whisper-1`；清空即回落默认，避免必然 400 的空 model） */
    var oaiModel: String
        get() = strOr(KEY_OAI_MODEL, DEFAULT_OAI_MODEL).orEmpty().trim().ifEmpty { DEFAULT_OAI_MODEL }
        set(value) = sp.edit { putString(KEY_OAI_MODEL, value.trim().ifEmpty { DEFAULT_OAI_MODEL }) }

    /** OpenAI 兼容转写的 API Key（**加密落盘**，见 [readCredential]；只进 Authorization 头） */
    var oaiApiKey: String
        get() = readCredential(KEY_OAI_API_KEY)
        set(value) = writeCredential(KEY_OAI_API_KEY, value)

    /**
     * 阿里云百炼实时语音识别的 WebSocket 地址（普通字符串）。
     *
     * 存完整 URL 而不是拆成固定端点：百炼有华北专属域名（`wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/…`），
     * 用户换 Workspace 只能改地址。合法性由 `AliEndpoint.normalize` 判定（wss 放行、ws 仅本机），
     * 不在这里做 —— 保存页要把拒绝原因原样显示给用户。
     */
    var aliWsUrl: String
        get() = strOr(KEY_ALI_WS_URL, "").orEmpty().trim().ifEmpty { DEFAULT_ALI_WS_URL }
        set(value) = sp.edit { putString(KEY_ALI_WS_URL, value.trim()) }

    /** 阿里云百炼的模型名（默认 `paraformer-realtime-v2`；清空即回落默认，避免必然失败的空 model） */
    var aliModel: String
        get() = strOr(KEY_ALI_MODEL, DEFAULT_ALI_MODEL).orEmpty().trim().ifEmpty { DEFAULT_ALI_MODEL }
        set(value) = sp.edit { putString(KEY_ALI_MODEL, value.trim().ifEmpty { DEFAULT_ALI_MODEL }) }

    /** 阿里云百炼的 API Key（**加密落盘**，见 [readCredential]；只进 Authorization: Bearer 头） */
    var aliApiKey: String
        get() = readCredential(KEY_ALI_API_KEY)
        set(value) = writeCredential(KEY_ALI_API_KEY, value)

    /** 腾讯云 SecretId（**加密落盘**，见 [readCredential]；只进 TC3 的 Credential 段） */
    var tencentSecretId: String
        get() = readCredential(KEY_TENCENT_SECRET_ID)
        set(value) = writeCredential(KEY_TENCENT_SECRET_ID, value)

    /** 腾讯云 SecretKey（**加密落盘**；只参与本地 HMAC 签名，绝不进请求体与日志） */
    var tencentSecretKey: String
        get() = readCredential(KEY_TENCENT_SECRET_KEY)
        set(value) = writeCredential(KEY_TENCENT_SECRET_KEY, value)

    /** 腾讯云引擎型号（默认 `16k_zh`；清空即回落默认，避免必然失败的空型号） */
    var tencentEngine: String
        get() = strOr(KEY_TENCENT_ENGINE, DEFAULT_TENCENT_ENGINE).orEmpty().trim()
            .ifEmpty { DEFAULT_TENCENT_ENGINE }
        set(value) = sp.edit { putString(KEY_TENCENT_ENGINE, value.trim().ifEmpty { DEFAULT_TENCENT_ENGINE }) }

    /**
     * Azure 语音资源的 Base URL（普通字符串，例 `https://<资源名>.cognitiveservices.azure.com`）。
     *
     * 只存用户填的原值（去首尾空白）；合法性统一走 [AzureAsrEndpoint.normalize]
     * （https 放行、http 仅回环 / 私网），不在这里做 —— 保存页要把拒绝原因原样显示给用户。
     */
    var azureBaseUrl: String
        get() = strOr(KEY_AZURE_BASE_URL, "").orEmpty()
        set(value) = sp.edit { putString(KEY_AZURE_BASE_URL, value.trim()) }

    /** Azure 识别语言码（默认 `zh-CN`；清空即回落默认，避免必然失败的空语言） */
    var azureLanguage: String
        get() = strOr(KEY_AZURE_LANGUAGE, DEFAULT_AZURE_LANGUAGE).orEmpty().trim()
            .ifEmpty { DEFAULT_AZURE_LANGUAGE }
        set(value) = sp.edit { putString(KEY_AZURE_LANGUAGE, value.trim().ifEmpty { DEFAULT_AZURE_LANGUAGE }) }

    /** Azure 订阅密钥（**加密落盘**，见 [readCredential]；只进 Ocp-Apim-Subscription-Key 头） */
    var azureSpeechKey: String
        get() = readCredential(KEY_AZURE_ASR_API_KEY)
        set(value) = writeCredential(KEY_AZURE_ASR_API_KEY, value)

    /**
     * 百度智能云短语音识别的 API Key（即 AK，**加密落盘**，见 [readCredential]）。
     *
     * 只进 token 请求的 `client_id=`；翻译功能用的是另一对键（`KEY_BAIDU_APP_ID` /
     * `KEY_BAIDU_SECRET_KEY`），两家服务、两套配额，**不能复用**。
     *
     * ⚠ 名字带 `Speech` 是必需的：`baiduSecretKey` 已被翻译那把占用，同名属性在 Kotlin 里
     * 直接编译不过，重名复用则会把翻译凭据当成语音凭据去换 token（必然 `invalid_client`）。
     */
    var baiduSpeechApiKey: String
        get() = readCredential(KEY_BAIDU_ASR_API_KEY)
        set(value) = writeBaiduSpeechCredential(KEY_BAIDU_ASR_API_KEY, value)

    /** 百度智能云的 Secret Key（即 SK，**加密落盘**；只进 token 请求的 `client_secret=`） */
    var baiduSpeechSecretKey: String
        get() = readCredential(KEY_BAIDU_ASR_SECRET_KEY)
        set(value) = writeBaiduSpeechCredential(KEY_BAIDU_ASR_SECRET_KEY, value)

    /**
     * 百度 `dev_pid`（默认 1537 = 普通话纯中文识别）。
     *
     * 存在 Int 里而不是字符串：这是服务端枚举值，保存页已挡住非数字输入；
     * 脏配置读出来不是整数时 [intOr] 回落默认，不会带着 `"abc"` 去发一次必然 3300 的请求。
     */
    var baiduDevPid: Int
        get() = intOr(KEY_BAIDU_DEV_PID, DEFAULT_BAIDU_DEV_PID)
        set(value) = sp.edit { putInt(KEY_BAIDU_DEV_PID, value) }

    /**
     * 百度 access_token（**加密落盘**，与凭据同一套 [readCredential]）。
     *
     * 这是**派生缓存**：过期就重取，所以不进配置备份（[exportForBackup] 刻意不写它）——
     * 换机后带过去的 token 也可能因源 IP / 账户变更失效，重取一次比带着废纸更省事。
     */
    internal var baiduToken: String
        get() = readCredential(KEY_BAIDU_TOKEN)
        set(value) = writeCredential(KEY_BAIDU_TOKEN, value)

    /** 百度 token 的过期时刻（epoch 秒，0 = 未知 ⇒ 当已过期）；判据在 `BaiduTokenPolicy` */
    internal var baiduTokenExpireAt: Long
        get() = longOr(KEY_BAIDU_TOKEN_EXPIRE_AT, 0L)
        set(value) = sp.edit { putLong(KEY_BAIDU_TOKEN_EXPIRE_AT, value) }

    /**
     * 百度语音 AK / SK 的写入：值真变了就同时作废 token 缓存。
     *
     * 为什么两件事必须连坐：`access_token` 是「某一对 AK/SK」的派生凭据、有效期 30 天，
     * 而识别请求只按 token 认账号。换凭据后旧 token 照样有效，于是识别继续跑在**旧账号**的
     * 配额上 —— 用户改完凭据看到照常成功，会以为新凭据生效了；反过来把 AK/SK 清空时，
     * 「未配置」的账号也还在替它干活。服务端无从分辨，本机必须自己作废。
     *
     * 写入本身仍走 [writeCredential]（加密落盘）：这里只是把「比较 → 清 token」串在同一个入口，
     * 保存页与配置包导入两条路径都不会漏。值没变时不清，避免每次保存都白取一次 token。
     */
    private fun writeBaiduSpeechCredential(key: String, value: String) {
        val changed = readCredential(key) != value.cleanCredential()
        writeCredential(key, value)
        if (!changed) return
        // 删键（不是留空串）：「派生缓存存在过」这件事本身也不该留在磁盘上
        writeCredential(KEY_BAIDU_TOKEN, "")
        sp.edit { putLong(KEY_BAIDU_TOKEN_EXPIRE_AT, 0L) }
    }

    /** Deepgram 的 API Key（**加密落盘**，见 [readCredential]；只进 `Authorization: Token` 头） */
    var deepgramApiKey: String
        get() = readCredential(KEY_DEEPGRAM_API_KEY)
        set(value) = writeCredential(KEY_DEEPGRAM_API_KEY, value)

    /** Deepgram 模型名（默认 `nova-3`；清空即回落默认，避免必然 400 的空 model） */
    var deepgramModel: String
        get() = strOr(KEY_DEEPGRAM_MODEL, DEFAULT_DEEPGRAM_MODEL).orEmpty().trim()
            .ifEmpty { DEFAULT_DEEPGRAM_MODEL }
        set(value) = sp.edit { putString(KEY_DEEPGRAM_MODEL, value.trim().ifEmpty { DEFAULT_DEEPGRAM_MODEL }) }

    /** Deepgram 语言码（默认 `zh`；清空即回落默认，避免必然 400 的空 language） */
    var deepgramLanguage: String
        get() = strOr(KEY_DEEPGRAM_LANGUAGE, DEFAULT_DEEPGRAM_LANGUAGE).orEmpty().trim()
            .ifEmpty { DEFAULT_DEEPGRAM_LANGUAGE }
        set(value) = sp.edit {
            putString(KEY_DEEPGRAM_LANGUAGE, value.trim().ifEmpty { DEFAULT_DEEPGRAM_LANGUAGE })
        }

    /**
     * 三件讯飞凭据里有没有「磁盘上有密文、但本机解不开」的（软件密钥件丢失 / 密文损坏 / 换机）。
     *
     * 页面据此如实说明「需要重新填写」—— 少了它用户只会看到三个空框，与自己「明明填过」的记忆
     * 冲突，最坏会以为凭据被偷（2026-11-01 解不开时页面一个字都不说）。
     *
     * 判据是「磁盘上有密文、本机读出来为空」。`credentialRetryAt` 闸内不下结论，
     * 避免把「锁屏 / Keystore 抖动」这类暂时失败报成「凭据坏了」。
     */
    internal val hasUnreadableXfCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            return listOf(KEY_XF_APP_ID, KEY_XF_API_KEY, KEY_XF_API_SECRET).any { key ->
                strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
            }
        }

    /**
     * 同上，OpenAI 兼容的那一个 Key（与讯飞同一口径、同一句话）。
     *
     * 少了它，Keystore 失效的用户在「OpenAI 兼容」卡里只看到一个空 Key 框，会以为自己
     * 从没填过 —— 而实际上磁盘上有密文、只是本机解不开。
     *
     * 判据与上一段刻意重复而不抽公共函数：`VoiceSettingsPageTest` 用花括号块锚定这段判据
     * （`blockAfter("internal val hasUnreadableXfCredential")`），抽走判据就等于把守卫的锚点
     * 变成一句没有判据的空壳（锚点漂移会让断言静默放宽）。
     */
    internal val hasUnreadableOaiCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            val key = KEY_OAI_API_KEY
            return strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
        }

    /**
     * 同上，阿里云百炼的那一个 Key（口径与另两张凭据卡逐字一致）。
     *
     * 判据同样刻意重复而不抽公共函数：`VoiceSettingsPageTest` 用花括号块锚定这几段
     * （`blockAfter("internal val hasUnreadable…")`），抽走判据只留空壳会让断言静默放宽。
     */
    internal val hasUnreadableAliCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            val key = KEY_ALI_API_KEY
            return strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
        }

    /**
     * 同上，腾讯云那两件凭据（口径与另三张卡逐字一致）。
     *
     * 判据同样刻意重复而不抽公共函数：`VoiceSettingsPageTest` 用花括号块锚定这几段。
     */
    internal val hasUnreadableTencentCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            return listOf(KEY_TENCENT_SECRET_ID, KEY_TENCENT_SECRET_KEY).any { key ->
                strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
            }
        }

    /** 同上，Azure 订阅密钥（口径与另一张卡逐字一致） */
    internal val hasUnreadableAzureCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            val key = KEY_AZURE_ASR_API_KEY
            return strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
        }

    /**
     * 同上，百度那两件凭据（AK / SK，口径与另几张卡逐字一致）。
     *
     * 判据同样刻意重复而不抽公共函数：`VoiceSettingsPageTest` 用花括号块锚定这几段。
     */
    internal val hasUnreadableBaiduCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            return listOf(KEY_BAIDU_ASR_API_KEY, KEY_BAIDU_ASR_SECRET_KEY).any { key ->
                strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
            }
        }

    /** 同上，Deepgram 的那一个 Key（口径与另几张卡逐字一致） */
    internal val hasUnreadableDeepgramCredential: Boolean
        get() {
            if (System.currentTimeMillis() < credentialRetryAt) return false
            val key = KEY_DEEPGRAM_API_KEY
            return strOr(key, "").orEmpty().isNotEmpty() && readCredential(key).isEmpty()
        }

    /**
     * 当前语音后端是否**可用**（配好就能录音识别）。
     *
     *  - [VoiceBackend.CAPS]：host 合法即算配好（地址由 getter 兜底，非法值回落默认）；
     *  - [VoiceBackend.XF]：三件凭据都非空；
     *  - [VoiceBackend.OAI]：地址过策略（[OpenAiEndpoint.normalize]）+ Key + 模型名非空；
     *  - [VoiceBackend.ALI]：地址过策略（[AliEndpoint.normalize]）+ Key + 模型名非空；
     *  - [VoiceBackend.TENCENT]：SecretId 与 SecretKey 都非空（引擎有默认值，不需要守卫）；
     *  - [VoiceBackend.AZURE]：地址过策略（[AzureAsrEndpoint.normalize]）+ 订阅密钥非空；
     *  - [VoiceBackend.BAIDU]：AK 与 SK 都非空（dev_pid 有默认值，不需要守卫）；
     *  - [VoiceBackend.DEEPGRAM]：API Key 非空（模型 / 语言有默认值）。
     *
     * 判据只回答「配置齐不齐」，不联网探测：真连通性由状态条与客户端回包反馈。
     */
    fun voiceConfigured(): Boolean = when (voiceBackend) {
        VoiceBackend.XF -> xfAppId.cleanCredential().isNotEmpty() &&
            xfApiKey.cleanCredential().isNotEmpty() &&
            xfApiSecret.cleanCredential().isNotEmpty()

        VoiceBackend.OAI -> OpenAiEndpoint.normalize(oaiBaseUrl).isSuccess &&
            oaiApiKey.cleanCredential().isNotEmpty() &&
            oaiModel.isNotEmpty()

        VoiceBackend.ALI -> AliEndpoint.normalize(aliWsUrl).isSuccess &&
            aliApiKey.cleanCredential().isNotEmpty() &&
            aliModel.isNotEmpty()

        VoiceBackend.TENCENT -> tencentSecretId.cleanCredential().isNotEmpty() &&
            tencentSecretKey.cleanCredential().isNotEmpty()

        VoiceBackend.AZURE -> AzureAsrEndpoint.normalize(azureBaseUrl).isSuccess &&
            azureSpeechKey.cleanCredential().isNotEmpty()

        VoiceBackend.BAIDU -> baiduSpeechApiKey.cleanCredential().isNotEmpty() &&
            baiduSpeechSecretKey.cleanCredential().isNotEmpty()

        VoiceBackend.DEEPGRAM -> deepgramApiKey.cleanCredential().isNotEmpty()

        VoiceBackend.LOCAL -> LocalAsrManager.isReady(appContext, localAsrModel)

        else -> isValidHost(host)
    }

    /** 本地离线语音模型目录 ID（位于 `noBackupFilesDir/offline_asr/models/`） */
    var localAsrModel: String
        get() = strOr(KEY_LOCAL_ASR_MODEL, "").orEmpty().trim()
        set(value) = sp.edit { putString(KEY_LOCAL_ASR_MODEL, LocalAsrManager.sanitizeId(value)) }

    /** 本地离线语音 CPU 推理线程数（1..4，默认 2） */
    var localAsrThreads: Int
        get() = intOr(KEY_LOCAL_ASR_THREADS, DEFAULT_LOCAL_ASR_THREADS).coerceIn(1, 4)
        set(value) = sp.edit { putInt(KEY_LOCAL_ASR_THREADS, value.coerceIn(1, 4)) }

    /** 本地离线语音提示语种（空串=自动，供 SenseVoice / Whisper 等多语种模型使用） */
    var localAsrLang: String
        get() = strOr(KEY_LOCAL_ASR_LANG, "").orEmpty().trim()
        set(value) = sp.edit { putString(KEY_LOCAL_ASR_LANG, value.trim().take(16)) }

    /**
     * 拼接后的 WebSocket 地址。
     *
     * [host] 与 [port] 的 getter 已保证取值合法（host 经 [normalizeHost] 规范化、port 钳到有效区间），
     * 因此这里的字面拼接不会再产出 OkHttp 会拒绝的地址。
     */
    val wsUrl: String get() = "ws://$host:$port"

    // ── 在线翻译（BYOK：用户自带 API Key，2026-09-30 起） ──

    /**
     * 翻译总开关（默认关闭）。
     *
     * 关闭时功能面板连「翻译」键都不出现（见 `PinyinKeyboardView.renderFunctionPanel`），
     * 也就不会有任何误触发起的网络请求；开启后仍需在「翻译设置」页填好凭据才可用。
     */
    var translateEnabled: Boolean
        get() = boolOr(KEY_TRANSLATE_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_TRANSLATE_ENABLED, value) }

    /**
     * 翻译服务提供方 id（见 [TranslationProviderId]）。
     *
     * 键**缺失**（用户从未动过服务方下拉）时按「已填的凭据」推导，而不是直接回落当前默认 ——
     * 这是 2026-09-30 起的升级回归：第一版默认是 Azure，而 `providerTouched` 闸门只在
     * 用户动过下拉时才写键，于是「填了 Azure Key、从没碰过下拉」的老用户升级后会落到新默认（阿里云），
     * 凭据为空 ⇒ 翻译直接不可用、提示还指向「填写阿里云凭据」；更糟的是导出会把推导结果写进备份，
     * 换机后**永远回不去**（与 rareTier3「升级丢档 → 备份固化」同一失效模式）。
     *
     * 只做「读取时推导」、不写盘：IME、设置页摘要、备份导出三条路径读到同一个值，且无副作用；
     * 用户一碰下拉就会写入显式选择，此后按显式值走。未知取值仍由 [TranslationProviderId.of] 回落。
     */
    var translateProvider: String
        get() {
            val stored = strOr(KEY_TRANSLATE_PROVIDER, null)
            if (stored != null) return TranslationProviderId.of(stored).id
            return TranslationProviderId.entries.firstOrNull { hasCredentialFor(it) }?.id
                ?: TranslationProviderId.DEFAULT.id
        }
        set(value) = sp.edit { putString(KEY_TRANSLATE_PROVIDER, TranslationProviderId.of(value).id) }

    /**
     * 该家是否已有可用凭据（仅供上面「键缺失时推导」使用）。
     *
     * 判据必须与 [providerOf] **逐字对齐**：那里所有凭据都先走 [cleanCredential]（剥零宽 / BOM / NBSP
     * 再 trim），这里若用 `isNotBlank()`，一个纯零宽字符的「假凭据」会让摘要说「已配置」而点翻译
     * 说「未配置」（2026-10-01 复审 L-231：L-228 只对齐了 joinUrl 那半）。
     */
    private fun hasCredentialFor(id: TranslationProviderId): Boolean = when (id) {
        TranslationProviderId.ALIYUN ->
            aliyunAccessKeyId.cleanCredential().isNotEmpty() &&
                aliyunAccessKeySecret.cleanCredential().isNotEmpty()

        TranslationProviderId.AZURE -> azureApiKey.cleanCredential().isNotEmpty()

        TranslationProviderId.BAIDU ->
            baiduAppId.cleanCredential().isNotEmpty() && baiduSecretKey.cleanCredential().isNotEmpty()

        TranslationProviderId.BAIDU_LLM ->
            baiduLlmAppId.cleanCredential().isNotEmpty() && baiduLlmApiKey.cleanCredential().isNotEmpty()

        TranslationProviderId.DEEPL -> deeplApiKey.cleanCredential().isNotEmpty()

        // OpenAI 兼容多一道端点校验（2026-10-01，L-228）：`providerOf` 还要求 joinUrl 能解析出
        // URL，少了这一条会出现「摘要说已配置、点翻译说未配置」的自相矛盾。
        // ⚠ 还要求**必须是 https**（2026-10-03，L-513）：只判「能解析」时 `http://` 会一路放行到
        // 「已配置：…」摘要，直到第一次点翻译才被 `INSECURE` 拒掉 —— 配置信任链在这里断裂，
        // 而平台层对用户自填的域名没有兜底（见 `network_security_config` 的说明）。
        // ⚠ 2026-10-03 修复 L-811：判据收敛到 `OpenAiTranslator.isReady`（**唯一真源**）——
        // 此前这份「端点必须 https」的事实只写在运行链路的对面（`providerOf` 只判「能解析」），
        // 两边分叉 ⇒ `http://` 端点时摘要说已配置、点翻译必报 INSECURE。这里不再自己拼判据。
        TranslationProviderId.OPENAI -> OpenAiTranslator.isReady(
            openAiApiKey, openAiModel, openAiBaseUrl, openAiChatPath,
        )
    }

    /**
     * 当前生效的服务方是否**凭据完整可用**（含 OpenAI 兼容的 https 端点要求）。
     *
     * ⚠ 设置页**不要**用它判「保存提示」（2026-10-03，L-546）：那边的判据是「本页选中的那家」，
     * 而本方法走全局 `translateProvider`，在键未写入时会逐家推导 ⇒ 已配好 DeepL 的用户编辑
     * 「阿里云」时会被判成「已配置」。本方法保留给「当前生效服务方是否可用」这类全局问句。
     */
    internal fun currentProviderConfigured(): Boolean =
        hasCredentialFor(TranslationProviderId.of(translateProvider))

    /**
     * 「翻译不可用」的**成因**（2026-10-03，L-815）。
     *
     * 为什么要分因：`providerOf` 把「凭据齐备 + 端点是 https」收成**一个**判据（`isReady`）之后，
     * `null` 这个结果就**不再区分**「Key / 模型名没填」与「Base URL 写成 `http://`」——
     * 而这两种情况下用户该做的事完全相反（去填凭据 vs 去改地址）。
     * 合并判据时若不同时把「未满足」这一态变成可分因，就会把有用的错误归因一起吞掉：
     * http 端点用户会被引导去检查已经填好的 Key 与模型名。
     *
     * 判据与 [hasCredentialFor] / `providerOf` 同源（端点部分走 [OpenAiTranslator.endpointReady]），
     * 本方法只做**归因**，不新增事实。
     */
    internal fun translateNotReadyReason(): TranslateNotReady {
        val id = TranslationProviderId.of(translateProvider)
        if (id != TranslationProviderId.OPENAI) {
            return if (hasCredentialFor(id)) TranslateNotReady.NONE else TranslateNotReady.MISSING_CREDENTIAL
        }
        // OpenAI 兼容：先判凭据、再判端点 —— 顺序反了会把「没填 Key」说成「地址要 https」
        if (openAiApiKey.cleanCredential().isEmpty() || openAiModel.cleanCredential().isEmpty()) {
            return TranslateNotReady.MISSING_CREDENTIAL
        }
        return if (OpenAiTranslator.endpointReady(openAiBaseUrl, openAiChatPath)) {
            TranslateNotReady.NONE
        } else {
            TranslateNotReady.ENDPOINT
        }
    }

    /** [translateNotReadyReason] 的取值（`NONE` = 可用）。 */
    internal enum class TranslateNotReady {
        /** 凭据与端点都齐备，可以发请求 */
        NONE,

        /** 凭据没填 / 填了空白：用户该去「翻译设置」或 OpenAI 配置页填 Key 与模型名 */
        MISSING_CREDENTIAL,

        /**
         * 凭据齐备但端点不合格（`http://` 或解析不出来）：用户该去改 Base URL。
         * 与 [MISSING_CREDENTIAL] 必须分开 —— 合并会把用户引向错误的页面。
         */
        ENDPOINT,
    }

    // ── 「哪些算翻译原文」：范围模式 + 单次字节上限，**按 Provider 各一份**（2026-09-30）──

    /**
     * 「哪些内容算翻译原文」的模式（见 [TranslationScope]），每家 Provider 各一份。
     *
     * 存 id 字符串并走 [TranslationScope.of] 归一：脏备份（未知 id）不会带进运行期。
     */
    internal fun translateScopeOf(id: TranslationProviderId): String =
        TranslationScope.of(strOr(scopeKeyOf(id), null)).id

    internal fun setTranslateScopeOf(id: TranslationProviderId, value: String) {
        sp.edit {
            val v = TranslationScope.of(value).id
            // 等于默认就**删键**（2026-10-02 修复 L-425 的后半）：与 [setTranslateMaxBytesOf] 同款 ——
            // 否则用户只要在「原文范围」页选过一次（哪怕选回默认档），键就落下去了，导出段
            // 的 `putIfSetString` 见键存在便把**当时的默认**固化成显式值，跨版本默认调整拿不到。
            if (v == TranslationScope.DEFAULT.id) {
                remove(scopeKeyOf(id))
            } else {
                putString(scopeKeyOf(id), v)
            }
        }
    }

    /**
     * 单次翻译的字节上限（UTF-8 字节；超出时从头截断），每家 Provider 各一份。
     *
     * 键缺失时取 [TranslationProviderId.defaultMaxBytes]（已查到的官方值）；读写两侧都钳到
     * [TranslationText.MIN_MAX_BYTES]..[TranslationText.MAX_MAX_BYTES] —— 导入的是一份外部文件，
     * `0` 或 `Int.MAX_VALUE` 这类值不钳住就会进运行期（前者让原文恒为空、后者绕过读取上限）。
     */
    internal fun translateMaxBytesOf(id: TranslationProviderId): Int {
        val stored = intOr(maxBytesKeyOf(id), id.defaultMaxBytes)
        // `< MIN` 视为「未设置」⇒ 回落该家默认（2026-10-02，L-434）：界面里「清空 / 0」的
        // 语义是「恢复出厂默认」，而 `coerceIn` 会把它钳成 1 —— 手改或损坏的备份
        // （`translate_max_bytes_x: 0`）导入后该家会变成「每次只翻 1 字节」，
        // 叠加「读取窗口跟着上限走」（L-427）后两档必然失败、提示还归因错误。
        return if (stored < TranslationText.MIN_MAX_BYTES) {
            id.defaultMaxBytes
        } else {
            stored.coerceAtMost(TranslationText.MAX_MAX_BYTES)
        }
    }

    internal fun setTranslateMaxBytesOf(id: TranslationProviderId, value: Int) {
        sp.edit {
            val v = if (value < TranslationText.MIN_MAX_BYTES) {
                id.defaultMaxBytes
            } else {
                value.coerceAtMost(TranslationText.MAX_MAX_BYTES)
            }
            // 等于该家默认就**删键**（2026-10-01，L-255）：否则打开过一次「原文范围」页就把这家
            // 钉死在当时的默认值，将来抬高默认（如 DeepL）老用户拿不到
            if (v == id.defaultMaxBytes) {
                remove(maxBytesKeyOf(id))
            } else {
                putInt(maxBytesKeyOf(id), v)
            }
        }
    }

    /**
     * 范围模式的存储键。
     *
     * 用 `when` 而不是拼字符串（`"translate_scope_" + id.id`）：导出 / 导入白名单要显式引用
     * `KEY_*` 常量，[PrefsBackupCoverageTest] 的源码对拍才看得见这些键 —— 拼出来的键名
     * 会让「新增键必须进两份白名单」的守卫静默失效。
     */
    private fun scopeKeyOf(id: TranslationProviderId): String = when (id) {
        TranslationProviderId.ALIYUN -> KEY_TRANSLATE_SCOPE_ALIYUN
        TranslationProviderId.AZURE -> KEY_TRANSLATE_SCOPE_AZURE
        TranslationProviderId.BAIDU -> KEY_TRANSLATE_SCOPE_BAIDU
        TranslationProviderId.BAIDU_LLM -> KEY_TRANSLATE_SCOPE_BAIDU_LLM
        TranslationProviderId.DEEPL -> KEY_TRANSLATE_SCOPE_DEEPL
        TranslationProviderId.OPENAI -> KEY_TRANSLATE_SCOPE_OPENAI
    }

    /** 字节上限的存储键（同上，不拼字符串） */
    private fun maxBytesKeyOf(id: TranslationProviderId): String = when (id) {
        TranslationProviderId.ALIYUN -> KEY_TRANSLATE_MAX_BYTES_ALIYUN
        TranslationProviderId.AZURE -> KEY_TRANSLATE_MAX_BYTES_AZURE
        TranslationProviderId.BAIDU -> KEY_TRANSLATE_MAX_BYTES_BAIDU
        TranslationProviderId.BAIDU_LLM -> KEY_TRANSLATE_MAX_BYTES_BAIDU_LLM
        TranslationProviderId.DEEPL -> KEY_TRANSLATE_MAX_BYTES_DEEPL
        TranslationProviderId.OPENAI -> KEY_TRANSLATE_MAX_BYTES_OPENAI
    }

    // ── 凭据的加密落盘（2026-09-30 起，见 CredentialCrypto） ──

    private val TAG = "Prefs"

    // 凭据明文的缓存持有者在 companion object 里 —— 必须**进程级**，原因见那里的 KDoc
    // （2026-10-01，L-298）。

    /**
     * 软件密钥件（见 [LocalCredentialCipher]）。
     *
     * 只在 Keystore 不可用（本机无锁屏，`keystore2` 报 `User ECDH key missing`）时才真正创建；
     * Keystore 正常的设备上这个文件不存在，凭据仍是 `v1:` 密文。
     */
    private val credentialKeyFile: java.io.File
        get() = java.io.File(appContext.filesDir, LocalCredentialCipher.FILE_NAME)

    /**
     * 当前**只在内存、未落盘**的凭据键（空集合 = 全部已落盘）。
     *
     * 供两个设置页的显式保存如实报告（2026-10-02，L-355）：加密不可用时（锁屏）值只进内存，
     * 而回读核对比的是同一个 getter（命中缓存）⇒ 必然「相等」，仅靠字符串比对揭不穿 —— 必须由写侧记账。
     */
    internal fun unpersistedCredentialKeys(): Set<String> = unpersistedCredentials.toSet()

    /**
     * 当前是否有凭据以软件密钥（`v2:`）落盘。
     *
     * 只读原始 SP 值的前缀，不解密、不触发 Keystore、不建密钥件 —— 进入设置页时调一次即可。
     * 密钥件从不删除（Keystore 恢复后新写入改走 Keystore，旧文件还在），
     * 故不能用密钥件是否存在判断「当前是否还有凭据在用软件密钥」。
     * 键清单与 [readCredential] / [writeCredential] 的目标同源，新增凭据键时须同步这里。
     */
    internal fun hasLocalEncryptedCredential(): Boolean {
        val keys = listOf(
            KEY_XF_APP_ID, KEY_XF_API_KEY, KEY_XF_API_SECRET,
            KEY_OAI_API_KEY, KEY_ALI_API_KEY,
            KEY_TENCENT_SECRET_ID, KEY_TENCENT_SECRET_KEY,
            KEY_AZURE_ASR_API_KEY, KEY_BAIDU_ASR_API_KEY, KEY_BAIDU_ASR_SECRET_KEY,
            KEY_BAIDU_TOKEN, KEY_DEEPGRAM_API_KEY,
            KEY_AZURE_API_KEY, KEY_BAIDU_APP_ID, KEY_BAIDU_SECRET_KEY,
            KEY_ALIYUN_ACCESS_KEY_ID, KEY_ALIYUN_ACCESS_KEY_SECRET,
            KEY_DEEPL_API_KEY, KEY_BAIDU_LLM_APP_ID, KEY_BAIDU_LLM_API_KEY,
            KEY_OPENAI_API_KEY,
        )
        return keys.any { LocalCredentialCipher.isLocal(strOr(it, "").orEmpty()) }
    }

    /**
     * 读凭据：缓存 → 软件密钥密文（`v2:`）→ Keystore 解密 → 明文旧值一次性迁移。
     *
     * `v2:` 必须**先**分流（见 [LocalCredentialCipher]）：它既不是 Keystore 密文形态、也不该落到
     * 「明文迁移」分支，否则密文会被当成用户手填的凭据再加密一次（L-1069 同型的永久损坏）。
     *
     * 三种情况：
     *  1. 空值 ⇒ 空串（未配置）；
     *  2. **旧版明文** ⇒ 返回明文并把加密结果写回（迁移）；
     *  3. 密文但解不开 ⇒ 返回空串 + W 日志，等价「未配置」。
     *
     * 第 3 条是关键：绝不能把密文原文当成 Key 用 —— 那会发一次莫名失败的请求，
     * 而用户看到的是「凭据已配置却认证失败」，比「未配置」难查得多。
     *
     * ⚠ 解不开还要再分两种（2026-10-30 修 L-1462）：**永久**解不开（换机 / 密钥失效 /
     * 密文损坏）才把空串写进缓存；**暂时**解不开（锁屏时 `setUnlockedDeviceRequired` 让密钥
     * 不可用）**绝不缓存** —— 缓存就等于「一次锁屏 = 本进程内凭据永久未配置」，用户解锁后
     * 打开凭据页看到整页空字段，以为凭据丢了（磁盘上的密文其实完好）。暂时失败只把下一次
     * 尝试推迟 [CREDENTIAL_RETRY_MS]，既不让锁屏期间每次读都跑一遍 Keystore，也不会卡住解锁后的读取。
     */
    private fun readCredential(key: String, retry: Int = 0): String {
        credentialCache[key]?.let { return it }
        // 暂时解不开（锁屏）时的重试闸：闸内直接答「这次读不出」，不再跑 Keystore、也不再刷日志。
        // 闸只有 1 秒：用户解锁后打开凭据页，第一次读就落在闸外（人手不可能比 1 秒更快）。
        if (System.currentTimeMillis() < credentialRetryAt) return ""
        val raw = strOr(key, "").orEmpty()
        if (raw.isEmpty()) return ""
        // 软件密钥密文（`v2:`，见 LocalCredentialCipher）：先分流，不能落到下面的「明文迁移」分支 ——
        // 那会把密文当成用户手填的凭据再加密一次（二次加密后永久解不开，L-1069 同型）。
        if (LocalCredentialCipher.isLocal(raw)) {
            val plain = LocalCredentialCipher.decrypt(credentialKeyFile, raw)
            if (plain == null) {
                // 先分「暂时读不出」与「永久解不开」——与 Keystore 的 Transient/Permanent 同口径。
                // 密钥件在、这次读失败（IO 抖动）时若也缓存空串，一次抖动就等于「本进程内凭据全消失」，
                // 用户重开页面看到整页空框、以为凭据被偷（2026-11-01）。
                if (LocalCredentialCipher.keyState(credentialKeyFile) ==
                    LocalCredentialCipher.KeyState.UNREADABLE
                ) {
                    credentialRetryAt = System.currentTimeMillis() + CREDENTIAL_RETRY_MS
                    Diagnostics.w(TAG, "密钥件暂时读不出，本次按未配置处理，稍后重试")
                    return ""
                }
                // 解密期间被改写（删除 / 换值）：与成功分支同一道闸（2026-11-04）。
                // 缺了它，用户在另一线程重填并保存的新值会被这一行覆写成空串 —— 本进程内一直
                // 显示「未配置」直到重启（v1 的 Keystore 分支早就有这条，v2 只补了一半）。
                if (strOr(key, "").orEmpty() != raw) {
                    Diagnostics.w(TAG, "凭据在解密期间被改写，改读新值（软件密钥分支）")
                    return if (retry >= 1) "" else readCredential(key, retry + 1)
                }
                // 密钥件丢了 / 长度不对 / 密文被改：永久解不开，等价「未配置」并要求重填（可缓存）
                Diagnostics.w(TAG, "凭据解密失败（软件密钥缺失或密文损坏），按未配置处理，需重新填写")
                credentialCache[key] = ""
                return ""
            }
            // 解密期间被改写（删除 / 换值）与 Ok 分支同口径：不把旧值回填缓存
            if (strOr(key, "").orEmpty() != raw) {
                Diagnostics.w(TAG, "凭据在解密期间被改写，改读新值")
                return if (retry >= 1) plain else readCredential(key, retry + 1)
            }
            credentialCache[key] = plain
            return plain
        }
        if (!CredentialCrypto.looksEncrypted(raw)) {
            Diagnostics.i(TAG, "凭据迁移: 明文 → Keystore 密文")
            // ⚠ 顺序是「先加密、再比对、最后落盘」（2026-10-02 先前把闸放在加密
            // 之前，两次 `getString` 紧邻 ⇒ 必然相等 ⇒ 闸等于没挡）。加密是慢操作（本机实测约 1.1 ms），
            // 期间别的 `Prefs` 实例写入新值时，这里会把旧明文重新加密写回磁盘 ——
            // 缓存与**磁盘**一起回退，正是 L-342 要根除的场景（连重启都恢复不回来）。
            // 这里不复用 [writeCredential]：那条路径没有「比对期望旧值」这一步，
            // 而本分支的判据必须在加密之后、提交之前，形态不同。
            val encrypted = CredentialCrypto.encrypt(raw)
                ?: LocalCredentialCipher.encrypt(credentialKeyFile, raw)
            if (strOr(key, "").orEmpty() != raw) {
                Diagnostics.w(TAG, "凭据在迁移期间被改写，改读新值")
                return if (retry >= 1) raw else readCredential(key, retry + 1)
            }
            if (encrypted == null) {
                // 读路径不做不可逆动作（L-1068）：明文本来就在盘上，删掉它等于把「这次加密不了」
                // 变成「这份凭据永久消失」（进程一死就只剩重填）。留在盘上，下次成功写入自会覆盖成密文；
                // 也不记「未落盘」——重启后照样读得到，记了只会在导入 / 保存提示里报假警。
                Diagnostics.w(TAG, "凭据迁移: 加密暂不可用，明文暂留磁盘（加密恢复后自动迁移）")
                credentialCache[key] = raw
                return raw
            }
            credentialCache[key] = raw
            unpersistedCredentials.remove(key)
            sp.edit { putString(key, encrypted) }
            return raw
        }
        return when (val outcome = CredentialCrypto.decryptDetailed(raw)) {
            is CredentialCrypto.DecryptOutcome.Ok -> {
                val plain = outcome.plain
                // 解密是慢操作（Keystore 本机实测约 1.1 ms），期间别的 `Prefs` 实例可能已经写入了新值 ——
                // 无条件回填会把缓存**盖回旧值**，而「凭据不留痕」随后正是拿这个值去比对剪贴板的，
                // 用户刚复制的新 Key 会因此留在剪贴板历史里（2026-10-01，L-298）。
                if (strOr(key, "").orEmpty() != raw) {
                    Diagnostics.w(TAG, "凭据在解密期间被改写，本次不回填缓存（改读新值）")
                    // 2026-10-02 修复 L-422：此前这里直接 `return plain` —— 闸门只挡住了「污染缓存」，
                    // 没挡住「本次结论已过期」：窗口里发生的若是**删除**（用户清空字段并保存），
                    // 紧接着的一次翻译会拿已撤销的凭据发请求。重读一次即收敛（命中新缓存或新磁盘值，
                    // 删除场景得空串）；极端并发下最多重试一次，之后退回旧值并留 W，不做无限重读。
                    return if (retry >= 1) plain else readCredential(key, retry + 1)
                }
                credentialCache[key] = plain
                plain
            }
            CredentialCrypto.DecryptOutcome.Transient -> {
                // 锁屏 / Keystore 未就绪：密钥暂时不可用，密文本身完好。
                // **不写缓存**（写了就是「一次锁屏 = 本进程凭据作废」，见方法 KDoc），
                // 只把下一次尝试推迟 1 秒 —— 锁屏期间每条 Key 最多每 1 秒碰一次 Keystore，
                // 不会把诊断包刷满，解锁后第一次读就是真值。
                credentialRetryAt = System.currentTimeMillis() + CREDENTIAL_RETRY_MS
                Diagnostics.w(TAG, "凭据暂时解不开（锁屏 / Keystore 未就绪），本次按未配置处理，稍后重试")
                ""
            }
            CredentialCrypto.DecryptOutcome.Permanent -> {
                // 必须把「永久解不开」缓存住：旧密文在换机 / 重置后永远解不开，而翻译设置页一次进页
                // 要读这批键十余次 ⇒ 每条都重跑一次 Keystore 解密，还会各刷一条 W 级日志，把诊断包里
                // 真正有用的翻译失败记录挤掉。写侧（writeCredential）与删侧都会覆盖缓存，故缓存空串
                // 不会让用户重填后仍读到旧结论。
                Diagnostics.w(TAG, "凭据解密失败（换机 / Keystore 失效），按未配置处理，需重新填写")
                credentialCache[key] = ""
                ""
            }
        }
    }

    /**
     * 写凭据：清洗（剥不可见字符）→ 加密 → 落盘；加密失败绝不回退成明文（安全优先）。
     *
     * 加密主路是 Keystore（[CredentialCrypto]，`v1:` 密文）；Keystore 不可用时退到**软件密钥**
     * （[LocalCredentialCipher]，`v2:` 密文，密钥件在 `filesDir`）—— 本机无锁屏的设备上 Keystore
     * 建键恒失败，没有这条路凭据就只能留在内存、重启即丢（需求：无锁屏设备也能保存凭据）。
     *
     * 两支都失败时才只留在内存缓存里，同时删掉磁盘上仍可解密的旧密文（fail-closed：宁可让该家
     * 回到「未配置」并如实告知，也不要悄悄退回旧 Key），并把该键记入 [unpersistedCredentialKeys]
     * 供显式保存如实报告（2026-10-02 修复 L-355：此前缓存命中让回读核对必然相等 ⇒ 报「已保存」，
     * 而重启后该家回到「未配置」，用户与日志都看不出真因）。
     */
    private fun writeCredential(key: String, value: String) {
        val cleaned = value.cleanCredential()
        if (cleaned.isEmpty()) {
            credentialCache.remove(key)
            unpersistedCredentials.remove(key)
            sp.edit { remove(key) }
            return
        }
        // 已经是密文就别再加密一次：二次加密的密文解不开（AUTH 失败）却仍被判成「已配置」，
        // 用户只会看到该家翻译莫名失败、日志里也认不出是数据被写坏了（L-1069）。
        // 正常写入的是用户手填的明文凭据，密文形态只可能来自外部导入 / 异常回写 ⇒ 直接拒收。
        // v2 前缀（软件密钥）同口径：漏了它就会被再加密一层，解开后是个 `v2:…` 字符串。
        if (CredentialCrypto.looksEncrypted(cleaned) || LocalCredentialCipher.isLocal(cleaned)) {
            Diagnostics.w(TAG, "凭据写入被拒：入参已是密文形态（拒绝二次加密）")
            return
        }
        // Keystore 不可用（本机无锁屏：keystore2 报 User ECDH key missing）⇒ 退到软件密钥。
        // 两支都失败才维持「只留内存」：这是「没设锁屏密码也能用」的实现点（需求：无锁屏设备也能保存凭据）。
        // 软件密钥的安全等级低一档（密钥与密文同在沙箱），只在 Keystore 真的用不了时才走。
        val keystore = CredentialCrypto.encrypt(cleaned)
        val encrypted = keystore ?: LocalCredentialCipher.encrypt(credentialKeyFile, cleaned)
        if (encrypted == null) {
            Diagnostics.w(TAG, "凭据加密失败（Keystore 与软件密钥均不可用），未落盘（重启后需重新填写）")
            credentialCache[key] = cleaned
            unpersistedCredentials.add(key)
            sp.edit { remove(key) }
            return
        }
        if (keystore == null) {
            Diagnostics.i(TAG, "Keystore 不可用，凭据改用软件密钥加密落盘（长度 ${cleaned.length}）")
        }
        credentialCache[key] = cleaned
        unpersistedCredentials.remove(key)
        sp.edit { putString(key, encrypted) }
    }

    /** 目标语言（见 [TranslationLanguage]）；未知取值回落英文 */
    var translateTarget: String
        get() = TranslationLanguage.of(strOr(KEY_TRANSLATE_TARGET, null)).name
        set(value) = sp.edit { putString(KEY_TRANSLATE_TARGET, TranslationLanguage.of(value).name) }

    /**
     * Azure Translator 订阅密钥；作者不提供、不内置任何共享 Key。
     *
     * **加密落盘**（2026-09-30 起）：走 [readCredential] / [writeCredential] —— Keystore AES-GCM 密文，
     * 密钥材料不出安全硬件；旧版明文值在首次读取时自动迁移。
     */
    var azureApiKey: String
        get() = readCredential(KEY_AZURE_API_KEY)
        set(value) = writeCredential(KEY_AZURE_API_KEY, value)

    /**
     * Azure 资源区域（多服务/区域资源必填；单区域全局资源留空即可）—— 非机密，明文存。
     *
     * **读写两侧都归一**（2026-10-02，L-347）：门户显示的是 `East Asia`，而该头要求
     * `eastasia`。写侧归一让「照抄门户」直接可用；读侧归一让**存量脏值**（升级前填的 `East Asia`）
     * 不必用户重填就自愈 —— 否则该类用户会一直 401，而提示只说「检查凭据」。
     */
    var azureRegion: String
        get() = normalizeAzureRegion(strOr(KEY_AZURE_REGION, "").orEmpty())
        set(value) = sp.edit { putString(KEY_AZURE_REGION, normalizeAzureRegion(value)) }

    /** 百度翻译开放平台 AppID（加密落盘，见 [readCredential]） */
    var baiduAppId: String
        get() = readCredential(KEY_BAIDU_APP_ID)
        set(value) = writeCredential(KEY_BAIDU_APP_ID, value)

    /** 百度翻译开放平台密钥（只参与本地 MD5 签名，绝不进日志与异常信息；加密落盘） */
    var baiduSecretKey: String
        get() = readCredential(KEY_BAIDU_SECRET_KEY)
        set(value) = writeCredential(KEY_BAIDU_SECRET_KEY, value)

    /** 阿里云机器翻译 AccessKey ID（默认服务方，见 [TranslationProviderId.DEFAULT]；加密落盘） */
    var aliyunAccessKeyId: String
        get() = readCredential(KEY_ALIYUN_ACCESS_KEY_ID)
        set(value) = writeCredential(KEY_ALIYUN_ACCESS_KEY_ID, value)

    /** 阿里云机器翻译 AccessKey Secret（进 HMAC-SHA1 签名，绝不进日志；加密落盘） */
    var aliyunAccessKeySecret: String
        get() = readCredential(KEY_ALIYUN_ACCESS_KEY_SECRET)
        set(value) = writeCredential(KEY_ALIYUN_ACCESS_KEY_SECRET, value)

    /** DeepL API Key（Free 密钥以 `:fx` 结尾，Free / Pro 域名由它自动判定；加密落盘） */
    var deeplApiKey: String
        get() = readCredential(KEY_DEEPL_API_KEY)
        set(value) = writeCredential(KEY_DEEPL_API_KEY, value)

    /** 百度大模型文本翻译 APPID（与通用文本翻译是两个服务，分开开通与计费；加密落盘） */
    var baiduLlmAppId: String
        get() = readCredential(KEY_BAIDU_LLM_APP_ID)
        set(value) = writeCredential(KEY_BAIDU_LLM_APP_ID, value)

    /** 百度大模型文本翻译 API Key（Bearer 鉴权；加密落盘） */
    var baiduLlmApiKey: String
        get() = readCredential(KEY_BAIDU_LLM_API_KEY)
        set(value) = writeCredential(KEY_BAIDU_LLM_API_KEY, value)

    /**
     * 「留空即默认」字段的统一读法（2026-10-01，L-251）。
     *
     * 设置页会把 getter 的**默认值**灌进输入框，用户打开一次页面再返回就会回写一次，所以存量里
     * 随时可能出现「恰好等于默认值」的字面量。写入侧由 [putDefaulted] 保证它不再堆积（等于默认就
     * 删键），读取侧这里只做一件事：空串回落默认值。
     *
     * 此前这里对「等于默认值」的存量**返回空串**（想用「值为空」表达「没配过」）。出发点可以理解，
     * 但八个字段里 `openAiBaseUrl` 的下游 [OpenAiTranslator.joinUrl] 拿到空串是**直接失败**而不是
     * 回落默认 —— 于是「打开一次 OpenAI 设置页再返回」就让 OpenAI 兼容翻译整体不可用，而且重填
     * 同一个 URL 也无效（2026-10-01，L-293）。同款症状还让提示词框显示为空、并误报缺
     * `{{text}}`（L-294）。「未配置」这个概念由写入侧的**删键**表达，不能由读值表达。
     */
    private fun defaulted(stored: String, fallback: String): String = stored.ifBlank { fallback }

    /**
     * 「留空即默认」字段的统一写法（与 [defaulted] 配对，2026-10-01 修复 L-293）。
     *
     * 清洗后为空、或恰好等于默认值 ⇒ **删键**，不写死字面量 —— 这样 App 升级默认值时老用户能跟着
     * 拿到新值（口径同 [openAiTimeoutSec] 的 setter，2026-10-01 修复 L-255）。
     *
     * 清洗分两档（2026-10-03，L-715）：
     *  - [multiline] = true（提示词 / 配置名 / 目标语言）走 [cleanPromptText]，**保留换行** ——
     *    这些字段本就是多行文本（设置页 `textMultiLine`，且默认提示词自带 `\n`），用严格版会把它压平，
     *    还会让下面「值 == 默认值就删键」的判据失效（默认提示词被剥成单行 ⇒ 显式写键 ⇒ 将来改默认值
     *    这批用户永远拿不到新默认）。
     *  - 其余（Base URL / 三个 path）走 [cleanCredential] 严格版：这些值要进 URL 与 HTTP 头，
     *    换行是**非法**字符，留着会让 [OpenAiTranslator.joinUrl] 直接解析失败。
     */
    private fun putDefaulted(
        key: String,
        value: String,
        fallback: String,
        multiline: Boolean = false,
    ) = sp.edit {
        val v = if (multiline) value.cleanPromptText() else value.cleanCredential()
        if (v.isEmpty() || v == fallback) remove(key) else putString(key, v)
    }

    /**
     * OpenAI 兼容：配置名称（仅用于列表与摘要显示，如 `DeepSeek` / `本地 Ollama`）。
     *
     * 多配置档（新增 / 复制 / 删除 / 导入导出）尚未实现；当前只支持单档的完整配置。
     */
    var openAiName: String
        get() = defaulted(strOr(KEY_OPENAI_NAME, "").orEmpty(), OpenAiTranslator.DEFAULT_PROFILE_NAME)
        set(value) = putDefaulted(KEY_OPENAI_NAME, value, OpenAiTranslator.DEFAULT_PROFILE_NAME, multiline = true)

    /**
     * OpenAI 兼容服务的 Base URL（留空即用 [OpenAiTranslator.DEFAULT_BASE_URL]，当前指向 DeepSeek 官方 ——
     *
     * 原样保存用户输入（只剥不可见字符，不补 `https://`、不剥尾部端点）：规范化放在
     * [OpenAiTranslator.joinUrl] 里做 —— 存归一后的值会让用户看不到自己填的是什么，出问题时无从对照。
     *
     * ⚠ 与另外三个路径键同口径走 [putDefaulted]（2026-10-01，L-288）：`joinUrl` 内部只做
     * `trim()`，挡不住从网页复制时混进来的 NBSP / 零宽字符，而解析结果在两处被消费
     * （[hasCredentialFor] 与 [openAiConfig]）—— 口径不一致就会出现「摘要说未配置、却能翻译」。
     */
    var openAiBaseUrl: String
        get() = defaulted(strOr(KEY_OPENAI_BASE_URL, "").orEmpty(), OpenAiTranslator.DEFAULT_BASE_URL)
        set(value) = putDefaulted(KEY_OPENAI_BASE_URL, value, OpenAiTranslator.DEFAULT_BASE_URL)

    /** OpenAI 兼容服务的 API Key（Bearer 鉴权；**加密落盘**，界面与日志都不回显） */
    var openAiApiKey: String
        get() = readCredential(KEY_OPENAI_API_KEY)
        set(value) = writeCredential(KEY_OPENAI_API_KEY, value)

    /** OpenAI 兼容服务的模型名（如 `gpt-4o-mini` / `qwen3.8-flash-free`）；空 = 未配置 */
    var openAiModel: String
        get() = strOr(KEY_OPENAI_MODEL, "").orEmpty()
        // 与同页其它字符串字段同口径：走 cleanCredential 去掉复制粘贴带进来的 NBSP / ZWSP /
        // 全角空格（2026-10-02）。只 trim 时「是否已配置」的判据看着正常，
        // 请求真发出去必然 404 / 参数被拒 ⇒ 归 PARAM/AUTH，用户按提示核对 Key、路径、语言都查不出真因。
        set(value) = sp.edit { putString(KEY_OPENAI_MODEL, value.cleanCredential()) }

    /** 对话端点路径（默认 `/chat/completions`；换网关只改这一项即可，不必等 App 更新） */
    var openAiChatPath: String
        get() = defaulted(strOr(KEY_OPENAI_CHAT_PATH, "").orEmpty(), OpenAiTranslator.DEFAULT_CHAT_PATH)
        set(value) = putDefaulted(KEY_OPENAI_CHAT_PATH, value, OpenAiTranslator.DEFAULT_CHAT_PATH)

    /** 模型列表端点路径（默认 `/models`；「获取模型」用它，服务端没实现也不影响翻译） */
    var openAiModelsPath: String
        get() = defaulted(strOr(KEY_OPENAI_MODELS_PATH, "").orEmpty(), OpenAiTranslator.DEFAULT_MODELS_PATH)
        set(value) = putDefaulted(KEY_OPENAI_MODELS_PATH, value, OpenAiTranslator.DEFAULT_MODELS_PATH)

    /** 目标语言（自由文本：简体中文 / 繁體中文（台灣）/ 粤语 / 古文…，进 `{{target_language}}`） */
    var openAiTargetLanguage: String
        get() = defaulted(
            strOr(KEY_OPENAI_TARGET_LANGUAGE, "").orEmpty(),
            OpenAiTranslator.DEFAULT_TARGET_LANGUAGE,
        )
        // 目标语言是单行值，但用户可能从网页复制带零宽/全角空格的形态 ⇒ 仍走宽松版（L-715）
        set(value) = putDefaulted(KEY_OPENAI_TARGET_LANGUAGE, value, OpenAiTranslator.DEFAULT_TARGET_LANGUAGE, multiline = true)

    /** System 提示词（可整段改写；支持 `{{text}}` / `{{target_language}}` / `{{source_language}}` / `{{date}}`） */
    var openAiSystemPrompt: String
        get() = defaulted(strOr(KEY_OPENAI_SYSTEM_PROMPT, "").orEmpty(), OpenAiTranslator.DEFAULT_SYSTEM_PROMPT)
        // ⚠ `multiline = true`：提示词**保留换行**（L-715）。用严格版会把多行提示词压成一行，
        // 还会让「值 == 默认值就删键」失效 ⇒ 恢复默认后变成显式写键 ⇒ 将来改默认值这批用户拿不到新值。
        // （写成单行是刻意的：守卫要按 `putDefaulted(<键名>` 定位，跨行会让锚点失配）
        set(value) = putDefaulted(KEY_OPENAI_SYSTEM_PROMPT, value, OpenAiTranslator.DEFAULT_SYSTEM_PROMPT, multiline = true)

    /** User 提示词模板（同上；变量替换见 [OpenAiTranslator.applyTemplate]） */
    var openAiUserPrompt: String
        get() = defaulted(strOr(KEY_OPENAI_USER_PROMPT, "").orEmpty(), OpenAiTranslator.DEFAULT_USER_PROMPT)
        // 默认模板本身就含一个 `\n`（`…只返回译文：\n{{text}}`）⇒ 同样必须走宽松版（L-715）
        set(value) = putDefaulted(KEY_OPENAI_USER_PROMPT, value, OpenAiTranslator.DEFAULT_USER_PROMPT, multiline = true)

    /** Temperature；空串 = 不发送该参数（部分推理模型不接受它） */
    var openAiTemperature: String
        get() = strOr(KEY_OPENAI_TEMPERATURE, "").orEmpty()
        set(value) = sp.edit { putString(KEY_OPENAI_TEMPERATURE, value.trim()) }

    /** Top P；空串 = 不发送 */
    var openAiTopP: String
        get() = strOr(KEY_OPENAI_TOP_P, "").orEmpty()
        set(value) = sp.edit { putString(KEY_OPENAI_TOP_P, value.trim()) }

    /** Max Tokens；空串 = 不发送 */
    var openAiMaxTokens: String
        get() = strOr(KEY_OPENAI_MAX_TOKENS, "").orEmpty()
        set(value) = sp.edit { putString(KEY_OPENAI_MAX_TOKENS, value.trim()) }

    /** 自定义请求头（一行一条 `Key: Value`；`Authorization` 会被忽略，它由 API Key 字段独占） */
    var openAiExtraHeaders: String
        get() = strOr(KEY_OPENAI_EXTRA_HEADERS, "").orEmpty()
        // 写入侧与导入侧**共用同一长度闸**（2026-10-02，L-375）：此前闸只在导入侧（[asString]），
        // 而导出侧不设限 ⇒ 自产的包会被自己的导入端拒收该键 —— 直接违反本仓「自产的包必须自己导得
        // 回来」的约定，且清单说「包含」、导入说「忽略」，两个数字互相矛盾。
        set(value) = sp.edit { putString(KEY_OPENAI_EXTRA_HEADERS, value.capForBackup(KEY_OPENAI_EXTRA_HEADERS)) }

    /** 自定义请求体 JSON（**最高优先级**：同名键覆盖标准参数，厂商私有参数写这里） */
    var openAiExtraJson: String
        get() = strOr(KEY_OPENAI_EXTRA_JSON, "").orEmpty()
        // 写入侧闸同 [openAiExtraHeaders]（2026-10-02，L-375）：超限截尾后会是非法 JSON，
        // 设置页的 `isValidExtraJson` 会当场报错 —— 比「导出成功、导入静默丢键」好
        set(value) = sp.edit { putString(KEY_OPENAI_EXTRA_JSON, value.capForBackup(KEY_OPENAI_EXTRA_JSON)) }

    /** 响应解析路径（默认 `choices[0].message.content`；换协议如 `output_text` 只改这一项） */
    var openAiResponsePath: String
        get() = defaulted(strOr(KEY_OPENAI_RESPONSE_PATH, "").orEmpty(), OpenAiTranslator.DEFAULT_RESPONSE_PATH)
        set(value) = putDefaulted(KEY_OPENAI_RESPONSE_PATH, value, OpenAiTranslator.DEFAULT_RESPONSE_PATH)

    /** 整体超时（秒）：大模型首字延迟不可控，钳到 5~300 秒 */
    var openAiTimeoutSec: Int
        get() = intOr(KEY_OPENAI_TIMEOUT_SEC, OpenAiTranslator.DEFAULT_TIMEOUT_SEC)
            .coerceIn(TIMEOUT_MIN_SEC, TIMEOUT_MAX_SEC)
        // 等于默认值就**删键**而不是写死（2026-10-01，L-255）：口径同 [defaulted] ——
        // 否则「打开过一次设置页」会把当时的默认超时固化，将来调大默认对老用户无效
        set(value) = sp.edit {
            val v = value.coerceIn(TIMEOUT_MIN_SEC, TIMEOUT_MAX_SEC)
            if (v == OpenAiTranslator.DEFAULT_TIMEOUT_SEC) {
                remove(KEY_OPENAI_TIMEOUT_SEC)
            } else {
                putInt(KEY_OPENAI_TIMEOUT_SEC, v)
            }
        }

    /** 最近一次成功获取的模型列表（换行分隔；当前仅写入并随备份迁移，下拉用本次拉取结果） */
    var openAiModelsCache: String
        get() = strOr(KEY_OPENAI_MODELS_CACHE, "").orEmpty()
        // 写入侧闸（2026-10-02，L-375）：这个字段是**服务端可控**的（`/models` 返回几千条时
        // 拼出的名字串可超 64 KB），正是最容易撞上导入侧闸的一个 —— 截尾即可（缓存丢了可重取）
        set(value) = sp.edit {
            putString(KEY_OPENAI_MODELS_CACHE, value.trim().capForBackup(KEY_OPENAI_MODELS_CACHE))
        }

    /** 组装 OpenAI 兼容 Provider 的配置（UI / Prefs / 翻译器共用一处口径） */
    internal val openAiConfig: OpenAiConfig
        get() = OpenAiConfig(
            baseUrl = openAiBaseUrl,
            apiKey = openAiApiKey,
            model = openAiModel,
            chatPath = openAiChatPath,
            modelsPath = openAiModelsPath,
            targetLanguage = openAiTargetLanguage,
            systemPrompt = openAiSystemPrompt,
            userPrompt = openAiUserPrompt,
            temperature = openAiTemperature,
            topP = openAiTopP,
            maxTokens = openAiMaxTokens,
            extraHeaders = openAiExtraHeaders,
            extraJson = openAiExtraJson,
            responsePath = openAiResponsePath,
            timeoutSec = openAiTimeoutSec,
        )

    /**
     * 按当前配置组装翻译 Provider；凭据不全时返回 null（调用方据此提示「先配置」）。
     *
     * 取值口径只此一处：IME 的「翻译」键与设置页的状态摘要都走它，避免两边各列一遍参数。
     */
    internal fun translationProvider(): TranslationProvider? {
        val id = TranslationProviderId.of(translateProvider)
        return translationProvider(id)
    }

    /**
     * 按 [id] 组装 Provider —— **只读该家的凭据**（2026-10-03 修复 L-530 / L-531）。
     *
     * 此前把关凭据的 10 个 getter 全部作为 `providerOf` 的参数求值（Kotlin 的参数在调用前求值）
     * ⇒ 冷缓存下一次翻译要在**主线程**做最多 8 次 TEE 解密（本机实测约 1.1 ms/次 = 约 9 ms 停顿），
     * 而本次只用其中一家；且 `translateProvider` 的 getter 在键未写入时会**逐家探测凭据**
     * （首次使用者必然如此），同帧还会被求值两次。现在 id 只求值一次、凭据只读该家。
     *
     * 调用方若已持有 id（如设置页的下拉选中项），直接传进来即可复用同一次求值。
     */
    internal fun translationProvider(id: TranslationProviderId): TranslationProvider? = when (id) {
        TranslationProviderId.ALIYUN -> TranslationClient.providerOf(
            id,
            aliyunKeyId = aliyunAccessKeyId,
            aliyunKeySecret = aliyunAccessKeySecret,
        )

        TranslationProviderId.AZURE -> TranslationClient.providerOf(
            id,
            azureKey = azureApiKey,
            azureRegion = azureRegion,
        )

        TranslationProviderId.BAIDU -> TranslationClient.providerOf(
            id,
            baiduAppId = baiduAppId,
            baiduSecret = baiduSecretKey,
        )

        TranslationProviderId.BAIDU_LLM -> TranslationClient.providerOf(
            id,
            baiduLlmAppId = baiduLlmAppId,
            baiduLlmApiKey = baiduLlmApiKey,
        )

        TranslationProviderId.DEEPL -> TranslationClient.providerOf(id, deeplKey = deeplApiKey)

        TranslationProviderId.OPENAI -> TranslationClient.providerOf(id, openAi = openAiConfig)
    }

    /**
     * 带 config 覆盖的 Provider 组装（AI 文本动作专用，2026-10-09）。
     *
     * ⚠ 不做成 [translationProvider] 的默认参数：默认参数在**调用时**求值，会给每次翻译
     * 白加一次 `openAiConfig` 组装（L-530 / L-531 的同款教训：应按 id 只读该家凭据）。
     * 非 OpenAI 家忽略覆盖（动作根本到不了那里，见 [TranslationProviderId.supportsActions]）。
     */
    internal fun translationProvider(id: TranslationProviderId, openAi: OpenAiConfig): TranslationProvider? =
        if (id == TranslationProviderId.OPENAI) {
            TranslationClient.providerOf(id, openAi = openAi)
        } else {
            translationProvider(id)
        }

    /**
     * 等待所有已排队的 `apply()` 真正落盘。
     *
     * 导入结束后要 `killProcess` 重启输入法，而 `apply()` 是异步的、Activity 也不会走
     * onPause/onStop 替我们等 —— IO 压力大时最后一批键可能丢，用户看到的是「导入了一半」。
     * `commit()` 会排到队列末尾并等待其完成（SharedPreferences 的既有语义）。
     */
    internal fun flush(): Boolean =
        runCatching { sp.edit().commit() }.getOrDefault(false)

    // ── 备份导出 / 导入（见 ConfigBackup / ConfigBackupManager） ──

    /**
     * 备份导出：返回全部**可迁移**的键值。
     *
     * 覆盖 [Prefs] 的**全部可迁移键**（隐私开关与派生缓存除外，见 `PrefsBackupCoverageTest`；
     * 连 `update_last_check_at` 这类运行态时间戳也带上）。需求是「所有配置与设置参数都能导出 / 导入」，
     * 少一个键都算漏。照搬该时间戳的副作用
     * 只是新机上首次自动检查更新可能晚一点（最长 7 天），不影响任何功能。
     *
     * `favorite_symbols` 用 null 标记「键不存在」= 从未编辑过（出厂预置 D I Y），
     * 与用户删光的 `"[]"` 是两种语义，导入时必须原样还原，故 null 也要导出。
     */
    internal fun exportForBackup(
        /** 出参：本机配过但读不出来的凭据键，由调用方计入回执（BUG.md L-1117） */
        skippedCredentials: MutableList<String>? = null,
    ): Map<String, ConfigBackup.BackupValue> {
        val out = LinkedHashMap<String, ConfigBackup.BackupValue>()
        fun put(key: String, value: Any?) {
            ConfigBackup.BackupValue.of(value)?.let { out[key] = it }
        }
        put(KEY_HOST, host)
        put(KEY_PORT, port)
        put(KEY_LOCK_SERVER, lockServer)
        put(KEY_LANGUAGE, language)
        put(KEY_PROMPT, prompt)
        put(KEY_STRIP_PUNC, stripTrailingPunc)
        put(KEY_COMPOSING, useComposing)
        put(KEY_SHUANGPIN, useShuangpin)
        put(KEY_T9_QUANPIN, useT9Quanpin)
        put(KEY_SHUANGPIN_SCHEME, shuangpinScheme)
        put(KEY_KB_ENGLISH, keyboardEnglish)
        put(KEY_AUTO_SHOW_KB, autoShowKeyboard)
        put(KEY_HARDWARE_KB, hardwareKeyboardEnabled)
        put(KEY_DEFAULT_MODE, defaultKeyboardMode)
        put(KEY_PREDICT_ENABLED, predictEnabled)
        put(KEY_CANDIDATE_ROWS, candidateRows)
        put(KEY_SHOW_KEY_HINT, showKeyHint)
        put(KEY_SHOW_QUANPIN, showQuanpin)
        put(KEY_USER_LEARNING, userLearning)
        put(KEY_USER_PHRASE_ENABLED, userPhraseEnabled)
        put(KEY_RARE_TIER2, rareTier2)
        put(KEY_RARE_TIER3, rareTier3)
        put(KEY_USE_TRADITIONAL, useTraditional)
        put(KEY_FUZZY_PINYIN, fuzzyPinyinMask)
        put(KEY_VOICE_INPUT, voiceInputEnabled)
        // 后端选择是用户偏好（caps / xf / ... / local），换机必须带走；默认 caps 与缺键回落同值，故不套守卫
        put(KEY_VOICE_BACKEND, voiceBackend)
        put(KEY_LOCAL_ASR_MODEL, localAsrModel)
        put(KEY_LOCAL_ASR_THREADS, localAsrThreads)
        put(KEY_LOCAL_ASR_LANG, localAsrLang)
        put(KEY_TRANSLATE_ENABLED, translateEnabled)
        // ⚠ 这两个键只在**用户真的设置过**时才导出（2026-10-03，L-537）：`translateProvider`
        // 的 getter 在键缺失时按「谁有凭据」逐家推导、`translateTarget` 会回落默认 ⇒ 无条件导出
        // 会把「未设置」固化成显式值。后果：新机上先配好 DeepL，再导入一份旧包（导出时用户还没选过
        // 服务方）⇒ provider 被钉死为推导值，点翻译报「请先填写凭据」而 DeepL 明明已配置。
        // L-425 已为 12 个 scope / maxBytes 键修过同一类问题，这里是漏掉的两个。
        if (sp.contains(KEY_TRANSLATE_PROVIDER)) put(KEY_TRANSLATE_PROVIDER, translateProvider)
        if (sp.contains(KEY_TRANSLATE_TARGET)) put(KEY_TRANSLATE_TARGET, translateTarget)
        // 「哪些算原文」按 Provider 各一份：逐家显式导出（白名单里必须看得见常量名，
        // 否则 PrefsBackupCoverageTest 的源码对拍抓不到这些键）。
        //
        // ⚠ 这 12 个键只导出**用户真的设置过**的（2026-10-02，L-425）：getter 在键缺失时
        // 返回出厂默认，无条件导出会把「当时的默认」固化成显式值 —— 跨版本导入时（默认值已改，
        // 例如 L-307 把百度大模型从 32768 降到 6000）它会被当成用户显式值写回，把默认值的
        // 调整整个吃掉。`putIfSet*` 让「未设置」保持为一个**状态**而不是一个值。
        // 取一次原始值快照、**不做类型假设**（2026-10-02）：
        // - `getInt` / `getString` 对**类型不符**的键会抛 `ClassCastException`（不是返回默认），
        //    而备份导入允许外部文件写进任意类型 ⇒ 一个脏键就让**整次导出**失败，外层只有一句
        //    通用失败文案，用户不知道是哪个键；
        // - `contains` → 再读之间还有竞态（导出跑在后台线程）：期间别的实例 `remove` 掉该键时，
        //    int 侧会读回默认 `0` 并被当成真实值导出。一次快照把两个问题一起消掉。
        val rawValues: Map<String, *> = runCatching { sp.all }.getOrNull().orEmpty()
        fun putIfSetString(exportKey: String, storeKey: String) {
            val v = rawValues[storeKey] as? String ?: return
            put(exportKey, v)
        }
        fun putIfSetInt(exportKey: String, storeKey: String) {
            val v = rawValues[storeKey] as? Int ?: return
            put(exportKey, v)
        }
        putIfSetString(KEY_TRANSLATE_SCOPE_ALIYUN, scopeKeyOf(TranslationProviderId.ALIYUN))
        putIfSetInt(KEY_TRANSLATE_MAX_BYTES_ALIYUN, maxBytesKeyOf(TranslationProviderId.ALIYUN))
        putIfSetString(KEY_TRANSLATE_SCOPE_AZURE, scopeKeyOf(TranslationProviderId.AZURE))
        putIfSetInt(KEY_TRANSLATE_MAX_BYTES_AZURE, maxBytesKeyOf(TranslationProviderId.AZURE))
        putIfSetString(KEY_TRANSLATE_SCOPE_BAIDU, scopeKeyOf(TranslationProviderId.BAIDU))
        putIfSetInt(KEY_TRANSLATE_MAX_BYTES_BAIDU, maxBytesKeyOf(TranslationProviderId.BAIDU))
        putIfSetString(KEY_TRANSLATE_SCOPE_BAIDU_LLM, scopeKeyOf(TranslationProviderId.BAIDU_LLM))
        putIfSetInt(KEY_TRANSLATE_MAX_BYTES_BAIDU_LLM, maxBytesKeyOf(TranslationProviderId.BAIDU_LLM))
        putIfSetString(KEY_TRANSLATE_SCOPE_DEEPL, scopeKeyOf(TranslationProviderId.DEEPL))
        putIfSetInt(KEY_TRANSLATE_MAX_BYTES_DEEPL, maxBytesKeyOf(TranslationProviderId.DEEPL))
        putIfSetString(KEY_TRANSLATE_SCOPE_OPENAI, scopeKeyOf(TranslationProviderId.OPENAI))
        putIfSetInt(KEY_TRANSLATE_MAX_BYTES_OPENAI, maxBytesKeyOf(TranslationProviderId.OPENAI))
        // 凭据：只有「本机配过**且**读得出来」的才进包（BUG.md L-1067）。此前无条件 `put(getter)`，
        // 而 getter 在「没配过」与「密文解不开（换机 / Keystore 失效）」两种情况下都返回空串 ——
        // 空串写进包后，导入侧 `writeCredential` 把空串定义成**删除**，于是「导入一份没配这把钥匙
        // 的备份」会删掉目标机同名的可用凭据，还计成「已设置」。两侧各堵一半：这里不写空值，
        // 导入侧对空串按「未包含」计、与类型不符分开（见 importFromBackup 的 badOrAbsent，L-1118）。
        fun putCredential(key: String) {
            val value = readCredential(key)
            if (value.cleanCredential().isEmpty()) {
                if (sp.contains(key)) {
                    skippedCredentials?.add(key)
                    Diagnostics.w(TAG, "导出跳过读不出的凭据($key)：写进包会在导入端删掉目标机的同名凭据")
                }
                return
            }
            put(key, value)
        }
        putCredential(KEY_AZURE_API_KEY)
        put(KEY_AZURE_REGION, azureRegion)
        putCredential(KEY_BAIDU_APP_ID)
        putCredential(KEY_BAIDU_SECRET_KEY)
        putCredential(KEY_ALIYUN_ACCESS_KEY_ID)
        putCredential(KEY_ALIYUN_ACCESS_KEY_SECRET)
        putCredential(KEY_DEEPL_API_KEY)
        putCredential(KEY_BAIDU_LLM_APP_ID)
        putCredential(KEY_BAIDU_LLM_API_KEY)
        // 讯飞听写三件凭据（加密落盘，与翻译凭据同一套读写助手）
        putCredential(KEY_XF_APP_ID)
        putCredential(KEY_XF_API_KEY)
        putCredential(KEY_XF_API_SECRET)
        // OpenAI 兼容转写：地址是用户填的普通键；模型名的默认值（whisper-1）属非平凡默认，
        // 只在真改过时导出（否则将来换默认模型对这批人永久失效）；Key 与另两家同一套口径。
        put(KEY_OAI_BASE_URL, oaiBaseUrl)
        if (sp.contains(KEY_OAI_MODEL)) put(KEY_OAI_MODEL, oaiModel)
        putCredential(KEY_OAI_API_KEY)
        // 阿里云百炼转写：地址与模型名同款（默认值只在用户改过时导出，否则将来换默认对这批人永久失效），
        // Key 与另两家同一套口径。
        if (sp.contains(KEY_ALI_WS_URL)) put(KEY_ALI_WS_URL, aliWsUrl)
        if (sp.contains(KEY_ALI_MODEL)) put(KEY_ALI_MODEL, aliModel)
        putCredential(KEY_ALI_API_KEY)
        // 腾讯云一句话识别：SecretId / SecretKey 走凭据口径（空值不写）；引擎型号与非平凡默认同款，
        // 只在用户真改过时导出（否则将来换默认型号对这批人永久失效）。
        putCredential(KEY_TENCENT_SECRET_ID)
        putCredential(KEY_TENCENT_SECRET_KEY)
        if (sp.contains(KEY_TENCENT_ENGINE)) put(KEY_TENCENT_ENGINE, tencentEngine)
        // Azure 短音频识别：Base URL 是用户填的普通键；语言码默认 zh-CN 同款「改过才导出」；
        // 订阅密钥与另几家同一套口径。
        put(KEY_AZURE_BASE_URL, azureBaseUrl)
        if (sp.contains(KEY_AZURE_LANGUAGE)) put(KEY_AZURE_LANGUAGE, azureLanguage)
        putCredential(KEY_AZURE_ASR_API_KEY)
        // 百度短语音识别：AK / SK 走凭据口径；dev_pid 默认 1537，属服务端枚举，
        // 「改过才导出」—— 将来换默认档位时，没动过这项的用户才拿得到新默认。
        // ⚠ token 与它的过期时刻是**派生缓存**，刻意不进包（见 `Prefs.baiduToken` 的说明）。
        putCredential(KEY_BAIDU_ASR_API_KEY)
        putCredential(KEY_BAIDU_ASR_SECRET_KEY)
        if (sp.contains(KEY_BAIDU_DEV_PID)) put(KEY_BAIDU_DEV_PID, baiduDevPid)
        // Deepgram：Key 走凭据口径；模型名与语言码同款「改过才导出」
        putCredential(KEY_DEEPGRAM_API_KEY)
        if (sp.contains(KEY_DEEPGRAM_MODEL)) put(KEY_DEEPGRAM_MODEL, deepgramModel)
        if (sp.contains(KEY_DEEPGRAM_LANGUAGE)) put(KEY_DEEPGRAM_LANGUAGE, deepgramLanguage)
        put(KEY_OPENAI_NAME, openAiName)
        put(KEY_OPENAI_BASE_URL, openAiBaseUrl)
        putCredential(KEY_OPENAI_API_KEY)
        put(KEY_OPENAI_MODEL, openAiModel)
        put(KEY_OPENAI_CHAT_PATH, openAiChatPath)
        put(KEY_OPENAI_MODELS_PATH, openAiModelsPath)
        put(KEY_OPENAI_TARGET_LANGUAGE, openAiTargetLanguage)
        put(KEY_OPENAI_SYSTEM_PROMPT, openAiSystemPrompt)
        put(KEY_OPENAI_USER_PROMPT, openAiUserPrompt)
        put(KEY_OPENAI_TEMPERATURE, openAiTemperature)
        put(KEY_OPENAI_TOP_P, openAiTopP)
        put(KEY_OPENAI_MAX_TOKENS, openAiMaxTokens)
        put(KEY_OPENAI_EXTRA_HEADERS, openAiExtraHeaders)
        put(KEY_OPENAI_EXTRA_JSON, openAiExtraJson)
        put(KEY_OPENAI_RESPONSE_PATH, openAiResponsePath)
        put(KEY_OPENAI_TIMEOUT_SEC, openAiTimeoutSec)
        put(KEY_OPENAI_MODELS_CACHE, openAiModelsCache)
        // ⚠ 外观七键与下面两组同款：只在**用户真的改过**时才导出。无条件导出会把「没开过外观页的
        // 那批用户」的当前默认固化成显式值 —— 将来调整默认圆角 / 键高 / 候选字号，对这些用户永久失效，
        // 而且同一台机器上「清数据」与「导入备份」会得到两套观感。
        // 两个平凡默认（字母开关 false、透明 0%）按既有口径不套守卫：缺键回落与显式同值。
        if (sp.contains(KEY_KEY_CORNER_DP)) put(KEY_KEY_CORNER_DP, keyCornerDp)
        if (sp.contains(KEY_KEY_GAP_DP)) put(KEY_KEY_GAP_DP, keyGapDp)
        if (sp.contains(KEY_KEY_HEIGHT_DP)) put(KEY_KEY_HEIGHT_DP, keyHeightDp)
        if (sp.contains(KEY_BOTTOM_HEIGHT_DP)) put(KEY_BOTTOM_HEIGHT_DP, bottomHeightDp)
        if (sp.contains(KEY_BOTTOM_INSET_DP)) put(KEY_BOTTOM_INSET_DP, bottomInsetDp)
        if (sp.contains(KEY_BOTTOM_SHIFT_DP)) put(KEY_BOTTOM_SHIFT_DP, bottomShiftDp)
        put(KEY_KEY_LETTER_UPPERCASE, keyLetterUppercase)
        // 大写只生效一次 / 小写长按转大写：两个开关默认 false，缺键回落与显式同值，
        // 按既有口径不套「用户改过才导出」的守卫
        put(KEY_CAPS_ONE_SHOT, capsOneShot)
        put(KEY_LONGPRESS_LOWER_UPPERCASE, longPressLowerUppercase)
        if (sp.contains(KEY_CANDIDATE_SPACING_DP)) put(KEY_CANDIDATE_SPACING_DP, candidateSpacingDp)
        if (sp.contains(KEY_CANDIDATE_TEXT_SP)) put(KEY_CANDIDATE_TEXT_SP, candidateTextSp)
        // 拼音字号 / 行间隔同款：只在用户真的动过滑杆时才导出（0 = 自动必须原样带走，
        // 否则「自动」会被固化成当时的派生值，改候选字号后拼音不再跟随）
        if (sp.contains(KEY_PINYIN_TEXT_SP)) put(KEY_PINYIN_TEXT_SP, pinyinTextSp)
        if (sp.contains(KEY_PINYIN_LINE_GAP_DP)) put(KEY_PINYIN_LINE_GAP_DP, pinyinLineGapDp)
        // 数字行开关（默认 false）：与「26 键常显大写」同款 —— 缺键回落与显式同值，不套守卫
        put(KEY_NUMBER_ROW_ENABLED, numberRowEnabled)
        put(KEY_IGNORE_SYSTEM_INSETS, ignoreSystemInsets)
        put(KEY_SYMBOL_GRID_EVEN, symbolGridEven)
        put(KEY_TOOLBAR_DIRECTION, toolbarDirectionEnabled)
        put(KEY_TOOLBAR_GALLERY, toolbarGalleryEnabled)
        put(KEY_TOOLBAR_HIDE, toolbarHideEnabled)
        // 数字行文本：与收藏符号 / 拼音字号同款「只在改过时导出」—— 否则会把 10 个默认
        // 字面量固化成用户值，将来调默认顺序对老用户永久失效
        if (sp.contains(KEY_NUMBER_ROW_LABELS)) put(KEY_NUMBER_ROW_LABELS, numberRowLabels)
        if (sp.contains(KEY_T9_SIDE_SYMBOLS)) put(KEY_T9_SIDE_SYMBOLS, t9SideSymbols)
        if (sp.contains(KEY_T9_SIDE_SUB_SYMBOLS)) put(KEY_T9_SIDE_SUB_SYMBOLS, t9SideSubSymbols)
        if (sp.contains(KEY_T9_SIDE_ROWS)) put(KEY_T9_SIDE_ROWS, t9SideRows)
        if (sp.contains(KEY_T9_LEFT_COL_DP)) put(KEY_T9_LEFT_COL_DP, t9LeftColDp)
        if (sp.contains(KEY_T9_RIGHT_COL_DP)) put(KEY_T9_RIGHT_COL_DP, t9RightColDp)
        put(KEY_PAIRED_SYMBOL_CURSOR_INSIDE, pairedSymbolCursorInside)
        put(KEY_KEY_TRANSPARENCY_PERCENT, keyTransparencyPercent)
        // 敲击音效反馈：音色选择与震动档位都是用户偏好，换机必须带走（见 KEY_TAP_* 注释）
        put(KEY_TAP_SOUND_ENABLED, tapSoundEnabled)
        if (sp.contains(KEY_TAP_SOUND_VOLUME)) put(KEY_TAP_SOUND_VOLUME, tapSoundVolume)
        put(KEY_TAP_SOUND_ON_SILENT, tapSoundOnSilent)
        // ⚠ 音量、分组映射与震动档位都只在**用户真的改过**时才导出（与 translate_provider 同款）：
        // 缺键时 getter 回落的是当前默认值，无条件导出会把「那时的默认」固化成显式值 ——
        // 将来调整默认音色 / 默认音量 / 默认档位，对这批用户都失效。档位默认是「中」，属不平凡
        // 默认：连从未开过震动的用户，备份里也会带着 2。两个开关的默认是 false，导出与否等价
        // （新机上缺键回落同样是 false），故不套这道守卫。
        if (sp.contains(KEY_TAP_SOUND_MAP)) put(KEY_TAP_SOUND_MAP, tapSoundMap)
        put(KEY_TAP_VIBRATE_ENABLED, tapVibrateEnabled)
        if (sp.contains(KEY_TAP_VIBRATE_STRENGTH)) put(KEY_TAP_VIBRATE_STRENGTH, tapVibrateStrength)
        // 皮肤两档与主题模式同理（缺键时 getter 回落的是「指定默认」，哪天改默认这批人就拿不到）。
        // ⚠ 皮肤要**先取值再判**：getter 里跑 `ensureSkinSlotsMigrated`（旧单值键 → 双槽位），
        // 迁移之后 contains 才看得到 —— 顺序反了会把「老版本升上来的用户」当成没改过，皮肤丢出备份。
        val lightSkin = skinLightId
        val darkSkin = skinDarkId
        if (sp.contains(KEY_SKIN_LIGHT)) put(KEY_SKIN_LIGHT, lightSkin)
        if (sp.contains(KEY_SKIN_DARK)) put(KEY_SKIN_DARK, darkSkin)
        if (sp.contains(KEY_THEME_MODE)) put(KEY_THEME_MODE, themeMode)
        // ⚠ 顺序串只在用户真的排过序时才导出（2026-10-24 修 L-1481）：缺键时 getter 回落空串，
        // 而无条件导出会把「从没排过序」写成 `""`；导入侧必经 setter（写入即归一成完整序列串）
        // ⇒ 空串被物化成 13 组默认顺序，同一包再导出内容已变（包不幂等），将来调默认顺序这批
        // 用户也拿不到。禁用串不套这道守卫：它的 setter 对空串仍是空串，往返恒等。
        // `contains` 只是快路径（没写过就不必比串）：真正的判据是 [SymbolOrder.isDefault] ——
        // 只判 contains 会漏掉「恢复默认顺序」（写空串过 setter 后落盘成整串默认，键在值等于默认，
        // 实测 L-1481 复核），那正是同一个缺陷的另一个入口。
        if (sp.contains(KEY_SYMBOL_ORDER)) {
            val order = symbolGroupOrder
            if (!SymbolOrder.isDefault(order)) put(KEY_SYMBOL_ORDER, order)
        }
        put(KEY_SYMBOL_DISABLED_GROUPS, symbolDisabledGroups)
        // 底栏标点输出四键：默认值不平凡（全角 / 半角标点），与外观七键同款 —— 只在用户真的改过
        // 时才导出，避免把「当时的缺省」固化成显式值（否则将来调默认对这批人永久失效）。
        if (sp.contains(KEY_PUNCT_COMMA_CN)) put(KEY_PUNCT_COMMA_CN, punctCommaCn)
        if (sp.contains(KEY_PUNCT_COMMA_EN)) put(KEY_PUNCT_COMMA_EN, punctCommaEn)
        if (sp.contains(KEY_PUNCT_PERIOD_CN)) put(KEY_PUNCT_PERIOD_CN, punctPeriodCn)
        if (sp.contains(KEY_PUNCT_PERIOD_EN)) put(KEY_PUNCT_PERIOD_EN, punctPeriodEn)
        put(KEY_FAVORITE_SYMBOLS, favoriteSymbols)
        // 图库目录：换机后这条授权通常已失效，导出侧仍原样带走，导入后由键盘面板检测并提示重绑
        put(KEY_GALLERY_TREE_URI, galleryTreeUri)
        // 导出目录同理：带过去多半也失效，由导出侧「第一张写不进」暴露并请用户重选
        put(KEY_CLIP_EXPORT_TREE_URI, clipExportTreeUri)
        // 图库快贴的「自动返回」是用户偏好（默认关），换机必须带走
        put(KEY_GALLERY_AUTO_RETURN, galleryAutoReturn)
        // 图库面板的缩略图布局（每行张数 / 行高）同为外观偏好，换机带走
        // 图库两键同理：列数与格高都是「用户去过图库设置页才会显式写」的项
        if (sp.contains(KEY_GALLERY_COLUMNS)) put(KEY_GALLERY_COLUMNS, galleryColumns)
        if (sp.contains(KEY_GALLERY_CELL_HEIGHT_DP)) put(KEY_GALLERY_CELL_HEIGHT_DP, galleryCellHeightDp)
        // 悬浮键盘：开关与绑定列表是用户偏好，换机必须带走（缺键回落 = 关 / 空集，与显式同值，不套守卫）；
        // 两份几何只在用户真的拖过 / 换过档时才导出 —— 缺键时的默认值是按当时的屏幕算出来的，
        // 无条件导出会把旧机的像素坐标带进新机。
        put(KEY_FLOATING_ENABLED, floatingKeyboardEnabled)
        put(KEY_FLOATING_APPS, floatingKeyboardApps)
        if (sp.contains(KEY_FLOATING_GEOMETRY_PORTRAIT)) {
            put(KEY_FLOATING_GEOMETRY_PORTRAIT, floatingGeometryPortrait)
        }
        if (sp.contains(KEY_FLOATING_GEOMETRY_LANDSCAPE)) {
            put(KEY_FLOATING_GEOMETRY_LANDSCAPE, floatingGeometryLandscape)
        }
        // 两个定时时刻的默认是 07:00 / 19:00，属不平凡默认：没设过就不带走
        if (sp.contains(KEY_THEME_LIGHT_AT)) put(KEY_THEME_LIGHT_AT, themeLightAtMinutes)
        if (sp.contains(KEY_THEME_DARK_AT)) put(KEY_THEME_DARK_AT, themeDarkAtMinutes)
        put(KEY_UPDATE_LAST_CHECK_AT, updateLastCheckAt)
        return out
    }

    /** 导入报告：成功写入的键数 + 白名单外的键 + 类型/取值不符的键 + 包内为空（未包含）的凭据键 */
    internal class ImportReport(
        val applied: Int,
        val unknown: List<String>,
        val mismatch: List<String>,
        val notIncluded: List<String>,
        /** 归一后仍被滤掉的收藏符号数（L-1168）：不计入 ignored 的话用户看不到静默丢弃。 */
        val filteredItems: Int = 0,
    )

    /**
     * 备份导入（覆盖语义）：按白名单逐键写入，一律走本类 setter。
     *
     * 越界 / 未知取值由 setter 与各消费点的既有归一逻辑兜底（皮肤 id → 默认皮肤、
     * 方案编号 → 自然码、符号顺序 → 补回缺失分组），脏备份不会把非法值带进运行期。
     * 白名单外的键（更高版本生成的备份）忽略并计数，不报错。
     */
    internal fun importFromBackup(values: Map<String, ConfigBackup.BackupValue>): ImportReport {
        var applied = 0
        var filtered = 0
        val unknown = ArrayList<String>()
        val mismatch = ArrayList<String>()
        val notIncluded = ArrayList<String>()

        fun ok() { applied++ }
        fun bad(key: String) { mismatch.add(key) }

        /** 凭据写不进去时按原因分流（L-1118）：类型/取值不符 ⇒ 忽略；空或纯不可见字符 ⇒ 未包含 */
        fun badOrAbsent(key: String, v: ConfigBackup.BackupValue) {
            val raw = asString(v)
            if (raw != null && raw.cleanCredential().isEmpty()) notIncluded.add(key) else bad(key)
        }

        for ((key, v) in values) {
            when (key) {
                KEY_HOST -> asString(v)?.let { host = it; ok() } ?: bad(key)
                KEY_PORT -> asInt(v)?.let { port = it; ok() } ?: bad(key)
                KEY_LOCK_SERVER -> asBool(v)?.let { lockServer = it; ok() } ?: bad(key)
                KEY_LANGUAGE -> asString(v)?.let { language = it; ok() } ?: bad(key)
                KEY_PROMPT -> asString(v)?.let { prompt = it; ok() } ?: bad(key)
                KEY_STRIP_PUNC -> asBool(v)?.let { stripTrailingPunc = it; ok() } ?: bad(key)
                KEY_COMPOSING -> asBool(v)?.let { useComposing = it; ok() } ?: bad(key)
                KEY_SHUANGPIN -> asBool(v)?.let { useShuangpin = it; ok() } ?: bad(key)
                KEY_T9_QUANPIN -> asBool(v)?.let { useT9Quanpin = it; ok() } ?: bad(key)
                KEY_SHUANGPIN_SCHEME -> asInt(v)?.let { shuangpinScheme = it; ok() } ?: bad(key)
                KEY_KB_ENGLISH -> asBool(v)?.let { keyboardEnglish = it; ok() } ?: bad(key)
                KEY_AUTO_SHOW_KB -> asBool(v)?.let { autoShowKeyboard = it; ok() } ?: bad(key)
                KEY_HARDWARE_KB -> asBool(v)?.let { hardwareKeyboardEnabled = it; ok() } ?: bad(key)
                KEY_DEFAULT_MODE -> asInt(v)?.let { defaultKeyboardMode = it; ok() } ?: bad(key)
                KEY_PREDICT_ENABLED -> asBool(v)?.let { predictEnabled = it; ok() } ?: bad(key)
                KEY_CANDIDATE_ROWS -> asInt(v)?.let { candidateRows = it; ok() } ?: bad(key)
                KEY_SHOW_KEY_HINT -> asBool(v)?.let { showKeyHint = it; ok() } ?: bad(key)
                KEY_SHOW_QUANPIN -> asBool(v)?.let { showQuanpin = it; ok() } ?: bad(key)
                KEY_USER_LEARNING -> asBool(v)?.let { userLearning = it; ok() } ?: bad(key)
                KEY_USER_PHRASE_ENABLED -> asBool(v)?.let { userPhraseEnabled = it; ok() } ?: bad(key)
                KEY_RARE_TIER2 -> asBool(v)?.let { rareTier2 = it; ok() } ?: bad(key)
                KEY_RARE_TIER3 -> asBool(v)?.let { rareTier3 = it; ok() } ?: bad(key)
                KEY_USE_TRADITIONAL -> asBool(v)?.let { useTraditional = it; ok() } ?: bad(key)
                // 旧备份（≤2026-09-26）里是单个「显示生僻字」：true 视为两档都开，false 保持默认关
                KEY_SHOW_RARE_CHARS_LEGACY -> asBool(v)?.let {
                    if (it) {
                        rareTier2 = true
                        rareTier3 = true
                    }
                    ok()
                } ?: bad(key)
                KEY_FUZZY_PINYIN -> asInt(v)?.let { fuzzyPinyinMask = it; ok() } ?: bad(key)
                KEY_VOICE_INPUT -> asBool(v)?.let { voiceInputEnabled = it; ok() } ?: bad(key)
                // 未知后端取值由 setter 的 VoiceBackend.of 归一回 caps
                KEY_VOICE_BACKEND -> asString(v)?.let { voiceBackend = it; ok() } ?: bad(key)
                KEY_LOCAL_ASR_MODEL -> asString(v)?.let { localAsrModel = it; ok() } ?: bad(key)
                KEY_LOCAL_ASR_THREADS -> asInt(v)?.let { localAsrThreads = it; ok() } ?: bad(key)
                KEY_LOCAL_ASR_LANG -> asString(v)?.let { localAsrLang = it; ok() } ?: bad(key)
                KEY_TRANSLATE_ENABLED -> asBool(v)?.let { translateEnabled = it; ok() } ?: bad(key)
                // 三个枚举型取值都走 setter 里的 of() 归一：脏备份（未知 id / 未知语言）不会带进运行期
                KEY_TRANSLATE_PROVIDER -> asString(v)?.let { translateProvider = it; ok() } ?: bad(key)
                KEY_TRANSLATE_TARGET -> asString(v)?.let { translateTarget = it; ok() } ?: bad(key)
                // 原文范围 / 字节上限：脏值由 of() 与 coerceIn 归一，不会带进运行期
                KEY_TRANSLATE_SCOPE_ALIYUN ->
                    asString(v)?.let { setTranslateScopeOf(TranslationProviderId.ALIYUN, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_MAX_BYTES_ALIYUN ->
                    asInt(v)?.let { setTranslateMaxBytesOf(TranslationProviderId.ALIYUN, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_SCOPE_AZURE ->
                    asString(v)?.let { setTranslateScopeOf(TranslationProviderId.AZURE, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_MAX_BYTES_AZURE ->
                    asInt(v)?.let { setTranslateMaxBytesOf(TranslationProviderId.AZURE, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_SCOPE_BAIDU ->
                    asString(v)?.let { setTranslateScopeOf(TranslationProviderId.BAIDU, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_MAX_BYTES_BAIDU ->
                    asInt(v)?.let { setTranslateMaxBytesOf(TranslationProviderId.BAIDU, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_SCOPE_BAIDU_LLM ->
                    asString(v)?.let { setTranslateScopeOf(TranslationProviderId.BAIDU_LLM, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_MAX_BYTES_BAIDU_LLM ->
                    asInt(v)?.let { setTranslateMaxBytesOf(TranslationProviderId.BAIDU_LLM, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_SCOPE_DEEPL ->
                    asString(v)?.let { setTranslateScopeOf(TranslationProviderId.DEEPL, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_MAX_BYTES_DEEPL ->
                    asInt(v)?.let { setTranslateMaxBytesOf(TranslationProviderId.DEEPL, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_SCOPE_OPENAI ->
                    asString(v)?.let { setTranslateScopeOf(TranslationProviderId.OPENAI, it); ok() }
                        ?: bad(key)
                KEY_TRANSLATE_MAX_BYTES_OPENAI ->
                    asInt(v)?.let { setTranslateMaxBytesOf(TranslationProviderId.OPENAI, it); ok() }
                        ?: bad(key)
                // 其余凭据键同 OPENAI_API_KEY：空串不写入、按「未包含」计（L-1118）
                KEY_AZURE_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { azureApiKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_AZURE_REGION -> asString(v)?.let { azureRegion = it; ok() } ?: bad(key)
                KEY_BAIDU_APP_ID -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { baiduAppId = it; ok() } ?: badOrAbsent(key, v)
                KEY_BAIDU_SECRET_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { baiduSecretKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_ALIYUN_ACCESS_KEY_ID -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { aliyunAccessKeyId = it; ok() } ?: badOrAbsent(key, v)
                KEY_ALIYUN_ACCESS_KEY_SECRET -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { aliyunAccessKeySecret = it; ok() } ?: badOrAbsent(key, v)
                KEY_DEEPL_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { deeplApiKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_BAIDU_LLM_APP_ID -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { baiduLlmAppId = it; ok() } ?: badOrAbsent(key, v)
                KEY_BAIDU_LLM_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { baiduLlmApiKey = it; ok() } ?: badOrAbsent(key, v)
                // 讯飞听写三件凭据：空串同样按「未包含」计、不写入（理由同上）
                KEY_XF_APP_ID -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { xfAppId = it; ok() } ?: badOrAbsent(key, v)
                KEY_XF_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { xfApiKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_XF_API_SECRET -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { xfApiSecret = it; ok() } ?: badOrAbsent(key, v)
                // OpenAI 兼容转写：地址 / 模型名是普通键（setter 做 trim 与默认回落），
                // Key 走凭据口径 —— 空串不写入、按「未包含」计（L-1118）
                KEY_OAI_BASE_URL -> asString(v)?.let { oaiBaseUrl = it; ok() } ?: bad(key)
                KEY_OAI_MODEL -> asString(v)?.let { oaiModel = it; ok() } ?: bad(key)
                KEY_OAI_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { oaiApiKey = it; ok() } ?: badOrAbsent(key, v)
                // 阿里云百炼：地址 / 模型名是普通键（setter 做 trim 与默认回落），Key 走凭据口径
                KEY_ALI_WS_URL -> asString(v)?.let { aliWsUrl = it; ok() } ?: bad(key)
                KEY_ALI_MODEL -> asString(v)?.let { aliModel = it; ok() } ?: bad(key)
                KEY_ALI_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { aliApiKey = it; ok() } ?: badOrAbsent(key, v)
                // 腾讯云一句话识别：引擎型号是普通键（setter 做 trim 与默认回落），两件凭据走凭据口径
                KEY_TENCENT_ENGINE -> asString(v)?.let { tencentEngine = it; ok() } ?: bad(key)
                KEY_TENCENT_SECRET_ID ->
                    asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { tencentSecretId = it; ok() } ?: badOrAbsent(key, v)
                KEY_TENCENT_SECRET_KEY ->
                    asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { tencentSecretKey = it; ok() } ?: badOrAbsent(key, v)
                // Azure 短音频识别：地址与语言是普通键；订阅密钥走凭据口径
                KEY_AZURE_BASE_URL -> asString(v)?.let { azureBaseUrl = it; ok() } ?: bad(key)
                KEY_AZURE_LANGUAGE -> asString(v)?.let { azureLanguage = it; ok() } ?: bad(key)
                KEY_AZURE_ASR_API_KEY ->
                    asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { azureSpeechKey = it; ok() } ?: badOrAbsent(key, v)
                // 百度短语音识别：dev_pid 是整数（脏值按「类型不符」忽略，不写成 0 去发一次 3300）；
                // 两件凭据走凭据口径，空串不写入（BUG.md L-1067）
                KEY_BAIDU_DEV_PID -> asInt(v)?.let { baiduDevPid = it; ok() } ?: bad(key)
                KEY_BAIDU_ASR_API_KEY ->
                    asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { baiduSpeechApiKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_BAIDU_ASR_SECRET_KEY ->
                    asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { baiduSpeechSecretKey = it; ok() } ?: badOrAbsent(key, v)
                // Deepgram：模型名与语言码是普通键（setter 做 trim 与默认回落），Key 走凭据口径
                KEY_DEEPGRAM_MODEL -> asString(v)?.let { deepgramModel = it; ok() } ?: bad(key)
                KEY_DEEPGRAM_LANGUAGE -> asString(v)?.let { deepgramLanguage = it; ok() } ?: bad(key)
                KEY_DEEPGRAM_API_KEY ->
                    asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { deepgramApiKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_OPENAI_NAME -> asString(v)?.let { openAiName = it; ok() } ?: bad(key)
                KEY_OPENAI_BASE_URL -> asString(v)?.let { openAiBaseUrl = it; ok() } ?: bad(key)
                // 凭据键的空串一律按「未包含」计、不写入（L-1118）：写入侧把空串定义成删除，
                // 照单执行会删掉本机的可用凭据，还把它算进「已设置」。导出侧同批已不再写空值，
                // 这里再兜一道，老包 / 手改包也伤不到本机凭据。
                KEY_OPENAI_API_KEY -> asString(v)?.takeIf { it.cleanCredential().isNotEmpty() }?.let { openAiApiKey = it; ok() } ?: badOrAbsent(key, v)
                KEY_OPENAI_MODEL -> asString(v)?.let { openAiModel = it; ok() } ?: bad(key)
                KEY_OPENAI_CHAT_PATH -> asString(v)?.let { openAiChatPath = it; ok() } ?: bad(key)
                KEY_OPENAI_MODELS_PATH -> asString(v)?.let { openAiModelsPath = it; ok() } ?: bad(key)
                KEY_OPENAI_TARGET_LANGUAGE -> asString(v)?.let { openAiTargetLanguage = it; ok() } ?: bad(key)
                KEY_OPENAI_SYSTEM_PROMPT -> asString(v)?.let { openAiSystemPrompt = it; ok() } ?: bad(key)
                KEY_OPENAI_USER_PROMPT -> asString(v)?.let { openAiUserPrompt = it; ok() } ?: bad(key)
                KEY_OPENAI_TEMPERATURE -> asString(v)?.let { openAiTemperature = it; ok() } ?: bad(key)
                KEY_OPENAI_TOP_P -> asString(v)?.let { openAiTopP = it; ok() } ?: bad(key)
                KEY_OPENAI_MAX_TOKENS -> asString(v)?.let { openAiMaxTokens = it; ok() } ?: bad(key)
                KEY_OPENAI_EXTRA_HEADERS -> asString(v)?.let { openAiExtraHeaders = it; ok() } ?: bad(key)
                KEY_OPENAI_EXTRA_JSON -> asString(v)?.let { openAiExtraJson = it; ok() } ?: bad(key)
                KEY_OPENAI_RESPONSE_PATH -> asString(v)?.let { openAiResponsePath = it; ok() } ?: bad(key)
                KEY_OPENAI_TIMEOUT_SEC -> asInt(v)?.let { openAiTimeoutSec = it; ok() } ?: bad(key)
                KEY_OPENAI_MODELS_CACHE -> asString(v)?.let { openAiModelsCache = it; ok() } ?: bad(key)
                KEY_KEY_CORNER_DP -> asFloat(v)?.let { keyCornerDp = it; ok() } ?: bad(key)
                KEY_KEY_GAP_DP -> asFloat(v)?.let { keyGapDp = it; ok() } ?: bad(key)
                KEY_KEY_HEIGHT_DP -> asFloat(v)?.let { keyHeightDp = it; ok() } ?: bad(key)
                KEY_BOTTOM_HEIGHT_DP -> asFloat(v)?.let { bottomHeightDp = it; ok() } ?: bad(key)
                KEY_BOTTOM_INSET_DP -> asFloat(v)?.let { bottomInsetDp = it; ok() } ?: bad(key)
                KEY_BOTTOM_SHIFT_DP -> asFloat(v)?.let { bottomShiftDp = it; ok() } ?: bad(key)
                KEY_KEY_LETTER_UPPERCASE -> asBool(v)?.let { keyLetterUppercase = it; ok() } ?: bad(key)
                KEY_NUMBER_ROW_ENABLED -> asBool(v)?.let { numberRowEnabled = it; ok() } ?: bad(key)
                KEY_IGNORE_SYSTEM_INSETS -> asBool(v)?.let { ignoreSystemInsets = it; ok() } ?: bad(key)
                KEY_SYMBOL_GRID_EVEN -> asBool(v)?.let { symbolGridEven = it; ok() } ?: bad(key)
                KEY_TOOLBAR_DIRECTION -> asBool(v)?.let { toolbarDirectionEnabled = it; ok() } ?: bad(key)
                KEY_TOOLBAR_GALLERY -> asBool(v)?.let { toolbarGalleryEnabled = it; ok() } ?: bad(key)
                KEY_TOOLBAR_HIDE -> asBool(v)?.let { toolbarHideEnabled = it; ok() } ?: bad(key)
                // 数字行文本：null（导出时未自定义）= 删键回落默认；脏 JSON 由 parse 归一，
                // 归一后仍超上限才算坏键（长度闸比归一后，与 favoriteSymbols 同一条教训）
                KEY_NUMBER_ROW_LABELS -> if (v.kind == ConfigBackup.BackupValue.KIND_NULL) {
                    sp.edit { remove(KEY_NUMBER_ROW_LABELS) }
                    ok()
                } else asString(v)?.let { raw ->
                    val normalized = NumberRowLabels.serialize(NumberRowLabels.parse(raw))
                    if (normalized.length > MAX_NUMBER_ROW_LABELS_CHARS) bad(key)
                    else { numberRowLabels = normalized; ok() }
                } ?: bad(key)
                KEY_T9_SIDE_SYMBOLS -> if (v.kind == ConfigBackup.BackupValue.KIND_NULL) {
                    sp.edit { remove(KEY_T9_SIDE_SYMBOLS) }
                    ok()
                } else asString(v)?.let { raw ->
                    // 导入只归一一次并直接落盘；setter 的二次归一为幂等保底，避免 3 码点被清零
                    val normalized = T9SideSymbols.serialize(T9SideSymbols.parse(raw))
                    if (normalized.length > MAX_NUMBER_ROW_LABELS_CHARS) bad(key)
                    else { sp.edit { putString(KEY_T9_SIDE_SYMBOLS, normalized) }; ok() }
                } ?: bad(key)
                KEY_T9_SIDE_SUB_SYMBOLS -> if (v.kind == ConfigBackup.BackupValue.KIND_NULL) {
                    sp.edit { remove(KEY_T9_SIDE_SUB_SYMBOLS) }
                    ok()
                } else asString(v)?.let { raw ->
                    val normalized = T9SideSymbols.serializeSub(T9SideSymbols.parseSub(raw))
                    if (normalized.length > MAX_NUMBER_ROW_LABELS_CHARS) bad(key)
                    else { sp.edit { putString(KEY_T9_SIDE_SUB_SYMBOLS, normalized) }; ok() }
                } ?: bad(key)
                KEY_T9_SIDE_ROWS -> asInt(v)?.let { t9SideRows = it; ok() } ?: bad(key)
                KEY_T9_LEFT_COL_DP -> asFloat(v)?.let { t9LeftColDp = it; ok() } ?: bad(key)
                KEY_T9_RIGHT_COL_DP -> asFloat(v)?.let { t9RightColDp = it; ok() } ?: bad(key)
                KEY_PAIRED_SYMBOL_CURSOR_INSIDE -> asBool(v)?.let { pairedSymbolCursorInside = it; ok() } ?: bad(key)
                KEY_CAPS_ONE_SHOT -> asBool(v)?.let { capsOneShot = it; ok() } ?: bad(key)
                KEY_LONGPRESS_LOWER_UPPERCASE ->
                    asBool(v)?.let { longPressLowerUppercase = it; ok() } ?: bad(key)
                KEY_CANDIDATE_SPACING_DP -> asFloat(v)?.let { candidateSpacingDp = it; ok() } ?: bad(key)
                KEY_CANDIDATE_TEXT_SP -> asFloat(v)?.let { candidateTextSp = it; ok() } ?: bad(key)
                KEY_PINYIN_TEXT_SP -> asFloat(v)?.let { pinyinTextSp = it; ok() } ?: bad(key)
                KEY_PINYIN_LINE_GAP_DP -> asFloat(v)?.let { pinyinLineGapDp = it; ok() } ?: bad(key)
                KEY_KEY_TRANSPARENCY_PERCENT ->
                    asInt(v)?.let { keyTransparencyPercent = it; ok() } ?: bad(key)
                // 敲击音效反馈 6 键：setter 里已有钳位（TapSound.clampVolume / parseMap /
                // clampVibrationTier），脏备份的越界值不会进运行期
                KEY_TAP_SOUND_ENABLED -> asBool(v)?.let { tapSoundEnabled = it; ok() } ?: bad(key)
                KEY_TAP_SOUND_VOLUME -> asInt(v)?.let { tapSoundVolume = it; ok() } ?: bad(key)
                KEY_TAP_SOUND_ON_SILENT -> asBool(v)?.let { tapSoundOnSilent = it; ok() } ?: bad(key)
                KEY_TAP_SOUND_MAP -> asString(v)?.let { tapSoundMap = it; ok() } ?: bad(key)
                KEY_TAP_VIBRATE_ENABLED -> asBool(v)?.let { tapVibrateEnabled = it; ok() } ?: bad(key)
                KEY_TAP_VIBRATE_STRENGTH -> asInt(v)?.let { tapVibrateStrength = it; ok() } ?: bad(key)
                KEY_SKIN_LIGHT -> asString(v)?.let { skinLightId = it; ok() } ?: bad(key)
                KEY_SKIN_DARK -> asString(v)?.let { skinDarkId = it; ok() } ?: bad(key)
                // 退役的旧皮肤键：新版本不再写它，但**旧备份里只有它** —— 不还原就会让
                // 「新机器导入旧版备份」丢掉用户选过的皮肤（静默落回出厂默认）。
                // 还原语义同迁移：旧皮肤入自己档位的槽、另一槽取该档令牌基线。
                // 包内同带新键时以新键为准（新包不写旧键，并存只可能是手工构造的包）。
                KEY_KEYBOARD_SKIN -> when {
                    values.containsKey(KEY_SKIN_LIGHT) || values.containsKey(KEY_SKIN_DARK) ->
                        unknown.add(key)
                    else -> asString(v)?.let { legacy ->
                        val (light, dark) = KeyboardSkins.migrateLegacySkin(legacy)
                        skinLightId = light
                        skinDarkId = dark
                        ok()
                    } ?: bad(key)
                }
                KEY_THEME_MODE -> asInt(v)?.let { themeMode = it; ok() } ?: bad(key)
                // 「默认顺序」等价未设置（L-1481）：空串 = 从没排过序；旧包的整串默认 = 排序页
                // 「恢复默认顺序」过 setter 物化的结果。两者都删键还原，别喂给 setter ——
                // 它写入即归一成 13 组完整序列串，等于把当时的默认固化成用户值。
                // 与 KEY_FAVORITE_SYMBOLS 的 null 分支同一口径。
                KEY_SYMBOL_ORDER -> asString(v)?.let { raw ->
                    if (SymbolOrder.isDefault(raw)) {
                        sp.edit { remove(KEY_SYMBOL_ORDER) }
                    } else {
                        symbolGroupOrder = raw
                    }
                    ok()
                } ?: bad(key)
                KEY_SYMBOL_DISABLED_GROUPS -> asString(v)?.let { symbolDisabledGroups = it; ok() } ?: bad(key)
                // 标点输出：脏值（多字符 / 空白 / 未知）由 PunctOutput 归一，不会带进运行期键面
                KEY_PUNCT_COMMA_CN -> asString(v)?.let { punctCommaCn = it; ok() } ?: bad(key)
                KEY_PUNCT_COMMA_EN -> asString(v)?.let { punctCommaEn = it; ok() } ?: bad(key)
                KEY_PUNCT_PERIOD_CN -> asString(v)?.let { punctPeriodCn = it; ok() } ?: bad(key)
                KEY_PUNCT_PERIOD_EN -> asString(v)?.let { punctPeriodEn = it; ok() } ?: bad(key)
                KEY_GALLERY_TREE_URI -> asString(v)?.let { galleryTreeUri = it; ok() } ?: bad(key)
                // 导出目录走 setter：换目录时旧授权一并还掉（与图库目录同一条路径）
                KEY_CLIP_EXPORT_TREE_URI -> asString(v)?.let { clipExportTreeUri = it; ok() } ?: bad(key)
                KEY_GALLERY_AUTO_RETURN -> asBool(v)?.let { galleryAutoReturn = it; ok() } ?: bad(key)
                // 两个布局键都走 setter 归一，越界值落进合法区间
                KEY_GALLERY_COLUMNS -> asInt(v)?.let { galleryColumns = it; ok() } ?: bad(key)
                KEY_GALLERY_CELL_HEIGHT_DP -> asInt(v)?.let { galleryCellHeightDp = it; ok() } ?: bad(key)
                // 悬浮键盘：键名 / 绑定包名 / 两份几何；脏串由各自的归一（parsePackages / parseGeometry）兜住
                KEY_FLOATING_ENABLED -> asBool(v)?.let { floatingKeyboardEnabled = it; ok() } ?: bad(key)
                KEY_FLOATING_APPS -> asString(v)?.let { floatingKeyboardApps = it; ok() } ?: bad(key)
                KEY_FLOATING_GEOMETRY_PORTRAIT ->
                    asString(v)?.let { floatingGeometryPortrait = it; ok() } ?: bad(key)
                KEY_FLOATING_GEOMETRY_LANDSCAPE ->
                    asString(v)?.let { floatingGeometryLandscape = it; ok() } ?: bad(key)
                // 键存在但值为 null = 从未编辑过：必须移除本机取值才能还原「出厂预置」态
                KEY_FAVORITE_SYMBOLS -> if (v.kind == ConfigBackup.BackupValue.KIND_NULL) {
                    sp.edit { remove(KEY_FAVORITE_SYMBOLS) }
                    ok()
                } else {
                    val raw = asString(v)
                    if (raw == null) {
                        bad(key)
                    } else {
                        // 与 symbol_group_order 同理必须归一：解析在主线程（键盘视图构造时）执行，
                        // 十几 MB 的数组会让每次重建键盘都做百万级解析。归一后落盘的是规范结构，
                        // 符号集合与顺序不变（见 FavoriteSymbols 的结构规则）。
                        //
                        // 长度闸比的是**归一后**的长度（BUG-35）：原先比备份里的原文，而运行期调用方
                        // （收藏页）传的就是归一串 ⇒ 同一份收藏（含冗余空白 / 旧格式）运行期能存、
                        // 导入却被整键拒收，两侧口径不一致。
                        val normalized = FavoriteSymbols.serialize(FavoriteSymbols.parse(raw))
                        if (normalized.length > MAX_FAVORITE_SYMBOLS_CHARS) {
                            bad(key)
                        } else {
                            favoriteSymbols = normalized
                            // 归一前后条目数差 = 被 parse 滤掉的空串 / 超长项（L-1168）；
                            // 不记账的话「导入完成」会把静默丢弃的符号藏起来
                            filtered += (FavoriteSymbols.countItems(raw) -
                                FavoriteSymbols.countItems(normalized)).coerceAtLeast(0)
                            ok()
                        }
                    }
                }
                KEY_THEME_LIGHT_AT -> asInt(v)?.let { themeLightAtMinutes = it; ok() } ?: bad(key)
                KEY_THEME_DARK_AT -> asInt(v)?.let { themeDarkAtMinutes = it; ok() } ?: bad(key)
                // 运行态时间戳同样照搬（全量），也是 Long 类型路径的唯一真实使用者
                KEY_UPDATE_LAST_CHECK_AT -> asLong(v)?.let { updateLastCheckAt = it; ok() } ?: bad(key)
                else -> unknown.add(key)
            }
        }
        return ImportReport(applied, unknown, mismatch, notIncluded, filtered)
    }

    /**
     * 写入侧的长度闸（2026-10-02，L-375）：超限即**截尾**并留痕（只记键名与长度，不记内容）。
     *
     * 为什么截断而不是拒绝：这三个字段的合理用法远小于 64 KB（几行 Header / 几百字节 JSON /
     * 一屏模型名），超限只可能是粘贴失误或**服务端可控**的长列表。截断能让「导出的包一定导得回来」，
     * 而拒绝写入会让界面上的值与落盘值不一致（用户以为存了，重启后才发现没了）。
     */
    private fun String.capForBackup(key: String): String =
        if (length <= MAX_BACKUP_STRING_CHARS) {
            this
        } else {
            Diagnostics.w(TAG, "写入侧长度闸($key): 超 $MAX_BACKUP_STRING_CHARS 字，已截断（原 $length）")
            take(MAX_BACKUP_STRING_CHARS)
        }

    // ── 悬浮键盘（2026-10-23） ──

    /**
     * 悬浮键盘总开关（**默认关**）。
     *
     * 关掉时窗口 / 视图路径与历史完全一致：`JinnIme` 只在它为真且当前包在绑定列表里时才碰
     * `setGravity` / `setLayout` / 视图缩放，其余情况一个分支都不进。
     */
    var floatingKeyboardEnabled: Boolean
        get() = boolOr(KEY_FLOATING_ENABLED, false)
        set(value) = sp.edit { putBoolean(KEY_FLOATING_ENABLED, value) }

    /**
     * 绑定到悬浮键盘的包名（逗号分隔；空集 = 没有 APP 走悬浮，见 [FloatingKeyboard.shouldFloat]）。
     *
     * 读写两侧都过 [FloatingKeyboard.serializePackages]：脏串（换行 / 空格 / 重复项）与导出的包
     * 一律归到同一种形态，页面对比的「已绑定」与运行期判定不会分叉。
     */
    var floatingKeyboardApps: String
        get() = FloatingKeyboard.serializePackages(
            FloatingKeyboard.parsePackages(strOr(KEY_FLOATING_APPS, "")),
        )
        set(value) = sp.edit {
            putString(
                KEY_FLOATING_APPS,
                FloatingKeyboard.serializePackages(FloatingKeyboard.parsePackages(value)),
            )
        }

    fun floatingBoundPackages(): Set<String> =
        FloatingKeyboard.parsePackages(strOr(KEY_FLOATING_APPS, ""))

    /** 悬浮几何（竖屏 / 横屏各一份）：`x,y,scale`；解析失败一律回落默认（由 IME 侧算） */
    var floatingGeometryPortrait: String
        get() = strOr(KEY_FLOATING_GEOMETRY_PORTRAIT, "").orEmpty()
        set(value) = sp.edit { putString(KEY_FLOATING_GEOMETRY_PORTRAIT, value) }

    var floatingGeometryLandscape: String
        get() = strOr(KEY_FLOATING_GEOMETRY_LANDSCAPE, "").orEmpty()
        set(value) = sp.edit { putString(KEY_FLOATING_GEOMETRY_LANDSCAPE, value) }

    /** 当前方向的几何键（读写同一处判据，别在调用点各写一遍 `orientation` 比较） */
    private fun floatingGeometryKey(portrait: Boolean): String =
        if (portrait) KEY_FLOATING_GEOMETRY_PORTRAIT else KEY_FLOATING_GEOMETRY_LANDSCAPE

    internal fun floatingGeometryRaw(portrait: Boolean): String =
        strOr(floatingGeometryKey(portrait), "").orEmpty()

    internal fun setFloatingGeometryRaw(portrait: Boolean, value: String) {
        sp.edit { putString(floatingGeometryKey(portrait), value) }
    }

    /**
     * 字符串取值 + **长度闸**（2026-09-30）。
     *
     * 导入包的单节上限是 16MB：被改坏的包能把 `openai_base_url` 写成十几 MB 字符串，此后每次
     * `translationProvider()` / `joinUrl`（都在主线程）都要复制它，且每次 `sp.edit{}` 都会重写整份
     * prefs XML —— 卡顿与 GC 压力是**持久**的。这里统一挡在 64KB（所有正常取值都远小于它；
     * `favorite_symbols` 另有更严的 32KB 闸，不受影响），超限按「类型不符」计入忽略数。
     */
    private fun asString(v: ConfigBackup.BackupValue): String? =
        (v.value as? String)?.takeIf { it.length <= MAX_BACKUP_STRING_CHARS }
    private fun asInt(v: ConfigBackup.BackupValue): Int? = v.value as? Int
    private fun asLong(v: ConfigBackup.BackupValue): Long? = v.value as? Long
    private fun asFloat(v: ConfigBackup.BackupValue): Float? = v.value as? Float
    private fun asBool(v: ConfigBackup.BackupValue): Boolean? = v.value as? Boolean

    companion object {
        /**
         * 换 / 清一项目录设置时，旧目录的持久授权该不该还（纯函数，JVM 可直测）。
         *
         * 系统的持久授权按 URI 记、**不计引用数**：图库目录与导出目录选了同一棵树时只有一条授权，
         * 改其中一项就还掉，另一项随之失去访问（图库面板读不到 / 导出第一张就写不进）。
         * 所以三个条件同时成立才还：旧值非空、确实换了、另一项不再引用它。
         */
        internal fun shouldReleaseTree(old: String, new: String, other: String): Boolean =
            old.isNotEmpty() && old != new && old != other

        /**
         * 凭据解密的**进程级**缓存：`存储键 → 明文`。
         *
         * 为什么必须缓存：Keystore 解密要走 binder/TEE（本机实测约 1.1 ms/次），而凭据读取分布在「组装 Provider」
         * 「设置页摘要」「多配置判空」等多处、且可能在主线程 —— 每次都解密会明显卡顿。
         *
         * 为什么必须**进程级**（2026-10-01，L-298）：`Prefs` 在本进程里被创建三十余次
         * （IME 一份常驻、每个设置页各一份）。缓存挂在实例上时，设置页改完 Key 只更新它自己那一份，
         * 常驻的 IME 会**一直拿旧 Key 发请求** —— 改 Key 不生效、删 Key 也不生效（已撤销的凭据继续
         * 外发），直到进程被杀；这与设置页写下的「本页改完不需要重启输入法」直接矛盾。
         *
         * 它**不额外增加**内存暴露面：`SharedPreferences` 本身就把整个 XML 解析进内存 Map，
         * 加密之前那些明文本来就常驻在进程里，这里只是换了个持有者。（Java `String` 不可擦除，
         * 不做「用完清零」这类样子货。）
         */
        private val credentialCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        /**
         * 「只在内存、未落盘」的凭据键（2026-10-02，L-355）。
         *
         * 加密不可用时（API 28+ 锁屏 + `setUnlockedDeviceRequired`）值只进 [credentialCache]，
         * 重启即失；设置页的显式保存必须能看见这件事 —— 否则「缓存命中 ⇒ 回读核对必然相等」
         * 会让界面报「已保存到本机」，而实际磁盘上一个 Key 都没有。与缓存同为进程级，同源同清。
         */
        private val unpersistedCredentials: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet()

        /**
         * 暂时解不开（锁屏）时的重试时刻：此刻之前不再碰 Keystore、也不再刷日志（修 L-1462）。
         *
         * 为什么需要闸：锁屏期间翻译设置页一次进页要读这批键十余次，若不设闸就是十几次 1.1 ms 的
         * Keystore 尝试 + 十几条 W 日志（正是旧版「直接缓存空串」想避免的那笔代价）。闸只推迟 1 秒，
         * 用户解锁后再打开凭据页必然落在闸外 ⇒ 立刻读到真值。
         */
        @Volatile
        private var credentialRetryAt = 0L

        /** 暂时失败后的重试间隔（毫秒）：够挡住一次进页的十余次连读，又短到用户感知不到 */
        private const val CREDENTIAL_RETRY_MS = 1_000L

        const val DEFAULT_HOST = "192.168.1.3"
        const val DEFAULT_PORT = 6016
        const val DEFAULT_LANGUAGE = "auto"

        /** 会破坏 `ws://host:port` 结构的字符（`: / \ ? # @ [ ]`；方括号 IPv6 走单独分支） */
        private val INVALID_HOST_CHARS = charArrayOf(':', '/', '\\', '?', '#', '@', '[', ']')

        /**
         * host 合法性校验（纯函数，可直接 JVM 单测）。
         *
         * 两道判据，缺一不可：
         *  1. 结构规则：挡掉语义明显不对的写法，把 `host:port`、`http://…`、`h/path`、
         *     `user@h` 当 host 填进来，或整串只有标点（`.` / `-` / `..`，这些不是主机名）；
         *     IPv6 字面量按 URL 规则必须写成 `[::1]`，方括号内只放十六进制、冒号、点与 `%`（zone id）。
         *  2. 终判交给真实消费者：按 `http://$h:1` 解析一次。
         *     只靠字符黑名单挡不住全部非法值，实测 `..` 不含任何黑名单字符，
         *     却会让 `HttpUrl` 抛 `IllegalArgumentException`（那就是主线程崩溃）。
         *     用 `http` 而非 `ws` 起头：`Request.Builder.url()` 收到 `ws://` 时本身就是先改写成
         *     `http://` 再解析的，而 `toHttpUrlOrNull()` 不接受 `ws:` 方案，
         *     拿 `ws://` 去判会一律得到 null（把合法 host 全判成非法）。
         *     端口用 1 而非实际端口：合法 host 下端口取值不影响能否解析。
         */
        fun isValidHost(raw: String): Boolean {
            val h = raw.trim()
            if (h.isEmpty()) return false

            if (h.startsWith("[") && h.endsWith("]")) {
                val inner = h.substring(1, h.length - 1)
                if (inner.isEmpty()) return false
                val ok = inner.all {
                    it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' || it == '%'
                }
                if (!ok) return false
            } else {
                // 至少含一个字母/数字：`.`, `-`, `..` 这类纯标点不是主机
                if (h.none { it.isLetterOrDigit() }) return false
                for (c in h) {
                    if (c.isWhitespace() || c.isISOControl()) return false
                    if (INVALID_HOST_CHARS.contains(c)) return false
                }
            }

            return runCatching { ("http://$h:1").toHttpUrlOrNull() }.getOrNull() != null
        }

        /**
         * 规范化 host：去首尾空白后校验，非法返回 null。
         *
         * 取值方必须用它、而不是拿 `isValidHost` 判完就把原串拼进 URL，校验内部会 trim，
         * 但原串没变：存了 `" 192.168.1.3 "` 时会拼出 `ws:// 192.168.1.3 :6016`，
         * OkHttp 照样抛异常（实测），等于绕过校验把主线程崩溃点留在原地。
         */
        fun normalizeHost(raw: String): String? {
            val h = raw.trim()
            return if (isValidHost(h)) h else null
        }

        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_LOCK_SERVER = "lock_server"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_PROMPT = "prompt"
        private const val KEY_STRIP_PUNC = "strip_punc"
        private const val KEY_COMPOSING = "composing"
        /** 是否启用双拼（2026-09-20 起由设置页「输入方案」下拉写；老版本由面板按钮写） */
        private const val KEY_SHUANGPIN = "shuangpin"
        private const val KEY_T9_QUANPIN = "t9_quanpin"
        private const val KEY_SHUANGPIN_SCHEME = "shuangpin_scheme"
        private const val KEY_KB_ENGLISH = "kb_english"
        private const val KEY_AUTO_SHOW_KB = "auto_show_keyboard"
        /** 硬件键盘接管开关（见 [Prefs.hardwareKeyboardEnabled]） */
        private const val KEY_HARDWARE_KB = "hardware_keyboard"
        private const val KEY_DEFAULT_MODE = "default_mode"
        private const val KEY_PREDICT_ENABLED = "predict_enabled"
        /** 候选词行数（1 单行 / 2 双行，见 [Prefs.candidateRows] 与 [CandidateRows]） */
        private const val KEY_CANDIDATE_ROWS = "candidate_rows"
        /** 键面韵母提示开关（见 [Prefs.showKeyHint] 与 [KeyHint]） */
        private const val KEY_SHOW_KEY_HINT = "show_key_hint"
        /** 双拼候选栏拼音行显示方式（false = 按下的字母 / true = 声母韵母全拼，见 [Prefs.showQuanpin]） */
        private const val KEY_SHOW_QUANPIN = "show_quanpin"

        private const val KEY_USER_LEARNING = "user_learning"
        private const val KEY_USER_PHRASE_ENABLED = "user_phrase_enabled"

        /** 选择台账开关（默认关；会长期留痕，必须逐字输入「我明白」才开） */
        private const val KEY_USER_DICT_ENABLED = "user_dict_enabled"
        /** 上次成功检查更新的时刻（epoch ms；0 = 从未成功检查过） */
        private const val KEY_UPDATE_LAST_CHECK_AT = "update_last_check_at"

        /** 可选字档 2 / 档 3（设置页「加更多生僻字」页内两个开关，2026-09-27 起） */
        private const val KEY_RARE_TIER2 = "rare_tier2"
        private const val KEY_RARE_TIER3 = "rare_tier3"

        /** 「只使用繁体字」（设置页，2026-09-27 起） */
        private const val KEY_USE_TRADITIONAL = "use_traditional"

        /** 旧「显示生僻字」键（2026-09-27 退役为两档开关）：只作读取迁移与旧备份导入兼容，不再写入 */
        private const val KEY_SHOW_RARE_CHARS_LEGACY = "show_rare_chars"
        /** 模糊音容错掩码（见 [FuzzyPinyin]）；0 = 关闭，也是出厂默认 */
        private const val KEY_FUZZY_PINYIN = "fuzzy_pinyin"
        private const val KEY_VOICE_INPUT = "voice_input"

        /**
         * 语音后端取值：`caps` / `xf` / `oai` / `ali` / `tencent` / `azure` / `baidu` / `deepgram`。
         * 见 [VoiceBackend]。
         */
        private const val KEY_VOICE_BACKEND = "voice_backend"
        private const val KEY_LOCAL_ASR_MODEL = "local_asr_model"
        private const val KEY_LOCAL_ASR_THREADS = "local_asr_threads"
        private const val KEY_LOCAL_ASR_LANG = "local_asr_lang"
        const val DEFAULT_LOCAL_ASR_THREADS = 2

        /** 讯飞听写三件凭据（加密落盘，见 [readCredential]） */
        private const val KEY_XF_APP_ID = "xf_app_id"
        private const val KEY_XF_API_KEY = "xf_api_key"
        private const val KEY_XF_API_SECRET = "xf_api_secret"

        /** OpenAI 兼容转写：地址 / 模型名是普通键，Key 加密落盘（与另两家同一套） */
        private const val KEY_OAI_BASE_URL = "oai_base_url"
        private const val KEY_OAI_MODEL = "oai_model"
        private const val KEY_OAI_API_KEY = "oai_api_key"

        /** OpenAI 兼容转写的默认模型（用户没填时必须有个能用的值，否则请求必然 400） */
        const val DEFAULT_OAI_MODEL = "whisper-1"

        /** 阿里云百炼实时语音识别：WS 地址 / 模型名（普通键）与 Key（加密落盘） */
        private const val KEY_ALI_WS_URL = "ali_ws_url"
        private const val KEY_ALI_MODEL = "ali_model"
        private const val KEY_ALI_API_KEY = "ali_api_key"

        /** 百炼的默认端点（旧域名，仍可用；专属 Workspace 域名由用户自己填）与默认模型 */
        const val DEFAULT_ALI_WS_URL = "wss://dashscope.aliyuncs.com/api-ws/v1/inference"
        const val DEFAULT_ALI_MODEL = "paraformer-realtime-v2"

        /** 腾讯云一句话识别：两件凭据（加密落盘）+ 引擎型号（普通键） */
        private const val KEY_TENCENT_SECRET_ID = "tencent_secret_id"
        private const val KEY_TENCENT_SECRET_KEY = "tencent_secret_key"
        private const val KEY_TENCENT_ENGINE = "tencent_engine"

        /** 一句话识别的默认引擎：中文 16k 通用模型（服务端按它选声学模型） */
        const val DEFAULT_TENCENT_ENGINE = "16k_zh"

        /** Azure 短音频识别：Base URL / 语言码（普通键）+ 订阅密钥（加密落盘，独立于翻译那把） */
        private const val KEY_AZURE_BASE_URL = "azure_base_url"
        private const val KEY_AZURE_LANGUAGE = "azure_language"
        private const val KEY_AZURE_ASR_API_KEY = "azure_speech_api_key"
        const val DEFAULT_AZURE_LANGUAGE = "zh-CN"

        /**
         * 百度智能云短语音识别：AK / SK（加密落盘，独立于翻译那把）+ dev_pid（整数）
         * - access_token 与它的过期时刻（**派生缓存**，不进配置备份）。
         */
        private const val KEY_BAIDU_ASR_API_KEY = "baidu_speech_api_key"
        private const val KEY_BAIDU_ASR_SECRET_KEY = "baidu_speech_secret_key"
        private const val KEY_BAIDU_DEV_PID = "baidu_dev_pid"
        private const val KEY_BAIDU_TOKEN = "baidu_access_token"
        private const val KEY_BAIDU_TOKEN_EXPIRE_AT = "baidu_token_expire_at"

        /** dev_pid 默认 1537 = 普通话（纯中文识别），与服务端枚举一致 */
        const val DEFAULT_BAIDU_DEV_PID = 1537

        /** Deepgram Pre-recorded：模型名 / 语言码（普通键）+ API Key（加密落盘） */
        private const val KEY_DEEPGRAM_MODEL = "deepgram_model"
        private const val KEY_DEEPGRAM_LANGUAGE = "deepgram_language"
        private const val KEY_DEEPGRAM_API_KEY = "deepgram_api_key"

        /** Deepgram 默认模型与语言（与 `DeepgramRequest` 的同名常量逐字一致，单测对拍） */
        const val DEFAULT_DEEPGRAM_MODEL = "nova-3"
        const val DEFAULT_DEEPGRAM_LANGUAGE = "zh"

        /** 在线翻译（BYOK，2026-09-30 起）：开关 + Provider / 目标语言 + 六家各自的一组凭据 */
        private const val KEY_TRANSLATE_ENABLED = "translate_enabled"
        private const val KEY_TRANSLATE_PROVIDER = "translate_provider"
        private const val KEY_TRANSLATE_TARGET = "translate_target"
        private const val KEY_AZURE_API_KEY = "azure_api_key"
        private const val KEY_AZURE_REGION = "azure_region"
        private const val KEY_BAIDU_APP_ID = "baidu_app_id"
        private const val KEY_BAIDU_SECRET_KEY = "baidu_secret_key"
        private const val KEY_ALIYUN_ACCESS_KEY_ID = "aliyun_access_key_id"
        private const val KEY_ALIYUN_ACCESS_KEY_SECRET = "aliyun_access_key_secret"
        private const val KEY_DEEPL_API_KEY = "deepl_api_key"
        private const val KEY_BAIDU_LLM_APP_ID = "baidu_llm_app_id"
        private const val KEY_BAIDU_LLM_API_KEY = "baidu_llm_api_key"
        private const val KEY_OPENAI_NAME = "openai_name"
        private const val KEY_OPENAI_BASE_URL = "openai_base_url"
        private const val KEY_OPENAI_API_KEY = "openai_api_key"
        private const val KEY_OPENAI_MODEL = "openai_model"
        private const val KEY_OPENAI_CHAT_PATH = "openai_chat_path"
        private const val KEY_OPENAI_MODELS_PATH = "openai_models_path"
        private const val KEY_OPENAI_TARGET_LANGUAGE = "openai_target_language"
        private const val KEY_OPENAI_SYSTEM_PROMPT = "openai_system_prompt"
        private const val KEY_OPENAI_USER_PROMPT = "openai_user_prompt"
        private const val KEY_OPENAI_TEMPERATURE = "openai_temperature"
        private const val KEY_OPENAI_TOP_P = "openai_top_p"
        private const val KEY_OPENAI_MAX_TOKENS = "openai_max_tokens"
        private const val KEY_OPENAI_EXTRA_HEADERS = "openai_extra_headers"
        private const val KEY_OPENAI_EXTRA_JSON = "openai_extra_json"
        private const val KEY_OPENAI_RESPONSE_PATH = "openai_response_path"
        private const val KEY_OPENAI_TIMEOUT_SEC = "openai_timeout_sec"
        private const val KEY_OPENAI_MODELS_CACHE = "openai_models_cache"

        /**
         * 「哪些算翻译原文」按 Provider 各一份：范围模式 + 单次字节上限。
         *
         * 十二个键都显式写出来（不用循环拼名）：导出 / 导入白名单要逐键引用常量，
         * `PrefsBackupCoverageTest` 的源码对拍才能把「新增键必须进两份白名单」守住。
         */
        private const val KEY_TRANSLATE_SCOPE_ALIYUN = "translate_scope_aliyun"
        private const val KEY_TRANSLATE_MAX_BYTES_ALIYUN = "translate_max_bytes_aliyun"
        private const val KEY_TRANSLATE_SCOPE_AZURE = "translate_scope_azure"
        private const val KEY_TRANSLATE_MAX_BYTES_AZURE = "translate_max_bytes_azure"
        private const val KEY_TRANSLATE_SCOPE_BAIDU = "translate_scope_baidu"
        private const val KEY_TRANSLATE_MAX_BYTES_BAIDU = "translate_max_bytes_baidu"
        private const val KEY_TRANSLATE_SCOPE_BAIDU_LLM = "translate_scope_baidu_llm"
        private const val KEY_TRANSLATE_MAX_BYTES_BAIDU_LLM = "translate_max_bytes_baidu_llm"
        private const val KEY_TRANSLATE_SCOPE_DEEPL = "translate_scope_deepl"
        private const val KEY_TRANSLATE_MAX_BYTES_DEEPL = "translate_max_bytes_deepl"
        private const val KEY_TRANSLATE_SCOPE_OPENAI = "translate_scope_openai"
        private const val KEY_TRANSLATE_MAX_BYTES_OPENAI = "translate_max_bytes_openai"

        /** 整体超时的允许区间（秒）：太短会误杀大模型，太长会把按钮的「翻译中」挂死 */
        private const val TIMEOUT_MIN_SEC = 5

        /**
         * 超时上限（秒）。`internal`（2026-10-03，L-602）——
         * [JinnIme.TRANSLATE_WATCHDOG_MS] 必须**派生**自它，否则两者是人肉耦合：
         * 把上限提到 400 而忘了改看门狗，看门狗就会抢在 `callTimeout` 之前收尾、
         * 用户看到「翻译中」凭空消失且一句提示都没有（编译与门禁全绿，只有真机才发现）。
         */
        internal const val TIMEOUT_MAX_SEC = 300
        private const val KEY_KEY_CORNER_DP = "key_corner_dp"
        private const val KEY_KEY_GAP_DP = "key_gap_dp"
        private const val KEY_KEY_HEIGHT_DP = "key_height_dp"
        private const val KEY_BOTTOM_HEIGHT_DP = "bottom_height_dp"
        private const val KEY_BOTTOM_INSET_DP = "bottom_inset_dp"
        private const val KEY_BOTTOM_SHIFT_DP = "bottom_shift_dp"
        private const val KEY_KEY_LETTER_UPPERCASE = "key_letter_uppercase"
        private const val KEY_NUMBER_ROW_ENABLED = "number_row_enabled"
        private const val KEY_IGNORE_SYSTEM_INSETS = "ignore_system_insets"
        private const val KEY_SYMBOL_GRID_EVEN = "symbol_grid_even"
        private const val KEY_TOOLBAR_DIRECTION = "toolbar_direction_enabled"
        private const val KEY_TOOLBAR_GALLERY = "toolbar_gallery_enabled"
        private const val KEY_TOOLBAR_HIDE = "toolbar_hide_enabled"

        /** 数字行 10 个按钮的文本（JSON 数组恒 10 项，`""` = 默认；见 [NumberRowLabels]） */
        private const val KEY_NUMBER_ROW_LABELS = "number_row_labels"

        /** 9 键拼音左右两列 9 个符号按钮的文本（JSON 数组恒 9 项，`""` = 默认；见 [T9SideSymbols]） */
        private const val KEY_T9_SIDE_SYMBOLS = "t9_side_symbols"

        /** 9 键拼音左右两列 9 个符号按钮右上角副符号（JSON 数组恒 9 项，`""` = 未设置） */
        private const val KEY_T9_SIDE_SUB_SYMBOLS = "t9_side_sub_symbols"

        /** 9 键拼音左右两列按钮行数档位（3 / 4 / 5，默认 4） */
        private const val KEY_T9_SIDE_ROWS = "t9_side_rows"

        /** 9 键拼音左列宽（dp，0 = 自动） */
        private const val KEY_T9_LEFT_COL_DP = "t9_left_col_dp"

        /** 9 键拼音右列宽（dp，0 = 自动） */
        private const val KEY_T9_RIGHT_COL_DP = "t9_right_col_dp"

        /** 成对符号输出时光标位置（false = 末尾，true = 中间） */
        private const val KEY_PAIRED_SYMBOL_CURSOR_INSIDE = "paired_symbol_cursor_inside"
        private const val KEY_CAPS_ONE_SHOT = "caps_one_shot"
        private const val KEY_LONGPRESS_LOWER_UPPERCASE = "longpress_lower_uppercase"
        private const val KEY_CANDIDATE_SPACING_DP = "candidate_spacing_dp"
        private const val KEY_CANDIDATE_TEXT_SP = "candidate_text_sp"
        private const val KEY_PINYIN_TEXT_SP = "pinyin_text_sp"
        private const val KEY_PINYIN_LINE_GAP_DP = "pinyin_line_gap_dp"
        private const val KEY_KEY_TRANSPARENCY_PERCENT = "key_transparency_percent"

        /**
         * 敲击音效反馈 6 键（2026-10-05）：音效开关 / 强度 / 静音仍播 / 分组映射 + 震动开关 / 档位。
         *
         * 全部要进备份白名单：验收标准是「所有配置与设置参数都能导出 / 导入」，
         * 音色选择与震动档位同样是用户偏好，换机必须带走。
         */
        private const val KEY_TAP_SOUND_ENABLED = "tap_sound_enabled"
        private const val KEY_TAP_SOUND_VOLUME = "tap_sound_volume"
        private const val KEY_TAP_SOUND_ON_SILENT = "tap_sound_on_silent"
        private const val KEY_TAP_SOUND_MAP = "tap_sound_map"
        private const val KEY_TAP_VIBRATE_ENABLED = "tap_vibrate_enabled"
        private const val KEY_TAP_VIBRATE_STRENGTH = "tap_vibrate_strength"
        /**
         * 已退役：旧版单值皮肤键，现在只在 [ensureSkinSlotsMigrated] 里读取，不再写入。
         * 常量名保留原样，好让备份覆盖面守卫把它一并清点（见 `PrefsBackupCoverageTest.retiredKeys`）。
         */
        private const val KEY_KEYBOARD_SKIN = "keyboard_skin"

        /** 亮色 / 暗色两档的键盘皮肤（见 [KeyboardSkins] 与 [ThemeManager.keyboardSkin]） */
        private const val KEY_SKIN_LIGHT = "skin_light"
        private const val KEY_SKIN_DARK = "skin_dark"
        /** 主题模式与定时切换时刻（见 [ThemeManager]） */
        private const val KEY_THEME_MODE = "theme_mode"

        /** 符号分组顺序（label 串；空 = 默认，见 [SymbolOrder]） */
        private const val KEY_SYMBOL_ORDER = "symbol_group_order"

        /** 被禁用的符号分组（label 串；空 = 全部启用，见 [SymbolOrder]） */
        private const val KEY_SYMBOL_DISABLED_GROUPS = "symbol_disabled_groups"

        /** 底栏标点输出四键（中文/英文 × 逗号/句号，限一个字符，见 [PunctOutput]） */
        private const val KEY_PUNCT_COMMA_CN = "punct_comma_cn"
        private const val KEY_PUNCT_COMMA_EN = "punct_comma_en"
        private const val KEY_PUNCT_PERIOD_CN = "punct_period_cn"
        private const val KEY_PUNCT_PERIOD_EN = "punct_period_en"

        private const val KEY_FAVORITE_SYMBOLS = "favorite_symbols"

        /** 图库快贴绑定的目录 URI（SAF 目录树；见 [galleryTreeUri]） */
        private const val KEY_GALLERY_TREE_URI = "gallery_tree_uri"

        /** 「导出全部图片」的目标目录 URI（SAF 目录树；见 [clipExportTreeUri]） */
        private const val KEY_CLIP_EXPORT_TREE_URI = "clip_export_tree_uri"

        /** 图库快贴：点图插入后自动收面板、回打字键盘（见 [galleryAutoReturn]） */
        private const val KEY_GALLERY_AUTO_RETURN = "gallery_auto_return"

        /** 图库面板缩略图布局（见 [galleryColumns]、[galleryCellHeightDp]） */
        private const val KEY_GALLERY_COLUMNS = "gallery_columns"
        private const val KEY_GALLERY_CELL_HEIGHT_DP = "gallery_cell_height_dp"

        // 悬浮键盘（2026-10-23）：总开关 / 绑定包名 / 竖屏几何 / 横屏几何。
        // 几何键**分成两个**是产品口径（横屏宽高比不同，不能沿用竖屏），不是历史包袱。
        private const val KEY_FLOATING_ENABLED = "floating_keyboard_enabled"
        private const val KEY_FLOATING_APPS = "floating_keyboard_apps"
        private const val KEY_FLOATING_GEOMETRY_PORTRAIT = "floating_geometry_portrait"
        private const val KEY_FLOATING_GEOMETRY_LANDSCAPE = "floating_geometry_landscape"

        /**
         * 缩略图每行张数：默认 5，可调 3..8（面板宽度固定 ⇒ 张数即宽度档）。
         *
         * 上下限对 [GallerySettingsActivity] 的拖动条开放：SeekBar 的 progress 用「值 − 最小值」
         * 这个线性映射，max 必须与这里同源，否则档位一改两处就对不上。
         */
        internal const val GALLERY_COLUMNS_DEFAULT = 5
        internal const val GALLERY_COLUMNS_MIN = 3
        internal const val GALLERY_COLUMNS_MAX = 8

        /** 缩略图行高（dp）：默认 76，可调 40..120（上下限同上，供拖动条的 max 使用） */
        internal const val GALLERY_CELL_HEIGHT_DEFAULT = 76
        internal const val GALLERY_CELL_HEIGHT_MIN = 40
        internal const val GALLERY_CELL_HEIGHT_MAX = 120

        /**
         * `favorite_symbols` 的导入长度上限（32K 字符 ≈ 百页符号，远超任何真实用法）。
         *
         * 它必须与 `symbol_group_order` 一样在导入时归一：解析发生在键盘视图构造的**主线程**上，
         * 超长 JSON 会让每次重建键盘都做百万级解析（ANR/OOM），且值已落盘、重启输入法也无效。
         *
         * 取值要留出真实容量：单项最长 8 字符、序列化后每项约 12 字符，原先的 4096 约三百项即触顶，
         * 收藏更多的用户自己的备份会导不回来（该键被整条拒收）。32K 下解析仍是毫秒级。
         */
        internal const val MAX_FAVORITE_SYMBOLS_CHARS = 32 * 1024

        /**
         * 数字行文本的落盘上限（字符）：10 槽 × 4 码点，加 JSON 转义膨胀也远小于此；
         * 这道闸只为挡住手工改坏的巨型串（与 [MAX_FAVORITE_SYMBOLS_CHARS] 同一定位）。
         */
        internal const val MAX_NUMBER_ROW_LABELS_CHARS = 1024
        private const val KEY_THEME_LIGHT_AT = "theme_light_at"
        private const val KEY_THEME_DARK_AT = "theme_dark_at"

        /** 定时切换的默认时刻：07:00 亮起 / 19:00 暗起 */
        const val DEFAULT_THEME_LIGHT_AT_MIN = 7 * 60
        const val DEFAULT_THEME_DARK_AT_MIN = 19 * 60
    }
}
