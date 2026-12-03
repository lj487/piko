package dev.piko.shared.viewer.faces

import kotlinx.io.Buffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 单精度换成半精度，只给测试造权重用；数都在 ±1 左右。 */
internal fun floatToHalf(value: Float): Short {
    val bits = value.toRawBits()
    val sign = bits ushr 16 and 0x8000
    val exponent = (bits ushr 23 and 0xff) - 112
    if (exponent <= 0) return sign.toShort()
    return (sign or (exponent shl 10) or (bits ushr 13 and 0x3ff)).toShort()
}

class NetTest {
    private val random = Random(7)

    private fun close(a: FloatArray, b: FloatArray, within: Float = 1e-4f) {
        assertEquals(a.size, b.size)
        for (i in a.indices) assertTrue(abs(a[i] - b[i]) <= within, "$i: ${a[i]} ${b[i]}")
    }

    private fun values(n: Int) = FloatArray(n) { halfToFloat(floatToHalf(random.nextFloat() * 2 - 1).toInt()) }

    private fun net(header: String, weights: FloatArray) = Net.build(Json.parseToJsonElement(header).jsonObject, ShortArray(weights.size) { floatToHalf(weights[it]) })

    private fun run(net: Net, x: FloatArray) = net.run(listOf(x), PlainMath).single().getValue("y")

    /** 一个一个数算的卷积，拿来对。 */
    private fun slow(x: FloatArray, c: Int, h: Int, w: Int, weights: FloatArray, bias: FloatArray, co: Int, k: Int, s: Int, p: Int, g: Int): FloatArray {
        val oh = (h + 2 * p - k) / s + 1
        val ow = (w + 2 * p - k) / s + 1
        val per = c / g
        return FloatArray(co * oh * ow) { n ->
            val o = n / (oh * ow)
            val y = n / ow % oh
            val z = n % ow
            var sum = bias[o]
            for (q in 0 until per) {
                val channel = if (g == 1) q else o
                for (i in 0 until k) for (j in 0 until k) {
                    val r = y * s + i - p
                    val t = z * s + j - p
                    if (r in 0 until h && t in 0 until w) sum += weights[((o * per + q) * k + i) * k + j] * x[(channel * h + r) * w + t]
                }
            }
            sum
        }
    }

    @Test
    fun `every kind of convolution gives what the slow way gives`() {
        for ((k, s, p, g) in listOf(listOf(3, 1, 1, 1), listOf(3, 2, 1, 1), listOf(1, 1, 0, 1), listOf(1, 2, 0, 1), listOf(3, 1, 1, 4), listOf(3, 2, 1, 4), listOf(5, 1, 2, 1))) {
            for ((h, w) in listOf(7 to 9, 8 to 8, 3 to 5)) {
                val co = if (g == 1) 6 else 4
                val weights = values(co * 4 / g * k * k)
                val bias = values(co)
                val x = values(4 * h * w)
                val header = """{"input":[4,$h,$w],"tensors":2,"ops":[{"op":"conv","in":0,"out":1,"w":0,"b":${weights.size},"ci":4,"co":$co,"k":$k,"s":$s,"p":$p,"g":$g}],"outputs":{"y":1}}"""
                val y = run(net(header, weights + bias), x)
                close(slow(x, 4, h, w, weights, bias, co, k, s, p, g), y.data)
                assertEquals((h + 2 * p - k) / s + 1, y.h)
            }
        }
    }

    @Test
    fun `the other layers do what they say`() {
        val x = values(2 * 4 * 6)
        fun one(op: String, weights: FloatArray = FloatArray(0)) = run(net("""{"input":[2,4,6],"tensors":2,"ops":[$op],"outputs":{"y":1}}""", weights), x)
        val two = floatArrayOf(0.5f, -2f, 0.25f, 1f)
        close(FloatArray(48) { x[it] * two[it / 24] + two[2 + it / 24] }, one("""{"op":"norm","in":0,"out":1,"c":2,"m":0,"a":2}""", two).data)
        close(FloatArray(48) { if (x[it] < 0) x[it] * two[it / 24] else x[it] }, one("""{"op":"prelu","in":0,"out":1,"c":2,"m":0}""", two).data)
        close(FloatArray(48) { max(0f, x[it]) }, one("""{"op":"relu","in":0,"out":1}""").data)
        close(FloatArray(48) { x[it] + x[it] }, one("""{"op":"add","in":0,"in2":0,"out":1}""").data)
        val half = one("""{"op":"half","in":0,"out":1}""")
        assertEquals(listOf(2, 2, 3), listOf(half.c, half.h, half.w))
        assertEquals(maxOf(x[0], x[1], x[6], x[7]), half.data[0])
        val double = one("""{"op":"double","in":0,"out":1}""")
        assertEquals(listOf(2, 8, 12), listOf(double.c, double.h, double.w))
        assertTrue(double.data[0] == x[0] && double.data[1] == x[0] && double.data[12] == x[0] && double.data[2] == x[1])
        assertTrue(one("""{"op":"sigmoid","in":0,"out":1}""").data.all { it in 0f..1f })
        val full = values(3 * 48 + 3)
        val y = one("""{"op":"full","in":0,"out":1,"w":0,"b":144,"co":3,"ci":48}""", full)
        close(FloatArray(3) { o -> full[144 + o] + (0 until 48).sumOf { (full[o * 48 + it] * x[it]).toDouble() }.toFloat() }, y.data, 1e-3f)
    }

