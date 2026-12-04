package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 八套双拼方案（自然码 / 小鹤 / 搜狗 / 微软 / 紫光 / 智能ABC / 加加 / 首道）的键位测试。
 *
 * 这些键位不是手抄的：`ShuangpinSchemes.kt` 由
 * `tools/dict_builder/gen_shuangpin_tables.py` 按 librime 的代数语义，从
 * `docs/rime-ice/double_pinyin*.schema.yaml` 的 `speller/algebra` 生成；
 * 首道双拼上游没有 rime 方案，按公开键位规格直表编码（见生成器的 `TABLE_SCHEMES`）。
 * 本文件的职责是「钉住生成结果」：
 *
 *  1. 各方案的代表性键位与规格一致（含只有该方案才有的分号键）；
 *  2. 键面提示（韵母 / zh-ch-sh 红字）随方案变化，且与码表一致；
 *  3. 全表往返自洽：码表里每一条「码 → 音节」都能被 [Shuangpin.toQuanpin] 还原；
 *  4. 覆盖完整：`assets/pinyin_syllables.txt` 里每个可编码音节在八套方案下都有码。
 *
 * 纯 JVM，不需要设备。
 */
class ShuangpinSchemesTest {

    private fun q(code: String, scheme: ShuangpinScheme): String =
        Shuangpin.toQuanpin(code, scheme)

    // ── 一、各方案代表性键位（期望值取自 rime-ice schema 的生成结果）──────

    @Test
    fun 自然码_基本键位() {
        assertEquals("zhong", q("vs", ShuangpinScheme.ZIRANMA))
        assertEquals("hao", q("hk", ShuangpinScheme.ZIRANMA))
        assertEquals("shi", q("ui", ShuangpinScheme.ZIRANMA))
        assertEquals("ang", q("ah", ShuangpinScheme.ZIRANMA))
        // libime 风格兼容零声母（rime 无此规则，项目历史行为，保留）
        assertEquals("an", q("oj", ShuangpinScheme.ZIRANMA))
    }

    @Test
    fun 小鹤_韵母差异键位() {
        assertEquals("xiao", q("xn", ShuangpinScheme.FLYPY))
        assertEquals("shuang", q("ul", ShuangpinScheme.FLYPY))
        assertEquals("pin", q("pb", ShuangpinScheme.FLYPY))
        assertEquals("kuai", q("kk", ShuangpinScheme.FLYPY))
        assertEquals("he", q("he", ShuangpinScheme.FLYPY))
    }

    @Test
    fun 小鹤_连续输入() {
        // 「小鹤」= xiao(xn) + he(he)
        assertEquals("xiaohe", q("xnhe", ShuangpinScheme.FLYPY))
        // 「小鹤双拼」= xn + he + ul + pb（注意 双=shuang 的 iang/uang 在 l 键，不是 h）
        assertEquals("xiaoheshuangpin", q("xnheulpb", ShuangpinScheme.FLYPY))
    }

    @Test
    fun 搜狗_分号键为ing() {
        assertEquals("ting", q("t;", ShuangpinScheme.SOGOU))
        assertEquals("ying", q("y;", ShuangpinScheme.SOGOU))
        assertEquals("zhao", q("vk", ShuangpinScheme.SOGOU))
        assertEquals("huang", q("hd", ShuangpinScheme.SOGOU))
    }

    @Test
    fun 微软_分号键与ue双写() {
        assertEquals("ting", q("t;", ShuangpinScheme.MSPY))
        // 微软特有：ue 也可写在 v 键（derive/Ⓣ$/Ⓥ/）
        assertEquals("tui", q("tv", ShuangpinScheme.MSPY))
    }

    @Test
    fun 紫光_键位与零声母前缀() {
        assertEquals("bing", q("b;", ShuangpinScheme.ZIGUANG))
        assertEquals("bie", q("bd", ShuangpinScheme.ZIGUANG))
        assertEquals("bao", q("bq", ShuangpinScheme.ZIGUANG))
        assertEquals("hun", q("hm", ShuangpinScheme.ZIGUANG))
    }

