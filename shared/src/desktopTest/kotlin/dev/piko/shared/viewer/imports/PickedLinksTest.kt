package dev.piko.shared.viewer.imports

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PickedLinksTest {
    private val dir = Files.createTempDirectory("picked").toFile().apply { deleteOnExit() }
    private fun file(name: String, bytes: ByteArray) = File(dir, name).apply { writeBytes(bytes) }.path
    private fun hash(n: Int) = n.toString().padStart(40, '0')

    private val torrent = "d4:infod6:lengthi1e4:name5:a.mp412:piece lengthi16384e6:pieces20:${"a".repeat(20)}ee".encodeToByteArray()

    @Test
    fun `torrents and text files with magnets are read together, one bad file does not stop the rest`() {
        val fromTorrent = torrentToMagnet(torrent)
        val got = readPickedLinks(
            listOf(
                file("one.torrent", torrent),
                file("list.txt", "first magnet:?xt=urn:btih:${hash(1)}&dn=x\nsecond magnet:?xt=urn:btih:${hash(2)}\nagain magnet:?xt=urn:btih:${hash(1)}".encodeToByteArray()),
                file("same.torrent", torrent),
                file("empty.torrent", ByteArray(0)),
                file("broken.torrent", "d3:foo3:bare".encodeToByteArray()),
                file("notes.txt", "nothing here".encodeToByteArray()),
                File(dir, "gone.torrent").path,
            ),
        )
        assertEquals(listOf(magnetHash(fromTorrent), hash(1), hash(2)), got.magnets.map(::magnetHash))
        assertEquals(4, got.bad.size, got.bad.toString())
        assertTrue(got.bad.any { it.startsWith("empty.torrent") } && got.bad.any { it.startsWith("broken.torrent") } && got.bad.any { it.startsWith("notes.txt") } && got.bad.any { it.startsWith("gone.torrent") }, got.bad.toString())
    }

    @Test
    fun `the name in a magnet is decoded`() {
        assertEquals("中文 a.mp4", magnetName("magnet:?xt=urn:btih:${hash(1)}&dn=%E4%B8%AD%E6%96%87+a.mp4&tr=udp%3A%2F%2Fx"))
        assertEquals("a.mp4", magnetName(torrentToMagnet(torrent)))
        assertEquals("", magnetName("magnet:?xt=urn:btih:${hash(1)}"))
        assertEquals("50%", magnetName("magnet:?dn=50%"))
    }
}
