package dev.piko.ui.screens.drive

import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerMode
import dev.piko.ui.navigation.MainTab
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 看片版：网盘页只剩浏览、下载与移到“_待删除”。 */
class ViewerCommandsTest {
    @BeforeTest
    fun enter() {
        ViewerMode.gate = ViewOnlyGate()
    }

    @AfterTest
    fun leave() {
        ViewerMode.gate = null
    }

    @Test
    fun `the app opens on people and only this build has those tabs`() {
        assertEquals(listOf(MainTab.RECENT, MainTab.PEOPLE, MainTab.LIBRARY, MainTab.TRANSFERS, MainTab.SETTINGS), MainTab.shown)
        assertEquals(MainTab.RECENT, MainTab.home)
        assertEquals(MainTab.TRANSFERS, MainTab.TRANSFERS.inBar)
        ViewerMode.gate = null
        assertEquals(listOf(MainTab.FILES, MainTab.TRANSFERS, MainTab.SETTINGS), MainTab.shown)
        assertEquals(MainTab.FILES, MainTab.home)
        assertEquals(MainTab.TRANSFERS, MainTab.TRANSFERS.inBar)
    }

    private val targets = listOf(
        FileStat(kind = FileKind.FILE, id = "v", parentId = "p", name = "片名.mp4"),
        FileStat(kind = FileKind.FOLDER, id = "f", parentId = "p", name = "文件夹"),
        FileStat(kind = FileKind.FILE, id = "z", parentId = "p", name = "压缩包.zip"),
    )

    @Test
    fun `protected files offer no write actions`() {
        for (place in CommandPlace.entries) {
            for (selection in listOf(targets, targets.take(1), targets.subList(1, 2))) {
                val c = itemCommands(place, selection)
                val writes = listOf(
                    c.cutCopy, c.rename, c.share, c.restoreOrDelete, c.moveCopyTo, c.extract, c.removeRecord,
                    c.vault, c.unvault, c.moveTo, c.cut, c.unwrapOrFlatten, c.mergeFolders,
                )
                assertFalse(writes.any { it }, "$place")
            }
        }
        val inFolder = itemCommands(CommandPlace.FOLDER, targets.take(1))
        assertFalse(inFolder.moveToTrash)
        ViewerMode.gate!!.writes = dev.piko.shared.viewer.ViewerWrites.ALL
        assertTrue(itemCommands(CommandPlace.FOLDER, targets.take(1)).rename)
        assertTrue(inFolder.download)
    }

    @Test
    fun `pages offer nothing that writes`() {
        for (place in CommandPlace.entries) {
            val c = driveCommands(
                CommandInputs(
                    place = place, atRoot = place == CommandPlace.ROOT, selecting = false, clipboardFull = true,
                    itemCount = 5, allSelected = false, typeCount = 3, filtering = false, feedSupported = true, nameParsing = true,
                ),
            )
            assertFalse(
                listOf(c.create, c.paste, c.emptyPlace, c.findDuplicates, c.canonicalNaming, c.addLink).any { it },
                "$place",
            )
        }
        assertEquals(true, driveCommands(
            CommandInputs(
                place = CommandPlace.FOLDER, atRoot = false, selecting = false, clipboardFull = false,
                itemCount = 5, allSelected = false, typeCount = 3, filtering = false, feedSupported = true, nameParsing = true,
            ),
        ).sort)
    }
}
