package dev.piko.shared.viewer

import kotlinx.coroutines.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 一张脸：中心的位置（0 到 1）、短边像素、正脸程度（0 到 1）、框（0 到 1：左、上、宽、高）。 */
class FaceBox(val x: Double, val y: Double, val pixels: Double, val front: Double, val left: Double, val top: Double, val width: Double, val height: Double)

class PixelBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** 一张图。[light] 是平均亮度，0 到 255。用完要 [close]。 */
interface Picture {
    val width: Int
    val height: Int
    val light: Double
    val faces: List<FaceBox>

    /** 整张图的点，一个点红绿蓝三个字节；给不出为 null。 */
    fun rgb(): ByteArray? = null

    /** 裁下来存成 JPEG，宽不超过 [maxWidth]，不放大。 */
    fun jpeg(box: PixelBox, maxWidth: Int): ByteArray?
    /** Platforms with matte support can preserve the entire face at image edges. */
    fun portrait(face: FaceBox): ByteArray? = jpeg(headBox(width, height, face), POSTER_WIDTH)
    fun portraitSource(): ByteArray? = null
    fun close()
}

/** 看图的本事，由入口给；没有就不做海报和大头照。 */
interface PictureTools {
    /** 现在连的是 Wi-Fi，不按流量算钱。 */
    val onWifi: Boolean

    /** 在充电、手机不烫、没开省电：可以多做点。 */
    val resting: Boolean get() = true

    /**
     * 打开网盘上的一个视频：[block] 里拿给的地址叫 [frame]，用完就收。[direct] 现取直链，入口自己有更好的办法时不一定用它。
     * 打不开为 null。
     */
    suspend fun <T> opened(fileId: String, direct: suspend () -> String?, block: suspend (url: String) -> T): T? = direct()?.let { block(it) }

    /** 视频在 [fraction]（0 到 1）处的一张画面；取不到为 null。 */
    suspend fun frame(url: String, fraction: Double): Picture?

    fun open(bytes: ByteArray): Picture?
}

// 照电脑的 tools/make_posters.py、pikpak_hub/poster_worker.py
const val POSTER_WIDTH = 720
val POSTER_MOMENTS = listOf(0.35, 0.55, 0.20, 0.75)
private const val BIG = 90.0
private const val FRONT = 0.45
private const val DARK = 35.0
private const val BRIGHT = 225.0
private const val HEAD = 0.44
private const val TALL = 1.2

/** 竖的（截图已经够清楚，不做海报）。不知道宽高当横的。 */
fun isTall(width: Int, height: Int): Boolean = width > 0 && height >= width * TALL

internal fun Picture.goodEnough(): Boolean {
    val face = faces.maxByOrNull { it.pixels } ?: return false
    return face.pixels >= BIG && face.front >= FRONT && light in DARK..BRIGHT
}

private fun FaceBox.worth() = min(pixels, 200.0) * (0.3 + front)

/** 没有一张够好时挑最好的：有脸的先、脸大脸正的先，太黑太亮的扣分。 */
internal fun Picture.score(): Double {
    val face = faces.maxByOrNull { it.worth() }
    return (if (face != null) 1000 + face.worth() else 1.0) * (if (light in DARK..BRIGHT) 1.0 else 0.5)
}

/** 海报的裁剪框：2:3，中心尽量在最清楚的脸上。 */
fun posterBox(width: Int, height: Int, x: Double): PixelBox {
    val w: Int
    val h: Int
    if (width * 3 >= height * 2) {
        w = (height * 2 / 3.0).roundToInt()
        h = height
    } else {
        w = width
        h = (width * 3 / 2.0).roundToInt()
    }
    val left = (x * width - w / 2.0).roundToInt().coerceIn(0, width - w)
    val top = (height * 0.4 - h / 2.0).roundToInt().coerceIn(0, height - h)
    return PixelBox(left, top, left + w, top + h)
}

/** 大头照的裁剪框：脸宽占四成多，脸的中心在上面四成处；超出画面就往里挪、再不够就缩小。 */
fun headBox(width: Int, height: Int, face: FaceBox): PixelBox {
    val left = face.left * width
    val top = face.top * height
    val w = face.width * width
    val h = face.height * height
    val side = min(min(max(w, h * 0.75) / HEAD, width.toDouble()), height * 2 / 3.0)
    val wide = side.roundToInt()
    val tall = (side * 1.5).roundToInt()
    val x = (left + w / 2 - wide / 2.0).roundToInt().coerceIn(0, max(0, width - wide))
    val y = (top + h / 2 - tall * 0.42).roundToInt().coerceIn(0, max(0, height - tall))
    return PixelBox(x, y, x + wide, min(y + tall, height))
}

/** 番号封面：展开的（左背面、中书脊、右正面）只要右边的正面，只有正面的就原样。 */
fun frontBox(width: Int, height: Int): PixelBox =
    if (width > height * 1.2) PixelBox(width - min(width, (height * 0.705).roundToInt()), 0, width, height) else PixelBox(0, 0, width, height)

fun Picture.poster(): ByteArray? = jpeg(posterBox(width, height, faces.maxByOrNull { it.worth() }?.x ?: 0.5), POSTER_WIDTH)

fun Picture.front(): ByteArray? = jpeg(frontBox(width, height), POSTER_WIDTH)

/** 自动头像只接受一张清晰的脸。展开封面只看正面，合照留给手动选择。 */
fun Picture.head(rightHalf: Boolean = false, smallest: Double = 40.0): ByteArray? =
    faces.filter { it.pixels >= min(40.0, smallest) && (!rightHalf || width <= height * 1.2 || it.x * width >= width - height * 0.705) }
        .singleOrNull()?.takeIf { it.pixels >= smallest && it.front >= 0.35 && light in DARK..BRIGHT }?.let { portrait(it) }

/** 封面不可读、尺寸异常或网络错误时回退抽帧；取消不是失败，必须向上传递。 */
internal suspend fun coverOrFrame(cover: suspend () -> ByteArray?, frame: suspend () -> ByteArray?): ByteArray? {
    val first = try {
        cover()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    return first?.takeIf { it.size in HEAD_BYTES } ?: frame()
}

/** Decode before upload. A byte-count check alone cannot establish that the image is usable. */
internal fun validPicture(tools: PictureTools, bytes: ByteArray): Boolean {
    if (bytes.size !in HEAD_BYTES) return false
    return tools.open(bytes)?.using { it.width >= 120 && it.height >= 120 && it.light in 16.0..242.0 } == true
}

internal fun Picture.usableFrame(): Boolean = width >= 240 && height >= 160 && light in 16.0..242.0

/** Try multiple frames; a single unavailable frame is not a failed video. */
suspend fun PictureTools.posterOf(url: String): ByteArray? {
    var best: Picture? = null
    var failure: Exception? = null
    try {
        for (moment in POSTER_MOMENTS) {
            val picture = try { frame(url, moment) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e; null } ?: continue
            if (!picture.usableFrame()) {
                picture.close()
                continue
            }
            val old = best
            if (old == null || picture.score() > old.score()) {
                old?.close()
                best = picture
            } else {
                picture.close()
            }
            if (best.goodEnough()) break
        }
        val chosen = best
        if (chosen == null) failure?.let { throw it }
        return chosen?.poster()
    } finally {
        best?.close()
    }
}
