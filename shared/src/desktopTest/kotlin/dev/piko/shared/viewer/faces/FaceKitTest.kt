package dev.piko.shared.viewer.faces

import dev.piko.shared.viewer.CatalogRow
import dev.piko.shared.viewer.EditKind
import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.PersonKind
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.shared.viewer.gcidOf
import dev.piko.shared.viewer.recognised
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FaceKitTest {
    private val dir: File = createTempDirectory("faces").toFile()
    private val data = Random(1).nextBytes(9_000_000)

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private class Web(val data: ByteArray, var failAt: Int = -1) : ViewerWeb {
        val asked = mutableListOf<Long>()
        override suspend fun page(url: String) = error("no")
        override suspend fun part(url: String, start: Long, length: Int): ByteArray {
            asked += start
            if (asked.size == failAt) throw IllegalStateException("cut")
            return data.copyOfRange(start.toInt(), start.toInt() + length)
        }
        override suspend fun picture(url: String) = error("no")
        override suspend fun ask(url: String, key: String, body: String) = error("no")
    }

    private fun file(name: String, size: Int = data.size, hash: String = "A".repeat(40)) = FileStat(kind = FileKind.FILE, id = name, name = name, size = size.toString(), hash = hash)

    @Test
    fun `a download that was cut goes on where it stopped and is checked at the end`() = runBlocking {
        val model = file("face.net", hash = gcidOf(data))
        val web = Web(data, failAt = 2)
        val kit = FaceKit(Path(dir.path), web, PlainMath)
        assertFalse(kit.has(model))
        assertFailsWith<IllegalStateException> { kit.download(model, { "u" }, { true }) {} }
        assertFalse(kit.has(model))
        val progress = mutableListOf<Long>()
        assertTrue(kit.download(model, { "u" }, { true }) { progress += it })
        assertTrue(kit.has(model))
        assertEquals(listOf(0L, 2097152L, 2097152L, 4194304L, 6291456L, 8388608L), web.asked)
        assertEquals(data.size.toLong(), progress.last())
        assertTrue(dir.listFiles()!!.single().readBytes().contentEquals(data))
        assertTrue(kit.download(model, { error("已经有了不该再要地址") }, { true }) {})
    }

    @Test
    fun `a model picked from the phone is installed only when size and hash match`() = runBlocking {
        val kit = FaceKit(Path(File(dir, "kit").path), Web(data), PlainMath)
        val small = Random(2).nextBytes(1_000)
        val files = FaceFiles(file("b", size = 1), file("find.net", size = small.size, hash = gcidOf(small)), file("face.net", hash = gcidOf(data)))
        fun put(name: String, bytes: ByteArray) = File(dir, name).also { it.writeBytes(bytes) }.path
        assertEquals("face.net", kit.install(put("whatever.bin", data), files)?.name)
        assertTrue(kit.has(files.face))
        assertFalse(kit.has(files))
        // 大小一样、内容不一样
        assertNull(kit.install(put("other", Random(3).nextBytes(1_000)), files))
        assertNull(kit.install(put("short", ByteArray(5)), files))
        assertNull(kit.install(File(dir, "none").path, files))
        assertEquals("find.net", kit.install(put("find (1).net", small), files)?.name)
        assertTrue(kit.has(files))
        assertEquals("find.net", kit.install(File(dir, "find (1).net").path, files)?.name)
        assertTrue(File(dir, "kit").listFiles()!!.all { it.name.endsWith(".net") })
    }

    @Test
    fun `model installation uses hash even when both models have the same length`() = runBlocking {
        val first = Random(10).nextBytes(1000)
        val second = Random(11).nextBytes(1000)
        val kit = FaceKit(Path(File(dir, "kit").path), Web(data), PlainMath)
        val models = FaceFiles(file("b", size = 1), file("find.net", 1000, gcidOf(first)), file("face.net", 1000, gcidOf(second)))
        val picked = File(dir, "picked.net").also { it.writeBytes(second) }
        assertEquals("face.net", kit.install(picked.path, models)?.name)
        assertTrue(kit.has(models.face))
        assertFalse(kit.has(models.find))
        picked.writeBytes(Random(12).nextBytes(1000))
        assertNull(kit.install(picked.path, models))
    }

    @Test
    fun `empty range response does not corrupt partial model`() = runBlocking {
        val web = object : ViewerWeb by Web(data) {
            override suspend fun part(url: String, start: Long, length: Int): ByteArray = ByteArray(0)
        }
        val kit = FaceKit(Path(dir.path), web, PlainMath)
        val model = file("face.net", hash = gcidOf(data))
        assertFailsWith<BadNet> { kit.download(model, { "u" }, { true }) {} }
        assertFalse(kit.has(model))
        assertTrue(dir.listFiles().orEmpty().all { it.length() == 0L })
    }

    @Test
    fun `it stops when told to and what does not match is thrown away`() = runBlocking {
        var left = 1
        val kit = FaceKit(Path(dir.path), Web(data), PlainMath)
        val good = file("face.net", hash = gcidOf(data))
        assertFalse(kit.download(good, { "u" }, { left-- > 0 }) {})
        assertEquals(2097152L, dir.listFiles()!!.single().length())
        assertFalse(kit.download(good, { null }, { true }) {})
        val wrong = file("face.net", hash = "B".repeat(40))
        assertFailsWith<BadNet> { kit.download(wrong, { "u" }, { true }) {} }
        assertFalse(kit.has(wrong))
        File(dir, "old.net").writeBytes(ByteArray(3))
        assertTrue(kit.download(good, { "u" }, { true }) {})
        val small = file("find.net", size = 2, hash = "C".repeat(40))
        kit.tidy(FaceFiles(file("b"), small, good))
        assertEquals(listOf("${good.hash.lowercase()}.net"), dir.listFiles()!!.map { it.name })
        assertTrue(kit.has(good) && !kit.has(FaceFiles(file("b"), small, good)))
    }

    @Test
    fun `the newest book and both models are needed`() {
        val all = listOf(file("人脸-20261201-100000.json", size = 1000), file("人脸-20261202-100000.json", size = 1000), file("人脸-x.json"), file("find.net"), file("face.net"), file("other.net"))
        val files = assertNotNull(FaceFiles.of(all))
        assertEquals("人脸-20261202-100000.json", files.book.name)
        assertEquals(listOf("find.net", "face.net"), files.models.map { it.name })
        assertNull(FaceFiles.of(all.filter { it.name != "face.net" }))
        assertNull(FaceFiles.of(all.filter { !it.name.startsWith("人脸-2") }))
        assertNull(FaceFiles.of(all + file("face.net")), "两个同名的不知道该信哪个")
        assertNull(FaceFiles.of(all.map { if (it.name == "face.net") it.copy(size = "900000000") else it }))
    }

    private fun row(id: String, hash: String = id) = CatalogRow(id, "p", "$id.mp4", false, 5, hash, "2026-12-02T00:00:00")

    @Test
    fun `what the phone recognised is listed under that person until the index has it`() {
        val index = PeopleIndex(listOf(Person("a", "甲", "", listOf("a1", "a2"), kinds = setOf(PersonKind.PERSON), latest = "2026-01-01"), Person("b", "乙", "", listOf("b1"))), edits = emptyList(), ops = setOf("face"))
        val shown = index.recognised(listOf(row("n1") to listOf("a", "b"), row("n2") to listOf("a"), row("b1") to listOf("a"), row("n3") to listOf("nobody")))
        assertEquals(listOf("a1", "n1", "n2", "a2"), shown.person("a")!!.videoIds, "封面不换")
        assertEquals(listOf("b1", "n1"), shown.person("b")!!.videoIds, "已经有主的不动")
        assertEquals("2026-12-02T00:00:00", shown.person("a")!!.latest)
        assertEquals(setOf("n1", "n2"), shown.files.keys)
        assertTrue(shown.can(EditKind.FACE) && index.recognised(emptyList()) === index)
    }
}