    @Test
    fun `several inputs at once give the same as one by one`() {
        val weights = values(6 * 4 * 9 + 6)
        val header = """{"input":[4,5,5],"tensors":4,"ops":[{"op":"conv","in":0,"out":1,"w":0,"b":216,"ci":4,"co":6,"k":3,"s":1,"p":1,"g":1},{"op":"relu","in":1,"out":2},{"op":"add","in":1,"in2":2,"out":3}],"outputs":{"y":3}}"""
        val net = net(header, weights)
        val many = List(3) { values(100) }
        net.run(many, PlainMath).forEachIndexed { n, out -> close(run(net, many[n]).data, out.getValue("y").data, 0f) }
    }

    @Test
    fun `a file is read and a broken one is refused`() {
        val header = """{"input":[1,2,2],"tensors":2,"ops":[{"op":"norm","in":0,"out":1,"c":1,"m":0,"a":1}],"outputs":{"y":1}}"""
        val text = header.padEnd((header.length + 3) / 4 * 4).encodeToByteArray()
        fun file(magic: String = "PIKONET1", length: Int = text.size, weights: ByteArray = byteArrayOf(0, 0x40, 0, 0x3c)) = Buffer().apply {
            write(magic.encodeToByteArray())
            write(byteArrayOf(length.toByte(), (length shr 8).toByte(), (length shr 16).toByte(), (length shr 24).toByte()))
            write(text)
            write(weights)
        }
        val good = file()
        assertTrue(floatArrayOf(3f, 5f, -1f, 1f).contentEquals(run(Net.read(good, good.size), floatArrayOf(1f, 2f, -1f, 0f)).data))
        for (bad in listOf(file(magic = "PIKONET2"), file(length = 0), file(length = -1), file(length = 4), file(weights = byteArrayOf(0)))) {
            assertFailsWith<BadNet> { Net.read(bad, bad.size) }
        }
        assertFailsWith<BadNet> { run(net("""{"input":[1,2,2],"tensors":2,"ops":[{"op":"norm","in":0,"out":1,"c":1,"m":0,"a":1}],"outputs":{"y":1}}""", floatArrayOf(1f)), FloatArray(4)) }
        assertFailsWith<BadNet> { net("""{"input":[1,2,2],"tensors":2,"ops":[{"op":"relu","in":0,"out":9}],"outputs":{"y":1}}""", FloatArray(0)) }
        assertFailsWith<BadNet> { run(net("""{"input":[1,2,2],"tensors":2,"ops":[{"op":"magic","in":0,"out":1}],"outputs":{"y":1}}""", FloatArray(0)), FloatArray(4)) }
    }

    @Test
    fun `half precision numbers are read`() {
        for ((bits, value) in listOf(0x0000 to 0f, 0x3c00 to 1f, 0xc000 to -2f, 0x3555 to 0.33325195f, 0x7bff to 65504f, 0x0001 to 5.9604645e-8f, 0x0400 to 6.1035156e-5f)) {
            assertEquals(value, halfToFloat(bits))
        }
        assertTrue(halfToFloat(0x7c00).isInfinite() && halfToFloat(0x7e00).isNaN())
    }

    @Test
    fun `multiplying uses only the part it was told to`() {
        val c = FloatArray(6) { 9f }
        PlainMath.multiply(floatArrayOf(1f, 2f, 3f, 4f, 99f), floatArrayOf(1f, 0f, 0f, 1f, 99f), c, 2, 2, 2)
        assertTrue(floatArrayOf(1f, 2f, 3f, 4f, 9f, 9f).contentEquals(c))
    }
}

class FaceBookTest {
    private fun emb(at: Int, other: Float = 0f): String {
        val half = ByteArray(1024)
        fun put(i: Int, v: Float) = floatToHalf(v).toInt().let { half[i * 2] = it.toByte(); half[i * 2 + 1] = (it shr 8).toByte() }
        put(at, 1f)
        if (other != 0f) put(at + 1, other)
        return Base64.encode(half)
    }

