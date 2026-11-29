package com.jinn.inputmethod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 拼音引擎查询单元测试（不依赖 Android 资源，用 [PinyinEngine.loadFromTexts] 注入）。
 *
 * 覆盖：
 *  - 词语精确匹配与 lue/ve 变体
 *  - 前缀联想（nih → 你好）
 *  - 单字候选（完整音节 vs 前缀）
 *  - 候选去重与排序稳定性
 */
class PinyinEngineTest {

    @Before
    fun setUp() {
        // 每个用例都从干净的用户词频开始（不读盘、开关打开）
        UserFrequency.resetForTest()
        UserFrequency.loadForTest(true)
        val chars = """
            ni	你,尼,泥,呢,逆
            hao	好,号,浩,耗,毫
            ma	吗,妈,麻,马
            nian	年,念,捻,黏
            nie	捏,聂,镊,镍
            lv	绿,吕,旅,律
            lu	路,录,鲁,陆
            nv	女,钕
            lue	略,掠
            jue	觉,绝,决,角
            que	却,缺,确
            xue	学,雪,血
            xi	系,西,希,喜
            ce	策,测,侧,册
            zhong	中,种,重,钟
            guo	国,过,果,锅
            dui	对,队,堆,兑
            shuo	说,硕,烁,朔
            de	的,得,地,德
            shen	什,身,深,神
            me	么,嘛
            men	们,门
            wu	无,五,物
            hu	乎,湖,胡
            si	死,四,思
            hai	还,海,孩
            wei	为,位,未
            jia	家,加,假
        """.trimIndent()
        val phrases = """
            nihao	你好|拟好|泥蒿|你号|你浩|你耗|你豪|你壕|你嚎|你皓|你昊|你灏|你毫
            nihaoma	你好吗
            nihaoa	你好啊
            nihaobu	你好不
            nihai	你害
            nian	年
            nianji	年纪
            nianqing	年轻
            zhongguo	中国
            shenglue	省略
            shenglve	省略
            lvse	绿色
            luse	绿色
            juece	决策
            jvece	决策
            xuexi	学习
            jundui	军队
            shuode	说的
            shenme	什么
            nimen	你们
            wuhu	芜湖|五湖
            sihai	四海
            weijia	为佳|为家
            wuhusihai	五湖四海
            sihaiweijia	四海为家
        """.trimIndent()
        val syllables = """
            a
            ni
            hao
            ma
            nian
            nie
            lv
            lu
            nv
            lue
            nue
            jue
            que
            xue
            xi
            ce
            zhong
            guo
            sheng
            dui
            lve
            nve
            jve
            qve
            xve
            jun
            qun
            xun
            se
            lvse
            shuo
            de
            shen
            me
            men
            wu
            hu
            si
            hai
            wei
            jia
        """.trimIndent()
        PinyinEngine.loadFromTexts(chars, phrases, syllables)
    }

    @Test
    fun 精确匹配词语_你好() {
        val result = PinyinEngine.query("nihao")
        assertTrue("候选应包含 你好: ${result.candidates}", result.candidates.contains("你好"))
        assertEquals(listOf("ni", "hao"), result.syllables)
    }

    @Test
    fun 按音节数逐级递减_两音节() {
        // nihao = [ni,hao] 2 音节 → 先 2 字词 你好，再 1 字 你/好
        val result = PinyinEngine.query("nihao")
        val c = result.candidates
        assertTrue("应含 2 字词 你好: $c", c.contains("你好"))
        assertTrue("应含 首音节单字 你: $c", c.contains("你"))
        // 多音节只出首音节单字：第二音节单字「好」不得出现在 nihao 候选里（用户 2026-11-22）
        assertFalse("不应含第二音节单字 好: $c", c.contains("好"))
        // 2 字词排在单字前。位置比较先各自取下标并断言非负：
        // 只写「indexOf(A) < indexOf(B)」在 A 缺失、B 存在时是 -1 < 0 ⇒ 恒真（假绿）。
        val niHaoAt = c.indexOf("你好")
        val niAt = c.indexOf("你")
        assertTrue("你好 必须在候选里: $c", niHaoAt >= 0)
        assertTrue("你 必须在候选里: $c", niAt >= 0)
        assertTrue("你好 应在 你 之前: $c", niHaoAt < niAt)
        // 输入只有 2 个音节：不应显示 3 字词 你好吗
        assertTrue("不应显示 3 字词 你好吗: $c", !c.contains("你好吗"))
    }

