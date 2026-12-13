package dev.piko.shared.viewer

import kotlin.math.abs

internal const val CANDIDATE_FOLDER = "候选头像"
internal const val CANDIDATE_KIND = "portrait"

internal fun jpegSignature(bytes: ByteArray): Boolean =
    bytes.size in HEAD_BYTES && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() &&
        bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte()

/** Reject blank/near-uniform images using a bounded spatial sample. */
internal fun artworkDetail(rgb: ByteArray, width: Int, height: Int): Boolean {
    if (width < 120 || height < 120 || width.toLong() * height * 3 != rgb.size.toLong()) return false
    fun luma(x: Int, y: Int): Int {
        val i = (y * width + x) * 3
        return ((rgb[i].toInt() and 255) * 77 + (rgb[i + 1].toInt() and 255) * 150 +
            (rgb[i + 2].toInt() and 255) * 29) / 256
    }
    var lo = 255
    var hi = 0
    var edges = 0L
    var n = 0
    val dx = (width / 64).coerceAtLeast(1)
    val dy = (height / 64).coerceAtLeast(1)
    for (y in 0 until height - dy step dy) for (x in 0 until width - dx step dx) {
        val v = luma(x, y)
        lo = minOf(lo, v); hi = maxOf(hi, v)
        edges += abs(v - luma(x + dx, y)) + abs(v - luma(x, y + dy))
        n += 2
    }
    return n > 0 && hi - lo >= 16 && edges >= 2L * n
}

internal fun Picture.artworkQuality(): Boolean {
    if (width !in 120..4096 || height !in 120..4096 || width.toLong() * height > 8_000_000L || light !in 16.0..242.0) return false
    return rgb()?.let { artworkDetail(it, width, height) } == true
}

internal fun validArtworkUpload(tools: PictureTools, bytes: ByteArray): Boolean =
    jpegSignature(bytes) && tools.open(bytes)?.using { it.artworkQuality() } == true

/** Quality only, NOT identity. Never publish biometric vectors. */
internal fun Picture.candidateHead(): ByteArray? {
    if (!artworkQuality()) return null
    val face = faces.filter { it.pixels >= 56.0 }.singleOrNull() ?: return null
    if (face.pixels < 90.0 || face.front < 0.55 || light !in 35.0..225.0) return null
    return jpeg(headBox(width, height, face), POSTER_WIDTH)
}
