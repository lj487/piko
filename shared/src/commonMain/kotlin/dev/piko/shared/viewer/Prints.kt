package dev.piko.shared.viewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 截图的 64 位指纹，写成 16 位十六进制。怎么算和电脑的 `pikpak_hub/alike.py` 一样。 */
object Prints {
    private const val SIDE = 32
    private const val FLAT = 8.0
    private val DCT = Array(9) { k -> DoubleArray(SIDE) { i -> cos(PI * (2 * i + 1) * k / 64) } }

    /** 一个点红绿蓝三个字节。太小、太平（黑屏、纯色）的为空串。 */
    fun of(width: Int, height: Int, rgb: ByteArray): String {
        if (width < SIDE || height < SIDE || rgb.size < width * height * 3) return ""
        val small = shrink(width, height, rgb)
        val mean = small.sumOf { it.sum() } / (SIDE * SIDE)
        if (sqrt(small.sumOf { row -> row.sumOf { (it - mean) * (it - mean) } } / (SIDE * SIDE)) < FLAT) return ""
        val half = Array(9) { k -> DoubleArray(SIDE) { x -> (0 until SIDE).sumOf { y -> DCT[k][y] * small[y][x] } } }
        val low = DoubleArray(64) { n -> half[n / 8 + 1].let { row -> DCT[n % 8 + 1].let { d -> (0 until SIDE).sumOf { row[it] * d[it] } } } }
        val sorted = low.sortedArray()
        val middle = (sorted[31] + sorted[32]) / 2
        var bits = 0UL
        for (value in low) bits = (bits shl 1) or (if (value > middle) 1UL else 0UL)
        return bits.toString(16).padStart(16, '0')
    }

    /** 按格子平均缩成 32×32 的灰度。 */
    private fun shrink(width: Int, height: Int, rgb: ByteArray): Array<DoubleArray> = Array(SIDE) { row ->
        val top = row * height / SIDE
        val bottom = (row + 1) * height / SIDE
        DoubleArray(SIDE) { col ->
            val left = col * width / SIDE
            val right = (col + 1) * width / SIDE
            var sum = 0.0
            for (y in top until bottom) {
                var at = (y * width + left) * 3
                for (x in left until right) {
                    sum += 0.299 * (rgb[at].toInt() and 255) + 0.587 * (rgb[at + 1].toInt() and 255) + 0.114 * (rgb[at + 2].toInt() and 255)
                    at += 3
                }
            }
            sum / ((bottom - top) * (right - left))
        }
    }

    /** 差几位；写得不对的算最远。 */
    fun far(a: String, b: String): Int {
        val x = a.takeIf { it.length == 16 }?.toULongOrNull(16) ?: return 64
        val y = b.takeIf { it.length == 16 }?.toULongOrNull(16) ?: return 64
        return (x xor y).countOneBits()
    }
}

/** 电脑写在 `/_片库/指纹-<时间>.json` 的：每个视频的时长和截图指纹。新下的视频拿来比。 */
class PrintTable(private val seconds: Double, private val near: Int, private val files: Map<String, Pair<Double, String>>) {
    val size: Int get() = files.size

    /** 像是同一个视频的文件 ID。 */
    fun like(length: Double, bits: String): List<String> =
        if (length <= 0 || bits.isEmpty()) emptyList()
        else files.filter { (_, file) -> abs(file.first - length) <= seconds && Prints.far(file.second, bits) <= near }.keys.sorted()

    companion object {
        /** 读不懂、版本不认识为 null。 */
        fun parse(text: String): PrintTable? {
            val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
            fun number(key: String) = (root[key] as? JsonPrimitive)?.content?.toDoubleOrNull()
            if (number("version") != 1.0) return null
            val files = (root["files"] as? JsonObject ?: return null).mapNotNull { (id, value) ->
                val pair = value as? JsonArray ?: return@mapNotNull null
                val length = (pair.getOrNull(0) as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val bits = (pair.getOrNull(1) as? JsonPrimitive)?.content?.takeIf { it.length == 16 } ?: return@mapNotNull null
                id to (length to bits)
            }.toMap()
            return PrintTable(number("seconds")?.coerceIn(0.0, 5.0) ?: 1.0, number("near")?.toInt()?.coerceIn(0, 12) ?: 4, files)
        }
    }
}
