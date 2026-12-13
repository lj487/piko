package dev.piko.ui.screens.drive

import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerMode
import dev.piko.ui.adaptive.WidthClass
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FolderPostersTest {
    @AfterTest
    fun leave() {
        ViewerMode.gate = null
    }

    private fun video(id: String, name: String, size: Long, link: String = "https://t/$id") =
        FileStat(kind = FileKind.FILE, id = id, parentId = "p", name = name, size = size.toString(), thumbnailLink = link)

    private fun folder(id: String, name: String) = FileStat(kind = FileKind.FOLDER, id = id, parentId = "p", name = name)

    @Test
    fun `the largest video with a picture becomes the poster`() {
        val files = listOf(
            video("a", "小.mp4", 10),
            video("b", "大.mp4", 100),
            video("c", "没有画面.mp4", 1000, link = ""),
            folder("f", "子文件夹"),
            FileStat(kind = FileKind.FILE, id = "t", parentId = "p", name = "说明.txt", size = "5000", thumbnailLink = "https://t/t"),
        )
        assertEquals("b", posterVideo(files)?.id)
        assertNull(posterVideo(files.filter { it.id in setOf("c", "f", "t") }))
        assertNull(posterVideo(emptyList()))
    }

    @Test
    fun `subtitle folders are not searched`() {
        val files = listOf(folder("s", "字幕"), folder("2", "乙"), folder("1", "甲"), folder("3", "丙"), folder("4", "丁"))
        assertEquals(3, posterFolders(files).size)
        assertEquals(emptyList(), posterFolders(files).filter { it.id == "s" })
    }

    @Test
    fun `posters are narrower so more fit in a row, only in the viewer`() {
        assertEquals(2, tileColumns(DriveViewMode.POSTER, TileSize.MEDIUM, WidthClass.Compact))
        ViewerMode.gate = ViewOnlyGate()
        assertEquals(3, tileColumns(DriveViewMode.POSTER, TileSize.MEDIUM, WidthClass.Compact))
        assertEquals(1, tileColumns(DriveViewMode.LIST, TileSize.MEDIUM, WidthClass.Compact))
    }
}
