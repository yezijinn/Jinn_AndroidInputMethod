# APK 体积结构分析

- 样本（**历史实测，2026-09-25**）：`app/build/outputs/apk/release/app-release.apk`，5,225,373 B（4.98 MiB），versionCode 20260925
  - ⚠ 此为 2026-09 分析的当时样本，非现行体积；现行实测 3,785,691 B（3.61 MiB，2026-12-05），见 `AGENTS.md`「APK 体积」节。本文的拆解方法、压缩参数穷举与 v3 格式方案仍有效，但涉及具体体积的绝对值须以 `AGENTS.md` 为准。
- 方法：解包统计条目压缩后体积（APK 内的 deflate/xz 即最终体积）；索引内部按「解 xz 得 15,121,760 B 原始字节 → 分块 → 重压缩」实测
- 压缩口径：除特别说明，均为 `lzma.compress(FORMAT_XZ, filters=[LZMA2 preset=7 lc=4 pb=0])` 一次压缩的完整文件字节数
- 结论数字全部为实测值；标注「估算」者为未实测

## 一、结论速览

1. 体积几乎全在词库索引：`assets/pinyin_index.bin.xz` 占 **85.66%**，其余所有内容合计不到 15%。
2. 索引的 LZMA2 压缩参数**已到极限**：穷举 lc/lp/pb、preset 9e、加大字典、分段独立压缩，收益均在 ±0.2% 内，无一值得采用。
3. 真正的空间在**索引格式本身**：v3 方案（键区 front-coding + 词区去长度表）实测 **−755,428 B（−16.9%）**，APK 降至 4.26 MiB。
4. 第二梯队是纯冗余与格式零头：`hot_phrases.txt.xz` 全量重复（−225,376 B）、三个小文本转 xz（−19,819 B）。
5. 更大的降幅只能靠**产品形态**：把 4 字以上长词拆成可选下载包，APK 可降至 1.54 MiB —— 但总下载量不变（首装与使用分离），且未装扩展包时缺长词整词候选。

## 二、总体构成

APK 文件 5,225,373 B = zip 条目压缩后合计 5,215,663 B + 签名块/中央目录/对齐 9,710 B。

| 条目 / 分组 | 压缩后 B | 原始 B | 占 APK |
|---|---:|---:|---:|
| **assets 合计** | **4,763,494** | — | **91.16%** |
| ├ `assets/pinyin_index.bin.xz` | 4,475,988 | 4,475,988 | **85.66%** |
| ├ `assets/hot_phrases.txt.xz` | 225,376 | 225,376 | 4.31% |
| └ 其余文本 asset（`pinyin_chars.txt` 47,005 + `common_chars.txt` 14,050 + `pinyin_syllables.txt` 718） | 61,773 | 95,066 | 1.18% |
| `classes.dex` | 392,922 | 830,744 | 7.52% |
| `resources.arsc` | 30,020 | 30,020 | 0.57% |
| `res/`（全部布局/绘制资源，已混淆） | 16,373 | — | 0.31% |
| `kotlin/` 元数据（含 `kotlin-tooling-metadata.json`） | 10,744 | — | 0.21% |
| `AndroidManifest.xml` + `okhttp3/` + 其余 26 项 | 10,492 | — | 0.20% |
| 签名块 + 中央目录 + 对齐 | 9,710 | — | 0.19% |

要点：

- 两个 `.xz` 资产在 APK 内**不再被 deflate**（`androidResources.noCompress += "xz"`），其文件体积即 APK 增量。
- `classes.dex` 的 deflate 比 0.47（830,744 → 392,922），已开 R8 `minifyEnabled` + `shrinkResources`；okhttp 的 `publicsuffixes.gz`（41 KB）已被 `packaging.resources.excludes` 排除，是此前唯一的体积余量来源。
- 无 `lib/`（无 native 库），无其它 ABI/语言冗余（`resourceConfigurations = zh-rCN`）。

## 三、索引内部构成（现行 v2）

格式（`PhraseIndex.kt` 头部注释，小端）：

```
magic "JNIH" | version u16=2 | keyCount u32 | keysLen u32 | wordsLen u32 | reserved u32 | srcDigest u64   ← 30 B
keysBlob    : 604,077 个拼音键按字典序裸串联（UTF-8，平均 10.55 B）
keyLengths  : u8  × keyCount
wordsBlob   : 每键词表 `词1|词2|...`（顺序即词频序），共 697,613 词
wordLengths : u16 × keyCount
```

