---
schema: agents-conventions/1
doc: 项目约定（精灵输入法 · Android IME）
role: conventions
audience: maintainer
updated: 2026-12-16
read_when: 开工前（先读 .wwlia-handoff 里时间戳最大的交接包，再读本文件「硬约束」）
numbers: 测试 **145 类 / 2228 例**（复算 2026-12-17，真值以源码 `@Test` 数为准；TapSoundTest 共 39 例）；简繁词级表 **9,139 条**、反查覆盖度 **1,843**（复算 2026-10-01）
guards: ReviewFixClipboardTest（收藏淘汰按文本与图片两本账 / 图片预算只淘汰最旧图片 / 条数额度仍最旧优先）、ReviewFixImeCoreTest（敏感框复制打系统标记 / 剪贴板图片落回当前输入框）、ReviewFixKeyboardTest（双拼消费按全拼字符反推键数 / 数字行滑出不越界）、ReviewFixLedgerTest（旧明文留原位移交迁移 / 自造词表写盘用 REPLACE_EXISTING / 首行标识补回）、ReviewFixVoiceTest（讯飞 rg 闭区间 / WebSocket 对端关闭 / 批量取消不丢结果）、ClipboardLossGuardTest（不得连收藏清空 / 清空只删非收藏 / 不可读空态不可点 / 刷新起点复位 / 历史页总数先于扫描 / 无文件图片行只记录不删 / 库重建留痕 / 探针只数文本行 / 文案不承诺后续行为 / 条数额度只按非收藏 / 图片同口径 / 收藏软上限先于字节裁剪 / 重建表逐列兜 NULL / 视图重建复位载入态 / 点击防重入 finally 复位 / 重算解密在事务外、裁剪失败文案不得承诺自动重试且提示不随页面消失）、ClipboardKeyPolicyTest（建钥判据真值表 / 建钥前探测库内密文 / 探测必须在监视器之外 / 解密路径禁建钥 / 探针装在库唯一构造点 / 重算失败计数上报）、DocsReferenceTest（文档计数 / 提到的测试类 / 冷启动节 / 台账计数 / 块与索引行的编号唯一 / 分册页眉块数 / 需拍板条目必须列入待办视图 / 附录 A 去向表（形态·与在册不矛盾）/ 用户可见计数（皮肤·动作·上限·容量·页面数）/ 字表与资产条数 / 可选词库包条数 / README 体积声明 / front-matter 字段）、SimpTradWordBackTest（简繁数字）、BuildToolGatesTest（工具链纪律）、BackupRulesTest（备份/迁移排除：索引缓存 · 台账中间件 · 词库中间件 · 日志目录；反向：`dicts/` 不得被顺手排除）、PowerResidencyTest（省电链路：禁系统级唤醒入口 / 收尾撤自我续排定时器 / 兜底装载前台闸门 / 缩略图缓存的进程级让位入口 / onLowMemory 释放空闲识别连接）、ClipboardImageTest（剪贴板图片：哈希 / 预算分离 / 孤儿 GC / 源码形态 / 低内存释放空闲识别连接）、ClipboardDbMigrationTest（库重建表：列清单交集 / 旧表缺列不照搬 / 分支接线）、PunctOutputPageTest（底栏标点输出页接线 / 入口按钮 / 旧页无残留 / 清单注册）、CandidateSyllablePriorityTest（候选按输入音节数分组，用户词频只在组内重排）、SelectionLedgerTest（选择台账：行格式 / 残缺行 / 同词同音合并 / 挂点）、FavoriteSymbolsTest（预置态 / 原始条目数按未过滤计数 / 导入忽略数含被滤符号）、UserPhrasesTest（自造词组：往返 / 开关 / 闸门 / 查询前注入 / 同键上限 / 简繁归一 / 密钥恢复自愈）、PlainExportTest（明文导出：产物纯文本 / 与加密包内层同源 / 文件名只差外壳后缀 / 确认词逐字）、UserDictCryptoTest（台账逐行加密 / 明文迁移 / 缺头台账只补首行 / 密钥件缺失 fail-closed / 词频整份加密 / 导出加密包往返 / 密码规则复用 / 密码不留 String 副本 / 导入流守卫）、CharPrefixCapTest（前缀联想收集端上限：截断不改变结果 / 全集远超上限 / 去重不占名额）、FloatingKeyboardTest（悬浮键盘：绑定白名单 / 几何夹取 / 竖横各一套 / 关闭态不改行为 / 四角拉伸 / 新旧几何格式）、SentenceComposerTest（词图整句：与独立参考实现逐例对拍 / 多字标记沿路径累计 / 平局取起点更靠后 / 音节判定记忆化）、PinyinKeyTest（键面绘制：无障碍朗读含绘制同源提示 / 提示拆行边界 / 双拼提示合计 ≤2 行 / 布局后按真实键宽补算字号 / 每个视觉属性 setter 必须重绘）、ClipboardRestoreBatchTest（备份导入批量写入：按块事务 / 加密在锁外 / 备忘批末一次 / 分账不变式）、ClipboardImportBatchTest（文件导入块事务：攒块边界 / 中止尾巴照写 / 分账不漏 / 与单条入口同一实现）、VoiceSettingsPageTest（语音转为文字页：服务商目录链接与分类自洽 / 主页无语音控件只剩入口 / 新页控件齐全 / 清单注册与跳转 / 新文案不进 strings.xml 且链接失败有兜底 / 目录按分类折叠且默认只展开国内云 / 折叠状态随重建保持 / 脏状态与未保存退出确认 / 保存防连点 / 识别后端切换与凭据必填 / 凭据页防截屏 / 凭据可切换显示 / 总开关标题逐字与语音测试卡接线 / 凭据掩码不被写回且聚焦才揭示真值且不被密码转换盖掉 / 凭据解不开要在页面上如实说清）、LocalCredentialCipherTest（凭据软件密钥兜底：往返 / 同一密钥件可反复解密 / v2 前缀识别 / 缺密钥件与篡改都不重建 / 损坏密钥件自愈重建 / 读路径不删密钥件 / 密钥件四态含暂时读不出）、CredentialMaskTest（掩码：前三位 + 固定八点不泄露长度 / 掩码形态识别不误伤真值）、VoiceSelfTestTest（语音测试：结论三态 / 总开关关闭时注明 / 前置校验点名缺件与地址非法 / 链路中途结束点名原因 / 整体超时兜底 / 定稿后迟到回调不改写结论 / 麦克风失败保留真因）、OpenAiAsrClientTest（OpenAI 兼容转写客户端：WAV 头逐字段 / multipart 字段与文件名 / 地址策略四类 / 响应解析 / 错误分支带状态码 / 工厂分发 / Key 掩码不写回）、TencentAsrClientTest（腾讯云一句话识别：TC3 签名固定输入可复算 / UTC 日期不随本地时区漂移 / DataLen 为原始字节数 / 请求头动作与版本 / 回包 Error 原样带出 / 前置校验 / 工厂与备份白名单 / 掩码不写回）、AzureAsrClientTest（Azure 短音频识别：端点去尾斜杠与语言转义 / 地址策略复用 / 请求头与裸音频体 / 状态分流给可读原因 / 前置校验 / 工厂六分支 / 备份白名单 / 掩码不写回）、BaiduAsrClientTest（百度短语音：token 换取与缓存 / 请求体字段 / err_no 映射）、DeepgramAsrClientTest（Deepgram：端点与鉴权头 / 查询参数 / transcript 取法）、SpeechClientLifecycleTest（语音后端跨实现契约：收尾之后再取消仍要关采纳闸门 / 讯飞与阿里的建连拆连互斥 / 讯飞握手 401·403·404 归因 / 会话切换不丢在途结果的归属快照 / 兜底超时按 isOnline 分开作废 / 百度换凭据作废 token 缓存 / 失败文案刮掉凭据 / 状态条出口必刮凭据 / 异常兜底先刮再截 / 批量基类缓冲有上限 / 断连两路也要撤空闲关闭兜底 / 空闲关闭不得抹掉失败结论（自建 · 批量）/ 握手被明确拒绝不再自动重连）、XfIatClientTest（讯飞听写客户端接线：未就绪返回 null 并建连 / 一次会话一条连接且结果送达断旧连并预连下一条 / 收尾先冲余量再发末帧且取消同路 / code≠0 落状态条与空闲关闭 / 凭据不进日志且 URL 不整条落盘 / 后端选择与 58s 只作用于讯飞且 HOLD 也收尾 / 待发缓冲按帧切不丢字节）、AliAsrClientTest（阿里百炼实时识别：run-task / finish-task 帧字段 / 定句追加非定句覆盖 / heartbeat 过滤 / task-failed 取错误码 / 地址策略只放行 wss 与本机 ws / 3200 字节帧不丢字节 / 一条连接只跑一个任务且取消也等 task-finished / 四家后端各有一支主界面标签 / 工厂分发与备份白名单）、XfIatProtocolTest（讯飞听写协议层：签名 URL 可按文档公式复算且 query 顺序固定 / GMT 日期不随时区漂移 / 首中末帧字段齐全 / 回包 base64 与 ws 拼接解析 / 文本累积 apd·rpl·rg 越界·空结果 / 真实 16 帧会话逐步等同整句 / rg 为 1 基闭区间 / 末帧空文本不清空 / vgap 第二句不抹掉第一句 / float32→PCM16 边界与饱和钳位）、GalleryInsertTest（图库空态也必须露出重绑入口）、ClipboardSearchTest（搜索扫描上限只数文本行 / 空形态查询不走扫描（面板·历史页） / 历史页无匹配空态与面板同源 / 搜索词截到 256 字符）、RecentFixesRegressionTest（符号分组标签自报名字与选中态 / 凭据迁移不删盘上明文 / 提示词红字随编辑与预设重算 / 导入两文件各自校验落盘 / 隐藏方向面板早退也回传 / 多选按钮显示已选条数 / 收藏写库在途拦住连点 / 到末尾截断留 W / 导入成功分支必须同步四个即时生效入口 / 说话键短按切连续录音模式 / 硬件 BACK 图库·总闸 / 候选条主题同步 / 投屏注入键虚拟硬件会话：字母激活、GONE 隐藏态与 insets、空闲恢复软键盘、生命周期复位 / 口令直通与学习抑制分别维护 / 候选条避让系统导航栏（三键导航抬升 / 可触区扣除））、NavInsetsMathTest（负数归一 / 透明区判据 / 四边 padding 叠加）、OptionalDictJunkTest（残留临时件保护窗 / 正在写的固定名临时件豁免）、SettingsSavePolicyTest（导入在途离页撤任务 / 翻译页回填抑制空跑）、ExplicitSaveTest（导入在途显式保存拦住 / 两页文案一致）、SourceEncodingTest（主源码与资源不得残留替换字符）、UpdateCheckerTest（截断读取判据 / 截断即作废本源）、AsrClientLogTest（建连日志脱敏：查询串与 userinfo 截掉）、T9SideSymbolsTest（9 键拼音左右 9 槽符号归一与限长）、HardwareKeyboardRoutingTest（硬件键映射：数字 1..0 选候选 / 按键配对重叠与生命周期 / `-` `=` 翻页方向 / Unicode 取字母 / 非拉丁不吞）、HardwareInputCoreTest（硬件输入内核：字母进串才显候选 / 数字选词 1 与 0 / 退格删空发 DEL / 翻页纯逻辑 / 空格取首候选 / 回车原样上屏 / 标点引号交替 / 英文大写 / 双拼 / 无拼音不出预测候选 / 文本直出结算首候选 / 标点清残余拼音 / 越界候选不污染串 / 免学习不阻断选词上屏但不写用户词频）
details: .wwlia-handoff/memory/agents-extras.md（候选栏 / 键面提示 / 双拼拼音行 / 主题 / 皮肤 / 符号层字号 / 偏旁组 / 变量组 / 设置页顺序与文案 / 配置备份 / 项目结构 / 模糊音 / 生僻字与繁体字 / 键盘外观参数 / 剪贴板模块关键约束 15 节）；agents-extras-2.md（按键·模式排查 / 诊断日志 / 词库与生成 / 用户词频 / 冷启动 / 双拼方案 / 测试逐类清单 / 覆盖率判据）
ledger: BUG.md（台账入口）+ .wwlia-handoff/ledger/（详情六册）
---

