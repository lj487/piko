package dev.piko.shared.viewer.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceWatchTest {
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
}
