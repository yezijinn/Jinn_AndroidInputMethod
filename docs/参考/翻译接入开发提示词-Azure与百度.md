
## 一、目标

为当前 Jinn 安卓输入法增加「用户自带 API Key 的在线翻译功能」。

用户输入一句话后，在输入法现有候选栏/功能区域增加「翻译」入口：

```text
用户输入原文
    ↓
点击「翻译」
    ↓
调用用户自己配置的翻译服务
    ↓
自动识别原文语言
    ↓
翻译成用户设置的目标语言
    ↓
将译文追加到当前输入框
```

必须支持两个 Provider：

1. Microsoft Azure Translator
2. 百度翻译开放平台

这是 BYOK（Bring Your Own Key）模式：

- 不提供作者自己的 API Key
- 不内置任何共享 Key
- 不让作者承担 API 费用
- 用户自己申请并填写凭据
- 用户可以选择使用 Azure 或百度
- 未配置 Provider 时，翻译功能应明确提示用户先配置

注意：

**Azure / 百度的免费额度不是无限免费。这里的“免费”指用户自行注册后使用各平台提供的免费额度/免费层，而不是应用保证无限免费。不要在代码或 UI 中写“永久免费”“无限免费”等错误承诺。**

---

# 二、最重要的开发原则

## 1. 必须先阅读当前仓库，禁止按照旧记忆设计

你必须以当前 `main` 分支代码为唯一事实来源。

至少先完整检查：

```text
app/build.gradle.kts

app/src/main/AndroidManifest.xml

app/src/main/java/com/jinn/inputmethod/JinnIme.kt
app/src/main/java/com/jinn/inputmethod/Prefs.kt
app/src/main/java/com/jinn/inputmethod/SettingsActivity.kt
app/src/main/java/com/jinn/inputmethod/AsrClient.kt
app/src/main/java/com/jinn/inputmethod/BackgroundIo.kt

app/src/main/java/com/jinn/inputmethod/ConfigCrypto.kt
app/src/main/java/com/jinn/inputmethod/ConfigBackup.kt
app/src/main/java/com/jinn/inputmethod/ConfigBackupManager.kt

app/src/main/java/com/jinn/inputmethod/CandidateRows.kt
app/src/main/java/com/jinn/inputmethod/PinyinKeyboardView.kt

app/src/main/res/xml/network_security_config.xml
```

同时搜索整个项目：

```text
Translation
translate
翻译
getTextBeforeCursor
commitText
InputConnection
refreshCandidateBar
CandidateRows
Prefs
ConfigCrypto
ConfigBackup
AsrClient
OkHttpClient
```

确认实际调用关系以后再开始修改。

**不要假设项目存在 CandidateBar、TranslationSettings、TranslationManager 等类。**

如果不存在，就根据当前项目真实架构设计。

---

# 三、必须复用当前项目已有架构

当前项目已经存在成熟的配置、网络和备份体系。

必须遵守：

### 配置

优先使用：

```text
Prefs.kt
```

不要平行创建一个独立的：

```text
TranslationSettings
TranslationPrefs
TranslationConfig
```

除非你检查完 `Prefs.kt` 后确认现有配置体系确实无法合理承载翻译配置。

---

### 配置加密 / 敏感信息

项目已有：

```text
ConfigCrypto.kt
ConfigBackup.kt
ConfigBackupManager.kt
```

因此 Azure Key、Azure Region、百度 AppID、百度 SecretKey 等配置的存储方式必须先研究现有配置体系，再决定具体实现。

尤其注意：

- 不要简单复制一套新的 Keystore/加密实现
- 不要自行发明第二套配置备份格式
- 不要破坏现有配置导入/导出兼容性
- 不要让 SecretKey 出现在日志
- 不要让 API Key 出现在异常信息
- 不要把用户凭据硬编码到源码
- 不要把凭据写入普通日志
- 不要因为增加翻译功能而破坏现有备份功能

如果当前 `Prefs` 会被 `ConfigBackup` 自动备份，则必须明确判断：

**翻译凭据是否应该进入现有备份包，以及现有备份机制是否已经提供足够保护。**

不要自行猜测。

---

# 四、网络层

当前项目已经使用：

```text
OkHttp 4.12.0
```

因此：

**禁止新增 Retrofit、Ktor、Volley、Apache HTTP、Azure Android SDK、百度 Android SDK 等网络依赖。**

直接使用项目已有 OkHttp。

同时研究：

```text
AsrClient.kt
```

复用当前项目已经验证过的：

