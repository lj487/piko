@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import dev.piko.shared.auth.SecretVault
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.IosAvPlayerMediaBridge
import dev.piko.shared.media.MediaService
import dev.piko.shared.network.createIosAuxiliaryHttpClient
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.ViewerInbox
import dev.piko.shared.viewer.ViewerSecrets
import dev.piko.shared.viewer.TpdbFailure
import dev.piko.shared.viewer.ViewerWeb
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.AVFoundation.*
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_interface_type_wired
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_uses_interface_type
import platform.Vision.VNDetectFaceRectanglesRequest
import platform.Vision.VNFaceObservation
import platform.Vision.VNImageRequestHandler
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.min

/** 查资料用的网络：不带网盘的登录，不经过网盘那两个客户端。 */
internal class IosViewerWeb : ViewerWeb {
    private val client by lazy { createIosAuxiliaryHttpClient() }

    /** 带密钥的不跟着跳转。 */
    private val keyed by lazy {
        HttpClient(Darwin) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000L
                requestTimeoutMillis = 40_000L
            }
        }
    }

    private fun check(status: Int, wanted: Int = 200) {
        if (status != wanted) throw IllegalStateException("HTTP $status")
    }

    override suspend fun page(url: String): String {
        val response = client.get(url) { header("User-Agent", AGENT) }
        check(response.status.value)
        return response.bodyAsText()
    }

    override suspend fun part(url: String, start: Long, length: Int): ByteArray {
        val response = client.get(url) { header("Range", "bytes=$start-${start + length - 1}") }
        check(response.status.value, wanted = 206)
        return response.bodyAsBytes().also { if (it.size != length) throw IllegalStateException("short") }
    }

    override suspend fun picture(url: String): ByteArray {
        val response = client.get(url) { header("User-Agent", AGENT) }
        check(response.status.value)
        return response.bodyAsBytes().also { if (it.size > MAX_PICTURE) throw IllegalStateException("too large") }
    }

    override suspend fun ask(url: String, key: String, body: String): String {
        val response = keyed.post(url) {
            header("ApiKey", key)
            header("Content-Type", "application/json")
            header("Accept", "application/json")
            setBody(body)
        }
        val status = response.status.value
        if (status == 401 || status == 403) throw TpdbFailure("TPDB 拒绝了密钥，请检查令牌是否有效")
        if (status != 200) throw TpdbFailure("TPDB 查询失败（HTTP $status）")
        return response.bodyAsText()
    }

    private companion object {
        const val AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
        const val MAX_PICTURE = 8_000_000
    }
}

/** TPDB 密钥放钥匙串。 */
internal class IosViewerSecrets(private val vault: SecretVault) : ViewerSecrets {
    override fun read(name: String): String? = runCatching { vault.read("viewer-$name")?.decodeToString() }.getOrNull()

    override fun write(name: String, value: String) {
        runCatching { if (value.isEmpty()) vault.delete("viewer-$name") else vault.write("viewer-$name", value.encodeToByteArray()) }
    }
}

/** 取画面用 AVFoundation，找脸用系统的 Vision，都在手机上。 */
internal class IosPictureTools(private val media: () -> MediaService?) : PictureTools {
    @Volatile
    private var wifi = false

    /** 直连连着打不开几次就不再试，直接走本机地址。 */
    @Volatile
    private var directFailures = 0

    /** 一个视频取好几张，文件头只读一次。 */
    @Volatile
    private var last: Pair<String, AVURLAsset>? = null

    init {
        val monitor = nw_path_monitor_create()
        if (monitor != null) {
            nw_path_monitor_set_update_handler(monitor) { path ->
                wifi = path != null && nw_path_get_status(path) == nw_path_status_satisfied && !nw_path_is_expensive(path) &&
                    (nw_path_uses_interface_type(path, nw_interface_type_wifi) || nw_path_uses_interface_type(path, nw_interface_type_wired))
            }
            nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
            nw_path_monitor_start(monitor)
        }
    }

