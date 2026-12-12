package dev.piko.desktop

import dev.piko.download.DownloadControl
import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadTask
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopDownloadPressureTest {
    @Test fun cooldownIsAccountLocalAndDoesNotRetry() {
        var now = 0L
        val p = DesktopDownloadPressurePolicy { now }
        assertNull(p.recordFailure("a", "timeout"))
        assertEquals("server_unavailable", p.recordFailure("a", "server_unavailable"))
        assertEquals("server_unavailable", p.holdReason("a"))
        assertNull(p.holdReason("b"))
        now = 59_999L
        assertEquals("server_unavailable", p.holdReason("a"))
        now = 60_000L
        assertNull(p.holdReason("a"))
        assertEquals("body_stall", p.recordFailure("a", "body_stall"))
        now = 179_999L
        assertEquals("body_stall", p.holdReason("a"))
        now = 180_000L
        assertNull(p.holdReason("a"))
    }

    @Test fun manualAndPressureControlCannotBeOverriddenByLease() {
        val t = DownloadTask("task", "file", "sample.bin", "hash", 100L,
            downloadedBytes = 37L, status = DownloadStatus.DOWNLOADING)
        assertTrue(DownloadControl.canBridgePause(t))
        assertFalse(DownloadControl.canBridgePause(t.copy(controlSource = DownloadControl.USER)))
        assertFalse(DownloadControl.canBridgeResume(t.copy(status = DownloadStatus.PAUSED, controlSource = DownloadControl.USER)))
        assertFalse(DownloadControl.canBridgeResume(t.copy(status = DownloadStatus.PAUSED, controlSource = "server_unavailable")))
        assertTrue(DownloadControl.canBridgeResume(t.copy(status = DownloadStatus.PAUSED, controlSource = DownloadControl.LEASE)))
        assertEquals(37L, t.copy(status = DownloadStatus.PAUSED, controlSource = DownloadControl.LEASE).downloadedBytes)
    }

    @Test fun windowsBridgeProbeIsSingleFlightAndAccountScoped() {
        var now = 0L
        val p = DesktopDownloadPressurePolicy(automaticBridgeRecovery = true) { now }
        p.recordFailure("a", "server_unavailable")
        assertEquals(60L, p.recoveryDelaySeconds("a"))
        assertFalse(p.claimBridgeProbe("a", "one"))
        assertTrue(p.claimBridgeProbe("b", "other"))
        now = 60_000L
        assertTrue(p.claimBridgeProbe("a", "one"))
        assertFalse(p.claimBridgeProbe("a", "two"))
        assertTrue(p.claimBridgeProbe("a", "one"))
        p.recordFailure("a", "server_unavailable")
        assertEquals(120L, p.recoveryDelaySeconds("a"))
        now = 180_000L
        assertTrue(p.claimBridgeProbe("a", "two"))
        p.finishBridgeProbe("a", "two", true)
        assertEquals(0L, p.recoveryDelaySeconds("a"))
        assertTrue(p.claimBridgeProbe("a", "three"))
    }

    @Test fun pressureResumePreservesManualOwnershipAndPartialBytes() {
        val task = DownloadTask("task", "file", "sample.bin", "hash", 100L,
            downloadedBytes = 37L, status = DownloadStatus.PAUSED, controlSource = "server_unavailable")
        // Legacy pressure-paused records have no ownership flag. Only the validated, active
        // bridge request may request recovery; explicit user ownership remains protected.
        assertTrue(DownloadControl.canBridgePressureResume(task))
        assertFalse(DownloadControl.canBridgePressureResume(task.copy(pressureResumeBridge = false)))
        assertTrue(DownloadControl.canBridgePressureResume(task.copy(pressureResumeBridge = true)))
        assertFalse(DownloadControl.canBridgePressureResume(task.copy(pressureResumeBridge = true, controlSource = DownloadControl.USER)))
        assertTrue(DownloadControl.canBridgePressureResume(task.copy(status = DownloadStatus.FAILED,
            controlSource = DownloadControl.BRIDGE, failureCode = "server_unavailable")))
        assertFalse(DownloadControl.canBridgePressureResume(task.copy(status = DownloadStatus.FAILED,
            controlSource = DownloadControl.USER, failureCode = "server_unavailable")))
        assertFalse(DownloadControl.canBridgePressureResume(task.copy(status = DownloadStatus.FAILED,
            controlSource = DownloadControl.BRIDGE, failureCode = "quota_exceeded")))
        assertEquals(37L, task.downloadedBytes)
        val disabled = DesktopDownloadPressurePolicy(automaticBridgeRecovery = false)
        assertFalse(disabled.claimBridgeProbe("a", "one"))
    }
}
