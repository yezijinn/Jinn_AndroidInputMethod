# 词库数据源记录（DATA SOURCES）

> 本文件记录精灵输入法词库的所有数据来源、许可证与再分发要求。
> 原则：词库数据与 App 代码分离；系统词库/用户词库分离；所有词库可重复构建。
> 最后更新：2026-10-10（来源登记与产物名按现行流水线核对；下载包重切为三片）

## 当前状态

精灵输入法内置词库（`app/src/main/assets/`，**全部本机、xz 压缩**）：

| 文件 | 规模（实测） | 说明 |
|---|---|---|
| `pinyin_index.bin.xz` | **29.9 万键 / 40 万条** | 短语索引（第 1 部分：词长 ≤4 字，含四字成语），随 APK |
| `pinyin_chars.txt.xz` | 9,373 字 / 10,080 条 | 单字表（一/二/三档并集） |
| `{common,tier2,tier3}_chars.txt.xz` | 5,613 / 837 / 2,923 字 | 三档字表，设置页「加更多生僻字」按档放行 |
| `pinyin_syllables.txt.xz` | 421 个 | 合法音节全集 |
| `simp_trad.txt.xz` + `simp_trad_words.txt.xz` | 2,714 对 / 9,139 条 | 简繁对照（逐字 + 词级消歧），供「只使用繁体字」 |
| `simplify.txt.xz` | 2,965 项 | 繁→简折返（源 OpenCC TSCharacters） |

分类词库下载包（**不进 APK**，走 Release 附件按需下载到 `filesDir/dicts/`，
tag `dict-parts-20261010-v1`；下载后用 `OptionalDicts.ALL` 里的 checksum 校验）：

| 文件 | 规模 | 说明 |
|---|---|---|
| `dict_part2.txt.xz` | 90.0 万条 | 第 2 部分 = 原 2+3 部分合并 + 高基带新词（日常聊天/网络热词） |
| `dict_part3.txt.xz` | 70.1 万条 | 第 3 部分 = 原第 4 部分 + 常用类新词（教材/诗词/地名/成语/名人/艺人等） |
| `dict_part4.txt.xz` | 21.3 万条 | 第 4 部分 = 专业长尾新词（联想/物品/医学/化学/药品） |

> 2026-10-10 重切（B+）：内置第 1 部分（40 万）不变；包体积 xz 5.62 / 5.05 / 2.04 MiB；
> 首次建索引实测 20s / 17s / 6s（PACM00）。旧 tag `dict-parts-20260927-v1` 保留（老 APK 仍可用）。

生成流水线与「改词库必做三件事」见 **`tools/dict_builder/README.md`**。

> ⚠️ **短语词库的实际来源（三家，署名须保留）**：
> **雾凇拼音 rime-ice**（GPL-3.0）—— 短语主库、单字表、双拼键位；
> **万象拼音 rime-wanxiang**（CC BY 4.0）—— 简繁映射（随包的 OpenCC STCharacters / STPhrases）；
> **结巴分词 jieba**（MIT）—— 词表与词频参考。
> 单字 / 音节表另经 `merge_chars.py` 合并白霜拼音（GPL-3.0）。因含 GPL-3.0 来源，
> 本项目整体按 GPL-3.0 分发（见根目录 LICENSE）。
>
> 📌 **旧源文件已删除**：`tools/dict_builder/source/pinyin_phrases.txt`
> （105 万键 / 29.4MB / 含 573 行 GBK 乱码）已于 2026-09-17 删除，它被 `.gitignore` 忽略、
> 从未进版本库；现行源是 `docs/rime-ice/cn_dicts/`（本机 docs 内，不入库）。

## 已接入数据源

