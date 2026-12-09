package dev.piko.shared.state

import kotlin.test.Test
import kotlin.test.assertEquals

class OfflinePollDelayTest {
    @Test fun backsOffAndCapsFailures() {
        assertEquals(4_000L, offlinePollDelay(4_000, 0, false))
        assertEquals(8_000L, offlinePollDelay(4_000, 1, false))
        assertEquals(120_000L, offlinePollDelay(4_000, 100, false))
        assertEquals(4_000L, offlinePollDelay(4_000, 100, true))
    }
}
