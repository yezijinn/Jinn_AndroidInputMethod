# 从 librime 可以吸收什么（有证据的取舍清单）

**日期**：2026-09-17 ｜ 参考源：`docs/librime-master/`（librime 1.17.0 官方源码，**不入库、不影响构建**，纯参考）
**结论一句话**：真正值得吸收的只有两类 —— **`Prism : MappedFile`（内存映射索引）** 与
**`Match(value, length)` 风格的"不物化字符串"枚举**；而看起来最诱人的**音节图 + DP 分词**，
经实测在本项目会**变坏**，不该吸收（下文有数据）。

---

## 一、值得吸收（按性价比排序）

### P0-1　内存映射设备端索引（对应 `dict/prism.h`: `class Prism : public MappedFile`）
- **现状**：设备端可选包索引 `filesDir/index/*.idx`（实测 34MB）用 `cache.readBytes()` **整块读进堆**（`PinyinEngine.loadOptionalIndex`）。
- **吸收点**：librime 的索引是**内存映射**的 —— `Load()` 即 mmap，零拷贝、页可被内核回收，不占私有堆。
- **做法**：`RandomAccessFile(...).channel.map(READ_ONLY, 0, size)` → `PhraseIndex` 增加一个基于
  `ByteBuffer` 的读取实现（构建路径仍用 `ByteArray`，两处共用同一套偏移/二分逻辑）。
  映射失败时回退 `readBytes()`；`.idx` 只会被覆盖/删除，Linux 下对已映射文件 unlink 是安全的。
- **收益**：堆内省下 ~34MB（本机含可选包 PSS 110MB 的主要构成之一）+ 加载更快（免一次大拷贝）。
- **成本/风险**：约 40 行改动，低风险（有 `IndexParityTest`/`IndexBuilderParityTest` 守卫 + 新增 mmap 路径对拍测试）。

### P0-2　"不物化字符串"的前缀枚举（对应 `Prism::ExpandSearch(view, vector<Match>*)`）
- **现状**：`PhraseIndex.keysWithPrefix` 会把命中的键**全部实例化**（实测 `"ni"` → **6,185 个 String / 2.18ms**）。
  目前 `predict` 的前缀是整词拼音（几十个键）所以**不可达**；上一轮已加"收满上限即停"的安全阀兜住。
- **吸收点**：librime 的 `Match` 只是 `(value, length)` 结构体 —— **枚举代价与字符串长度无关**。
- **做法**：给 `PhraseIndex` 加区间回调 API（`(keyLength, wordsFrom, wordsTo)`），`predict` 按字节做前缀判断，
  只对真正命中的词做一次解码。
- **触发条件**：**仅当决定支持"单字候选预测"**（选「你」→ 预测「你好/你们」）时才必须做，否则维持现状即可。

---

## 二、明确**不该**吸收（含实测数据，避免以后有人再走一遍弯路）

### ✗ 音节图 + DP 分词（`algo/syllabifier.{h,cc}` + `SyllableGraph`）
看起来最像"应该抄"的部分，但实测会变坏：

1. **我们的打分实际等价于「音节最少优先」**：`dictionarySegmentation` 里
   `key = path.joinToString("")` —— path 是输入的**一种划分**，join 后**恒等于输入本身**，
   因此 `hit` 对所有路径相同，分数只差 `-path.size`；又因 `phrasesFor(整串) != null` 是所有路径共有的门禁，
   故最终**只比音节数**（先枚举者胜 = DFS 最长音节优先）。
2. **改成"Σ 每个前缀的命中数"会退化**：因为每个音节边界都会加一项，**切得越碎分越高**。
   我按 librime 的 DP 形式实现了该打分并跑真实词库，结果：
   | 输入 | 现实现 | "Σ前缀命中" DP |
   |---|---|---|
   | `tianqi` | tian-qi | **ti-a-n-qi** ✗ |
   | `beijingdaxue` | bei-jing-da-xue | **bei-ji-ng-da-xue** ✗ |
   | `wangshang` | wang-shang | **wang-sha-ng** ✗ |
   （11 个语料里 5 个变坏，还会切出 `ng` 这种鼻音碎片。）
3. **根因**：librime 的音节图是为了处理**拼写歧义**（同一音节的多套拼写、可信度排序、模糊音），
   其 DP 的目标函数是"最大可信度路径"；而我们 26 键全拼只有一张固定音节表，
   目标其实是"最长音节优先"（等价于**最少音节数**），**用不着图与 DP**。
- **结论**：保持现实现；只修**文档**（下面的 P0-3）。

### ✗ 双数组 Trie（`dict/prism.cc` 的底层结构）
我们目前是"排序键区 + 二分查找"：实测单词查找 ~0.5µs，而**加载耗时 100% 被 xz 解压支配**（索引 1.70s）。
换成 double-array 只会让"已经不慢的查找"更快，收益 < 风险，不做。

### ✗ 引擎流水线（`gear/`：processors → segmentors → translators → filters）
架构上确实更干净（每段职责单一、可单测），但本项目 `JinnIme` + `PinyinKeyboardView` 已紧耦合 1700+ 行，
迁移属 XL 规模、且会与"禁改语音链路"的既有约束交错。**列为长期方向，不作为本轮吸收项。**

### ✗ 代数 / 计算器（`algo/algebra.cc`、`calculus.cc`）
已于同日**逐条核对并对齐**（见 `gen_shuangpin_tables.py` 头部注释），无需再吸收。

---

## 三、可作为"功能"而非"代码质量"吸收的方向（供决策，不属本轮）

| 方向 | 对应 librime | 用户价值 | 说明 |
|---|---|---|---|
| 用户词频学习 | `dict/user_db.cc`、`user_dictionary.cc`、`PresetVocabulary` | 高（越用越准） | 我们目前零学习；需新增存储 + 学习/衰减策略 |
| 候选过滤器流水线 | `gear/filter_commons.cc`（unique / simplify / reverse_lookup） | 中 | 我们的候选去重/过滤散在 `phrasesFor` 与视图里，可收敛为规则链 |
| 自动纠错 | `dict/corrector.cc` | 中 | 依赖可信度模型，前置是上面的分词/拼写模型 |
| 组件注册表 | `service.cc`（组件按名解析） | 低 | 单应用无需插件化，不建议 |

---

## 四、本轮实际落地的改动

1. **P0-3 修正文档与注释**（零行为变更）：
   - `PinyinEngine.dictionarySegmentation` 的 KDoc 原先声称"返回能拼出最多词库短语的切分"，
     **与实现不符**（见上文分析），且举的例子 `xuni → [xu, ni]` 本身不成立
     （`xun-i` 里的 `i` 不是合法音节，实测 `xuni` **只有 1 种合法切分**）；
   - 一并说明 `MAX_SEGMENT_PATHS = 16` 的**真实作用**：因为最终只比音节数、且 DFS 最长音节优先，
     第一条完整路径通常即最优；上限只是防御性措施，**不是**"截断候选路径导致选错"的隐患所在
     （实测 14 个常见语料里只有 `jintiantianqi`（18 种切分）超过上限）。
2. P0-1 / P0-2 记为**待办**（P0-1 收益明确、可独立一轮做；P0-2 需先有"单字预测"这个功能需求）。
