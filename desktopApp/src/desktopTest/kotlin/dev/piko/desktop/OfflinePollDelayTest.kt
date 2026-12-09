package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotNull

class OfflinePollDelayTest {
    @Test fun onlyAuthErrorsRequireManualVerification() {
        assertNotNull(DesktopOfflinePollPolicy.authenticationFailureMessage(IllegalStateException("captcha_invalid")))
        assertNull(DesktopOfflinePollPolicy.authenticationFailureMessage(IllegalStateException("timeout")))
    }

    @Test fun backsOffAndCapsFailures() {
        assertEquals(4_000L, DesktopOfflinePollPolicy.delayMillis(4_000, 0, false))
        assertEquals(8_000L, DesktopOfflinePollPolicy.delayMillis(4_000, 1, false))
        assertEquals(120_000L, DesktopOfflinePollPolicy.delayMillis(4_000, 100, false))
        assertEquals(4_000L, DesktopOfflinePollPolicy.delayMillis(4_000, 100, true))
    }
}