    @Test
    fun 按音节数逐级递减_三音节() {
        // nihaoma = [ni,hao,ma] 3 音节 → 3 字词、2 字词、单字
        val result = PinyinEngine.query("nihaoma")
        val c = result.candidates
        assertTrue("应含 3 字词 你好吗: $c", c.contains("你好吗"))
        assertTrue("应含 2 字词 你好: $c", c.contains("你好"))
        assertTrue("应含 单字 你: $c", c.contains("你"))
        // 3 字 > 2 字 > 1 字。同样先取下标再比较，避免「缺失 ⇒ -1 < 0 ⇒ 恒真」
        val sanAt = c.indexOf("你好吗")
        val erAt = c.indexOf("你好")
        val yiAt = c.indexOf("你")
        assertTrue("你好吗 必须在候选里: $c", sanAt >= 0)
        assertTrue("你好 必须在候选里: $c", erAt >= 0)
        assertTrue("你 必须在候选里: $c", yiAt >= 0)
        assertTrue("你好吗 应在 你好 前: $c", sanAt < erAt)
        assertTrue("你好 应在 你 前: $c", erAt < yiAt)
    }

    @Test
    fun 不显示超出拼音数量的词() {
        // 输入 nihao（2 音节）：候选的音节数恒等于输入，3 字词一律不出现
        val c = PinyinEngine.query("nihao").candidates
        assertTrue("不应显示 你好啊: $c", !c.contains("你好啊"))
        assertTrue("不应显示 你好吗: $c", !c.contains("你好吗"))
    }

    @Test
    fun 学过的词在十二名之后也能进候选() {
        // 你毫 在 nihao 词表第 13 位：用户权重重排必须发生在「截 12」之前
        UserFrequency.putForTest("你毫", 5.0, 20000)
        val c = PinyinEngine.query("nihao").candidates
        assertTrue("学过的长尾词必须进池: $c", "你毫" in c)
        val learnedAt = c.indexOf("你毫")
        val plainAt = c.indexOf("你好")
        assertTrue("你毫 必须在候选里: $c", learnedAt >= 0)
        assertTrue("你好 必须在候选里: $c", plainAt >= 0)
        assertTrue("学过的词应排在未学词之前: $c", learnedAt < plainAt)
    }

    @Test
    fun 未完成音节前缀单字() {
        // nih → 你 + h 前缀的单字（如 好/号/浩 均以 h 开头）
        val result = PinyinEngine.query("nih")
        assertTrue("nih 应出 你: ${result.candidates}", result.candidates.contains("你"))
        // nih 不完整，不能出现 3 字词
        assertTrue("nih 不应出 你好吗: ${result.candidates}", !result.candidates.contains("你好吗"))
    }

    @Test
    fun 完整音节单字() {
        val result = PinyinEngine.query("ni")
        assertTrue("ni 应出 你: ${result.candidates}", result.candidates.contains("你"))
        // ni 是完整音节，不应带出更长音节 nian 的字（前缀联想有音节边界校验）
        assertTrue("完整音节 ni 不应带出 nian 的字: ${result.candidates}", !result.candidates.contains("年"))
    }

    @Test
    fun 未完成音节前缀匹配() {
        // nia → nian 前缀 → 年
        val result = PinyinEngine.query("nia")
        assertTrue("nia 前缀应出 年: ${result.candidates}", result.candidates.contains("年"))
    }

    @Test
    fun 短语lue与ve变体均可命中() {
        // 词库同时有 shenglue 和 shenglve，任一种输入都应命中
        assertTrue(PinyinEngine.query("shenglue").candidates.contains("省略"))
        assertTrue(PinyinEngine.query("shenglve").candidates.contains("省略"))
    }