    @Test
    fun 智能ABC_声母为aev() {
        // ABC 的 zh/ch/sh 分别是 a / e / v
        assertEquals("zhe", q("ae", ShuangpinScheme.ABC))
        assertEquals("hai", q("hl", ShuangpinScheme.ABC))
        assertEquals("zhuang", q("at", ShuangpinScheme.ABC))
        assertEquals("juan", q("jp", ShuangpinScheme.ABC))
    }

    @Test
    fun 加加_声母为你u我i() {
        // 加加的 sh / ch / zh 分别是 i / u / v
        assertEquals("chi", q("ui", ShuangpinScheme.JIAJIA))
        assertEquals("shou", q("ip", ShuangpinScheme.JIAJIA))
        assertEquals("zhong", q("vy", ShuangpinScheme.JIAJIA))
    }

    @Test
    fun 首道_代表键位() {
        // e 键一身二任（sh 声母 + e 韵母）：ee/ef/ei 不是零声母
        assertEquals("she", q("ee", ShuangpinScheme.SHOUDAO))
        assertEquals("sheng", q("ef", ShuangpinScheme.SHOUDAO))
        assertEquals("shi", q("ei", ShuangpinScheme.SHOUDAO))
        assertEquals("zhong", q("vh", ShuangpinScheme.SHOUDAO))
        // 零声母：ang 走 ay，e / ei / eng 改 u 引导
        assertEquals("ang", q("ay", ShuangpinScheme.SHOUDAO))
        assertEquals("e", q("ue", ShuangpinScheme.SHOUDAO))
        assertEquals("ei", q("ui", ShuangpinScheme.SHOUDAO))
        assertEquals("eng", q("uf", ShuangpinScheme.SHOUDAO))
        // üe 与 ue 分居两键；四处同码按规格裁决（dia 胜 den、luo 胜 lo、lai 胜 lue、nai 胜 nue）
        assertEquals("jue", q("jl", ShuangpinScheme.SHOUDAO))
        assertEquals("lve", q("lb", ShuangpinScheme.SHOUDAO))
        assertEquals("dia", q("dk", ShuangpinScheme.SHOUDAO))
        assertEquals("luo", q("lo", ShuangpinScheme.SHOUDAO))
    }

    /**
     * 首道双拼的规格表对拍：**独立誊一份公开规格**，逐音节比对生成物。
     *
     * 上面 12 个代表码挡不住「生成器把某个韵母誊错键」这类错误（错的那个键可能没被代表码覆盖）。
     * 这里把 26 键韵母表 + 3 个翘舌声母 + 12 对零声母再写一遍，逐个音节比对生成物；
     * 缺码集合必须与「已裁决让位」逐字相等（漏音节、凭空多音节都红）。规格出处见
     * `docs/设计-双拼/首道双拼接入-2026-10-31.md` §1。
     */
    @Test
    fun 首道_规格表逐音节对拍() {
        val initialKey = mapOf("zh" to 'v', "ch" to 'i', "sh" to 'e') +
            "bpmfdtnlgkhjqxrzcsyw".map { it.toString() to it }.toMap()
        val finals = mapOf(
            "a" to 'a', "o" to 'o', "e" to 'e', "ai" to 'l', "ei" to 'm', "ao" to 'd',
            "ou" to 's', "an" to 'j', "en" to 'k', "ang" to 'y', "eng" to 'f', "ong" to 'h',
            "i" to 'i', "ia" to 'k', "ie" to 'r', "iao" to 'p', "iu" to 'q', "ian" to 'n',
            "in" to 'c', "iang" to 'x', "ing" to 'g', "iong" to 'h',
            "u" to 'u', "ua" to 'w', "uo" to 'o', "uai" to 'g', "ui" to 'v', "ue" to 'l',
            "uan" to 't', "un" to 'z', "uang" to 'x', "v" to 'v', "ve" to 'b',
        )
        val zero = mapOf(
            "a" to "aa", "o" to "oo", "ai" to "ai", "ao" to "ao", "ou" to "ou",
            "an" to "an", "en" to "en", "er" to "er", "ang" to "ay",
            "e" to "ue", "ei" to "ui", "eng" to "uf",
        )

        val table = ShuangpinScheme.SHOUDAO.table!!
        val covered = table.codes.values.toSet()
        // 缺码集合先整体钉死：生成器漏掉一个音节时若只判「已覆盖项」，本用例会静默跳过
        val missing = readSyllables().filterNot { it in UNENCODABLE }.filterNot { it in covered }.toSet()
        assertEquals("首道双拼缺码集合变了（多缺 / 少缺都要改这里）", setOf("den", "lo", "lue", "nue", "ng"), missing)
        for (syl in readSyllables()) {
            if (syl in UNENCODABLE || syl !in covered) continue
            val code = zero[syl] ?: run {
                val ini = listOf("zh", "ch", "sh").firstOrNull { syl.startsWith(it) } ?: syl.first().toString()
                val fin = finals[syl.removePrefix(ini)] ?: error("规格表里没有「$syl」的韵母")
                "${initialKey.getValue(ini)}$fin"
            }
            assertEquals("首道双拼把「$syl」编成了别的码", syl, q(code, ShuangpinScheme.SHOUDAO))
        }
    }