# AGENTS.md · 精灵输入法（Android IME）

## 0. 速览（30 秒）

- **我是谁**：项目约定文件（随仓库公开）——只写「现状 + 硬约束」，不是历史；关键数字有守卫机械对拍（见 `guards`）。
  本机绝对路径、密钥目录与设备编号只在未入库的 `AGENTS.local.md`；本文件一律写占位符。
- **先读顺序**：`.wwlia-handoff/` 里时间戳最大的**交接包**（`HANDOFF.md`）→ 本文件「硬约束」→ 按需下钻 `context/`。
  ⚠ `ledger/` 与 `memory/` 是常驻资料目录，不是交接包；`MANIFEST.md` 的源 commit 与 HEAD 不一致时先问用户。
- **红线见下节「硬约束」**（改任何东西前先过一遍）。
- **数字口径**：只写**当前值**并带复算日期；历史值一律留在 `更新日志.md`（流水）与台账附录 B（回执）。
- **文档地图**：

| 文件 | 角色 | 什么时候读 |
|---|---|---|
| `AGENTS.md`（本文件） | 现状 + 硬约束 + 排查 | 开工前 / 改任何东西前 |
| `.wwlia-handoff/memory/agents-extras{,-2}.md` | 本文件的**细节分册**（逐字保留） | 动候选栏 / 皮肤 / 主题 / 键盘外观 / 设置页 / 配置备份 / 模糊音 / 符号层 / 偏旁变量组 / 剪贴板 / 词库 / 排查时 |
| `BUG.md` + `.wwlia-handoff/ledger/`（6 册，**块体 AI 优先**：标题 + 字段行 + 事实/后果/修法/收口，规范见各册页眉与 `BUG.md` `0.5` ⑫） | 缺陷台账入口 + 详情（低/中风险、已排除、附录 A/B/C） | 挑活 / 查全貌 / 改台账前；**报新缺陷前先搜 `excluded.md`** |
| `更新日志.md` | 历史流水（每轮的改法与证据） | 查某轮改了什么（**数字是当时真值**） |
| `README.md` / `README_EN.md` | 对外说明（公开仓） | 改用户可见行为 / 数字时 |
| `docs/README.md` + `.wwlia-handoff/README.md` | 两目录的索引与分工（同题多稿哪份是定稿 / 七册各管什么） | 查历史文档、动台账、找交接包前 |

