package com.jinn.inputmethod

/**
 * 硬件键盘按键配对表：记录输入法自己消费并直接 `return true` 的 KEY_DOWN 键码，
 * 在对应 KEY_UP 到来时吞掉，避免宿主收到孤立抬起。
 *
 * 用集合而非单个槽位：多键重叠（如 A 未抬又按下 B）时先抬哪个都能命中；
 * 长按重复 DOWN 只配一次最终 UP，不用计数（否则计数会泄漏）。
 * 只按 keyCode 配对，与既有契约一致；多实体键盘同键号并发属极端场景，不引入 deviceId 维度。
 * 纯 JVM 无 Android 依赖，供 [JinnIme] 使用并由单测直接覆盖。
 */
internal class HardwareKeyTracker {
    private val pending = HashSet<Int>()

    /** 登记一次由输入法消费的按下。 */
    fun onConsumedDown(keyCode: Int) {
        pending.add(keyCode)
    }

    /** 收到抬起：命中则移除并返回 true（由输入法吞掉），未登记返回 false。 */
    fun onKeyUp(keyCode: Int): Boolean = pending.remove(keyCode)

    /** 会话 / 视图生命周期边界清空全部登记。 */
    fun clear() {
        pending.clear()
    }

    /** 当前待配对按键数（诊断 / 测试用）。 */
    val size: Int get() = pending.size

    /** 是否还有待配对键（诊断 / 测试用）。 */
    fun isEmpty(): Boolean = pending.isEmpty()
}