    @Test
    fun 全拼方案_原样返回() {
        assertEquals("nihao", q("nihao", ShuangpinScheme.QUANPIN))
        assertEquals("", q("", ShuangpinScheme.QUANPIN))
    }

    // ── 一之二、设置页「输入方案」下拉：全拼 + 八套双拼（2026-09-20 起为全局方案选择）──

    /**
     * 下拉数据源 = [ShuangpinScheme.ALL]（全拼在最前 + 八套双拼，共 9 项）。
     *
     * 历史：该下拉原为「只选哪套双拼」（不含全拼）、全拼/双拼由键盘面板按钮切换；
     * 2026-09-20 改为全局输入方案并移除面板按钮，本用例随之更新。
     * 旧的「不含全拼」断言是当时的正确行为，不要照搬回来。
     */
    @Test
    fun 输入方案列表_全拼加八套双拼共九项() {
        val all = ShuangpinScheme.ALL
        assertEquals("应为 26键全拼 + 9键全拼 + 8 套双拼", 10, all.size)
        assertEquals("26 键全拼必须排在最前（下拉首项）", ShuangpinScheme.QUANPIN, all[0])
        assertEquals("9 键全拼必须紧随 26 键全拼之后", ShuangpinScheme.QUANPIN_T9, all[1])
        assertEquals(
            "其余八项即 SHUANGPIN_ONLY（顺序一致）",
            ShuangpinScheme.SHUANGPIN_ONLY,
            all.drop(2),
        )
        // 每套双拼都必须有键位表，否则下拉里会出现选不了的空方案
        assertTrue("存在缺键位表的方案", ShuangpinScheme.SHUANGPIN_ONLY.all { it.table != null })
        // 双拼集合本身仍不含全拼（键位提示遍历等场景依赖这一点）
        assertTrue("SHUANGPIN_ONLY 应全部是双拼方案", ShuangpinScheme.SHUANGPIN_ONLY.all { it.isShuangpin })
    }

    // ── 二、分号键：只有搜狗 / 微软 / 紫光需要 ──────────────────────────────

    @Test
    fun 分号键_仅三套方案需要() {
        val need = ShuangpinScheme.SHUANGPIN_ONLY.filter { Shuangpin.needsSemicolon(it) }
        assertEquals(
            listOf(ShuangpinScheme.SOGOU, ShuangpinScheme.MSPY, ShuangpinScheme.ZIGUANG),
            need,
        )
        assertFalse(Shuangpin.needsSemicolon(ShuangpinScheme.QUANPIN))
    }

    // ── 三、键面提示随方案变化（且与码表同源）─────────────────────────────

    @Test
    fun 键面提示_随方案变化() {
        val zr = ShuangpinScheme.ZIRANMA.table!!
        val flypy = ShuangpinScheme.FLYPY.table!!
        // 同一个 k 键：自然码是 ao，小鹤是 ing/uai
        assertEquals("ao", zr.finalHint('k'))
        assertTrue(flypy.finalHint('k').contains("ing"))
        assertTrue(flypy.finalHint('k').contains("uai"))
        // 小鹤 d 键是 ai（自然码是 iang/uang）
        assertEquals("ai", flypy.finalHint('d'))
        assertTrue(zr.finalHint('d').contains("iang"))
        // 分号键的提示就是 ing
        assertEquals("ing", ShuangpinScheme.MSPY.table!!.finalHint(';'))
    }

