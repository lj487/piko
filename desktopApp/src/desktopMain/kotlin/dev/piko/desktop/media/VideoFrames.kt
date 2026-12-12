package dev.piko.desktop.media

import dev.piko.desktop.media.FfmpegLayout.AVERROR_EOF
import dev.piko.desktop.media.FfmpegLayout.AV_PIX_FMT_RGB24
import dev.piko.desktop.media.FfmpegLayout.AV_PKT_DATA_DISPLAYMATRIX
import dev.piko.desktop.media.FfmpegLayout.AVIO_BUFFER
import dev.piko.desktop.media.FfmpegLayout.AVSEEK_FLAG_BACKWARD
import dev.piko.desktop.media.FfmpegLayout.AV_NOPTS_VALUE
import dev.piko.desktop.media.FfmpegLayout.FORMAT_DURATION
import dev.piko.desktop.media.FfmpegLayout.FORMAT_NB_STREAMS
import dev.piko.desktop.media.FfmpegLayout.FORMAT_PB
import dev.piko.desktop.media.FfmpegLayout.FORMAT_SIZE
import dev.piko.desktop.media.FfmpegLayout.FORMAT_START_TIME
import dev.piko.desktop.media.FfmpegLayout.FORMAT_STREAMS
import dev.piko.desktop.media.FfmpegLayout.FRAME_FORMAT
import dev.piko.desktop.media.FfmpegLayout.FRAME_HEIGHT
import dev.piko.desktop.media.FfmpegLayout.FRAME_LINESIZE
import dev.piko.desktop.media.FfmpegLayout.FRAME_PTS
import dev.piko.desktop.media.FfmpegLayout.FRAME_WITH_PTS_SIZE
import dev.piko.desktop.media.FfmpegLayout.FRAME_WIDTH
import dev.piko.desktop.media.FfmpegLayout.PACKET_SIZE
import dev.piko.desktop.media.FfmpegLayout.PACKET_STREAM_INDEX
import dev.piko.desktop.media.FfmpegLayout.PAR_CODEC_ID
import dev.piko.desktop.media.FfmpegLayout.PAR_HEIGHT
import dev.piko.desktop.media.FfmpegLayout.PAR_NB_SIDE_DATA
import dev.piko.desktop.media.FfmpegLayout.PAR_SIDE_DATA
import dev.piko.desktop.media.FfmpegLayout.PAR_VIDEO_PREFIX_SIZE
import dev.piko.desktop.media.FfmpegLayout.PAR_WIDTH
import dev.piko.desktop.media.FfmpegLayout.SIDE_DATA_BYTES
import dev.piko.desktop.media.FfmpegLayout.SIDE_DATA_PREFIX_SIZE
import dev.piko.desktop.media.FfmpegLayout.SIDE_DATA_SIZE
import dev.piko.desktop.media.FfmpegLayout.STREAM_CODECPAR
import dev.piko.desktop.media.FfmpegLayout.STREAM_SIZE
import dev.piko.desktop.media.FfmpegLayout.STREAM_START_TIME
import dev.piko.desktop.media.FfmpegLayout.STREAM_TIME_BASE
import dev.piko.desktop.media.FfmpegLayout.SWS_BILINEAR
import dev.piko.shared.media.RandomAccessMediaSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import kotlin.math.roundToInt

/** 一张画面：紧凑排列的红绿蓝，已经按视频的旋转转正。 */
internal class RgbFrame(val width: Int, val height: Int, val rgb: ByteArray)

internal fun grabFrame(ff: Ffmpeg, source: RandomAccessMediaSource, fraction: Double, maxSide: Int, job: Job): RgbFrame? =
    VideoFrameSession(ff, source, job).use { it.frame(fraction, maxSide, job) }

