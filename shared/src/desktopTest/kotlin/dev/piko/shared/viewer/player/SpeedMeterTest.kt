package dev.piko.shared.viewer.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpeedMeterTest {
    @Test
    fun `the speed is what came in the last seconds`() {
        val meter = SpeedMeter()
        assertNull(meter.add(0, 5_000_000))
        assertNull(meter.add(100, 5_100_000))
        assertEquals(1_000_000, meter.add(1_000, 6_000_000))
        assertEquals(2_000_000, meter.add(2_000, 9_000_000))
        // 停了以后慢慢掉到零
        assertEquals(true, (3..8).map { meter.add(it * 1_000L, 9_000_000)!! }.zipWithNext().all { (a, b) -> a >= b })
        assertEquals(0, meter.add(9_000, 9_000_000))
    }

    @Test
    fun `counting anew does not give a wrong number`() {
        val meter = SpeedMeter()
        meter.add(0, 900)
        meter.add(1_000, 5_000)
        assertNull(meter.add(2_000, 100))
        assertEquals(400, meter.add(3_000, 500))
        meter.reset()
        assertNull(meter.add(9_000, 100))
    }

    @Test
    fun `it reads well`() {
        assertEquals("0 KB/s", SpeedMeter.text(0))
        assertEquals("812 KB/s", SpeedMeter.text(812L * 1024))
        assertEquals("1.0 MB/s", SpeedMeter.text(1024L * 1024))
        assertEquals("12.5 MB/s", SpeedMeter.text(12L * 1024 * 1024 + 512 * 1024))
    }
}
