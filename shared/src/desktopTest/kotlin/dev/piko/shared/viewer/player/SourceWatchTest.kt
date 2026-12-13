package dev.piko.shared.viewer.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceWatchTest {
    @Test
    fun slowDirectOnlySwitchesDuringContinuousBuffering() {
        val watch = DirectWatch()
        fun sample(time: Long, kib: Long, waiting: Boolean = true) =
            watch.see(time, waiting, playing = !waiting, broken = false, transferred = kib * 1024L)
        sample(0, 0)
        assertFalse(sample(2_000, 400).leave)
        assertTrue(sample(3_000, 600).leave)
        assertFalse(sample(4_000, 610, waiting = false).leave)
        sample(5_000, 620)
        assertFalse(sample(8_000, 2_200).leave)
        assertFalse(sample(8_100, 10).leave)
        assertFalse(sample(8_200, 20).leave)
    }

    @Test
    fun `waiting first prepares another way and then takes it`() {
        val watch = DirectWatch()
        assertEquals(DirectWatch.Verdict(false, false, false), watch.see(0, waiting = true, playing = false, broken = false))
        assertEquals(DirectWatch.Verdict(false, false, false), watch.see(1_999, waiting = true, playing = false, broken = false))
        assertEquals(DirectWatch.Verdict(true, false, false), watch.see(2_000, waiting = true, playing = false, broken = false))
        // 还没放起来：五秒就换路
        assertEquals(DirectWatch.Verdict(true, false, false), watch.see(4_999, waiting = true, playing = false, broken = false))
        assertEquals(DirectWatch.Verdict(true, true, false), watch.see(5_000, waiting = true, playing = false, broken = false))
    }

    @Test
    fun `waiting is counted from when it began`() {
        val watch = DirectWatch()
        watch.see(0, waiting = true, playing = false, broken = false)
        watch.see(7_000, waiting = false, playing = true, broken = false)
        assertFalse(watch.see(9_000, waiting = true, playing = false, broken = false).prepare)
        assertTrue(watch.see(17_000, waiting = true, playing = false, broken = false).leave)
    }

    @Test
    fun `a broken link is left at once and is never proven`() {
        assertEquals(DirectWatch.Verdict(true, true, false), DirectWatch().see(0, waiting = false, playing = true, broken = true))
    }

    @Test
    fun `it is proven after playing on without waiting`() {
        val watch = DirectWatch()
        assertFalse(watch.see(0, waiting = false, playing = true, broken = false).proven)
        assertFalse(watch.see(44_999, waiting = false, playing = true, broken = false).proven)
        watch.see(45_000, waiting = true, playing = false, broken = false)
        assertFalse(watch.see(46_000, waiting = false, playing = true, broken = false).proven)
        // 停着不算在放
        assertFalse(watch.see(95_000, waiting = false, playing = false, broken = false).proven)
        assertTrue(watch.see(96_000, waiting = false, playing = true, broken = false).proven)
    }

    @Test
    fun `black only counts when it lasts`() {
        val watch = BlackWatch()
        assertFalse(watch.see(0, black = true))
        assertFalse(watch.see(3_999, black = true))
        assertFalse(watch.see(4_000, black = false))
        assertFalse(watch.see(5_000, black = true))
        assertTrue(watch.see(9_000, black = true))
    }

    @Test
    fun `connection timeout restarts when data arrives or playback no longer waits`() {
        val watch = ConnectionWatch()
        assertFalse(watch.see(0, connecting = true, bytes = 0))
        assertFalse(watch.see(14_000, connecting = true, bytes = 512))
        assertFalse(watch.see(28_999, connecting = true, bytes = 512))
        assertTrue(watch.see(29_000, connecting = true, bytes = 512))
        assertFalse(watch.see(40_000, connecting = false, bytes = 512))
        assertFalse(watch.see(41_000, connecting = true, bytes = 512))
    }

    @Test
    fun `automatic recovery respects quality cap and does not repeat candidates`() {
        val variants = listOf(Transcode("480p", 480), Transcode("1080p", 1080), Transcode("720p", 720), Transcode("720p", 720), Transcode("unknown", 0))
        assertEquals(listOf("720p", "480p"), recoveryTranscodes(variants, 720, emptySet(), 3))
        assertEquals(listOf("480p"), recoveryTranscodes(variants, 720, setOf("720p"), 1))
        assertEquals(listOf("1080p", "720p"), recoveryTranscodes(variants, 0, emptySet(), 2))
        assertEquals(emptyList(), recoveryTranscodes(variants, 240, emptySet(), 2))
        assertEquals(emptyList(), recoveryTranscodes(variants, 0, emptySet(), 0))
    }
}
