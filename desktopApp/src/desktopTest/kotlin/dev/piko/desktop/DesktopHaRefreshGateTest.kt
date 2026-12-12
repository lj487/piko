package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopHaRefreshGateTest {
    @Test fun singleFlightAndBoundedRefreshFrequency() {
        var now = 0L
        val gate = DesktopHaRefreshGate { now }
        assertTrue(gate.begin())
        assertFalse(gate.begin())
        now = 600_000L
        assertFalse(gate.begin())
        gate.finish()
        assertTrue(gate.begin())
        gate.finish()
        now = 1_199_999L
        assertFalse(gate.begin())
        now = 1_200_000L
        assertTrue(gate.begin())
        gate.finish()
    }
}
