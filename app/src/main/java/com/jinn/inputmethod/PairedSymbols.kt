package com.jinn.inputmethod

/**
 * 成对符号配对识别纯函数（不依赖 Android API，可直接 JVM 单测）。
 *
 * 用于「成对符号输出时光标自动定位到中间（`《|》`）」：
 * - 支持中英文/排版/代码常见成对符号（显式配对表）；
 * - 支持 Unicode 通用括号/引号配对（自动兼容生僻或自定义开闭符号）；
 * - 支持对称包裹符双写（如 `""`、`''`、`**`、`~~`、`/**/` 等），
 *   严格排除非包裹的双标点（如 `……`、`——`、`--`、`..`、`！！`、`？？`）以及字母/汉字/数字/空白。
 */
object PairedSymbols {

    private val KNOWN_PAIRS: Map<Int, Int> = mapOf(
        '(' to ')',
        '[' to ']',
        '{' to '}',
        '<' to '>',
        '（' to '）',
        '【' to '】',
        '《' to '》',
        '〈' to '〉',
        '「' to '」',
        '『' to '』',
        '〔' to '〕',
        '〖' to '〗',
        '〘' to '〙',
        '〚' to '〛',
        '｛' to '｝',
        '［' to '］',
        '＜' to '＞',
        '‹' to '›',
        '«' to '»',
        '⟨' to '⟩',
        '⟪' to '⟫',
        '⌈' to '⌉',
        '⌊' to '⌋',
        '“' to '”',
        '‘' to '’',
        '〝' to '〞',
        '﹙' to '﹚',
        '﹛' to '﹜',
        '﹝' to '﹞',
        '｢' to '｣',
    ).entries.associate { (k, v) -> k.code to v.code }

    private val KNOWN_CLOSES: Set<Int> = KNOWN_PAIRS.values.toSet()

    private val SYMMETRIC_WRAPPERS: Set<Int> = setOf(
        '"', '\'', '`', '*', '_', '~', '$', '|', '^', '%', '#', '@',
        '／', '/', '\\', '＂', '＇', '｀', '＊', '～',
    ).map { it.code }.toSet()

    /**
     * 若 [text] 为合法成对匹配符号，返回左半部分结束的 UTF-16 下标（光标应落在此处）；
     * 非成对符号返回 `null`。
     */
    fun centerSplitIndex(text: String): Int? {
        if (text.length < 2) return null
        val cpCount = text.codePointCount(0, text.length)
        if (cpCount < 2 || cpCount % 2 != 0) return null

        val cps = IntArray(cpCount)
        var offset = 0
        for (i in 0 until cpCount) {
            val cp = text.codePointAt(offset)
            if (Character.isWhitespace(cp) || Character.isLetter(cp) || Character.isDigit(cp)) {
                return null
            }
            cps[i] = cp
            offset += Character.charCount(cp)
        }

        val half = cpCount / 2
        for (i in 0 until half) {
            if (!isMatchingPair(cps[i], cps[cpCount - 1 - i])) return null
        }
        return text.offsetByCodePoints(0, half)
    }

    /**
     * 整对上屏后的光标目标下标：提交后光标位于全文 [cursorEnd]，左半结束于 [split]，
     * 返回中点位置；入参越界（长度不足、[split] 不在内部、光标不在提交文本末端）返回 `null`。
     */
    fun cursorInsideTarget(cursorEnd: Int, textLength: Int, split: Int): Int? {
        if (textLength < 2 || split !in 1 until textLength) return null
        if (cursorEnd < textLength) return null
        return cursorEnd - (textLength - split)
    }

    private fun isMatchingPair(openCp: Int, closeCp: Int): Boolean {
        if (openCp in KNOWN_PAIRS) return KNOWN_PAIRS[openCp] == closeCp
        if (closeCp in KNOWN_CLOSES) return false
        val openType = Character.getType(openCp)
        val closeType = Character.getType(closeCp)
        if (openType == Character.START_PUNCTUATION.toInt() &&
            closeType == Character.END_PUNCTUATION.toInt() &&
            closeCp - openCp in 1..2
        ) {
            return true
        }
        if (openType == Character.INITIAL_QUOTE_PUNCTUATION.toInt() &&
            closeType == Character.FINAL_QUOTE_PUNCTUATION.toInt() &&
            closeCp - openCp in 1..2
        ) {
            return true
        }
        return openCp == closeCp && openCp in SYMMETRIC_WRAPPERS
    }
}
