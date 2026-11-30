# AI 文本动作（长按翻译展开）— 实施方案

> 状态：**已实施并装机验证**（2026-10-09，提交 `fc4f8de`；9 个动作已用 DeepSeek 真实凭据全量实测）
> 目标版本：v1
> 关联：功能面板（`PinyinKeyboardView.renderFunctionPanel`）、在线翻译（`JinnIme.startTranslate` / `TranslationClient` / `OpenAiTranslator` / `Prefs.translationProvider`）
> 三项已拍板决策（A / B / C）+ 一处 padding 兜底；本轮复审另定四条实现约束（D–G）。

## 〇、本轮复审修正（相对初稿）

| # | 初稿写法 | 修正 |
|---|---|---|
| 1 | `ActionLanding`（REPLACE / APPEND / PANEL） | **删除**：v1 落地方式与动作无关 —— 有选区替换、无选区追加，由快照的 `replaceSelection` 决定。留 `when(landing)` 三个分支调同一函数是死代码，`PANEL` 更是「写了不用」的枚举值（L-435 口径） |
| 2 | 「Provider 层零改动，IME 侧构造 config」 | **不成立**：`TranslationClient.translate(provider, …)` 收的是**已构造好的 provider 实例**，config 在 `Prefs.translationProvider(id)` 内部注入。需在 `Prefs` 增加带 config 覆盖的两参重载，IME 侧改调它 |
| 3 | 不支持动作时 `onLongClick` 返回 `false`（回落单击） | **必须返回 `true`**：返回 false 时抬手仍会触发 `onClick` ⇒ 用户「长按看看」将直接发起一次**已计费**的翻译 |
| 4 | `renderActionPanel` 位置未定 | **必须定义在 `buildFunctionButton` 之后**：`DocsReferenceTest` 用 `substringAfter("private fun renderFunctionPanel()").substringBefore("private fun buildFunctionButton(")` 解析常驻按钮顺序并与 `功能总览.md` 对拍，插在中间会把动作排的 label 算进常驻清单 |
| 5 | 复位只覆盖「刷新候选栏 / 会话边界」 | **补直出上屏**：英文 / 符号 / 数字层走 `listener?.onCommitText`（11 处），不经 `refreshCandidateBar`，兜底判据覆盖不到 ⇒ 接线挂 `JinnIme.onUpdateSelection`（一处覆盖全部上屏） |
| 6 | `translateRepeatKey` 在 `sent` 前插 action | **action 放末尾并带默认值**：现有 6 处位置参数调用（`RecentFixesRegressionTest`）零改动 |
| 7 | `AiAction.of(id)` 归一入口 | **删除**：v1 不持久化动作，无调用点（v2 做「预选动作」时再加） |

> 连带：新增测试类会改变门禁计数 —— `AGENTS.md`（现 94 类 / 1302 例）与 `功能总览.md` 的计数由 `DocsReferenceTest` 对拍，实施后必须同步。

---

## 一、目标与范围

### 1.1 目标

把现有「翻译」泛化为「AI 文本动作」：

- **单击**翻译键 = 执行默认动作（翻译）—— 现有肌肉记忆与行为不变。
- **长按**翻译键 = 候选栏整条切换为「动作排」。
- **点任一动作** = 执行该动作 + 自动收回常规功能面板。
- **点「返回」** = 收回常规功能面板，不执行任何动作。

### 1.2 范围内（v1）

- 动作领域模型（`AiAction`）
- Provider 能力判据（`TranslationProviderId.supportsActions`）
- OpenAI 兼容的动作 → 提示词模板映射（`OpenAiTranslator.defaultPromptOf`）
- IME 链路：`startTranslate(action)`、去重指纹加动作、provider 按动作注入 config、日志加动作
- 键盘展开态：长按手势、`renderActionPanel`、复位接线
- 守卫、文档、测试计数同步

### 1.3 范围外（v1 不做，留 v2）

- 设置页「每动作自定义提示词」
- 独立展示面板（提炼 / 回复类动作的结构化展示）
- 多配置档、非 OpenAI 兼容 Provider 的动作支持
- 动作级灰度开关（不加 Prefs 键 —— 每加一键都要进备份白名单与导入导出）
- 动作的「预选 / 上次使用」记忆

---

## 二、交互定义

### 2.1 常规功能面板（不变）

```
[历史] [方向] [全选] [复制] [粘贴] [图库] [翻译] [收起]
                                        ↑ 单击 = 翻译
                                        ↑ 长按 = 展开动作排
```

顺序恒为 历史/方向/全选/复制/粘贴/[图库]/[翻译]/收起，**「收起」恒最右**；图库键按宿主声明增减，翻译键按总开关增减。

### 2.2 展开态（动作排）

```
[润色] [正式] [口语] [精简] [扩写] [提炼] [纠错] [回复] [返回]
                                                    ↑ 红键、恒最右、只收回不执行
```

- 展开态**不含「翻译」**（翻译是单击默认动作，展开排只放「翻译之外」的动作）。
- 点任一动作 → 执行 + 收回；点「返回」 → 只收回。
- 展开态下键盘其余区域照常可用；**任何输入 / 换层 / 面板切换 / 会话边界都会收回**（见 §6.5）。

### 2.3 已拍板决策