/** 一次打开的视频共用解复用器和解码器。调用方串行取帧和关闭，线程可以随协程切换。 */
internal class VideoFrameSession(private val ff: Ffmpeg, source: RandomAccessMediaSource, job: Job) : AutoCloseable {
    private val arena = Arena.ofShared()
    private val reader = AvioReader(source, job)
    private val avioRef = arena.allocate(ADDRESS)
    private val inputRef = arena.allocate(ADDRESS)
    private val decoderRef = arena.allocate(ADDRESS)
    private val frameRef = arena.allocate(ADDRESS)
    private val packetRef = arena.allocate(ADDRESS)
    private val video by lazy(::open)

    private class Video(
        val index: Int, val originUs: Long, val durationUs: Long,
        val timeNum: Int, val timeDen: Int, val streamStart: Long, val angle: Int,
    )

    private fun open(): Video? {
        avioRef.set(ADDRESS, 0, reader.open(ff, arena))
        val context = ff.allocContext.invokeWithArguments() as MemorySegment
        if (context == MemorySegment.NULL) throw FfmpegException("Out of memory: avformat_alloc_context")
        context.reinterpret(FORMAT_SIZE).set(ADDRESS, FORMAT_PB, avioRef.get(ADDRESS, 0))
        inputRef.set(ADDRESS, 0, context)
        reader.guarded { ff.check(ff.openInput.invokeWithArguments(inputRef, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL) as Int, "Open video") }
        val input = inputRef.get(ADDRESS, 0).reinterpret(FORMAT_SIZE)
        reader.guarded { ff.check(ff.findStreamInfo.invokeWithArguments(input, MemorySegment.NULL) as Int, "Read stream info") }
        val index = reader.guarded { ff.findBestStream.invokeWithArguments(input, 0, -1, -1, MemorySegment.NULL, 0) as Int }
        if (index < 0) return null
        val durationUs = input.get(JAVA_LONG, FORMAT_DURATION)
        if (durationUs <= 0) return null
        val originUs = input.get(JAVA_LONG, FORMAT_START_TIME).takeUnless { it == AV_NOPTS_VALUE } ?: 0L
        val count = input.get(JAVA_INT, FORMAT_NB_STREAMS)
        val stream = input.get(ADDRESS, FORMAT_STREAMS).reinterpret(count * 8L).getAtIndex(ADDRESS, index.toLong()).reinterpret(STREAM_SIZE)
        val timeNum = stream.get(JAVA_INT, STREAM_TIME_BASE)
        val timeDen = stream.get(JAVA_INT, STREAM_TIME_BASE + 4)
        val parameters = stream.get(ADDRESS, STREAM_CODECPAR).reinterpret(PAR_VIDEO_PREFIX_SIZE)
        if (parameters.get(JAVA_INT, PAR_WIDTH) <= 0 || parameters.get(JAVA_INT, PAR_HEIGHT) <= 0) return null
        val angle = rotationOf(ff, parameters)
        val codec = ff.decoderFind.invokeWithArguments(parameters.get(JAVA_INT, PAR_CODEC_ID)) as MemorySegment
        if (codec == MemorySegment.NULL) return null
        val decoder = ff.decoderAlloc.invokeWithArguments(codec) as MemorySegment
        if (decoder == MemorySegment.NULL) throw FfmpegException("Out of memory: avcodec_alloc_context3")
        decoderRef.set(ADDRESS, 0, decoder)
        ff.check(ff.parametersToContext.invokeWithArguments(decoder, parameters) as Int, "Configure video decoder")
        // 在后台慢慢做，不和播放器、游戏抢核
        val optionsRef = arena.allocate(ADDRESS)
        try {
            ff.dictSet.invokeWithArguments(optionsRef, arena.allocateFrom("threads"), arena.allocateFrom("2"), 0)
            ff.check(ff.decoderOpen.invokeWithArguments(decoder, codec, optionsRef) as Int, "Open video decoder")
        } finally {
            ff.dictFree.invokeWithArguments(optionsRef)
        }
        val frame = (ff.frameAlloc.invokeWithArguments() as MemorySegment).also { if (it == MemorySegment.NULL) throw FfmpegException("Out of memory: av_frame_alloc") }
        frameRef.set(ADDRESS, 0, frame)
        val packet = (ff.packetAlloc.invokeWithArguments() as MemorySegment).also { if (it == MemorySegment.NULL) throw FfmpegException("Out of memory: av_packet_alloc") }
        packetRef.set(ADDRESS, 0, packet)
        return Video(index, originUs, durationUs, timeNum, timeDen, stream.get(JAVA_LONG, STREAM_START_TIME), angle)
    }

