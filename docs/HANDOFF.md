# Jinn 安卓输入法项目交接文档

本文档用于项目迁移、平台切换以及交给其他 AI/Agent 接手开发。项目根目录为 `com.jinn.inputmethod`（2026-09-22 由 `CapsWriterIME` 改名），Android applicationId 为 `com.jinn.inputmethod`。

## 1. 项目目的

Jinn 是一款极简 Android 输入法（IME），目标是在 Android 设备上提供两类输入能力：

1. 语音听写：采集设备麦克风音频，通过局域网 WebSocket 上传到飞牛 NAS 上运行的 CapsWriter Offline 服务端，由服务端完成语音识别；本机不打包语音模型。
2. 本地键盘：提供 26 键拼音键盘、自然码双拼、英文直输、候选词、拼音补全和剪贴板历史等功能。

项目重点是低资源、局域网直连、输入法服务稳定性和剪贴板隐私保护。语音识别依赖外部 NAS 服务；拼音、候选、剪贴板和键盘 UI 在本机完成。

## 2. 当前状态

- 包名：`com.jinn.inputmethod`
- 项目名：`JinnVoiceIME`
- 模块：单模块 `:app`
- 当前主要分支：`perf/paging-pinyin-rematch`
- 最近交付提交：`941ca68 配置统一签名打包流程`
- 正式 Release：`v20260830`
- Release 资产：`jinn-release.apk`
- Release 签名：V1=false、V2=true、V3=true
- 许可证：GNU GPL v3.0
- `docs/` 是历史设计、调研和排障资料，按项目约定只读，不处理、不完善、不推送 GitHub。

## 3. 技术栈

| 层级 | 技术 |
|---|---|
| 应用语言 | Kotlin |
| Android 构建 | Android Gradle Plugin 8.5.2 |
| Kotlin 插件 | Kotlin 1.9.24 |
| Gradle | Wrapper 8.9；本机可使用本地 Gradle 8.10.2 |
| JDK | 17 |
| Android SDK | compileSdk 34、targetSdk 34、minSdk 26 |
| 网络 | OkHttp 4.12.0 WebSocket |
| Android 基础库 | androidx.core:core-ktx 1.13.1、androidx.activity:activity-ktx 1.9.0 |
| Root/权限增强 | Shizuku API 13.1.5（可选） |
| 本地数据库 | Android SQLiteOpenHelper |
| 加密 | Android Keystore + AES-256-GCM |
| JVM 测试 | JUnit 4.13.2、org.json |
| 服务端 | CapsWriter Offline，飞牛 NAS Docker，默认 WebSocket 端口 6016 |

项目不使用 Compose、Room、Retrofit 或本地 ASR 模型。UI 主要由 Android View、自定义 View 和 XML layout 构成。

## 4. 架构与数据流

```text
Android IME
  |
  +-- 语音模式
  |     麦克风 -> MicRecorder -> AsrClient(WebSocket) -> NAS CapsWriter Offline
  |                                                        |
  |                                                        +-> 累积识别文本
  |
  +-- 拼音模式
  |     PinyinKeyboardView -> PinyinEngine -> 候选词 -> InputConnection.commitText
  |
  +-- 剪贴板模式
        System Clipboard -> ClipboardController -> ClipboardStore -> ClipboardDb
                                                        |
                                                        +-> AES-256-GCM 密文 SQLite
```

### 4.1 输入法入口

`JinnIme` 继承 `InputMethodService`，是系统实际加载的输入法服务，负责：

- 语音键盘和 26 键拼音键盘的切换。
- 长按说话、短按连续录音、上滑取消、最长 3 分钟自动停止。
- 录音期间的音频焦点、网络恢复重连和连接状态显示。
- 将服务端返回的整段累积文本整体覆盖或提交到当前编辑框。
- 管理拼音键盘、剪贴板面板、待粘贴文本和 Activity 广播回传。

### 4.2 语音协议

`Protocol.kt` 和 `AsrClient.kt` 必须与服务端 `core/protocol.py` 保持字段兼容，不要随意改字段名。

- 地址格式：`ws://<host>:6016`。
- WebSocket 子协议：`binary`。
- 音频：16 kHz、单声道、PCM 转 float32 little-endian，再 Base64 编码。
- 一次任务：多个 `is_final=false` 音频包，最后一个 `data=""` 且 `is_final=true` 的收尾包。
- 任务由 `task_id` 关联；取消任务同样发送收尾包，但客户端清空接受任务，丢弃过期结果。
- 服务端返回的是从任务开始累积的完整文本，客户端禁止自行重复拼接。
- WebSocket 回调运行在 OkHttp IO 线程，接收方必须切换到主线程更新 UI。

