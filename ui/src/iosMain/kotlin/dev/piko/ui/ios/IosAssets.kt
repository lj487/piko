package dev.piko.ui.ios

import platform.AVFoundation.*
import platform.Foundation.NSError
import platform.Foundation.NSURL
import kotlin.concurrent.Volatile

/** 系统里“这个地址是什么格式”那个选项的名字（iOS 17 起才有），`PikoApp.swift` 启动时填。 */
object IosAssetBridge {
    @Volatile
    var mimeKey: String = ""
}

private val compatibilityFirstExtensions = setOf("mkv", "webm", "avi", "wmv", "flv", "rm", "rmvb", "vob")

internal fun prefersCompatibilityFor(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in compatibilityFirstExtensions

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

internal enum class IosPlaybackFailure { FORMAT, UNREADABLE, AUTHORIZATION, NETWORK, UNKNOWN }

internal fun AVPlayerItem.playbackFailure(): IosPlaybackFailure {
    val last = errorLog()?.events?.lastOrNull() as? AVPlayerItemErrorLogEvent
    val status = last?.errorStatusCode
    if (status == 401L || status == 403L) return IosPlaybackFailure.AUTHORIZATION
    val outer = error
    val inner = outer?.userInfo?.get("NSUnderlyingError") as? NSError
    for (reason in listOfNotNull(inner, outer)) {
        if (reason.domain == "NSURLErrorDomain") return IosPlaybackFailure.NETWORK
        if (reason.domain != AVFoundationErrorDomain) continue
        when (reason.code) {
            AVErrorDecodeFailed.toLong(), AVErrorDecoderNotFound.toLong(),
            AVErrorFileFormatNotRecognized.toLong(), AVErrorFormatUnsupported.toLong(),
            AVErrorIncompatibleAsset.toLong() -> return IosPlaybackFailure.FORMAT
            AVErrorFailedToParse.toLong(), AVErrorFileFailedToParse.toLong() -> return IosPlaybackFailure.UNREADABLE
            AVErrorContentIsNotAuthorized.toLong(), AVErrorContentIsProtected.toLong() -> return IosPlaybackFailure.AUTHORIZATION
            AVErrorFailedToLoadMediaData.toLong() -> return IosPlaybackFailure.NETWORK
        }
    }
    return IosPlaybackFailure.UNKNOWN
}
