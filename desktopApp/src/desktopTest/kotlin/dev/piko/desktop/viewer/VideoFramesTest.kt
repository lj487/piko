package dev.piko.desktop.viewer

import dev.piko.desktop.media.RgbFrame
import dev.piko.desktop.media.VideoFrameSession
import dev.piko.desktop.media.grabFrame
import dev.piko.desktop.media.rotated
import dev.piko.desktop.testFfmpeg
import dev.piko.shared.media.RandomAccessMediaSource
import dev.piko.shared.viewer.PixelBox
import kotlinx.coroutines.Job
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 看片版在 Windows 上取画面：随包 FFmpeg 从“网盘”（这里是本地样片）按偏移读，跳到某一刻解一张。 */
class VideoFramesTest {
    private class FileSource(file: File) : RandomAccessMediaSource {
        private val input = RandomAccessFile(file, "r")
        override val size: Long = input.length()

        override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            input.seek(position)
            return input.read(buffer, offset, length)
        }

        override fun close() = input.close()
    }

    private fun sample(name: String) = File(System.getProperty("piko.testdata"), name).also { assertTrue(it.isFile, "缺少样片 $it") }

    private fun grab(name: String, fraction: Double, maxSide: Int = 1920): RgbFrame? =
        FileSource(sample(name)).use { grabFrame(testFfmpeg(), it, fraction, maxSide, Job()) }

    @Test
    fun `frames come out of every container the library has`() {
        for (name in listOf("keyframes-h264-aac.mkv", "transcode-hevc-aac.ts", "control-mpeg4-aac.mp4", "mpeg4asp-mp3.avi", "wmv2-wmav2.wmv")) {
            val frame = assertNotNull(grab(name, 0.5), name)
            assertTrue(frame.width > 0 && frame.height > 0, name)
            assertEquals(frame.width * frame.height * 3, frame.rgb.size, name)
        }
    }

    @Test
    fun `different moments give different pictures`() {
        val early = assertNotNull(grab("keyframes-h264-aac.mkv", 0.1))
        val late = assertNotNull(grab("keyframes-h264-aac.mkv", 0.8))
        assertTrue(!early.rgb.contentEquals(late.rgb), "跳到不同时刻取到的是同一张")
    }

    @Test
    fun `nonzero TS timestamps and reverse seeks select the requested frames`() {
        val name = "transcode-hevc-aac.ts"
        val start = assertNotNull(grab(name, 0.0))
        val tenth = assertNotNull(grab(name, 0.1))
        assertTrue(!start.rgb.contentEquals(tenth.rgb))
        FileSource(sample(name)).use { source ->
            val job = Job()
            VideoFrameSession(testFfmpeg(), source, job).use { session ->
                assertNotNull(session.frame(0.8, 1920, job))
                assertContentEquals(tenth.rgb, assertNotNull(session.frame(0.1, 1920, job)).rgb)
                assertContentEquals(start.rgb, assertNotNull(session.frame(0.0, 1920, job)).rgb)
            }
        }
    }

    @Test
    fun `the longest side is capped`() {
        val frame = assertNotNull(grab("keyframes-h264-aac.mkv", 0.5, maxSide = 64))
        assertTrue(maxOf(frame.width, frame.height) <= 64)
    }

    @Test
    fun `rotation turns the picture clockwise`() {
        // 两个点宽、一个点高：左红右绿
        val frame = RgbFrame(2, 1, byteArrayOf(9, 0, 0, 0, 9, 0))
        val right = rotated(frame, 90)
        assertEquals(1, right.width)
        assertEquals(2, right.height)
        assertContentEquals(byteArrayOf(9, 0, 0, 0, 9, 0), right.rgb)
        assertContentEquals(byteArrayOf(0, 9, 0, 9, 0, 0), rotated(frame, 180).rgb)
        assertContentEquals(byteArrayOf(0, 9, 0, 9, 0, 0), rotated(frame, 270).rgb)
    }

    @Test
    fun `a grabbed frame becomes a picture that crops and saves`() {
        val frame = assertNotNull(grab("keyframes-h264-aac.mkv", 0.5))
        val picture = DesktopPicture(skiaImageOf(frame.width, frame.height, frame.rgb)) { emptyList() }
        try {
            assertEquals(frame.width, picture.width)
            assertContentEquals(frame.rgb, picture.rgb())
            assertTrue(picture.light in 0.0..255.0)
            val jpeg = assertNotNull(picture.jpeg(PixelBox(0, 0, picture.width / 2, picture.height), 100))
            assertTrue(jpeg.size > 100 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte(), "不是 JPEG")
        } finally {
            picture.close()
        }
    }
}