| # | 决策点 | 结论 |
|---|---|---|
| A | 展开排是否含「翻译」 | **不含** |
| B | 退出口形态 | **末尾「返回」红键（最右侧）**，只收回不执行 |
| C | 槽位分配 | **取现有面板宽度，各键 weight=1 平均分配**（9 键） |

### 2.4 padding 兜底（决策 C 的必要补充）

9 键均分 + 现有内边距会在窄屏溢出，换算口径沿用 L-1010（容器宽 = 屏宽，未计入键盘两侧内边距）：

- **320dp 屏**：每键 35.5dp − margin 4dp（2dp×2）= 31.5dp；再减 padding 16dp（8dp×2）⇒ 内容区 ≈15dp，放不下 13sp 两字（≈26dp）。
- **兜底**：`renderActionPanel` 里对这 9 个键统一把内边距收到 **2dp**（内容区 ≈27.5dp，可放下）。
- 360dp 及以上屏不受影响（40 − 4 − 4 = 32dp）。
- 不改决策 C 的「平均分配」原则，只收紧内边距；`PANEL_COMPACT_SLOTS`（8 键 → 4dp）那套逻辑**保持不动**。
- ⚠ 已知限制（v1 接受）：系统字体放大（`fontScale > 1`）时 13sp 两字会超过 26dp，窄屏上标签可能被截；此时属视觉降级，不阻断操作（按钮仍在、仍可点）。

---

## 三、领域模型

### 3.1 新建 `app/src/main/java/com/jinn/inputmethod/AiAction.kt`

```kotlin
package com.jinn.inputmethod

/**
 * AI 文本动作（2026-10-09 新增）。
 *
 * 把现有「翻译」泛化为「对选中 / 光标处文本执行一次 LLM 变换」：
 *  - 单击翻译键 = [DEFAULT]（翻译，行为与改造前完全一致）
 *  - 长按翻译键 = 候选栏切到 [EXPANDABLE] 排（不含 TRANSLATE —— 它是单击语义）
 *  - 落地方式 v1 不区分：有选区替换选区、无选区追加下一行（见 JinnIme.appendTranslation）
 *
 * ⚠ 只有支持自定义提示词的 Provider（当前仅 OpenAI 兼容）能执行非 TRANSLATE 动作，
 *    判据见 TranslationProviderId.supportsActions。
 */
internal enum class AiAction(val id: String, val label: String) {
    TRANSLATE("translate", "翻译"),
    POLISH   ("polish",    "润色"),
    FORMAL   ("formal",    "正式"),
    CASUAL   ("casual",    "口语"),
    SHORTEN  ("shorten",   "精简"),
    EXPAND   ("expand",    "扩写"),
    SUMMARY  ("summary",   "提炼"),
    PROOFREAD("proofread", "纠错"),
    REPLY    ("reply",     "回复"),
    ;

    companion object {
        /** 单击翻译键执行的动作 */
        val DEFAULT = TRANSLATE

        /** 长按展开时展示的动作（顺序即界面顺序） */
        val EXPANDABLE: List<AiAction> = entries.filter { it != TRANSLATE }
    }
}
```

**不引入 `ActionLanding` 与 `AiAction.of()`**（理由见 §〇-1 / §〇-7）。

### 3.2 Provider 能力判据（加在 `Translation.kt` 的 `TranslationProviderId` 附近）

```kotlin
/**
 * 该 Provider 能否执行「翻译之外」的 AI 动作（靠自定义提示词驱动）。
 *
 * 专用翻译 API（阿里云 / Azure / 百度通用 / DeepL）接口只有一个 translate；
 * [TranslationProviderId.BAIDU_LLM] 也不带提示词（请求体固定 appid/from/to/q）——
 * 只有 OpenAI 兼容能承载（messages 由 system / user 提示词组装）。
 *
 * 用在两处：翻译键**长按是否可展开**、以及是否渲染动作排。
 */
internal val TranslationProviderId.supportsActions: Boolean
    get() = this == TranslationProviderId.OPENAI
```

---

## 四、Provider 层（`OpenAiTranslator.kt`）

### 4.1 动作 → 默认提示词映射

现有 `PROMPT_PRESETS`（翻译专业方向四套，供设置页下拉）**保留不动**。新增按 `AiAction` 索引的默认模板：

> 定义位置：`OpenAiTranslator` 的 **companion 内部**（与 `PROMPT_PRESETS` 并列）—— 那里才能直接引用 `PromptPreset` 与 `DEFAULT_SYSTEM_PROMPT` / `DEFAULT_USER_PROMPT`；外部（`Prefs` / `JinnIme` / 测试）按 `OpenAiTranslator.defaultPromptOf(action)` 调用。

