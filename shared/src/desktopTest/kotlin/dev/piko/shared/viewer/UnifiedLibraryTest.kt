package dev.piko.shared.viewer

import kotlin.test.*

class UnifiedLibraryTest {
    @Test fun oldSettingsOpenInUnifiedModeAndKeepIndependentFavourites() {
        val legacy = parseChoices("""{"favourites":["person"]}""")!!
        assertTrue(legacy.unifiedUi)
        assertFalse(legacy.fastPlayback)
        val fast = legacy.copy(fastPlayback = true)
        assertEquals(fast, parseChoices(choicesText(fast)))
        val current = legacy.copy(unifiedUi = false, videoFavourites = setOf("movie"))
        assertEquals(current, parseChoices(choicesText(current)))
        assertEquals(setOf("person"), current.favourites)
    }

    @Test fun aliasesAndSharedVideosDoNotDuplicateResults() {
        val index = PeopleIndex(listOf(
            Person("p", "Name", also = listOf("Alias"), videoIds = listOf("a", "b")),
            Person("q", "Alias", videoIds = listOf("b")),
        ), files = mapOf("a" to IndexedVideo("ABC-01", 2, "2025", ""),
            "b" to IndexedVideo("film", 4, "2026", "")), subtitled = setOf("a"))
        assertEquals(listOf("b", "a"), index.libraryVideoIds("alias"))
        assertEquals(listOf("a"), index.libraryVideoIds("abc", subtitledOnly = true))
        assertEquals(listOf("b"), index.libraryVideoIds("", setOf("b")))
        assertEquals(listOf("a"), index.libraryVideoIds("", watched = setOf("b"), unseenOnly = true))
        assertTrue(index.libraryVideoIds("", emptySet()).isEmpty())
    }
}
