package dev.piko.ui.screens.player

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TvPlayerKeysTest {
    @Test
    fun `remote keys are recognised`() {
        assertEquals(TvKey.OK, tvKeyOf(Key.DirectionCenter))
        assertEquals(TvKey.OK, tvKeyOf(Key.Enter))
        assertEquals(TvKey.BACK, tvKeyOf(Key.Back))
        assertEquals(TvKey.PLAY_PAUSE, tvKeyOf(Key.MediaPlayPause))
        assertNull(tvKeyOf(Key.VolumeUp))
    }

    @Test
    fun `seeking grows while held and stays inside the video`() {
        assertEquals(10_000L, tvSeekTarget(0, 100_000, forward = true, presses = 1))
        assertEquals(130_000L, tvSeekTarget(100_000, 1_000_000, forward = true, presses = 8))
        assertEquals(0L, tvSeekTarget(3_000, 100_000, forward = false, presses = 1))
        assertEquals(99_000L, tvSeekTarget(95_000, 100_000, forward = true, presses = 20))
        assertEquals(10_000L, tvSeekTarget(0, 0, forward = true, presses = 1))
    }
}
