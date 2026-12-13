package dev.piko.shared.viewer

import dev.piko.shared.media.player.PlaylistEntry
import dev.piko.shared.media.player.SubtitleCue
import dev.piko.shared.media.player.SubtitleCueTrack
import dev.piko.shared.media.player.SubtitleRef
import dev.piko.shared.media.player.attachSubtitlesByName
import dev.piko.shared.media.player.buildPlaylist
import dev.piko.shared.media.player.buildRawPlaylist
import dev.piko.shared.media.player.isChineseSubtitle
import dev.piko.shared.media.player.parseSubtitleCues
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewerSubtitleTest {
    @Test
    fun `srt with numbers, tags, entities and windows line ends`() {
        val track = parseSubtitleCues(
            "﻿1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>第一句</i>\r\n第二行\r\n\r\n" +
                "2\r\n00:01:00,5 --> 00:01:01,000 X1:10\r\n{\\an8}A &amp; B\r\n",
        )
        assertEquals(
            listOf(SubtitleCue(1_000, 2_500, "第一句\n第二行"), SubtitleCue(60_500, 61_000, "A & B")),
            track.cues,
        )
    }

    @Test
    fun `srt without blank lines between cues`() {
        val track = parseSubtitleCues("1\n00:00:01,000 --> 00:00:02,000\n甲\n2\n00:00:03,000 --> 00:00:04,000\n乙\n")
        assertEquals(listOf("甲", "乙"), track.cues.map { it.text })
    }

    @Test
    fun `webvtt with header, notes, ids, settings and short clocks`() {
        val track = parseSubtitleCues(
            "WEBVTT - x\n\nNOTE 不是字幕\n\nSTYLE\n::cue { color: red }\n\nid-1\n00:01.000 --> 00:02.000 line:90% align:center\n<v 某人>你好<00:01.500> 世界</v>\n\n" +
                "01:00:00.000 --> 01:00:01.000\n一小时\n",
        )
        assertEquals(listOf(SubtitleCue(1_000, 2_000, "你好 世界"), SubtitleCue(3_600_000, 3_601_000, "一小时")), track.cues)
    }

    @Test
    fun `ass keeps the words and drops effects and drawings`() {
        val track = parseSubtitleCues(
            "[Script Info]\nTitle: x\n[V4+ Styles]\nFormat: Name, Fontname\nStyle: Default,Arial\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Comment: 0,0:00:00.00,0:00:09.00,Default,,0,0,0,,不显示\n" +
                "Dialogue: 0,0:00:01.50,0:00:02.00,Default,,0,0,0,,{\\pos(1,2)\\b1}上,下\\N第二行\n" +
                "Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,{\\p1}m 0 0 l 100 0{\\p0}\n",
        )
        assertEquals(listOf(SubtitleCue(1_500, 2_000, "上,下\n第二行")), track.cues)
    }

    @Test
    fun `garbage and empty cues give nothing`() {
        assertEquals(emptyList(), parseSubtitleCues("").cues)
        assertEquals(emptyList(), parseSubtitleCues("只是一段文字\n没有时间").cues)
        assertEquals(emptyList(), parseSubtitleCues("1\n00:00:02,000 --> 00:00:01,000\n倒着的\n").cues)
        assertEquals(emptyList(), parseSubtitleCues("1\n00:00:01,000 --> 00:00:02,000\n\n").cues)
    }

    @Test
    fun `the cue shown follows the position, seeks included`() {
        val track = SubtitleCueTrack(
            listOf(
                SubtitleCue(5_000, 6_000, "三"),
                SubtitleCue(1_000, 4_000, "长"),
                SubtitleCue(2_000, 3_000, "短"),
            ),
        )
        assertNull(track.textAt(0))
        assertEquals("长", track.textAt(1_000))
        assertEquals("长\n短", track.textAt(2_500))
        assertEquals("长", track.textAt(3_000))
        assertNull(track.textAt(4_000))
        assertEquals("三", track.textAt(5_999))
        assertNull(track.textAt(6_000))
        assertEquals("长", track.textAt(1_500))
        assertNull(SubtitleCueTrack(emptyList()).textAt(1))
    }

    @Test
    fun `chinese is recognised from the code or the label`() {
        for (code in listOf("zh", "chi", "zho", "chs", "zh-CN", "zh_Hant")) assertTrue(isChineseSubtitle(code, null), code)
        for (code in listOf("ja", "jpn", "en", "ko")) assertFalse(isChineseSubtitle(code, "中文"), code)
        assertTrue(isChineseSubtitle(null, "简体中文"))
        assertTrue(isChineseSubtitle("简", null))
        assertFalse(isChineseSubtitle(null, "日本語"))
        assertFalse(isChineseSubtitle(null, null))
    }

    private fun entry(id: String, name: String) = PlaylistEntry(fileId = id, name = name, label = "")
    private fun ref(id: String, name: String) = SubtitleRef(id, name, null)

    private val videos = listOf(entry("v1", "片名.mp4"), entry("v2", "片名.第二段.mp4"), entry("v3", "ABC-123.mp4"))
    private val subtitles = listOf(
        ref("s1", "片名.ja.srt"),
        ref("s2", "片名.zh.srt"),
        ref("s3", "片名.第二段.zh.srt"),
        ref("s4", "ABC-123.zh.srt"),
        ref("s5", "ABC-123.zh.2.srt"),
        ref("s6", "没有视频.zh.srt"),
    )

    @Test
    fun `subtitles go to the longest matching name, chinese first, parser on or off`() {
        val playlists = listOf(
            attachSubtitlesByName(buildRawPlaylist(videos), subtitles),
            attachSubtitlesByName(buildPlaylist(videos, subtitles, currentFileId = "v1"), subtitles),
        )
        for (playlist in playlists) {
            val byId = playlist.associateBy { it.fileId }
            assertEquals(listOf("s2", "s1"), byId.getValue("v1").subtitles.map { it.fileId })
            assertEquals(listOf("s3"), byId.getValue("v2").subtitles.map { it.fileId })
            assertEquals(setOf("s4", "s5"), byId.getValue("v3").subtitles.map { it.fileId }.toSet())
        }
    }

    @Test
    fun `a shared subtitle stays while another video still uses it`() {
        fun video(id: String, name: String) = FileStat(kind = "drive#file", id = id, parentId = "p", name = name)
        val mp4 = video("a", "片名.mp4")
        val mkv = video("b", "片名.mkv")
        val subtitle = video("s", "片名.zh.srt")
        assertEquals(emptyList(), companionSubtitles(setOf("a"), listOf(mp4, mkv), listOf(subtitle)))
        assertEquals(listOf(subtitle), companionSubtitles(setOf("a", "b"), listOf(mp4, mkv), listOf(subtitle)))
        assertTrue(isSubtitleFolder(FileStat(kind = "drive#folder", id = "f", name = "字幕")))
        assertTrue(isSubtitleFolder(FileStat(kind = "drive#folder", id = "f", name = "Subs")))
        assertFalse(isSubtitleFolder(FileStat(kind = "drive#file", id = "f", name = "字幕")))
    }
}
