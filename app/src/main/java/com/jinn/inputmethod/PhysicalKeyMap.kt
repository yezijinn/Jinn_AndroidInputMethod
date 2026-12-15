package com.jinn.inputmethod

import android.view.KeyEvent

/**
 * 物理键盘按键 → 输入法动作的纯映射（无 View / Service 依赖）。
 *
 * 拆出来是为了让映射表能被 JVM 单测直接钉住（`HardwareKeyboardRoutingTest`），
 * 而不是只能靠读源码字符串；[JinnIme.onKeyDown] 只做闸门与分发。
 *
 * 字母只返回「小写形态」，大小写（Shift / 大写锁 / 英文模式）由
 * [PinyinKeyboardView.onHardwareLetter] 按当前模式决定 —— 中文模式下 Shift
 * 绝不能把大写字母塞进拼音串（会让全拼 / 双拼匹配整串失效）。
 *
 * 标点 / 小键盘按标准 108 键位（US 排布）映射：中文模式出中文标点，英文模式出
 * ASCII；小键盘 NumLock 开时出半角数字与运算符，关时交给导航键映射。
 */
internal object PhysicalKeyMap {

    /**
     * 主数字行对应的候选序号：1..9 就是 1..9，0 键是第 10 个；其余键返回 null。
     *
     * 小键盘不参与候选热键：它是标准数字键盘区，另走 [numpadText] / [numpadNavKey]。
     */
    fun candidateIndex(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_0 -> 10
        in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_1 + 1
        else -> null
    }

    /**
     * 候选翻页方向：`-` / PageUp 往左（上一屏），`=` / PageDown 往右（下一屏）；其余键 null。
     *
     * 只认这两个字符键（外加成对的翻页键）：`[` `]` 一类留给宿主默认标点路径。
     */
    fun pageDirection(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_PAGE_UP -> -1
        KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PAGE_DOWN -> 1
        else -> null
    }

    /**
     * 主数字行与小键盘外的 Shift 符号：`Shift+1..0` → `!@#$%^&*()`，`Shift+-` → `_`，`Shift+=` → `+`。
     *
     * 只在按住 Shift 时使用；未 Shift 的 1..0 是候选热键、`-` `=` 是翻页热键。
     */
    fun shiftedSymbol(keyCode: Int): Char? = when (keyCode) {
        KeyEvent.KEYCODE_1 -> '!'
        KeyEvent.KEYCODE_2 -> '@'
        KeyEvent.KEYCODE_3 -> '#'
        KeyEvent.KEYCODE_4 -> '$'
        KeyEvent.KEYCODE_5 -> '%'
        KeyEvent.KEYCODE_6 -> '^'
        KeyEvent.KEYCODE_7 -> '&'
        KeyEvent.KEYCODE_8 -> '*'
        KeyEvent.KEYCODE_9 -> '('
        KeyEvent.KEYCODE_0 -> ')'
        KeyEvent.KEYCODE_MINUS -> '_'
        KeyEvent.KEYCODE_EQUALS -> '+'
        else -> null
    }

    /**
     * 标准 108 键位标点键 → 输出字符（`[ ] \ ; ' , . /` 及其 Shift 形态）。
     *
     * 中文模式：未 Shift 出中文标点（`[` `]` `\` `;` `'` `,` `.` `/` → `【 】 、 ； ‘/’ ， 。 、`），
     * Shift 出 `{ } | ： “/” 《 》 ？`；单引号与双引号分别按 [singleQuoteLeft] /
     * [doubleQuoteLeft] 左右交替。
     * 英文模式：未 Shift 出 ASCII 原字符，Shift 出 `{ } | : " < > ?`。
     *
     * 非标点键返回 null，由其他映射处理。
     */
    fun punctuationOf(
        keyCode: Int,
        shifted: Boolean,
        english: Boolean,
        singleQuoteLeft: Boolean = true,
        doubleQuoteLeft: Boolean = true,
    ): Char? {
        if (english) {
            return when (keyCode) {
                KeyEvent.KEYCODE_LEFT_BRACKET -> if (shifted) '{' else '['
                KeyEvent.KEYCODE_RIGHT_BRACKET -> if (shifted) '}' else ']'
                KeyEvent.KEYCODE_BACKSLASH -> if (shifted) '|' else '\\'
                KeyEvent.KEYCODE_SEMICOLON -> if (shifted) ':' else ';'
                KeyEvent.KEYCODE_APOSTROPHE -> if (shifted) '"' else '\''
                KeyEvent.KEYCODE_COMMA -> if (shifted) '<' else ','
                KeyEvent.KEYCODE_PERIOD -> if (shifted) '>' else '.'
                KeyEvent.KEYCODE_SLASH -> if (shifted) '?' else '/'
                else -> null
            }
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_LEFT_BRACKET -> if (shifted) '{' else '【'
            KeyEvent.KEYCODE_RIGHT_BRACKET -> if (shifted) '}' else '】'
            KeyEvent.KEYCODE_BACKSLASH -> if (shifted) '|' else '、'
            KeyEvent.KEYCODE_SEMICOLON -> if (shifted) '：' else '；'
            KeyEvent.KEYCODE_APOSTROPHE ->
                if (shifted) {
                    if (doubleQuoteLeft) '“' else '”'
                } else {
                    if (singleQuoteLeft) '‘' else '’'
                }
            KeyEvent.KEYCODE_COMMA -> if (shifted) '《' else '，'
            KeyEvent.KEYCODE_PERIOD -> if (shifted) '》' else '。'
            KeyEvent.KEYCODE_SLASH -> if (shifted) '？' else '、'
            else -> null
        }
    }