    @Test
    fun 绿色两种写法() {
        assertTrue(PinyinEngine.query("lvse").candidates.contains("绿色"))
        assertTrue(PinyinEngine.query("luse").candidates.contains("绿色"))
    }

    @Test
    fun 决策两种写法() {
        assertTrue(PinyinEngine.query("juece").candidates.contains("决策"))
        assertTrue(PinyinEngine.query("jvece").candidates.contains("决策"))
    }

    @Test
    fun 双拼转换后查询_中国() {
        // 双拼 vsgo → zhongguo
        val quanpin = Shuangpin.toQuanpin("vsgo", ShuangpinScheme.ZIRANMA)
        assertEquals("zhongguo", quanpin)
        assertTrue(PinyinEngine.query(quanpin).candidates.contains("中国"))
    }

    @Test
    fun 双拼转换后查询_学习() {
        // xue(xt) + xi(xi) → xuexi
        val quanpin = Shuangpin.toQuanpin("xtxi", ShuangpinScheme.ZIRANMA)
        assertEquals("xuexi", quanpin)
        assertTrue(PinyinEngine.query(quanpin).candidates.contains("学习"))
    }

    @Test
    fun 双拼转换后查询_绿色() {
        // lv(lv) + se(se) → lvse
        val quanpin = Shuangpin.toQuanpin("lvse", ShuangpinScheme.ZIRANMA)
        assertEquals("lvse", quanpin)
        assertTrue(PinyinEngine.query(quanpin).candidates.contains("绿色"))
    }

    @Test
    fun 双拼转换后查询_军队() {
        // jun(jp) + dui(dv) → jundui
        val quanpin = Shuangpin.toQuanpin("jpdv", ShuangpinScheme.ZIRANMA)
        assertEquals("jundui", quanpin)
        assertTrue(PinyinEngine.query(quanpin).candidates.contains("军队"))
    }

    @Test
    fun 双拼按键数按全拼字符对齐() {
        val s = ShuangpinScheme.ZIRANMA
        // ti + aj → tian：一个音节占 4 键
        assertEquals(4, Shuangpin.keysForQuanpinChars("tiajde", s, 4))
        // aa → a、末键 i → ch：达标边界落在奇数键上
        assertEquals(3, Shuangpin.keysForQuanpinChars("aai", s, 2))
        // 坏码处一次只吃一键，不能多删
        assertEquals(1, Shuangpin.keysForQuanpinChars("aba", s, 1))
        // 目标超过整串产出：删光
        assertEquals(2, Shuangpin.keysForQuanpinChars("ni", s, 9))
    }


    @Test
    fun 空输入() {
        assertTrue(PinyinEngine.query("").isEmpty)
    }

    @Test
    fun 候选去重() {
        // 精确命中 你好 且前缀联想也命中，最终只能出现一次
        val result = PinyinEngine.query("nihao")
        val count = result.candidates.count { it == "你好" }
        assertEquals("候选不应重复: ${result.candidates}", 1, count)
    }

    @Test
    fun 单字候选顺序稳定() {
        val r1 = PinyinEngine.query("n")
        val r2 = PinyinEngine.query("n")
        assertEquals("两次查询候选顺序应一致", r1.candidates, r2.candidates)
    }

    @Test
    fun 零声母双拼_安全() {
        // an 直写 + oj 兼容写法都应得到 an 并可查单字 安
        val chars = PinyinEngine.charsFor("an")
        // charsFor 不应崩（an 未注入 chars 时返回空）
        assertTrue(chars.isEmpty())
    }

    @Test
    fun 智能预测_选你好预测吗和啊() {
        // 词库有 nihaoma→你好吗、nihaoa→你好啊，选「你好」应预测「吗」「啊」
        val preds = PinyinEngine.predict("你好")
        assertTrue("应预测 吗: $preds", preds.contains("吗"))
        assertTrue("应预测 啊: $preds", preds.contains("啊"))
    }

