package dev.piko.shared.viewer

import dev.piko.shared.media.player.ExternalSubtitle
import dev.piko.shared.media.player.IosSubtitleLoader
import dev.piko.shared.media.player.PlaylistEntry
import dev.piko.shared.media.player.SubtitleCue
import dev.piko.shared.media.player.SubtitleRef
import dev.piko.shared.media.player.attachSubtitlesByName
import dev.piko.shared.media.player.buildPlaylist
import dev.piko.shared.media.player.isChineseSubtitle
import dev.piko.shared.media.player.parseSubtitleCues
import dev.piko.shared.network.createIosGatedClients
import io.ktor.client.request.post
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 桌面上跑过的同一套逻辑，再在 Kotlin/Native 上过一遍：正则与文件读写的实现不同。 */
class ViewerIosTest {
    @Test
    fun multiplePeopleReferenceOneCodeFileWithoutPersonFolders() {
        val rules = dev.piko.shared.viewer.imports.ImportRules(organizationRules)
        val rows = listOf(
            CatalogRow("root", "", "日本番号", true),
            CatalogRow("label", "root", "QXZA", true),
            CatalogRow("video", "label", "QXZA-557.mp4", false, created = "2026-12-08T00:00:00"),
        )
        val view = CatalogView(rows.associateBy { it.id })
        val base = PeopleIndex(emptyList(), updated = "20261208-000000")
        val fresh = freshVideos(base, view, rules, { listOf("Example One", "Example Two") }, { null })
        val index = base.growing(fresh)
        assertEquals(2, index.people.size)
        assertTrue(index.people.all { it.folderId == null && it.videoIds == listOf("video") })
        assertEquals(1, view.videos.size)
        assertEquals("/日本番号/QXZA", view.videos.single().second)
        assertEquals("/日本番号/QXZA", planLibraryOrganization(view, index, rules).single().files.single().destination)
    }

    @Test
    fun originalOrganizationRulesOnNative() {
        val rules = dev.piko.shared.viewer.imports.ImportRules(organizationRules)
        val rows = listOf(
            CatalogRow("root", "", "日本番号", true),
            CatalogRow("actor", "root", "Example Actor", true),
            CatalogRow("label", "root", "QXZA", true),
            CatalogRow("a", "actor", "QXZA-557-LTX.MP4", false, 1000, "AA", duration = 100.0, width = 1920, height = 1080),
            CatalogRow("b", "label", "qxza557-c.mkv", false, 1000, "BB", duration = 100.5, width = 1920, height = 1080),
            CatalogRow("c", "label", "QXZA-557-UC.mp4", false, 1000, "CC", duration = 150.0, width = 1920, height = 1080),
            CatalogRow("d", "label", "QXZA-557.mp4", false, 1000, "DD"),
        )
        val view = CatalogView(rows.associateBy { it.id })
        val index = PeopleIndex(listOf(Person("test", "Example Actor", videoIds = listOf("a", "b", "c", "d"), kinds = setOf(PersonKind.CODE))))
        val unverified = planLibraryOrganization(view, index, rules).flatMap { it.files }
        assertEquals("/日本番号/Example Actor", unverified.single { it.row.id == "a" }.destination)
        assertTrue(unverified.all { it.destination == it.path && it.name == it.row.name })
        val plan = planLibraryOrganization(view, index, rules, setOf("QXZA-557")).flatMap { it.files }
        assertEquals(4, plan.size)
        assertTrue(plan.all { it.destination == "/日本番号/QXZA" && it.name == it.row.name })
        val report = findDuplicates(view, rules)
        val group = report.same.single()
        assertEquals(setOf("a", "b"), (listOf(group.keep) + group.extra).map { it.row.id }.toSet())
        assertFalse(group.extra.any { it.row.id == "c" || it.row.id == "d" })
        assertFalse(dev.piko.shared.viewer.imports.ImportOrganizer.sameLength(0.0, 100.0))
    }

    @Test
    fun subtitlesParseOnNative() {
        assertEquals(
            listOf(SubtitleCue(1_000, 2_500, "第一句\n第二行"), SubtitleCue(60_500, 61_000, "A & B")),
            parseSubtitleCues("﻿1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>第一句</i>\r\n第二行\r\n\r\n2\r\n00:01:00,5 --> 00:01:01,000\r\n{\\an8}A &amp; B\r\n").cues,
        )
        assertEquals(
            listOf(SubtitleCue(1_000, 2_000, "你好 世界")),
            parseSubtitleCues("WEBVTT\n\n00:01.000 --> 00:02.000 line:90%\n<v 某人>你好<00:01.500> 世界</v>\n").cues,
        )
        assertEquals(
            listOf(SubtitleCue(1_500, 2_000, "上,下\n第二行")),
            parseSubtitleCues(
                "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                    "Dialogue: 0,0:00:01.50,0:00:02.00,Default,,0,0,0,,{\\pos(1,2)}上,下\\N第二行\n",
            ).cues,
        )
        assertTrue(isChineseSubtitle("zh", null))
        assertFalse(isChineseSubtitle("ja", null))
    }

    @Test
    fun playlistPicksChineseFirstOnNative() {
        val videos = listOf(PlaylistEntry("v1", "片名.mp4", ""), PlaylistEntry("v2", "ABC-123.mp4", ""))
        val subtitles = listOf(
            SubtitleRef("s1", "片名.ja.srt", null),
            SubtitleRef("s2", "片名.zh.srt", null),
            SubtitleRef("s3", "ABC-123.zh.srt", null),
        )
        val byId = attachSubtitlesByName(buildPlaylist(videos, subtitles, "v1"), subtitles).associateBy { it.fileId }
        assertEquals(listOf("s2", "s1"), byId.getValue("v1").subtitles.map { it.fileId })
        assertEquals(listOf("s3"), byId.getValue("v2").subtitles.map { it.fileId })
    }

    @Test
    fun loaderReadsLocalFilesAndSurvivesMissingOnes() = runBlocking {
        val path = Path(SystemTemporaryDirectory, "viewer-test.zh.srt")
        SystemFileSystem.sink(path).buffered().use { it.writeString("1\n00:00:01,000 --> 00:00:02,000\n你好\n") }
        val track = assertNotNull(IosSubtitleLoader.load(ExternalSubtitle(path.toString(), "t", "zh")))
        assertEquals("你好", track.textAt(1_500))
        assertNull(IosSubtitleLoader.load(ExternalSubtitle("/nonexistent/x.srt", "t", "zh")))
        assertNull(IosSubtitleLoader.load(ExternalSubtitle("http://127.0.0.1:1/none", "t", "zh")))
    }

    @Test
    fun gatedDarwinClientsRefuseWritesBeforeSending() = runBlocking {
        val clients = createIosGatedClients(ViewOnlyGate())
        assertFailsWith<ViewOnlyException> { clients.api.post("https://api-drive.mypikpak.com/drive/v1/files") }
        assertFailsWith<ViewOnlyException> { clients.cdn.post("https://api-drive.mypikpak.com/drive/v1/files") }
        clients.api.close()
        clients.cdn.close()
    }
}
