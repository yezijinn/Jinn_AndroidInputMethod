package com.jinn.inputmethod

import org.json.JSONArray

/**
 * 9 键拼音左右两列共 9 个符号按钮的自定义输出（下标 0..4 为左列 5 槽，5..8 为右列 4 槽；右列首位固定为不可改的删除键）。
 *
 * 持久化在 [Prefs.t9SideSymbols]：JSON 数组，**恒 9 项**，`""` = 回落默认符号。
 *
 * 结构规则（与 [NumberRowLabels] 同口径）：
 * - [parse] 输出恒为 9 项，空串合法（= 默认）；非 JSON / 非数组 / 长度≠9 → **整份**回退全空；
 * - 单项清洗走 [FavoriteSymbols.clean]（零宽 / U+3000 / NBSP 一律清掉，防「空槽键」）；
 * - 单项限长走 [FavoriteSymbols.withinLimit] 的**码点**口径，上限 [MAX_CHARS] = 3。
 */
object T9SideSymbols {

    /** 左列槽位数 */
    const val LEFT_COUNT = 5

    /** 右列槽位数（第 1 格固定为删除键，下方 4 格可自定义） */
    const val RIGHT_COUNT = 4

    /** 总槽位数（左 5 + 右 4） */
    const val COUNT = LEFT_COUNT + RIGHT_COUNT

    /** 单槽上限（码点）：最长不超过 3 个中文字符的长度 */
    const val MAX_CHARS = 3

    /** 9 键左右侧边按钮的行数档位（右列含首位固定删除键） */
    const val ROWS_5 = 5
    const val ROWS_4 = 4
    const val ROWS_3 = 3

    /** 出厂预设：左右各 4 键 */
    const val DEFAULT_ROWS = ROWS_4

    /** 左列默认 5 个全角符号 */
    val DEFAULT_LEFT: List<String> = listOf("？", "！", "、", "：", "@")

    /** 右列默认 4 组成对符号（紧接在固定删除键下方） */
    val DEFAULT_RIGHT: List<String> = listOf("“”", "《》", "【】", "（）")

    /** 默认全部 9 项（左 5 + 右 4，永不为空） */
    val DEFAULT_SYMBOLS: List<String> = DEFAULT_LEFT + DEFAULT_RIGHT

    /** 行数档位钳位：仅允许 3 / 4 / 5，其余一律回落 [DEFAULT_ROWS] */
    fun clampRows(rows: Int): Int = when (rows) {
        ROWS_3, ROWS_4, ROWS_5 -> rows
        else -> DEFAULT_ROWS
    }

    /** 指定档位下左列生效的槽位下标（指向 [DEFAULT_SYMBOLS]） */
    fun leftIndices(rows: Int): List<Int> = when (clampRows(rows)) {
        ROWS_3 -> listOf(0, 1, 2)
        ROWS_4 -> listOf(0, 1, 2, 3)
        else -> listOf(0, 1, 2, 3, 4)
    }

    /** 指定档位下右列生效的槽位下标（不含固定删除键，指向 [DEFAULT_SYMBOLS]） */
    fun rightIndices(rows: Int): List<Int> = when (clampRows(rows)) {
        ROWS_3 -> listOf(6, 8)
        ROWS_4 -> listOf(5, 6, 8)
        else -> listOf(5, 6, 7, 8)
    }

    /** 指定档位下左列生效的符号文本 */
    fun activeLeft(raw: String?, rows: Int): List<String> {
        val eff = effective(raw)
        return leftIndices(rows).map { eff[it] }
    }

    /** 指定档位下右列生效的符号文本（不含固定删除键） */
    fun activeRight(raw: String?, rows: Int): List<String> {
        val eff = effective(raw)
        return rightIndices(rows).map { eff[it] }
    }

    /**
     * 持久化串 → 9 个**原始槽位**（`""` = 该槽未自定义）。
     *
     * 结构不符（非 JSON / 非数组 / 长度≠9）→ 整份全空（= 全默认），不抛。
     */
    fun parse(raw: String?): List<String> {
        val empty = List(COUNT) { "" }
        if (raw == null || raw.isBlank()) return empty
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return empty
        if (arr.length() != COUNT) return empty
        return (0 until COUNT).map { i ->
            val s = runCatching { arr.getString(i) }.getOrNull() ?: return@map ""
            normalize(s)
        }
    }

    /**
     * 生效文本（恒 9 项，**永不为空**）：面板展示与上屏的唯一取值口。
     */
    fun effective(raw: String?): List<String> =
        parse(raw).mapIndexed { i, s -> s.ifEmpty { DEFAULT_SYMBOLS[i] } }

    /**
     * 槽位列表 → 持久化串（恒 9 项；越界下标按空槽，脏值在此被压成 `""`）。
     */
    fun serialize(symbols: List<String>): String {
        val arr = JSONArray()
        for (i in 0 until COUNT) {
            arr.put(normalize(symbols.getOrElse(i) { "" }))
        }
        return arr.toString()
    }

    /** 单项归一：清洗（[FavoriteSymbols.clean] 同口径）+ 限长（码点）不过关 → `""` */
    private fun normalize(text: String): String {
        val c = FavoriteSymbols.clean(text)
        return if (c.isEmpty() || !FavoriteSymbols.withinLimit(c, MAX_CHARS)) "" else c
    }
}
