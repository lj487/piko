package dev.piko.shared.download

import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadControl
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.media.cache.PersistentFileStore
import dev.piko.shared.media.cache.PikoFileCachePool
import dev.piko.shared.media.cache.persistentFileStore
import dev.piko.shared.media.testing.FakePikPakCloud
import dev.piko.shared.smoke.DirectoryStorage
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadAttemptGenerationTest {
    private val blockSize = 256 * 1024

    @Test
    fun pauseThenImmediateResumeNeverLetsCancelledPredecessorOverwriteNewAttempt() = runPauseResumeRegression(false)

    @Test
    fun repeatedPauseResumeKeepsOriginalCleanupBarrier() = runPauseResumeRegression(true)

    private fun runPauseResumeRegression(repeatPause: Boolean) = smoke { scope ->
        val payload = ByteArray(blockSize * 2) { ((it * 7 + 1) % 251).toByte() }
        val attempt1InCdn = CompletableDeferred<Unit>()
        val holdAttempt1Cdn = CompletableDeferred<Unit>()
        val allowSecondAttempt = AtomicBoolean(false)
        val cdnCalls = AtomicInteger(0)

        val cloud = FakePikPakCloud(
            origin = payload,
            beforeCdnRange = {
                val n = cdnCalls.incrementAndGet()
                if (!allowSecondAttempt.get()) {
                    if (n == 1) attempt1InCdn.complete(Unit)
                    holdAttempt1Cdn.await()
                }
            },
        )
        val root = Files.createTempDirectory("piko-attempt-gen").toFile()
        val releasePredecessor = CompletableDeferred<Unit>()
        try {
            val coordinator = PikoDownloadCoordinator(
                clientProvider = cloud.provider,
                preferences = MemoryPreferences(),
                storage = DirectoryStorage(root),
                scope = scope,
            )

            val predecessorEnteredCatch = CompletableDeferred<Unit>()
            val cancelledAttempts = AtomicInteger(0)
            coordinator.taskExecutor.beforeCancellationPublish = { taskId, _ ->
                if (taskId == "f1" && cancelledAttempts.incrementAndGet() == 1) {
                    predecessorEnteredCatch.complete(Unit)
                    releasePredecessor.await()
                }
            }

            coordinator.enqueue(FileStat(id = "f1", name = "movie.mkv", size = payload.size.toString(), hash = "GCIDGEN0001"))
            withTimeout(5_000) { attempt1InCdn.await() }
            awaitUntil("first attempt is downloading") {
                coordinator.tasks.value["f1"]?.status == DownloadStatus.DOWNLOADING
            }

            // Pause attempt 1; it parks deterministically right before catch(CancellationException) publishes PAUSED.
            coordinator.pauseDownload("f1")
            withTimeout(5_000) { predecessorEnteredCatch.await() }
            assertEquals(DownloadStatus.PAUSED, coordinator.tasks.value["f1"]?.status)

            // Record every status transition after immediate Resume to verify attempt 1 never clobbers attempt 2.
            val statusesAfterResume = CopyOnWriteArrayList<DownloadStatus>()
            allowSecondAttempt.set(true)
            coordinator.startDownload("f1")
            assertTrue(coordinator.tasks.value["f1"]?.status in setOf(DownloadStatus.PENDING, DownloadStatus.DOWNLOADING),
                "Resume must synchronously leave PAUSED")
            // Attempt 2 must be claimed and active even while attempt 1 is still parked in catch(CancellationException).
            awaitUntil("second attempt claimed DOWNLOADING while predecessor is still exiting") {
                coordinator.tasks.value["f1"]?.status == DownloadStatus.DOWNLOADING &&
                    coordinator.taskExecutor.isJobActive("f1")
            }

            if (repeatPause) {
                // Attempt 2 is waiting on attempt 1; cancel it and claim attempt 3.
                coordinator.pauseDownload("f1")
                assertEquals(DownloadStatus.PAUSED, coordinator.tasks.value["f1"]?.status)
                coordinator.startDownload("f1")
                awaitUntil("third attempt claimed while original predecessor is still exiting") {
                    coordinator.tasks.value["f1"]?.status == DownloadStatus.DOWNLOADING &&
                        coordinator.taskExecutor.isJobActive("f1")
                }
                assertFalse(root.resolve("movie.mkv").exists(), "No successor may publish the file while the predecessor is held")
            }
            // Subscribe after the final synchronous resume transition; never record the pre-resume replay.
            val observer = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                coordinator.tasks.collect { map ->
                    map["f1"]?.status?.let { statusesAfterResume.add(it) }
                }
            }
            assertEquals(DownloadStatus.DOWNLOADING, coordinator.tasks.value["f1"]?.status)
            // Now let attempt 1 execute its CancellationException state publication and finally cleanup.
            holdAttempt1Cdn.complete(Unit)
            releasePredecessor.complete(Unit)

            awaitUntil("resumed attempt completes cleanly", 15_000) {
                coordinator.tasks.value["f1"]?.status == DownloadStatus.COMPLETED
            }
            observer.cancel()

            assertFalse(
                DownloadStatus.PAUSED in statusesAfterResume,
                "Cancelled predecessor must never overwrite resumed attempt status back to PAUSED: $statusesAfterResume",
            )
            assertContentEquals(payload, root.resolve("movie.mkv").readBytes())
        } finally {
            releasePredecessor.complete(Unit)
            holdAttempt1Cdn.complete(Unit)
            root.deleteRecursively()
        }
    }

    @Test
    fun pausingTaskFreesConcurrencySlotImmediatelyEvenWhileOldStoreFlushIsBlocked() = smoke { scope ->
        val payload = ByteArray(blockSize * 2) { ((it * 13 + 5) % 251).toByte() }
        val taskAInCdn = CompletableDeferred<Unit>()
        val holdTaskA = CompletableDeferred<Unit>()
        val allowTaskB = AtomicBoolean(false)

        val cloud = FakePikPakCloud(
            origin = payload,
            beforeCdnRange = {
                if (!allowTaskB.get()) {
                    taskAInCdn.complete(Unit)
                    holdTaskA.await()
                }
            },
        )
        val root = Files.createTempDirectory("piko-slot-free").toFile()
        val flushEntered = CompletableDeferred<Unit>()
        val releaseFlush = CompletableDeferred<Unit>()
        try {
            val client = cloud.provider.currentClient.value!!
            val keyA = PikoFileCachePool.identity(client.account, "GCIDSLOT_A", payload.size.toLong())
            val storage = DirectoryStorage(root)
            val customPool = PikoFileCachePool(
                scope = scope,
                nowMillis = { 1_000_000L },
                target = { storage.cacheTarget(it) },
                storeFactory = { path, key, size, storeScope, durable ->
                    val base = persistentFileStore(path, key, size, storeScope, durable)
                    if (key == keyA) {
                        object : PersistentFileStore by base {
                            override suspend fun flush() {
                                flushEntered.complete(Unit)
                                releaseFlush.await()
                                base.flush()
                            }
                        }
                    } else {
                        base
                    }
                },
            )
            val repository = PikoMediaRepository(cloud.provider).also { it.fileCachePool = customPool }
            val prefs = MemoryPreferences().apply { maxConcurrentDownloadsFlow.value = 1 }
            val coordinator = PikoDownloadCoordinator(
                clientProvider = cloud.provider,
                preferences = prefs,
                storage = storage,
                scope = scope,
                mediaRepository = repository,
            )

            coordinator.enqueueFiles(
                listOf(
                    FileStat(id = "fA", name = "alpha.mkv", size = payload.size.toString(), hash = "GCIDSLOT_A"),
                    FileStat(id = "fB", name = "beta.mkv", size = payload.size.toString(), hash = "GCIDSLOT_B"),
                ),
            )
            withTimeout(5_000) { taskAInCdn.await() }
            awaitUntil("fA downloading and fB pending") {
                coordinator.tasks.value["fA"]?.status == DownloadStatus.DOWNLOADING &&
                    coordinator.tasks.value["fB"]?.status == DownloadStatus.PENDING
            }

            // Pause fA -> fA enters lease.release() -> blocked inside SparseFileStore.flush().
            allowTaskB.set(true)
            coordinator.pauseDownload("fA")
            withTimeout(5_000) { flushEntered.await() }

            // While fA is still blocked inside flush(), fB MUST claim the freed concurrency slot and finish!
            awaitUntil("fB completes immediately without waiting on fA's flush", 10_000) {
                coordinator.tasks.value["fB"]?.status == DownloadStatus.COMPLETED
            }
            assertTrue(!releaseFlush.isCompleted, "fB completed while fA was still blocked in flush()")
            assertContentEquals(payload, root.resolve("beta.mkv").readBytes())
        } finally {
            releaseFlush.complete(Unit)
            holdTaskA.complete(Unit)
            root.deleteRecursively()
        }
    }

    @Test
    fun pressurePauseRecoveryPreservesManualOwnershipAndDoesNotStartDuringCooldown() = smoke { scope ->
        val payload = ByteArray(blockSize * 2) { ((it * 3 + 1) % 251).toByte() }
        val cooldown = AtomicBoolean(true)
        val cdnCalls = AtomicInteger(0)
        val cloud = FakePikPakCloud(
            origin = payload,
            beforeCdnRange = { cdnCalls.incrementAndGet() },
        )
        val root = Files.createTempDirectory("piko-pressure-attempt").toFile()
        try {
            val policy = object : DownloadPressurePolicy {
                override val automaticBridgeRecovery = true
                override fun holdReason(account: String): String? = if (cooldown.get()) "server_unavailable" else null
                override fun recordFailure(account: String, code: String?): String? = holdReason(account)
            }
            val coordinator = PikoDownloadCoordinator(
                clientProvider = cloud.provider,
                preferences = MemoryPreferences(),
                storage = DirectoryStorage(root),
                scope = scope,
                pressurePolicy = policy,
            )
            coordinator.enqueueFiles(
                listOf(
                    FileStat(id = "recover", name = "recover.mkv", size = payload.size.toString(), hash = "GCIDRECOVER"),
                    FileStat(id = "manual", name = "manual.mkv", size = payload.size.toString(), hash = "GCIDMANUAL"),
                ),
            )
            awaitUntil("both tasks pressure paused") {
                listOf("recover", "manual").all { id ->
                    coordinator.tasks.value[id]?.let {
                        it.status == DownloadStatus.PAUSED &&
                            it.controlSource == "server_unavailable" && it.pressureResumeBridge == true
                    } == true
                }
            }
            assertEquals(0, cdnCalls.get())
            assertFalse(coordinator.startBridgeRecoveryDownload("recover"), "cooldown must block recovery")
            coordinator.pauseDownload("manual")
            assertEquals(DownloadControl.USER, coordinator.tasks.value["manual"]?.controlSource)
            assertFalse(coordinator.startBridgeRecoveryDownload("manual"))
            cooldown.set(false)
            assertTrue(coordinator.startBridgeRecoveryDownload("recover"))
            assertFalse(coordinator.startBridgeRecoveryDownload("manual"))
            awaitUntil("bridge-owned task finishes", 15_000) {
                coordinator.tasks.value["recover"]?.status == DownloadStatus.COMPLETED
            }
            assertContentEquals(payload, root.resolve("recover.mkv").readBytes())
            assertEquals(DownloadStatus.PAUSED, coordinator.tasks.value["manual"]?.status)
            assertEquals(DownloadControl.USER, coordinator.tasks.value["manual"]?.controlSource)
            assertFalse(root.resolve("manual.mkv").exists())
        } finally {
            root.deleteRecursively()
        }
    }

}
