package dev.piko

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.piko.ui.viewer.tv.TvQr

internal fun tvQr(text: String): TvQr? = runCatching {
    val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
    TvQr(code.width) { x, y -> code[x, y] }
}.getOrNull()