| 段 | 原始 B | 单独压缩 | leave-one-out 边际 | 占索引 |
|---|---:|---:|---:|---:|
| `wordsBlob`（词区） | 6,936,761 | 2,444,616 | 2,444,300 | **54.6%** |
| `keysBlob`（键区） | 6,372,738 | 1,606,636 | 1,606,212 | **35.9%** |
| `keyLengths`（u8 键长表） | 604,077 | 270,740 | 271,028 | 6.1% |
| `wordLengths`（u16 词表长表） | 1,208,154 | 153,960 | 153,672 | 3.4% |
| 头部 + 交互项 | 30 | — | 776 | — |
| **合计** | **15,121,760（14.42 MiB）** | 4,475,912 | — | **4,475,988（实测整包）** |

两种口径差 < 0.02%，可互证。结构事实：

- 平均每键 1.15 个词（604,077 键 / 697,613 词）；半数以上键只有 1 个词，`|` 分隔符仅 93,536 个。
- 键长分布极偏长尾：键长 9~15 的键占键区原始字节 **84.7%**（对应 4 字及以上词的整词全拼键）；键长 2~8 只占 15%。
- 无权重字段（词频序由词表内位置表达）、无字符表、无偏移表 —— 谈不上结构性冗余，唯一的冗余被 LZMA2 吃掉。

## 四、已穷尽的无收益方向

| 尝试 | 结果 |
|---|---|
| `preset 9e`（极端，字典 64 MiB） | −736 B（−0.02%），解压内存与耗时都涨，否 |
| `dict_size` 8 MiB → 16 MiB | 0 变化 |
| `lc` 3/5、`lp` 1/2、`pb` 1 变体 | 全部更差（+0.01% ~ +0.18%），现行 `lc=4 pb=0` 最优 |
| 键区/词区/长度表三段分别独立压缩 | −76 B（-0.002%），无意义 |
| 键长表改差分编码 | +7,704 B（更差） |

结论：**压缩参数层面没有空间**，不要再试。

## 五、可压缩空间

### 5.1 v3 索引格式（最大单项，−755,428 B / −16.9%）

两处改动，都指向「把长度表换成自描述结构」：

1. **键区 front-coding**：每键 `[与上一键的公共前缀长 u8][新增后缀字节][0x00]`，字典序排列下前缀共享大，且 `0x00` 终止符**顺带取代 `keyLengths` 整张表**。
2. **词区换分隔符**：键间用 `\n` 分隔（词内仍用 `|`），**取代 `wordLengths` 整张表**。
3. **稀疏锚点段**：每 256 键一个 `(u32 键偏移, u32 词偏移)`，供解析端定位；块首键编码为 `common=0`（整存），锚点处即可作为解码起点，**零额外数据**。

实测（完整文件一次压缩，含 30 B 头与锚点段）：

| 组成 | v2 | v3 |
|---|---:|---:|
| 键区 + keyLengths | 1,877,376 | **1,162,140**（front-coding，含终止符） |
| 词区 + wordLengths | 2,598,576 | **2,536,768**（`\n` 分隔） |
| 锚点段（BLOCK=256，2,360 项） | — | 18,880 原始 |
| **整包 xz** | **4,475,988** | **3,720,560（−755,428，−16.9%）** |
| 换算 APK | 5,225,373 | **4,469,945（4.26 MiB）** |

锚点块大小是性能/体积旋钮（块内需顺序解码比较键）：

| BLOCK | 锚点项 | 整包 xz | 对 v2 |
|---:|---:|---:|---:|
| 32 | 18,878 | 3,839,192 | −14.2% |
| 64 | 9,439 | 3,774,188 | −15.7% |
| 128 | 4,720 | 3,738,620 | −16.5% |
| **256** | **2,360** | **3,720,560** | **−16.9%** |
| 512 | 1,180 | 3,710,148 | −17.1% |

推荐 BLOCK=256 或 128：块内最多扫 256/128 个键（约 2.8 KB / 1.4 KB 字节比较），体积差仅 0.4%。

代价与风险：

- 解析端需重写：`PhraseIndex.parse`（头/段校验）、`indexOf/lowerBound`（锚点二分 + 块内顺序解码）、`wordsFor`（锚点 + 块内扫 `\n`）、`keysWithPrefix` / `forEachRangeWithPrefix`（区间枚举）、`keyAt`；`expandLengths` 与两张长度表整体删除（顺带省下运行期 2×604k×4 B ≈ 4.8 MB 前缀和数组）。
- 构建端：`tools/dict_builder/build_dict_index.py` 与设备端 `PhraseIndex.build` 同步；`IndexParityTest` / `IndexBuilderParityTest` / `IndexMappedParityTest` 跟进。
- **热路径性能必须复测**：查询由「二分 20 次随机访问」变「锚点二分 12 次 + 块内顺序解码 ≤256 键」，`KeyboardStressTest` 逐键耗时与 `SegmentCliffTest` 是现成守卫。
- 待验证的边界：键区拼音键只含 a-z（`0x00` 安全）、词区词不含 `\n`（构建期需断言，异常即拒绝该数据）。

