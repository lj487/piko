package dev.piko.shared.viewer

import kotlin.test.*

class VideoFiltersTest {
    @Test fun exactMarkersAndLinkedLanguages() {
        for ((name, expected) in mapOf("ABC-123" to "0000", "ABC-123-C" to "0100", "ABC-123-U" to "1001",
            "ABC-123-UC" to "1110", "ABC-123-uc-CD1" to "1110", "UC-123-UNCUT" to "0000",
            "ABC-123-CUT" to "0000", "ABC-123-u-part2" to "1001", "ABC-123-UC-B" to "1110")) {
            val marks = videoMarks("$name.mkv")
            assertEquals(expected, VideoFilter.entries.drop(1).take(4).joinToString("") { if (marks.matches(it)) "1" else "0" }, name)
        }
        val video = CatalogRow("a", "", "ABC-123-U.mp4", false)
        for (suffix in listOf("zh-CN", "chs", "en", "")) {
            val sub = CatalogRow("b", "", "ABC-123-U.$suffix.srt", false)
            val zh = Copy(video, "", listOf(sub to "")).hasChineseSubtitle()
            assertEquals(suffix in listOf("zh-CN", "chs"), zh, suffix)
            val marks = videoMarks(video.name, true, zh)
            assertTrue(marks.subtitles)
            assertEquals(zh, marks.matches(VideoFilter.BOTH))
            assertFalse(marks.matches(VideoFilter.NO_SUBS))
        }
        assertTrue(videoMarks("title.mp4", true).matches(VideoFilter.UNMARKED))
    }

    @Test fun roundTripRenameAndRemove() {
        val people = listOf(Person("p", "P", videoIds = listOf("id")), Person("q", "Q", videoIds = listOf("id")))
        fun load(name: String, linked: Boolean, chinese: Boolean) = parsePeopleIndex(phoneIndexText(
            PeopleIndex(people, files = mapOf("id" to IndexedVideo(name, 10, "2026-01", "", chinese, 1080)),
                subtitled = if (linked) setOf("id") else emptySet()), "", "20261213-123456"))!!
        val both = LibraryFilters(VideoFilter.BOTH, "2026", 1080, "p")
        assertEquals(listOf("id"), load("A-U.mp4", true, true).libraryVideoIds("", filters = both))
        assertTrue(load("A-U.mp4", true, false).libraryVideoIds("", filters = both).isEmpty())
        assertTrue(load("A-U.mp4", false, false).libraryVideoIds("", filters = both).isEmpty())
        val renamed = load("A-UC.mp4", false, false)
        assertTrue(renamed.libraryVideoIds("", filters = both.copy(year = "2025")).isEmpty())
        for (filter in VideoFilter.entries.take(4)) assertEquals(listOf("id"), renamed.libraryVideoIds("", filters = LibraryFilters(filter)))
    }

    @Test fun boundaries() {
        assertEquals(CoverLayout.UNKNOWN, coverLayout(Float.NaN))
        assertEquals(CoverLayout.UNKNOWN, coverLayout(0f))
        assertEquals(CoverLayout.PORTRAIT, coverLayout(.849f))
        assertEquals(CoverLayout.CENTER, coverLayout(.85f))
        assertEquals(CoverLayout.CENTER, coverLayout(1.399f))
        assertEquals(CoverLayout.WIDE, coverLayout(1.40f))
    }

    @Test fun preferencesRemainAccountLocalAndOldModuleOrderSurvives() {
        val settings = ViewerChoices(details = TaskPreferences(homeFilter = VideoFilter.BOTH, badges = false,
            library = LibraryFilters(VideoFilter.SUBS, "2026", 720, "p", true, true, VideoSort.NAME, "person", "folder")))
        assertEquals(settings.details, parseChoices(choicesText(settings))?.details)
        val migrated = parseChoices("""{"details":{"modules":["收藏","精选"],"hidden":["精选"]}}""")!!.details
        assertEquals(listOf("收藏", "精选"), migrated.modules.take(2))
        assertEquals(setOf("精选"), migrated.hidden)
        assertTrue("随机发现" in migrated.modules && "最近更新人物" in migrated.modules)
    }

    @Test fun completeScanUpdatesExistingRowsWithoutAddingHiddenVideos() {
        val root = CatalogRow("root", "", "其他", true)
        val video = CatalogRow("a", root.id, "A-U.mp4", false, height = 1080)
        val hidden = CatalogRow("b", root.id, "B-C.mp4", false)
        val sub = CatalogRow("s", root.id, "A-U.zh.srt", false)
        fun scan(vararg rows: CatalogRow) = ScannedVideos(CatalogView((listOf(root, video, hidden) + rows).associateBy { it.id }))
        val old = PeopleIndex(emptyList(), files = mapOf("a" to IndexedVideo("A.mp4", 1, "", "")))
        val linked = scan(sub).display(old)
        assertEquals(setOf("a"), linked.files.keys)
        assertEquals(listOf("a"), linked.libraryVideoIds("", filters = LibraryFilters(VideoFilter.BOTH)))
        val removed = scan().display(linked)
        assertEquals(listOf("a"), removed.libraryVideoIds("", filters = LibraryFilters(VideoFilter.NO_SUBS)))
        assertEquals(2, scan().publishable(old).files.size)
    }

    @Test fun pairedPortraitsRespectPrivacySpaceAndPreferences() {
        assertFalse(TaskPreferences().pairedPortraits)
        assertFalse(allowPortraitPair(false, false, 800f, 1f))
        assertFalse(allowPortraitPair(true, true, 800f, 1f))
        assertFalse(allowPortraitPair(true, false, 319f, 1f))
        assertFalse(allowPortraitPair(true, false, 800f, 1.5f))
        assertTrue(allowPortraitPair(true, false, 320f, 1f))
        assertTrue(allowPortraitPair(true, false, 400f, 1.25f))
        val prefs = TaskPreferences(pairedPortraits = true, featuredTheme = FeaturedTheme.CINEMA)
        assertEquals(prefs, parseChoices(choicesText(ViewerChoices(details = prefs)))?.details)
    }
}
