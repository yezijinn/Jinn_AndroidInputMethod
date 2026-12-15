package com.jinn.inputmethod

import android.view.KeyEvent

/**
 * 硬件键盘输入内核（纯 JVM，可脱离 View / Service 单测）。
 *
 * TIM / QQ / 桌面等场景系统不弹完整输入面板，[JinnIme.onKeyDown] 不能依赖
 * [PinyinKeyboardView] 是否已创建 / 测量。本类把硬件路径的拼音内核独立出来：
 * 维护原始按键串（双拼下即方案按键）、候选、翻页、词频学习 / 残码 / 自造词，
 * 不保留预测候选（没有拼音串时不出任何候选）。
 * 与 [PinyinKeyboardView] 的选词 / 空格 / 退格语义逐项对齐。
 *
 * 设计取舍（与 02 文档 §5 一致）：
 *  - 只产出 [Result] 描述「上屏什么 / 发什么导航键 / 是否显隐候选条」，
 *    真正的 commitText / sendDownUpKeyEvents / setCandidatesViewShown 由 [JinnIme] 执行；
 *  - 双拼 raw 存的是**方案按键**，查询与被消费长度都先经 [Shuangpin.toQuanpin] 换算，
 *    但回车 raw 上屏时不换算（双拼 budv → 原样 budv，与 [JinnIme.performEnter] 一致）；
 *  - 不使用 setComposingText：所有文字直接 commitText 上屏（无 composing 态，
 *    与软键盘「先 composing 再选词」不同，但避免无完整面板时 composing 丢失）。
 */
internal class HardwareInputCore(initial: Config = Config()) {

    /** 内核配置。切方案 / 切英文 / 切会话时 [configure] 刷新。 */
    data class Config(
        val shuangpin: Boolean = false,
        val scheme: ShuangpinScheme = ShuangpinScheme.QUANPIN,
        val english: Boolean = false,
        val suppressLearning: Boolean = false,
        val userPhrases: Boolean = false,
    )

    /**
     * 一次按键的结果。`commit` / `rawCommit` / `navKey` 互斥优先级由 [JinnIme] 按序执行：
     * rawCommit（原样上屏） > commit（普通上屏） > navKey（导航键）。
     */
    data class Result(
        val commit: String? = null,
        val rawCommit: String? = null,
        val navKey: Int? = null,
        val composingChanged: Boolean = false,
        val hide: Boolean = false,
    )

    private val raw = StringBuilder()
    private var candidates: List<String> = emptyList()
    private var page = 0
    private var singleQuoteLeft = true
    private var doubleQuoteLeft = true
    private val phraseChain = ArrayDeque<Pair<String, String>>()
    private var phraseChainAt = 0L

    var config: Config = initial
        private set

    fun configure(cfg: Config) {
        // JinnIme 每次按键前都会调本方法对齐配置。配置没变时不能重查 —— 否则翻页后
        // 下一次数字选词会被重置回第 0 页（候选串相同但页码被清空）。
        if (cfg == config) return
        config = cfg
        refresh(resetPage = true)
    }

    fun hasComposing(): Boolean = raw.isNotEmpty()

    fun rawText(): String = raw.toString()

    fun candidates(): List<String> = candidates

    fun pageStart(): Int = page * PAGE_SIZE

    fun pageCount(): Int = if (candidates.isEmpty()) 0 else (candidates.size + PAGE_SIZE - 1) / PAGE_SIZE

    fun currentPage(): Int = page

    /** 当前页可见的候选（至多 [PAGE_SIZE] 条），供候选条渲染。 */
    fun visibleCandidates(): List<String> =
        if (candidates.isEmpty()) emptyList()
        else candidates.drop(pageStart()).take(PAGE_SIZE)

    /** 当前原始按键串对应的音节提示（英文模式为空）。双拼下显示按键串本身。 */
    fun composingHint(): String = if (config.english) "" else raw.toString()

    // ── 查询 / 消费 ──

    private fun refresh(resetPage: Boolean) {
        if (raw.isEmpty()) {
            candidates = emptyList()
            page = 0
            return
        }
        if (config.english) {
            candidates = emptyList()
            page = 0
            return
        }
        val full = if (config.shuangpin) Shuangpin.toQuanpin(raw.toString(), config.scheme) else raw.toString()
        candidates = PinyinEngine.query(full).candidates
        if (resetPage) page = 0 else page = page.coerceIn(0, maxOf(0, pageCount() - 1))
    }

    private fun consumePinyin(candidate: String): Boolean {
        val full = if (config.shuangpin) Shuangpin.toQuanpin(raw.toString(), config.scheme) else raw.toString()
        val use = PinyinEngine.consumption(full, candidate)
        if (use.quanpinChars >= full.length) {
            raw.clear()
            return true
        }
        val delete = if (config.shuangpin) {
            Shuangpin.keysForQuanpinChars(raw.toString(), config.scheme, use.quanpinChars).coerceAtMost(raw.length)
        } else {
            use.quanpinChars.coerceAtMost(raw.length)
        }
        raw.delete(0, delete)
        return false
    }

    // ── 学习（与 PinyinKeyboardView 同源） ──

    private fun learnChoice(word: String) {
        if (config.suppressLearning) return
        val pinyin = PinyinEngine.truePinyinOf(word).orEmpty()
        SelectionLedger.record(PinyinEngine.toSimplified(word), pinyin)
        PinyinEngine.rememberChoice(word)
    }

