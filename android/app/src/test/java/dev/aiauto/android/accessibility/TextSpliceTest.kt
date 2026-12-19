package dev.aiauto.android.accessibility

/**
 * 测试用途：验证光标处拼接插入、选区替换、越界与代理对对齐，以及读不到原文时退回整框替换。
 */

import org.junit.Assert.assertEquals
import org.junit.Test

class TextSpliceTest {
    @Test
    fun `inserts at the cursor and moves the cursor after the new text`() {
        val result = TextSplice.splice("你好世界", 2, 2, "，")
        assertEquals("你好，世界", result.text)
        assertEquals(3, result.cursor)
        assertEquals(TextSplice.Mode.INSERT, result.mode)
    }

    @Test
    fun `replaces the selected range in either direction`() {
        assertEquals("a中d", TextSplice.splice("abcd", 1, 3, "中").text)
        assertEquals("a中d", TextSplice.splice("abcd", 3, 1, "中").text)
    }

    @Test
    fun `appends when the platform reports no cursor or an out of range one`() {
        assertEquals("ab中", TextSplice.splice("ab", -1, -1, "中").text)
        assertEquals("ab中", TextSplice.splice("ab", 9, 9, "中").text)
        assertEquals(3, TextSplice.splice("ab", -1, -1, "中").cursor)
    }

    @Test
    fun `clamps a selection end beyond the text`() {
        assertEquals("a中", TextSplice.splice("abc", 1, 99, "中").text)
    }

    @Test
    fun `never splits a surrogate pair`() {
        val emoji = "😀"
        val result = TextSplice.splice("a${emoji}b", 2, 2, "中")
        assertEquals("a中${emoji}b", result.text)
        assertEquals(2, result.cursor)
    }

    @Test
    fun `replaces the whole field when the text cannot be read`() {
        val result = TextSplice.splice(null, 3, 3, "密码😀")
        assertEquals("密码😀", result.text)
        assertEquals("密码😀".length, result.cursor)
        assertEquals(TextSplice.Mode.REPLACE, result.mode)
    }

    @Test
    fun `inserts into an empty field`() {
        val result = TextSplice.splice("", 0, 0, "中文")
        assertEquals("中文", result.text)
        assertEquals(2, result.cursor)
    }
}
