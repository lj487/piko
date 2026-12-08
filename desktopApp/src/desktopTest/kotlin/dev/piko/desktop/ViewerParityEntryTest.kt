package dev.piko.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerMode
import dev.piko.ui.navigation.MainTab

class ViewerParityEntryTest {
    @Test
    fun `viewer opens people and retains all desktop navigation destinations`() {
        val previous = ViewerMode.gate
        try {
            ViewerMode.gate = ViewOnlyGate()
            assertEquals(MainTab.PEOPLE, MainTab.home)
            assertEquals(
                listOf(MainTab.PEOPLE, MainTab.RECENT, MainTab.FILES, MainTab.SETTINGS, MainTab.TRANSFERS),
                MainTab.shown + MainTab.TRANSFERS,
            )
            ViewerMode.gate = null
            assertEquals(MainTab.FILES, MainTab.home)
        } finally {
            ViewerMode.gate = previous
        }
    }

    @Test
    fun `desktop initializes viewer before network and retains running tasks`() {
        val main = File("src/desktopMain/kotlin/dev/piko/desktop/Main.kt").readText()
        assertTrue(main.indexOf("ViewerMode.gate = ViewOnlyGate()") in 0 until main.indexOf("createServices(settings, preferences)"))
        assertTrue("gated = createJvmGatedClients(" in main)
        assertTrue("ViewerMode.data = viewer" in main)
        assertTrue("viewerBusy > 0" in main)
        assertTrue("viewer.wake()" in main)
        assertTrue("viewer.idle()" in main)
    }
}
