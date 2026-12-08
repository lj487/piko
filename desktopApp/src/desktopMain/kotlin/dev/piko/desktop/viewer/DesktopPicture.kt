package dev.piko.desktop.viewer

import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PixelBox
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.math.max
import kotlin.math.roundToInt

private const val QUALITY = 86
private const val SAMPLE = 32

/**
 * 看片版在 Windows 上的一张图，裁图、存图用 Skia，和 iOS 的 SkiaPicture 一样。
 * 脸要用到时才找（[findFaces]），只拿来查重的画面不用花这个时间。
 */
internal class DesktopPicture(private val image: Image, private val findFaces: (DesktopPicture) -> List<FaceBox>) : Picture {
    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override val faces: List<FaceBox> by lazy { findFaces(this) }

    override val light: Double by lazy {
        val small = draw(PixelBox(0, 0, width, height), SAMPLE, SAMPLE)
        try {
            val pixels = Bitmap.makeFromImage(small).use { it.readPixels() } ?: return@lazy 0.0
            var sum = 0.0
            for (i in pixels.indices step 4) {
                val b = pixels[i].toInt() and 255
                val g = pixels[i + 1].toInt() and 255
                val r = pixels[i + 2].toInt() and 255
                sum += 0.299 * r + 0.587 * g + 0.114 * b
            }
            sum / max(1, pixels.size / 4)
        } finally {
            small.close()
        }
    }

    private val pixels: ByteArray? by lazy {
        Bitmap().use { bitmap ->
            if (!bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)) || !image.readPixels(bitmap)) return@lazy null
            val rgba = bitmap.readPixels() ?: return@lazy null
            val out = ByteArray(width * height * 3)
            var to = 0
            for (i in 0 until width * height) {
                out[to++] = rgba[i * 4]
                out[to++] = rgba[i * 4 + 1]
                out[to++] = rgba[i * 4 + 2]
            }
            out
        }
    }

    override fun rgb(): ByteArray? = pixels

    private fun draw(box: PixelBox, w: Int, h: Int): Image = Surface.makeRasterN32Premul(w, h).use { surface ->
        val from = Rect.makeLTRB(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat())
        surface.canvas.drawImageRect(image, from, Rect.makeWH(w.toFloat(), h.toFloat()), FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR), null, true)
        surface.makeImageSnapshot()
    }

    override fun jpeg(box: PixelBox, maxWidth: Int): ByteArray? {
        if (box.width <= 0 || box.height <= 0) return null
        val w = box.width.coerceAtMost(maxWidth)
        val h = max(1, (box.height.toDouble() * w / box.width).roundToInt())
        val drawn = draw(box, w, h)
        try {
            return drawn.encodeToData(EncodedImageFormat.JPEG, QUALITY)?.use { it.bytes }
        } finally {
            drawn.close()
        }
    }

    override fun close() = image.close()
}

/** 紧凑排列的 RGB 变成 Skia 的图。 */
internal fun skiaImageOf(width: Int, height: Int, rgb: ByteArray): Image {
    val rgba = ByteArray(width * height * 4)
    var from = 0
    for (i in 0 until width * height) {
        rgba[i * 4] = rgb[from++]
        rgba[i * 4 + 1] = rgb[from++]
        rgba[i * 4 + 2] = rgb[from++]
        rgba[i * 4 + 3] = -1
    }
    return Image.makeRaster(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE), rgba, width * 4)
}