```kotlin
/**
 * 每个动作的默认 system / user 模板。
 *
 * 约束：user 模板**必须含 {{text}}**（现成的 applyTemplateEnsuringText 兜底继续生效；
 * 缺了会在运行时把原文追加到消息末尾并留 W 日志）。
 * TRANSLATE 的 user 含 {{target_language}}；其余动作不含（模板里也没有该变量）。
 */
internal fun defaultPromptOf(action: AiAction): PromptPreset = when (action) {
    AiAction.TRANSLATE -> PromptPreset("默认翻译", DEFAULT_SYSTEM_PROMPT, DEFAULT_USER_PROMPT)
    AiAction.POLISH -> PromptPreset(
        "润色",
        "你是中文文字编辑。只输出润色后的文本，保持原意与信息量不变，只让表达更通顺自然；不加解释、不加引号、不加前后缀。",
        "请润色以下文本，只返回润色结果：\n{{text}}",
    )
    AiAction.FORMAL -> PromptPreset(
        "正式",
        "你是正式书面语改写者。只输出改写后的文本，用词规范、语气正式礼貌；不加解释、不加前后缀。",
        "请把以下文本改写为正式书面表达，只返回结果：\n{{text}}",
    )
    AiAction.CASUAL -> PromptPreset(
        "口语",
        "你是日常口语改写者。只输出改写后的文本，语气自然口语、贴近聊天；不加解释、不加前后缀。",
        "请把以下文本改写为自然口语，只返回结果：\n{{text}}",
    )
    AiAction.SHORTEN -> PromptPreset(
        "精简",
        "你是文字压缩者。只输出精简后的文本，删冗余、留要点，不丢关键信息；不加解释。",
        "请精简以下文本，只返回精简结果：\n{{text}}",
    )
    AiAction.EXPAND -> PromptPreset(
        "扩写",
        "你是内容扩写者。只输出扩写后的文本，补充细节使表达更完整，不改变原意；不加解释。",
        "请扩写以下文本，只返回扩写结果：\n{{text}}",
    )
    AiAction.SUMMARY -> PromptPreset(
        "提炼",
        "你是要点提炼者。只输出要点，用简短分行列出；不加解释、不加开场白。",
        "请提炼以下内容的要点，只返回要点：\n{{text}}",
    )
    AiAction.PROOFREAD -> PromptPreset(
        "纠错",
        "你是校对员。只输出改正后的文本，修正错别字、标点、语法错误，不改动原意与风格；不加解释。",
        "请纠正以下文本的错别字与语法错误，只返回改正后的文本：\n{{text}}",
    )
    AiAction.REPLY -> PromptPreset(
        "回复",
        "你是回复助手。根据给定内容生成一段得体的回复，语气自然；只输出回复正文，不加解释、不加引号。",
        "请针对以下内容生成一段回复：\n{{text}}",
    )
}
```

`PromptPreset` 是 `OpenAiTranslator` companion 内的 data class，文档与代码里直接写 `OpenAiTranslator.PromptPreset(...)`（Kotlin 允许省略 `Companion`）。

### 4.2 请求携带动作 —— 注入点在 `Prefs`，不在 `TranslationClient`

**事实核对（初稿此处有误）**：`TranslationClient.translate(provider, text, target, traceId, onDone)` 只收 provider 实例；`systemPrompt / userPrompt` 是在 `Prefs.translationProvider(id)` → `TranslationClient.providerOf(openAi = openAiConfig)` 构造 `OpenAiTranslator` 时注入的。

新增（`Prefs.kt`，紧邻 `translationProvider(id)`）：

```kotlin
/**
 * 带 config 覆盖的 Provider 组装（AI 文本动作专用）。
 *
 * ⚠ 不做成 [translationProvider] 的默认参数：默认参数在**调用时**求值，
 *    会给每次翻译白加一次 openAiConfig 组装（L-530 / L-531 的同款教训：
 *    调用方应按 id 只读该家凭据）。
 * 非 OpenAI 家忽略覆盖（动作根本到不了那里）。
 */
internal fun translationProvider(id: TranslationProviderId, openAi: OpenAiConfig): TranslationProvider? =
    if (id == TranslationProviderId.OPENAI) {
        TranslationClient.providerOf(id, openAi = openAi)
    } else {
        translationProvider(id)
    }
```

Provider 层本身（`OpenAiTranslator` / `TranslationClient`）**零改动** —— `buildRequest` 从 `config` 取提示词，`buildBody` 的 `applyTemplate` / `applyTemplateEnsuringText` 自动处理占位符与缺占位符兜底。

### 4.3 与用户自定义提示词的语义冲突（必读）

设置页的 `openAiSystemPrompt / openAiUserPrompt` 是用户**为「翻译」写的**，非翻译动作套用会语义错位。

**v1 规则**：

- `TRANSLATE`：**沿用**用户自定义提示词（行为与改造前一致）。
- 其余动作：**强制内置模板** `defaultPromptOf(action)`。

在 OpenAI 配置页的提示词区块加一行说明（文案写在代码里的 `const val TEXT_*`，**不动 `strings.xml`** —— 项目约定）：

```
自定义提示词只用于「翻译」；润色 / 精简等动作使用内置模板。
```

---

## 五、IME 层（`JinnIme.kt`）

### 5.1 接口与入口

- `PinyinKeyboardView.Listener`（`fun onTranslate()` 在 107 行）：
  - 保留 `onTranslate()`
  - **新增** `fun onAiAction(action: AiAction)`
  - **新增** `fun supportsAiActions(): Boolean`
  - 可选 **新增** `fun onAiActionsUnsupported()`（不支持的动作请求统一提示；若键盘侧自行 toast 则不加）
- `JinnIme` 实现：**动作与单击共用同一段闸门**（搜索态 / 剪贴板面板打开 / 日志），不能各写一遍：