### 5.2 删除 `hot_phrases.txt.xz`（−225,376 B / −4.31%）

核实结论：**100% 冗余**。逐项比对全量索引：34,515 键、40,000 词，键缺失 0、词缺失 0，且词序（词频序）与索引逐项一致。它的唯一作用是冷启动加速（首装/更新后索引尚未就绪时的可用词表）。

- 收益：−225,376 B。
- 代价：首装 / 词库更新后「首次可用」从约 0.3 s 退化到约 1.7 s（解压 14.4 MB 全量索引）。
- 折中（未实测）：保留裁剪版（如只留 1 万词，约 60 KB），兼顾首启速度与体积。

### 5.3 三个小文本 asset 转 xz（−19,819 B）

| asset | 现（deflate） | 改 xz | 省 |
|---|---:|---:|---:|
| `pinyin_chars.txt` | 47,005 | 36,952 | 10,053 |
| `common_chars.txt` | 14,050 | 4,348 | 9,702 |
| `pinyin_syllables.txt` | 718 | 672 | 46 |
| 合计 | 61,773 | 41,972 | **19,819** |

xz 资产不进 deflate，故表内数字即 APK 增量。改动：`PinyinEngine.loadChars` / `loadCommonChars` / `loadSyllables` 各改用 `XZInputStream`（xz 库已在依赖内，解压 95 KB 文本开销可忽略）。注意文件名需同步为 `.xz` 并更新读取路径常量。

### 5.4 dex 与 kotlin 元数据（估算 −14~22 KB，未实测）

- `classes.dex` 392,922 B（7.52%），已 R8 最小化。可试 `-repackageclasses ''` + `-allowaccessmodification`（减少类名常量与包前缀冗余），按同类项目经验估 **−4~12 KB**；`-keep` 的类不受影响（`JinnIme` / `SettingsActivity` / `MicButton` / `AudioMessage` / `RecognitionMessage` / `LinkState` 均显式保留），但仍需真机回归。
- `kotlin/*.kotlin_builtins` 合计 9,912 B（`kotlin.kotlin_builtins` 5,252 + collections 1,521 + ranges 1,292 + reflect 1,286 + annotation 561），由 kotlin-stdlib 携带，供 kotlin-reflect 使用；本项目无 `kotlin-reflect` 依赖，理论可排除，估 **−10 KB**，需真机回归确认无 `ClassNotFoundException`。

### 5.5 分层拆包（产品决策）

**现状（2026-09-25 核实）**：内置索引**已只含 ≤4 字词**（切包规则 `base = 词长 ≤4 / ext = >4 字`，见 `tools/dict_builder/README.md`）；≥5 字长词已在可选包 `release/dict_ext.txt.xz`（1,894,340 B = 1.81 MiB，184,996 键，词长以 6~10 字为主），装机后由 `OptionalDicts` → `loadOptionalIndex` 合并查询。索引内**没有 1 字词键**（单字由 `pinyin_chars.txt` 承载）。

所以「再拆一层」只能在 ≤4 字词内部动手。按键的**首词字数**分层实测（v3 口径）：

| 内置范围 | 键数（占比） | 内置索引 xz | APK 预估 | 拆出的包 |
|---|---:|---:|---:|---:|
| 首词 ≤2 字 | 65,163 (10.8%) | 429,788 | **1.12 MiB** | 3,290,772（3.14 MiB） |
| 首词 ≤3 字 | 282,633 (46.8%) | 1,621,276 | **2.26 MiB** | 2,099,284（2.00 MiB） |
| 首词 ≤4 字（现状全量） | 604,077 (100%) | 3,720,560 | **4.26 MiB** | — |

（APK 预估 = 5,225,373 − 4,475,988 + 内置索引，未叠加其它项。1 字词组键数 = 0，上表已略。）

必须明确的五点：

1. **总下载量不降**：APK + 拆出包 ≈ v3 全量，只降首装；只有不装扩展包的用户真省流量。
2. **功能降级**：拆掉 4 字词 = 四字成语/专名无整词候选（靠分词剪枝逐段组合），影响面大于拆 3 字词。
3. **与已有 `ext.xz` 的关系**：新包可并入「完整扩展包」（一次下载补齐）或独立成项（`OptionalDicts` 支持多项）。
4. **前置依赖**：拆包必须建立在 v3 格式上（同一解析器），否则要维护两套格式。
5. **「按词频分层」的实测锚点**：高频子集（`hot_phrases` 的 34,515 键 / 4 万词）单独成索引时 v3 = **300,056 B（0.29 MiB）**，APK 约 1.00 MiB —— 但它只覆盖 5.7% 的键、每键只有 1~2 个词，属于极端形态；要按「键频」保留前 N 键（每键词表完整）需在构建期用 rime 权重排序，本次未测（框架见 9.5 形态 C）。