| 数据源 | GitHub | License | 词条数 | 注音 | 说明 |
|--------|--------|---------|-------:|------|------|
| 雾凇拼音 | [iDvel/rime-ice](https://github.com/iDvel/rime-ice) | GPL-3.0 | base 32.3 万 / ext 18.3 万 / 8105 0.9 万 | 自带 | 短语主库（现行源 `docs/rime-ice/cn_dicts/`）、单字表、双拼键位 |
| 万象拼音 | [amzxyz/rime-wanxiang](https://github.com/amzxyz/rime-wanxiang) | CC BY 4.0 | - | - | 简繁映射（`opencc/wanxiang/STCharacters.txt` / `STPhrases.txt`）；农历表取 `lua/wanxiang/shijian.lua` |
| 结巴分词 | [fxsjy/jieba](https://github.com/fxsjy/jieba) | MIT | 约 34 万词 | 无 | 词表与词频参考 |
| 白霜拼音 | [gaboolic/rime-frost](https://github.com/gaboolic/rime-frost) | GPL-3.0 | base 23.2 万 / ext 11.5 万 | 自带 | 单字 / 音节表经 `merge_chars.py` 合并 |
| THUOCL | [thunlp/THUOCL](https://github.com/thunlp/THUOCL) | MIT | 11884 | pypinyin 自动注音 | 11 类：IT/地名/历史名人/食物/动物/财经/汽车/成语/法律/医学/诗词 |
| pypinyin | [mozillazg/pypinyin](https://github.com/mozillazg/pypinyin) | MIT | - | 注音工具 | 词组模式多音字注音 |
| 卡拉彼丘词库 | 用户提供 `docs/klbq_ime_dict.src.txt`（清洗后 `klbq_ime_dict.txt`） | 自定义 | 165 新增 | 自带拼音 | 游戏角色名/地图/道具/技能（329 条源，165 条合并） |
| 游戏通用词库 | 用户提供 `docs/games_ime_dict.src.txt`（清洗后 `games_ime_dict.txt`） | 自定义 | 528 新增 | 自带拼音 | 热门游戏名/角色/术语（1361 条源，528 条合并） |
| 万象拼音分类库 | [amzxyz/rime-wanxiang](https://github.com/amzxyz/rime-wanxiang) | CC BY 4.0 | 诗词/地名/物品/医化药/名人/艺人/联想约 32 万 | pypinyin 注音 | 分类词库（下载包 3/4 级）；经 `convert_wanxiang.py` |
| Chinese-Names-Corpus | [wainshine/Chinese-Names-Corpus](https://github.com/wainshine/Chinese-Names-Corpus) | Apache-2.0 | 成语约 1 万 | pypinyin 注音 | 成语分类词库（下载包 3 级） |
| chinese-poetry 选集 | [chinese-poetry/huajianji](https://github.com/chinese-poetry/huajianji) | **未标注（待确认）** | 唐诗宋词三百首/千家诗/古诗十九首/诗经/教科书选诗 约 2.2 万（交集） | pypinyin 注音 | 诗词库重建（2026-10-10）的常用度判据；数据存 `docs/诗词选集/huajianji/` |
| 互联网黑话 | chinese-internet-jargon | **待确认** | 881 | pypinyin 注音 | 黑话分类词库（下载包 3 级） |

> 词库扩充接入时间：2026-08-17，工具 `tools/dict_builder/extend_dict.py` 与 `merge_klbq.py` 流程。

## 候选数据源

> 2026-10-01 标注：下表里的**雾凇拼音（rime-ice）与白霜拼音均已正式采用**（登记见上表「已接入数据源」），
> 其余条目为当时的评估记录，保留备查。

### 主词库（GPL-3.0，质量最高）

| 数据源 | GitHub | License | 使用文件 | 规模（实测） | 修改内容 | 再分发要求 |
|--------|--------|---------|----------|--------------|----------|------------|
| 雾凇拼音 | [iDvel/rime-ice](https://github.com/iDvel/rime-ice) | GPL-3.0 | `cn_dicts/base.dict.yaml`、`ext.dict.yaml`、`8105.dict.yaml` | base 32.3 万 / ext 18.3 万 / 8105 0.9 万 | 去空格拼音、反转键值、同音聚合、转自然码 | 并入分发后整体需 GPL-3.0 开源 |
| 白霜拼音 | [gaboolic/rime-frost](https://github.com/gaboolic/rime-frost) | GPL-3.0 | `cn_dicts/base.dict.yaml`、`ext.dict.yaml`、`8105.dict.yaml`、`GB18030-2022.dict.yaml` | base 23.2 万 / ext 11.5 万 / 8105 0.9 万 / GB 5.6 万 | 同上 | 同上 |

> 说明：两者十方 tencent 大词库无注音（`columns: [text, weight]`），需用 8105/41448 单字表自动注音。

### 宽松许可替代（若需闭源/商业分发）

| 数据源 | GitHub / 来源 | License | 说明 |
|--------|---------------|---------|------|
| CC-CEDICT | [官方](https://cc-cedict.org/wiki/)，数据文件在 MDBG | CC BY-SA 4.0 | ~12 万条，`传统 简体 [pin1 yin1] /释义/`，带声调拼音；偏传统字形+英文释义；需署名+相同方式共享 |
| THUOCL | [thunlp/THUOCL](https://github.com/thunlp/THUOCL) | MIT | 清华开放中文词库，11 类（成语/人名/地名等）；仅词+频率，无拼音需自注音 |
| pypinyin | [mozillazg/pypinyin](https://github.com/mozillazg/pypinyin) | MIT | 词组拼音库，可做注音工具 |
| OpenCC | [BYVoid/OpenCC](https://github.com/BYVoid/OpenCC) | Apache-2.0 | 繁简转换词对，非拼音源 |

### 词频/语言模型数据

| 数据源 | GitHub | License | 说明 |
|--------|--------|---------|------|
| Rime essay | [rime/rime-essay](https://github.com/rime/rime-essay) | LGPL-3.0 | 通用字频/词频表（`essay.txt`，44 万行），无拼音，适合做权重参考 |
| 结巴分词 dict | [fxsjy/jieba](https://github.com/fxsjy/jieba) | MIT | 词+词频+词性，无拼音 |

## 统一词库结构（目标格式）

转换后每条词目：

```text
word       = 人工智能
pinyin     = ren gong zhi neng     # 全拼，音节空格分隔（多音字按词保存）
ziranma    = rf gs vi ng           # 自然码双拼编码（本项目唯一方案）
frequency  = 123456                # 词频
source     = rime-ice              # 数据源标识
category   = common                # 分类：common/idiom/name/place/tech/internet…
```

**只保存自然码**，不保存小鹤/微软/搜狗等其他双拼编码。

## 多音字原则

必须按「词」保存完整拼音，不能只按单字拼音生成：

```text
银行    yin hang      # 行 = hang
行业    hang ye       # 行 = hang（同字不同音）
行走    xing zou      # 行 = xing
```

## 构建工具

- `tools/dict_builder/`：从 Rime YAML / TXT / CSV 解析 → 清洗 → 去重 → 拼音标准化 → 多音字检查 → 词频合并 → 自然码转换 → 索引构建。
- 所有词库可重复构建，生成产物为 `app/src/main/assets/` 下的文本 asset。

## 合规检查清单（每次新增数据源执行）

- [ ] 有明确的 LICENSE 文件或声明
- [ ] 记录数据来源与原始出处
- [ ] 确认修改/再分发要求
- [ ] 确认与项目整体许可证兼容
- [ ] 在本文档登记