    override val onWifi: Boolean get() = wifi

    override val resting: Boolean get() = IosPowerBridge.isResting()

    /** 先试直连（省电），系统不认就用播放器那条本机的路。 */
    override suspend fun <T> opened(fileId: String, direct: suspend () -> String?, block: suspend (url: String) -> T): T? {
        try {
            if (directFailures < DIRECT_TRIES) {
                val straight = direct()
                if (straight != null && readable(straight)) {
                    directFailures = 0
                    return block(straight)
                }
                directFailures++
            }
            val prepared = media()?.preparePlayback(fileId)?.getOrNull()
            if (prepared == null) {
                PikoLog.w(TAG, "Video could not be opened for frames")
                return null
            }
            try {
                val raw = (prepared.proxyUrl ?: prepared.info.currentUrl).takeIf { it.isNotBlank() } ?: return null
                val bridge = IosAvPlayerMediaBridge.Shared.wrap(raw, prepared.info.durationSeconds.coerceAtLeast(1L), forceHlsTs = !prepared.info.isOrigin)
                try {
                    return block(bridge.playbackUrl)
                } finally {
                    bridge.close()
                }
            } finally {
                prepared.close()
            }
        } finally {
            last = null
        }
    }

    private suspend fun readable(url: String): Boolean = withContext(Dispatchers.IO) { lengthOf(assetOf(url) ?: return@withContext false) > 0 }

    private fun assetOf(url: String): AVURLAsset? {
        last?.takeIf { it.first == url }?.let { return it.second }
        return directAsset(NSURL.URLWithString(url) ?: return null, "x.mp4").also { last = url to it }
    }

    private fun lengthOf(asset: AVURLAsset): Double = CMTimeGetSeconds(asset.duration).takeIf { it.isFinite() } ?: 0.0