```kotlin
override fun onTranslate() = requestTranslate(AiAction.DEFAULT)
override fun onAiAction(action: AiAction) = requestTranslate(action)
override fun supportsAiActions(): Boolean =
    TranslationProviderId.of(prefs.translateProvider).supportsActions

/** 翻译键的唯一入口：单击与动作排都走这里，闸门只此一份 */
private fun requestTranslate(action: AiAction) {
    if (rejectedBySearchPanel(action.id)) return
    if (pinyinKeyboard?.isClipboardActive() == true) {
        Diagnostics.w(TAG, "剪贴板面板打开时忽略「${action.id}」（避免请求被随后的粘贴作废）")
        toast(TEXT_TRANSLATE_CLIPBOARD_OPEN)
        return
    }
    Diagnostics.i(TAG, "功能面板: 动作=${action.id}")
    startTranslate(action)
}
```

- `startTranslate`（2732 行）签名改为 `private fun startTranslate(action: AiAction = AiAction.DEFAULT)`（默认值保证既有调用点零改动）。

### 5.2 `startTranslate` 内部改动点（行号复核 2026-10-09）

| 位置 | 改动 |
|---|---|
| 2738 日志 | 加 `action=${action.id}` |
| 2808 provider 构造 | **改写**：`id` 提前到此处，按动作决定是否注入模板（见 §5.4） |
| 2832~2932 取原文 / 选区 / 范围 | 不动（逻辑通用） |
| 2869 provider id | 与 2808 合并为一次求值（`id` 只取一次） |
| 2870~2874 scope / maxBytes / target | 不动 |
| 2930 / 2932 提取 | 不动 |
| 2940 去重指纹 | **加 action**（见 §5.3） |
| 3050~3060 日志（provider / 语言 / 字数） | 加动作名 |
| 3082 互译 | **v1 不改**（见下方说明） |
| 3086 请求 | 不动（provider 已带正确 config） |
| 3100~3112 结果分派 | 不动（`appendTranslation` 原样调用） |
| 3186 cancelTranslate | 末尾加 `pinyinKeyboard?.resetActionPanel()`（见 §6.5） |

**3082 互译不必改**：现有判据是 `if (id != TranslationProviderId.OPENAI) mutualSwapTarget(...)` —— OpenAI 路径本就跳过互译，而非 TRANSLATE 动作只可能来自 OPENAI（`supportsActions` 门控），因此「互译仅 TRANSLATE」在 v1 是**不可达分支**，加了只是死代码。v2 若放开 `BAIDU_LLM`，再改成 `if (id != OPENAI || action != TRANSLATE)`。

### 5.3 去重指纹（易漏，必改）

现有 `translateRepeatKey(id, target, openAiTarget, scope, sent)`（4271 行）不含动作 ⇒ 同一段原文「翻译 → 润色」的第二次请求会被误判「刚刚翻译过」而静默丢弃。

```kotlin
internal fun translateRepeatKey(
    provider: TranslationProviderId,
    target: TranslationLanguage,
    openAiTarget: String,
    scope: TranslationScope,
    sent: String,
    // 动作维度（2026-10-09）：同一段原文的不同动作是两次合法请求。
    // ⚠ 带默认值且放**末尾**：现有 6 处位置参数调用（RecentFixesRegressionTest）零改动。
    action: AiAction = AiAction.DEFAULT,
): String = "${action.id}|${provider.id}|${effectiveTargetLabel(provider, target, openAiTarget)}|${scope.id}|$sent"
```

IME 调用点（2940）改命名参数：

```kotlin
val repeatKey = translateRepeatKey(
    id, target, prefs.openAiTargetLanguage, scope, sent = slice.text, action = action,
)
```

### 5.4 provider 按动作构造

```kotlin
// 2808 附近（原 `val provider = prefs.translationProvider()`）
// id 提前：原来在 2869 才取，这里先用一次并复用（translateProvider 的 getter 在键未写入时会逐家探测凭据）
val id = TranslationProviderId.of(prefs.translateProvider)
val provider = if (action == AiAction.TRANSLATE) {
    // 翻译保留用户自定义提示词（行为与改造前逐字一致）
    prefs.translationProvider(id)
} else {
    // 其余动作走内置模板；非 OpenAI 家 supportsActions=false，动作排根本不出现，到不了这里
    val preset = OpenAiTranslator.defaultPromptOf(action)
    prefs.translationProvider(
        id,
        prefs.openAiConfig.copy(systemPrompt = preset.system, userPrompt = preset.user),
    )
}
```

⚠ `prefs.openAiConfig` 是**属性**（`internal val`，1142 行），初稿写成 `openAiConfig()` 是错的；且 `.copy(...)` 只在非 TRANSLATE 分支求值（不走默认参数，理由见 §4.2）。

### 5.5 落地

`appendTranslation(connection, snapshot, outcome.text)`（3251 行）**完全不用动**：有选区替换、无选区追加下一行；`TranslateSnapshot` 的逐字校验继续保护所有动作。「提炼 / 回复」在 v1 与其它动作同款落地，独立面板留 v2。

### 5.6 日志字段

- 新增实例字段 `translateActionName`（与 `translateProviderName` 并列，在 3050 行附近赋值 `action.id`）。
- 看门狗日志（303 行）、取消日志（3197~3202）、边界取消日志同步带动作名。
- 日志前缀仍用「翻译:」（既有诊断包检索习惯），动作信息以 `action=xxx` 字段携带；不改动既有文案常量。

---

## 六、键盘层（`PinyinKeyboardView.kt`）

### 6.1 新增字段

放在 `translateButtonBox`（3243 行）旁：

```kotlin
/** 动作排是否展开（长按翻译键进入；任何输入 / 换层 / 面板切换 / 会话边界复位，见 resetActionPanel） */
private var actionPanelExpanded = false
```