## 六、组合推演（换算后 APK 体积）

| 组合 | APK |
|---|---:|
| 现状 | 5,225,373 B（4.98 MiB） |
| + v3 格式 | 4,469,945 B（4.26 MiB） |
| + 删 hot + 小文本转 xz | 4,224,750 B（4.03 MiB） |
| + dex / kotlin 元数据整理（估算上限） | ≈ 4,205,000 B（4.01 MiB） |
| 改用「≤3 字词内置 + 四字词包」 | 2,370,661 B（2.26 MiB，另需 2.00 MiB 拆出包） |
| 改用「≤2 字词内置 + 三四字词包」 | 1,179,173 B（1.12 MiB，另需 3.14 MiB 拆出包） |

## 七、复测方法

1. 取索引原始数据：`lzma.decompress` 读 `assets/pinyin_index.bin.xz`，得 15,121,760 B（30 B 头 + 键区 6,372,738 + 键长 604,077 + 词区 6,936,761 + 词长 1,208,154）。
2. 按 `keyLengths` / `wordLengths` 切成 604,077 个 `(键, 词表)` 对，即可重排为任意候选格式。
3. 统一用 `preset=7 lc=4 pb=0` 一次压缩完整文件对比；现行资产必须复现 4,475,988 B（已复现，差 0）。
4. APK 侧口径：`.xz` 资产体积即增量；文本资产按 `deflate` 后体积；总账 = 条目和 + 签名/目录（本次 5,215,663 + 9,710）。

## 八、与上一版口头分析的差异（纠正）

| 项 | 上版 | 本次（更正） | 原因 |
|---|---|---|---|
| v3 收益 | −766,696 B（−17.1%） | **−755,428 B（−16.9%）** | 口径补齐：头与锚点段须与主数据同流压缩 |
| 拆包口径 | 「键长 ≤8 = ≤3 字词」 | **按键的「首词字数」分层** | 键长 ≠ 词长：键长 ≤8 里混有 2 字词，与「≤3 字词」键集不等价 |
| 拆包收益 | 「≤3 字词省 3.45 MiB、APK 1.54 MiB、拆出 2.73 MiB」 | **≤3 字词内置 = 1,621,276 B（APK 2.26 MiB，拆出 2.00 MiB）；≤2 字词内置 = 429,788 B（APK 1.12 MiB，拆出 3.14 MiB）** | 换词长口径；补「≥5 字长词已在 ext.xz」「总下载量不变」 |
| 长度表占比 | 9.5% | **keyLengths 6.1% + wordLengths 3.4%** | 补 leave-one-out 口径，与单独压缩互证 |
| 其余 | 85.66% / 7.52% / 4.31%、词区 54.6%、键区 35.9% | 一致 | 复核无误 |

## 九、体积压缩设计方案

### 9.0 批次总览

| 批次 | 内容 | 收益 | 风险 | 前置 |
|---|---|---:|---|---|
| **P0** | v3 索引格式 | −755,428 B | 中（改热路径） | — |
| **P1** | 删 `hot_phrases` + 三个小文本转 xz | −245,195 B | 低 | — |
| **P2** | dex 与 kotlin 元数据整理 | 估 −14~22 KB | 低（需真机回归） | — |
| **P3** | 分层拆包（四字词包 / 三四字词包） | −2.00 / −3.14 MiB | 高（产品形态） | P0 |

每批独立交付、独立回滚，走同一套验收（见 9.6）。

### 9.1 P0：v3 索引格式

#### 9.1.1 目标与不变量

目标：索引 xz 4,475,988 → 3,720,560 B（−755,428 B，−16.9%）；APK 5,225,373 → 4,469,945 B（4.26 MiB）。

不变量（改格式期间必须保持）：

1. 键区顺序 = 键的 UTF-8 字节升序（沿用 v2）。
2. 词表顺序 = 词频降序，语义仍由「词表内位置」表达，不新增权重字段。
3. 查询 API 不变：`of` / `ofMapped` / `wordsFor` / `collectLongerSuffixes` / `forEachRangeWithPrefix` / `keysWithPrefix` / `keyAt` / `size` / `sourceStamp` —— `PinyinEngine` 零改动。
4. 结构不自洽一律 `return null`，绝不抛异常（v2 已有契约，由 `IndexMappedParityTest` 钉住）。
5. 线程安全：对象不可变 + 查询只用局部变量，**不得引入可变的缓存字段**（IME 主线程与后台 merge 并发读）。

