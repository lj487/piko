package dev.piko.download

import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadFailuresTest {
    @Test fun classifiesNestedCauseWithoutExposingSecrets() {
        val error = IllegalStateException("download interrupted", IllegalStateException("captcha_invalid secret=private"))
        assertEquals(DownloadFailures.Info("auth", "captcha_invalid"), DownloadFailures.fromThrowable(error))
        assertEquals(DownloadFailures.Info("network", "timeout"), DownloadFailures.classify("TLS handshake timeout"))
        assertEquals(DownloadFailures.Info("failed", "unknown"), DownloadFailures.classify("https://example.invalid/401-file"))
    }
}
