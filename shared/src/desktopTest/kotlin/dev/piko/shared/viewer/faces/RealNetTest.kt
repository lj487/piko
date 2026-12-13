package dev.piko.shared.viewer.faces

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.PixelBox
import kotlinx.coroutines.runBlocking

/**
 * 真的模型和电脑上原来的答案逐个数对。模型和答案不在仓库里：先在电脑上跑 `tools/phone_faces.py models` 和 `check`，
 * 再用环境变量 PIKO_FACE_DIR 指到放 phone、phone-test 的文件夹；没设就不跑。
 */
class RealNetTest {
    private val root = System.getenv("PIKO_FACE_DIR")?.let(::File)

    private fun floats(file: File) = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }

    private fun net(name: String): Net = Path(File(root, "phone/$name.net").path).let { path ->
        SystemFileSystem.source(path).buffered().use { Net.read(it, SystemFileSystem.metadataOrNull(path)!!.size) }
    }

    private fun alike(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var x = 0.0
        var y = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            x += a[i].toDouble() * a[i]
            y += b[i].toDouble() * b[i]
        }
        return dot / sqrt(x * y)
    }

    @Test
    fun `the real nets give what the computer gives`() {
        val tests = File(root ?: return, "phone-test")
        val find = net("find")
        for (k in 0..1) {
            val out = find.run(listOf(floats(File(tests, "find-$k.in"))), PlainMath).single()
            for ((name, grid) in out) {
                val want = floats(File(tests, "find-$k.$name"))
                assertTrue(want.indices.all { abs(want[it] - grid.data[it]) < 0.05f }, "$name ${want.indices.maxOf { abs(want[it] - grid.data[it]) }}")
            }
        }
        val face = net("face")
        val inputs = (0..1).map { floats(File(tests, "face-$it.in")) }
        face.run(inputs, PlainMath).forEachIndexed { k, out ->
            val same = alike(out.getValue("face").data, floats(File(tests, "face-$k.out")))
            println("face $k $same")
            assertTrue(same > 0.9999, "$same")
        }
        // 整套：原图的点阵 → 找脸 → 摆正 → 特征
        for (k in 0..1) {
            val info = Json.parseToJsonElement(File(tests, "whole-$k.json").readText()).jsonObject
            val (w, h) = info.getValue("size").jsonArray.map { it.jsonPrimitive.content.toInt() }
            val rgb = File(tests, "whole-$k.rgb").readBytes()
            val reader = FaceReader(find, face, PlainMath)
            val read = reader.read(Pixels(w, h, rgb), smallest = 24.0, front = 0.0)
            val want = info.getValue("faces").jsonArray.map { it.jsonObject }
            assertTrue(read.size == want.size, "${read.size} ${want.size}")
            val vectors = want.map { f -> Base64.decode(f.getValue("emb").jsonPrimitive.content).let { b -> FloatArray(512) { halfToFloat((b[it * 2].toInt() and 255) or (b[it * 2 + 1].toInt() and 255 shl 8)) } } }
            for (r in read) {
                val same = vectors.maxOf { alike(it, r.vector) }
                println("whole $k $same ${r.face.front} ${want.map { it.getValue("front").jsonPrimitive.double }}")
                assertTrue(same > 0.995, "$same")
            }
        }
    }

    @Test
    fun `a film with a known face is recognised and others are not`() {
        val tests = File(root ?: return, "phone-test")
        val reader = FaceReader(net("find"), net("face"), PlainMath)
        val (w, h) = Json.parseToJsonElement(File(tests, "whole-0.json").readText()).jsonObject.getValue("size").jsonArray.map { it.jsonPrimitive.content.toInt() }
        val bytes = File(tests, "whole-0.rgb").readBytes()
        val mine = reader.read(Pixels(w, h, bytes), smallest = 24.0, front = 0.0).first().vector
        class Still : Picture {
            override val width = w
            override val height = h
            override val light = 100.0
            override val faces = emptyList<FaceBox>()
            override fun rgb() = bytes
            override fun jpeg(box: PixelBox, maxWidth: Int) = null
            override fun close() = Unit
        }
        var asked = 0
        val tools = object : PictureTools {
            override val onWifi = true
            override suspend fun frame(url: String, fraction: Double): Picture? = if (++asked == 1) null else Still()
            override fun open(bytes: ByteArray) = null
        }
        fun book(vector: FloatArray) = FaceBook("2026-12-01", 0.62, 0.54, 0.06, listOf(KnownFace("a", "甲", vector), KnownFace("b", "乙", FloatArray(512).also { it[0] = 1f })))
        assertEquals(listOf("a"), runBlocking { tools.peopleIn("u", reader, book(mine)) }?.map { it.id })
        assertEquals(4, asked, "看过三张就够了")
        assertEquals(emptyList(), runBlocking { tools.peopleIn("u", reader, book(FloatArray(512).also { it[1] = 1f })) })
        assertEquals(null, runBlocking { tools.peopleIn("u", reader, book(mine)) { false } })
    }
}