安卓拼音输入法（IME）：26 键全拼 / 双拼（8 套方案，默认自然码）+ 剪贴板历史 + 分类词库，全部本机运行。

**自定义补充词库**（2026-10-05，词库页同卡片两个入口共用一份文本：「快捷补充」编辑页直写 / 「导入 .txt」选文件）：
`CustomDicts` 归一后**原子写** `filesDir/dicts/custom_user.txt.xz`（与可选包同装载通道）；硬闸 8MB / 5 万条 / 单键 100 词 /
键长 255B，**词组不受字表限制**、单字按「加更多生僻字」档位放行。逐条说明见 `.wwlia-handoff/memory/agents-extras-2.md`。

可选的**语音听写**（作者自用，非通用功能）：麦克风音频经 WebSocket 上传到自建家用 NAS 上的 CapsWriter Offline
（`ws://<host>:6016`，子协议 `binary`）完成识别，本机不含识别数据、需用户自行部署服务端；源码在本地
`docs/CapsWriter-Offline-master/`（不入库，协议对齐其 `core/protocol.py`）。**设置入口是设置页 →「语音转为文字」
子页（`VoiceSettingsActivity`）**：总开关 / 授权麦克风 / 地址端口 / 语言与默认键盘样式 / 提示词 / 两个识别开关
都在那里，设置页只剩一个入口按钮 + 一行状态（2026-11-01 搬出）；该页另附常见在线服务商的官方文档目录
（`VoiceProviders`，本输入法**只内置** CapsWriter 协议）。

可选的**在线翻译**（BYOK 自带凭据；服务方：阿里云 / Azure / 百度 / 百度大模型 / DeepL / OpenAI 兼容）：候选栏功能面板
第 6 键（关掉即不出现）。**选中文字就翻选中的那段、原地替换选区；没选中才按「翻译原文范围」取原文，译文追加在下一行、
原文不动**。**长按该键展开「AI 文本动作」**（润色 / 正式 / 口语 / 精简 / 扩写 / 提炼 / 纠错 / 回复 + 红色「返回」，
2026-10-09）：只有 OpenAI 兼容能承载自定义提示词（判据 `TranslationProviderId.supportsActions`；其余服务方长按吃掉事件
并提示一次，不展开也不误触发翻译），翻译沿用用户自定义提示词、其余动作走 `OpenAiTranslator.defaultPromptOf` 内置模板。
服务方默认取**首个已配凭据**的那家（`Prefs.translateProvider`），无凭据即不可用。**凭据保护**（9 个键）：
`CredentialCrypto`（Keystore AES-256-GCM、独立别名）加密落盘，旧明文首次读取自动迁移；凭据页设 `FLAG_SECURE`
（防截屏/录屏/最近任务），设置页的备份密码框按窗口加标志；复制过的凭据会从剪贴板历史清理；换机靠备份包迁移，
Keystore 失效（换机 / 重置 / 改锁屏）时等价「未配置」需重填。

