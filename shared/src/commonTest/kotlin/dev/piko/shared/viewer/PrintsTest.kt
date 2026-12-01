package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals

class PrintsTest {
    /** 和电脑的 `tests` 里同一个公式画的图。 */
    private fun drawn(w: Int, h: Int, k: Int): ByteArray {
        val out = ByteArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val a = x * 16 / w
            val b = y * 9 / h
            val v = (a * 37 + b * 53 * k + a * b * k * 11) % 200 + 20
            for (c in 0..2) out[(y * w + x) * 3 + c] = v.toByte()
        }
        return out
    }

    @Test
    fun `the print is the one the computer makes`() {
        val expected = listOf(
            Triple(160, 90, 1) to "15d40602ba6ff753", Triple(720, 405, 2) to "5ab6570eee27ca20", Triple(97, 173, 3) to "060efc0617fcf607",
            Triple(32, 32, 4) to "834a9e3796479c2d", Triple(641, 361, 5) to "27060ea6d6fb0733",
        )
        for ((shape, bits) in expected) {
            val (w, h, k) = shape
            assertEquals(bits, Prints.of(w, h, drawn(w, h, k)), "$w x $h")
        }
    }

    @Test
    fun `small and flat pictures have none`() {
        assertEquals("", Prints.of(31, 200, drawn(31, 200, 1)))
        assertEquals("", Prints.of(64, 64, ByteArray(64 * 64 * 3) { 90 }))
        assertEquals("", Prints.of(64, 64, ByteArray(10)))
    }

    @Test
    fun `distance counts bits and odd values are far`() {
        assertEquals(0, Prints.far("00000000000000ff", "00000000000000ff"))
        assertEquals(4, Prints.far("00000000000000ff", "000000000000000f"))
        assertEquals(64, Prints.far("ffffffffffffffff", "0000000000000000"))
        for (odd in listOf("", "xyz", "00000000000000zz", "0")) assertEquals(64, Prints.far(odd, "0000000000000000"))
    }
}
