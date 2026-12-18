# 词库数据源记录（DATA SOURCES）

> 词库数据与 App 代码分离；系统词库/用户词库分离；所有词库可重复构建。
> 生成流水线与「改词库必做三件事」见 `tools/dict_builder/README.md`。

## 1. 内置词库（`app/src/main/assets/`，xz 压缩，随 APK）

| 文件 | 规模 | 说明 |
|---|---|---|
| `pinyin_index.bin.xz` | 29.9 万键 / 40 万条 | 短语索引第 1 部分（按词频切分第 1 片，与 2~4 片两两不重叠） |
| `pinyin_mix.txt.xz` | 60 键 / ~4KB | 单音节字词混排预设表 |
| `pinyin_chars.txt.xz` | 9,373 字 / 10,080 条 | 单字表（一/二/三档并集） |
| `{common,tier2,tier3}_chars.txt.xz` | 5,613 / 837 / 2,923 字 | 三档字表，设置页「加更多生僻字」按档放行 |
| `pinyin_syllables.txt.xz` | 421 个 | 合法音节全集 |
| `simp_trad.txt.xz` + `simp_trad_words.txt.xz` | 2,714 对 / 9,139 条 | 简繁对照（逐字 + 词级消歧），供「只使用繁体字」 |
| `simplify.txt.xz` | 2,965 项 | 繁→简折返（源 OpenCC TSCharacters） |

## 2. 分类词库下载包（不进 APK）

Release 附件按需下载到 `filesDir/dicts/`，tag `dict-parts-20261010-v1`；用 `OptionalDicts.ALL` 的 checksum 校验。旧 tag `dict-parts-20260927-v1` 保留给老 APK。

| 文件 | 规模 | xz 体积 | 首次建索引 |
|---|---|---|---|
| `dict_part2.txt.xz` | 90.0 万条 | 5.62 MiB | 20s（原 2+3 部分合并 + 高基带新词：日常聊天/网络热词） |
| `dict_part3.txt.xz` | 70.1 万条 | 5.05 MiB | 17s（原第 4 部分 + 常用类新词：教材/诗词/地名/成语/名人/艺人） |
| `dict_part4.txt.xz` | 21.3 万条 | 2.04 MiB | 6s（专业长尾新词：联想/物品/医学/化学/药品） |

## 3. 署名义务（必须保留）

- **雾凇拼音 rime-ice**（GPL-3.0）：短语主库、单字表、双拼键位。
- **万象拼音 rime-wanxiang**（CC BY 4.0）：简繁映射（随包 OpenCC STCharacters / STPhrases）。
- **结巴分词 jieba**（MIT）：词表与词频参考。
- **白霜拼音 rime-frost**（GPL-3.0）：单字/音节表经 `merge_chars.py` 合并。
- 含 GPL-3.0 来源，项目整体 GPL-3.0 分发（根 `LICENSE`）。

旧源 `tools/dict_builder/source/pinyin_phrases.txt`（105 万键 / 29.4MB / 573 行 GBK 乱码）已删、从未入库；现行源 `docs/rime-ice/cn_dicts/`（本机，不入库）。

## 4. 数据源与许可

| 数据源 | 仓库 | 许可 | 用途 |
|---|---|---|---|
| 雾凇拼音 | iDvel/rime-ice | GPL-3.0 | 短语主库、单字表、双拼键位（现行源 `docs/rime-ice/cn_dicts/`） |
| 万象拼音 | amzxyz/rime-wanxiang | CC BY 4.0 | 简繁映射、农历表、分类词库 |
| 结巴分词 | fxsjy/jieba | MIT | 词表与词频参考（约 34 万词，无拼音） |
| 白霜拼音 | gaboolic/rime-frost | GPL-3.0 | 单字/音节表（经 `merge_chars.py` 合并） |
| THUOCL | thunlp/THUOCL | MIT | 11 类词，pypinyin 注音（11,884 条） |
| pypinyin | mozillazg/pypinyin | MIT | 多音字注音工具 |
| 卡拉彼丘 / 游戏通用词库 | `docs/*_ime_dict.src.txt` | 自定义 | 游戏专名（165 / 528 新增） |
| Chinese-Names-Corpus | wainshine/Chinese-Names-Corpus | Apache-2.0 | 中文人名词表 |
| chinese-poetry 选集 | chinese-poetry/huajianji | 待确认 | 诗词常用度判据 |
| 互联网黑话 | chinese-internet-jargon | 待确认 | 黑话分类词库（881 条） |

扩充工具：`tools/dict_builder/extend_dict.py`、`merge_game_dicts.py`。

## 5. 多音字与统一结构（早期 `dict_builder.py` 建库口径）

```text
word       = 人工智能
pinyin     = ren gong zhi neng     # 全拼，音节空格分隔（多音字按词保存）
ziranma    = rf gs vi ng           # 早期单方案示例；现行库只存全拼，8 套双拼由 ShuangpinSchemes.kt 运行时映射
frequency  = 123456                # 词频
source     = rime-ice              # 数据源标识
category   = common                # common/idiom/name/place/tech/internet…
```

现行词库资产只存全拼（8 套双拼由 `ShuangpinSchemes.kt` 运行时映射）。多音字按「词」存完整拼音：`银行 yin hang` / `行业 hang ye` / `行走 xing zou`（行 = hang / hang / xing），不能只按单字生成。

## 6. 构建工具与合规

`tools/dict_builder/`：Rime YAML/TXT/CSV → 清洗 → 去重 → 拼音标准化 → 多音字检查 → 词频合并 → 自然码转换 → 索引构建；产物为 `app/src/main/assets/` 下文本 asset。流水线与「改词库必做三件事」见 `tools/dict_builder/README.md`。

新增数据源逐项确认：① 有明确 LICENSE 文件或声明；② 记录出处；③ 确认修改/再分发要求；④ 确认与 GPL-3.0 兼容；⑤ 在本文档登记。