    /**
     * 小键盘文本输出（标准数字键盘区）。
     *
     * `NumLock` 开：`0..9` 与 `.` 出半角数字 / 小数点；`+ - * / , = ( )` 始终按标准符号输出。
     * `NumLock` 关：数字与小数点返回 null（交给 [numpadNavKey] 走导航），运算符仍保留。
     */
    fun numpadText(keyCode: Int, numLockOn: Boolean): String? {
        if (numLockOn) {
            when (keyCode) {
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
                    return (keyCode - KeyEvent.KEYCODE_NUMPAD_0).toString()
                KeyEvent.KEYCODE_NUMPAD_DOT -> return "."
            }
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> "/"
            KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> "*"
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> "-"
            KeyEvent.KEYCODE_NUMPAD_ADD -> "+"
            KeyEvent.KEYCODE_NUMPAD_COMMA -> ","
            KeyEvent.KEYCODE_NUMPAD_EQUALS -> "="
            KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN -> "("
            KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN -> ")"
            else -> null
        }
    }

    /**
     * 小键盘 `NumLock` 关时的导航键映射：0→Insert、1→End、2↓、3→PageDown、4←、6→、
     * 7→Home、8↑、9→PageUp、小数点→Delete；5 与其余键不映射（返回 null）。
     */
    fun numpadNavKey(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_NUMPAD_0 -> KeyEvent.KEYCODE_INSERT
        KeyEvent.KEYCODE_NUMPAD_1 -> KeyEvent.KEYCODE_MOVE_END
        KeyEvent.KEYCODE_NUMPAD_2 -> KeyEvent.KEYCODE_DPAD_DOWN
        KeyEvent.KEYCODE_NUMPAD_3 -> KeyEvent.KEYCODE_PAGE_DOWN
        KeyEvent.KEYCODE_NUMPAD_4 -> KeyEvent.KEYCODE_DPAD_LEFT
        KeyEvent.KEYCODE_NUMPAD_6 -> KeyEvent.KEYCODE_DPAD_RIGHT
        KeyEvent.KEYCODE_NUMPAD_7 -> KeyEvent.KEYCODE_MOVE_HOME
        KeyEvent.KEYCODE_NUMPAD_8 -> KeyEvent.KEYCODE_DPAD_UP
        KeyEvent.KEYCODE_NUMPAD_9 -> KeyEvent.KEYCODE_PAGE_UP
        KeyEvent.KEYCODE_NUMPAD_DOT -> KeyEvent.KEYCODE_FORWARD_DEL
        else -> null
    }

    /**
     * 字母键 → 小写字母；不是字母返回 null（由调用方把键交还宿主）。
     *
     * 优先用 [unicodeChar]（跟随实际布局：AZERTY 的 A 位就是 q）；注入器 / 部分蓝牙键盘
     * 只给 keyCode、unicodeChar 为 0 时，按 KEYCODE_A..KEYCODE_Z 反推。
     * 非 ASCII 字母（西里尔、希腊等）返回 null：拼音串只接受拉丁字母。
     */
    fun letterOf(keyCode: Int, unicodeChar: Int): Char? {
        if (unicodeChar > 0) {
            val c = unicodeChar.toChar()
            if (c in 'a'..'z') return c
            if (c in 'A'..'Z') return c.lowercaseChar()
            // 显式给了别的可打印字符（标点 / 数字 / 非拉丁字母）：不当字母，交还宿主
            if (c.code >= 0x20) return null
        }
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            return ('a' + (keyCode - KeyEvent.KEYCODE_A))
        }
        return null
    }
}