    fun frame(fraction: Double, maxSide: Int, job: Job): RgbFrame? {
        job.ensureActive()
        reader.job = job
        val video = video ?: return null
        val input = inputRef.get(ADDRESS, 0)
        val decoder = decoderRef.get(ADDRESS, 0)
        val packet = packetRef.get(ADDRESS, 0).reinterpret(PACKET_SIZE)
        val frame = frameRef.get(ADDRESS, 0).reinterpret(FRAME_WITH_PTS_SIZE)
        val targetUs = video.originUs + (video.durationUs * fraction.coerceIn(0.0, 0.98)).toLong()
        val hasTimeBase = video.timeNum > 0 && video.timeDen > 0
        val target = if (hasTimeBase) (targetUs.toDouble() / 1_000_000.0 * video.timeDen / video.timeNum).toLong() else Long.MIN_VALUE
        val seek = reader.guarded {
            if (hasTimeBase) {
                // MPEG-TS seeks by decode timestamp. With reordered frames the first
                // keyframe DTS precedes streamStart (PTS). Seek before it, then
                // decode up to the requested presentation time, also on reverse seeks.
                val start = if (video.streamStart > 0L) {
                    (target - 2L * video.timeDen / video.timeNum).coerceAtLeast(0L)
                } else maxOf(target, video.streamStart)
                ff.seekFrame.invokeWithArguments(input, video.index, start, AVSEEK_FLAG_BACKWARD) as Int
            } else {
                ff.seekFrame.invokeWithArguments(input, -1, targetUs, AVSEEK_FLAG_BACKWARD) as Int
            }
        }
        if (seek < 0) return null
        ff.flushBuffers.invokeWithArguments(decoder)

        fun receive(): RgbFrame? {
            while ((ff.receiveFrame.invokeWithArguments(decoder, frame) as Int) >= 0) {
                try {
                    job.ensureActive()
                    val pts = frame.get(JAVA_LONG, FRAME_PTS)
                    if (pts == AV_NOPTS_VALUE || pts >= target) {
                        return Arena.ofConfined().use { scratch -> rotated(frameToRgb(ff, frame, scratch, maxSide), video.angle) }
                    }
                } finally {
                    ff.frameUnref.invokeWithArguments(frame)
                }
            }
            return null
        }

        // 有界：坏文件、解不开的轨不能一直读下去（一个 GOP 通常几百个包）
        for (attempt in 0 until 3000) {
            job.ensureActive()
            val result = reader.guarded { ff.readFrame.invokeWithArguments(input, packet) as Int }
            if (result == AVERROR_EOF) {
                if ((ff.sendPacket.invokeWithArguments(decoder, MemorySegment.NULL) as Int) < 0) return null
                return receive()
            }
            ff.check(result, "Read video packet")
            try {
                if (packet.get(JAVA_INT, PACKET_STREAM_INDEX) != video.index) continue
                if ((ff.sendPacket.invokeWithArguments(decoder, packet) as Int) < 0) continue
                receive()?.let { return it }
            } finally {
                ff.packetUnref.invokeWithArguments(packet)
            }
        }
        return null
    }

    override fun close() {
        arena.use {
            if (packetRef.get(ADDRESS, 0) != MemorySegment.NULL) ff.packetFree.invokeWithArguments(packetRef)
            if (frameRef.get(ADDRESS, 0) != MemorySegment.NULL) ff.frameFree.invokeWithArguments(frameRef)
            if (decoderRef.get(ADDRESS, 0) != MemorySegment.NULL) ff.decoderFree.invokeWithArguments(decoderRef)
            if (inputRef.get(ADDRESS, 0) != MemorySegment.NULL) ff.closeInput.invokeWithArguments(inputRef)
            if (avioRef.get(ADDRESS, 0) != MemorySegment.NULL) {
                val avio = avioRef.get(ADDRESS, 0).reinterpret(FfmpegLayout.AVIO_SIZE)
                ff.freep.invokeWithArguments(avio.asSlice(AVIO_BUFFER))
                ff.avioContextFree.invokeWithArguments(avioRef)
            }
        }
    }
}