可选的**硬件键盘接管**（设置页开关，默认开启，可关闭）：投屏 / 扩展坞 / 蓝牙键盘接入时字母直接进拼音串，
数字 `1..9` 选当前屏第 1..9 个候选、`0` 选第 10 个（翻页后从新一屏开头数），`-` / `=` 整屏翻页；
标点 `[ ] \ ; ' , . /` 中文模式按标准 108 键位出中文标点（单 / 双引号左右交替，Shift 出 `{}|：“《》？`），
英文模式出 ASCII 与 Shift 符号；小键盘 NumLock 开输出半角数字与运算符，关时走导航键；
Shift+Space 在会话内切换硬件中 / 英（覆盖态不写偏好，会话边界复位），英文态下 Shift / CapsLock 出大写；
空格 / 回车 / 退格与软键盘同义，密码框、Ctrl / Alt 组合键、面板打开（含首屏待揭示期）时硬件键直通宿主。
密码框只认完整口令类声明与畸形口令变体；`NO_SUGGESTIONS`、`TYPE_NULL`、`IME_FLAG_NO_PERSONALIZED_LEARNING`
只抑制学习，不拦硬件输入（仅声明不个性化的真实密码框会进入拼音，学习仍被抑制）。
接管模式由 `hwModeActive()` 总闸控制，位于 BACK 逐层关闭（「全文」覆盖层 → 剪贴板 → 图库）之后；
不弹完整输入法面板，候选走独立半透明悬浮条（无拼音即隐藏），明暗 / 主题切换时同步刷新。
按键配对使用 `HardwareKeyTracker` 集合：重复 DOWN 只配一次、多键重叠抬起、未登记 UP 不吞；
会话 / 窗口隐藏 / 重建 / 配置切换清空。旧 `PinyinKeyboardView` 硬件方法已无调用，保留待清理。
守卫 `HardwareKeyboardRoutingTest` + `RecentFixesRegressionTest` + `InputFieldPrivacyTest`。

本文件是**唯一**的约定 + agent 规则文件（旧名 `工程约定.md` 在台账与日志里属历史原文，勿改名）。

## 硬约束（红线速查）

| 约束 | 细节 |
|---|---|
| 语音链路可改 | `MicRecorder` / `AsrClient` / `Protocol` / `MicButton` 与 `JinnIme` 里的录音、WebSocket、识别结果处理均可修改（2026-11-29 起）；每次改完须真机验证，异常即回退 |
| `docs/` 只读 | 默认只许新增，不许删改；两条例外（2026-10-22 补）：确认可再生或确认重复的数据文件可删、数据源件可改名（内容不动），逐条记在 `docs/README.md` §7。本机历史资料（90+ 文件）也放这里，不入仓。**命名规范**（2026-10-12 起）：人写文档 `主题[-YYYY-MM-DD][-第N轮].md`（中文、`-` 连接、无空格/全角符号、日期补零、轮次用阿拉伯数字）；数据目录与第三方源码树（`rime-*` / `CapsWriter-Offline-master` / `所有词库` / `freq` / `new_weighted` / `dict_review` / `诗词选集` / `ppt_build` / `pictures`）保持原名 |
| 文档快照 | 对 **gitignore** 的文档做拆分 / 压缩 / 外移**之前**，先把原文整份落到 `.wwlia-handoff/memory/snapshots/`（单文件用 `原文件名-YYYY-MM-DD.md` 逐份；整目录外移用 `目录名-YYYY-MM-DD/` 的**相对路径镜像**，如 `docs-整理前-2026-10-30/`）；不可回溯的成本已在 2026-10-22 付过一次 |
| `values/strings.xml` 默认禁改 | 界面文案在代码里下发（各页 `TEXT_*` 常量）；**「文案平实化」「整理文档」类任务也不例外**。当前**唯一登记例外**：`settings_voice_input_desc`（2026-12-15 随长按空格语音移除同步删陈旧提示；仅 `activity_voice_settings.xml` 引用，无代码下发）；除此之外为无例外（曾为无障碍服务说明开过一条，随该功能移除）；将来遇到只能走资源引用的位置，须先在此登记 |
| APP 页面可见中文文案不审不改 | 代码下发的用户可见中文（各页 `TEXT_*`、`strings.xml` 等）属**作者域**（部分有意为之）；**不纳入缺陷审查、不打缺陷、不登记台账、不列待办、不擅改**——含他方 AI 的同类「文案」建议（AI2 A-01~A-06 等）也一律不碰不报 |
| 脱敏规则顺序是约束 | `Diagnostics.redactSensitive` 里：凭据形态排在数字规则**之前**（先被数字规则遮成 `LTAI0123****45` 的话，`LTAI` 规则再也匹配不上，反而露出前 4 位与末 2 位）；长数字串（≥15）排在手机号 / 分组**之前**（否则混排串被手机号规则先切碎，前 6 位裸奔且长数字规则拼不回去）。`DiagnosticsSanitizeTest` 两条用例各钉一次 |
| 日志清理三项时序 | ① 快照 / 导出经 `withDirLockBusy` 进锁并挂「目录正忙」标志，清理见到就整轮跳过（`dirLock` 可重入，它们自己写日志时 `tryLock` 照样成功）；② 跳过一律做 `CLEANUP_SKIP_BACKOFF_MS` 短退避，否则占锁期间每条日志都重试一次并打一条 W；③ 清理入口整体包 `runCatching`（`listFiles()` 自身会抛，冒到业务调用点就违背「日志不影响业务」）。`DiagnosticsCleanupTest` + `RecentFixesRegressionTest.日志清理必须避开目录正忙并兜住异常` 钉着 |
| **选择台账只增不删** | `files/user_picks.txt`：一行一次选择（`词\t拼音`），只追加、不淘汰；**不因条数 / 整理而重写整表**（整表重写只有一次性格式迁移：明文转密文、补首行标识，内容一条不丢、次序不变，见 `SelectionLedger` 类头）；**逐行加密落盘**（`LedgerCrypto`：行级 AES-256-GCM，DEK 由 Keystore 包裹在 `files/user_picks.key`，别名 `jinn_ledger_key` **独立于**剪贴板 / 凭据；首行 `#jinn-picks1` 是格式标识，旧版明文首次读写时就地迁移）。**用户词频 `files/user_freq.txt` 用同一把 DEK 整份加密**（`#jinn-freq1` + 一行密文；上限 3000 行 + 2s 防抖，整份重写只有 0.2ms 级）—— 两者记的是同一批词，是同一个隐私边界，共用一把密钥就只丢得起一次。**密钥件缺失而数据还在 ⇒ 绝不新建 DEK**：旧文件改名进 `files/ledger_orphan/`（名带 `.orphan`）保留并 fail-closed（目录名固定是为了让备份规则排得掉 —— 排除项不支持通配）。密钥库不支持锁屏隔离时按阶梯退一档（独立别名 `jinn_ledger_key_nolock`，包裹件版本字节记 2，下次进程再试换回严口径）。**不进**系统备份 / 设备迁移 / `.jinn` 配置包 / 诊断包（备份包里放的是**明文**节，解压即得）。新增写入点必须落在 `suppressLearning` 之后（密码框与 `NO_SUGGESTIONS` 框一律不记），且开关默认关闭、开启需手输大写 `OK`。`SelectionLedgerTest` + `UserDictCryptoTest` + `UserFrequencyTest` 钉着 |
| 提交逐项核对 | 禁 `git add -A` / `git add .`；禁对共享工作树用 `git checkout --` 还原 |
| APK 体积 <5MB | Release 上限；新增大文件前先量体积（对齐填充会吸收小改动，看 dex 增量而不是总大小） |
| **推送需授权** | 只有作者明确说「推送 / 发版 / 同步远端」时才 `git push`、打 tag、发 Release；未明确时只做本地 `git commit`，远端零动作（含 `gitee` / `origin`） |
| 推送只走 `main` | 发版覆盖同名附件（GitHub / Gitee 双端逐字节一致） |
| 改完必须编译 + 装机验证 | 编译 APK 并 `adb install -r` 装到当前工作设备（见「真机操控」节）；手机操作**优先 ROOT**（非必要不用普通权限）；验证完回滚自己改的设置，别动用户的选择。⚠ **`am force-stop` 本应用会切走默认输入法**（ROM 行为：实测 `ime set` 回 JinnIme 后只跑 force-stop 就变成搜狗；`pm install -r` 不会）—— 凡为拿冷进程强行停止过（性能探针常见），收尾必须 `su 0 ime set com.jinn.inputmethod/.JinnIme` 并用 `settings get secure default_input_method` 复核，别当成「不是我改的」放过 |
| 每次改动同步 `BUG.md` 与 `项目记忆.md` | 台账改完 / 审完都记（修好的移出正文、写进 `更新日志.md`）；`项目记忆.md` 写一段极简浓缩结果（随仓库同步） |
| 许可证 GPL-3.0 | 强 Copyleft：衍生作品须同协议开源（仓库根 `LICENSE` 为准） |
## 快速开始与门禁