#### 9.1.2 段布局

```
偏移               段          宽度
0                  头          30 B
30                 keysFC      keysLen B
30 + keysLen       wordsNL     wordsLen B
+ wordsLen         anchors     anchorCount × 8 B

总长 = 30 + keysLen + wordsLen + anchorCount × 8
anchorCount 必须 == ceil(keyCount / BLOCK)，BLOCK = 256（构建期常量，读取端只校验不自算）
```

#### 9.1.3 头部字段（沿用 30 B 长度，仅换语义）

| 偏移 | 宽度 | 字段 | v3 语义 |
|---:|---:|---|---|
| 0 | 4 | magic | `JNIH` |
| 4 | 2 | version | **`3`**（读到非 3 一律 null，含旧版 v2 缓存文件） |
| 6 | 4 | keyCount | 键数 |
| 10 | 4 | keysLen | 键区字节数 |
| 14 | 4 | wordsLen | 词区字节数 |
| 18 | 4 | anchorCount | 锚点项数（v2 的 `reserved` 位复用） |
| 22 | 8 | srcDigest | 与 v2 同语义（可选包/缓存复用校验） |

读取端校验顺序（全部用 Long 累加，防溢出绕过）：magic → version == 3 → 三个数值 > 0 → `need == capacity` → `anchorCount == ceil(keyCount/256)` → 锚点两列单调不减且落在段边界内。

#### 9.1.4 键区 `keysFC`（front-coding）

```
每条：[prefixLen u8][suffix 字节][0x00]
- prefixLen = 与「前一条键」的公共前缀字节数
- cnt % BLOCK == 0 的条目（块首）prefixLen 必须为 0（整存）→ 锚点处可独立起解
- 键字符集 = a–z（构建期断言），不含 0x00，故 0x00 可安全作终止符
- 解码：key[i] = key[i-1][0 : prefixLen] + suffix
```

实测 1,162,140 B（v2 的键区 1,606,636 + keyLengths 270,740 = 1,877,376 → 省 715,236 B）。

#### 9.1.5 词区 `wordsNL`

```
每条 = 键 i 的词表 `词1|词2|…` + '\n'
- 词内分隔符仍为 '|'(0x7C)；词不含 '|' 与 '\n'（构建期断言）
- 末条也写 '\n' → 扫描规则统一为「从锚点/上一条 \n 之后，到下一个 \n 之前」
```

实测 2,536,768 B（v2 的词区 2,444,616 + wordLengths 153,960 = 2,598,576 → 省 61,808 B）。

#### 9.1.6 锚点段 `anchors`

```
anchor[j] = (u32 keyOffset, u32 wordOffset)   // 各 4 B 小端
- 指向第 j*BLOCK 条键条目（其首个字节 = prefixLen）与第 j*BLOCK 条词表（其首词首字节）
- 不变量：anchor[0] = (0, 0)；keyOffset、wordOffset 均随 j 单调不减
- 2360 项 = 18,880 B（BLOCK=256）
```

块大小是「体积 ↔ 块内扫描长度」旋钮（实测）：BLOCK 32/64/128/256/512 → −14.2% / −15.7% / −16.5% / **−16.9%** / −17.1%。默认 256（块内最多 256 条、约 2.8 KB 字节比较）；若真机性能吃紧，降到 128 只损失 0.4 个百分点。

#### 9.1.7 查询算法（全部局部变量，无共享状态）

```kotlin
// 块内游标：解出某块内第 k 条键（前缀重建），供二分与顺序扫描复用
private fun decodeBlockKey(block: Int, k: Int, bufOut: ByteArray): Int {
    var p = anchorsKeyOffset(block)      // 段内绝对偏移（+ keysStart）
    var len = 0                          // 当前键字节数
    for (i in 0..k) {
        val common = byteAt(p); p++      // 块首必为 0
        var n = common
        while (byteAt(p) != 0) { bufOut[n++] = byteAt(p); p++ }
        p++                              // 跳过 0x00
        len = n
    }
    return len
}

// 二分：锚点粗定位 + 块内顺序解码比较
private fun lowerBound(p: ByteArray): Int {
    var lo = 0; var hi = anchorCount       // 先按「块首键」二分粗定位块
    while (lo < hi) { val mid = (lo + hi) ushr 1
        val len = decodeBlockKey(mid, 0, tmp)
        if (compare(tmp, 0, len, p) < 0) lo = mid + 1 else hi = mid }
    val block = if (lo > 0) lo - 1 else 0  // 目标可能在上一块内
    val n = min(BLOCK, keyCount - block * BLOCK)
    for (k in 0 until n) {                 // 块内顺序解码比较
        val len = decodeBlockKey(block, k, tmp)
        val c = compare(tmp, 0, len, p)
        if (c >= 0) return block * BLOCK + k
    }
    return min(keyCount, (block + 1) * BLOCK)
}

// 词表区间：锚点 + 顺序扫 '\n'
private fun wordsOf(i: Int): Pair<Int, Int> {
    var j = i / BLOCK
    var from = anchorsWordOffset(j)
    var k = j * BLOCK
    while (k < i) { from = nextLine(from) + 1; k++ }   // nextLine = 扫到 '\n'
    val to = nextLine(from)
    return from to to
}
```

