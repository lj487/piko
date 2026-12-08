package dev.piko.ui.ios

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosVlcPolicyTest {
    @Test fun legacyExtensions() {
        for (name in listOf("a.MKV", "a.webm", "a.avi", "a.wmv", "a.flv", "a.rm", "a.rmvb", "a.vob")) {
            assertTrue(prefersIosVlc(name), name)
        }
    }

    @Test fun nativeExtensions() {
        for (name in listOf("a.mp4", "a.mov", "a.m4v", "a.ts", "a.m2ts", "a.mkv.mp4", "unknown")) {
            assertFalse(prefersIosVlc(name), name)
        }
    }

    @Test fun fallbackOnlyOnFormatFailures() {
        assertTrue(isIosVlcFallbackError("AVFoundationErrorDomain", -11833))
        assertTrue(isIosVlcFallbackError("AVFoundationErrorDomain", -11828))
        assertFalse(isIosVlcFallbackError("NSURLErrorDomain", -1009))
        assertFalse(isIosVlcFallbackError("AVFoundationErrorDomain", -11800))
        assertFalse(isIosVlcFallbackError(null, -11833))
    }
}