- 跑测试（纯 JVM、无需设备）：`.\gradlew.bat testDebugUnitTest`；**强制全量**（唯一可信口径，增量会假绿）：
  `.\gradlew.bat testDebugUnitTest --rerun-tasks --no-build-cache`
- **当前门禁：覆盖 145 类 / 2228 例**；lint **0 errors / 39 warnings**（复算 2026-12-02，`lintDebug` 全量：
  `SetTextI18n` 16 / `UnusedResources` 8 / `ClickableViewAccessibility` 5 / `LabelFor` 4 / `ExifInterface` 3 /
  `OldTargetApi` 1 / `HardcodedText` 1 / `TooManyViews` 1）。噪声基线是后五类；`SetTextI18n` 16 条是
  `setText("…" + 变量)` 的固有形态（含 `UserDictActivity.renderSummary` 的 `+ extra`、语音页 `:640`/`:674` 的本地化数字格式），
  改不成零而没有收益；`UnusedResources` 8 条是失去引用的遗留字符串（`strings.xml` 按约定不动，见
  `clipboard_max_items_title` / `clipboard_max_items_hint` / `theme_card_desc` / `theme_schedule_hint` /
  `symbol_order_move_up` / `symbol_order_move_down` / `settings_voice_input` / `settings_usage`，后两条随语音四块搬到
  `VoiceSettingsActivity` 而失引用，见 L-1138）。
  ⚠ 口径：lint 对**未改动文件**走增量分析，只看「这次改过的文件」会低估——上表的 16/39 是全量重跑（先改过
  这些文件）后的真值，别拿旧的 11/30 当基线。**改文档数字时按实测重数**（L-1415）
  `MissingSuperCall`（`VoiceSettingsActivity.onBackPressed` 覆写无 super）是上一版修掉的唯一 error 级条目，
  改法是 `OnBackPressedDispatcher` 回调 —— 别再覆写 `onBackPressed`。
- 对拍构建脚本的用例（`IndexBuilderParityTest.现跑构建脚本时两端产出仍逐字节一致`）需要 `python` 在 PATH：它真去跑 `tools/dict_builder/build_dict_index.py` 的纯函数（不产资产、不碰 `assets/`）；本机没有 python 时该用例按 `Assume` 跳过，冻结层（与冻结产物逐字节比）照跑
- Wrapper 首次下载失败（SSL 被拒）时用腾讯云镜像 `https://mirrors.cloud.tencent.com/gradle/gradle-8.9-bin.zip`，
  解压到 `~/.gradle/wrapper/dists/gradle-8.9-bin/<hash>/` 并建 `gradle-8.9-bin.zip.ok`
- 构建 + 签名 + 装机：`python build_apk.py --install`；签名密钥靠环境变量
  `JINN_KEYSTORE_ROOT='(工作区)\credentials\<keystore-dir>'`（**换机器必须重设**，默认 `~/<keystore-dir>` 里没有）

### 写源码对拍守卫时（铁律，`BUG.md` L-116 / L-128 / L-137）

- 装载与剥注释一律走 `TestSources`：正向钉（「这段实现必须在」）用 `codeSource(...)` / `codeOf(...)`，只有**反向钉 / 文档钉**
  （「连注释也不许再提」）才用 `rawSource(...)`；自行写「按整行剥注释」会被元守卫
  `TestSourcesTest.不得再自建按整行剥注释的实现` 当场点名（它剥行尾 / 块 / XML 注释，且不误伤字符串里的 `//`）
- 对拍 `tools/**.py` 走 `TestSources.pyCode(...)`（Python 的 `#` 与 Kotlin 不同）：拿原文对拍会让「把实现改成注释」骗过全部字面量钉（已被变异实证）
- 拿文档（`BUG.md` 等）做判据时锚点一律**行首锚定**（`(?m)^## 4\. 已排除.*$`），不要 `substringAfter("## 4. 已排除")` ——
  正文会引用节名，子串定位会读到说明句里的数字（实测把「共 158 条」读成 9）

