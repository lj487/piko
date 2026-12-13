package dev.piko.ui.ios

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosCompatibilityPreferenceTest {
    @Test
    fun compatibilityFormatsTakePriorityEvenWithUppercaseExtensions() {
        for (name in listOf("movie.MKV", "video.webm", "clip.avi", "clip.wmv", "clip.flv", "video.rmvb", "video.vob")) {
            assertTrue(prefersCompatibilityFor(name), name)
        }
    }

    @Test
    fun nativeAndUnknownFormatsKeepTheirNormalPlaybackPath() {
        for (name in listOf("movie.mp4", "video.mov", "video.m4v", "video.ts", "video.m2ts", "audio.m4a", "movie.mkv.mp4", "video")) {
            assertFalse(prefersCompatibilityFor(name), name)
        }
    }
}