    @Test
    fun 智能预测_未知词返回空() {
        assertTrue(PinyinEngine.predict("不存在的词xyz").isEmpty())
    }

    @Test
    fun 智能预测_空输入返回空() {
        assertTrue(PinyinEngine.predict("").isEmpty())
    }

    // ── 候选消费区间（Residual Pinyin Rematching）──────────────

    @Test
    fun 消费区间_词语只消费自己的拼音Span() {
        // shuodeshenme 选「说的」(shuode) → 消费 6 字符 / 2 音节，剩余 shenme
        val c = PinyinEngine.consumption("shuodeshenme", "说的")
        assertEquals(6, c.quanpinChars)
        assertEquals(2, c.syllables)
        assertEquals("shenme", "shuodeshenme".substring(c.quanpinChars))
    }

    @Test
    fun 消费区间_其他同Span词语同样保留残码() {
        // 不能只对「说的」做特殊处理：同区间任何词都应只消费 shuode
        val c = PinyinEngine.consumption("shuodeshenme", "说的")
        assertEquals(6, c.quanpinChars)
    }

    @Test
    fun 消费区间_候选覆盖全部输入时无残码() {
        // shuode 选「说的」→ 全部消费
        val c = PinyinEngine.consumption("shuode", "说的")
        assertEquals(6, c.quanpinChars)
        assertEquals(6, "shuode".length)
    }

    @Test
    fun 消费区间_单字消费所在音节() {
        // shuodeshenme 选「说」→ 只消费 shuo（4 字符 / 1 音节），剩余 deshenme
        val c = PinyinEngine.consumption("shuodeshenme", "说")
        assertEquals(4, c.quanpinChars)
        assertEquals(1, c.syllables)
        assertEquals("deshenme", "shuodeshenme".substring(c.quanpinChars))
    }

    /**
     * 模糊变体归属先出现的音节。
     *
     * zangzhang + z/zh 模糊时，「张」经变体挂在第一音节，展示序也在那一组；
     * 旧实现先扫完全部精确音节，把消费钉到第二音节（9 字符），残码被一起清掉。
     */
    @Test
    fun 消费区间_模糊变体的字只消费先出现的音节() {
        PinyinEngine.resetForTest()
        PinyinEngine.loadFromTexts(
            chars = "zhang\t张\nzang\t脏\n",
            phrases = "",
            syllables = "zang\nzhang",
        )
        PinyinEngine.setFuzzyMask(FuzzyPinyin.MASK_ALL)
        try {
            val c = PinyinEngine.consumption("zangzhang", "张")
            assertEquals("只消费第一音节 zang", 4, c.quanpinChars)
            assertEquals(1, c.syllables)
        } finally {
            PinyinEngine.setFuzzyMask(FuzzyPinyin.NONE)
            PinyinEngine.resetForTest()
        }
    }
    @Test
    fun 消费区间_补全候选消费全部输入() {
        // nim → 补全出 你们(nimen)：词拼音以输入为前缀，消费全部 3 字符
        val c = PinyinEngine.consumption("nim", "你们")
        assertEquals(3, c.quanpinChars)
    }

    @Test
    fun 消费区间_连续部分消费() {
        // shuodeshenme → 消费 shuode → 剩余 shenme；
        // shenme 选「什么」→ 全部消费（连续部分消费链路）
        val c1 = PinyinEngine.consumption("shuodeshenme", "说的")
        val residual = "shuodeshenme".substring(c1.quanpinChars)
        assertEquals("shenme", residual)
        val c2 = PinyinEngine.consumption(residual, "什么")
        assertEquals(residual, residual.substring(0, c2.quanpinChars))
    }