    private fun trackPhrase(word: String, full: String, use: PinyinEngine.Consumption, fully: Boolean) {
        if (config.suppressLearning || config.english || !config.userPhrases) {
            phraseChain.clear()
            return
        }
        val n = use.quanpinChars.coerceAtMost(full.length)
        val now = System.currentTimeMillis()
        if (phraseChain.size >= 8 || (phraseChain.isNotEmpty() && now - phraseChainAt > 8000L)) phraseChain.clear()
        phraseChain.addLast(word to full.substring(0, n))
        phraseChainAt = now
        if (fully && phraseChain.size >= 2) {
            UserPhrases.offer(phraseChain.joinToString("") { it.first }, phraseChain.joinToString("") { it.second })
        }
        if (fully) phraseChain.clear()
    }

    private fun chooseAndConsume(candidate: String): Pair<String, PinyinEngine.Consumption> {
        val full = if (config.shuangpin) Shuangpin.toQuanpin(raw.toString(), config.scheme) else raw.toString()
        val use = PinyinEngine.consumption(full, candidate)
        learnChoice(candidate)
        val fully = consumePinyin(candidate)
        trackPhrase(candidate, full, use, fully)
        refresh(resetPage = true)
        return candidate to use
    }

    /**
     * 结算整段拼音串：有候选取首候选，没候选原串上屏，残留拼音一律丢弃。
     * 对齐旧视图 `commitComposing()` 在文本直出 / 标点 / 小键盘数字之前的行为。
     */
    private fun settleRaw(): String {
        if (raw.isEmpty()) return ""
        if (candidates.isNotEmpty()) {
            val (picked) = chooseAndConsume(candidates[0])
            raw.clear()
            refresh(resetPage = true)
            return picked
        }
        val out = raw.toString()
        raw.clear()
        refresh(resetPage = true)
        return out
    }

    // ── 按键 ──

    /** 字母：英文 / 大写直出；中文进拼音串。shifted 只在英文模式决定大写。 */
    fun typeLetter(c: Char, shifted: Boolean): Result {
        if (config.english) {
            val out = if (shifted) c.uppercaseChar() else c.lowercaseChar()
            return Result(commit = out.toString(), hide = true)
        }
        raw.append(c.lowercaseChar())
        refresh(resetPage = true)
        return Result(composingChanged = true)
    }

    /** 任意文本直出（小键盘数字 / Shift 符号 / 英文整串），先把未上屏拼音结算掉。 */
    fun text(s: String): Result {
        val prefix = settleRaw()
        return Result(
            commit = prefix + s,
            composingChanged = prefix.isNotEmpty(),
            hide = true,
        )
    }

    /** 数字选词：1..10（0=10），越界消费但不动作。 */
    fun candidate(index: Int): Result {
        val pos = pageStart() + index - 1
        if (index !in 1..PAGE_SIZE || pos !in candidates.indices) return Result(composingChanged = false)
        val picked = candidates[pos]
        chooseAndConsume(picked)
        return Result(commit = picked, composingChanged = true, hide = !hasComposing())
    }

    /** 纯逻辑翻页：-1 上一页 / +1 下一页，整页步进并夹在两端。 */
    fun page(direction: Int): Result {
        if (candidates.isEmpty()) return Result()
        val next = (page + direction).coerceIn(0, maxOf(0, pageCount() - 1))
        if (next == page) return Result()
        page = next
        return Result(composingChanged = true)
    }

    /** 空格：有拼音串取首候选（无候选则清空并上空格）；无拼音串只上空格，不显示联想候选。 */
    fun space(): Result {
        if (raw.isNotEmpty()) {
            if (candidates.isNotEmpty()) {
                val (picked) = chooseAndConsume(candidates[0])
                return Result(commit = picked, composingChanged = true, hide = !hasComposing())
            }
            raw.clear()
            refresh(resetPage = true)
            return Result(commit = " ", composingChanged = true, hide = true)
        }
        return Result(commit = " ", hide = true)
    }

    /** 回车：有拼音串原样上屏（双拼不转全拼），否则发编辑器导航键。 */
    fun enter(): Result {
        if (raw.isNotEmpty()) {
            val out = raw.toString()
            raw.clear()
            phraseChain.clear()
            refresh(resetPage = true)
            return Result(rawCommit = out, composingChanged = true, hide = true)
        }
        return Result(navKey = KeyEvent.KEYCODE_ENTER, hide = true)
    }

    /** 退格：有拼音串删末字重查，否则发删除导航键。 */
    fun backspace(): Result {
        if (raw.isNotEmpty()) {
            raw.deleteCharAt(raw.length - 1)
            refresh(resetPage = true)
            return Result(composingChanged = true, hide = !hasComposing())
        }
        return Result(navKey = KeyEvent.KEYCODE_DEL, hide = true)
    }

    /**
     * 标点：标准 108 键位。中文有拼音串时先上屏首候选，再紧跟标点（一次 commit）。
     * 单 / 双引号左右交替状态在本内核维护，切会话 [clear] 复位。
     */
    fun punctuation(keyCode: Int, shifted: Boolean): Result? {
        val punct = PhysicalKeyMap.punctuationOf(
            keyCode,
            shifted,
            config.english,
            singleQuoteLeft,
            doubleQuoteLeft,
        ) ?: return null
        if (keyCode == KeyEvent.KEYCODE_APOSTROPHE) {
            if (shifted) doubleQuoteLeft = !doubleQuoteLeft else singleQuoteLeft = !singleQuoteLeft
        }
        if (raw.isNotEmpty() && !config.english) {
            val prefix = settleRaw()
            return Result(commit = prefix + punct, composingChanged = true, hide = true)
        }
        return Result(commit = punct.toString(), hide = true)
    }

    /** 会话边界 / 隐藏：清空全部输入态。 */
    fun clear(): Result {
        raw.clear()
        candidates = emptyList()
        page = 0
        singleQuoteLeft = true
        doubleQuoteLeft = true
        phraseChain.clear()
        return Result(composingChanged = true, hide = true)
    }

    companion object {
        const val PAGE_SIZE = 10
    }
}
