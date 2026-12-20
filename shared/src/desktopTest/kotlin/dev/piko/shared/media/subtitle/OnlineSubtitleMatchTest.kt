package dev.piko.shared.media.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class OnlineSubtitleMatchTest {
    private val query = OnlineSubtitleQuery("Life.S01E03.1080p.mkv", "Life S01E03", null)
    private val exact = OnlineSubtitleCandidate("1", OnlineSubtitleSource.XUNLEI, "Life.S01E03.zh.srt",
        "https://example.org/a", "srt", "zh-CN", score = 300)

    @Test fun languageAndManualOverride() {
        assertTrue(OnlineSubtitleMatch.shouldSearch(2, true, false, false))
        assertFalse(OnlineSubtitleMatch.shouldSearch(1, true, false, false))
        assertFalse(OnlineSubtitleMatch.shouldSearch(2, true, true, false))
        assertFalse(OnlineSubtitleMatch.shouldSearch(2, false, false, true))
        assertFalse(OnlineSubtitleMatch.shouldSearch(0, false, false, false))
    }

    @Test fun rejectsOtherEpisodesPartsYearsAndAmbiguity() {
        fun match(file: String, title: String) = OnlineSubtitleMatch.automatic(query.copy(rawFileName = file),
            listOf(exact.copy(title = title, matchedByGcid = true)), false)
        assertTrue(match(query.rawFileName, "Life.S01E04.zh.srt").isEmpty())
        assertTrue(match("Movie.CD1.mp4", "Movie.CD2.srt").isEmpty())
        assertTrue(match("Movie.2012.mp4", "Movie.2021.srt").isEmpty())
        assertTrue(OnlineSubtitleMatch.automatic(query, listOf(exact, exact.copy(id = "2")), false).isEmpty())
        assertTrue(OnlineSubtitleMatch.keyword("Life.S01E03.1080p.mkv").keyword.contains("S01E03"))
    }

    @Test fun filtersMachineAndOtherLanguagesAndCapsRetries() {
        val ranked = listOf(exact.copy(isMachineTranslated = true), exact.copy(languageTag = "en"), exact)
        assertEquals(listOf(exact), OnlineSubtitleMatch.automatic(query, ranked, false))
        val strong = exact.copy(matchedByGcid = true)
        assertEquals(3, OnlineSubtitleMatch.automatic(query, List(5) { strong }, true).size)
        assertTrue(OnlineSubtitleMatch.automatic(query, listOf(exact.copy(title = "Other.S01E03.srt")), false).isEmpty())
    }
}