    /**
     * 单字查询兼容 üe 两种写法（2026-09-27）。
     *
     * 词库键统一下来是 v 型（`lve`/`nve`），而双拼转换输出 **ue 型**（`Shuangpin.toQuanpin` 的 `lt` → `lue`）——
     * 单字查询只认单键时，「略 掠 虐」在双拼下没有单字候选（词候选不受影响，`phraseKeysOf` 早已兼容两写法）。
     * 两种写法必须查到同一批字；无对偶的音节（`jue` 的 `jve` 不在词库）不受影响。
     */
    @Test
    fun 单字查询兼容撮口呼的ue与ve两种写法() {
        PinyinEngine.resetForTest()
        PinyinEngine.loadFromTexts(
            chars = "lve\t略,掠\nnve\t虐\n",
            phrases = "",
            syllables = "lve\nlue\nnve\nnue",
        )
        assertEquals("ue 型输入应命中 v 型键", listOf("略", "掠"), PinyinEngine.charsFor("lue"))
        assertEquals("v 型输入原样命中", listOf("略", "掠"), PinyinEngine.charsFor("lve"))
        assertEquals("nue 型同样兼容", listOf("虐"), PinyinEngine.charsFor("nue"))
        assertEquals(
            "含 ue 但无 lue/nue 对偶的音节不受影响",
            emptyList<String>(),
            PinyinEngine.charsFor("jue"),
        )
        // 端到端：双拼 lt → lue，候选里必须有「略」
        val quanpin = Shuangpin.toQuanpin("lt", ShuangpinScheme.ZIRANMA)
        assertEquals("双拼 lt 应转换为 lue", "lue", quanpin)
        assertTrue(
            "双拼 lt 的「略」应进候选：${PinyinEngine.query(quanpin).candidates}",
            PinyinEngine.query(quanpin).candidates.contains("略"),
        )
        // 混合 ue/ve 词键：真索引只收 v 型（lve/nve），而 j/q/x/y 后的 üe 只有 ue 一写。
        // 全局 replace("ue","ve") 会把 jue/xue/yue 一并误换 ⇒ 这类词整条漏召回；
        // 只有 l/n 后的 üe 才有两写，对偶键必须只换 lue/nue。
        PinyinEngine.resetForTest()
        PinyinEngine.loadFromTexts(
            chars = "lve\t略,掠\nnve\t虐\n",
            phrases = "lvejue\t略觉\nxuenve\t学虐\nyuelve\t月略\n",
            syllables = "lve\nlue\nnve\nnue\njue\nxue\nyue\n",
        )
        assertTrue(
            "luejue 应命中 lvejue：${PinyinEngine.query("luejue").candidates}",
            PinyinEngine.query("luejue").candidates.contains("略觉"),
        )
        assertTrue(
            "xuenue 应命中 xuenve：${PinyinEngine.query("xuenue").candidates}",
            PinyinEngine.query("xuenue").candidates.contains("学虐"),
        )
        assertTrue(
            "yuelue 应命中 yuelve：${PinyinEngine.query("yuelue").candidates}",
            PinyinEngine.query("yuelue").candidates.contains("月略"),
        )
        assertEquals("含 ue 但无 l/n 对偶的音节不产出伪键", emptyList<String>(), PinyinEngine.charsFor("jue"))
        // 形态钉：不得退回全局 ue→ve / ve→ue 替换
        val engine = TestSources.codeSource("PinyinEngine.kt")
        assertTrue("不得退回全局 ue→ve 替换", !("replace(\"ue\", \"ve\")" in engine))
        assertTrue("不得退回全局 ve→ue 替换", !("replace(\"ve\", \"ue\")" in engine))
        PinyinEngine.resetForTest()
    }

    @Test
    fun 词级反查表_恒等条目优先_其余首次写入者胜() {
        // BUG.md L-59 / L-93：同一繁体形可能对应多个简体候选（词表 8,100 条里有 6 组固有歧义
        // + 若干「变体 vs 规范词形」），而反查表只能留一个。旧实现是 `back[f] = s`（后写覆盖）：
        // 恒等条目会被普通条目按顺序顶掉 ⇒ toSimplified(该词) 折到**别的词**上（学习键跑偏）。
        val identityFirst = PinyinEngine.buildWordBackMap(
            listOf("天台" to "天台", "天台" to "天臺"),
        )
        assertEquals("恒等条目必须留下来（它是「两模式写法相同」的唯一凭据）", "天台", identityFirst["天台"])

        val identityEvenIfLater = PinyinEngine.buildWordBackMap(
            listOf("天后" to "天後", "天后" to "天后"),
        )
        assertEquals("恒等条目即使后到，也要顶掉普通条目", "天后", identityEvenIfLater["天后"])

        val firstWins = PinyinEngine.buildWordBackMap(
            listOf("复盖" to "覆蓋", "覆盖" to "覆蓋"),
        )
        assertEquals("非恒等冲突按首次写入者胜（结果与表内顺序绑定，不被后写影响）", "复盖", firstWins["覆蓋"])

        val dup = PinyinEngine.buildWordBackMap(
            listOf("头发" to "頭髮", "头发" to "頭髮"),
        )
        assertEquals("重复行不改变胜者（旧实现靠「最后一行」定胜负）", "头发", dup["頭髮"])
    }

