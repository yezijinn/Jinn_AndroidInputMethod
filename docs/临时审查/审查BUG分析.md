---
schema: audit-merge/1
doc: 审查 BUG 分析（五份审查件合并）
updated: 2026-10-08
basis: git HEAD 6273494 · 台账水位 L-1197 · 主源码 78 个 .kt · 单测 95 个 .kt
sources:
  - 审查1号.md（第二十二批：符号收藏/排序 + AzureTranslator，6 条发现，中 1 低 5）
  - 审查2号.md（第三十四批：守卫有效性矩阵 + 并发/生命周期 + tools/*.py，高 6 中 11 低 5，推翻 3）
  - 审查3号.md（近期改动：978a6c6..HEAD 八笔提交，新增 2 条低风险，复核无缺陷 8）
  - 审查4号.md（十个修复提交：34 个缺陷点六类归档，全部已修）
  - 审查5号.md（978a6c6..57e3830 八笔提交：R1–R10，误判核查 6 项）
numbering: BUG-01..38 为**未修/在册**条目；已修历史见 §3（保留来源编号，便于回溯）
archived_sources: |
  五份来源件已于 2026-10-08 移出本目录，归档在 `C:\AI_WORKSPACE\BACKUP\audit-docs-20261008\`
  （docs/ 不受版本控制，归档是唯一副本）。本文件是它们的合并版：§1/§2 为逐条详情，
  §3 的已修历史只留一行一条 —— 那 34 条的根因链与修复 commit 在归档原文里。
counts: { open: 38, fixed_history: 34, verified_not_bug: 32, guard_findings: 18 }
anchor_policy: anchor = 文件 + 符号（行号仅供定位，随提交漂移）；状态列已按当前 HEAD 逐条复核
cross_ref: 性能主清单见同目录 内存性能优化.md（MEM-xx）；重叠项在条目里注明，不重复计数
---

# 审查 BUG 分析（五份审查件合并）

五份审查件的定位不同：1 号查**存量功能面**，2 号查**守卫有效性与并发/工具链**，3 号与 5 号查**近期提交引入的缺陷**，
4 号是**十个修复提交的归档与复盘**。合并后按「是否已修」分两半：未修 38 条（§1/§2），已修历史 34 条（§3）。

## 0. 摘要：最该先修的六条

| 序 | 条目 | 严重度 | 为什么排前面 |
|---|---|---|---|
| 1 | `BUG-01` 导入备份时读本机词频失败被当空串 ⇒ 多年学习数据整份覆盖 | 高 | 本批唯一**不可逆数据销毁**级；界面还报「导入成功」 |
| 2 | `BUG-24` 分块落盘 rename 返回值被吞 ⇒ 落盘判据撒谎 | 中 | 判据一旦撒谎，重建时只带令牌、恢复读到旧版或空版 |
| 3 | `BUG-05` 存量重算 check-then-act 不原子 ⇒ 可并发两条全库重写 | 高 | 同时是最容易触发数据库锁异常（`BUG-04`）的路径 |
| 4 | `BUG-22` 大稿在「已恢复、待首帧铺设」窗口再重建 ⇒ 草稿丢失 | 低（方向有害） | 窗口窄但常态可命中（旋转 / 定时换色） |
| 5 | `BUG-06` 导出 / 导入的 `runCatching` 无日志 ⇒ 静默失败且界面报成功 | 中 | 「静默 + 误报成功」比崩溃更难查 |
| 6 | `BUG-08` 词库下载线程持 Activity 不可取消（最长 600s） | 中 | 泄漏整棵视图树，且无法中断 |

## 1. 索引（38 条未修 / 在册）

| id | 来源 | 严重度 | 维度 | 一句话 | 锚点 |
|---|---|---|---|---|---|
| BUG-01 | 2号 A3 | 高 | 数据丢失 | 导入读本机词频失败当空串 ⇒ 整份覆盖，无日志 | `ConfigBackupManager` · 导入分支 |
| BUG-02 | 2号 A2 | 高 | 并发/性能 | `BackgroundIo` 线程工厂无优先级（正解是分池，不是整体降级） | `BackgroundIo.kt:22` |
| BUG-03 | 2号 A1 | 高 | 性能 | 单线程队列被几十 MB 图片拷贝占堵 | `BackgroundIo.kt:22` |
| BUG-04 | 2号 A4 | 高 | 并发/一致性 | 多线程写库未统一同步，锁异常被 `runCatching` 吞 | `ClipboardDb.kt:283/869` |
| BUG-05 | 2号 A5 | 高 | 并发 | 重算闸门 check-then-act 不原子 ⇒ 可双线程全库重写 | `ClipboardController.kt:66-80` |
| BUG-06 | 2号 B7 | 中 | 静默失败 | 导出 / 导入 `runCatching` 无日志，界面仍报成功 | `ConfigBackupManager.kt:308/1008` |
| BUG-07 | 2号 B5 | 中 | 测试有效性 | `substringAfter(A).substringBefore(B)` 不校验后锚点 ⇒ 窗口外溢 | 多处（见 §2.7） |
| BUG-08 | 2号 B9 | 中 | 泄漏 | 下载线程持 Activity、无 `onDestroy` 取消，最长 600s | `DictManagerActivity.kt:748` |
| BUG-09 | 2号 B1 | 中 | 测试有效性 | `SettingsSavePolicyTest` 只查符号不查值（改数值全绿） | `SettingsSavePolicyTest.kt:24/73` |
| BUG-10 | 2号 B2 | 中 | 测试有效性 | `.take(300)` 固定字符窗 ⇒ 状态挪出即从守卫消失 | `ThemeDeferralOverlayTest.kt:28` |
| BUG-11 | 2号 B3 | 中 | 测试有效性 | `MAX_RENDERED_CANDIDATES` 与两个「声称守它」的测试零耦合 | `PinyinKeyboardView.kt:3732` |
| BUG-12 | 2号 B8 | 中 | 数据一致性 | `ClipboardPrefs` 多键非原子读写 ⇒ 半新半旧快照 | `ClipboardCustomizeActivity.kt:133` |
| BUG-13 | 2号 B10 | 中 | 计数一致性 | 导出 / 导入计数与 IME 并发入库互相污染 | `ConfigBackupManager.kt:1047/1070` |
| BUG-14 | 2号 B11 | 中 | 生成端 | `write_asset_text` 空输入产出 1 字节 `"\n"` 而非 0 字节 | `tools/dict_builder/asset_io.py:62` |
| BUG-15 | 2号 B6 | 中 | 测试有效性 | 三处「只查符号存在」的守卫（凭据 / 词库 / 可选包） | 见 §2.7 |
| BUG-16 | 2号 B4 | 中 | 测试有效性 | `PanelTimesTest` 非递归扫描（当前不漏，分包即失效） | `PanelTimesTest.kt:67` |
| BUG-17 | 2号 C1 | 低 | 耗电 | `UpdateChecker` 裸线程无优先级（与性能主清单 MEM-17 同题） | `UpdateChecker.kt:57` |
| BUG-18 | 2号 C2 | 低 | 泄漏风险 | `thumbPool` 核心线程不超时，靠调用点纪律维持关闭 | `GalleryPanelView.kt:114` |
| BUG-19 | 2号 C3 | 低 | 泄漏风险 | 换色节拍器把 Activity 捕进长延时 lambda | `ThemeManager.kt:188` |
| BUG-20 | 2号 C4 | 低 | 工具链 | Python 硬编码反斜杠路径与不关句柄 | `compare_dicts.py:25` 等 |
| BUG-21 | 2号 C5 | 低 | 工具链 | 三个音频脚本「先删后写」，失败即毁已有产物（禁止当高优先） | `consolidate.py:6` 等 |
| BUG-22 | 3号 F1 | 低 | 数据丢失 | 大稿在「已恢复待铺设」窗口再重建：令牌被 `!dirty` 前置挡住 ⇒ 草稿成孤儿 | `CustomDictEditActivity` · `onSaveInstanceState` × `applyDraft` |
| BUG-23 | 3号 F2 | 低 | 文案 | 小稿「已恢复」提示被 `loadSource` 的「已跳过回填」当场覆盖 | 同上 · `finishDraftApply` × `loadSource` |
| BUG-24 | 5号 R1 | 中 | 数据一致性 | 分块路径 rename 返回值被吞，失败也记「已落盘」（**已复核：未修**） | `CustomDictEditActivity.kt:303-314` |
| BUG-25 | 5号 R2 | 中 | 并发 | 分块 rename 与兜底 rename 交错，后完成者定内容 | 同上 · :240-245 × :310-311 |
| BUG-26 | 5号 R3 | 中 | 恢复正确性 | 进程被杀时 `SAVE_TMP` 残留与旧 `DRAFT_FILE` 并存，恢复一律删临时件 | 同上 · 恢复分支 |
| BUG-27 | 5号 R4 | 低 | 主线程 | 兜底路径主线程全量写盘（16M 字符） | 同上 · :243 |
| BUG-28 | 5号 R5 | 低 | 性能 | 恢复对同一文件读两遍（`readText() ?: readText()`）—— 已复核仍在 | 同上 · :372 |
| BUG-29 | 5号 R6 | 低 | 性能/栈 | 分块是同步递归（16M/64K = 256 层）+ 每块 `substring` 与 `toByteArray` 双拷贝 | 同上 · :306/:319 |
| BUG-30 | 5号 R7 | 低 | 数据可追溯 | 恢复慢时编辑框已有输入 ⇒ SKIPPED 直接删旧草稿，旧长文无处找回 | 同上 · `discardPendingDraft` |
| BUG-31 | 5号 R8 | 低 | 边界 | 恢复读文件无上限（E3 的 readCapped 未覆盖到此） | 同上 · :372 |
| BUG-32 | 5号 R9 | 低 | 可维护性 | `draftRevision` 是实例内计数器，比较隐含「同一实例」假设 | 同上 · `onSaveInstanceState` |
| BUG-33 | 5号 R10 | 低 | 可观察性 | 裸线程未命名（更严口径点名 9 处：SettingsActivity 6 / DictManager 1 / JinnIme 2） | 全库 |
| BUG-34 | 1号 R12-01 | 中 | 持久化 | 收藏增删改走 `apply()`，进程突杀可能丢最后一次改动 | `FavoriteSymbolsActivity` · `save()` |
| BUG-35 | 1号 R12-02 | 低 | 口径一致 | 导入容量门槛用「原始长度」，比运行时（归一后长度）严 | `ConfigBackup.kt` · 导入校验 |
| BUG-36 | 1号 R12-03 | 低 | 边界清洗 | 只剥 `\n\t\r`，不换行空格 / 零宽空格等不可见字符仍会被收藏 | `FavoriteSymbolsActivity.addItem` |
| BUG-37 | 1号 R12-04 | 低 | 边界限长 | 限长按 UTF-16 码元，代理对 emoji 被错误限长 | `FavoriteSymbols.serialize` |
| BUG-38 | 1号 R12-05 | 低 | 前瞻记录 | 动态符号被收藏后冻结为字面量（当前 UI 不易触达） | `KeyboardLayouts.favoriteGroup` |

## 2. 条目详情

### 2.1 数据丢失 / 破坏与一致性

```yaml
- id: BUG-01
  src: 审查2号 A3 · 唯一「不可逆数据销毁」级
  status:  已修（2026-10-09 复核：导入分支已拆开两条路径 —— 文件不存在走空串，读取抛异常 `getOrElse` 记 failedStage 并跳过 replaceFromBackup）
  anchor: ConfigBackupManager.kt:1021-1027（导入分支 · 合并本机词频）
  symptom: 磁盘满 / 瞬时 IO 错误 / 权限抖动使 readText() 抛异常 ⇒ getOrNull() 为 null ⇒ orEmpty() 变空串，
    与「文件不存在」被当成同一回事；mergeForBackup 的产物就是包内数据本身，replaceFromBackup 整份替换写盘，界面照报「导入成功」。
  root_cause: 「读取失败」与「文件确实不存在」两条路径被同一个 orEmpty() 合并。
  fix: 拆成两条路径：只有「确实不存在」才允许空串；读取抛异常必须 Diagnostics.e + failedStage = 「本地词频读取失败」并**跳过** replaceFromBackup。
  verify: 把词频文件设为不可读后导入，界面应报失败并且本机词频不变。
```

```yaml
- id: BUG-34
  src: 审查1号 R12-01（中 · 数据丢失型但仅「最后一步」）
  status:  已修（2026-10-09：收藏编辑页写入口改同步落盘 prefs.flush()，失败留痕）
  anchor: FavoriteSymbolsActivity · save() → Prefs.favoriteSymbols setter（androidx edit {} 默认 apply）
  symptom: 用户添加 / 删除符号后进程被系统立即回收，最后一次改动丢失（存储不损坏）。
  root_cause: apply() 不保证立即落盘；编辑页的关键写与普通偏好写走了同一条异步路径。
  fix: 编辑页提交 / 离开（onPause / save()）走 commit()（同步落盘）；其余非关键写保留 apply。
  cross_ref: 与性能主清单 MEM-15 是同一对矛盾的两面 —— **按数据重要性选语义（关键写 commit），按线程规则选位置（commit 不落主线程）**。
  verify: 添加符号后立刻 `am kill`，重启后符号仍在。
```

```yaml
- id: BUG-12
  src: 审查2号 B8（中 · 部分核实）
  status: 已修（2026-10-09 一致快照 + 同锁 + 导入整组单次 commit；见 执行回执-汇编-2026-10-09.md（第 n 段））
  anchor: 读侧 ClipboardCustomizeActivity.kt:133-142 / ClipboardPanelView.kt:427；写侧 ClipboardPrefs.kt:172-178
  symptom: 页面读到「半新半旧」快照；用户此时点保存会把旧值写回，抵消刚导入的配置（maxTotalMb / favoriteBytesCapMb 这类联动参数尤其容易不自洽）。
  root_cause: 读侧逐键读 8 个 key，写侧逐键 apply，二者不在同一快照上。
  fix: 在 ClipboardPrefs 里加 @Synchronized 的 snapshot()，读侧一次性取不可变快照；导入侧复用已有的整组 commit 口径。
  verify: 导入后立刻打开定制页，看各字段是否同批生效。
```

```yaml
- id: BUG-13
  src: 审查2号 B10（中 · 部分核实）
  status: 已修（2026-10-09 计数改按本次插入的 id 复查；导出重试耗尽改为可见的「快照可能不完整」；不做「导入期间禁止入库」的闸门。见 执行回执-汇编-2026-10-09.md（第 o 段））
  anchor: ConfigBackupManager.kt:1047/1070（before = db.count() … net = count - before）· :462-468（exportStamp 重试）
  symptom: 导入 / 导出期间 IME 仍在监听剪贴板照常入库 ⇒ 摘要「新增 N 条 / 跳过 M 条」数字虚高或错账；
    导出重试耗尽后采用可能已位移的快照，只留一条 W 而不影响「导出成功」的界面结论。
  root_cause: 计数与快照都建立在「期间库不变」的假设上，而采集是常开的。
  fix: snapshot 期用进程级闸门（临时停止采集或 AtomicBoolean）禁止入库，结束后恢复；导出耗尽重试要降级为「导出不完整」的可见结论。
  verify: 导入大包的同时连点复制，看摘要数字与实际条数是否一致。
```

```yaml
- id: BUG-35
  src: 审查1号 R12-02（低）
  status: 已修（2026-10-09 长度闸改比归一后的串；见 执行回执-汇编-2026-10-09.md（第 n 段））
  anchor: ConfigBackup.kt · 导入校验（raw.length > MAX_FAVORITE_SYMBOLS_CHARS）对比 Prefs setter（判归一后长度）
  symptom: 含冗余空白、原始串超限但归一后不超限的备份被整键拒收；同一串经运行时 setter 反而接受 —— 导入与运行时口径不一致。
  fix: 导入校验复用 FavoriteSymbols.parse + serialize 后的归一长度。
  verify: 构造一份「原始超限、归一不超限」的备份，导入应成功。
```

```yaml
- id: BUG-24
  src: 审查5号 R1（中）
  status:  已修（2026-10-09 复核：分块路径块末尾已返回 `renameTo` 结果，不再补字面量 true）
  anchor: CustomDictEditActivity.kt:303-314（enqueueDraftChunk 的 ok 判据）
  symptom: rename 失败也走 `draftWrittenRevision = revision`，onSaveInstanceState 据此只存文件名不存文本，恢复读到旧版或空版。
  root_cause: 同一函数另外两处（:242 兜底写）块末尾是 renameTo 调用、判据正确；分块路径多写了一个 true。
  fix: 去掉字面量 true，让 ok 等于 renameTo 的结果；失败分支（置 -1）已经存在。
  cross_ref: 与性能主清单 MEM-08 同一条链（那条管内存与主线程开销，这条管判据正确性）。
```

```yaml
- id: BUG-25
  src: 审查5号 R2（中）
  status:  已修（2026-10-09 复核：世代复核与改名已收进 `synchronized(draftLock)`，注释标注 BUG-25）
  anchor: 同上 · 分块 rename（:310-311）与兜底 rename（:240-245）
  symptom: 旧代任务在世代复核通过后、rename 执行前，主线程自增世代并走兜底写；两个 rename 先后完成，后完成者覆盖前者。
    若旧代后赢，Bundle 里记的是新长度、文件是旧内容 ⇒ 恢复走截断提示，新打的字丢了。
  root_cause: 「复核—执行」非原子，窗口在两次 rename 之间。
  fix: 兜底写盘前再复核一次世代；或 staged 文件名带世代，恢复只认最新代。
```

```yaml
- id: BUG-26
  src: 审查5号 R3（中）
  status:  已修（2026-10-09 复核：恢复分支按完整度优先提升 —— SAVE_TMP 先于 TMP，不再一律当垃圾删）
  anchor: 同上 · 恢复分支（SAVE_TMP 一律当垃圾删）
  symptom: 兜底写完 SAVE_TMP、rename 前进程被杀；下次恢复删掉 SAVE_TMP、用旧版 DRAFT_FILE，全程无提示 —— 新稿静默丢失。
  fix: 恢复时若 SAVE_TMP 存在且长于 DRAFT_FILE，优先用它并提示；或兜底写完先 fsync 再 rename。
```

```yaml
- id: BUG-22
  src: 审查3号 F1（低 · 数据丢失方向 · 未入册）
  status:  已修（2026-10-09 复核：续带令牌的前置已去掉 `!dirty`，改成「文件在、且没有更新的已落盘修订」，注释标注 BUG-22）
  anchor: CustomDictEditActivity · onSaveInstanceState（pending 分支）× applyDraft（`if (!dirty) dirty = restoredDirty`）
  symptom: 大稿在「已恢复、待首帧铺设」窗口内再触发重建时，续带令牌支路的前置 `!dirty` 不成立（applyDraft 已把 dirty 置成恢复值），
    而此刻编辑器还是空的 ⇒ Bundle 写入空的内联文本且不带令牌 ⇒ 新实例编辑器为空、草稿文件成孤儿。
  root_cause: 续带令牌的前置条件用错了判据（应看「文件在、编辑器里没有它」，而不是 dirty）。
  fix: ① 前置改为 `pendingDraftFile != null && draftWrittenRevision < 0`；或 ② 把 `dirty = restoredDirty` 推迟到 finishDraftApply 之后；
    ③ 该窗口内宁可写空串也不要丢令牌（两者可并存）。
  cross_ref: 与 L-1190 / L-1196 同族（草稿链状态闸门）；性能主清单 MEM-08 覆盖同一条链的资源开销。
```

```yaml
- id: BUG-23
  src: 审查3号 F2（低）
  status:  已修（2026-10-09 复核：`loadSource` 的跳过分支已按来源分流 —— 只有 `!draftPending && !draftJustRestored` 才写「已跳过回填」，草稿刚铺进来时不再把「草稿在编辑器里」说成用户输入、也不再盖掉「已恢复未保存的草稿」；真回填那条分支会清掉 `draftJustRestored`）
  anchor: 同上 · finishDraftApply（小稿路径）声明「已恢复未保存的草稿」× loadSource 命中 `editor.text.isNotEmpty()` 时声明「已跳过回填：编辑框里已有你输入的内容」
  symptom: 提示把来源说错，且把刚显示的「已恢复未保存的草稿」当场盖掉；小稿每次重建都会命中。
  fix: 回填跳过分支区分「编辑器非空」的来源（草稿恢复 / 用户输入），或让 finishDraftApply 的文案在 loadSource 之后设置。
```

### 2.2 并发与线程

```yaml
- id: BUG-05
  src: 审查2号 A5（高 · 已核实）
  status: 已落地（2026-10-09 核实：reclassifyStarted 原子闸 compareAndSet，失败/停用都放开）
  anchor: ClipboardController.kt:66-80 × JinnIme 的 syncClipboardController（stop 后不清空字段）
  symptom: 设置页把「剪贴板采集」关掉再打开、或配置广播连到两次，且早于首条线程写完 reclassified ⇒
    同时存在两条 jinn-clipboard-reclassify 线程对同一批行并发 UPDATE —— 正是 BUG-04 最易触发的路径；重复全库解密还会把 CPU 拉高到可能被杀。
  root_cause: 「检查 + 置位」跨线程不原子。
  fix: 合成一个 @Synchronized 或 AtomicBoolean.compareAndSet 闸门；失败复位也走同一把锁（参照 PinyinEngine 的既有做法）；
    syncClipboardController 在 stop 时清空字段。
  verify: 快速连点采集开关两次，日志里 reclassify 启动记录只应出现一次。
```

```yaml
- id: BUG-04
  src: 审查2号 A4（高 · 部分核实）
  status: 已落地（2026-10-09 核实：ClipboardDb 里 @Synchronized 共 12 处，覆盖全部改行集的写方法）
  anchor: ClipboardDb.kt:283/869 · 未同步写路径来自 ClipboardController 的重算线程 / 导入线程 / ClipboardCustomizeActivity 的 UI 线程
  symptom: 非 WAL 场景下的多线程写同一 SQLiteDatabase ⇒ SQLiteDatabaseLockedException / SQLiteException，
    而这些异常被各处 runCatching 兜住 ⇒ 表层是「复制静默没保存」「导入静默失败」，无堆栈。
  root_cause: 写方法没有统一监视器；异常处理没有可见性。
  fix: 所有写方法统一 @Synchronized（复用同一监视器）；异常至少落一条 W（与 BUG-06 同一条原则）。
  walfaq: |
    「未启用 WAL」这个前提要分清：targetSdk 34 时 Android 9 起平台默认启用兼容 WAL，普通机型本来就有；
    平台对兼容 WAL 的条件含低内存设备例外，低配机是否真开启以 `PRAGMA journal_mode` 实测为准。
    所以显式 enableWriteAheadLogging 属低配机加固，不是全体修复 —— 本条的主修是**统一同步 + 异常可见**。
```

```yaml
- id: BUG-02
  src: 审查2号 A2（高 · 已核实）
  status:  已修（2026-10-09 核实：`BackgroundIo` 已分池 —— 交互短活留在 `jinn-clipboard-io`（默认优先级，不动），长活走 `runLong` → `jinn-long-io`（后台优先级、单线程保序）；三条长活调用点已全切（`BackgroundIo.runLong` 命中 3 处），与本条「不要给原队列整体降级」的要求一致）
  anchor: BackgroundIo.kt:22-24（线程工厂无 setThreadPriority）
  symptom: 经它跑的重活与前台输入同进程争 CPU（整页 AES 解密、分块全库扫描、16MB 草稿写、几十 MB 图片拷贝）。
  root_cause: 2026-10-07 那轮 setThreadPriority 补齐只扫了具名 `Thread {`，漏了 executor 的线程工厂。
  fix: 分池（见 BUG-03）：交互短活留在原队列维持默认优先级，长活挪去 jinn-long-io 并降后台优先级。
    **不要**给原队列整体降级 —— 它跑的就是交互短活，降级等于把延迟推给前台。
  cross_ref: 与性能主清单 MEM-30 同题（那边有完整拆池方案与三条必须一起挪的长活清单）。
```

```yaml
- id: BUG-08
  src: 审查2号 B9（中 · 已核实）
  status:  已修（2026-10-09 复核归位：MEM-11 落地 —— 下载线程只持进程级引用 + 静态 Handler 收尾，原名「症状已消除」按已修归位）
  anchor: DictManagerActivity.kt:746-756（下载线程体用 filesDir ⇒ 隐式捕获 this；注释自述最长活 600s）
    · :280-312（自定义词库导入线程）· OkHttp 调用 :830
  symptom: 下载途中返回 / 旋转 / 被系统重建 ⇒ 旧 Activity 连整棵视图树被后台线程强引用最多十分钟（泄漏）；
    结果只能靠 handoff 落到新实例，且**无法中断**。
  fix: 保存 OkHttp Call 或取消标志并在 onDestroy 里 cancel()；线程体只持 applicationContext，循环体内检查标志。
    （对照：OpenAiSettingsActivity 已有取消句柄的正确做法。）
  cross_ref: 性能主清单 MEM-11。
```

### 2.3 性能与队列

```yaml
- id: BUG-03
  src: 审查2号 A1（高 · 已核实）
  status: 已落地（2026-10-09 核实：BackgroundIo.longExec 长活池 + 三类长活都已 runLong）
  anchor: BackgroundIo.kt:22 · 长活入队点 GalleryPickActivity.kt:51（copyToCache）/ CustomDictEditActivity.kt:285（草稿分块）· GalleryPanelView.kt:192（SAF 列目录）
  symptom: 首屏查询排在大拷贝之后 ⇒ 面板白屏到 refresh 令牌过期；期间复制入库、词频落盘全部排队，表现为「打字卡 + 剪贴板像坏了」。
  fix: 图片 / 草稿 / SAF 列目录三类长活拆到独立 executor；BackgroundIo 只留 DB 与短 IO；面板首屏查询也可走独立池并设超时。
  cross_ref: 性能主清单 MEM-30（含「三条一起挪」的依赖说明）。
```

```yaml
- id: BUG-27
  src: 审查5号 R4（低 · 本件复核：仍是主线程同步写）
  status: 已落地（2026-10-09 核实：onSaveInstanceState 兜底已走 writeTextChunked 分块）
  anchor: CustomDictEditActivity.kt:243（onSaveInstanceState 兜底路径 `staged.writeText(text)`）
  symptom: 大稿（可达 16M 字符）在系统回调限时内一次性写入 cacheDir，低端机数百毫秒，与系统状态保存时限竞争。
  fix: 兜底同样按 64KB 分块写；或超时前只记长度、恢复时提示。
```

```yaml
- id: BUG-28
  src: 审查5号 R5（低 · 本件复核：两遍读仍在）
  status: 已落地（2026-10-09 核实：只读一次，注释自述「读一次就够（BUG-28）」）
  anchor: CustomDictEditActivity.kt:372（`readText() ?: readText()`）
  symptom: 同目录 rename 替换是原子的，不存在读撕裂；第二遍必败或重复一次十几 MB 的 IO。
  fix: 删掉第二次读；读失败直接记不可读。
```

```yaml
- id: BUG-29
  src: 审查5号 R6（低）
  status: 已落地（此前实现，2026-10-09 本段核实：`writeChunk` 已是 CharBuffer 直编码；续投是入队 trampoline 而非同步递归，不存在爆栈）
  anchor: 同上 · :306（`text.substring(from, end).toByteArray(UTF_8)`）× :319（递归续投）
  symptom: 每块双拷贝（String + byte array）；16M/64K = 256 层同步递归 —— 当前上限下栈够用，日后调大上限先爆栈。
  fix: 改 while 循环；写入用 CharsetEncoder 流式编码，消掉 substring 拷贝。
  cross_ref: 性能主清单 MEM-08。
```

```yaml
- id: BUG-31
  src: 审查5号 R8（低）
  status: 已落地（此前实现，2026-10-09 本段核实：恢复侧已有 restoreLimit 带上限读 + 「过大不铺不删」文案；主清单状态是旧的）
  anchor: 同上 · :372（`file.readText()` 无长度上限）
  symptom: 文件自写上限 16M 字符，但可被外部改大 ⇒ 读进内存无封顶（E3 的 readCapped 收口未覆盖恢复侧）。
  fix: 恢复侧走带上限的流式读，超限按「已截断」口径提示（与 L-1174 的提示一致）。
```

```yaml
- id: BUG-30
  src: 审查5号 R7（低）
  status: 已修（2026-10-09 丢弃改留档 + 读盘回看留档槽 + 新稿落盘清槽；见 执行回执-汇编-2026-10-09.md（第 p 段））
  anchor: 同上 · applyDraft 的 SKIPPED 分支 → discardPendingDraft
  symptom: 恢复慢时编辑框已先有输入 ⇒ 旧的大草稿被直接删除，用户只剩刚打的几个字，无处找回。
  fix: SKIPPED 时把旧草稿改名留档一份（只留最新一份，天然防堆积）并记长度。
```

```yaml
- id: BUG-17
  src: 审查2号 C1（低）
  status: 已落地（2026-10-09 核实：jinn-update-check + 后台优先级 + ConnectivityManager 判据）
  anchor: UpdateChecker.kt:57（裸线程、无 setThreadPriority）
  symptom: 设置页一打开即可能触发自动检查；与 A2 同源、量级小。
  fix: 复用共享队列/统一入口（性能主清单 MEM-17 里还含 unmetered 门控）。
```

```yaml
- id: BUG-18
  src: 审查2号 C2（低）
  status:  已修（随 MEM-07 落地：`GalleryPanelView.onDetachedFromWindow` 里 `thumbPool.shutdownNow()` 自保，不再只依赖重建路径的调用点纪律）
  anchor: GalleryPanelView.kt:114（thumbPool，core 线程不超时）
  symptom: 两条重建路径都覆盖了 shutdownNow（含框架自己调 onCreateInputView 那条），**未见泄漏**；
    但日后新增「替换视图」的路径每次会漏一条池。
  fix: 挪到 onDetachedFromWindow 自行 shutdown（性能主清单 MEM-07 的第 4 条）。
```

```yaml
- id: BUG-19
  src: 审查2号 C3（低）
  status:  已修（随 MEM-12 落地：`ThemeManager.scheduledRebuildTicker` 里 `WeakReference(activity)`，长延时 lambda 不再强引用 Activity）
  anchor: ThemeManager.kt:187-188（`ScheduledThemeTicker { recreateIfPaletteStale(activity) }`）
  symptom: Activity 被捕进主线程长延时 lambda（最长 24h），属加固项。
  fix: WeakReference<Activity>；与性能主清单 MEM-12/MEM-32 合并改（同码两问题）。
```

### 2.4 错误处理、工具链与可观察性

```yaml
- id: BUG-06
  src: 审查2号 B7（中 · 已核实）
  status: 已落地（2026-10-09 核实：导出 flush 已 onFailure、词频读失败即中止并写 lastError、两处 trimTo 有兜底）
  anchor: ConfigBackupManager.kt:308（`runCatching { UserFrequency.flush() }` 无 onFailure）· :311（读 freqText 的 getOrNull().orEmpty() 无日志）· :1008（trimTo 的 runCatching 无 onFailure）
  symptom: flush 失败时导出包里是**旧词频**，用户毫不知情；trimTo 失败时上限没生效，注释自己写了后果却没有日志也不进 failedStage ⇒ 界面报成功。
  root_cause: 项目约定的「打日志后回退，绝不静默吞异常」在这几处没执行。
  fix: 两处补 onFailure（至少 W）：前者计入导出失败阶段或提示「词频未包含」，后者写进 failedStage。
  extra: 全仓空 onFailure 只有两处（JinnIme / SearchPanelView 的 hideSoftInputFromWindow 失败静默 ⇒ 系统键盘收不回），可一并补。
```

```yaml
- id: BUG-14
  src: 审查2号 B11（中 · 生成端 · 本件复核：仍未改）
  status: 已落地（2026-10-09 核实：write_asset_text 空文本 SystemExit）
  anchor: tools/dict_builder/asset_io.py:62-69（write_asset_text）
  symptom: 空文本不满足 endswith("\n") ⇒ 变成 "\n" ⇒ 资产不是 0 字节而是 1 字节空行；生成器一旦产出空集合，资产照常生成且表面成功，
    Kotlin 侧按行拆分得到一个空字符串词条。
  root_cause: 入口没有对空 / 纯空白文本显式报错。
  fix: 空输入直接 `raise SystemExit`（与「空产物必须炸」的生成器契约一致）。
  todo: 施工前先验证 Kotlin 侧读这四个资产处是否有 filter { it.isNotBlank() }（若有则降为低）。
```

```yaml
- id: BUG-20
  src: 审查2号 C4（低 · 工具链）
  status: 已修（2026-10-09：compare_dicts.py 五处拼接改 os.path.join；build_thuocl_pinyin.py 的 BASE 改按脚本位置上溯推导；见 执行回执-汇编-2026-10-09.md（第 t 段））
  anchor: compare_dicts.py:25（`open(out + r'\pinyin_phrases.txt')` 反斜杠硬编码，跨平台必崩，且未指定 newline=''）· convert_rime_ice.py:146 · asset_io.py:24/26（open(...).read() 不关句柄）
  fix: 改 os.path.join / pathlib；用 with 或 Path.read_text(encoding='utf-8')。
```

```yaml
- id: BUG-21
  src: 审查2号 C5（低 · 工具链）
  status: 未修 · **禁止当高优先**
  anchor: consolidate.py:6 · relocate.py:28/95（`shutil.rmtree(RK)`）· get_mixkit.py:9
  symptom: 脚本开头先清空目标目录，后续步骤失败（ffmpeg 缺失、写盘失败）时已有产物全毁且退 0 不留痕。
  fix: 先写 .tmp 目录再原子换名，或前置 .bak。
  why_low: 它们是一次性搬运脚本，不在 CI 或常规构建链路上，不构成运行期风险（主代理实测降档，禁止排到 A 类前面）。
```

```yaml
- id: BUG-32
  src: 审查5号 R9（低）
  status: 已办（2026-10-09 注释写明「禁止跨实例比较」；注：`TestSources.codeOf` 会剥注释，纯注释改动无源码钉）
  anchor: CustomDictEditActivity · draftRevision / draftWrittenRevision
  symptom: draftRevision 是实例内计数器，重建后从 0 起；比较只发生在同一实例内，当前成立，
    但一旦将来把 revision 持久化或跨实例比较，归零即误判「文件即最新」。
  fix: 注释写明「实例内单调，禁止跨实例比较」；或换成时间戳 + 长度二元组。
```

```yaml
- id: BUG-33
  src: 审查5号 R10（低 · 可观察性）
  status:  已修（2026-10-09：全库只剩 4 处未命名，已逐个补名 —— `jinn-dict-read` / `jinn-dict-save` / `jinn-crash-logcat` / `jinn-optdict-merge`；并补守卫「后台线程都要有名字」，用括号配对定位线程 lambda 的收尾。注：本件原先记的「SettingsActivity 6 / JinnIme 2 / DictManager 1 未命名」是旧账 —— 这些早在同批迁移中命名过，收尾形态是 `.apply { isDaemon = true; name = "jinn-…" }`，逐行 grep `Thread {` 看不到它）
  anchor: 全库裸 `Thread {`；点名：SettingsActivity 6 / DictManagerActivity 1 / JinnIme 2
  measured: 本件实测 —— `Thread {` 字面形态共 33 处（SettingsActivity 12 / CustomDictEditActivity 6 / DictManagerActivity 4 / JinnIme 2
    + 9 个文件各 1 处）；`setThreadPriority` 精确 19 处；`startDraftRestore` 的 jinn-draft-restore 已命名。
  fix: 逐个补 `name = "jinn-xxx"`；把「名字 + 优先级」收成一个 backgroundThread(name) 入口。
  cross_ref: 性能主清单 MEM-33。
```

### 2.5 边界与功能面（符号收藏）

```yaml
- id: BUG-36
  src: 审查1号 R12-03（低 · 与 L7 同族只防一半）
  status: 已修（2026-10-09 清洗收成 FavoriteSymbols.clean 一份口径，字符类 [\p{C}\p{Z}]；见 执行回执-汇编-2026-10-09.md（第 r 段））
  anchor: FavoriteSymbolsActivity.addItem（`raw.trim().replace(Regex("[\n\t\r]"), "")`）× FavoriteSymbols.parse（`?.trim()`）
  symptom: trim() 只去 ASCII ≤ 0x20 空白，不去不换行空格 \u00A0、零宽空格 \u200B、表意空格 \u3000 等；
    用户粘贴「看起来是空格」的不可见字符会通过校验被收藏并上屏，产生「按下像没反应」的空槽键。
  fix: 清洗覆盖 \p{C}（所有控制/格式字符）与 Unicode 空白。
```

```yaml
- id: BUG-37
  src: 审查1号 R12-04（低 · 设计选择）
  status:  已修（2026-10-09：限长改按码点数 withinLimit，写入与解析同口径）
  anchor: FavoriteSymbols.parse / append（`s.length <= MAX_CHARS`，MAX_CHARS = 8）
  symptom: String.length 是码元数，一个 astral emoji = 2 码元 ⇒ 5 个 emoji（10 码元）被拒，视觉仅 5 字符。
  fix: 改用 codePointCount(0, s.length) <= MAX_CHARS（parse 与 append 同口径）。
```

```yaml
- id: BUG-38
  src: 审查1号 R12-05（低 · 信息/前瞻）
  status: 当前不触发（UI 只允许自由键入，不易触达带私用区标记的 token）
  anchor: KeyboardLayouts.favoriteGroup（直接把字符串铺到键位，不经 DynamicSymbols.expand）
  note: 收藏存的是字面内容（优点：被引源被删不会变空/崩溃）。若日后支持「从符号键长按收藏动态符号」，
    收藏时需先 expand，或输出路径接 DynamicSymbols，否则会输出字面名甚至私用区字符。
```

### 2.6 测试守卫失效（防线自身是坏的）

> 口径：对每个「源码钉」做三类变异脑补 —— 删实现 / 改成注释 / 改数值。只要有一条变异能让测试仍绿，该守卫即对该变异无效。

```yaml
- id: BUG-07
  src: 审查2号 B5 / S2（中 · 系统性）
  status:  部分已修（2026-10-09：花括号配对提取收敛到 TestSources.blockAfter，四处私有实现已并掉三处；其余锚点随轮次替换）
  anchor: CustomDictsTest.kt:147/702/730/822 · ConfigBackupZipTest.kt:509 · IndexCacheLifecycleTest.kt:265/297
    · RecentFixesRegressionTest.kt:3763/3804/3819 · BuildScriptContractTest.kt:26
  symptom: `substringAfter(A).substringBefore(B)` 在 B 不存在时返回整串剩余，而各地写的「锚点失效」断言（body.isNotEmpty() && body.length < src.length）
    只要 A 在文件里出现过就恒真 ⇒ 窗口实际吃到后面方法甚至文件末尾；删掉被钉的实现后，同文件后面任一方法出现同名字符串，该钉仍绿。
  fix: 每处补 `assertTrue("后锚点失效", B in src)`；或统一换成花括号配对的 blockAfter（现存的四份私有实现应收敛进 TestSources）。
```

```yaml
- id: BUG-09
  src: 审查2号 B1 / S3（中）
  status:  已修（2026-10-09：两个配置页的防抖常量补值域钉 200..5000ms）
  anchor: SettingsSavePolicyTest.kt:24（`"AUTOSAVE_DEBOUNCE_MS" in src`）· :73（`sp.getInt(KEY_FAV_MAX_ITEMS, MAX_FAV_ITEMS_CAP)`）· :26/:28（.take(600)/.take(900)）
  symptom: 只查符号不查值 ⇒ 变异「改数值」完全放行：AUTOSAVE_DEBOUNCE_MS = 800L → 0L（防抖消失，每次按键都写盘）、收藏上限任意改大改小 → 全绿。
    而收藏软上限这条守护的正是「默认值不得比历史行为更紧」（L-980），值被改恰恰是唯一会破坏它的方式。
  fix: 对 AUTOSAVE_DEBOUNCE_MS 补值域钉（取值后断言落在 200..5000）；.take(N) 换成块边界。
```

```yaml
- id: BUG-10
  src: 审查2号 B2 / S4（中）
  status:  已修（2026-10-09：两处窗口改「锚点断言 + 空行边界」与「花括号配对」，并加了长度校验）
  anchor: ThemeDeferralOverlayTest.kt:28-31（`.substringAfter(...).take(300)`）· :45-47（`.take(900)`，且无锚点存在性断言）
  symptom: 四类状态（含 passwordPad）必须全部落在 300 字符窗内才被检查；合法重排布尔子句即可让某状态「从守卫里消失但测试仍绿」。
  fix: 改花括号配对取整块；至少把 .take(300) 换成块边界 + 加锚点存在断言。
```

```yaml
- id: BUG-11
  src: 审查2号 B3 / S5（中）
  status:  已修（2026-10-09：两处都改为从源码取 MAX_RENDERED_CANDIDATES，并断言渲染路径确实按它截断）
  anchor: PinyinKeyboardView.kt:3732（= 36）与使用点 :2316；测试侧 CandidateCountBoundTest.kt:13（仅 KDoc 提及）、CandidateRowsTest.kt:53（注释抄字面量 36）
  symptom: 两个「声称守 MAX_RENDERED_CANDIDATES」的测试都不取值 ⇒ 删掉 :2316 的 take → 全绿；36 改成 8 → 全绿（唯一真正取值的是 RecentFixesRegressionTest.kt:815 的正则）。
  fix: 两处都改为从源码 Regex 取值再喂给自己的计算，不要抄常量。
```

```yaml
- id: BUG-15
  src: 审查2号 B6 / S6（中 · 部分核实）
  status:  已修（2026-10-09：三处都加了作用域/取值/顺序钉 —— FLAG_SECURE 必须落在 onCreate 内并设到窗口上、编辑页冻结必须在后台保存之前且恢复在其后、可选包每个包必须同时有 Gitee 与 GitHub 两个下载源）
  anchor: CredentialStorageTest.kt:94-98 · CustomDictsTest.kt:511-513 · OptionalDictMergeTest.kt:133-149
  symptom: 三处「只查符号存在」：FLAG_SECURE 判据不限作用域、冻结/恢复无顺序约束、可选包元数据只查非空 ⇒ 换 URL / 改 startupSec / 写错文案都能全绿。
  fix: 分别改为块内钉、加 index 顺序约束（freeze 必须在 async 之前）、与下载 URL 清单三向对拍。
```

```yaml
- id: BUG-16
  src: 审查2号 B4（中 · 主代理实测降档）
  status:  已修（2026-10-09：`PanelTimesTest` 的目录扫描改 `walkTopDown()` 递归，判据从「逐行 contains」改成「在整份源码上取到括号配对的实参列表再判」—— 多行调用 `SimpleDateFormat(\n PATTERN,\n Locale.US)` 原先既不报也不红，现在两种写法都判到）
  anchor: PanelTimesTest.kt:67-71（`dir.listFiles()` 只扫顶层）· :79（行级判据）
  symptom: 主源码目录当前无子目录（78 个 .kt 全在顶层）⇒ 此刻覆盖完整；一旦有人建分包目录，覆盖即刻消失且无告警。
    另 :79 只认同一物理行，多行调用形式不命中 ⇒ 属误红方向，危险在于会诱使后人放宽判据。
  fix: 改 dir.walk() 递归并显式覆盖多源码集；:79 改为「定位调用起点后取到分号闭合再判」。
```

## 3. 已修历史（保留来源编号以便回溯）

审查4号归档的**十个修复提交、34 个缺陷点**（全部已修，此处只留索引；根因与修法见该件正文）：

| 类 | 条目 | 一句话 |
|---|---|---|
| 数据丢失/破坏（7） | A1 词库保存被拒却删既有草稿（L-1084）· A2 导入静默删可用凭据（L-1067）· A3 剪贴板导出漏条目且误报成功（L-1085）· A4 收藏单页损坏整份回退（L-1167）· A5 待插图片静默丢一张（L-1041）· A6 收藏超容量静默丢弃（M5）· A7 大稿进实例状态崩溃（L-1169） | 共同画像：出错路径无提示，「静默 + 误报成功」比崩溃更隐蔽 |
| 状态丢失/生命周期（6） | B1 草稿不跨重建（L-1163）· B2 历史页五项状态（L-1165）· B3 收藏对话框输入（L-1136）· B4 明文临时 zip 被误删（L-1086）· B5 勾选集未按新库裁剪（L-1171）· B6 页码被归零（L-1172） | 全部与 recreate 相关（主题节拍器让重建成为常态） |
| UI/交互/提示（10） | C1 描边被抹成实色（M1）· C2 厚度色同源（L-1162）· C3 方向面板换肤半屏旧配色（M3，根因是**错误注释**）· C4 搜索框退格豆腐块（M4）· C5 凭据提示不撤回（L-1054）· C6 删除/收藏切换弹回第 1 页（L-1175）· C7 兜底截断无标记（L-1174）· C8 图库格子读屏同名（L-1164）· C9 确认框无防重入（L-1165 伴生）· C10 大稿恢复卡 18 秒（L-1173） | C3 值得单列：错误注释以「知识」身份长期阻止了正确修复 |
| 网络/API（3） | D1 Gitee 翻页参数失效（L-1052）· D2 tagger 用户名当标签名（L-1053）· D3 Azure 404 分类错误（L-1126） | D1 的潜在后果是永久「已最新」且不自愈 |
| 资源/权限（5） | E1 目录授权只取不还（L-1037）· E2 资产 BOM 首项失效（L-1156）· E3 音节表无界分配（L-1170）· E4 收藏解析不过滤空白/超长（L7）· E5 草稿临时文件残留（L-1176） | E3 的 readCapped 未覆盖恢复侧（见 BUG-31） |
| 测试守卫/文档（3） | F1 皮肤自检「实现自证」（L-1140）· F2 功能面板序号「文档自证」（L-1146）· F3 文档检查单向（L-1152） | 修法是「测试独立复算 + 故意违规触发」双轨 |

其余已修 / 已核验：
- 审查3号复核确认无缺陷 8 条：草稿分块（块间世代作废、代理对不劈开）、同步补写走临时名、铺完才删、读盘移后台 + 降优先级、onDestroy 无条件撤去抖、线程优先级补齐、图库线程工厂包装、守卫改造本身。
- 审查5号 §0.1 映射：R7 → L-1194 簇（线程命名同族）；R8 → L-849 同源语义；R1-R6 / R9 / R10 未入册。
- 审查2号已核查未见异常：`Executors.` 只有三处、无 `submit()` 吞 Future、凭据缓存用并发容器、`UserFrequency` 锁序一致、无文件 TOCTOU、`onDestroy` 收尾完整（唯一遗漏是 BUG-05 提到的字段未清）。

## 4. 误判与排除（不要重复提）

```yaml
- id: X-01
  claim: 「PanelTimesTest 全项目扫描现已漏覆盖」（子代理判中）
  source: 审查2号（本批 S7 / B4）
  verdict: 推翻
  reason: 主源码目录当前无任何子目录，覆盖率完整；只属「分包后失效」的潜在风险。
    禁止按「存在 SimpleDateFormat 泄漏的正确性缺陷」去改实现代码 —— 该修的只是测试自身的扫描面。
- id: X-02
  claim: 「SegmentCliffTest 判整体无效」
  source: 审查2号 S7
  verdict: 推翻
  reason: 仅 :85 一条永真断言（`candidates.size >= 0`）；同文件 :69 与 :86 是真判据，另有结果等价性兜底。只需删 :85，不要整体重写。
- id: X-03
  claim: 「三个音频脚本正在毁数据，优先修」
  source: 审查2号 C5
  verdict: 推翻优先级
  reason: 一次性搬运脚本，不在 CI / 常规构建链路上（见 BUG-21 的 why_low）。
- id: X-04
  claim: 高代理项退位 end-- 会追上 from / 线程降级位置不对 / draftRevision 重建归零有跨实例比较 / 1391d22 不是停用守卫 / 新断言用带空默认的 substringAfter 会放大断言范围 / _r4.b64 残留
  source: 审查5号第五节（6 项误判核查通过）
  verdict: 全部排除（逐条有反证，见该件原文）
- id: X-05
  claim: 引用 id vs 内容 / 排序下标越界 / 旋转重读与通知 / 两处是否共享同一份 / 读取损坏退路 / 后台保存竞态 / 主题图标 / Azure 计费上限·429·key·取消看门狗
  source: 审查1号 §9（10 项排除记录）
  verdict: 全部排除（有反证）；其中「收藏存字面内容」的副作用已作为 BUG-38 记录
- id: X-06
  claim: AzureTranslator 404→AUTH 是缺陷
  source: 审查1号 R12-06
  verdict: 实锤为**修复正确**（认证文案点着「密钥与区域」，归 AUTH 才指向真正要改的字段）；region 允许为空是有意设计
```

## 5. 台账对照与入册建议

- 水位：`id_range: L-01..L-1197`（审查2号 / 审查3号 基准）。**入册前重新核对** `.wwlia-handoff/ledger/index.md` 的最大编号。
- 已有对应：审查3号 的 F1/F2 与 `L-1189`…`L-1197` 同簇（草稿链状态闸门），可与 `L-1177` / `L-1181` / `L-1190` / `L-1196` 一并收口；审查5号 的 R7/R8 已注明与 L-1194 / L-849 的关系。
- 建议落册（原件的建议汇总）：`BUG-01`（A3）落 `medium`（数据销毁型）；`BUG-34`（R12-01）落 `medium`；其余落 `low`。
- 每条入册都要**同时**加索引行与详情块（只加一边会被 `DocsReferenceTest.在册条目必须落在它声明的分册` 判红）。

## 6. 测试守卫有效性总表（审查2号产出）

| 档 | 数量 | 处置 |
|---|---|---|
| 已核实有效，可直接跳过 | 21 | BackupRulesTest / BuildToolGatesTest / ClipboardKeysetPagingTest / CredentialSaveGuardTest / ExplicitSaveTest / IndexCacheLifecycleTest / IndexMappedParityTest / IndexParityTest / KeyTransparencyTest / MirroredSettingsPagesTest / NetworkPolicyTest / OptionalDictChecksumTest / OptionalDictJunkTest / PageStyleParityTest / PanelRebuildWorkTest / PhraseDictIntegrityTest / RecentChangesParityTest / RuntimeStateSyncTest / SymbolOrderTest / ThemeColorParityTest / UmlautSyllableTest |
| 部分核实，抽查后跳过 | 3 | ClipboardClassifierExtractTest / ClipboardDraftPolicyTest / DiagnosticsSanitizeTest |
| 待复核（据断言密度与源码钉口径推断为有效） | 46 | 清单见审查2号附录；不计入的：ProtocolTest（语音链路，按指令排除）、TestSources.kt（基础设施） |

需要处理的守卫问题都在 §2.6（BUG-07 / 09 / 10 / 11 / 15 / 16）。

## 7. 横向观察与建议顺序

来自五份件的共性观察（合并去重）：

1. **「静默」是最高频的失效模式**：数据丢了不报、导出漏了报成功、提示不随状态更新。修法的共性是给每条静默路径补可见信号（Toast / 状态行 / 诊断日志 + 计数）。
2. **错误注释比缺注释更有害**：C3 的根因是一条描述不存在机制的注释，长期阻止正确修复（本仓还出现过一次：`JinnIme` 把主线程同步写注释成「走 BackgroundIo 不阻塞」）。
3. **重建路径是系统性薄弱面**：状态丢失类缺陷几乎全与 `recreate()` 相关（主题节拍器让重建成为常态而非边缘情况）。
4. **两侧语义拼接出的组合缺陷**：导出写空串 × 导入定义空串为删除（A2）、只传 page × 服务端忽略 page（D1）—— 单看一侧都正常，需要跨边界推演。
5. **「守卫存在」不等于「回归会被抓住」**：F 类 3 条与 §2.6 六条同源；「测试独立复算 + 故意违规触发」可作为仓内守卫的范式。
6. **同一处代码被多套编号指代**：`BackgroundIo`（A1/A2 ≡ 性能主清单 MEM-30 ≡ 另一份意见的 NEW-02）—— 修复时按一套编号检索会漏掉别处的验收口径，**以性能主清单 MEM-30 为准条目**，其余挂同题引用。

建议处理顺序：

```yaml
batch_1:  # 数据安全，先做
  - BUG-01  导入词频读失败（不可逆数据销毁）
  - BUG-24  分块 rename 返回值（判据撒谎）
  - BUG-26  SAVE_TMP 残留优先恢复
  - BUG-25  兜底写前再复核世代
batch_2:  # 并发与泄漏
  - BUG-05  重算闸门原子化
  - BUG-04  写路径统一同步 + 异常可见
  - BUG-08 / BUG-19  下载线程取消、ticker 弱引用
batch_3:  # 草稿链正确性与开销（与性能主清单 MEM-08 同批）
  - BUG-22 / BUG-23  状态闸门与文案
  - BUG-27 / BUG-28 / BUG-29 / BUG-31  主线程写、双读、递归双拷贝、无上限读
  - BUG-30  旧稿留档一份
batch_4:  # 守卫与工具链
  - BUG-07 / BUG-09 / BUG-10 / BUG-11 / BUG-15 / BUG-16  守卫有效性
  - BUG-14 / BUG-20 / BUG-21  生成端与脚本
  - BUG-06  静默失败补日志
batch_5:  # 功能面与卫生
  - BUG-34 / BUG-35 / BUG-36 / BUG-37 / BUG-38  符号收藏面
  - BUG-12 / BUG-13  配置快照与计数一致性
  - BUG-17 / BUG-18 / BUG-32 / BUG-33  小项
```

## 8. 来源完整性与状态说明

```yaml
sources_read: [审查1号.md, 审查2号.md, 审查3号.md, 审查4号.md, 审查5号.md]
completeness: |
  五份件的条目已全部收进本文件：未修/在册 → §1/§2 的 BUG-01..38；已修历史 → §3；
  误判与排除 → §4；测试守卫档位 → §6；横向观察 → §7。原件的编号（R12-xx / A#·B#·S# / F# / R#）保留在每条 src 字段里。
status_basis: |
  状态列按当前 HEAD（6273494）逐条回代码复核，「本件复核」标注的是我实际读过代码确认的部分；
  未标注的沿用原件结论（原件均已注明核实方式与置信度）。
cross_ref: 性能与内存/耗电/热路径的条目在 内存性能优化.md（MEM-xx）；两边重叠项互相标注、不重复计数。
```