- `wordsFor` / `indexOf` / `keysWithPrefix` / `keyAt` 都建立在上面三者之上，签名与返回值与 v2 完全一致。
- `forEachRangeWithPrefix`（生产路径唯一入口）：`lowerBound` 后**顺序推进**（键前缀重建 + 词偏移 `\n` 推进），命中即回调 `(keyByteLen, wordsFrom, wordsTo)`，回调返回 false 即止 —— 与 v2 的提前退出语义一致。
- `collectLongerSuffixes` 不动（只吃 `wordsFrom/wordsTo`）。
- 复杂度：`wordsFor` = 12 次锚点二分（log₂2360）+ ≤256 条块内解码比较 + 平均 ≤256 次 `\n` 扫描；`forEachRangeWithPrefix` 与 v2 同阶（顺序推进）。

#### 9.1.8 构建端（两处必须逐字节一致）

- Python：`tools/dict_builder/build_dict_index.py`（产出 APK asset 的权威实现）—— 写 `version=3`、front-coding、`\n` 分键、锚点段。
- Kotlin：`PhraseIndex.build(lines, stamp)`（设备端为可选包构建）—— 同格式；`IndexBuilderParityTest` 继续以字节级对拍钉住两者。
- 构建期断言清单（违反即失败，不进产物）：
  1. 键严格升序、每字节 ∈ a–z
  2. 词表 ≤ 64 KB、键 ≤ 255 B（沿用 v2 上限）
  3. 词内不含 `|`、`\n`；词非空
  4. 块首条目 prefixLen 写 0
  5. 总长与头部声明一致（构建末尾自检）

#### 9.1.9 改动清单

| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/jinn/inputmethod/PhraseIndex.kt` | 头/段校验、锚点读取、块解码、`lowerBound` / `indexOf` / `wordsFor` / `keysWithPrefix` / `forEachRangeWithPrefix` / `keyAt` 改造；删除 `expandLengths`；`build` 改写 v3；KDoc 格式段落同步 |
| `tools/dict_builder/build_dict_index.py` | 写 v3（含锚点）；`--fixture` 同步产出 v3 fixture |
| `app/src/test/java/com/jinn/inputmethod/IndexParityTest.kt` | fixture 重新生成，断言不变 |
| `app/src/test/java/com/jinn/inputmethod/IndexBuilderParityTest.kt` | 字节级对拍改 v3 |
| `app/src/test/java/com/jinn/inputmethod/IndexMappedParityTest.kt` | mmap vs 堆内；坏文件（截断/版本错/偏移越界）仍返回 null |
| `tools/dict_builder/README.md` | 格式说明 v2 → v3 |
| `PinyinEngine.kt` | **不改**（接口不变），仅确认 `loadOptionalIndex` 对 `ofMapped` 返回 null 会走重建分支 |

#### 9.1.10 测试与门禁

新增用例（`IndexFeatureRegressionTest` 或新建 `IndexV3FormatTest`）：

1. 锚点自洽：随机 20 个下标 i，`keyAt(i)` 等于期望键、`wordsFor(keyAt(i))` 等于期望词表。
2. 边界：`keyCount` 非 256 整数倍（末块不满）、单键索引、`keyCount = 1`。
3. 坏文件一律 null：`anchorCount` 不符、锚点偏移越界/非单调、`prefixLen` 超长（>255）、键区缺 `0x00` 终止符。
4. 构建期拒绝：键含 `A-Z`/数字/`0x00`、词含 `\n`、键未升序。
5. 变异验证（每条闸都必须能变红）：删锚点校验、把 `prefixLen` 当字节长度、`\n` 扫描改成 `|`、块首不写 0。

门禁：`.\gradlew.bat testDebugUnitTest`（现 51 类 / 547 例 + 新增）全绿，`lintRelease` 0 error / 0 warning。

#### 9.1.11 性能验收

- JVM：`KeyboardStressTest` 的 p50/p90/p99 与 `SegmentCliffTest` 与改前同档（回归对比）。
- 真机（PACM00，ROOT 通道安装）：连续输入 20 键（全拼/双拼各一轮）、长词预测、模糊音、候选两行档逐键无明显卡顿。
- 超预算时依次降级：BLOCK 256 → 128（体积 +0.4pp）→ 64（+1.2pp）。

#### 9.1.12 迁移与缓存

- APK 内 asset 与代码同版本发布，无跨版兼容问题。
- 基础索引缓存 `filesDir/index/base.<APK mtime>.idx`：文件名含 APK mtime，升级后自然弃用并由 `sweepStaleBaseCache` 清理。
- 可选包缓存 `filesDir/index/<源名>.idx`：文件名不含版本 —— **依赖「version != 3 返回 null」让旧 v2 缓存自动重建**（实现时必须确认 `loadOptionalIndex` 的 null 分支会重建而不是永久失败；建议在此处补一条 logcat 日志便于核验）。
- 不保留 v2 读取分支（避免双格式维护；回滚走 git）。

#### 9.1.13 风险与回滚

| 风险 | 缓解 |
|---|---|
| 热路径变慢（块内解码） | 块大小可调；块内一次解码；`KeyboardStressTest` + 真机双守卫 |
| 构建脚本与设备端 build 漂移 | `IndexBuilderParityTest` 字节级对拍（既有） |
| 旧缓存未重建导致「可选包失效」 | 9.1.12 的 null→重建路径 + 真机验证（装 ext.xz 后升级 APK，确认词仍在） |
| 回滚 | `git revert` 提交 + 从 git 取回 v2 `build_dict_index.py` 重生成 asset（不保留双格式） |

### 9.2 P1-1：删除 `hot_phrases.txt.xz`（−225,376 B）

- 改动：`PinyinEngine` 中 `loadHotPhrases` 的调用（`load()` 第二段，约 L376）删除；`HOT_PHRASES_ASSET_XZ` 常量删除；asset 删除；`gen_hot_dict.py` 停用（README 注明「已停用」）。
- **保留**：`phrasesByPinyin` 容器与 `loadPhrasesReader(merge = true)`（可选包回退路径仍用）、`dropRedundantHotEntries` 相关逻辑按现状保留或同步精简。
- 冷启动语义变化：删除后首启「可输入」时刻 = 全量索引解压 + 落盘 + mmap 完成（约 1.7 s），而非现在的 0.3 s。
- 真机验收：`su -c 'rm -rf <filesDir>/index'`（或重装）后冷启动计时，测「输入法弹出 → 首字上屏」耗时；若 >2 s 且不可接受，改用折中档：保留 N=10,000 词的裁剪版 hot（体积约 60 KB，需重跑 `gen_hot_dict.py -n 10000` 并复测）。
- 判据：`HotDictMergeTest` 若因删除 hot 而失去意义，改为只覆盖可选包 merge 语义（不得留空断言）。

### 9.3 P1-2：三个小文本 asset 转 xz（−19,819 B）

- 生成：用 `lzma`（`preset=7, lc=4, pb=0`）一次性压缩，产出 `pinyin_chars.txt.xz` / `common_chars.txt.xz` / `pinyin_syllables.txt.xz` 入库，删除原 `.txt`；`noCompress += "xz"` 已有，无需改 Gradle。
- 读取端：`PinyinEngine.loadChars` / `loadCommonChars` / `loadSyllables` 由 `assets.open(name)` 改为 `XZInputStream(assets.open(name + ".xz"))`（xz 库已在依赖）。
- 等价性守卫（新增 JVM 用例）：解压后逐字节等于旧文本；并断言关键规模（常用字 6,500、合法音节 422、单字表 17,117 字符 / 414 音节行）。
- 风险：`common_chars` 在启动早期读取，解压 19.8 KB → 约 1 ms，可忽略。

### 9.4 P2：dex 与 kotlin 元数据（估算 −14~22 KB，需实测）

- `app/proguard-rules.pro` 追加：`-repackageclasses ''`、`-allowaccessmodification`（`-keep` 名单不变）。
- `app/build.gradle.kts` 的 `packaging.resources.excludes` 追加 `kotlin/*.kotlin_builtins`（或无反射需求时精确排除 5 个文件）。
- 验收：JVM 门禁全绿 → 真机走查（启动、设置页、导出/导入、剪贴板、皮肤、符号、可选词库）→ logcat 无 `ClassNotFoundException` / `NoClassDefFoundError`。
- 判据：`apkanalyzer dex packages <apk>` 的 TOTAL 或 zip 条目 `classes.dex` 压缩后体积对比；两项分别验证、分别回滚（收益小，任何异常直接放弃对应项）。

### 9.5 P3：分层拆包（产品决策）

形态与收益（v3 口径，详见 5.5）：

| 形态 | 内置索引 | APK | 拆出包 |
|---|---:|---:|---:|
| A：拆「四字词」 | 1,621,276 B | 2.26 MiB | 2,099,284 B（2.00 MiB） |
| B：拆「三四字词」 | 429,788 B | 1.12 MiB | 3,290,772 B（3.14 MiB） |
| C：按词频分层（保留高频前 N 键） | 待测（锚点见下） | 极端形态约 1.00 MiB | 待测（需构建期用 rime 权重排序键） |

形态 C 的实测锚点：现成的高频子集（`hot_phrases` 34,515 键 / 4 万词，覆盖全部键的 5.7%）单独成索引时 v3 = 300,056 B，折合 APK ≈ 1.00 MiB。注意它不是可直接采用的方案 —— hot 子集**每键只保留 1~2 个高频词**，候选多样性远低于现状；要按「键频」分层且保留每键完整词表，需在构建期用 `docs/rime-ice` 的权重排序键后切分，收益曲线待测（可复用本次的 v3 分层脚本）。

复用链路（无需新机制）：

1. `OptionalDicts.ALL` 新增条目：`fileName`（如 `dict_4char.xz`）、`name` / `descLines`（设置页文案）、`sizeMb`、`startupSec`、`urls`（双端 Release 地址）、`checksum`（未压缩文件 SHA-256）。
2. `DictManagerActivity` 自动列出、下载、校验、安装到 `filesDir/dicts/`（已有：临时文件 + sha256 比对 + rename）。
3. `PinyinEngine.loadOptionalIndex` 用 `PhraseIndex.build` 构建 v3 索引并缓存；失败回退文本并入。
4. `phrasesFor(key)` 按键合并（`mergedCache` 去重、先到先得），未装包时该键无候选但不报错。

实施要点：

- 新 Release 附件与独立 tag（如 `dict-4char-<yyyyMMdd>-v1`），双端上传 + 下载 sha256 三方一致。
- 构建脚本：在 `convert_rime_ice.py` 切包处增加一档（`base ≤4` 拆为 `core ≤3` + `char4 = 4 字`），或新增 `split_dict.py` 调用（备用脚本已在）。
- 文案：设置页说明「未安装时四字成语无整词候选」，`sizeMb` / `startupSec` 按实测填。
- 验收：装包 / 不装包两态下，20 个四字成语与专名的候选对比；下载中断、checksum 不符、删除后重建的行为。
- 前置：P0 必须先落地（两包同一解析器）。

### 9.6 每批统一验收清单

1. `.\gradlew.bat testDebugUnitTest`：全绿（当时 2026-09 为 51 类 / 547 例；现行门禁见 `AGENTS.md`）。
2. `.\gradlew.bat lintRelease`：0 error / 0 warning（`app/lint.xml` 基线不变）。
3. `python build_apk.py` 出签名包；**体积只作参考，构建是否拾取改动读 APK 内 `classes.dex` 的新增字符串**（R8 会吸收小改动）。
4. ROOT 通道安装真机 PACM00（当时设备；现行设备见 `AGENTS.md`）：`adb push <apk> /data/local/tmp/` + `su -c 'pm install -r /data/local/tmp/<apk>'`；不卸载（卸载会毁 Keystore 密钥、剪贴板库不可解密）。
5. 真机走查：输入法启用/默认、全拼 + 双拼输入、候选两行档、符号面板、剪贴板、皮肤、配置导出/导入、可选词库、语音（可选）。
6. 记录：`更新日志.md`（详细）+ 项目记忆（极简）；发版时正文 ≤10 行、覆盖同名附件。

### 9.7 明确不做

- 不再试压缩参数（lc/lp/pb/preset/dict，已到 LZMA2 极限）。
- 不改 `app/src/main/res/values/strings.xml`。
- 不引入 native 库、不换压缩算法（zstd/brotli 需新增依赖，且当前 xz 已内嵌在 APK 里，收益不抵依赖增量）。
- 不动语音链路（`MicRecorder` / `AsrClient` / `Protocol` / `MicButton` 为禁改区）。〔此为 2026-09 体积优化方案的历史取舍；语音链路自 2026-11-29 起按 `AGENTS.md`「硬约束」可改，改完须真机验证。本条「不为体积动语音行为」的取舍仍成立。〕
- 不为体积删词库内容（词表完整性由 `PhraseDictIntegrityTest` 守卫）。