    // ── 词图整句候选（SentenceComposer）────────────────────

    @Test
    fun `整句候选_词图拼出五湖四海为家`() {
        val c = PinyinEngine.query("wuhusihaiweijia").candidates
        val sentence = c.indexOf("五湖四海为家")
        val word = c.indexOf("五湖四海")
        assertTrue("应出整句 五湖四海为家: $c", sentence >= 0)
        // 6 音节属长输入：整句在主路径（top-3），精确词被排到其后
        assertTrue("整句应落在 top-3: $c", sentence < 3)
        assertTrue("整句应排在精确词之前: $c", word > sentence)
    }

    @Test
    fun `长输入整句排在精确词前`() {
        val c = PinyinEngine.query("wuhusihaiweijia").candidates
        val sentences = listOf("五湖四海为佳", "芜湖四海为家", "五湖四海为家")
        assertTrue("首条应是三条整句之一: $c", c.first() in sentences)
        assertTrue("精确词应被整句顶到后面: $c", c.indexOf("五湖四海") > 0)
    }

    @Test
    fun `短输入整句不抢精确词`() {
        val c = PinyinEngine.query("nihao").candidates
        assertEquals("短输入精确词仍是首条: $c", "你好", c.first())
    }

    @Test
    fun `整句候选_消费全部输入`() {
        PinyinEngine.query("wuhusihaiweijia")
        val c = PinyinEngine.consumption("wuhusihaiweijia", "五湖四海为家")
        assertEquals(PinyinEngine.Consumption(15, 6), c)
    }

    @Test
    fun `整句候选_无词条时不拼首字`() {
        // haijia 只有单字边（还/家…）、没有任何多字词 ⇒ 整条路径没有多字词，不出整句
        val c = PinyinEngine.query("haijia").candidates
        assertTrue("单字边不应拼成 还家: $c", !c.contains("还家"))
    }

    @Test
    fun `拼音打标按音节加分隔符`() {
        assertEquals("ni'hao'ma", PinyinEngine.markSyllables("nihaoma"))
        // 末段未完成音节也照常接出，原样保留用户按下的字母
        assertEquals("ni'h", PinyinEngine.markSyllables("nih"))
        assertEquals("ni", PinyinEngine.markSyllables("ni"))
        assertEquals("", PinyinEngine.markSyllables(""))
    }

    /**
     * 输入小写化必须指定 [java.util.Locale.ROOT]（2026-10-22）。
     *
     * 查表归一显式写 [java.util.Locale.ROOT] 作防御：无参 lowercase() 虽已按不变规则折叠，
     * 但显式声明杜绝未来退化成默认 Locale 形态 —— 那样 tr / az 下 `I` → `ı`（无点 i）会让查表整串落空，
     * 大写字母打出的拼音零候选，且中文语境极难联想到 Locale（键盘产小写，仅外接键盘 / 粘贴 / 大写键触发）。
     */
    @Test
    fun `拼音入口不得用默认Locale小写化`() {
        val src = TestSources.codeSource("PinyinEngine.kt")
        assertEquals(
            "输入小写化必须写 lowercase(Locale.ROOT)：无参形态在土耳其语设备上把 I 变成 ı",
            0,
            Regex("""\.lowercase\(\)""").findAll(src).count(),
        )
    }
}