### 6.2 `buildFunctionButton` 支持长按（3048 行）

签名加一个**可选**参数（现有调用点全用命名参数 ⇒ 零改动）：

```kotlin
private fun buildFunctionButton(
    label: String,
    hint: String,
    red: Boolean = false,
    /** 长按回调：返回 true = 吃掉事件（不触发 onClick）；返回 false = 抬手仍会走 onClick */
    onLongClick: (() -> Boolean)? = null,
    onClick: () -> Unit,
): View
```

`apply` 块内追加：

```kotlin
onLongClick?.let { handler ->
    setOnLongClickListener {
        KeyFeedback.fire(TapSound.G_FUNC)
        handler()
    }
}
```

### 6.3 翻译键加长按（3005~3019 行）

```kotlin
if (prefs.translateEnabled) {
    translateButtonBox = buildFunctionButton(
        label = if (translateInFlight) LABEL_TRANSLATING else LABEL_TRANSLATE,
        hint = "长按更多",
        onLongClick = {
            when {
                // 在途：吃掉长按，不给第二个入口。
                // ⚠ 在途按钮只被置 isClickable=false（L-764：不能用 isEnabled，读屏会失去状态），
                //    而 setOnLongClickListener 自己会把 longClickable 置真 ⇒ 长按仍会触发，必须显式拦。
                translateInFlight -> true
                // 剪贴板面板打开：与 requestTranslate 的拦截口径一致（键还在，但点了会被 IME 拒）
                clipboardActive -> true
                listener?.supportsAiActions() != true -> {
                    // ⚠ 必须返回 true：返回 false 时抬手会走 onClick ⇒ 用户「长按看看」
                    //    直接发起一次真实（计费）的翻译，与「长按无效」的直觉完全相反。
                    toast(TEXT_ONLY_OPENAI_ACTIONS)
                    true
                }
                else -> {
                    actionPanelExpanded = true
                    refreshCandidateBar()   // 重画 → 走展开分支
                    true
                }
            }
        },
        onClick = {
            Diagnostics.i(TAG, "功能面板: 点翻译 inFlight=$translateInFlight")
            listener?.onTranslate()
        },
    ).also { applyTranslatingVisuals(it, translateInFlight) }
    viewCandidateList.addView(translateButtonBox)
} else {
    translateButtonBox = null
}
```

- `TEXT_ONLY_OPENAI_ACTIONS = "AI 动作仅支持 OpenAI 兼容服务方"`：键盘侧文案常量（与 `LABEL_*` 同处），直接 `Toast.makeText(context, TEXT_ONLY_OPENAI_ACTIONS, Toast.LENGTH_SHORT).show()`（视图侧已有硬编码文案先例）。
- `hint = "长按更多"` **只进 contentDescription**（第二行小字早已删除）⇒ 对普通用户**不可见**，可发现性靠：设置页说明行（§4.3）+ 无障碍名。别把它当视觉提示。

### 6.4 `renderFunctionPanel` 展开分支（2910 行）

在 `clearCandidateList()` 与 `setClearButtonVisible(false)` 之后、`isPanelSearch()` 判断之前插入：

```kotlin
// 动作排（长按翻译键展开）：本帧整条切换为动作排，其余分支全不参与
if (actionPanelExpanded) {
    renderActionPanel()
    return
}
```

新增 `renderActionPanel()` —— **定义位置必须在 `private fun buildFunctionButton(` 之后**（§〇-4；建议紧接其后的位置）：

```kotlin
/**
 * 动作排（长按翻译键展开）。9 键：8 个动作 + 末尾「返回」红键。
 *
 * 槽位：各键 weight=1 平均分配（决策 C）；内边距统一收到 2dp 兜底窄屏溢出（§2.4）。
 * ⚠ 本函数不得定义在 renderFunctionPanel 与 buildFunctionButton 之间 ——
 *    DocsReferenceTest 的切片会把这里的 label 算进常驻按钮清单。
 */
private fun renderActionPanel() {
    // 清掉上帧的按钮引用（与搜索态早退同款）：置 null 后 setTranslating 不会去改已脱离视图树的 View
    translateButtonBox = null
    directionButtonBox = null
    galleryButtonBox = null
    for (action in AiAction.EXPANDABLE) {
        viewCandidateList.addView(buildFunctionButton(
            label = action.label,
            hint = "AI",
            onClick = {
                Diagnostics.i(TAG, "动作面板: 点击 ${action.id}")
                actionPanelExpanded = false
                listener?.onAiAction(action)
                refreshCandidateBar()   // 显式重画：回到常规面板（不依赖 setTranslating 的时序）
            },
        ))
    }
    viewCandidateList.addView(buildFunctionButton(
        label = "返回",
        hint = "取消",
        red = true,
        onClick = {
            Diagnostics.i(TAG, "动作面板: 返回")
            actionPanelExpanded = false
            refreshCandidateBar()
        },
    ))
    // 9 键均分必溢出窄屏：内边距从 8dp 收到 2dp（§2.4；4dp 放不下 13sp 两字）
    for (i in 0 until viewCandidateList.childCount) {
        viewCandidateList.getChildAt(i).setPadding(dp(2), dp(4), dp(2), dp(4))
    }
    if (Diagnostics.KEY_TRACE) Diagnostics.v(TAG, "动作面板(${viewCandidateList.childCount} 按钮)")
}
```

