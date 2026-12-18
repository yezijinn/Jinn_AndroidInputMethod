# 词库数据源记录（DATA SOURCES）

> 记录词库的全部数据来源、许可证与再分发要求。
> 原则：词库数据与 App 代码分离；系统词库/用户词库分离；所有词库可重复构建。
> 生成流水线与「改词库必做三件事」见 `tools/dict_builder/README.md`。

## 1. 内置词库（`app/src/main/assets/`，xz 压缩，随 APK）

| 文件 | 实测规模 | 说明 |
|---|---|---|
| `pinyin_index.bin.xz` | 29.9 万键 / 40 万条 | 短语索引第 1 部分（词长 ≤4 字，含四字成语） |
| `pinyin_chars.txt.xz` | 9,373 字 / 10,080 条 | 单字表（一/二/三档并集） |
| `{common,tier2,tier3}_chars.txt.xz` | 5,613 / 837 / 2,923 字 | 三档字表，设置页「加更多生僻字」按档放行 |
| `pinyin_syllables.txt.xz` | 421 个 | 合法音节全集 |
| `simp_trad.txt.xz` + `simp_trad_words.txt.xz` | 2,714 对 / 9,139 条 | 简繁对照（逐字 + 词级消歧），供「只使用繁体字」 |
| `simplify.txt.xz` | 2,965 项 | 繁→简折返（源 OpenCC TSCharacters） |

## 2. 分类词库下载包（不进 APK）

走 Release 附件按需下载到 `filesDir/dicts/`，tag `dict-parts-20261010-v1`；下载后用 `OptionalDicts.ALL` 的 checksum 校验。旧 tag `dict-parts-20260927-v1` 保留给老 APK。

| 文件 | 规模 | 说明 |
|---|---|---|
| `dict_part2.txt.xz` | 90.0 万条 | 原 2+3 部分合并 + 高基带新词（日常聊天/网络热词） |
| `dict_part3.txt.xz` | 70.1 万条 | 原第 4 部分 + 常用类新词（教材/诗词/地名/成语/名人/艺人） |
| `dict_part4.txt.xz` | 21.3 万条 | 专业长尾新词（联想/物品/医学/化学/药品） |

xz 包体积 5.62 / 5.05 / 2.04 MiB；首次建索引 20s / 17s / 6s（PACM00）。

## 3. 短语词库署名（三家，须保留）

- **雾凇拼音 rime-ice**（GPL-3.0）：短语主库、单字表、双拼键位。
- **万象拼音 rime-wanxiang**（CC BY 4.0）：简繁映射（随包的 OpenCC STCharacters / STPhrases）。
- **结巴分词 jieba**（MIT）：词表与词频参考。
- 单字/音节表另经 `merge_chars.py` 合并白霜拼音（GPL-3.0）。

因含 GPL-3.0 来源，本项目整体按 GPL-3.0 分发（见根目录 LICENSE）。

旧源文件 `tools/dict_builder/source/pinyin_phrases.txt`（105 万键 / 29.4MB / 含 573 行 GBK 乱码）已删除，从未入库；现行源是 `docs/rime-ice/cn_dicts/`（本机，不入库）。

## 4. 已接入数据源

