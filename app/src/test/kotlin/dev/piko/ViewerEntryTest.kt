package dev.piko

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 入口漏掉闸门就不是看片版：合并原版的改动时这里先红。 */
class ViewerEntryTest {
    private fun source(path: String) = File("src/main/kotlin/dev/piko/$path").readText()

    @Test
    fun gateIsSetBeforeAnythingElse() {
        val app = source("PikoApplication.kt")
        val gate = app.indexOf("ViewOnlyGate().also { ViewerMode.gate = it }")
        assertTrue(gate > 0)
        for (later in listOf("SessionManager(this)", "val clientManager = PikoClientManager(", "services = PikoServices(", "AndroidPikoPlatform(this")) {
            assertTrue(later, app.indexOf(later) > gate)
        }
        assertTrue("gated = createJvmGatedClients(" in app)
        assertTrue("startViewerData(" in app)
        val all = File("src/main/kotlin").walk().filter { it.extension == "kt" }.map { it.readText() }.toList()
        assertEquals(1, all.sumOf { Regex("PikoClientManager[(]\n").findAll(it).count() })
        assertEquals(0, all.sumOf { Regex("PikPakClient[(]").findAll(it).count() })
    }

    @Test
    fun noUpdatesNoLinksNoUploads() {
        assertTrue("if (dev.piko.shared.viewer.ViewerMode.active) null else lazyUpdater" in source("platform/AndroidPikoPlatform.kt"))
        assertTrue("if (intent == null || ViewerMode.active) return" in source("MainActivity.kt"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse("android.intent.action.VIEW" in manifest)
        assertFalse("android.intent.action.SEND" in manifest)
        assertFalse("REQUEST_INSTALL_PACKAGES" in manifest)
        assertTrue("LEANBACK_LAUNCHER" in manifest)
    }

    /** 电视界面里没有删除，也不引用会改网盘的东西。 */
    @Test
    fun theTvPagesOfferNoDelete() {
        val pages = File("../ui/src/commonMain/kotlin/dev/piko/ui/viewer/tv").walk().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertTrue(pages.isNotBlank())
        for (word in listOf("moveToPendingDelete", "FileCommands", "FileMutations", "FileWriteCommand", "permittingMove", "batchMove", "uploadManager", "instantMagnetRepository", "rememberPlayerFileActions")) {
            assertFalse(word, word in pages)
        }
    }
}
