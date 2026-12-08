package dev.piko.shared.media.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectRoutePolicyTest {
    @Test
    fun twoFailuresOnlyDisableTheAffectedNetworkTemporarily() {
        var now = 0L
        val policy = DirectRoutePolicy { now }
        val wifi = DirectRoutePolicy.Network.WIFI
        val other = DirectRoutePolicy.Network.OTHER
        policy.stalled(wifi)
        assertTrue(policy.allowsDirect(wifi))
        policy.stalled(wifi)
        assertFalse(policy.allowsDirect(wifi))
        assertTrue(policy.allowsDirect(other))
        now += 2L * 60 * 60 * 1000
        assertTrue(policy.allowsDirect(wifi))
        policy.worked(wifi)
        policy.stalled(wifi)
        assertTrue(policy.allowsDirect(wifi))
    }

    @Test
    fun clockRollbackDoesNotPermanentlyDisableDirect() {
        var now = 100L
        val policy = DirectRoutePolicy { now }
        val wifi = DirectRoutePolicy.Network.WIFI
        policy.stalled(wifi)
        policy.stalled(wifi)
        now = 10L
        assertTrue(policy.allowsDirect(wifi))
    }
}
