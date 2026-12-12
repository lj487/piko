package dev.piko.shared.state

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class LinkFileReaderTest {
    private val hash = "c9e15763f722f23e98a29decdfae341b98d53056"
    private val hash2 = "500a68f42941ca214ba78490c1f5aafbaec5581e"

    @Test
    fun mixedLocalFilesAreDeduplicatedAndPartialFailuresAreReported() {
        val dir = Files.createTempDirectory("link-batch").toFile()
        try {
            val a = File(dir, "a.txt").apply { writeText("magnet:?xt=urn:btih:$hash\n") }
            val b = File(dir, "b.txt").apply { writeText("$hash\nmagnet:?xt=urn:btih:$hash2") }
            val broken = File(dir, "bad.torrent").apply { writeText("not a torrent") }
            val unsupported = File(dir, "data.bin").apply { writeText(hash) }
            val result = LinkFileReader.read(listOf(a, broken, b, unsupported))
            assertEquals(listOf(hash, hash2), result.links.map { it.infoHash })
            assertEquals(2, result.failed)
            assertEquals(0, result.skipped)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oversizedTextDoesNotPreventReadingOtherFiles() {
        val dir = Files.createTempDirectory("link-limit").toFile()
        try {
            val oversized = File(dir, "large.txt").apply { writeBytes(ByteArray(1024 * 1024 + 1)) }
            val valid = File(dir, "valid.txt").apply { writeText("magnet:?xt=urn:btih:$hash") }
            val result = LinkFileReader.read(listOf(oversized, valid))
            assertEquals(listOf(hash), result.links.map { it.infoHash })
            assertEquals(1, result.failed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fileCountIsBounded() {
        val dir = Files.createTempDirectory("link-count").toFile()
        try {
            val file = File(dir, "one.txt").apply { writeText("magnet:?xt=urn:btih:$hash") }
            val result = LinkFileReader.read(List(65) { file })
            assertEquals(1, result.links.size)
            assertEquals(1, result.skipped)
        } finally {
            dir.deleteRecursively()
        }
    }
}
