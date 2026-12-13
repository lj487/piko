package dev.piko.shared.viewer.faces

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 一张图的点：每个点三个字节，红绿蓝，一行接一行。 */
class Pixels(val width: Int, val height: Int, val rgb: ByteArray) {
    init {
        require(rgb.size == width * height * 3)
    }

    /** 缩成 [w]×[h]。和电脑上（Pillow 的双三次）一样的算法：缩法不同，找到的眼睛鼻子会差一点，特征就差一点。 */
    fun resized(w: Int, h: Int): Pixels {
        if (w == width && h == height) return this
        val across = weights(width, w)
        val middle = ByteArray(w * height * 3)
        for (y in 0 until height) for (x in 0 until w) {
            val (start, taps) = across[x]
            for (n in 0 until 3) {
                var sum = 0.0
                for (i in taps.indices) sum += taps[i] * (rgb[(y * width + start + i) * 3 + n].toInt() and 255)
                middle[(y * w + x) * 3 + n] = byte(sum)
            }
        }
        val down = weights(height, h)
        val out = ByteArray(w * h * 3)
        for (y in 0 until h) {
            val (start, taps) = down[y]
            for (x in 0 until w * 3) {
                var sum = 0.0
                for (i in taps.indices) sum += taps[i] * (middle[(start + i) * w * 3 + x].toInt() and 255)
                out[y * w * 3 + x] = byte(sum)
            }
        }
        return Pixels(w, h, out)
    }

    private fun byte(value: Double): Byte = floor(value + 0.5).toInt().coerceIn(0, 255).toByte()

    private fun weights(from: Int, to: Int): List<Pair<Int, DoubleArray>> {
        val scale = from.toDouble() / to
        val wide = max(scale, 1.0)
        val reach = 2 * wide
        return List(to) { at ->
            val center = (at + 0.5) * scale
            val first = max(0, (center - reach + 0.5).toInt())
            val end = min(from, (center + reach + 0.5).toInt())
            val taps = DoubleArray(end - first) { cubic((it + first - center + 0.5) / wide) }
            val sum = taps.sum()
            first to DoubleArray(taps.size) { taps[it] / sum }
        }
    }

    private fun cubic(value: Double): Double {
        val x = abs(value)
        return when {
            x < 1 -> (1.5 * x - 2.5) * x * x + 1
            x < 2 -> (((x - 5) * x + 8) * x - 4) * -0.5
            else -> 0.0
        }
    }
}

/** 找到的一张脸，坐标是原图里的像素。[points] 是左眼、右眼、鼻尖、左嘴角、右嘴角（画面里的左右）的 x、y。 */
class SeenFace(val score: Double, val left: Double, val top: Double, val right: Double, val bottom: Double, val points: DoubleArray) {
    val pixels: Double get() = min(right - left, bottom - top)

    /** 正脸程度 0 到 1：鼻尖在两眼中间、两眼水平时接近 1。 */
    val front: Double
        get() {
            val dx = points[2] - points[0]
            val dy = points[3] - points[1]
            val width = hypot(dx, dy)
            if (width < 1e-3) return 0.0
            val along = ((points[4] - points[0]) * dx + (points[5] - points[1]) * dy) / (width * width)
            return max(0.0, 1 - abs(along - 0.5) * 2) * max(0.0, abs(dx) / width)
        }
}

/** 照电脑的 `pikpak_hub/face_worker.py`：YuNet 找脸，五点摆正成 112×112，AuraFace 算特征。 */
object FaceSteps {
    const val INPUT = 640
    const val FACE = 112
    private const val SCORE = 0.6
    private const val OVERLAP = 0.3
    private val STRIDES = intArrayOf(8, 16, 32)
    private val TEMPLATE = doubleArrayOf(38.2946, 51.6963, 73.5318, 51.5014, 56.0252, 71.7366, 41.5493, 92.3655, 70.7299, 92.2041)