    @Test
    fun 键面提示_自然码o键为o与uo() {
        // 回归：旧实现把 o 键的提示手写成 "ou"（ou 实际在 b 键），与引擎不符
        val hint = ShuangpinScheme.ZIRANMA.table!!.finalHint('o')
        assertTrue("o 键提示应含 uo，实际=$hint", hint.contains("uo"))
        assertFalse("o 键提示不应是 ou，实际=$hint", hint == "ou")
        assertEquals("ou", ShuangpinScheme.ZIRANMA.table!!.finalHint('b'))
    }

    @Test
    fun 键面红字_zhchsh各方案不同() {
        val zr = ShuangpinScheme.ZIRANMA.table!!
        assertEquals("zh", zr.initialOf('v'))
        assertEquals("ch", zr.initialOf('i'))
        assertEquals("sh", zr.initialOf('u'))
        // ABC：zh/ch/sh = a/e/v；加加：sh/ch/zh = i/u/v
        assertEquals("zh", ShuangpinScheme.ABC.table!!.initialOf('a'))
        assertEquals("ch", ShuangpinScheme.ABC.table!!.initialOf('e'))
        assertEquals("sh", ShuangpinScheme.JIAJIA.table!!.initialOf('i'))
        assertEquals("ch", ShuangpinScheme.JIAJIA.table!!.initialOf('u'))
    }

    // ── 四、全表往返自洽 + 覆盖完整 ────────────────────────────────────────

    /** 码表里每条「码 → 音节」都必须能被还原（防生成器/表结构出现漏项） */
    @Test
    fun 全表往返自洽() {
        for (scheme in ShuangpinScheme.SHUANGPIN_ONLY) {
            val table = scheme.table ?: throw AssertionError("${scheme.displayName} 缺键位表")
            for ((code, syllable) in table.codes) {
                assertEquals("${scheme.displayName} 码 $code", syllable, q(code, scheme))
            }
        }
    }

    /** 每个可编码音节在八套方案下都要有码（双拼无法编码的叹词/脏数据除外） */
    @Test
    fun 八套方案覆盖同一套音节() {
        val syllables = readSyllables()
        assertTrue("音节表异常，仅 ${syllables.size} 条", syllables.size > 400)
        for (scheme in ShuangpinScheme.SHUANGPIN_ONLY) {
            val covered = scheme.table!!.codes.values.toSet()
            val missing = syllables.filterNot { it in UNENCODABLE }.filterNot { it in covered }
            // 允许的缺口 = 全局「同码让位」+ 该方案自己的让位项（见 SCHEME_SACRIFICE）
            val allowed = HOMOPHONE_SACRIFICE + SCHEME_SACRIFICE[scheme].orEmpty()
            val unexpected = missing.filterNot { it in allowed }
            assertTrue("${scheme.displayName} 未覆盖音节: $unexpected", unexpected.isEmpty())
        }
    }

    /** 键位表规模下限：任何一次重新生成若大幅丢数据，立刻失败 */
    @Test
    fun 键位表规模_无异常缩水() {
        for (scheme in ShuangpinScheme.SHUANGPIN_ONLY) {
            val codes = scheme.table!!.codes.size
            assertTrue("${scheme.displayName} 码数仅 $codes", codes >= 400)
        }
    }

    /**
     * 码表键的形态：**两键**，第一键是字母、第二键是字母或分号。
     *
     * `finalsByKey` 按 `code[1]` 反推键面提示、`packedCodes` 按两键打包 —— 两者都默认「码一定两键」。
     * 一字符码（abbrev 一类）会让反推直接越界（表在键盘首次弹出时构建 ⇒ 崩在弹键盘那一刻）。
     */
    @Test
    fun 码表键_必须是两键且落在字母或分号() {
        for (scheme in ShuangpinScheme.SHUANGPIN_ONLY) {
            val table = scheme.table!!
            for (code in table.codes.keys) {
                assertEquals("${scheme.displayName} 的码「$code」不是两键", 2, code.length)
                assertTrue(
                    "${scheme.displayName} 的码「$code」含字母 / 分号之外的字符",
                    code[0] in 'a'..'z' && (code[1] in 'a'..'z' || code[1] == ';'),
                )
            }
        }
    }

