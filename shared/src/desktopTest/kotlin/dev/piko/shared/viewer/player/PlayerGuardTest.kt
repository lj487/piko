package dev.piko.shared.viewer.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlayerGuardTest {
    private class Marks : PlayerMarks {
        val kept = mutableMapOf<String, String>()
        override fun read(key: String) = kept[key]
        override fun write(key: String, value: String?) {
            if (value == null) kept -= key else kept[key] = value
        }
    }

    private val marks = Marks()

    /** 应用重新启动。 */
    private fun start() = PlayerGuard(marks)

    @Test
    fun `closing the player leaves nothing behind`() {
        start().apply {
            begin("a")
            step("放")
            end()
            step("关了以后")
        }
        assertNull(start().broken.value)
        assertEquals(emptyMap(), marks.kept)
    }

    @Test
    fun `an app that died while playing is remembered until forgiven`() {
        start().apply {
            begin("0.9.0 mp4")
            step("画中画")
        }
        assertEquals("0.9.0 mp4 · 画中画", start().broken.value)
        // 再启动几次、正常放几次都还记着
        start().apply {
            begin("b")
            end()
        }
        val again = start()
        assertEquals("0.9.0 mp4 · 画中画", again.broken.value)
        again.forgive()
        assertNull(again.broken.value)
        assertNull(start().broken.value)
    }

    @Test
    fun `being closed while away does not count`() {
        start().apply {
            begin("a")
            left()
            step("后台换下一个")
        }
        assertNull(start().broken.value)
    }

    @Test
    fun `coming back counts again`() {
        start().apply {
            begin("a")
            left()
            step("回来前")
            returned()
        }
        assertEquals("a · 回来前", start().broken.value)
    }

    @Test
    fun `leaving and returning without a player writes nothing`() {
        start().apply {
            left()
            returned()
            step("x")
            end()
        }
        assertEquals(emptyMap(), marks.kept)
    }
}