/** 手机竖着拍的视频记着要转几度（0、90、180、270）。 */
private fun rotationOf(ff: Ffmpeg, parameters: MemorySegment): Int {
    val sideData = ff.sideDataGet.invokeWithArguments(parameters.get(ADDRESS, PAR_SIDE_DATA), parameters.get(JAVA_INT, PAR_NB_SIDE_DATA), AV_PKT_DATA_DISPLAYMATRIX) as MemorySegment
    if (sideData == MemorySegment.NULL) return 0
    val side = sideData.reinterpret(SIDE_DATA_PREFIX_SIZE)
    val matrix = side.get(ADDRESS, SIDE_DATA_BYTES)
    if (side.get(JAVA_LONG, SIDE_DATA_SIZE) < 36L || matrix == MemorySegment.NULL) return 0
    val degrees = -(ff.displayRotation.invokeWithArguments(matrix) as Double)
    return if (degrees.isFinite()) (((degrees.roundToInt() + 45) / 90 * 90 % 360) + 360) % 360 else 0
}

private fun frameToRgb(ff: Ffmpeg, frame: MemorySegment, arena: Arena, maxSide: Int): RgbFrame {
    val width = frame.get(JAVA_INT, FRAME_WIDTH)
    val height = frame.get(JAVA_INT, FRAME_HEIGHT)
    val format = frame.get(JAVA_INT, FRAME_FORMAT)
    if (width !in 1..32768 || height !in 1..32768) throw FfmpegException("Bad frame size")
    val scale = minOf(1.0, maxSide.toDouble() / maxOf(width, height))
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    val scaler = ff.scaleContext.invokeWithArguments(width, height, format, w, h, AV_PIX_FMT_RGB24, SWS_BILINEAR, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL) as MemorySegment
    if (scaler == MemorySegment.NULL) throw FfmpegException("Cannot scale this frame")
    try {
        val stride = ((w * 3 + 31) / 32) * 32
        val pixels = arena.allocate(stride * h.toLong() + 64, 32)
        val pointers = arena.allocate(ADDRESS, 8).apply { set(ADDRESS, 0, pixels) }
        val strides = arena.allocate(JAVA_INT, 8).apply { set(JAVA_INT, 0, stride) }
        ff.check(ff.scaleFrame.invokeWithArguments(scaler, frame, frame.asSlice(FRAME_LINESIZE), 0, height, pointers, strides) as Int, "Scale video frame")
        val rgb = ByteArray(w * h * 3)
        for (y in 0 until h) MemorySegment.copy(pixels, JAVA_BYTE, y.toLong() * stride, rgb, y * w * 3, w * 3)
        return RgbFrame(w, h, rgb)
    } finally {
        ff.scaleFree.invokeWithArguments(scaler)
    }
}

/** 顺时针转 [angle] 度。 */
internal fun rotated(frame: RgbFrame, angle: Int): RgbFrame {
    if (angle == 0) return frame
    val (w, h) = frame.width to frame.height
    val swap = angle == 90 || angle == 270
    val nw = if (swap) h else w
    val nh = if (swap) w else h
    val out = ByteArray(frame.rgb.size)
    for (y in 0 until h) for (x in 0 until w) {
        val (nx, ny) = when (angle) {
            90 -> (h - 1 - y) to x
            180 -> (w - 1 - x) to (h - 1 - y)
            else -> y to (w - 1 - x)
        }
        System.arraycopy(frame.rgb, (y * w + x) * 3, out, (ny * nw + nx) * 3, 3)
    }
    return RgbFrame(nw, nh, out)
}