## 文件地图

| 位置 | 内容 |
|---|---|
| `app/src/main/java/com/jinn/inputmethod/` | 主源码：`JinnIme`（服务）、`PinyinEngine`（引擎）、`SettingsActivity`（设置页）、`Clipboard*`（剪贴板）、`MicRecorder` / `AsrClient`（语音）、`Translation*` / `*Translator`（在线翻译）、`Credential*`（凭据加解密与保存护栏）、`CustomDicts` / `CustomDictEditActivity` / `OptionalDicts`（自定义词库打包 / 快捷补充编辑页 / 可选包下载与残留清理）、`SelectionLedger` / `UserDictActivity`（选择台账：只追加记录 + 用户词库页） |
| `files/user_picks.txt` | 选择台账（**只增不删**，一行一次选择 `词\t拼音`，**逐行加密**，密钥包裹件 `user_picks.key`）；`files/user_freq.txt` 是用户词频（`词\t权重\t天`，**整份加密**，与台账共用同一把 DEK）；两者都不进系统备份 / 设备迁移 / 配置包 / 诊断包，卸载即随应用数据清除 |
| `app/src/main/assets/` | 随包资产：词库索引、字表、简繁表、音节表（全部由 `tools/dict_builder/` 生成，**别手改**） |
| `app/src/test/java/com/jinn/inputmethod/` | 单元测试（守卫主战场；`DocsReferenceTest` 专盯文档与源码的一致性） |
| `tools/dict_builder/` | 词库与映射生成脚本（改生成逻辑前先读「词库来源与生成」一节） |
| `.github/` | 在线构建通道：`workflows/build-apk.yml`（网页一键编译 / 可选发版，**Gitee 先发、GitHub 后同步**）+ `scripts/sync_gitee.py`（Gitee Release 同步；本地 `tools/release_dual.py` 复用同一份） |
| 仓库里被忽略的数据目录 | 会话记录 / 记忆 / 真机截图 —— **是数据不是缓存**，清理由用户决定 |

## 技术栈

| 层 | 技术 |
|---|---|
| 语言 / 构建 | Kotlin（官方风格）；AGP 8.5.2 + Kotlin 1.9.24，Gradle Wrapper 8.9 |
| JDK / SDK | JDK 17（compileOptions 与 jvmTarget 均 17）；compileSdk 34 / minSdk 26 / targetSdk 34 |
| 依赖 | 仅 core-ktx、activity-ktx、okhttp 4.12、xz（词库解压）、junit+org.json（测试） |

## 代码风格

- 文件命名 `PascalCase.kt` 与类名一致；资源 `snake_case`；每个类带 KDoc 说明职责与关键约束（协议、线程模型、生命周期）
- 回调线程语义必须在注释标注（OkHttp IO / 采集 / 主线程），接收方自行切主线程
- 错误处理：`runCatching` + `onFailure` 打日志后回退，绝不静默吞异常；不抛受检异常
- 配置一律走 `Prefs`（读侧走 `intOr/strOr/boolOr/longOr/floatOr` 收口，外部写坏配置不崩进程），不散落魔法值；协议常量收敛在
  `Protocol` / `AudioMessage`；空安全优先（`?:` 给默认值，`!!` 只用于必然非空且带注释处）
- 单模块 `:app`，无多模块拆分；不改协议字段名（服务端 `from_dict` 严格校验）

## 命名规则

- 产品显示名 = **「精灵输入法」**（纯中文输入法、面向中文用户，**不设英文名**；确需英文名时一律写 `JinnIME`）。
  旧称停用：显示名原为「Jinn拼音输入法」，文档标题原为「Jinn 拼音输入法」，英文 README 标题原为 `Jinn Pinyin IME`
- 改名时的**完整波及面**：`strings.xml` 的 `app_name` 与 `settings_title`；`README.md` / `README_EN.md` / `功能总览.md`
  的标题；发版说明模板 `.relnotes.md` 的首行；`build_apk.py`、`tools/dict_builder/*.py` 的模块说明与命令行描述；
  `tools/*.ps1` 的文件抬头；`docs/DATA_SOURCES.md` 的抬头与词库小节
- 扫旧名要按**入库文件的全部扩展名**走（`git ls-files` 看扩展名清单，别只扫 `kt/xml/md/py/txt/json/yml/pro` ——
  `.ps1` 就是这么漏过）
- 旧名在这些地方**属原文、不得改**：带日期的报告与交接快照（`docs/归档/2026-09/安全与质量评审-*.md`〔2026-11-30 起仅本机保留、不入库〕、`.wwlia-handoff/2026*`、
  `更新日志.md` 历史发版正文）、工具目录（`.codebuddy/`、`.workbuddy/`）、已产出的宣传配音与录屏
  （`docs/设计-其他/PPT设计方案.md`、`docs/ppt_build/`，改名要重录重渲染）
- `Jinn_AndroidInputMethod` 是远程仓库标识，被 `UpdateChecker`（`REPO`）、`OptionalDicts` 下载 URL 与 `gh release --repo`
  引用，**不随产品名改**（改了直接破坏「检查更新」与词库下载）
- `JinnIme`（日志 TAG / 日志目录 `Diagnostics.DIR_NAME`）是内部标识，同样不随显示名变动（改了丢历史日志）

## 文字风格

极简、精炼、高密度、专业精准。能 10 字说清不写 100 字，能 1 行完成不拆 3 行。结论优先，直达核心。禁冗余、重复、口语化、无效解释。
文档、注释、Release 正文、对话回复一体适用。

- 提交信息不超过 20 字，中文短语 `动词 + 对象`；不得含内部过程表述（轮次、次数、口径、约束、写作约定一类）与隐私信息，不得出现
  「去除 AI 味」「去 AI 痕迹」一类暗示工具生成的措辞；**远程已存在此类措辞时改写历史覆盖重推**（tag 也要重指，只补一条新提交不算），
  直到远端看不到为止