约束：本函数只 `addView`，**不得出现 `viewCandidateList.removeAllViews()`**（L-809 守卫：全仓只允许出现 2 次；清容器由 `renderFunctionPanel` 开头的 `clearCandidateList()` 负责）。

### 6.5 复位点清单（最重要，一处漏 = 面板卡死）

动作排是「功能面板态」的附属态，只在候选栏无内容时有效。**五类接线**：

| # | 场景 | 接线点 | 说明 |
|---|---|---|---|
| 1 | 会话边界（换框 / 收起键盘 / 切语音 / 销毁） | `JinnIme.cancelTranslate()` 末尾 | 该函数已被 `onFinishInput` / `onStartInput` / `onStartInputView` / `onFinishInputView` / `switchToVoiceKeyboard` / `onDestroy` 全部调用 —— 一处接线全覆盖 |
| 2 | 宿主文本 / 光标变化（一切上屏） | `JinnIme.onUpdateSelection()` 紧接 `super` 之后 | 覆盖 11 处 `listener?.onCommitText` 直出路径（英文 / 符号 / 数字 / 大写）与候选点选 —— 这些**不刷候选栏**，靠 §3 的兜底判据拦不住 |
| 3 | 切层 / 密码模式 / 拼音串 / 预测 | `refreshCandidateBar()` 开头兜底判据 | 中文打字、切符号 / 数字层、进密码模式自然收回 |
| 4 | 打开剪贴板 / 图库 / 搜索 / 方向面板 | 各 `showXxxPanel()` 开头 | 幂等，最稳；已有的 `hideXxxPanel()` 会 `refreshCandidateBar()` |
| 5 | 键盘视图重建 | 无需处理 | 新视图字段天然为 `false`（`recreateKeyboardView` / `onCreateInputView`） |

**换肤 / 换透明度不特意复位**：`refreshAppearance()` / `syncKeyboardSkin()` 会重刷候选栏，展开态原样保留并重渲染动作排（不打断用户）—— 与「点返回才收起」一致，别顺手加复位。

键盘侧新增（幂等）：

```kotlin
/** 收起动作排（幂等）：IME 在会话边界 / 上屏时调用；键盘内部在换层、开面板时也调 */
fun resetActionPanel() {
    if (!actionPanelExpanded) return
    actionPanelExpanded = false
    refreshCandidateBar()
}
```

IME 侧两处调用：

```kotlin
private fun cancelTranslate(notify: Boolean = false) {
    ...
    // 会话边界一并收起动作排（键盘可能尚未创建 / 已销毁，判空）
    pinyinKeyboard?.resetActionPanel()
}

override fun onUpdateSelection(...) {
    super.onUpdateSelection(...)
    // 宿主文本 / 光标变化 ⇒ 用户已在输入：展开态一并收起。
    // 放 super 之后第一行，任何早退都不漏（英文 / 符号 / 数字层直出不刷候选栏，兜底判据覆盖不到）
    pinyinKeyboard?.resetActionPanel()
    val ours = selectionExpectations.consumeIfOurs(newSelStart, newSelEnd)
    ...
}
```

兜底判据（`refreshCandidateBar()` 开头，任何早退之前）：

```kotlin
// 动作排只活在「功能面板态」：本帧要渲染符号层 / 密码数字条 / 候选 / 预测 / 拼音串时顺手收起。
// 判据用「本帧实际要渲染什么」而不是 composing 长度：符号层与数字层都是 layer != LAYER_LETTER。
if (actionPanelExpanded &&
    (layer != LAYER_LETTER || passwordPad || composing.isNotEmpty() || lastPredictions.isNotEmpty())
) {
    actionPanelExpanded = false
}
```

⚠ 初稿的 `if (hasCandidates || composing.isNotEmpty())` 有两处错：`refreshCandidateBar` 里没有 `hasCandidates` 变量；且漏了 `layer` 与 `passwordPad`。

### 6.6 文案常量（3859 行附近）

- `LABEL_TRANSLATE = "翻译"` 保留。
- `LABEL_TRANSLATING` 由 `"翻译中"` 改为 **`"处理中"`**（动作可能是润色 / 提炼，不再是纯翻译）。已核对：无守卫断言该字面量，`applyTranslatingVisuals` 全走常量。
- 新增 `TEXT_ONLY_OPENAI_ACTIONS`（§6.3）。

---

## 七、守卫与文档

### 7.1 受影响守卫（实施前逐条过）

1. **`DocsReferenceTest`（面板按钮顺序）**：`substringAfter("private fun renderFunctionPanel()").substringBefore("private fun buildFunctionButton(")` 里的 `label = …` 与 `功能总览.md`「**功能面板按钮**」清单逐条对拍 ⇒ 约束 §〇-4，且文档侧**不得**把动作写进那份清单。
2. **`RecentFixesRegressionTest`**：
   - `translateRepeatKey` 有 6 处**位置参数**调用 ⇒ action 放末尾带默认值（§5.3）即零改动；
   - L-656 守卫按字符串 `appendTranslation(connection, snapshot, outcome.text)` 索引 ⇒ §5.5 不改就保持；
   - `blockAfter(ime, "private fun startTranslate")` 锚点：签名加参数不影响；
   - `++translateGeneration` 唯一性、看门狗唯一性：不动。
