package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JasnaDownloadHandshakeTest {
    private val instance = "a".repeat(32)
    private val other = "b".repeat(32)
    private val nonce = "c".repeat(32)
    private val request = JasnaDownloadBridge.Request(
        version = 1, key = "d".repeat(64), fileId = "file", parentId = "parent",
        libraryId = "library", gcid = "e".repeat(40), size = 42, active = true,
        requestId = nonce, instanceId = instance,
    )

    @Test fun rejectsPartialHandshakeAndWrongProcess() {
        assertTrue(JasnaDownloadBridge.valid(request, request.key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(instanceId = ""), request.key))
        assertFalse(JasnaDownloadBridge.valid(request.copy(requestId = "bad"), request.key))
        assertFalse(JasnaDownloadBridge.belongsToInstance(request, other))
        assertTrue(JasnaDownloadBridge.belongsToInstance(request, instance))
        assertTrue(JasnaDownloadBridge.belongsToInstance(request.copy(requestId = "", instanceId = ""), other))
    }

    @Test fun retryRequiresSameRequestSeriesAndProcess() {
        assertTrue(JasnaDownloadBridge.sameAttemptSeries(request, nonce, instance, instance))
        assertFalse(JasnaDownloadBridge.sameAttemptSeries(request, other, instance, instance))
        assertFalse(JasnaDownloadBridge.sameAttemptSeries(request, nonce, other, instance))
    }
}