| 数据源 | GitHub | License | 词条数 | 注音 | 说明 |
|---|---|---|---|---|---|
| 雾凇拼音 | iDvel/rime-ice | GPL-3.0 | base 32.3 万 / ext 18.3 万 / 8105 0.9 万 | 自带 | 短语主库（现行源 `docs/rime-ice/cn_dicts/`）、单字表、双拼键位 |
| 万象拼音 | amzxyz/rime-wanxiang | CC BY 4.0 | — | — | 简繁映射（opencc/wanxiang/STCharacters.txt / STPhrases.txt）；农历表取 lua/wanxiang/shijian.lua |
| 结巴分词 | fxsjy/jieba | MIT | 约 34 万词 | 无 | 词表与词频参考 |
| 白霜拼音 | gaboolic/rime-frost | GPL-3.0 | base 23.2 万 / ext 11.5 万 | 自带 | 单字/音节表经 merge_chars.py 合并 |
| THUOCL | thunlp/THUOCL | MIT | 11,884 | pypinyin 自动注音 | 11 类：IT/地名/历史名人/食物/动物/财经/汽车/成语/法律/医学/诗词 |
| pypinyin | mozillazg/pypinyin | MIT | — | 注音工具 | 词组模式多音字注音 |
| 卡拉彼丘词库 | 用户提供 `docs/klbq_ime_dict.src.txt` | 自定义 | 165 新增 | 自带拼音 | 游戏角色名/地图/道具/技能（329 条源） |
| 游戏通用词库 | 用户提供 `docs/games_ime_dict.src.txt` | 自定义 | 528 新增 | 自带拼音 | 热门游戏名/角色/术语（1361 条源） |
| 万象拼音分类库 | amzxyz/rime-wanxiang | CC BY 4.0 | 约 32 万 | pypinyin 注音 | 分类词库（下载包 3/4 级），经 `convert_wanxiang.py` |
| Chinese-Names-Corpus | wainshine/Chinese-Names-Corpus | Apache-2.0 | 成语约 1 万 | pypinyin 注音 | 成语分类词库（下载包 3 级） |
| chinese-poetry 选集 | chinese-poetry/huajianji | 未标注（待确认） | 约 2.2 万（交集） | pypinyin 注音 | 诗词库常用度判据；数据在 `docs/诗词选集/huajianji/` |
| 互联网黑话 | chinese-internet-jargon | 待确认 | 881 | pypinyin 注音 | 黑话分类词库（下载包 3 级） |

词库扩充工具：`tools/dict_builder/extend_dict.py` 与 `merge_klbq.py`。

## 5. 候选/替代数据源（评估记录，备查）

雾凇与白霜已正式采用（见 §4）；其余为评估记录。

### 主词库（GPL-3.0）

| 数据源 | 使用文件 | 规模 | 修改内容 | 再分发要求 |
|---|---|---|---|---|
| 雾凇拼音 | `cn_dicts/{base,ext,8105}.dict.yaml` | base 32.3 万 / ext 18.3 万 / 8105 0.9 万 | 去空格拼音、反转键值、同音聚合、转自然码 | 并入分发后整体需 GPL-3.0 |
| 白霜拼音 | `cn_dicts/{base,ext,8105,GB18030-2022}.dict.yaml` | base 23.2 万 / ext 11.5 万 / 8105 0.9 万 / GB 5.6 万 | 同上 | 同上 |

tencent 大词库无注音（`columns: [text, weight]`），需用 8105/41448 单字表自动注音。

### 宽松许可替代（闭源/商业分发时）

| 数据源 | License | 说明 |
|---|---|---|
| CC-CEDICT | CC BY-SA 4.0 | 约 12 万条，带声调拼音 + 英文释义，偏传统字形 |
| THUOCL | MIT | 11 类，仅词+频率，无拼音需自注音 |
| OpenCC | Apache-2.0 | 繁简转换词对，非拼音源 |

### 词频/语言模型参考

| 数据源 | License | 说明 |
|---|---|---|
| Rime essay | LGPL-3.0 | `essay.txt` 44 万行通用字频/词频，无拼音 |
| 结巴分词 dict | MIT | 词+词频+词性，无拼音 |

## 6. 统一词库结构（目标格式）

```text
word       = 人工智能
pinyin     = ren gong zhi neng     # 全拼，音节空格分隔（多音字按词保存）
ziranma    = rf gs vi ng           # 自然码双拼编码（本项目唯一方案）
frequency  = 123456                # 词频
source     = rime-ice              # 数据源标识
category   = common                # common/idiom/name/place/tech/internet…
```

只保存自然码，不保存小鹤/微软/搜狗等其他双拼编码。

## 7. 多音字原则

必须按「词」保存完整拼音，不能只按单字拼音生成：

```text
银行  yin hang    # 行 = hang
行业  hang ye     # 行 = hang
行走  xing zou    # 行 = xing
```

## 8. 构建工具

`tools/dict_builder/`：从 Rime YAML / TXT / CSV 解析 → 清洗 → 去重 → 拼音标准化 → 多音字检查 → 词频合并 → 自然码转换 → 索引构建。产物为 `app/src/main/assets/` 下的文本 asset。

## 9. 合规检查清单（新增数据源时逐项确认）

- 有明确 LICENSE 文件或声明
- 记录数据来源与原始出处
- 确认修改/再分发要求
- 确认与 GPL-3.0 兼容
- 在本文档登记
