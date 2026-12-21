package dev.piko.ui.viewer

import dev.piko.shared.viewer.CarouselPreferences
import kotlin.test.*

class WindowsViewerTest {
    @Test fun disabledSearchIsTheDefault() {
        val options = dev.piko.shared.viewer.ViewerSubtitleOptions()
        assertFalse(options.searchable)
        assertFalse(options.autoSave)
        assertTrue(options.copy(enabled = true).searchable)
        assertFalse(options.copy(enabled = true, sources = options.sources.copy(
            xunleiEnabled = false, subtitleCatEnabled = false)).searchable)
    }

    @Test fun wheelStepsAndTrackpadBursts() {
        val wheel = WheelSteps()
        assertEquals(-1, wheel.step(-1f, 0))
        assertEquals(0, wheel.step(-3f, 50))
        assertEquals(1, wheel.step(1f, 200))
        assertEquals(0, wheel.step(.4f, 400))
        assertEquals(1, wheel.step(.4f, 420))
        assertEquals(0, wheel.step(.5f, 650))
        assertEquals(0, wheel.step(.5f, 1000))
        assertEquals(0, wheel.step(-.4f, 1020))
        assertEquals(-1, wheel.step(-.5f, 1030))
    }

    @Test fun wrapInBothDirections() {
        assertEquals(5, CarouselPreferences().seconds)
        assertEquals(0, carouselPage(0, -1, 1))
        assertEquals(7, carouselPage(0, -1, 8))
        assertEquals(0, carouselPage(7, 1, 8))
        assertEquals(2, carouselPage(6, -4, 8))
    }

    @Test fun selectionFollowsDisplayedOrder() {
        val ids = listOf("c", "b", "a", "d")
        assertEquals(setOf("c", "b", "a"), selectMovies(ids, emptySet(), "a", "c", true))
        assertEquals(setOf("a", "d"), selectMovies(ids, setOf("a"), "gone", "d", true))
        assertTrue(selectMovies(ids, setOf("a"), null, "a", false).isEmpty())
    }
}