    /** 缩到 640 以内要多大：宽、高、缩放比例。不放大。 */
    fun fit(width: Int, height: Int): Triple<Int, Int, Double> {
        val scale = min(min(INPUT.toDouble() / width, INPUT.toDouble() / height), 1.0)
        return Triple(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()), scale)
    }

    /** [small] 放在左上角，右下补黑；蓝绿红三层。 */
    fun canvas(small: Pixels): FloatArray {
        val out = FloatArray(3 * INPUT * INPUT)
        for (y in 0 until small.height) for (x in 0 until small.width) {
            val at = (y * small.width + x) * 3
            val to = y * INPUT + x
            out[to] = (small.rgb[at + 2].toInt() and 255).toFloat()
            out[INPUT * INPUT + to] = (small.rgb[at + 1].toInt() and 255).toFloat()
            out[2 * INPUT * INPUT + to] = (small.rgb[at].toInt() and 255).toFloat()
        }
        return out
    }

    /** 找脸网络的输出变成脸，坐标除以 [scale] 回到原图。 */
    fun decode(outputs: Map<String, Grid>, scale: Double): List<SeenFace> {
        val found = mutableListOf<SeenFace>()
        for (stride in STRIDES) {
            val cls = outputs["cls_$stride"] ?: throw BadNet("cls")
            val obj = outputs["obj_$stride"] ?: throw BadNet("obj")
            val box = outputs["bbox_$stride"] ?: throw BadNet("bbox")
            val kps = outputs["kps_$stride"] ?: throw BadNet("kps")
            val cells = INPUT / stride
            val n = cells * cells
            for (k in 0 until n) {
                val score = sqrt(cls.data[k].coerceIn(0f, 1f).toDouble() * obj.data[k].coerceIn(0f, 1f))
                if (score < SCORE) continue
                val row = k / cells
                val column = k % cells
                val x = (column + box.data[k]) * stride.toDouble()
                val y = (row + box.data[n + k]) * stride.toDouble()
                val w = exp(box.data[2 * n + k].toDouble()) * stride
                val h = exp(box.data[3 * n + k].toDouble()) * stride
                val points = DoubleArray(10) { p -> (kps.data[p * n + k] + if (p % 2 == 0) column else row) * stride / scale }
                found += SeenFace(score, (x - w / 2) / scale, (y - h / 2) / scale, (x + w / 2) / scale, (y + h / 2) / scale, points)
            }
        }
        val kept = mutableListOf<SeenFace>()
        for (one in found.sortedByDescending { it.score }) if (kept.all { same(one, it) <= OVERLAP }) kept += one
        return kept
    }

    private fun same(a: SeenFace, b: SeenFace): Double {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0 || h <= 0) return 0.0
        val both = w * h
        return both / ((a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - both)
    }

    /**
     * 把五点对到标准位置的旋转、缩放、平移：x' = a·x - b·y + c，y' = b·x + a·y + d。点挤在一起为 null。
     * 平面上的相似变换有现成的解，和电脑上用 SVD 算的是同一个（脸不会是镜像的）。
     */
    internal fun similarity(points: DoubleArray): DoubleArray? {
        var mx = 0.0
        var my = 0.0
        var tx = 0.0
        var ty = 0.0
        for (i in 0 until 5) {
            mx += points[i * 2] / 5
            my += points[i * 2 + 1] / 5
            tx += TEMPLATE[i * 2] / 5
            ty += TEMPLATE[i * 2 + 1] / 5
        }
        var spread = 0.0
        var dot = 0.0
        var cross = 0.0
        for (i in 0 until 5) {
            val x = points[i * 2] - mx
            val y = points[i * 2 + 1] - my
            val u = TEMPLATE[i * 2] - tx
            val v = TEMPLATE[i * 2 + 1] - ty
            spread += x * x + y * y
            dot += x * u + y * v
            cross += x * v - y * u
        }
        if (spread / 5 < 1e-6) return null
        val a = dot / spread
        val b = cross / spread
        if (a * a + b * b < 1e-9) return null
        return doubleArrayOf(a, b, tx - a * mx + b * my, ty - b * mx - a * my)
    }

    /** 摆正的 112×112，三层红绿蓝，-1 到 1。取点和电脑上的一样：双线性，画面外是黑的。 */
    fun align(image: Pixels, points: DoubleArray): FloatArray? {
        val (a, b, c, d) = similarity(points) ?: return null
        val square = a * a + b * b
        // 倒过来：标准位置的点在原图的哪里
        val ia = a / square
        val ib = -b / square
        val ic = -(ia * c - ib * d)
        val id = -(ib * c + ia * d)
        val out = FloatArray(3 * FACE * FACE)
        for (y in 0 until FACE) for (x in 0 until FACE) {
            val px = x + 0.5
            val py = y + 0.5
            val sx = ia * px - ib * py + ic
            val sy = ib * px + ia * py + id
            for (n in 0 until 3) {
                val v = if (sx < 0 || sy < 0 || sx >= image.width || sy >= image.height) 0.0 else sample(image, sx - 0.5, sy - 0.5, n)
                out[n * FACE * FACE + y * FACE + x] = ((floor(v) - 127.5) / 127.5).toFloat()
            }
        }
        return out
    }

    private fun sample(image: Pixels, x: Double, y: Double, n: Int): Double {
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val dx = x - x0
        val dy = y - y0
        fun at(cx: Int, cy: Int) = (image.rgb[(cy.coerceIn(0, image.height - 1) * image.width + cx.coerceIn(0, image.width - 1)) * 3 + n].toInt() and 255).toDouble()
        val top = at(x0, y0) + (at(x0 + 1, y0) - at(x0, y0)) * dx
        val bottom = at(x0, y0 + 1) + (at(x0 + 1, y0 + 1) - at(x0, y0 + 1)) * dx
        return top + (bottom - top) * dy
    }

    fun unit(values: FloatArray): FloatArray {
        var sum = 0.0
        for (v in values) sum += v.toDouble() * v
        val length = sqrt(sum)
        return if (length <= 0) values else FloatArray(values.size) { (values[it] / length).toFloat() }
    }
}

/** 一张图里够大、不太侧的脸的特征。 */
class FaceReader(private val find: Net, private val face: Net, private val math: FaceMath) {
    class Read(val face: SeenFace, val vector: FloatArray)

    /** 只找脸，不算特征：坐标是原图的像素。没有系统找脸的入口（Windows）拿它挑海报、大头照。 */
    fun find(image: Pixels, smallest: Double = 48.0, front: Double = 0.25, most: Int = 4): List<SeenFace> {
        val (w, h, scale) = FaceSteps.fit(image.width, image.height)
        return FaceSteps.decode(find.run(listOf(FaceSteps.canvas(image.resized(w, h))), math).single(), scale)
            .filter { it.pixels >= smallest && it.front >= front }.sortedByDescending { it.pixels }.take(most)
    }

    fun read(image: Pixels, smallest: Double = 48.0, front: Double = 0.25, most: Int = 4): List<Read> {
        val seen = find(image, smallest, front, most)
        if (seen.isEmpty()) return emptyList()
        val ready = seen.mapNotNull { f -> FaceSteps.align(image, f.points)?.let { f to it } }
        if (ready.isEmpty()) return emptyList()
        return face.run(ready.map { it.second }, math).mapIndexed { n, out -> Read(ready[n].first, FaceSteps.unit(out.getValue("face").data)) }
    }
}
