package com.jinn.inputmethod

/**
 * 9 键全拼（T9）解码器：仅用于全拼模式（[ShuangpinScheme.QUANPIN_T9]）。
 *
 * 将九宫格数字序列（`2`–`9`，`'`/`1` 作手动分词符）结合已锁定前缀音节切分为全拼路径，
 * 并利用词库与词频制导排序，返回候选、顶栏分词拼音、左侧可选音节列表及每个候选的
 * 按键消费跨度（供残码保留）。
 */
internal object T9Pinyin {

    internal const val MAX_T9_KEYS = 24
    private const val BEAM_WIDTH = 24
    private const val MAX_SYLLABLES_PER_STEP = 6
    private const val MAX_PATHS = 16
    private const val MAX_SIDEBAR_SYLLABLES = 24
    private val SINGLE_CHAR_WEIGHTS = doubleArrayOf(2.47, 2.32, 2.18, 1.95, 1.75, 1.55)

    private data class ReverseIndex(
        val exactByDigits: Map<String, List<String>>,
        val partialByDigits: Map<String, List<String>>,
    )

    @Volatile
    private var cachedIndex: ReverseIndex? = null
    private val indexLock = Any()

    /** 词库加载或测试重置时清空反向数字索引 */
    fun invalidateIndex() {
        cachedIndex = null
    }

    /** 单个字母映射到 T9 按键数字（'2'..'9'），非字母返回 null */
    fun digitOf(c: Char): Char? = when (c.lowercaseChar()) {
        'a', 'b', 'c' -> '2'
        'd', 'e', 'f' -> '3'
        'g', 'h', 'i' -> '4'
        'j', 'k', 'l' -> '5'
        'm', 'n', 'o' -> '6'
        'p', 'q', 'r', 's' -> '7'
        't', 'u', 'v' -> '8'
        'w', 'x', 'y', 'z' -> '9'
        else -> null
    }

    /** 拼音音节转为 T9 数字串 */
    fun digitsOf(syllable: String): String {
        val sb = StringBuilder(syllable.length)
        for (c in syllable) {
            digitOf(c)?.let { sb.append(it) }
        }
        return sb.toString()
    }

    private fun isSeparator(c: Char): Boolean = c == '\'' || c == '1'

    private fun wordMatchesSyllableCount(word: String, syllableCount: Int): Boolean =
        word.codePointCount(0, word.length) == syllableCount

    private fun getOrBuildIndex(): ReverseIndex {
        cachedIndex?.let { return it }
        synchronized(indexLock) {
            cachedIndex?.let { return it }
            val syllables = PinyinEngine.t9ValidSyllables()
            val exactTmp = HashMap<String, MutableList<String>>(512)
            val partialTmp = HashMap<String, LinkedHashSet<String>>(256)

            // 音节排序：有单字且在混合表/常用字表中越靠前、字表越丰富者排前
            val rankedSyllables = syllables.sortedWith(
                compareByDescending<String> { syl ->
                    val chars = PinyinEngine.charsFor(syl)
                    val hasMix = PinyinEngine.t9MixRank(syl) != null
                    (if (chars.isNotEmpty()) 10_000 else 0) +
                        (if (hasMix) 2_000 else 0) +
                        minOf(chars.size, 60) * 10
                }.thenBy { it.length }.thenBy { it },
            )

            for (syl in rankedSyllables) {
                val d = digitsOf(syl)
                if (d.isEmpty()) continue
                exactTmp.getOrPut(d) { ArrayList(4) }.add(syl)
                for (len in 1 until d.length) {
                    val pd = d.substring(0, len)
                    val ps = syl.substring(0, len)
                    partialTmp.getOrPut(pd) { LinkedHashSet() }.add(ps)
                }
            }
            val built = ReverseIndex(
                exactByDigits = exactTmp,
                partialByDigits = partialTmp.mapValues { it.value.toList() },
            )
            cachedIndex = built
            return built
        }
    }

