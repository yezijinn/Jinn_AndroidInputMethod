# 词库构建工具

> 保留本文件路径 —— `docs/DATA_SOURCES.md:32` 按路径引用。
> 含词库构建流水线、脚本清单、改词库必做三件事、中文词库注音规范。

## 一、现行流水线（唯一在用）

```text
docs/所有词库/短语/词库_第{1,2,3,4}部分.txt     词<TAB>拼音(空格分隔)<TAB>词频（本机，不入库）
docs/所有词库/单字/单字注音_{一级,二级,三级}简体.txt  拼音<TAB>字
docs/所有词库/单字/简繁对照.txt                简体<TAB>繁体<TAB>拼音
        │  build_dicts.py（一体化：单字三档 + 索引 + 下载包 + 简繁映射）
        ▼
app/src/main/assets/pinyin_index.bin.xz        内置短语索引（第 1 部分：29.9 万键 / 40 万条 / xz 约 2.5 MiB）
app/src/main/assets/pinyin_chars.txt.xz        单字表（三档并集：9,373 字 / 10,080 条）
app/src/main/assets/{common,tier2,tier3}_chars.txt.xz   档 1 / 2 / 3 字表（5,613 / 837 / 2,923 字）
app/src/main/assets/simp_trad.txt.xz           简繁映射（2,714 对，逐字；一简对多繁刻意不收）
app/src/main/assets/simp_trad_words.txt.xz     简繁词级消歧（9,139 条，整词优先于逐字）
app/src/main/assets/simplify.txt.xz            繁→简单字映射（2,965 项，源 OpenCC TSCharacters；折简体用）
release/dict_part{2,3,4}.txt.xz                分类词库下载包（90 / 70 / 21 万条，tag dict-parts-20261010-v1）
```

运行时读二进制索引（`PhraseIndex` 二分查找 + 按需解码）；加载单段，无高频子集。

**改完词库必做三件事**（少一件都算没改完）：

1. 重跑 `build_dicts.py`（按改动范围用 `--only chars|parts|simp`）；`app/build.gradle.kts` 的 `noCompress += "xz"` 不可删（否则 APK 二次压缩）。
2. 真机验证加载与输入（索引加载含首次写 `.idx` 缓存约 1.2s）。
3. 下载包改动 → 重传双端 Release 附件（换新 tag，勿覆盖旧 tag 同名附件，否则老 APK checksum 校验失败）→ 更新 `OptionalDicts.ALL` 的 checksum / sizeMb / startupSec → 实测下载并比对 sha256。

## 二、脚本一览

| 类别 | 脚本 |
|---|---|
| 在用 | `build_dicts.py`（主流程，生成全部资产）· `build_dict_index.py`（索引格式，`--fixture` 出测试 fixture）· `asset_io.py`（资产文本读写，`.txt.xz` 统一入口）· `gen_shuangpin_tables.py`（8 套双拼键位 → `ShuangpinSchemes.kt`，改键位只改这里）· `verify_shuangpin_migration.py`（换表对拍 676 码）· `detect_ambiguous_keys.py` + `add_words.py`（连写歧义漏词检测 / 追加词条） |
| 备用 | `merge_chars.py`（合并单字表 / 音节表）· `split_dict.py`（切 base / ext）· `export_dicts.py`（索引/发布包 → 标准文本，导出到 `docs/dict_review/` 供人工审核；已按三档方案适配） |
| 历史与评估 | `build_thuocl_pinyin.py`（THUOCL 自动注音，未采纳）· `dict_builder.py`（早期通用构建器）· `compare_dicts.py`（写死旧机器路径）· `extend_dict.py` / `merge_game_dicts.py`（一次性扩充） |

## 三、已删除的旧源文件

`tools/dict_builder/source/pinyin_phrases.txt`（29.4MB / 1,048,342 行）已删除：现行流水线改读 `docs/rime-ice/`；该文件含 573 行 GBK 乱码词条（如 `鍙樺姩涓嶅眳` 应为「变动不居」、`b煤d脿o` 应为 `bùdào`），被 `.gitignore` 忽略、从未入库、无法恢复。**别再拿它重跑生成器**，会把乱码带回词库。

## 四、中文词库注音规范

把无拼音的纯词表转成输入法可用拼音词库。**输入** `词<TAB>词频` → **输出** `拼音<TAB>词1|词2|…`（同拼音词合并一行）。

### 4.1 六条硬规则

| # | 规则 | 正确 | 错误 |
|---|---|---|---|
| 1 | 无声调 | `beijing` | `běijīng` |
| 2 | 无空格连写 | `beijing` | `bei jing` |
| 3 | 全小写 | `beijing` | `BeiJing` |
| 4 | ü 写成 v | `nv`(女)、`lv`(绿) | `nü` |
| 5 | 能切成合法音节 | `bei` + `jing` | 任意字母串 |
| 6 | 每字都注音 | `zhongguo` | `zhongg` |

