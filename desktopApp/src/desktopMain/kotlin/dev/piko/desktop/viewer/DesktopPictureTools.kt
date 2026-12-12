package dev.piko.desktop.viewer

import dev.piko.desktop.media.Ffmpeg
import dev.piko.desktop.media.VideoFrameSession
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.RandomAccessMediaSource
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.faces.FaceReader
import dev.piko.shared.viewer.faces.Pixels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 看片版在 Windows 上取画面、找脸，给海报、大头照、认脸、按画面查重用（iOS 那边是 AVFoundation 和 Vision）。
 *
 * - 视频照播放器的路按偏移从网盘读（[open] 给的读法，下载缓存和闸门都一样），用随包的 FFmpeg 解出一张。
 * - 脸用认脸模型里的找脸网络（[faceReader]），和认脸、电脑那边是同一套；模型没下好时没有脸，海报只按亮暗挑。
 *   模型读进内存约 130 MB，几分钟没用就放手。
 * - 插着电、没有全屏游戏或演示时才算“闲着”（[DesktopPower]），后台的活只在闲着时做。
 */
internal class DesktopPictureTools(
    private val open: suspend (fileId: String) -> RandomAccessMediaSource?,
    private val faceReader: suspend () -> FaceReader?,
    private val scope: CoroutineScope,
) : PictureTools {
    /** 电脑不按流量算钱。 */
    override val onWifi: Boolean get() = true

    override val resting: Boolean get() = DesktopPower.resting()

    private class OpenVideo(val source: RandomAccessMediaSource) {
        val lock = Mutex()
        var decoder: VideoFrameSession? = null
        var closed = false

        fun resetDecoder() {
            val open = decoder
            decoder = null
            open?.close()
        }
    }

    private val sources = ConcurrentHashMap<String, OpenVideo>()

    override suspend fun <T> opened(fileId: String, direct: suspend () -> String?, block: suspend (url: String) -> T): T? {
        val source = try {
            open(fileId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PikoLog.w(TAG, "Video could not be opened for frames: ${e::class.simpleName}")
            null
        } ?: return null
        // 给共用代码的“地址”只是个记号，取画面时凭它找回这个读法
        val token = "piko-frames:" + UUID.randomUUID()
        val video = OpenVideo(source)
        sources[token] = video
        try {
            return block(token)
        } finally {
            sources.remove(token)
            withContext(NonCancellable + Dispatchers.IO) {
                video.lock.withLock {
                    video.closed = true
                    try {
                        runCatching { video.resetDecoder() }
                    } finally {
                        runCatching { source.close() }
                    }
                }
            }
        }
    }

    override suspend fun frame(url: String, fraction: Double): Picture? = withContext(Dispatchers.IO) {
        val video = sources[url] ?: return@withContext null
        video.lock.withLock {
            if (video.closed) return@withLock null
            val job = SupervisorJob(coroutineContext[Job])
            try {
                val decoder = video.decoder ?: VideoFrameSession(Ffmpeg.bundled(), video.source, job).also { video.decoder = it }
                val frame = decoder.frame(fraction, MAX_SIDE, job) ?: return@withLock null
                DesktopPicture(skiaImageOf(frame.width, frame.height, frame.rgb), ::facesOf)
            } catch (e: CancellationException) {
                runCatching { video.resetDecoder() }
                throw e
            } catch (e: Throwable) {
                runCatching { video.resetDecoder() }
                PikoLog.w(TAG, "Frame failed: ${e::class.simpleName}")
                null
            } finally {
                job.cancel()
            }
        }
    }

    override fun open(bytes: ByteArray): Picture? = try {
        DesktopPicture(Image.makeFromEncoded(bytes), ::facesOf)
    } catch (_: Throwable) {
        null
    }

    private val loading = Mutex()

    @Volatile
    private var reader: FaceReader? = null

    @Volatile
    private var usedAt = 0L

    private var releasing: Job? = null

    private suspend fun reader(): FaceReader? = loading.withLock {
        usedAt = System.currentTimeMillis()
        reader ?: faceReader()?.also {
            reader = it
            releasing?.cancel()
            releasing = scope.launch {
                while (System.currentTimeMillis() - usedAt < KEEP_MILLIS) delay(KEEP_MILLIS / 4)
                loading.withLock { reader = null }
            }
        }
    }

    private fun facesOf(picture: DesktopPicture): List<FaceBox> {
        return try {
        val rgb = picture.rgb() ?: return emptyList()
        val found = runBlocking { reader() } ?: return emptyList()
        val (w, h) = picture.width.toDouble() to picture.height.toDouble()
        found.find(Pixels(picture.width, picture.height, rgb), smallest = SMALLEST, front = 0.0, most = MOST).map { face ->
            val width = face.right - face.left
            val height = face.bottom - face.top
            FaceBox(
                x = (face.left + width / 2) / w,
                y = (face.top + height / 2) / h,
                pixels = face.pixels,
                front = face.front,
                left = face.left / w,
                top = face.top / h,
                width = width / w,
                height = height / h,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        PikoLog.w(TAG, "Finding faces failed: ${e::class.simpleName}")
        emptyList()
    }
    }

    private companion object {
        const val TAG = "ViewerPictures"

        /** 和 iOS 一样，最长边 1920。 */
        const val MAX_SIDE = 1920
        const val SMALLEST = 24.0
        const val MOST = 8
        const val KEEP_MILLIS = 3 * 60_000L
    }
}