    private data class PathState(
        val syllables: List<String>,
        val keySpans: IntArray, // 每音节消费的 raw digits 字符数（含紧随分隔符）
        val partial: String,
        val partialSpan: Int,
        val stepCost: Int,
        val score: Int,
    )

    private data class ScoredCand(
        val word: String,
        val noteKey: String?,
        val span: Int,
        val score: Double,
    )

    private fun bestMatchingPhraseFreq(key: String, syllableCount: Int): Int? {
        var hitAny = false
        var bestFreq = 0
        val found = PinyinEngine.t9PhrasesFor(key)
        if (found != null) {
            for (w in found) {
                if (!wordMatchesSyllableCount(w, syllableCount)) continue
                hitAny = true
                val f = PinyinEngine.t9BasePhraseFreq(key, w)
                if (f > bestFreq) bestFreq = f
                if (bestFreq >= 250) break
            }
        }
        if (!hitAny && UserPhrases.forPinyin(key).isNotEmpty()) {
            hitAny = true
            bestFreq = 200
        }
        return if (!hitAny) null else if (bestFreq > 0) bestFreq else 60
    }

    private fun pathPhraseBonus(syls: List<String>, totalDigits: Int): Int {
        val n = syls.size
        if (n == 0) return 0
        if (n == 1) {
            return if (syls[0].length == totalDigits && totalDigits >= 2 && PinyinEngine.charsFor(syls[0]).isNotEmpty()) {
                152_000
            } else {
                0
            }
        }
        val fullKey = syls.joinToString("")
        bestMatchingPhraseFreq(fullKey, n)?.let { f -> return 120_000 + f * 200 }
        if (n < 3) return 0

        var best = 0
        if (n == 4) {
            val f1 = bestMatchingPhraseFreq(syls[0] + syls[1], 2)
            val f2 = bestMatchingPhraseFreq(syls[2] + syls[3], 2)
            if (f1 != null && f2 != null) {
                best = maxOf(best, 105_000 + (f1 + f2) * 110)
            }
        }
        bestMatchingPhraseFreq(syls.take(n - 1).joinToString(""), n - 1)?.let { f ->
            best = maxOf(best, 62_000 + f * 120)
        }
        if (n >= 4) {
            bestMatchingPhraseFreq(syls.takeLast(3).joinToString(""), 3)?.let { f ->
                val headRem = n - 3
                val hb = if (headRem >= 2) bestMatchingPhraseFreq(syls.take(headRem).joinToString(""), headRem) ?: 0 else 0
                val base = if (hb > 0) 105_000 else 58_000
                best = maxOf(best, base + (f + hb) * 110)
            }
        }
        bestMatchingPhraseFreq(syls.takeLast(2).joinToString(""), 2)?.let { f ->
            val headRem = n - 2
            val hb = if (headRem >= 2) bestMatchingPhraseFreq(syls.take(headRem).joinToString(""), headRem) ?: 0 else 0
            val base = if (hb > 0) 105_000 else 48_000
            best = maxOf(best, base + (f + hb) * 100)
        }
        return best
    }

    private fun buildSingleSyllableList(syl: String, includeMultiCharPhrases: Boolean): List<String> {
        val pool = LinkedHashSet<String>(64)
        PinyinEngine.t9PhrasesFor(syl)?.let { arr ->
            val filtered = if (includeMultiCharPhrases) arr.asList() else arr.filter { wordMatchesSyllableCount(it, 1) }
            val shown = PinyinEngine.t9DisplayTake(filtered, 12)
            PinyinEngine.t9NoteKeys(shown, syl)
            pool.addAll(shown)
        }
        val chars = PinyinEngine.t9DisplayTake(PinyinEngine.charsFor(syl), 60)
        PinyinEngine.t9NoteKeys(chars, syl)
        pool.addAll(chars)
        var list = pool.toList()
        PinyinEngine.t9MixRank(syl)?.let { mix ->
            PinyinEngine.t9ReorderByMix(list, mix)?.let { list = it }
        }
        return list
    }