- **提交信息禁止 AI 署名**（永久）：`Co-Authored-By: Claude`、`Co-authored-by: Sisyphus`、
  `Generated with …`、`Ultraworked with …`、🤖 一律不写；正文不写模型名、工具名、会话编号。
  本地钩子 `.githooks/commit-msg` 会拒绝这类提交（`git config core.hooksPath .githooks` 启用，换机须重设）；
  已进历史的按上一条改写重推。

## 发布与同步

- **先决条件（2026-11-27）**：只有作者明确要求推送或发版时才执行本节；未明确时一律只 `git commit` 留在本地，不 `git push`、不打 tag、不发 Release。
- **顺序固定：Gitee 优先、GitHub 同步**（约定第 11 条）：国内 GitHub 常超时 / 被重置，先推它会让发版在最需要时必失败；Gitee 可直连，末端仍要双端逐字节一致。主分支只推 `main`（`origin` + `gitee`，不推 `master`）。
  两个入口：网页 `build-apk.yml`（Gitee 步骤在前，失败即整 job 失败）/ 本地 `python tools/release_dual.py --tag <纯日期> --notes-file .relnotes.md`（`--dry-run` 只看顺序）；守卫 `BuildToolGatesTest` 两条，改顺序即红。细节见分册「发版顺序」。
- 发版为覆盖式：版本号 = 编译日期 `yyyyMMdd`（= `versionCode`）；同日覆盖同一 tag，跨天新建；发布包固定命名
  `com.jinn.inputmethod.apk`（构建脚本直接产出到仓库根）
- **Release 正文 ≤10 行且 ≤200 字**（详细改动一律写进 `更新日志.md`）：只写本版新增 / 修复 / 验证 + 一句
  「详细变更见仓库 `更新日志.md`」；不累积历史正文；发布前数一遍行数与字数
- 附件覆盖上传（不是新增并列文件），发完删掉历史 Release 里的 `com.jinn.inputmethod.apk`（双端只留最新一版，Release 与 tag 保留）；**词库包附件不动**（`dict_part{2,3,4}.txt.xz`，tag `dict-parts-20261010-v1`）
- **绝对禁止发布 Draft，只发正式发行版**（永久）：Release list 出现 Draft 即缺陷。
  根因：删 tag 再重建时 GitHub 把原 release 降级为 Draft 挂到 untagged 对象上，新建的才是正式版；只删列表第一个会反复残留。须 `gh api …/releases --paginate` 全量列出逐个 `-X DELETE`，复核 drafts=0，并校验 `--json isDraft` 为 false。
- 校验：双端下载 URL 各拉一次，`sha256` 与本地发布包三方一致才算完成。⚠ 同日覆盖发版别拿体积判断有没有换上 ——
  R8 与对齐填充会吸收小改动（2026-10-07 两次发版体积都是 3,060,331 字节，哈希不同），判据只看哈希
- ⚠ **只推 tag 不推 `main` 会让默认分支落后**（2026-11-23 实测复发）：网页「构建 APK」按 `main` 检出，落后即产出旧代码。
  发完必须 `git rev-parse origin/main` 与 `git rev-parse gitee/main` 各自等于 HEAD；不等就 `git push <remote> main:main` 快进补齐。

## 在线构建（GitHub Actions）

- 网页 Actions →「构建 APK」→ Run workflow：与 `build_apk.py` 同源出正式签名包，产物为 artifact `apk-<versionCode>`；
  可选发版（纯日期 tag = `versionCode`，附件覆盖式 + 双端回拉校验哈希）
- 签名材料走仓库 Secrets（密钥库 base64 + 两个口令；Gitee 同步另需 `GITEE_TOKEN`），细节见
  `.wwlia-handoff/memory/agents-extras-2.md`「在线构建」

## 构建与运行

- Debug：`gradlew.bat assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`（真机验证走**已装同签名包**，装 debug 需卸载 ⇒
  会销毁 Keystore 密钥、剪贴板库永久解不开）
- Release：`JINN_KEYSTORE_ROOT=<凭据目录> python build_apk.py` 走「构建→zipalign→apksigner 签名」；密钥库与口令文件禁止放在仓库目录内，
  不给环境变量时 `gradlew.bat assembleRelease` 产出未签名包（apksigner 不负责对齐，顺序不可调换）
- 真机安装：`adb install -r` 只对已装同签名包有效（覆盖升级，不丢数据）。新装或换签名会被 ColorOS 拦 `Failure [-99]`（关
  `package_verifier_*` 无效）；可用通道：`adb push x.apk /data/local/tmp/ && adb shell "su -c 'pm install -r /data/local/tmp/x.apk'"`。
  卸载会销毁 Keystore 密钥，重装前不要指望恢复剪贴板库
- **测试一律用 debug 变体 + 正式证书签名**（作者 2026-10-17 指定，长期有效）：
  `gradlew assembleDebug` → `python tools/sign_debug.py`（复用 `<keystore-dir>` 的同一密钥、别名 = applicationId、
  口令取自 `JinnPassword.md`）→ `adb push` + `su -c 'pm install -r'`。验签必须显示
  **`CN=Jinn, OU=Dev, O=yezijinn`**；出现别的主体即为用了 debug keystore，禁止安装。
  理由：debug 未混淆、`Diagnostics.KEY_TRACE = BuildConfig.DEBUG` 全开，排障信息完整；
  而同包名同签名可**覆盖**已装 release（数据与 Keystore 都不受影响），不必卸载。
  ⚠ 禁止直接 `adb install app-debug.apk`（那是 debug 密钥签的，必被 ColorOS 拦 `Failure [-99]`，且违反签名规定）。
- 真机输入法：`adb shell ime set com.jinn.inputmethod/.JinnIme`
- ⚠ **验证「上屏了什么」用 `uiautomator dump` 读宿主输入框**（dump 到的 `EditText.text` 是 IME 提交后的确定值），别读候选栏截图的小字：
  候选是单字，繁体形（`賡`/`廣`、`㹴`/`鯁`）肉眼不可靠。点候选坐标按「双行 = 上排第 2/4/6…、下排第 1/3/5…」算（规则见分册排查方法一节），
  按「上排 1-6、下排 7-13」估算必然点错；候选行文字带可用像素扫描定位，别目测 y
