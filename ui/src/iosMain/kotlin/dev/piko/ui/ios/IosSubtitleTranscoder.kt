@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSShiftJISStringEncoding
import platform.Foundation.create

/** Keep Unicode BOM handling in the shared decoder. Legacy encodings use Foundation. */
internal fun iosSubtitleUtf8(bytes: ByteArray, language: String?): ByteArray {
    if (bytes.size < 2 || (bytes[0].toInt() in -2..-1 && bytes[1].toInt() in -2..-1)) return bytes
    if (runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.isSuccess) return bytes
    val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
    // NSString encodings for GB18030-2000 and Big5 (Core Foundation external encoding bit).
    val gb = 0x80000632uL
    val big5 = 0x80000A03uL
    val sjis = NSShiftJISStringEncoding
    val encodings = when (language) {
        "ja", "jpn" -> listOf(sjis, gb, big5)
        "zh-TW", "zh-Hant", "cht" -> listOf(big5, gb, sjis)
        else -> listOf(gb, big5, sjis)
    }
    for (encoding in encodings) {
        val decoded = NSString.create(data = data, encoding = encoding)?.toString() ?: continue
        if ('\uFFFD' !in decoded) return decoded.encodeToByteArray()
    }
    return bytes
}