    private fun composeBestSentence(syllables: List<String>): String? {
        val n = syllables.size
        if (n < 2) return null
        val out = StringBuilder(n * 2)
        var i = 0
        while (i < n) {
            var matched: String? = null
            var step = 1
            for (k in minOf(4, n - i) downTo 2) {
                val subKey = syllables.subList(i, i + k).joinToString("")
                val hits = PinyinEngine.t9PhrasesFor(subKey)
                    ?.filter { wordMatchesSyllableCount(it, k) }
                    ?.takeIf { it.isNotEmpty() }
                if (hits != null) {
                    val ranked = UserFrequency.rankWithBaseline(hits.toTypedArray(), { PinyinEngine.toSimplified(it) }) { w, idx ->
                        PinyinEngine.t9PhraseBaseline(subKey, w, idx)
                    }
                    matched = PinyinEngine.t9DisplayTake(ranked.asList(), 1).firstOrNull()
                    if (matched != null) {
                        step = k
                        break
                    }
                }
            }
            if (matched == null) {
                val topChar = PinyinEngine.t9DisplayTake(PinyinEngine.charsFor(syllables[i]), 1).firstOrNull()
                    ?: return null
                out.append(topChar)
            } else {
                out.append(matched)
            }
            i += step
        }
        return out.toString().takeIf { it.isNotEmpty() }
    }

