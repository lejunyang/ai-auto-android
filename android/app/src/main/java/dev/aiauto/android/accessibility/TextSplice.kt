package dev.aiauto.android.accessibility

/**
 * 功能用途：提供在光标处拼接插入文本的纯逻辑，供虚拟屏中文输入在只能整框写入的无障碍接口上模拟光标插入。
 *
 * ACTION_SET_TEXT 只能把整个输入框设成新文本，所以先读出原文与选区，在选区处拼好再整框写回。
 * 读不到原文（密码框、正在显示提示文字）时传 null，退回整框替换并如实报告。
 */
internal object TextSplice {
    enum class Mode(val wire: String) {
        INSERT("insert"),
        REPLACE("replace"),
    }

    data class Result(val text: String, val cursor: Int, val mode: Mode)

    /**
     * 选区为负（平台未报告光标）或越界时插到末尾；有选中范围时用新文本替换该范围。
     * 选区端点落在代理对中间时向前对齐，避免把 emoji 等补充平面字符拆成两半。
     */
    fun splice(current: String?, selectionStart: Int, selectionEnd: Int, insert: String): Result {
        if (current == null) {
            return Result(insert, insert.length, Mode.REPLACE)
        }
        var start = minOf(selectionStart, selectionEnd)
        var end = maxOf(selectionStart, selectionEnd)
        if (start < 0 || start > current.length) {
            start = current.length
            end = current.length
        }
        end = minOf(end, current.length)
        start = boundary(current, start)
        end = boundary(current, end)
        val text = current.substring(0, start) + insert + current.substring(end)
        return Result(text, start + insert.length, Mode.INSERT)
    }

    private fun boundary(value: String, index: Int): Int =
        if (
            index in 1 until value.length &&
            Character.isHighSurrogate(value[index - 1]) &&
            Character.isLowSurrogate(value[index])
        ) {
            index - 1
        } else {
            index
        }
}