- Coroutine / 后台调用方式
- OkHttp 使用方式
- timeout
- 异常处理
- 网络错误处理
- 生命周期处理
- stale task / 过期请求处理方式

但是：

**不要把翻译逻辑塞进 AsrClient。**

翻译应该是独立职责。

`BackgroundIo` 当前主要用于剪贴板 IO，也不要未经分析直接把它改成“全局网络线程池”。

---

# 五、建议的翻译抽象

如果检查当前代码后没有更合适的现有抽象，可以建立类似：

```kotlin
internal interface TranslationProvider {
    suspend fun translate(
        text: String,
        targetLanguage: TranslationLanguage,
    ): TranslationResult
}
```

Provider：

```text
AzureTranslatorProvider
BaiduTranslatorProvider
```

统一管理：

```text
TranslationManager
```

但以上类名只是建议。

**最终必须根据当前项目实际架构决定。**

不要为了“符合这份提示词”机械创建这些类。

---

# 六、Provider 设计

## Azure Translator

使用 Microsoft Translator 官方 REST API。

不要引入 Azure SDK。

使用 OkHttp 直接发送 HTTPS 请求。

用户配置至少需要：

```text
Azure Translator API Key
Azure Region（如果当前 Azure 资源类型要求）
```

请求必须：

- HTTPS
- 正确设置认证 Header
- 正确设置 Content-Type
- 正确处理 JSON
- 正确处理 HTTP 非 2xx
- 正确处理 JSON 错误
- 正确处理空结果
- 正确处理网络超时

源语言：

**使用 Azure Translator 的自动检测能力，不要求用户手动填写源语言。**

目标语言由应用设置决定。

---

## 百度翻译

使用百度翻译开放平台官方 REST API。

不要引入百度 Android SDK。

用户配置：

```text
百度 AppID
百度 SecretKey
```

按照百度当前官方接口要求生成签名。

典型情况下需要：

```text
appid
q
from
to
salt
sign
```

签名必须严格按照当前官方 API 规则实现。

注意：

- UTF-8
- MD5
- URL encoding
- 中文文本
- 特殊字符
- 空字符串
- 多行文本

都必须正确处理。

同样使用自动检测源语言。

---

# 七、语言系统

目标语言至少支持：

```text
中文
English
日本語
한국어
```

可以根据当前设置 UI 的实际设计增加更多语言。

不要把 Azure 和百度的语言代码散落在 UI 中。

例如：

```text
TranslationLanguage
```

负责表达应用层语言。

然后 Provider 自己完成：

```text
TranslationLanguage
        ↓
Azure language code

TranslationLanguage
        ↓
Baidu language code
```

这样以后增加 Google、DeepL、其他 Provider 时不会污染 UI。

---

# 八、最重要：准确获取“用户刚输入的句子”

不能简单写：

```kotlin
getTextBeforeCursor(1000, 0)
```

然后把结果全部翻译。

必须先阅读当前：

```text
JinnIme.kt
```

理解当前项目：

- composing 状态
- candidate 状态
- 已上屏文字
- InputConnection
- commitText
- candidate 点击
- 回车
- 空格
- 当前输入框状态

然后确定“用户刚打完的句子”到底应该从哪里获取。

翻译按钮必须针对当前项目真实输入状态工作。

例如用户已经输入：

```text
今日はいい天気ですね。
```

点击翻译后应该得到类似：

```text
今日はいい天気ですね。
It's a beautiful day today.
```

而不是：

```text
It's a beautiful day today.
```

---

# 九、追加译文，而不是替换原文

核心行为：

```text
原文
+
换行
+
译文
```

原文必须保留。

例如：

```text
你好，今天怎么样？
How are you today?
```

具体换行/空格策略根据当前输入框和项目现有 commit 行为决定。

必须通过当前项目正确的：

```text
InputConnection
commitText
```

路径提交。

不要直接修改宿主输入框。

---

# 十、避免翻译候选污染拼音输入状态

这是 IME 特有问题。

点击翻译时必须确认：

- 当前 composing 是否为空
- 是否存在尚未上屏的拼音
- 当前候选是否已经提交
- 翻译操作是否应该先提交当前候选
- 翻译完成后是否需要恢复/清理 composing 状态

不要假设这些状态不存在。

如果当前输入状态不适合立即翻译：

1. 按项目现有正确流程完成必要的提交
2. 再获取最终原文
3. 调用翻译
4. 追加译文

不能因为翻译功能破坏现有拼音输入行为。

---

# 十一、翻译按钮的位置

必须检查：

```text
CandidateRows.kt
PinyinKeyboardView.kt
JinnIme.kt
```