    fun query(rawDigits: String, lockedSyllables: List<String>): PinyinEngine.T9QueryResult {
        if (!PinyinEngine.isLoaded || rawDigits.isEmpty()) {
            return PinyinEngine.T9QueryResult(emptyList(), "", emptyList(), emptyMap())
        }
        val input = if (rawDigits.length > MAX_T9_KEYS) rawDigits.substring(0, MAX_T9_KEYS) else rawDigits
        val index = getOrBuildIndex()

        // 1. 解析并校验已锁定前缀音节
        val validLocked = ArrayList<String>(lockedSyllables.size)
        val lockedSpans = ArrayList<Int>(lockedSyllables.size)
        var cursor = 0
        for (syl in lockedSyllables) {
            val sd = digitsOf(syl)
            if (sd.isEmpty()) continue
            val exact = index.exactByDigits[sd]
            if (exact == null || syl !in exact) continue
            var p = cursor
            var matched = 0
            while (p < input.length && isSeparator(input[p])) p++
            while (p < input.length && matched < sd.length) {
                if (isSeparator(input[p])) break
                if (input[p] != sd[matched]) break
                p++
                matched++
            }
            if (matched != sd.length) break
            while (p < input.length && isSeparator(input[p])) p++
            validLocked.add(syl)
            lockedSpans.add(p - cursor)
            cursor = p
        }

        // 跳过 cursor 处孤立分隔符
        while (cursor < input.length && isSeparator(input[cursor])) cursor++

        // 2. 构建左侧音节筛选栏（取剩余未锁定串首段的合法音节，按长到短）
        val sidebar = buildSidebar(input, cursor, index)

        // 3. 按分隔符将剩余输入分段，对每段做 Beam Search
        val paths = beamSearch(input, cursor, validLocked, lockedSpans, index)
        if (paths.isEmpty()) {
            // 无完整切分时，尝试前缀联想或直接返回数字串展示
            val remClean = input.substring(cursor).filter { !isSeparator(it) }
            val prefixGuess = index.partialByDigits[remClean]?.firstOrNull() ?: remClean
            val chars = if (prefixGuess.isNotEmpty() && prefixGuess[0] in 'a'..'z') {
                PinyinEngine.t9DisplayTake(PinyinEngine.t9MatchCharsByPrefix(prefixGuess), 60)
            } else emptyList()
            val disp = (validLocked + listOfNotNull(prefixGuess.takeIf { it.isNotEmpty() })).joinToString("'")
            val spans = HashMap<String, Int>(chars.size * 2)
            for (c in chars) spans[c] = input.length
            return PinyinEngine.T9QueryResult(chars, disp, sidebar, spans)
        }

        // 4. 顶栏拼音取最高分路径
        val best = paths.first()
        val displayPinyin = buildString {
            append(best.syllables.joinToString("'"))
            if (best.partial.isNotEmpty()) {
                if (isNotEmpty()) append('\'')
                append(best.partial)
            }
        }

        // 5. 汇总候选并精确记录消费的 T9 按键字符数及所属全拼键
        val ordered = LinkedHashSet<String>(64)
        val spans = HashMap<String, Int>(64)
        val pinyinMap = HashMap<String, String>(64)

        fun addCandidate(word: String, span: Int, pinyinKey: String? = null) {
            if (ordered.add(word)) {
                spans[word] = span
                if (!pinyinKey.isNullOrEmpty()) {
                    pinyinMap[word] = pinyinKey
                    PinyinEngine.t9NoteKeys(listOf(word), pinyinKey)
                }
            }
        }

        // 5a. 判断是否为单音节输入（全部路径皆为单音节）
        val singleSyllableMode = best.syllables.size == 1 && best.partial.isEmpty() &&
            paths.all { it.syllables.size == 1 && it.partial.isEmpty() }

        if (singleSyllableMode) {
            val singlePool = LinkedHashSet<String>(64)
            val singleSpans = HashMap<String, Int>(64)
            val singlePinyins = HashMap<String, String>(64)
            for (p in paths) {
                val syl = p.syllables.firstOrNull() ?: continue
                val span = p.keySpans.firstOrNull() ?: input.length
                for (w in buildSingleSyllableList(syl, includeMultiCharPhrases = true)) {
                    if (singlePool.add(w)) {
                        singleSpans[w] = span
                        singlePinyins[w] = syl
                    }
                }
            }
            val ranked = UserFrequency.rankWithBaseline(singlePool.toTypedArray(), { PinyinEngine.toSimplified(it) })
            for (w in ranked) {
                addCandidate(w, singleSpans[w] ?: input.length, singlePinyins[w])
            }
            return PinyinEngine.T9QueryResult(ordered.toList(), displayPinyin, sidebar, spans, pinyinMap)
        }

        // 5b. 跨竞争路径统一按词频汇总结算全消费匹配（多音节词与单音节长串并列排序）
        val pooled = HashMap<String, ScoredCand>(64)
        val fullSingleSyllableTail = ArrayList<Pair<String, String>>(40)

        fun upsert(cand: ScoredCand) {
            val prev = pooled[cand.word]
            if (prev == null || cand.score > prev.score) {
                pooled[cand.word] = cand
            }
        }

        for ((pathIdx, p) in paths.withIndex()) {
            if (p.partial.isNotEmpty()) continue
            if (p.syllables.size >= 2) {
                val fullKey = p.syllables.joinToString("")
                PinyinEngine.t9PhrasesFor(fullKey)
                    ?.filter { wordMatchesSyllableCount(it, p.syllables.size) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { matched ->
                        val ranked = UserFrequency.rankWithBaseline(matched.toTypedArray(), { PinyinEngine.toSimplified(it) }) { w, i ->
                            PinyinEngine.t9PhraseBaseline(fullKey, w, i)
                        }
                        val shown = PinyinEngine.t9DisplayTake(ranked.asList(), 24)
                        for ((ordIdx, w) in shown.withIndex()) {
                            val simp = PinyinEngine.toSimplified(w)
                            val userW = UserFrequency.weightOf(simp)
                            val baseF = PinyinEngine.t9BasePhraseFreq(fullKey, simp)
                            val baseW = if (baseF > 0) 1.2 + (baseF / 255.0) * 1.3 else maxOf(0.25, 0.85 - ordIdx * 0.05)
                            val sc = userW + baseW - pathIdx * 0.002 - ordIdx * 0.0001
                            upsert(ScoredCand(w, fullKey, input.length, sc))
                        }
                    }
                for (up in UserPhrases.forPinyin(fullKey)) {
                    val shown = PinyinEngine.t9DisplayTake(listOf(PinyinEngine.toSimplified(up)), 1).firstOrNull() ?: continue
                    val sc = UserFrequency.weightOf(PinyinEngine.toSimplified(shown)) + 2.35 - pathIdx * 0.002
                    upsert(ScoredCand(shown, fullKey, input.length, sc))
                }
            } else if (p.syllables.size == 1) {
                val syl = p.syllables[0]
                val sylList = buildSingleSyllableList(syl, includeMultiCharPhrases = false)
                val headCount = minOf(SINGLE_CHAR_WEIGHTS.size, sylList.size)
                for (idx in 0 until headCount) {
                    val ch = sylList[idx]
                    val sc = UserFrequency.weightOf(PinyinEngine.toSimplified(ch)) +
                        SINGLE_CHAR_WEIGHTS[idx] - pathIdx * 0.002
                    upsert(ScoredCand(ch, syl, input.length, sc))
                }
                for (idx in headCount until sylList.size) {
                    fullSingleSyllableTail.add(sylList[idx] to syl)
                }
            }
        }

        // 5b-2. 最优路径若无现成全词覆盖（典型为 ≥3 音节长句），补一条整句拼装作兜底
        val sentenceCandidate = if (best.partial.isEmpty() && best.syllables.size >= 2) {
            composeBestSentence(best.syllables)
        } else null
        if (sentenceCandidate != null && sentenceCandidate !in pooled) {
            upsert(ScoredCand(sentenceCandidate, best.syllables.joinToString(""), input.length, 2.05))
        }

        val sortedPooled = pooled.values.sortedByDescending { it.score }
        for (entry in sortedPooled) {
            addCandidate(entry.word, entry.span, entry.noteKey)
        }

        // 5c. 降阶多音节前缀词组（取 top 3 路径）
        for (p in paths.take(3)) {
            if (p.syllables.size >= 2) {
                val maxK = if (p.partial.isEmpty()) p.syllables.size - 1 else p.syllables.size
                for (k in maxK downTo 2) {
                    val subKey = p.syllables.take(k).joinToString("")
                    val subSpan = p.keySpans.take(k).sum()
                    val found = PinyinEngine.t9PhrasesFor(subKey)
                        ?.filter { wordMatchesSyllableCount(it, k) }
                        ?.takeIf { it.isNotEmpty() }
                    if (found != null) {
                        val ranked = UserFrequency.rankWithBaseline(found.toTypedArray(), { PinyinEngine.toSimplified(it) }) { w, i ->
                            PinyinEngine.t9PhraseBaseline(subKey, w, i)
                        }
                        val shown = PinyinEngine.t9DisplayTake(ranked.asList(), 12)
                        for (w in shown) addCandidate(w, subSpan, subKey)
                    }
                    for (up in UserPhrases.forPinyin(subKey)) {
                        val shown = PinyinEngine.t9DisplayTake(listOf(PinyinEngine.toSimplified(up)), 1).firstOrNull() ?: continue
                        addCandidate(shown, subSpan, subKey)
                    }
                }
            }
        }

        // 5d. 末尾不完整声母时的词组补全（取带 partial 的 top 2 路径，按词频排序）
        val partialPaths = paths.filter { it.partial.isNotEmpty() && it.syllables.isNotEmpty() }.take(2)
        if (partialPaths.isNotEmpty()) {
            val compPool = HashMap<String, ScoredCand>(24)
            for ((pIdx, pp) in partialPaths.withIndex()) {
                val base = pp.syllables.joinToString("")
                val targetLen = pp.syllables.size + 1
                val comps = PinyinEngine.t9CompleteSuffixes(pp.partial)
                for (suf in comps.take(6)) {
                    val key = base + suf
                    val matched = PinyinEngine.t9PhrasesFor(key)
                        ?.filter { wordMatchesSyllableCount(it, targetLen) }
                        ?.takeIf { it.isNotEmpty() } ?: continue
                    val ranked = UserFrequency.rankWithBaseline(matched.toTypedArray(), { PinyinEngine.toSimplified(it) }) { w, i ->
                        PinyinEngine.t9PhraseBaseline(key, w, i)
                    }
                    val shown = PinyinEngine.t9DisplayTake(ranked.asList(), 6)
                    for ((ordIdx, w) in shown.withIndex()) {
                        val simp = PinyinEngine.toSimplified(w)
                        val baseF = PinyinEngine.t9BasePhraseFreq(key, simp)
                        val baseW = if (baseF > 0) 1.2 + (baseF / 255.0) * 1.3 else maxOf(0.25, 0.85 - ordIdx * 0.05)
                        val sc = UserFrequency.weightOf(simp) + baseW - pIdx * 0.002 - ordIdx * 0.0001
                        val prev = compPool[w]
                        if (prev == null || sc > prev.score) {
                            compPool[w] = ScoredCand(w, key, input.length, sc)
                        }
                    }
                }
            }
            for (entry in compPool.values.sortedByDescending { it.score }) {
                addCandidate(entry.word, entry.span, entry.noteKey)
            }
        }

        // 5f. 单字兜底：先放满长单音节剩余字，再出各路径首音节单字
        for ((ch, syl) in fullSingleSyllableTail) {
            addCandidate(ch, input.length, syl)
        }
        val seenFirstSyl = HashSet<String>()
        for (p in paths.take(4)) {
            val firstSyl = p.syllables.firstOrNull() ?: continue
            if (!seenFirstSyl.add(firstSyl)) continue
            val firstSpan = p.keySpans.firstOrNull() ?: input.length
            val chars = PinyinEngine.t9DisplayTake(PinyinEngine.charsFor(firstSyl), 40)
            val rankedChars = UserFrequency.rankWithBaseline(chars.toTypedArray(), { PinyinEngine.toSimplified(it) })
            for (c in rankedChars) addCandidate(c, firstSpan, firstSyl)
        }

        // 5g. 纯声母/残码前缀兜底（如单按 4/5/7/8/9 或 86/866）：按前缀匹配单字，不出现空候选栏
        if (ordered.isEmpty()) {
            val seenPartials = HashSet<String>()
            for (p in paths.take(4)) {
                if (p.syllables.isNotEmpty() || p.partial.isEmpty()) continue
                if (!seenPartials.add(p.partial)) continue
                val chars = PinyinEngine.t9DisplayTake(PinyinEngine.t9MatchCharsByPrefix(p.partial), 40)
                val rankedChars = UserFrequency.rankWithBaseline(chars.toTypedArray(), { PinyinEngine.toSimplified(it) })
                for (c in rankedChars) addCandidate(c, input.length, null)
            }
        }

        return PinyinEngine.T9QueryResult(ordered.toList(), displayPinyin, sidebar, spans, pinyinMap)
    }

    private fun buildSidebar(input: String, startCursor: Int, index: ReverseIndex): List<String> {
        if (startCursor >= input.length) return emptyList()
        var end = startCursor
        while (end < input.length && !isSeparator(input[end])) end++
        val seg = input.substring(startCursor, end)
        if (seg.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>(MAX_SIDEBAR_SYLLABLES)
        val maxLen = minOf(6, seg.length)
        for (len in maxLen downTo 1) {
            val sub = seg.substring(0, len)
            index.exactByDigits[sub]?.let { list ->
                for (syl in list) {
                    out.add(syl)
                    if (out.size >= MAX_SIDEBAR_SYLLABLES) return out.toList()
                }
            }
        }
        return out.take(MAX_SIDEBAR_SYLLABLES)
    }

    private fun beamSearch(
        input: String,
        startCursor: Int,
        lockedSyllables: List<String>,
        lockedSpans: List<Int>,
        index: ReverseIndex,
    ): List<PathState> {
        // 先定位由分隔符划分的数字区间
        val segments = ArrayList<IntRange>()
        var p = startCursor
        while (p < input.length) {
            while (p < input.length && isSeparator(input[p])) p++
            if (p >= input.length) break
            val segStart = p
            while (p < input.length && !isSeparator(input[p])) p++
            segments.add(segStart until p)
        }

        val lockedSpanArr = lockedSpans.toIntArray()
        val totalDigits = lockedSyllables.sumOf { it.length } + segments.sumOf { it.last - it.first + 1 }
        if (segments.isEmpty()) {
            if (lockedSyllables.isEmpty()) return emptyList()
            val baseBonus = pathPhraseBonus(lockedSyllables, totalDigits)
            return listOf(PathState(lockedSyllables, lockedSpanArr, "", 0, 0, baseBonus))
        }

        var beam = listOf(PathState(lockedSyllables, lockedSpanArr, "", 0, 0, 0))

        for ((segIdx, range) in segments.withIndex()) {
            val isLastSegment = (segIdx == segments.lastIndex)
            val segLen = range.last - range.first + 1
            // 在单个连续数字段内做位置 DP
            val dp = Array<ArrayList<PathState>>(segLen + 1) { ArrayList() }
            dp[0].addAll(beam)

            for (pos in 0 until segLen) {
                val states = dp[pos]
                if (states.isEmpty()) continue
                states.sortByDescending { it.score }
                val pruned = if (states.size > BEAM_WIDTH) states.subList(0, BEAM_WIDTH) else states

                val absPos = range.first + pos
                val maxStep = minOf(6, segLen - pos)
                for (st in pruned) {
                    if (st.partial.isNotEmpty()) continue
                    for (len in 1..maxStep) {
                        val sub = input.substring(absPos, absPos + len)
                        val exactList = index.exactByDigits[sub] ?: continue
                        val atEndOfSeg = (pos + len == segLen)
                        val spanConsume = if (atEndOfSeg) {
                            var extra = absPos + len
                            while (extra < input.length && isSeparator(input[extra])) extra++
                            len + (extra - (absPos + len))
                        } else len

                        for ((rankIdx, syl) in exactList.take(MAX_SYLLABLES_PER_STEP).withIndex()) {
                            val newSyls = st.syllables + syl
                            val newSpans = st.keySpans + spanConsume
                            val singlePen = when {
                                segLen <= 1 -> 0
                                syl == "m" || syl == "n" -> -6_000
                                syl.length == 1 -> -1_200
                                else -> 0
                            }
                            val newStepCost = st.stepCost - 2_500 - rankIdx * 25 + singlePen
                            val bonus = pathPhraseBonus(newSyls, totalDigits)
                            dp[pos + len].add(
                                PathState(newSyls, newSpans, "", 0, newStepCost, newStepCost + bonus),
                            )
                        }
                    }

                    // 末尾允许匹配声母/未完音节前缀（1~5 位，如 6494 -> ni zh、866 -> ton）
                    val remLen = segLen - pos
                    if (isLastSegment && remLen in 1..5) {
                        val rem = input.substring(absPos, range.last + 1)
                        val partials = index.partialByDigits[rem]
                        if (partials != null && partials.isNotEmpty()) {
                            val baseKey = st.syllables.joinToString("")
                            val targetLen = st.syllables.size + 1
                            val longPartialPen = if (remLen >= 3) -1_600 else 0
                            for ((pIdx, partial) in partials.take(4).withIndex()) {
                                var compBonus = 0
                                if (st.syllables.isNotEmpty()) {
                                    var bestCompFreq: Int? = null
                                    for (suf in PinyinEngine.t9CompleteSuffixes(partial).take(6)) {
                                        val f = bestMatchingPhraseFreq(baseKey + suf, targetLen) ?: continue
                                        if (bestCompFreq == null || f > bestCompFreq) bestCompFreq = f
                                    }
                                    if (bestCompFreq != null) {
                                        compBonus = 75_000 + bestCompFreq * 140
                                    }
                                }
                                val pStep = st.stepCost - 1_800 + longPartialPen - pIdx * 30
                                dp[segLen].add(
                                    PathState(st.syllables, st.keySpans, partial, rem.length, pStep, pStep + compBonus),
                                )
                            }
                        }
                    }
                }
            }

            val endStates = dp[segLen]
            if (endStates.isEmpty()) return emptyList()
            endStates.sortByDescending { it.score }
            beam = endStates.take(BEAM_WIDTH)
        }

        return beam.sortedByDescending { it.score }.take(MAX_PATHS)
    }
}
