package dev.piko.shared.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PictureFallbackTest {
    @Test
    fun invalidCoverFallsBackButValidCoverDoesNot() = runBlocking {
        val valid = ByteArray(5000)
        var frames = 0
        suspend fun fallback(): ByteArray { frames++; return valid }
        assertTrue(coverOrFrame({ valid }, { fallback() }) === valid)
        assertEquals(0, frames)
        for (cover in listOf<suspend () -> ByteArray?>({ null }, { ByteArray(1) }, { error("HTTP") })) {
            assertTrue(coverOrFrame(cover, { fallback() }) === valid)
        }
        assertEquals(3, frames)
        assertFailsWith<CancellationException> { coverOrFrame({ throw CancellationException() }, { fallback() }) }
        assertEquals(3, frames)
    }

    @Test
    fun identicalFileReferencesReuseOneIndexedPoster() {
        val hash = "A".repeat(40)
        val rows = listOf(
            CatalogRow("root", "", "日本番号", true),
            CatalogRow("label", "root", "ABC", true),
            CatalogRow("a", "label", "ABC-123.mp4", false, 1000, hash),
            CatalogRow("b", "label", "ABC-124.mp4", false, 1000, hash.lowercase()),
            CatalogRow("c", "label", "ABC-125.mp4", false, 1000, "B".repeat(40)),
        )
        val view = CatalogView(rows.associateBy { it.id })
        val index = PeopleIndex(emptyList(), posters = mapOf("a" to "poster"))
        assertEquals(mapOf("b" to "poster"), reuseIndexedPosters(index, view))
        assertEquals(mapOf(hash to "poster"), indexedPostersByHash(index, view))
        val conflicting = PeopleIndex(emptyList(), posters = mapOf("a" to "poster", "b" to "other"))
        assertTrue(indexedPostersByHash(conflicting, view).isEmpty())
    }
}
