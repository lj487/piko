package dev.piko.ui.ios

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosBackgroundTest {
    @Test
    fun expiringRefreshDoesNotCancelMaintenance() = runBlocking {
        withTimeout(5_000) {
            val refreshStarted = CompletableDeferred<Unit>()
            val refreshReply = CompletableDeferred<Boolean>()
            val maintenanceStarted = CompletableDeferred<Unit>()
            val finishMaintenance = CompletableDeferred<Unit>()
            val maintenanceReply = CompletableDeferred<Boolean>()
            val refresh = startIosBackgroundRun(this, 4_000, 1_000, signIn = {}, work = {
                refreshStarted.complete(Unit)
                awaitCancellation()
            }) { refreshReply.complete(it) }
            startIosBackgroundRun(this, 4_000, 1_000, signIn = {}, work = {
                maintenanceStarted.complete(Unit)
                finishMaintenance.await()
                true
            }) { maintenanceReply.complete(it) }
            refreshStarted.await()
            maintenanceStarted.await()
            refresh.cancel()
            assertFalse(refreshReply.await())
            assertFalse(maintenanceReply.isCompleted)
            finishMaintenance.complete(Unit)
            assertTrue(maintenanceReply.await())
        }
    }

    @Test
    fun signInTimeoutReportsFailureWithoutStartingWork() = runBlocking {
        val reply = CompletableDeferred<Boolean>()
        val started = CompletableDeferred<Unit>()
        startIosBackgroundRun(this, 1_000, 10, signIn = { awaitCancellation() }, work = {
            started.complete(Unit)
            true
        }) { reply.complete(it) }
        assertFalse(withTimeout(5_000) { reply.await() })
        assertFalse(started.isCompleted)
    }
}
