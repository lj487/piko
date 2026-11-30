package dev.piko.ui.screens.player

import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals

class ViewerPlaylistTest {
    private fun file(id: String, name: String) = FileStat(kind = "drive#file", id = id, name = name)

    @Test
    fun `the page's own order is kept and only the current video gets its subtitles`() {
        val queue = listOf(file("3", "丙.mp4"), file("1", "甲.mp4"), file("2", "乙.mp4"))
        val siblings = SiblingMedia(
            videos = listOf(file("1", "甲.mp4"), file("9", "甲.第二段.mp4")),
            subtitles = listOf(file("s1", "甲.ja.srt"), file("s2", "甲.zh.srt"), file("s3", "甲.第二段.zh.srt")),
        )
        val entries = viewerEntries(queue, siblings, "1")
        assertEquals(listOf("3", "1", "2"), entries.map { it.fileId })
        assertEquals(listOf("s2", "s1"), entries[1].subtitles.map { it.fileId })
        assertEquals(1, entries.map { it.sectionKey }.distinct().size)
        assertEquals(0, entries[0].subtitles.size + entries[2].subtitles.size)
    }
}