规则 5 最易错：引擎把键切成合法音节序列再查询，**切不开的键永远查不到** = 废条目。合法音节共 421 个（见 `app/src/main/assets/pinyin_syllables.txt.xz`）：

- 单字母合法音节只有 `a e m n o`（无 `y`/`w` 单独成音节）；
- 不存在 v 开头的音节；
- `yyds`、`CS2`、`DOTA2` 这类字母数字组合不能做键 —— 收集网络词/游戏词时必须剔除含字母或数字的条目。

### 4.2 注音数据源（按优先级）

1. 查现成词库（最准）：`docs/rime-ice/cn_dicts/{base,ext,tencent}.dict.yaml`，格式 `词<TAB>拼音(空格分隔)<TAB>词频`（tencent 格式略不同，需单独解析）。查到直接用其拼音（去空格）。
2. 逐字查字表：`docs/rime-ice/cn_dicts/8105.dict.yaml`（8,182 字，同格式；一字多行 = 多音字）。
3. 兜底：多音字无法确定读音 → **丢弃该词，不要猜**（注错的词是废条目，用户打不出来还占体积）。

### 4.3 多音字

原则：一个词有几种正确读音就生成几条（多条键指向同一个词）。由词组本身决定读音的必须注对，不能逐字瞎拼。

| 词 | 正确 | 常见错误 |
|---|---|---|
| 重庆 / 银行 / 音乐 | `chongqing` / `yinhang` / `yinyue` | ~~zhongqing~~ / ~~yinxing~~ / ~~yinle~~ |
| 长大 / 便宜 / 参差 / 单于 | `zhangda` / `pianyi` / `cenci` / `chanyu` | ~~changda~~ / ~~bianyi~~ / ~~cancha~~ / ~~danyu~~ |

### 4.4 输出格式

`拼音<TAB>词1|词2|…`：拼音与词之间用 TAB；同拼音词用 `|` 合并一行并按词频降序；UTF-8 纯文本，无表头、无注释、无空行。

### 4.5 交付前自检

| 检查 | 通过标准 |
|---|---|
| 键能被合法音节切分 | 失败数 = 0 |
| 词是纯中文（`^[\u4e00-\u9fff·]+$`） | 无字母/数字/标点（间隔号 · 合法） |
| 无空键、空词 | 无 |
| 同键无重复词 | 无 |
| 抽查 20 个高频词 | 注音全部正确 |

切分校验（与引擎逻辑等价）：

```python
valid = set(open('pinyin_syllables.txt', encoding='utf-8').read().split())
maxlen = max(len(s) for s in valid)

def can_segment(key):
    n = len(key)
    reach = [False] * (n + 1)
    reach[0] = True
    for i in range(n):
        if not reach[i]:
            continue
        for L in range(1, maxlen + 1):
            if i + L <= n and key[i:i + L] in valid:
                reach[i + L] = True
    return reach[n]
```

### 4.6 交给助手工具的任务指令（复制即用）

```text
把一份中文纯词表注音，转成输入法拼音词库。
输入：每行 `词<TAB>词频`。
输出：每行 `拼音<TAB>词1|词2|…` —— TAB 分隔，同拼音的词合并一行并按词频降序，无表头、无注释、无空行。
规则（六条）：无声调、无空格连写、全小写、ü 写成 v、键必须能切成合法音节（共 421 个，单字母只
a/e/m/n/o，不存在 v 开头音节）、词中每字都注音。
数据源：先查 docs/rime-ice/cn_dicts/{base,ext,tencent}.dict.yaml（格式 `词<TAB>拼音<TAB>词频`，查到
就用其拼音并去空格）；查不到再逐字查 8105.dict.yaml；多音字无法确定读音就丢弃，不要猜。
多音字必须注对：重庆=chongqing、银行=yinhang、音乐=yinyue、长大=zhangda、便宜=pianyi、参差=cenci。
剔除：含字母或数字的词（CS2、DOTA2）、含标点的词、超 8 字的句子；保留间隔号 ·（如 奥黛丽·格罗夫）。
自检：全部键可切分（失败数 0）、全部词匹配 ^[\u4e00-\u9fff·]+$、同键无重复词、抽查 20 个高频词全对。
最后报告：总词条数、有效键数、因无法注音而丢弃的条目数及样例。
```

### 4.7 本项目词库形态

基础包（内置 APK）词长 ≤4 字；扩展包（按需下载）>4 字；单字表 `pinyin_chars.txt` 用**逗号**分隔（与词库的 `|` 不同）；两个词库都用 xz 压缩，参数 `preset=7, lc=4, pb=0`。