找到当前功能按钮/候选栏的真实构建方式。

然后在**现有 UI 架构内**增加：

```text
翻译
```

不要为了翻译重新创建一个候选栏。

不要新增第二套按钮系统。

保持：

- 当前 UI 尺寸
- 当前皮肤
- 当前透明度
- 当前字体
- 当前按钮风格
- 当前点击反馈
- 当前候选栏布局逻辑

一致。

如果当前功能区存在动态按钮/状态切换机制，翻译按钮必须接入该机制。

---

# 十二、翻译设置

必须集成到当前：

```text
SettingsActivity.kt
```

不能创建独立的 TranslationActivity，除非检查现有设置结构后确实有必要。

设置至少包含：

```text
翻译服务
  ○ Azure Translator
  ○ 百度翻译

Azure
  API Key
  Region（如果需要）

百度
  AppID
  SecretKey

目标语言
  中文
  English
  日本語
  한국어
```

UI 文案使用当前项目既有语言/资源体系。

不要把大量硬编码字符串随意塞进 Kotlin。

---

# 十三、凭据输入安全

SecretKey / API Key 输入框必须：

- 默认密码遮罩
- 不出现在日志
- 不出现在异常
- 不出现在 Debug 输出
- 不出现在 Diagnostics
- 不出现在测试日志
- 不显示在普通设置摘要中

例如设置页面不要显示：

```text
sk-xxxxxxxxxxxx
```

可以显示：

```text
已配置
```

或者：

```text
未配置
```

---

# 十四、翻译按钮状态

翻译是异步网络请求。

点击以后必须避免：

```text
连续点击
↓
同时发出 5 个翻译请求
↓
5 个译文全部追加
```

至少做到：

```text
点击翻译
↓
按钮进入 loading / disabled 状态
↓
请求完成
↓
恢复按钮
```

如果当前 UI 架构不适合修改按钮状态，则采用项目已有的状态刷新方式。

同时必须考虑：

- IME 被销毁
- 输入框切换
- 用户在翻译过程中继续输入
- 用户连续点击
- 请求返回顺序变化

特别是：

**旧请求不能把译文追加到用户已经切换到的新输入内容上。**

可以采用 requestId / generation / 输入快照校验等方式。

---

# 十五、失败行为

翻译失败时：

**绝对不能破坏原文。**

例如：

```text
原文
```

翻译失败后仍然应该是：

```text
原文
```

不能出现：

```text
原文

null
```

也不能出现：

```text
原文

TranslationResult(...)
```

也不能清空原文。

错误应该通过当前项目已有 UI / Toast / 状态提示机制反馈。

错误信息可以区分：

```text
未配置翻译服务
网络错误
请求超时
认证失败
额度不足
API 参数错误
服务端错误
返回内容为空
```

但不要把服务端原始 JSON 直接展示给用户。

---

# 十六、网络安全

检查：

```text
app/src/main/res/xml/network_security_config.xml
```

当前项目存在明确的明文网络策略。

翻译 API：

**必须 HTTPS。**

不要为了翻译修改成：

```xml
cleartextTrafficPermitted="true"
```

也不要给 Azure / 百度增加 HTTP 地址。

如果当前 network security config 对相关 HTTPS 域名存在必要限制，再做最小修改。

不要扩大明文白名单。

---

# 十七、缓存

可以增加轻量内存缓存：

```text
(text + targetLanguage + provider)
        ↓
translatedText
```

但不是必须。

如果实现缓存：

- 不要持久化用户原文
- 不要把翻译历史写入剪贴板
- 不要把翻译文本写入日志
- 控制缓存大小
- 使用 LRU 或简单 bounded cache
- Provider / targetLanguage 必须作为 key 的一部分

如果当前项目没有适合的缓存基础设施，可以先不做持久化缓存。

---

# 十八、测试要求

不能只要求“能编译”。

至少增加 JVM 单元测试。

重点测试：

## Azure

```text
语言代码映射
请求 JSON
请求 Header
响应 JSON 解析
空响应
HTTP 401
HTTP 403
HTTP 429
HTTP 500
非法 JSON
```

## 百度

```text
语言代码映射
salt
sign
MD5
UTF-8
中文
特殊字符
多行文本
响应 JSON
错误 JSON
```

## Manager

```text
Provider 选择
未配置
目标语言
异常传递
```

## 输入行为

测试可以在纯逻辑层验证：

```text
原文 + 换行 + 译文
```

并验证：

```text
空原文
空译文
翻译失败
重复请求
旧请求返回
```