### 4.3 拼音引擎

`PinyinEngine` 在后台加载 `app/src/main/assets/` 中的三份词库：

- `pinyin_phrases.txt`：拼音串到短语，按词频排序，约 105 万键。
- `pinyin_chars.txt`：拼音音节到单字候选。
- `pinyin_syllables.txt`：合法音节集合，用于分词、前缀补全和双拼校验。

支持全拼、自然码双拼和不完整拼音补全。候选查询优先返回完整词语，再按音节数递减补充短语和单字。词库加载必须保持后台执行，避免阻塞输入法主线程。

### 4.4 剪贴板安全模型

- `ClipboardController` 监听 Android System Clipboard，并把外部复制内容异步保存到本输入法私有数据库。
- `ClipboardDb` 使用 `content_hash` 唯一索引和原子 upsert 去重；重复内容重新置顶，但不覆盖用户的收藏/隐私标记。
- 正文使用 Android Keystore 生成的 AES-256-GCM 加密，数据库只保存密文和必要元数据。
- 隐私标记只能由用户主动设置，绝不根据内容自动判断隐私。
- Jinn 不提供 History Provider、权限 API 或第三方查询接口；第三方应用只能按 Android 系统规则读取当前 System Clipboard。
- Jinn 不拦截、篡改或周期性清空 System Clipboard。
- 剪贴板 Activity 通过包内广播把点击记录回传给 `JinnIme`，由当前 `InputConnection.commitText` 完成粘贴。
- 隐私页面启用 `FLAG_SECURE`；隐私内容默认隐藏，点击后显示，再次操作才粘贴。

## 5. 目录结构

```text
com.jinn.inputmethod/
├── app/
│   ├── build.gradle.kts                 # Android 模块配置、依赖、Release 签名开关
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml       # IME、保活服务、无障碍、广播、权限
│       │   ├── assets/                   # 拼音词库
│       │   ├── java/com/jinn/inputmethod/
│       │   │   ├── JinnIme.kt            # InputMethodService 主入口
│       │   │   ├── MicRecorder.kt        # 16 kHz 音频采集和本地 VAD
│       │   │   ├── AsrClient.kt          # OkHttp WebSocket 连接和任务生命周期
│       │   │   ├── Protocol.kt           # 服务端协议及 JSON 序列化/解析
│       │   │   ├── PinyinEngine.kt       # 词库加载、分词、候选、双拼补全
│       │   │   ├── PinyinKeyboardView.kt # 26 键键盘、候选栏、功能面板
│       │   │   ├── PinyinKey.kt          # 单个拼音键绘制
│       │   │   ├── MicButton.kt          # 麦克风按钮绘制
│       │   │   ├── ClipboardController.kt # 系统剪贴板监听和异步入库
│       │   │   ├── ClipboardDb.kt        # SQLite 历史库、去重和搜索
│       │   │   ├── ClipboardCrypto.kt    # Android Keystore AES-GCM
│       │   │   ├── ClipboardClassifier.kt # URL/NUMBER/OTHER 分类
│       │   │   ├── ClipboardPrefs.kt    # 剪贴板配置
│       │   │   ├── ClipboardPanelView.kt # 输入法内嵌剪贴板面板
│       │   │   ├── SearchPanelView.kt    # 剪贴板搜索面板
│       │   │   ├── ClipboardHistoryActivity.kt # 独立剪贴板历史页
│       │   │   ├── TextSelection.kt      # Anchor/Focus 文字拖选纯逻辑
│       │   │   ├── Prefs.kt              # SharedPreferences 配置
│       │   │   ├── SettingsActivity.kt  # 设置页和授权入口
│       │   │   ├── KeepAliveService.kt  # 前台保活服务
│       │   │   ├── JinnAccessibilityService.kt # 无障碍互保
│       │   │   ├── BootReceiver.kt       # 开机/更新广播
│       │   │   ├── RootShizuku.kt        # Root/Shizuku 白名单增强
│       │   │   ├── ClipboardFirewall.kt  # Root 数据目录安全审计
│       │   │   ├── Diagnostics.kt        # 文件日志、崩溃捕获、logcat 快照
│       │   │   └── BackgroundIo.kt       # 后台 IO 调度工具
│       │   └── res/                      # XML layout、drawable、theme、IME 配置
│       └── test/java/com/jinn/inputmethod/
│           ├── ProtocolTest.kt
│           ├── PinyinEngineTest.kt
│           ├── PinyinCompletionTest.kt
│           ├── ShuangpinTest.kt
│           ├── TextSelectionTest.kt
│           ├── ClipboardClassifierTest.kt
│           └── ClipboardDedupeTest.kt
├── tools/dict_builder/                  # Rime/THUOCL 词库构建工具
├── CapsWriter-Offline-master/           # 本地附带的服务端源码副本，非 Android 模块
├── docs/                                 # 历史资料，项目约定只读
├── tools/                                # 词库和辅助脚本
├── gradle/wrapper/                       # Gradle Wrapper 8.9
├── build_apk.py                          # 外部统一密钥的一键 Release 打包脚本
├── build.gradle.kts                      # AGP/Kotlin 版本
├── settings.gradle.kts                   # 根项目名和模块声明
├── gradle.properties                     # Gradle 配置
├── gradlew / gradlew.bat                 # Gradle Wrapper 入口
├── README.md                             # 面向用户的中英双语说明
├── 工程约定.md                             # 当前项目 Agent 约束和安全边界
├── LICENSE                               # GPL-3.0
└── HANDOFF.md                            # 本交接文档
```

