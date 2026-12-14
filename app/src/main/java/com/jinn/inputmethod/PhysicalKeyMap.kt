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
 */
internal object PhysicalKeyMap {

    /**
     * 数字键对应的候选序号：1..9 就是 1..9，0 键是第 10 个；其余键返回 null。
     *
     * 小键盘（NumLock 开）按同一口径处理。
     */
    fun candidateIndex(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 10
        in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_1 + 1
        in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_1 + 1
        else -> null
    }

    /**
     * 候选翻页方向：`-` / PageUp 往左（上一屏），`=` / PageDown 往右（下一屏）；其余键 null。
     *
     * 只认这两个字符键（外加成对的翻页键）：`[` `]` 一类留给宿主。
     */
    fun pageDirection(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_PAGE_UP -> -1
        KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PAGE_DOWN -> 1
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
