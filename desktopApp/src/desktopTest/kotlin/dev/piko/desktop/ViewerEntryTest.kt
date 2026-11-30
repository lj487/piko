package dev.piko.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 入口漏掉闸门就不是看片版：合并原版的改动时这里先红。 */
class ViewerEntryTest {
    private fun source(path: String) = File("src/desktopMain/kotlin/dev/piko/desktop/$path").readText()

    @Test
    fun `the gate is set before anything else and every client gets it`() {
        val main = source("Main.kt")
        val gate = main.indexOf("ViewerMode.gate = ViewOnlyGate()")
        assertTrue(gate > 0)
        for (later in listOf("DesktopSettingsStore()", "createServices(settings, preferences)", "DesktopPikoPlatform(settings")) {
            assertTrue(main.indexOf(later) > gate, later)
        }
        assertEquals(1, Regex("PikoClientManager\\(\\n").findAll(main).count())
        assertTrue("gated = createJvmGatedClients(" in main)
        assertTrue("startViewerData(" in main)
        assertEquals(0, File("src/desktopMain").walk().filter { it.extension == "kt" }.sumOf { Regex("PikPakClient\\(").findAll(it.readText()).count() })
    }

    @Test
    fun `it never updates itself and takes no links or uploads`() {
        assertTrue("if (ViewerMode.active) null else DesktopAppUpdater.create()" in source("DesktopPikoPlatform.kt"))
        assertTrue("ViewerMode.active -> null" in source("DesktopPikoPlatform.kt"))
        assertTrue("if (ViewerMode.active) return false" in source("Main.kt"))
        assertTrue("ViewerMode.active" in source("MagnetDropTarget.kt"))
    }
}
