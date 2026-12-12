package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JasnaUploadBridgeTest {
    private val key = "a".repeat(64)
    private val request = JasnaUploadBridge.Request(1, key, "20261208-235837-cd911d1e", 7,
        "output/0007/source.mp4", "jasna-" + "b".repeat(24) + ".mp4",
        "staging", "library", "C".repeat(40), 100L, true)

    @Test fun onlySystemOrLegacyLeasePausesResume() {
        assertTrue(JasnaUploadBridge.shouldResume(true, "uploading"))
        assertTrue(JasnaUploadBridge.shouldResume(true, "waiting_login"))
        assertFalse(JasnaUploadBridge.shouldResume(false, "lease_paused"))
        assertFalse(JasnaUploadBridge.shouldResume(false, "accepted"))
        assertTrue(JasnaUploadBridge.shouldResume(null, "lease_paused"))
        assertFalse(JasnaUploadBridge.shouldResume(null, "paused"))
        assertFalse(JasnaUploadBridge.shouldResume(null, "uploading"))
    }

    @Test fun confinesRequestsToVerifiedOutput() {
        assertTrue(JasnaUploadBridge.valid(request, key))
        assertFalse(JasnaUploadBridge.valid(request.copy(source = "../private.mp4"), key))
        assertFalse(JasnaUploadBridge.valid(request.copy(source = "output/0007/.."), key))
        assertFalse(JasnaUploadBridge.valid(request.copy(source = "output/0008/source.mp4"), key))
        assertFalse(JasnaUploadBridge.valid(request.copy(batch = "../other"), key))
        assertFalse(JasnaUploadBridge.valid(request.copy(name = "arbitrary.mp4"), key))
        assertFalse(JasnaUploadBridge.valid(request.copy(gcid = "bad"), key))
        assertFalse(JasnaUploadBridge.valid(request.copy(attempt = 2), key))
    }
}
