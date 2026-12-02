package dev.piko.shared.viewer

import io.github.nihildigit.pikpak.FileStat
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

class RecentAddedTest {
    private fun folder(id: String, name: String, parent: String = "") = FileStat(kind = "drive#folder", id = id, parentId = parent, name = name)
    private fun video(id: String, name: String, parent: String, created: String) = FileStat(kind = "drive#file", id = id, parentId = parent, name = name, size = "1000", createdTime = created)

    private val drive = listOf(
        folder("people", "按人物"), folder("amy", "Amy", "people"), folder("pack", "My Pack"), folder("tg", "My Telegram"), folder("chat", "某个频道", "tg"),
        folder("importing", "_导入中"), folder("task", "task", "importing"), folder("trash", "_待删除"), folder("own", "自己的文件夹"),
        video("lib", "Old.mp4", "amy", "2026-12-02T10:00:00.000+08:00"),
        video("p1", "Pack new.mp4", "pack", "2026-12-02T09:00:00.000+08:00"),
        video("t1", "From telegram.mp4", "chat", "2026-12-03T08:00:00.000+08:00"),
        video("root", "Root.mkv", "", "2026-12-01T08:00:00.000+08:00"),
        video("dl", "Downloaded.mp4", "task", "2026-12-02T20:00:00.000+08:00"),
        video("same", "old.MP4", "task", "2026-12-03T09:00:00.000+08:00"),
        video("aged", "Aged.mp4", "pack", "2026-10-01T08:00:00.000+08:00"),
        video("gone", "Gone.mp4", "trash", "2026-12-03T08:00:00.000+08:00"),
        video("mine", "Mine.mp4", "own", "2026-12-03T08:00:00.000+08:00"),
        FileStat(kind = "drive#file", id = "pic", parentId = "pack", name = "a.jpg", size = "10", createdTime = "2026-12-03T08:00:00.000+08:00"),
    )
    private val view = CatalogView(drive.map(::rowOf).associateBy { it.id })

    @Test
    fun `unsorted videos are the new ones in the places other ways of adding put them`() {
        // 片库里的、太早的、待删除的、自己建的文件夹里的、不是视频的、片库里已有同名的都不算
        assertEquals(listOf("t1", "dl", "p1", "root"), view.unsorted("2026-11-03").map { it.id })
        assertEquals(listOf("t1", "dl", "p1"), view.unsorted("2026-12-02").map { it.id })
        val file = view.rows.getValue("p1").toFile()
        assertEquals(listOf("p1", "Pack new.mp4", "pack"), listOf(file.id, file.name, file.parentId))
    }

    @Test
    fun `library and unsorted videos are put together by when they were added`() {
        val index = PeopleIndex(
            emptyList(),
            recent = listOf("r1", "r2", "r3"),
            files = mapOf(
                "r1" to IndexedVideo("a.mp4", 1, "2026-12-02T10:00:00", ""),
                "r2" to IndexedVideo("b.mp4", 1, "2026-11-20T10:00:00", ""),
                "r3" to IndexedVideo("c.mp4", 1, "2026-11-01T10:00:00", ""),
            ),
        )
        val loose = view.unsorted("2026-11-03")       // t1 12-03, dl 12-02 20:00, p1 12-02 09:00, root 12-01
        assertEquals(listOf("t1", "dl", "r1", "p1", "root", "r2", "r3"), recentAdded(index, loose, 60))
        assertEquals(listOf("t1", "dl", "r1"), recentAdded(index, loose, 3))
        assertEquals(listOf("r1", "r2"), recentAdded(index, emptyList(), 2))
        assertEquals(listOf("t1", "dl", "p1", "root"), recentAdded(null, loose, 60))
        // 片库里的不知道时间：当它新
        val unknown = PeopleIndex(emptyList(), recent = listOf("x"))
        assertEquals(listOf("x", "t1"), recentAdded(unknown, loose, 2))
    }

    @Test
    fun `days ago is a plain date`() {
        val now = 1_796_274_000_000L                  // 2026-12-03 05:00 UTC
        assertEquals("2026-11-03", daysAgo(now, 30, TimeZone.UTC))
        assertEquals("2026-12-03", daysAgo(now, 0, TimeZone.UTC))
    }
}
