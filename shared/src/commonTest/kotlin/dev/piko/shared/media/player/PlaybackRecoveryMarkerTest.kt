package dev.piko.shared.media.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackRecoveryMarkerTest {
    private class Store : PlaybackRecoveryStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    @Test
    fun interruptedMarkerIsConsumedOnlyOnce() {
        val store = Store()
        PlaybackRecoveryMarker(store).begin(PlaybackRecoveryMarker.Backend.NATIVE)
        val next = PlaybackRecoveryMarker(store)
        assertEquals(PlaybackRecoveryMarker.Backend.NATIVE, next.consumeInterruptedSession())
        assertNull(next.consumeInterruptedSession())
    }

    @Test
    fun backgroundAndNormalExitDoNotLeaveMarkers() {
        val store = Store()
        val marker = PlaybackRecoveryMarker(store)
        marker.begin(PlaybackRecoveryMarker.Backend.COMPATIBILITY)
        marker.setVisible(false)
        assertNull(PlaybackRecoveryMarker(store).consumeInterruptedSession())
        marker.setVisible(true)
        marker.end()
        assertNull(PlaybackRecoveryMarker(store).consumeInterruptedSession())
    }
}
