package dev.piko.ui.ios

import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PixelBox
import dev.piko.shared.viewer.PORTRAIT_MATTE
import dev.piko.shared.viewer.POSTER_WIDTH
import dev.piko.shared.viewer.PortraitCrop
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

/** 裁图、存图用 Skia；脸由外面找好。 */
internal class SkiaPicture(private val image: Image, override val faces: List<FaceBox>) : Picture {
    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override val light: Double by lazy {
        val small = draw(PixelBox(0, 0, width, height), SAMPLE, SAMPLE)
        try {
            // iOS 上这些类没有 use，自己关
            val bitmap = Bitmap.makeFromImage(small)
            val pixels = try {
                bitmap.readPixels()
            } finally {
                bitmap.close()
            } ?: return@lazy 0.0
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

    override fun rgb(): ByteArray? {
        val bitmap = Bitmap()
        try {
            if (!bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)) || !image.readPixels(bitmap)) return null
            val pixels = bitmap.readPixels() ?: return null
            val out = ByteArray(width * height * 3)
            var to = 0
            for (i in 0 until width * height) {
                out[to++] = pixels[i * 4]
                out[to++] = pixels[i * 4 + 1]
                out[to++] = pixels[i * 4 + 2]
            }
            return out
        } finally {
            bitmap.close()
        }
    }

    private fun draw(box: PixelBox, w: Int, h: Int): Image {
        val surface = Surface.makeRasterN32Premul(w, h)
        try {
            val left = maxOf(0, box.left)
            val top = maxOf(0, box.top)
            val right = minOf(width, box.right)
            val bottom = minOf(height, box.bottom)
            val from = Rect.makeLTRB(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
            val dest = Rect.makeLTRB(
                (left - box.left) * w.toFloat() / box.width, (top - box.top) * h.toFloat() / box.height,
                (right - box.left) * w.toFloat() / box.width, (bottom - box.top) * h.toFloat() / box.height,
            )
            if (left != box.left || top != box.top || right != box.right || bottom != box.bottom) {
                surface.canvas.clear(PORTRAIT_MATTE)
            }
            surface.canvas.drawImageRect(image, from, dest, FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR), null, true)
            return surface.makeImageSnapshot()
        } finally {
            surface.close()
        }
    }

    override fun jpeg(box: PixelBox, maxWidth: Int): ByteArray? {
        if (box.width <= 0 || box.height <= 0) return null
        val w = box.width.coerceAtMost(maxWidth)
        val h = max(1, (box.height.toDouble() * w / box.width).roundToInt())
        val drawn = draw(box, w, h)
        try {
            val data = drawn.encodeToData(EncodedImageFormat.JPEG, QUALITY) ?: return null
            try {
                return data.bytes
            } finally {
                data.close()
            }
        } finally {
            drawn.close()
        }
    }

    override fun portrait(face: FaceBox): ByteArray? =
        jpeg(PortraitCrop.automatic(width, height, face).box(), POSTER_WIDTH)

    override fun portraitSource(): ByteArray? {
        val limit = minOf(width, 1600, (1600L * width / height).toInt().coerceAtLeast(1))
        return jpeg(PixelBox(0, 0, width, height), limit)?.takeIf { it.size <= 2_000_000 }
    }

    override fun close() = image.close()
}
