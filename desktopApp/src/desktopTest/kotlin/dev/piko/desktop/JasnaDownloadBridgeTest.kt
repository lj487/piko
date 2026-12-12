package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class JasnaDownloadBridgeTest {
    private val key = "a".repeat(64)
    private val request = JasnaDownloadBridge.Request(1, key, "file", "parent", "library", "A".repeat(40), 123L, true)

    @Test fun validatesProtocolAndIdentity() {
        assertTrue(JasnaDownloadBridge.valid(request, key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(fileId = "../secret"), key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(gcid = "bad"), key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(size = 0), key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(attempt = 2), key))
        assertFalse(JasnaDownloadBridge.valid(request, "b".repeat(64)))
    }

    @Test fun classifiesWithoutReturningSensitiveErrorText() {
        assertEquals("quota", JasnaDownloadBridge.category("CONNECTED_APPS_QUOTA_EXCEEDED"))
        assertEquals("network", JasnaDownloadBridge.category("TLS handshake timeout"))
        assertEquals("auth", JasnaDownloadBridge.category("HTTP 401"))
        assertEquals("failed", JasnaDownloadBridge.category("unrecognized response"))
        assertEquals("auth", JasnaDownloadBridge.category("captcha_invalid: result:review"))
        assertEquals("auth", JasnaDownloadBridge.category("unauthenticated"))
        assertEquals("rate_limit", JasnaDownloadBridge.category("HTTP 429"))
        assertEquals("disk", JasnaDownloadBridge.category("AccessDeniedException"))
        assertEquals("verification", JasnaDownloadBridge.category("HTTP 416"))
        assertEquals("server_busy", JasnaDownloadBridge.category("http=503"))
        assertEquals("transport_stall", JasnaDownloadBridge.category("BodyStall"))
    }

    @Test fun acceptsFreshGenerationAndLegacyRequests() {
        assertTrue(JasnaDownloadBridge.valid(request, key))
        assertTrue(JasnaDownloadBridge.valid(request.copy(generation = "1".repeat(32), autoResume = true), key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(generation = "../invalid", autoResume = true), key))
    }
}
