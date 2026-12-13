package dev.piko.shared.viewer.faces

import kotlinx.io.Source
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.exp
import kotlin.math.max

/** 矩阵乘：c(m×n) = a(m×k) · b(k×n)，都按行存，各用前面那么多个数。 */
interface FaceMath {
    fun multiply(a: FloatArray, b: FloatArray, c: FloatArray, m: Int, k: Int, n: Int)
}

/** 没有系统的矩阵库时用，慢。 */
object PlainMath : FaceMath {
    override fun multiply(a: FloatArray, b: FloatArray, c: FloatArray, m: Int, k: Int, n: Int) {
        c.fill(0f, 0, m * n)
        for (i in 0 until m) {
            val to = i * n
            for (p in 0 until k) {
                val x = a[i * k + p]
                if (x == 0f) continue
                val from = p * n
                for (j in 0 until n) c[to + j] += x * b[from + j]
            }
        }
    }
}

/** 一层数：c 张 h×w 的格子。 */
class Grid(val c: Int, val h: Int, val w: Int, val data: FloatArray) {
    init {
        require(data.size == c * h * w)
    }
}

class BadNet(message: String) : Exception(message)

/**
 * 认脸用的两个小网络。文件由电脑的 `tools/phone_faces.py` 写：`PIKONET1`、头的长度（4 字节，小端）、头（JSON，补空格到 4 的倍数）、
 * 半精度的权重。只有这两个网络用到的十种运算。
 *
 * 权重一直按半精度放着（130 MB），用到哪层才展开哪层。一次给几张脸时每层只展开一回。
 */
