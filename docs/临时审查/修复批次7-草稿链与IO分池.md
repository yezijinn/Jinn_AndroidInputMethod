---
schema: fix-batch/7
batch: 7 · 草稿链与 IO 分池（基础设施批）
updated: 2026-10-08
source: 内存性能优化.md（MEM-08/30 + MEM-33 的草稿页部分）；同链缺陷见 审查BUG分析.md BUG-22..31
files_owned: [CustomDictEditActivity.kt, BackgroundIo.kt]
files_forbidden: [GalleryPanelView.kt / GalleryPickActivity.kt(批次4 的调用点由它们自己切), PinyinKeyboardView.kt(批次3),
                  JinnIme.kt/AsrClient.kt/ThemeManager.kt(批次5), 存储与配置(批次6)]
provides: [契约 C-1（runLong 长活池）, 契约 C-4（backgroundThread(name) 入口）]
goal: 大稿链路不再同时持多份全文、不再在主线程写整份；长活不再堵交互短活
items: [MEM-08, MEM-30, MEM-33, BUG-22..31(同链顺带)]
---

# 批次 7 · 草稿链与 IO 分池

本批是**基础设施批**：它提供两个接口（C-1 / C-4）供批次 4/5/6 消费，接口可以先落地（空壳也行），
其余批次不必等本批的完整实现。

## 0. 目标与验收

| 目标 | 现状 | 验收指标 |
|---|---|---|
| 大稿内存 | 分块任务带完整 text；每块 `substring + toByteArray` 双拷贝；同步递归 256 层；兜底在主线程整份写；恢复侧 `readText() ?: readText()` 无上限 | 16MB 稿旋转 / 换色：主线程最大块耗时、PSS 峰值、恢复后逐字一致 |
| 队列互堵 | 单线程 BackgroundIo 同时跑交互短活与秒级长活（图片拷贝、草稿分块、SAF 列目录、整页解密） | 大图入队后立刻开剪贴板面板：首屏出现时间与复制完成时间 |

## 1. 任务块