如果某些 Android UI 行为无法做 JVM 测试，则至少把核心逻辑拆成可测试纯函数。

---

# 十九、依赖限制

原则：

**尽可能零新增依赖。**

当前已经有：

```text
OkHttp 4.12.0
Kotlin Coroutines
AndroidX
org.json
```

优先直接使用。

不要加入：

```text
Azure SDK
Baidu SDK
Retrofit
Ktor
Gson
Moshi
大型 JSON SDK
翻译模型
本地 LLM
本地 ASR
```

除非检查当前项目后发现现有依赖完全无法实现目标，并且有明确必要性。

---

# 二十、不要修改无关功能

这是一个成熟项目。

禁止借机重构：

```text
JinnIme.kt
SettingsActivity.kt
PinyinKeyboardView.kt
Prefs.kt
AsrClient.kt
```

中的无关代码。

只做完成翻译功能所必要的最小修改。

特别不要：

- 改键盘布局
- 改拼音算法
- 改 ASR
- 改剪贴板逻辑
- 改主题系统
- 改配置备份格式
- 改网络基础设施
- 升级 Gradle
- 升级 Kotlin
- 升级 AGP
- 升级 OkHttp

除非编译/功能验证明确证明必须修改。

---

# 二十一、开发顺序

严格按照下面顺序执行：

### 第 1 步：重新扫描项目

先阅读并确认实际代码结构。

输出给自己一个简短结构结论：

```text
当前输入状态在哪里
翻译按钮应该接在哪里
配置保存在哪里
敏感配置如何保存
网络请求应该复用什么
设置页面应该接在哪里
测试应该放在哪里
```

然后再修改。

---

### 第 2 步：建立翻译领域模型

根据当前项目实际情况创建最小必要抽象：

```text
Language
Provider
Result
Config
Manager
```

不要过度设计。

---

### 第 3 步：实现 Azure Provider

完成：

```text
配置
请求
自动识别
目标语言
响应解析
错误处理
```

---

### 第 4 步：实现百度 Provider

完成：

```text
配置
签名
请求
自动识别
目标语言
响应解析
错误处理
```

---

### 第 5 步：接入当前设置页面

让用户能够：

```text
选择 Provider
填写 Key
填写 Region / AppID / SecretKey
选择目标语言
保存
```

---

### 第 6 步：接入候选栏

在当前项目真实功能栏增加：

```text
翻译
```

点击以后：

```text
获取当前句子
→ 请求翻译
→ 校验请求仍然有效
→ 追加译文
```

---

### 第 7 步：增加测试

运行：

```bash
./gradlew test
```

Windows 环境如果需要：

```powershell
.\gradlew.bat test
```

然后执行：

```bash
./gradlew assembleDebug
```

或 Windows 对应命令。

---

# 二十二、最终验收标准

必须全部满足：

- [ ] 当前 `main` 代码结构已实际检查
- [ ] 没有按照旧项目架构臆造
- [ ] Azure Translator 可用
- [ ] 百度翻译可用
- [ ] 用户自己填写 API 凭据
- [ ] 没有作者共享 API Key
- [ ] 自动检测源语言
- [ ] 用户可以选择目标语言
- [ ] 翻译按钮位于当前已有 UI 架构
- [ ] 翻译不会替换原文
- [ ] 翻译成功后追加译文
- [ ] 网络请求不阻塞 IME 主线程
- [ ] 连续点击不会产生重复追加
- [ ] 旧请求不会污染新输入
- [ ] 翻译失败不会破坏原文
- [ ] Key / Secret 不进入日志
- [ ] 不新增大型 SDK
- [ ] 不新增第二套配置系统
- [ ] 不破坏现有 ConfigBackup
- [ ] 不破坏现有 ASR
- [ ] 不破坏现有剪贴板
- [ ] 单元测试通过
- [ ] Debug APK 编译通过

---

# 二十三、重要：不要擅自提交 Git

完成开发和测试后：

1. 汇总修改文件
2. 汇总核心实现
3. 汇总测试结果
4. 汇总仍存在的问题

**不要自行 `git commit`、`git push`，除非我明确要求。**

最终只向我报告：

```text
实现完成：

新增：
...

修改：
...

Azure：
...

百度：
...

设置：
...

翻译流程：
...

测试：
...

构建：
...

剩余问题：
...
```

整个实现过程中，以当前 GitHub 仓库代码为准，而不是以本提示词中的类名、文件结构或旧记忆为准。

如果实际代码与本提示词存在冲突：

**优先当前仓库实际代码，并采用最小侵入方式实现需求。**