## 6. 核心功能清单

### 6.1 语音输入

- 长按麦克风：按住录音，松手收尾；录音时向上滑并松手取消。
- 短按麦克风：进入连续录音，再次点击结束；3 分钟自动停止。
- 本地静音 VAD：连续静音触发收尾，减少无效上传。
- 连接断开时指数退避重连；网络切换时主动重连。
- 音频焦点被来电或其他应用抢占时停止录音，不提交结果。

### 6.2 拼音键盘

- 26 键 QWERTY 布局。
- 全拼、自然码双拼、英文三种模式。
- 词库约束的拼音切分，避免错误贪婪切分。
- 不完整拼音和空格分隔拼音补全。
- 候选栏横向滚动、智能预测和候选直接上屏。
- 删除键重复删除；双击加长按可清空输入。
- 方向控制、剪贴板、方案切换、收起键盘等功能面板。

### 6.3 剪贴板

- 自动监听外部复制，后台 AES-256-GCM 加密入库。
- URL、数字、普通文本分类；隐私和收藏是独立用户标签。
- 按内容哈希原子去重，容量超限删除最旧非收藏记录。
- 分类筛选、实时搜索、动态连续序号、长按收藏/删除。
- 点击记录通过广播回传 IME 粘贴；无效连接时暂存并在输入法重新启动时提交。
- 历史页禁止截图，隐私内容默认隐藏。

### 6.4 保活与诊断

- 前台常驻服务、无障碍互保、开机/更新后拉起。
- 可选 Root/Shizuku 白名单增强。
- 诊断日志写入设备共享目录或应用专属目录，按天滚动并保留 7 天。
- 崩溃时记录堆栈并保存 logcat 快照。

## 7. 配置与运行

### 7.1 开发环境

- Windows、JDK 17、Android SDK 34。
- 项目本机 `local.properties` 指向 `(Android SDK)`，该文件不入库。
- 必须在 Android Studio 或命令行中使用 JDK 17，不建议使用 JDK 21 代替。

### 7.2 编译测试

```powershell
# Debug APK
& .\gradlew.bat assembleDebug

# JVM 单元测试
& "$env:LOCALAPPDATA\Temp\opencode\gradle-8.10.2\bin\gradle.bat" testDebugUnitTest

# 一键生成正式 APK（依赖外部签名目录）
python build_apk.py
python build_apk.py --clean
```

产物位置：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release 中间产物：`app/build/outputs/apk/release/app-release.apk`
- 一键脚本最终复制：项目根目录 `jinn-release.apk`

### 7.3 Release 签名

仓库不包含正式密钥密码。当前一键脚本默认从以下外部位置读取：

```text
E:\<keystore-dir>\com.jinn.inputmethod\release.jks
E:\<keystore-dir>\JinnPassword.md
```

也可以通过 `JINN_KEYSTORE_ROOT` 覆盖根目录。密码只注入当前 Python/Gradle/apksigner 进程环境，不应打印、写入日志、提交 Git 或放入交接文档。