```yaml
- id: MEM-30（契约 C-1 · 本批的接口件）
  title: BackgroundIo 职责收窄 + 新增长活池
  anchor: BackgroundIo.kt:22-23（单线程工厂）/ :27（run 入口）
  evidence: 全应用唯一单线程队列承载：剪贴板 DB / 解密、面板首屏查询、图片整份拷贝（GalleryPickActivity:51）、
    草稿分块（本文件）、SAF 列目录（GalleryPanelView:192）、词频落盘；长活在前时短活排队（面板白屏、复制像没反应）。
  fix: |
    1. 在 BackgroundIo 新增 `runLong { }`（独立单线程池，name = "jinn-long-io"，后台优先级）；
    2. 原队列只留 DB 与短 IO，保持**默认优先级**（它跑的是交互短活，降级等于把延迟推给前台）；
    3. 本文件的草稿分块改投 runLong（单线程 ⇒ 仍保序，每块一个任务的做法不变）；
    4. 图片拷贝与 SAF 列目录两处**由批次 4 切换**（本批只提供入口，不改那两个文件）。
  expect: 交互短活不再被秒级长活推后。
  verify: 同时（1）连点复制（2）打开图库，看剪贴板保存 trace 是否被拖长；再选一张大图入队后立刻开面板测首屏。
  risk: 中 —— 先把「哪些算长活」列清（上表五类里：图片拷贝 / 草稿分块 / SAF 列目录 = 长活；
    DB 与解密短活留原队列）；挑错会把同一类活拆到两条队列互相等。
- id: C-4（同批提供）
  title: backgroundThread(name) { } 统一入口
  anchor: BackgroundIo.kt（与 runLong 同处）
  evidence: setThreadPriority 已落地 19 处，但都是「每处手写两行」；裸 `Thread {` 全库 33 处、命名不齐。
  fix: 提供 `fun backgroundThread(name: String, block: () -> Unit)`（建线程 + 设名 + 设后台优先级 + daemon），
    供批次 5/6 与本批的新线程使用；**不强制**一次性迁移既有线程（迁移按批次归属慢慢来）。
  verify: 新代码里不再出现裸 `Thread {`（除少数需要特殊优先级的场景并加注释说明）。
  risk: 无。
- id: MEM-33（草稿页部分）
  title: 本页裸线程补名字
  anchor: CustomDictEditActivity 的裸 `Thread {`（实测 6 处；恢复线程 jinn-draft-restore 已命名）
  fix: 用 C-4 入口或补 `name = "jinn-xxx"`；新线程一律「有名字 + 有优先级说明」。
  verify: 崩溃样本或诊断行头 grep "Thread-" 应为 0。
  risk: 无。
- id: MEM-08
  title: 大稿链路：单代写入、少拷贝、离开主线程
  anchor: CustomDictEditActivity.kt:240/243/285/296/303-314/319/372
  evidence: |
    ① 分块任务把完整 text 当参数传递（:285 起、:319 递归续投），旧代任务在等到调度前一直持旧稿全文；
    ② 每块 `text.substring(from, end).toByteArray(UTF_8)`（:306）两处副本；③ 分块是同步递归；
    ④ 兜底 `staged.writeText(text)`（:243）在主线程一次性写完；⑤ 恢复侧 `readText() ?: readText()`（:372）无上限且失败重读。
    叠加时一份 8MB 的稿可同时在堆里出现四份。
  fix: |
    1. 任务只传「世代 + 文件路径 + 块范围」，不传完整 String（文本快照改由写入者自己按块从编辑器取，
       或落到受控的块队列里）；
    2. 每代只留一个活动写入者：旧代在块边界退出（世代号已有，缺的是「退出即释放引用」）；
    3. 分块改 while 循环；编码用 CharsetEncoder 直写 ByteBuffer，消掉 substring + toByteArray 双拷贝；
    4. 兜底路径同样分块（或只记长度 + 提示，恢复时明确告知）；
    5. 恢复侧改带上限的流式读（项目已有 readCapped 口径），失败不再重读第二遍。
  expect: 大稿连改时不再同时驻留多份全文；系统回调窗口内主线程不写 MB 级内容。
  verify: 5MB / 16MB 草稿旋转与换色：主线程块耗时、PSS 峰值、恢复后逐字一致。
  risk: 中 —— 恢复侧限长要与「已截断」提示口径一致，别让用户以为稿子完整。
- id: 同链缺陷（顺带，优先级更高）
  title: BUG-24 / BUG-25 / BUG-26 / BUG-27 / BUG-28 / BUG-29 / BUG-31
  source: 审查BUG分析.md §2.1 / §2.3（含**本件复核结论**）
  note: |
    这七条与 MEM-08 是同一条链，**一起改**（分两次会互相返工）。按正确性优先：
    BUG-24 分块 rename 返回值被吞（:303-314 块末尾是字面量 true）· BUG-25 复核世代与改名之间非原子 ·
    BUG-26 SAVE_TMP 残留优先恢复 · BUG-27 兜底主线程写 · BUG-28 恢复双读 · BUG-29 递归 + 双拷贝 · BUG-31 恢复读无上限。
    另 BUG-22/23（状态闸门与文案）同属这条链，若本批有余力一并做。
  risk: 中（同上）。
```

## 2. 契约（本批是提供方）

```yaml
- C-1 → 批次 4：`BackgroundIo.runLong { }`；批次 4 切换 GalleryPickActivity:51 与 GalleryPanelView:192 两处，
  并遵循「两处一起挪」。本批不改那两个文件。
- C-4 → 批次 5/6：`backgroundThread(name) { }`；可选使用，不强制迁移。
- C-3 无交集（档位判定由批次 6 提供，本批用不到）。
```

## 3. 门禁与不要做

```
.\gradlew.bat testDebugUnitTest --tests "com.jinn.inputmethod.ClipboardDraftPolicyTest" --tests "com.jinn.inputmethod.ExplicitSaveTest" --rerun
.\gradlew.bat testDebugUnitTest --tests "com.jinn.inputmethod.RecentFixesRegressionTest" --rerun   # 草稿链有大量源码钉（含 FileOutputStream(…, DRAFT_FILE_TMP, from == 0)）
.\gradlew.bat testDebugUnitTest lintDebug
```

- **不要**给原 BackgroundIo 队列整体降优先级（它跑交互短活）。
- **不要**把草稿分块投到**多线程**池（必须单线程保序）；也不要一次投整份文本（那正是要修的问题）。
- **不要**动 `draftRevision` 的实例内语义（BUG-32 只要求补注释）。
- **不要**把「铺完才删」「世代二次校验」这些既有正确性设计拆掉（它们是有意为之，见 审查3号 的复核结论）。
- 不要顺手改 `CustomDicts.kt`（批次 1 的文件，虽然也处理大输入）。

## 4. 交付规范

- 提交信息例：`拆分长任务队列` / `收敛草稿分块拷贝`（<20 字、动词开头、只写变更）。
- 提交信息里写「大图入队后面板首屏时差」「16MB 稿重建的主线程最大块耗时」前后数字。
- 建议先交 C-1 / C-4 两个接口（可单独一次提交），再交 MEM-08 与同链缺陷，便于其它批次并行。


进度（2026-10-09）：BUG-30 已落地（丢弃改留档 + 读盘回看留档槽 + 新稿落盘清槽，见 `执行回执-汇编-2026-10-09.md（第 p 段）`）；BUG-31 核实为**此前已落地**（恢复侧已有带上限读）。

进度（2026-10-09 第二波）：BUG-36 已落地（清洗收成一份口径 `[\p{C}\p{Z}]`，三处共用，见 `执行回执-汇编-2026-10-09.md（第 r 段）`）；BUG-32 注释补齐；BUG-28 核实为已落地；BUG-08 症状由 MEM-11 消除（取消语义按 L-547 不采纳）。