- 字体渲染、键盘布局改动需在真机截图确认（编译期无感）
- APK 体积：Release 包最新实测 **3,810,267 字节**（3.63 MiB / 3.81 MB 十进制，上限 5 MiB，余量约 1.37 MiB，复算 2026-12-15；每次发版以
  `更新日志.md` 最新记录为准）。⚠ 对齐填充会吸收小改动（连续几轮 dex 不同而总大小相同），「这次涨了多少」一律看 **dex 增量**；体积也
  **不能**用来判断构建是否拾取改动（R8 会吸收）—— 判据是读 APK 内 `classes.dex` 搜本次新增字符串。其中
  `packaging.resources.excludes` 排除了 okhttp 的 `publicsuffixes.gz`（41KB，Cookie 域判断用；本应用只走 WebSocket 与几个 GET，从不解析
  Cookie，且它惰性加载）—— 真机实测「检查更新」正常，**别随手加回**
- 本机 SDK：`(Android SDK)`（`local.properties` 已写 `sdk.dir`），JDK 17 在 PATH

## 键盘外观参数（设置页 →「键盘按钮调整」`KeyAppearanceActivity`）

- 定义域 **0~48dp / 0~16dp / 40~90dp / 40~84dp / 14~42sp / 5~55dp / 0~100%**；真值只写在
  `KeyAppearance.kt` / `CandidateText.kt` / `KeyTransparency.kt`。本页共**九组**控件：七个滑杆
  （圆角 / 间隙 / 键高 / 底栏高度 / 字距 / 面透明度 / 候选字号）+ 拼音字号（0 = 自动派生）+ 拼音占高，
  另有「输入与显示」七项开关（候选行数 / 内显韵母 / 双拼全音 / 明暗与定时 / 大写键不锁定 / 小写长按变大 / 数字行）。
- **候选字号是栏高的自变量**（行高 = 字号 × 1.4、拼音条 = 拼音字号 × 1.3，栏高与复用块最小高一起跟随）：
  渲染侧**不许写死** 20sp / 28dp；26 键走 `PinyinKey.setKeyAppearance` 自绘，任一处置写死圆角 / 间距都会让同行错位。
- **固定数字行**（默认关）：`Prefs.numberRowEnabled` 控制显隐，键面文本取 `NumberRowLabels`（恒 10 槽），
  圆角 / 间隙 / 键高 / 皮肤 / 面透明度全继承字母键；数字层 / 方向面板 / 密码模式一律收起。
- 键高定义、字母主字形四档、XML 键高同值约定、时间选择器生命周期：逐条见
  `.wwlia-handoff/memory/agents-extras.md`「键盘外观参数」。
## 规则

- 通信帧：一次听写 = 若干 `is_final=false` 音频包 + 一个 `data=""` 的 `is_final=true` 收尾包；服务端返回整段累积文本，
  客户端整体覆盖显示、绝不自行拼接；取消也发收尾包按 taskId 丢弃
- 根目录只放文档：`README.md`（中文，主）/ `README_EN.md` / `功能总览.md` / `更新日志.md` / `AGENTS.md` / `BUG.md` / `项目记忆.md`（以上随仓库同步）；
  `AI2-BUG.md` 与发版正文模板 `.relnotes.md` 本机自用（gitignore）；
  其余历史文档归档 `docs/`，内部台账与细节分册放 `.wwlia-handoff/`（gitignore）
- 细节分册（逐字保留）：`agents-extras.md` = 候选栏布局 / 键面韵母提示 / 双拼拼音行 / 主题 / 键盘皮肤 / 符号层字号 / 偏旁组 /
  变量组 / 设置页顺序与文案 / 配置备份 / 项目结构 / 模糊音容错 / 生僻字页 + 只使用繁体字 / 键盘外观参数 / 剪贴板模块关键约束；`agents-extras-2.md` =
  按键·模式排查 / 诊断日志 / 词库来源与生成 / 词库（分片短语库 + 三档单字 + 简繁）/ 用户词频 / 冷启动与加载顺序 / 双拼方案 / 测试逐类清单；
  精简前的原文快照 `agents-original.md`。别往本文件堆细节

- **真机操控**：用全局技能 `android-device-control`（`~/.config/opencode/skills/android-device-control/SKILL.md`）——
  先探测设备基准、再按三条路线取点（dump 取 `bounds` / 布局反算 / 盲点按 + 读宿主框复核）、通用坑、判定纪律、收尾清单。
  ⚠ 技能里的分辨率与坐标是**历史那台机（<old-device>）**的实测值，**换机必须重测**，不得当常量用。动真机前先读它。
  ⚠ 排查记两条：`uiautomator dump` **不暴露 IME 窗口节点**（只能拿到宿主 App），键盘几何用
  `dumpsys window` 的 `touchable region` 反算；`adb shell input keyevent` **一次传多个键码会被丢弃**，分批（每批 ≤4）带 sleep。
- **当前唯一工作设备（2026-11-02 用户指定，覆盖 11-01 那条）**：`<device-adb>` = MuMu 模拟器 / Redmi K70 / <device-model-code> / Android 12 / 1440x3200，已 root（`su -c` 直接 uid=0）。
  **不再操作真机**（<old-device> / `<device-serial>` 一律不用）、也不要用 `<other-emulator>`；
  `adb` 命令一律显式带 `-s <device-adb>`，装机用 `python build_apk.py --install --device <device-adb>`。
  涉及系统数据（读 `shared_prefs`、改设置、`pm grant/revoke`）优先 `su -c`，别绕。收尾仍要复原自己改的开关与权限。
  上述设备类占位符（`<device-adb>` / `<device-model-code>` / `<old-device>` 等）的真实值见 **未入库的 `AGENTS.local.md`**「占位符对照」。

### 剪贴板模块关键约束

逐条见 `.wwlia-handoff/memory/agents-extras.md`「剪贴板模块关键约束」（2026-10-31 外移，逐字保留）。