class Net private constructor(
    /** 输入的 c、h、w。 */
    val input: List<Int>,
    private val ops: List<Op>,
    private val outputs: Map<String, Int>,
    tensors: Int,
    private val weights: ShortArray,
) {
    private class Op(
        val kind: String, val from: Int, val from2: Int, val to: Int,
        val w: Int, val b: Int, val ci: Int, val co: Int, val k: Int, val s: Int, val p: Int, val g: Int,
    )

    /** 每层数最后一次被谁用到：用完就扔，省内存。 */
    private val lastUse = IntArray(tensors) { -1 }
    private var scratch = FloatArray(0)
    private var kernel = FloatArray(0)

    init {
        ops.forEachIndexed { n, op ->
            lastUse[op.from] = n
            if (op.from2 >= 0) lastUse[op.from2] = n
        }
        outputs.values.forEach { lastUse[it] = Int.MAX_VALUE }
    }

    fun run(inputs: List<FloatArray>, math: FaceMath): List<Map<String, Grid>> {
        val (c, h, w) = input
        val layers = List(inputs.size) { arrayOfNulls<Grid>(lastUse.size) }
        inputs.forEachIndexed { n, data -> layers[n][0] = Grid(c, h, w, data) }
        ops.forEachIndexed { n, op ->
            val apply = prepare(op, math)
            for (layer in layers) {
                layer[op.to] = apply(layer[op.from] ?: throw BadNet("order"), if (op.from2 >= 0) layer[op.from2] else null)
                for (used in listOf(op.from, op.from2)) if (used >= 0 && lastUse[used] == n) layer[used] = null
            }
        }
        scratch = FloatArray(0)
        kernel = FloatArray(0)
        return layers.map { layer -> outputs.mapValues { layer[it.value] ?: throw BadNet("output") } }
    }

    private fun prepare(op: Op, math: FaceMath): (Grid, Grid?) -> Grid = when (op.kind) {
        "conv" -> {
            val count = op.co * op.ci / op.g * op.k * op.k
            if (kernel.size < count) kernel = FloatArray(count)
            unpack(op.w, count, kernel)
            val bias = if (op.b >= 0) FloatArray(op.co).also { unpack(op.b, op.co, it) } else null
            val apply: (Grid, Grid?) -> Grid = { x, _ -> if (op.g == 1) conv(op, x, kernel, bias, math) else depthwise(op, x, kernel, bias) }
            apply
        }
        "norm" -> {
            val scale = FloatArray(op.co).also { unpack(op.w, op.co, it) }
            val shift = FloatArray(op.co).also { unpack(op.b, op.co, it) }
            channels { v, c -> v * scale[c] + shift[c] }
        }
        "prelu" -> {
            val slope = FloatArray(op.co).also { unpack(op.w, op.co, it) }
            channels { v, c -> if (v < 0f) v * slope[c] else v }
        }
        "relu" -> channels { v, _ -> if (v < 0f) 0f else v }
        "sigmoid" -> channels { v, _ -> 1f / (1f + exp(-v)) }
        "add" -> { x, y -> add(x, y ?: throw BadNet("add")) }
        "half" -> { x, _ -> half(x) }
        "double" -> { x, _ -> double(x) }
        "full" -> { x, _ -> full(op, x) }
        else -> throw BadNet("op ${op.kind}")
    }

    private inline fun channels(crossinline f: (Float, Int) -> Float): (Grid, Grid?) -> Grid = { x, _ ->
        val size = x.h * x.w
        val out = FloatArray(x.data.size)
        for (c in 0 until x.c) for (i in c * size until (c + 1) * size) out[i] = f(x.data[i], c)
        Grid(x.c, x.h, x.w, out)
    }

    private fun add(x: Grid, y: Grid): Grid {
        if (x.data.size != y.data.size) throw BadNet("add")
        val out = FloatArray(x.data.size)
        for (i in out.indices) out[i] = x.data[i] + y.data[i]
        return Grid(x.c, x.h, x.w, out)
    }

    private fun half(x: Grid): Grid {
        val h = x.h / 2
        val w = x.w / 2
        val out = FloatArray(x.c * h * w)
        for (c in 0 until x.c) for (i in 0 until h) {
            val a = (c * x.h + i * 2) * x.w
            val b = a + x.w
            for (j in 0 until w) out[(c * h + i) * w + j] = max(max(x.data[a + j * 2], x.data[a + j * 2 + 1]), max(x.data[b + j * 2], x.data[b + j * 2 + 1]))
        }
        return Grid(x.c, h, w, out)
    }

    private fun double(x: Grid): Grid {
        val h = x.h * 2
        val w = x.w * 2
        val out = FloatArray(x.c * h * w)
        for (c in 0 until x.c) for (i in 0 until h) {
            val from = (c * x.h + i / 2) * x.w
            for (j in 0 until w) out[(c * h + i) * w + j] = x.data[from + j / 2]
        }
        return Grid(x.c, h, w, out)
    }

    /** 全连接：权重很大，一行一行展开。 */
    private fun full(op: Op, x: Grid): Grid {
        if (x.data.size != op.ci) throw BadNet("full")
        val row = FloatArray(op.ci)
        val bias = FloatArray(op.co).also { unpack(op.b, op.co, it) }
        val out = FloatArray(op.co) { o ->
            unpack(op.w + o * op.ci, op.ci, row)
            var sum = bias[o]
            for (i in row.indices) sum += row[i] * x.data[i]
            sum
        }
        return Grid(op.co, 1, 1, out)
    }

    private fun conv(op: Op, x: Grid, kernel: FloatArray, bias: FloatArray?, math: FaceMath): Grid {
        if (x.c != op.ci) throw BadNet("conv")
        val h = (x.h + 2 * op.p - op.k) / op.s + 1
        val w = (x.w + 2 * op.p - op.k) / op.s + 1
        val rows = op.ci * op.k * op.k
        val columns = if (op.k == 1 && op.s == 1 && op.p == 0) {
            x.data
        } else {
            if (scratch.size < rows * h * w) scratch = FloatArray(rows * h * w)
            spread(op, x, h, w, scratch)
            scratch
        }
        val out = FloatArray(op.co * h * w)
        math.multiply(kernel, columns, out, op.co, rows, h * w)
        if (bias != null) for (c in 0 until op.co) {
            val b = bias[c]
            for (i in c * h * w until (c + 1) * h * w) out[i] += b
        }
        return Grid(op.co, h, w, out)
    }

    /** 把每个位置要乘的数摊成一行一行的，边上补零。 */
    private fun spread(op: Op, x: Grid, h: Int, w: Int, out: FloatArray) {
        var to = 0
        for (c in 0 until x.c) for (i in 0 until op.k) for (j in 0 until op.k) {
            val shift = j - op.p
            // 这些 x 落在画面里：0 <= x*s+shift < x.w
            val first = if (shift >= 0) 0 else (-shift + op.s - 1) / op.s
            val end = if (x.w - shift <= 0) 0 else minOf(w, (x.w - shift + op.s - 1) / op.s)
            for (y in 0 until h) {
                val row = y * op.s + i - op.p
                if (row < 0 || row >= x.h || first >= end) {
                    out.fill(0f, to, to + w)
                } else {
                    val from = (c * x.h + row) * x.w + shift
                    if (first > 0) out.fill(0f, to, to + first)
                    if (op.s == 1) {
                        x.data.copyInto(out, to + first, from + first, from + end)
                    } else {
                        for (n in first until end) out[to + n] = x.data[from + n * op.s]
                    }
                    if (end < w) out.fill(0f, to + end, to + w)
                }
                to += w
            }
        }
    }

    /** 一层只管一层的卷积。 */
    private fun depthwise(op: Op, x: Grid, kernel: FloatArray, bias: FloatArray?): Grid {
        if (x.c != op.ci || op.g != op.ci || op.co != op.ci) throw BadNet("depthwise")
        val h = (x.h + 2 * op.p - op.k) / op.s + 1
        val w = (x.w + 2 * op.p - op.k) / op.s + 1
        val out = FloatArray(op.co * h * w)
        for (c in 0 until op.co) {
            if (bias != null) out.fill(bias[c], c * h * w, (c + 1) * h * w)
            for (i in 0 until op.k) for (j in 0 until op.k) {
                val v = kernel[(c * op.k + i) * op.k + j]
                val shift = j - op.p
                val first = if (shift >= 0) 0 else (-shift + op.s - 1) / op.s
                val end = if (x.w - shift <= 0) 0 else minOf(w, (x.w - shift + op.s - 1) / op.s)
                for (y in 0 until h) {
                    val row = y * op.s + i - op.p
                    if (row < 0 || row >= x.h) continue
                    val from = (c * x.h + row) * x.w + shift
                    val to = (c * h + y) * w
                    for (n in first until end) out[to + n] += v * x.data[from + n * op.s]
                }
            }
        }
        return Grid(op.co, h, w, out)
    }

    private fun unpack(at: Int, count: Int, out: FloatArray) {
        if (at < 0 || at + count > weights.size) throw BadNet("weights")
        for (i in 0 until count) out[i] = halfToFloat(weights[at + i].toInt())
    }

    companion object {
        private const val MAGIC = "PIKONET1"
        private const val MAX_HEADER = 1_000_000
        private const val CHUNK = 1 shl 20

        /** [size] 是整个文件多大。 */
        fun read(source: Source, size: Long): Net {
            if (source.readByteArray(MAGIC.length).decodeToString() != MAGIC) throw BadNet("magic")
            val length = source.readByteArray(4).let { b -> (b[0].toInt() and 255) or (b[1].toInt() and 255 shl 8) or (b[2].toInt() and 255 shl 16) or (b[3].toInt() and 255 shl 24) }
            if (length !in 1..MAX_HEADER) throw BadNet("header")
            val header = runCatching { Json.parseToJsonElement(source.readByteArray(length).decodeToString()) }.getOrNull() as? JsonObject ?: throw BadNet("header")
            val left = size - MAGIC.length - 4 - length
            if (left < 0 || left % 2 != 0L || left / 2 > Int.MAX_VALUE) throw BadNet("size")
            val weights = ShortArray((left / 2).toInt())
            var at = 0
            while (at < weights.size) {
                val bytes = source.readByteArray(minOf(CHUNK, (weights.size - at) * 2))
                for (i in 0 until bytes.size / 2) weights[at + i] = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
                at += bytes.size / 2
            }
            return build(header, weights)
        }

        internal fun build(header: JsonObject, weights: ShortArray): Net {
            fun JsonObject.int(key: String, other: Int? = null): Int = (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: other ?: throw BadNet(key)
            val tensors = header.int("tensors")
            val input = (header["input"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content?.toIntOrNull() ?: throw BadNet("input") }.orEmpty()
            if (input.size != 3 || input.any { it !in 1..4096 } || tensors !in 1..10_000) throw BadNet("input")
            val ops = (header["ops"] as? JsonArray)?.map { element ->
                val o = element as? JsonObject ?: throw BadNet("ops")
                val kind = (o["op"] as? JsonPrimitive)?.content.orEmpty()
                val simple = kind == "norm" || kind == "prelu"
                Op(
                    kind, o.int("in"), o.int("in2", -1), o.int("out"),
                    w = if (simple) o.int("m") else o.int("w", 0), b = if (kind == "norm") o.int("a") else o.int("b", -1),
                    ci = o.int("ci", 0), co = if (simple) o.int("c") else o.int("co", 0),
                    k = o.int("k", 1), s = o.int("s", 1), p = o.int("p", 0), g = o.int("g", 1),
                ).also { op ->
                    if (listOf(op.from, op.to).any { it !in 0 until tensors } || op.from2 >= tensors || op.k !in 1..7 || op.s !in 1..2 || op.p !in 0..3 || op.g < 1 || op.ci !in 0..1_000_000 || op.co !in 0..4096) throw BadNet("op")
                }
            } ?: throw BadNet("ops")
            val outputs = (header["outputs"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { n -> n in 0 until tensors } ?: throw BadNet("outputs") } ?: throw BadNet("outputs")
            return Net(input, ops, outputs, tensors, weights)
        }
    }
}

/** 半精度换成单精度。 */
internal fun halfToFloat(bits: Int): Float {
    val sign = bits and 0x8000 shl 16
    val exponent = bits ushr 10 and 0x1f
    val fraction = bits and 0x3ff
    return when {
        exponent == 0 -> {
            val small = fraction * 5.9604645e-8f         // 2 的 -24 次方
            if (sign != 0) -small else small
        }
        exponent == 31 -> Float.fromBits(sign or 0x7f800000 or (fraction shl 13))
        else -> Float.fromBits(sign or (exponent + 112 shl 23) or (fraction shl 13))
    }
}
