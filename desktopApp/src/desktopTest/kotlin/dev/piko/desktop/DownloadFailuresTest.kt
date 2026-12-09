package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadFailuresTest {
    @Test fun distinguishesDnsAndUnreachable() {
        kotlin.test.assertEquals("dns_resolution", DownloadFailures.classify("Unable to resolve host example.invalid").code)
        kotlin.test.assertEquals("network_unreachable", DownloadFailures.classify("Network is unreachable: getsockopt").code)
    }

    @Test fun classifiesServicePressureWithoutGenericNetworkRetry() {
        val error = IllegalStateException("network timeout", IllegalStateException("PikPak error_code=-1 (http=503)"))
        assertEquals(DownloadFailures.Info("server_busy", "server_unavailable"), DownloadFailures.fromThrowable(error))
        assertEquals(DownloadFailures.Info("transport_stall", "body_stall"), DownloadFailures.classify("BodyStall: timeout"))
        assertEquals(DownloadFailures.Info("rate_limit", "rate_limited"), DownloadFailures.classify("HTTP 429"))
    }

    @Test fun classifiesNestedCauseWithoutExposingSecrets() {
        val error = IllegalStateException("download interrupted", IllegalStateException("captcha_invalid secret=private"))
        assertEquals(DownloadFailures.Info("auth", "captcha_invalid"), DownloadFailures.fromThrowable(error))
        assertEquals(DownloadFailures.Info("network", "timeout"), DownloadFailures.classify("TLS handshake timeout"))
        assertEquals(DownloadFailures.Info("failed", "unknown"), DownloadFailures.classify("https://example.invalid/401-file"))
    }
}
