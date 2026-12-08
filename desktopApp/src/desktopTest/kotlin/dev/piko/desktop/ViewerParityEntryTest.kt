package dev.piko.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class ViewerParityEntryTest {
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