`build_apk.py` 会移除输入 APK 的 `META-INF/`，用 `apksigner` 重新生成 V2/V3 签名并校验。当前正式发布策略明确禁用 V1。

### 7.4 安装与启用

```powershell
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
adb shell ime set com.jinn.inputmethod/.JinnIme
adb shell ime list -s
```

首次使用需在设置页完成：

1. 授予麦克风权限。
2. 在系统输入法设置中启用 Jinn。
3. 选择 Jinn 为当前输入法。
4. 填写 NAS 地址和端口，默认端口为 `6016`。
5. 确保 NAS CapsWriter Offline WebSocket 服务可从手机局域网访问。
6. 如需保活，按需开启前台服务、无障碍、电池优化豁免和 Root/Shizuku 增强。

## 8. 诊断与排障

日志优先查看：

```powershell
adb shell cat /storage/emulated/0/JinnIme/logs/jinn-*.log
adb logcat -s JinnIme AsrClient MicRecorder ClipboardController ClipboardDb Diagnostics
```

如果共享存储不可写，日志会退回到：

```text
/storage/emulated/0/Android/data/com.jinn.inputmethod/files/logs/
```

常见排查顺序：

1. `adb shell ime list -s` 确认服务已注册，`ime set` 确认当前输入法正确。
2. 设置页测试 NAS 地址和端口，确认手机与 NAS 在同一局域网。
3. 查看 `AsrClient` 的 `CONNECTING/ONLINE/OFFLINE` 状态和重连记录。
4. 查看 `MicRecorder` 权限、AudioRecord 初始化和 VAD 日志。
5. 拼音首次使用等待后台词库加载完成，关注“词库加载完成”日志。
6. 剪贴板问题检查 `ClipboardController` 保存日志和 `ClipboardDb` 去重/容量日志，不要通过清空 System Clipboard 规避问题。
7. 保活问题必须使用真机验证，厂商后台限制和 KernelSU 行为无法由 JVM 测试覆盖。

## 9. 开发约束

- 不修改 CapsWriter 服务端协议字段名；服务端 `from_dict` 对字段严格校验。
- 配置统一通过 `Prefs`、`ClipboardPrefs` 管理，不散落魔法值。
- Android 回调线程、OkHttp IO 线程、采集线程和主线程边界要在代码中明确。
- 错误路径使用 `runCatching` 并记录日志，禁止静默吞异常。
- 输入法上屏使用 `InputConnection.commitText`；只有真正写入 System Clipboard 的粘贴路径才调用 `onOwnCommit()`。
- 不要把语音/打字上屏误标记为自身剪贴板写入，否则会误跳过用户真实复制事件。
- 修改剪贴板数据模型时必须考虑数据库升级、唯一哈希索引、收藏/隐私标记保留和加密格式兼容。
- `docs/` 只读；不删除、不重排、不完善、不提交其新内容。
- 不提交 `*.apk`、`*.jks`、`keystore.properties`、`local.properties`、诊断截图、设备数据库或密码文件。
- 提交信息遵循中文短语和“动词 + 对象”风格。

## 10. 测试覆盖

当前 JVM 单元测试覆盖：

- `ProtocolTest`：音频包 JSON 和识别结果解析。
- `PinyinEngineTest`：词库加载、候选和切分。
- `PinyinCompletionTest`：不完整拼音补全。
- `ShuangpinTest`：自然码双拼映射。
- `TextSelectionTest`：Anchor/Focus 文字拖选逻辑。
- `ClipboardClassifierTest`：URL/数字/普通文本分类。
- `ClipboardDedupeTest`：剪贴板去重逻辑。

目前没有完整的 Android UI 自动化测试。涉及输入法服务、权限、前台保活、无障碍或真实剪贴板行为的改动，必须补充真机验证记录。

## 11. 交接后的第一步建议

1. 先阅读本文件、`工程约定.md`、`README.md` 和 `app/src/main/AndroidManifest.xml`。
2. 运行 `git status --short`，保留已有用户修改，不要执行 `reset --hard` 或全量清理。
3. 执行 `testDebugUnitTest` 和 `assembleDebug`，确认本机 JDK/SDK/Gradle 环境。
4. 需要语音功能时，先确认 NAS 服务端协议和 WebSocket 可达性，再调试 Android 端。
5. 需要发布时，确认外部签名密钥可用，使用 `build_apk.py`，校验 V2/V3 后再操作 GitHub Release。