3. **`GalleryInsertTest.功能面板到八键要收窄内边距`**：要求 `renderFunctionPanel` 体内保留 `PANEL_COMPACT_SLOTS` + `childCount >= PANEL_COMPACT_SLOTS` + `setPadding(dp(4), …)` 三件套 ⇒ 那套逻辑保持不动，动作排的 2dp 收窄写进 `renderActionPanel`。
4. **L-809 系列**：`viewCandidateList.removeAllViews()` 全仓只允许 2 处；`renderFunctionPanel` 必须含 `clearCandidateList()`（动作排分支在其之后，天然满足）。
5. **`DocsReferenceTest` 计数与清单**：新增测试类 / 用例后同步 `AGENTS.md`（94 类 / 1302 例 → 新值）与文档里提到的测试类名；`功能总览.md` 计数速览同步。

### 7.2 新增单测（阶段 1 即写，建议新文件 `AiActionTest.kt`）

- 每个动作模板（含 TRANSLATE）的 user 都含 `{{text}}`（用 `OpenAiTranslator.hasTextVar` 判，与运行期同源）。
- 非 TRANSLATE 动作的模板**不含** `{{target_language}}`（防止误代入）。
- `AiAction.EXPANDABLE` 不含 `TRANSLATE`，且顺序与枚举声明一致。
- `TranslationProviderId.supportsActions` 仅 `OPENAI` 为真。
- 指纹真跑：同 `provider/target/scope/sent`、不同 action ⇒ 指纹不同；同 action ⇒ 相同（纯函数直接调）。

### 7.3 文档同步

- **`功能总览.md`**（仓库根）：
  - §10 在线翻译段**顶格**新增一条（不缩进，避开 `takeWhile { it.startsWith("  ") }` 的清单解析）：
    `- **AI 文本动作**（长按翻译键）：展开 8 个动作（润色 / 正式 / 口语 / 精简 / 扩写 / 提炼 / 纠错 / 回复）+ 末尾红色「返回」；仅 OpenAI 兼容服务方支持，其余服务方长按不展开（会提示一次）。`
  - 「附：功能计数速览」翻译行同步（4 家服务商 + 1 通用标准 / 8 个动作）。
  - ⚠ **不改** §2「功能面板按钮」清单任何一行（守卫逐字对拍）。
- **`README.md`**（41~47 行「在线翻译」段）：补一条长按展开说明；提示词模板那条补「自定义提示词只作用于翻译，动作走内置模板」。
- **`AGENTS.md`**：门禁计数（测试类 / 例数）更新；若「在线翻译」描述需补动作一句则一并加。
- **`更新日志.md`**：本轮改动详记（含真机验证结论）。
- **`项目记忆.md`**：一段极简浓缩结果（本机自用，已 gitignore）。

---

## 八、分阶段实施

### 阶段 1 — 领域模型 + Provider 模板（纯逻辑）

- 新建 `AiAction.kt`；`Translation.kt` 加 `supportsActions`；`OpenAiTranslator.kt` 加 `defaultPromptOf`
- 新增 `AiActionTest.kt`（§7.2）
- 全量门禁：`.\gradlew.bat testDebugUnitTest --rerun-tasks --no-build-cache`
- 同步 `AGENTS.md` 计数
- 编译 + 装机（硬约束：每轮改动都要 `python build_apk.py --install` 验一遍）
- 可独立提交（<20 字）

### 阶段 2 — IME 链路打通（不带 UI）

- `Listener` 三个方法 + `requestTranslate` 收口（§5.1）
- `startTranslate(action)` + 默认参数
- 指纹加 action（末尾默认值）
- provider 按动作注入 config（`Prefs` 两参重载 + IME 侧改写）
- 日志加动作名
- 装机回归：单击翻译与改造前逐字一致（同一段文本、同一 provider）

### 阶段 3 — 键盘展开态

- `actionPanelExpanded` 字段、`buildFunctionButton` 的 `onLongClick`、翻译键长按
- `renderActionPanel`（定义位置！）+ `renderFunctionPanel` 展开分支
- `resetActionPanel` + 五类接线（§6.5）
- `LABEL_TRANSLATING` 改「处理中」
- 手测清单（真机，PACM00）：
  1. 长按翻译键 → 9 键动作排
  2. 点「返回」 → 收回常规面板
  3. 点动作 → 显示「处理中」并执行；结果落地后按钮复原
  4. 动作执行期间再长按 → 无响应（在途拦截）
  5. 展开态下打中文拼音 → 收回 + 正常候选
  6. 展开态下切英文直出 / 符号层 / 数字层 → 收回（**onUpdateSelection 路径**）
  7. 展开态下换输入框 / 收起键盘 / 切语音 → 收回
  8. 展开态下打开剪贴板 / 图库 → 收回
  9. 切到阿里云（非 OpenAI）→ 长按只弹提示、**不发起翻译**
  10. 关闭「启用翻译」总开关 → 翻译键不存在，无长按入口

### 阶段 4 — 守卫与文档

- 全量门禁 + 修红
- `功能总览.md` / `README.md` / `AGENTS.md` / `更新日志.md` / `项目记忆.md` 同步
- 提交（≤20 字、逐项 `git add`）、推送仅 `main`

---

## 九、风险与回滚

