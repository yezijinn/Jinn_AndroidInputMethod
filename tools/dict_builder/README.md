# 词库构建工具

> 保留本路径 —— `docs/DATA_SOURCES.md:4` 按路径引用。
> 含流水线、脚本清单、改词库必做三件事、中文词库注音规范。

## 1. 现行流水线（唯一在用）

```text
docs/所有词库/短语/词库_第{1,2,3,4}部分.txt   词<TAB>拼音(空格分隔)<TAB>词频（本机，不入库）
docs/所有词库/单字/单字注音_{一级,二级,三级}简体.txt  拼音<TAB>字
docs/所有词库/单字/简繁对照.txt              简体<TAB>繁体<TAB>拼音
        │ build_dicts.py（一体化：单字三档 + 索引 + 下载包 + 简繁映射）
        ▼
app/src/main/assets/pinyin_index.bin.xz           短语索引第1部分（29.9万键/40万条/xz约2.5MiB）
app/src/main/assets/pinyin_chars.txt.xz           单字表并集（9,373字/10,080条）
app/src/main/assets/{common,tier2,tier3}_chars.txt.xz  档1/2/3字表（5,613/837/2,923字）
app/src/main/assets/simp_trad.txt.xz              逐字简繁映射（2,714对，一简对多繁刻意不收）
app/src/main/assets/simp_trad_words.txt.xz        简繁词级消歧（9,139条，整词优先）
app/src/main/assets/simplify.txt.xz               繁→简单字映射（2,965项，源 OpenCC TSCharacters）
release/dict_part{2,3,4}.txt.xz                   下载包（90/70/21万条，tag dict-parts-20261010-v1）
```

运行时读二进制索引（`PhraseIndex` 二分查找 + 按需解码）；单段加载（索引格式与缓存见 `docs/输入算法调研/输入算法设计.md`）。

**改完词库必做三件事**（少一件算没改完）：

1. 重跑 `build_dicts.py`（按范围 `--only chars|parts|simp`）；`app/build.gradle.kts` 的 `noCompress += "xz"` 不可删（否则 APK 二次压缩）。
2. 真机验证加载与输入（首次写 `.idx` 缓存约 1.2s）。
3. 下载包改动 → 重传双端 Release 附件（换新 tag，勿覆盖旧 tag 同名附件，否则老 APK checksum 校验失败）→ 更新 `OptionalDicts.ALL` 的 checksum / sizeMb / startupSec → 实测下载比对 sha256。

## 2. 脚本清单

| 类别 | 脚本 |
|---|---|
| 在用 | `build_dicts.py`（主流程，生成全部资产）· `build_dict_index.py`（索引格式，`--fixture` 出测试 fixture）· `asset_io.py`（`.txt.xz` 统一读写）· `gen_shuangpin_tables.py`（8 套双拼键位 → `ShuangpinSchemes.kt`，改键位只改这里）· `verify_shuangpin_migration.py`（换表对拍 676 码）· `detect_ambiguous_keys.py` + `add_words.py`（连写歧义漏词检测 / 追加） |
| 备用 | `merge_chars.py`（合并单字/音节表）· `split_dict.py`（切 base/ext）· `export_dicts.py`（索引/发布包 → 标准文本到 `docs/dict_review/` 供人工审核，已适配三档） |
| 历史与评估 | `build_thuocl_pinyin.py`（THUOCL 自动注音，未采纳）· `dict_builder.py`（早期通用构建器）· `compare_dicts.py`（写死旧机器路径）· `extend_dict.py` / `merge_game_dicts.py`（一次性扩充） |

## 3. 中文词库注音规范

无拼音纯词表 → 输入法拼音词库。**输入** `词<TAB>词频` → **输出** `拼音<TAB>词1|词2|…`（同拼音合并一行）。

### 3.1 六条硬规则

| # | 规则 | 正确 | 错误 |
|---|---|---|---|
| 1 | 无声调 | `beijing` | `běijīng` |
| 2 | 无空格连写 | `beijing` | `bei jing` |
| 3 | 全小写 | `beijing` | `BeiJing` |
| 4 | ü 写成 v | `nv`(女)/`lv`(绿) | `nü` |
| 5 | 能切成合法音节 | `bei`+`jing` | 任意字母串 |
| 6 | 每字都注音 | `zhongguo` | `zhongg` |

规则 5 最易错：键切不开 = 永远查不到 = 废条目。合法音节 **421** 个（`app/src/main/assets/pinyin_syllables.txt.xz`）：单字母合法仅 `a e m n o`（无 `y`/`w` 单独成音节）；无 v 开头音节；`yyds`/`CS2`/`DOTA2` 等字母数字组合不能做键，收集网络/游戏词须剔除。

### 3.2 注音数据源（按优先级）

1. 现成词库（最准）：`docs/rime-ice/cn_dicts/{base,ext,tencent}.dict.yaml`，格式 `词<TAB>拼音(空格分隔)<TAB>词频`（tencent 略不同需单独解析）。查到直接用其拼音（去空格）。
2. 逐字查字表：`docs/rime-ice/cn_dicts/8105.dict.yaml`（8,182 字，一字多行 = 多音字）。
3. 兜底：多音字无法确定读音 → **丢弃该词，不要猜**（注错占体积且打不出来）。

### 3.3 多音字

一词几种正确读音生成几条（多条键指向同一词）；词组决定的读音必须注对，不逐字瞎拼。

| 词 | 正确 | 常见错误 |
|---|---|---|
| 重庆/银行/音乐 | `chongqing`/`yinhang`/`yinyue` | ~~zhongqing~~/~~yinxing~~/~~yinle~~ |
| 长大/便宜/参差/单于 | `zhangda`/`pianyi`/`cenci`/`chanyu` | ~~changda~~/~~bianyi~~/~~cancha~~/~~danyu~~ |

### 3.4 输出格式与自检

`拼音<TAB>词1|词2|…`：TAB 分隔；同拼音词 `|` 合并并按词频降序；UTF-8 纯文本，无表头/注释/空行。

### 3.5 自检与切分校验

自检：失败数 0；词匹配 `^[\u4e00-\u9fff·]+$`（无字母/数字/标点，间隔号 · 合法）；无空键空词；同键无重复词；抽查 20 高频词全对。

切分校验（与引擎逻辑等价）：读 `pinyin_syllables.txt` 得合法音节集 `valid`，`maxlen = max(len(s))`。对 key 做 DP：`reach[0]=True`，逐位 `i` 若 `reach[i]` 则枚举 `L=1..maxlen`，当 `i+L<=n` 且 `key[i:i+L]∈valid` 置 `reach[i+L]=True`，返回 `reach[n]`。实现见 `build_dict_index.py`。

### 3.6 本项目词库形态

基础包（内置 APK，第 1 片 40 万条）与扩展包（按需下载，第 2/3/4 片 90/70/21 万条）按词频/量分片，四片两两不重叠；单字表 `pinyin_chars.txt` 用**逗号**分隔（与词库 `|` 不同）；两库均 xz 压缩，参数 `preset=7, lc=4, pb=0`。
