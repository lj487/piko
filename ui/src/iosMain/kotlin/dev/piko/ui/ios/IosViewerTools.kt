@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import dev.piko.shared.auth.SecretVault
import dev.piko.shared.network.createIosAuxiliaryHttpClient
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.ViewerInbox
import dev.piko.shared.viewer.ViewerSecrets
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
        check(response.status.value)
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
internal class IosPictureTools : PictureTools {
    @Volatile
    private var wifi = false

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

    override suspend fun frame(url: String, fraction: Double): Picture? = withContext(Dispatchers.IO) {
        try {
            val link = NSURL.URLWithString(url) ?: return@withContext null
            val asset = AVURLAsset.URLAssetWithURL(link, options = null)
            val seconds = CMTimeGetSeconds(asset.duration)
            if (!seconds.isFinite() || seconds <= 0) return@withContext null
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
                )
            } ?: return@withContext null
            try {
                skiaOf(image)?.let { SkiaPicture(it, facesOf(VNImageRequestHandler(image, emptyMap<Any?, Any?>()), it.width, it.height)) }
            } finally {
                CGImageRelease(image)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    override fun open(bytes: ByteArray): Picture? = try {
        val image = Image.makeFromEncoded(bytes)
        val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
        SkiaPicture(image, facesOf(VNImageRequestHandler(data, emptyMap<Any?, Any?>()), image.width, image.height))
    } catch (_: Throwable) {
        null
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
    }
}

/** 从别的应用打开的磁力链接和种子，由 `PikoApp.swift` 叫。 */
object IosOpenBridge {
    fun openLink(text: String) = ViewerInbox.offer(text)

    fun openTorrent(data: NSData) {
        val size = data.length.toInt()
        if (size in 1..MAX_TORRENT) ViewerInbox.offerTorrent(data.bytesOf(size))
    }

    private fun NSData.bytesOf(size: Int): ByteArray {
        val out = ByteArray(size)
        out.usePinned { pinned -> platform.posix.memcpy(pinned.addressOf(0), bytes, length) }
        return out
    }

    private const val MAX_TORRENT = 20_000_000
}
