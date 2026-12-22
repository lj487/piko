package dev.piko.shared.viewer

import kotlin.math.max
import kotlin.math.roundToInt

// Coordinates are in source pixels. The 2:3 frame may extend beyond the image.
// Never zoom in just to force a face near an edge back inside the bitmap.
const val PORTRAIT_MATTE = 0xFFE6E6E9.toInt()
const val PORTRAIT_RATIO = 2f / 3f

@kotlinx.serialization.Serializable
data class PortraitCrop(val x: Double, val y: Double, val width: Double) {
    fun validFor(width: Int, height: Int): Boolean =
        x in 0.0..width.toDouble() && y in 0.0..(height + this.width * 0.12) &&
            this.width in 1.0..max(240.0, fit(width, height).width * 2)

    fun box(): PixelBox {
        val w = (width / 2).roundToInt().coerceAtLeast(1) * 2
        val h = w * 3 / 2
        val left = (x - w / 2.0).roundToInt()
        val top = (y - h / 2.0).roundToInt()
        return PixelBox(left, top, left + w, top + h)
    }

    // Anchor the source point under the fingers. Input coordinates are fractions of the viewport.
    fun transform(
        imageWidth: Int, imageHeight: Int, focusX: Double, focusY: Double,
        panX: Double, panY: Double, zoom: Double,
    ): PortraitCrop {
        val fit = fit(imageWidth, imageHeight).width
        val w = (width / zoom).coerceIn(minOf(fit, max(120.0, fit / 12)), max(240.0, fit * 2))
        fun center(c: Double, focus: Double, pan: Double, factor: Double, size: Int): Double {
            val moved = c + ((focus - 0.5) * (width - w) - pan * w) * factor
            val inset = minOf(size / 2.0, w * factor * 0.3)
            return moved.coerceIn(inset, size - inset)
        }
        return PortraitCrop(center(x, focusX, panX, 1.0, imageWidth), center(y, focusY, panY, 1.5, imageHeight), w)
    }

    companion object {
        fun fit(width: Int, height: Int) =
            PortraitCrop(width / 2.0, height / 2.0, max(width.toDouble(), height * 2.0 / 3))

        fun automatic(width: Int, height: Int, face: FaceBox): PortraitCrop {
            val w = face.width * width
            val h = face.height * height
            // At most 55% wide and 52% tall. Reserve room for hair and chin.
            val side = maxOf(120.0, w / 0.55, h / (1.5 * 0.52))
            return PortraitCrop(
                (face.left * width + w / 2).coerceIn(0.0, width.toDouble()),
                (face.top * height + h / 2).coerceIn(0.0, height.toDouble()) + side * 1.5 * 0.08,
                side,
            )
        }
    }
}

internal fun canPreviewPortrait(hash: String, manual: String?, generated: String?): Boolean =
    manual.isNullOrBlank() && (hash.isBlank() || hash.equals(generated, ignoreCase = true))