| 风险 | 缓解 |
|---|---|
| 展开态漏复位导致面板卡死 | 五类接线（§6.5，尤其 `onUpdateSelection` 与 `cancelTranslate`）+ 兜底判据 + 手测 5~8 条 |
| 不支持动作的 Provider 长按误触发付费翻译 | `onLongClick` **必须返回 true**（§〇-3、§6.3） |
| 在途请求期间再次发起 | `translateInFlight` 显式拦长按（`isClickable=false` 拦不住长按）+ IME 侧在途闸门 |
| 动作覆盖用户自定义提示词 | v1 只对非 TRANSLATE 强制内置模板；TRANSLATE 保留自定义（§4.3） |
| 9 键窄屏溢出 | padding 收 2dp（§2.4）；大字体仍可能截断，属已知视觉降级 |
| 可发现性（没人知道能长按） | 设置页说明行（可见）+ hint（仅无障碍）；不做多余动效 |
| 计费误触（连续点多个动作） | 指纹含动作（同段不同动作合法）+ 失败冷却 + `retryOnConnectionFailure(false)` + 去重窗口 |
| 新增测试类撑破门禁计数 | 阶段 1 同步 `AGENTS.md`（`DocsReferenceTest` 对拍） |
| APK 体积 | 纯 Kotlin 增量，无新资源；发版前看 dex 增量不看总大小 |

**回滚**：改动集中在 5 个文件（`AiAction.kt` 新增 + `Translation.kt` / `OpenAiTranslator.kt` / `Prefs.kt` / `JinnIme.kt` / `PinyinKeyboardView.kt`）。把 `supportsActions` 改回 `false` 即让长按失效、退回纯翻译行为（配置零迁移）。

---

## 十、待办检查清单（已全部完成 · 2026-10-09）

**阶段 1**
- [x] 新建 `AiAction.kt`（无 landing / 无 `of()`）
- [x] `Translation.kt` 加 `TranslationProviderId.supportsActions`
- [x] `OpenAiTranslator.kt` 加 `defaultPromptOf`
- [x] 新增 `AiActionTest.kt`（模板含 `{{text}}`、EXPANDABLE 不含 TRANSLATE、supportsActions 仅 OPENAI、指纹含 action）
- [x] 同步 `AGENTS.md` 计数；全量单测 + 编译装机

**阶段 2**
- [x] `Listener` 加 `onAiAction` / `supportsAiActions`
- [x] `requestTranslate` 收口（单击与动作共用闸门）
- [x] `startTranslate(action)` 默认参数
- [x] `Prefs.translationProvider(id, openAi)` 两参重载
- [x] IME 侧按动作注入 config（TRANSLATE 用自定义，其余用内置）
- [x] `translateRepeatKey` 末尾加 `action`（默认值）
- [x] 日志加动作名（正常 / 看门狗 / 取消）
- [x] 装机回归：单击翻译行为不变

**阶段 3**
- [x] `actionPanelExpanded` 字段
- [x] `buildFunctionButton` 加 `onLongClick`
- [x] 翻译键长按（在途 / 剪贴板 / 非 OpenAI 三种拦截 + 必须返回 true）
- [x] `renderActionPanel`（定义在 `buildFunctionButton` 之后；含 2dp 兜底）
- [x] `renderFunctionPanel` 展开分支
- [x] `resetActionPanel` + 五类接线（cancelTranslate / onUpdateSelection / refreshCandidateBar 兜底 / showXxxPanel / 视图重建天然复位）
- [x] `LABEL_TRANSLATING` 改「处理中」
- [x] 手测 10 条全过（2026-10-09 补测 DeepSeek 真实凭据）：1 / 2 / 5 / 6 / 7 / 9 / 10 已过；
      3 的「处理中」文案已截图确认（三字折两行，与旧「翻译中」同款）；**在途长按被拦**、**剪贴板面板
      打开时长按被吃**（注意面板打开时功能面板上移到 y≈1058）也已实测。
      另：9 个动作全部真实请求走通（含选区替换 `replace=true` 与追加两条落地路径）

**阶段 4**
- [x] 全量门禁修红
- [x] `功能总览.md`（顶格新增，不动面板清单）
- [x] `README.md`
- [x] `更新日志.md` + `项目记忆.md`
- [x] 提交 / 推送（仅 main）

---

## 实施回执（2026-10-09）

> 状态：已实施（2026-10-09）· Release 已装机验证 · 提交 `fc4f8de`

- 提交 `fc4f8de`「新增文本动作（长按翻译展开）」：10 文件 +460 / −38；GitHub 与 Gitee 的 `main` 均已推送。
- 全量门禁 **95 类 / 1307 例 / 0 失败**（`--rerun-tasks --no-build-cache`）；Release 签名包已装机 PACM00。
- 真机验证：长按展开 9 键（无截断）· 点「返回」收回 · 点「润色」日志 `action=polish` · 中文打字收回 ·
  英文直出上屏后收回（`onUpdateSelection` 路径）· 收起键盘再唤起已复位 · 阿里云下长按不展开、不误触发，
  单击仍走原流程。验证期间改过的设置（翻译总开关 / 服务方 / 键盘中英模式）已还原。
- 计划外改动（编译期暴露）：`PinyinKeyboardView.Listener` 与 `listener` 属性收窄为 `internal` ——
  接口方法参数含 `internal` 的 `AiAction`，public 接口会报 `exposes its internal parameter type`。
- 未真机覆盖的 3 条手测见 §十（都需在途态 / 真实凭据或剪贴板面板，代码分支已就位）。
