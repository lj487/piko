package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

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

    @Test fun leaseExpiryClockSkewRevocationAndRestart() {
        with(JasnaDownloadBridge) {
            assertTrue(leaseIsLive(request, true, instance, 0))
            assertTrue(leaseIsLive(request, true, instance, 35_000))
            assertFalse(leaseIsLive(request, true, instance, 35_001))
            assertFalse(leaseIsLive(request, true, instance, -1))
            assertFalse(leaseIsLive(request.copy(active = false), true, instance, 100))
            assertFalse(leaseIsLive(request, false, instance, 100))
            assertFalse(leaseIsLive(request, true, other, 100))
        }
    }

    @Test fun latestRequestMustStillMatchAfterMetadataLookup() {
        with(JasnaDownloadBridge) {
            assertTrue(sameActiveRequest(request, request.copy()))
            assertFalse(sameActiveRequest(request, request.copy(active = false)))
            assertFalse(sameActiveRequest(request, request.copy(requestId = other)))
            assertFalse(sameActiveRequest(request, request.copy(instanceId = other)))
            assertFalse(sameActiveRequest(request, request.copy(attempt = 1)))
            assertFalse(sameActiveRequest(request, request.copy(gcid = "f".repeat(40))))
            assertFalse(sameActiveRequest(request, request.copy(parentId = "other")))
            assertFalse(sameActiveRequest(request, request.copy(libraryId = "other")))
        }
    }

    @Test fun generationAndProcessMustBothMatchAfterLookup() {
        val original = request.copy(generation = other, autoResume = true)
        with(JasnaDownloadBridge) {
            assertTrue(valid(original, original.key))
            assertFalse(valid(original.copy(generation = "invalid"), original.key))
            assertFalse(sameActiveRequest(original, original.copy(generation = nonce)))
            assertFalse(sameActiveRequest(original, original.copy(instanceId = other)))
            assertTrue(sameActiveRequest(original, original.copy()))
        }
    }

    @Test fun serializationKeepsLegacyAndHandshakeFields() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = json.encodeToString(JasnaDownloadBridge.Request.serializer(), request)
        assertEquals(request, json.decodeFromString(JasnaDownloadBridge.Request.serializer(), encoded))
        val legacy = """{"version":1,"key":"${request.key}","fileId":"file","parentId":"parent","libraryId":"library","gcid":"${request.gcid}","size":42,"active":true}"""
        val old = json.decodeFromString(JasnaDownloadBridge.Request.serializer(), legacy)
        assertTrue(JasnaDownloadBridge.valid(old, request.key))
        assertEquals("", old.requestId)
        assertEquals("", old.instanceId)
        val status = JasnaDownloadBridge.Status(key = request.key, attempt = 1, state = "failed",
            reason = "network", detail = "dns_resolution", requestId = nonce, instanceId = instance)
        assertEquals(status, json.decodeFromString(JasnaDownloadBridge.Status.serializer(),
            json.encodeToString(JasnaDownloadBridge.Status.serializer(), status)))
        val oldStatus = json.decodeFromString(JasnaDownloadBridge.Status.serializer(),
            """{"version":1,"key":"${request.key}","attempt":0,"state":"failed"}""")
        assertEquals("", oldStatus.requestId)
        assertEquals("", oldStatus.instanceId)
        val ready = JasnaDownloadBridge.Ready(instanceId = instance)
        assertEquals(ready, json.decodeFromString(JasnaDownloadBridge.Ready.serializer(),
            json.encodeToString(JasnaDownloadBridge.Ready.serializer(), ready)))
    }
}