    /** 方案表与枚举必须一一对应：多出来的表没人取、白预热（`Shuangpin.warmUpAll` 会全建） */
    @Test
    fun 方案表与枚举一一对应() {
        assertEquals(
            "SHUANGPIN_TABLES 与双拼方案数不一致",
            ShuangpinScheme.SHUANGPIN_ONLY.size,
            SHUANGPIN_TABLES.size,
        )
        for (scheme in ShuangpinScheme.SHUANGPIN_ONLY) {
            assertTrue("${scheme.displayName} 取不到键位表", scheme.table != null)
        }
    }

    /**
     * 键位数据的**内容哈希**（`ShuangpinSchemes.kt` 是生成物，手改不会被编译或上面任何用例发现）。
     *
     * 这套表是「数据与生成端漂移」的典型地带：改一个音节照样编译、照样跑绿，
     * 只有真机按键才发现行为变了。哈希钉住整份内容，改了就必须在此显式更新（＝承认这次数据变化）。
     * **重新生成后按失败信息里的实际值更新**，别反过来为了让它绿去改数据。
     */
    @Test
    fun 键位数据被手改会被发现() {
        val expected = mapOf(
            // 方案 to Triple(声母数, 声母哈希, 码表哈希)
            ShuangpinScheme.ZIRANMA to Triple(23, "c3ad95e0c53ab9ac", "df221f370ed5b604"),
            ShuangpinScheme.FLYPY to Triple(23, "c3ad95e0c53ab9ac", "6f5bc7228622b0d8"),
            ShuangpinScheme.SOGOU to Triple(23, "c3ad95e0c53ab9ac", "0e0d6450aee65e5d"),
            ShuangpinScheme.MSPY to Triple(23, "c3ad95e0c53ab9ac", "c5504c39adb77c44"),
            ShuangpinScheme.ZIGUANG to Triple(23, "9e5d9aee81581c45", "b362e9ee626b53d7"),
            ShuangpinScheme.ABC to Triple(23, "17f13a3fb7e930d9", "cdc55f7d4faa8ffc"),
            ShuangpinScheme.JIAJIA to Triple(23, "0bb10ae2d9e57f7b", "384234f447d8df37"),
            ShuangpinScheme.SHOUDAO to Triple(23, "73308da334fab393", "13829a3556c7db16"),
        )
        for ((scheme, want) in expected) {
            val table = scheme.table!!
            assertEquals("${scheme.displayName} 声母表条数", want.first, table.initials.size)
            assertEquals(
                "${scheme.displayName} 声母表内容变了（${table.initials.size} 条）",
                want.second,
                sha16(table.initials.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }),
            )
            assertEquals(
                "${scheme.displayName} 码表内容变了（${table.codes.size} 条）",
                want.third,
                sha16(table.codes.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }),
            )
        }
    }

    /**
     * 生成器模板与源码头部必须逐行一致（**必查 9**：此前没有任何守卫钉生成端）。
     *
     * 实测漂移：模板长期停在打包索引改造之前 —— 重跑 `gen_shuangpin_tables.py` 会删掉
     * `packedCodes` / `codeOf` / `companion object`，`PinyinEngine` 的 `table.codeOf(...)` 直接编译不过。
     * 文本部分（KDoc、音节数）同理会静默回退到旧稿。
     *
     * 只比头部（类与函数实现）：数据块由 schema 决定，内容由上面的哈希钉住。
     */
    @Test
    fun 生成器模板与源码头部必须逐行一致() {
        val py = TestSources.pyCode(
            TestSources.rawSource(
                "tools/dict_builder/gen_shuangpin_tables.py",
                "../tools/dict_builder/gen_shuangpin_tables.py",
            ),
        )
        val open = "KT_HEADER = '''"
        val start = py.indexOf(open)
        assertTrue("生成器里找不到 KT_HEADER 字面量（被改名或注释掉了？）", start >= 0)
        val bodyStart = start + open.length
        val bodyEnd = py.indexOf("'''", bodyStart)
        assertTrue("KT_HEADER 字面量没有闭合", bodyEnd > bodyStart)
        val template = py.substring(bodyStart, bodyEnd)
            // Python 普通字符串字面量：源里写 `\\n`，实际值是 `\n` 两个字符
            .replace("\\\\", "\\")
            .replace("%%", "%")

        val marker = "internal val SHUANGPIN_TABLES: Map<String, Lazy<ShuangpinTable>> = mapOf("
        val src = TestSources.rawSourceOfShortName("ShuangpinSchemes.kt").replace("\r\n", "\n")
        val idx = src.indexOf(marker)
        assertTrue("源码头部结构变了：找不到「$marker」", idx >= 0)
        val head = src.substring(0, idx + marker.length) + "\n"

        // 音节数是模板里唯一的占位（%d）：生成器按资产条数填，两边必须同步
        val count = readSyllables().size
        assertTrue("源码头部写的音节数不是 $count ——「的 $count 个合法音节」必须在", "的 $count 个合法音节" in head)
        assertEquals(
            "生成器模板与 ShuangpinSchemes.kt 头部不一致（只改了一边：重跑生成器会覆盖掉改动）",
            head,
            template.replace("%d", count.toString()),
        )
    }

    private fun sha16(s: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun readSyllables(): List<String> {
        val candidates = listOf(
            "src/main/assets/pinyin_syllables.txt",
            "app/src/main/assets/pinyin_syllables.txt",
        )
        for (path in candidates) {
            val f = File(path)
            if (f.isFile) return f.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            // 文本资产自 2026-09-26 起以 .xz 存进 APK（体积余量），测试按短名取、自动解压
            val xz = File("$path.xz")
            if (xz.isFile) {
                val text = org.tukaani.xz.XZInputStream(xz.inputStream())
                    .use { String(it.readBytes(), Charsets.UTF_8) }
                return text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        throw AssertionError("未找到音节表，尝试过: $candidates")
    }

    private companion object {
        /**
         * 双拼编不出来的音节（rime 同样编不出，项目也未收入词库）：
         * `hng` / `hm` / `m` / `n` 是鼻音叹词（词库 0 条，紫光方案里 `hm` 还与 `hun` 同码）。
         *
         * ⚠ `junding` 曾在表里（词库「均订」行的脏数据，7 字母非音节），2026-09-27 已从
         * `pinyin_syllables.txt.xz` 剔除，故不再列入豁免 —— 表回归 421 个合法音节。
         */
        val UNENCODABLE = setOf("hng", "hm", "m", "n")

        /**
         * 「两键一音节」模型下同码让位的写法（一码只能映射一个音节，必须牺牲一个）：
         *  - `lo` 让给 `luo`（罗/落远比 咯/啰 常用；全拼下 lo 仍可输入）；
         *  - `lve` / `nve` 让给 `lue` / `nue`：词库里的 lve/nve 词条依旧能命中，
         *    因为 `charsFor` / `phraseKeysOf` 都有 ue↔ve 变体回退（`PinyinEngine.ueVeVariant`），
         *    只是不走「码」这条入口（`UmlautSyllableTest` 钉住这条回退）；
         *  - `ng` 让给 `neng` / `nang` / `niang`（词库 0 条）。
         */
        val HOMOPHONE_SACRIFICE = setOf("lo", "lve", "nve", "ng")

        /**
         * 分方案的额外让位项（[HOMOPHONE_SACRIFICE] 之外）。
         *
         * 首道双拼：`k` 键 = [en, ia] ⇒ `den` 让给 `dia`（扽只在二级档、默认档打不出，嗲是常用字）；
         * `l` 键 = [ai, ue] ⇒ `lue` / `nue` 让给 `lai` / `nai`。这三个音节在其余 7 套里都编得出来，
         * 放进全局集合会连带放宽它们，所以按方案收口（`lve` / `nve` 在首道另有码 `lb` / `nb`）。
         */
        val SCHEME_SACRIFICE = mapOf(
            ShuangpinScheme.SHOUDAO to setOf("den", "lue", "nue"),
        )
    }
}
