package dev.piko.ui.ios

import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemErrorLogEvent
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.errorLog
import platform.Foundation.NSError
import platform.Foundation.NSURL
import kotlin.concurrent.Volatile

/** 系统里“这个地址是什么格式”那个选项的名字（iOS 17 起才有），`PikoApp.swift` 启动时填。 */
object IosAssetBridge {
    @Volatile
    var mimeKey: String = ""
}

/** 网盘的下载链接不说自己是什么格式（application/octet-stream），系统就不认：照文件名告诉它。 */
internal fun directAsset(url: NSURL, name: String): AVURLAsset {
    val key = IosAssetBridge.mimeKey
    val options: Map<Any?, *>? = if (key.isEmpty() || url.scheme != "https") null else mapOf<Any?, Any>(key to mimeOf(name))
    return AVURLAsset.URLAssetWithURL(url, options = options)
}

private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "mov" -> "video/quicktime"
    "m4v" -> "video/x-m4v"
    else -> "video/mp4"
}

/** 系统说的原因：出错的地方和代码，没有网址和片名。 */
internal fun NSError.brief(): String {
    val inner = userInfo["NSUnderlyingError"] as? NSError
    return "$domain $code" + (inner?.let { " (${it.domain} ${it.code})" } ?: "")
}

internal fun AVPlayerItem.whyFailed(): String {
    val last = errorLog()?.events?.lastOrNull() as? AVPlayerItemErrorLogEvent
    return listOfNotNull(error?.brief(), last?.let { "log ${it.errorDomain} ${it.errorStatusCode}" }).joinToString("; ").ifEmpty { "?" }
}
