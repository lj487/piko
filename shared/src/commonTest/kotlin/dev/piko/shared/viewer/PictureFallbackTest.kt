package dev.piko.shared.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertFalse
import io.github.nihildigit.pikpak.FileStat
import dev.piko.shared.viewer.imports.ImportProblem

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

    @Test
    fun oldMissingPostersAreIncludedOncePerContentAndTallVideosAreSkipped() {
        val hash = "A".repeat(40)
        val rows = listOf(
            CatalogRow("root", "", "按人物", true),
            CatalogRow("folder", "root", "Example", true),
            CatalogRow("old", "folder", "old.mp4", false, 1000, hash, "2020-01-01"),
            CatalogRow("new", "folder", "new.mp4", false, 1000, hash, "2026-12-01"),
            CatalogRow("tall", "folder", "tall.mp4", false, 1000, "B".repeat(40), width = 720, height = 1080),
            CatalogRow("other", "folder", "other.mp4", false, 1000, "C".repeat(40), "2019-01-01"),
        )
        val view = CatalogView(rows.associateBy { it.id })
        val index = PeopleIndex(emptyList(), updated = "20261208-000000")
        assertEquals(listOf("new", "other"), missingPosterRows(index, view) { false }.map { it.first.id })
        assertEquals(listOf("other"), missingPosterRows(index, view) { it == hash }.map { it.first.id })
        assertEquals(listOf("other"), missingPosterRows(index.changed(posters = mapOf("old" to "poster")), view) { false }.map { it.first.id })
        assertEquals(listOf("h1", "p1", "h2", "p2", "p3"), interleavePictures(listOf("h1", "h2"), listOf("p1", "p2", "p3")))
    }

    @Test
    fun cloudPictureIdentityMustBeUniqueAndMatchSizeAndHash() {
        val hash = "A".repeat(40)
        val name = "$hash.jpg"
        fun file(id: String, filename: String = name, size: String = "5000", kind: String = "drive#file", trashed: Boolean = false) =
            FileStat(kind = kind, id = id, name = filename, size = size, hash = hash, trashed = trashed)
        val good = file("id")
        assertNull(pictureFile(listOf(file("trash", trashed = true)), name))
        assertEquals("id", pictureFile(listOf(good), name)?.id)
        requirePictureMatch(good, hash, 5000)
        assertFailsWith<ImportProblem> { requirePictureMatch(good, "B".repeat(40), 5000) }
        assertFailsWith<ImportProblem> { requirePictureMatch(good, hash, 5001) }
        assertFailsWith<ImportProblem> { pictureFile(listOf(good, file("id2")), name) }
        assertFailsWith<ImportProblem> { pictureFile(listOf(file("id3", name.lowercase())), name) }
        assertFailsWith<ImportProblem> { pictureFile(listOf(file("id4", kind = "drive#folder")), name) }
    }

    @Test
    fun posterSkipsBrokenAndExtremeFramesAndUsesLaterValidFrame() = runBlocking {
        var closed = 0
        class FakePicture(override val width: Int, override val height: Int, override val light: Double) : Picture {
            override val faces = emptyList<FaceBox>()
            override fun jpeg(box: PixelBox, maxWidth: Int) = ByteArray(5000)
            override fun close() { closed++ }
        }
        var attempt = 0
        val tools = object : PictureTools {
            override val onWifi = true
            override suspend fun frame(url: String, fraction: Double): Picture? = when (++attempt) {
                1 -> error("temporary frame failure")
                2 -> FakePicture(720, 480, 0.0)
                3 -> FakePicture(720, 480, 120.0)
                else -> null
            }
            override fun open(bytes: ByteArray): Picture? = if (bytes[0] == 1.toByte()) FakePicture(200, 300, 100.0) else null
        }
        assertTrue(tools.posterOf("video")?.size == 5000)
        assertEquals(2, closed)
        assertFalse(validPicture(tools, ByteArray(5000)))
        assertTrue(validPicture(tools, ByteArray(5000).apply { this[0] = 1 }))
    }
}