    private fun text(sure: Double = 0.62, maybe: Double = 0.54, gap: Double = 0.06, since: String = "2026-12-01", version: Int = 1) =
        """{"version":$version,"since":"$since","sure":$sure,"maybe":$maybe,"gap":$gap,"people":[{"id":"a","name":"甲","emb":"${emb(0)}"},{"id":"b","name":"乙","emb":"${emb(10)}"},{"id":"c","name":"坏","emb":"AAAA"},{"id":"","name":"x","emb":"${emb(3)}"}]}"""

    private fun vector(vararg at: Pair<Int, Float>) = FaceSteps.unit(FloatArray(512).also { v -> at.forEach { (i, x) -> v[i] = x } })

    @Test
    fun `the book is read and what is broken in it is left out`() {
        val book = assertNotNull(FaceBook.parse(text()))
        assertEquals(listOf("a", "b"), book.people.map { it.id })
        assertEquals("2026-12-01", book.since)
        for (bad in listOf("", "{}", text(version = 2), text(since = "soon"), text(maybe = 0.2), text(sure = 0.5), text(gap = 0.0))) assertNull(FaceBook.parse(bad))
    }

    @Test
    fun `a face is somebody only when it is close and clear`() {
        val book = FaceBook.parse(text())!!
        assertEquals("a", book.recognise(vector(0 to 1f, 20 to 1f))?.first?.id)
        assertNull(book.recognise(vector(0 to 0.5f, 20 to 1f)), "不够像")
        assertNull(book.recognise(vector(0 to 1f, 10 to 0.97f)), "分不开")
        assertNull(book.recognise(vector(30 to 1f)))
    }

    @Test
    fun `one sure face or two good ones decide`() {
        val book = FaceBook.parse(text())!!
        val (a, b) = book.people
        assertEquals(listOf("a"), book.decide(listOf(a to 0.63)).map { it.id })
        assertEquals(emptyList(), book.decide(listOf(a to 0.6)))
        assertEquals(listOf("a"), book.decide(listOf(a to 0.55, a to 0.56, b to 0.6)).map { it.id })
        assertEquals(setOf("a", "b"), book.decide(listOf(a to 0.7, b to 0.8)).mapTo(mutableSetOf()) { it.id })
    }

    @Test
    fun `a face on the standard place needs no turning`() {
        val points = doubleArrayOf(38.2946, 51.6963, 73.5318, 51.5014, 56.0252, 71.7366, 41.5493, 92.3655, 70.7299, 92.2041)
        val same = assertNotNull(FaceSteps.similarity(points))
        listOf(1.0, 0.0, 0.0, 0.0).forEachIndexed { n, v -> assertTrue(abs(same[n] - v) < 1e-9) }
        val moved = assertNotNull(FaceSteps.similarity(DoubleArray(10) { points[it] * 2 + if (it % 2 == 0) 30 else 50 }))
        listOf(0.5, 0.0, -15.0, -25.0).forEachIndexed { n, v -> assertTrue(abs(moved[n] - v) < 1e-9, "$n ${moved[n]}") }
        assertNull(FaceSteps.similarity(DoubleArray(10) { 5.0 }))
        val image = Pixels(300, 300, ByteArray(270_000) { (it / 900).coerceAtMost(255).toByte() })
        val crop = assertNotNull(FaceSteps.align(image, DoubleArray(10) { points[it] * 2 + if (it % 2 == 0) 30 else 50 }))
        assertEquals(3 * 112 * 112, crop.size)
        assertTrue(crop[0] < crop[111 * 112] && abs(crop[0] - crop[111]) < 1e-6, "上下亮度不同，左右一样")
        assertTrue(SeenFace(0.9, 0.0, 0.0, 50.0, 60.0, points).front > 0.9)
    }

    @Test
    fun `a flat picture stays flat when it is made smaller and edges stay in place`() {
        val flat = Pixels(90, 60, ByteArray(90 * 60 * 3) { 200.toByte() }).resized(31, 20)
        assertTrue(flat.width == 31 && flat.height == 20 && flat.rgb.all { it == 200.toByte() })
        val half = Pixels(100, 10, ByteArray(3000) { if (it % 300 < 150) 0 else 255.toByte() }).resized(50, 5)
        assertTrue((0 until 20).all { (half.rgb[it * 3].toInt() and 255) < 8 } && (30 until 50).all { (half.rgb[it * 3].toInt() and 255) > 247 })
        val same = Pixels(4, 4, ByteArray(48))
        assertTrue(same.resized(4, 4) === same)
    }

    @Test
    fun `pictures are only ever made smaller to fit`() {
        assertEquals(Triple(640, 360, 1.0 / 3), FaceSteps.fit(1920, 1080))
        assertEquals(Triple(320, 200, 1.0), FaceSteps.fit(320, 200))
        assertEquals(Triple(360, 640, 1.0 / 3), FaceSteps.fit(1080, 1920))
    }
}