    override suspend fun frame(url: String, fraction: Double): Picture? = withContext(Dispatchers.IO) {
        try {
            val asset = assetOf(url) ?: return@withContext null
            val seconds = lengthOf(asset)
            if (seconds <= 0) {
                PikoLog.w(TAG, "Frame: the video has no length")
                return@withContext null
            }
            val generator = AVAssetImageGenerator(asset = asset)
            generator.appliesPreferredTrackTransform = true
            generator.maximumSize = CGSizeMake(MAX_SIDE, MAX_SIDE)
            generator.requestedTimeToleranceBefore = CMTimeMakeWithSeconds(2.0, 600)
            generator.requestedTimeToleranceAfter = CMTimeMakeWithSeconds(2.0, 600)
            val image = memScoped {
                val err = alloc<ObjCObjectVar<NSError?>>()
                err.value = null
                generator.copyCGImageAtTime(
                    requestedTime = CMTimeMakeWithSeconds(seconds * fraction, 600),
                    actualTime = null,
                    error = err.ptr,
                ).also { if (it == null) PikoLog.w(TAG, "Frame failed: ${err.value?.brief()}") }
            } ?: return@withContext null
            try {
                skiaOf(image)?.let { decoded ->
                    try {
                        SkiaPicture(decoded, facesOf(VNImageRequestHandler(image, emptyMap<Any?, Any?>()), decoded.width, decoded.height))
                    } catch (e: Throwable) {
                        decoded.close()
                        throw e
                    }
                }
            } finally {
                CGImageRelease(image)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    override fun open(bytes: ByteArray): Picture? {
        if (bytes.isEmpty()) return null
        return try {
            val image = Image.makeFromEncoded(bytes)
            try {
                // 避免压缩体积很小但解码后过大的图片耗尽 iOS 内存。
                if (image.width <= 0 || image.height <= 0 || image.width.toLong() * image.height > MAX_IMAGE_PIXELS) {
                    image.close()
                    return null
                }
                val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
                SkiaPicture(image, facesOf(VNImageRequestHandler(data, emptyMap<Any?, Any?>()), image.width, image.height))
            } catch (e: Throwable) {
                image.close()
                throw e
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun facesOf(handler: VNImageRequestHandler, width: Int, height: Int): List<FaceBox> {
        val request = VNDetectFaceRectanglesRequest()
        val done = memScoped {
            val err = alloc<ObjCObjectVar<NSError?>>()
            err.value = null
            handler.performRequests(listOf(request), err.ptr)
        }
        if (!done) return emptyList()
        return request.results.orEmpty().filterIsInstance<VNFaceObservation>().map { face ->
            // 系统的坐标从左下角量
            face.boundingBox.useContents {
                val top = 1 - origin.y - size.height
                val turn = face.yaw?.doubleValue ?: 0.0
                FaceBox(
                    x = origin.x + size.width / 2,
                    y = top + size.height / 2,
                    pixels = min(size.width * width, size.height * height),
                    front = face.confidence.toDouble() * (1 - min(1.0, abs(turn) / 1.2)),
                    left = origin.x,
                    top = top,
                    width = size.width,
                    height = size.height,
                )
            }
        }
    }

    private fun skiaOf(image: CGImageRef): Image? {
        val w = CGImageGetWidth(image).toInt()
        val h = CGImageGetHeight(image).toInt()
        if (w <= 0 || h <= 0) return null
        val row = w * 4
        val pixels = ByteArray(row * h)
        val space = CGColorSpaceCreateDeviceRGB() ?: return null
        val drawn = try {
            pixels.usePinned { pinned ->
                val context = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = w.toULong(),
                    height = h.toULong(),
                    bitsPerComponent = 8uL,
                    bytesPerRow = row.toULong(),
                    space = space,
                    bitmapInfo = kCGBitmapByteOrder32Little or CGImageAlphaInfo.kCGImageAlphaPremultipliedFirst.value,
                ) ?: return@usePinned false
                try {
                    CGContextDrawImage(context, CGRectMake(0.0, 0.0, w.toDouble(), h.toDouble()), image)
                    true
                } finally {
                    CGContextRelease(context)
                }
            }
        } finally {
            CGColorSpaceRelease(space)
        }
        if (!drawn) return null
        val bitmap = Bitmap()
        if (!bitmap.installPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.PREMUL), pixels, row)) {
            bitmap.close()
            return null
        }
        bitmap.setImmutable()
        return Image.makeFromBitmap(bitmap).also { bitmap.close() }
    }

    private companion object {
        const val MAX_SIDE = 1920.0
        const val MAX_IMAGE_PIXELS = 12_000_000L
        const val DIRECT_TRIES = 2
        const val TAG = "ViewerPictures"
    }
}

/** 从别的应用打开的磁力、ED2K 链接和种子，由 `PikoApp.swift` 调用。 */
object IosOpenBridge {
    val torrentSizeLimit: Int get() = MAX_TORRENT

    fun openLink(text: String) = ViewerInbox.offer(text)

    fun openTorrent(data: NSData) {
        val size = data.length
        when {
            size > MAX_TORRENT.toULong() -> openTooLarge()
            size == 0UL -> ViewerInbox.fail("种子文件是空的")
            else -> ViewerInbox.offerTorrent(data.bytesOf(size.toInt()))
        }
    }

    fun openTooLarge() = ViewerInbox.fail("种子文件太大")

    /** 系统交来的种子文件打不开。 */
    fun openFailed() = ViewerInbox.fail("打开的种子读不出来：到“导入整理”里点“选种子文件”再选一次")

    private fun NSData.bytesOf(size: Int): ByteArray {
        val out = ByteArray(size)
        out.usePinned { pinned -> platform.posix.memcpy(pinned.addressOf(0), bytes, length) }
        return out
    }

    private const val MAX_TORRENT = 20_000_000
}
