package dev.piko.desktop

import dev.piko.shared.log.PikoLog
import dev.piko.download.DownloadControl
import dev.piko.download.DownloadStatus
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.download.DownloadTask
import dev.piko.shared.upload.isUploading
import dev.piko.ui.PikoServices
import io.github.nihildigit.pikpak.FileStat
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Opt-in, same-machine Jasna handoff. No HTTP server, credentials, arbitrary
 * target paths, or second PikPak client. The desktop queue owns all downloads.
 */
internal object JasnaDownloadBridge {
    private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val keyPattern = Regex("[a-f0-9]{64}")
    private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
    private val hashPattern = Regex("[A-Fa-f0-9]{40}")
    private const val leaseMillis = 35_000L
    private const val protocol = 1
    private val noncePattern = Regex("[a-f0-9]{32}")
    // New per desktop process; old receipts cannot acknowledge a new process.
    private val instanceId = UUID.randomUUID().toString().replace("-", "")

    @Serializable
    internal data class Request(
        val version: Int, val key: String, val fileId: String, val parentId: String,
        val libraryId: String, val gcid: String, val size: Long,
        val active: Boolean, val attempt: Int = 0,
        val generation: String = "", val autoResume: Boolean = false,
        val requestId: String = "", val instanceId: String = "",
    )

    @Serializable
    internal data class Status(
        val version: Int = protocol, val key: String, val attempt: Int,
        val state: String, val done: Long = 0, val total: Long = 0,
        val speed: Long = 0, val fileName: String = "", val reason: String = "",
        val detail: String = "", val generation: String = "",
        val requestId: String = "", val instanceId: String = "",
        val origin: String = "", val retryAfterSeconds: Long = 0,
    )

    @Serializable
    internal data class Ready(val instanceId: String, val version: Int = protocol, val serviceWait: Boolean = false)

    internal fun valid(request: Request, key: String): Boolean =
        request.version == protocol && keyPattern.matches(key) && request.key == key &&
            idPattern.matches(request.fileId) && idPattern.matches(request.libraryId) &&
            (request.parentId.isEmpty() || idPattern.matches(request.parentId)) &&
            hashPattern.matches(request.gcid) && request.size > 0 && request.attempt in 0..1 &&
            (request.generation.isEmpty() || Regex("[a-f0-9]{32}").matches(request.generation)) &&
            ((request.requestId.isEmpty() && request.instanceId.isEmpty()) ||
                (noncePattern.matches(request.requestId) && noncePattern.matches(request.instanceId)))

    internal fun belongsToInstance(request: Request, current: String): Boolean =
        request.instanceId.isEmpty() || request.instanceId == current

    internal fun sameAttemptSeries(request: Request, previousRequestId: String, previousInstanceId: String, current: String): Boolean =
        request.requestId.isEmpty() || (request.requestId == previousRequestId && previousInstanceId == current)

    internal fun leaseIsLive(request: Request, enabled: Boolean, current: String, ageMillis: Long): Boolean =
        enabled && request.active && belongsToInstance(request, current) && ageMillis in 0..leaseMillis

    internal fun sameActiveRequest(original: Request, latest: Request): Boolean =
        latest.active && original == latest

    internal fun category(message: String?): String = DownloadFailures.classify(message).category

    private fun failure(task: DownloadTask) =
        DownloadFailures.fromCode(task.failureCode)?.takeUnless { it.code == "unknown" } ?: DownloadFailures.classify(task.errorMessage)

    fun start(services: PikoServices) {
        val root = Path.of(System.getenv("PIKO_BATCH_ROOT") ?: "D:\\jasna\\batches")
            .toAbsolutePath().normalize().resolve(".piko-bridge")
        PikoLog.i("JasnaBridge", "Download bridge initialized")
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var lastState = ""
            fun state(value: String) {
                if (lastState != value) {
                    PikoLog.i("JasnaBridge", "Download bridge: $value")
                    lastState = value
                }
            }
            while (isActive) {
                try {
                    if (Files.isDirectory(root) && Files.isRegularFile(root.resolve("enabled"))) {
                        FileChannel.open(root.resolve("bridge.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                            val lock = channel.tryLock()
                            if (lock == null) state("waiting for lock")
                            else lock.use {
                                state("lock acquired")
                                serve(root.toRealPath(), services)
                            }
                        }
                    } else state("waiting for enabled directory")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    state("startup/loop failure: ${e.javaClass.simpleName}")
                }
                delay(2_000)
            }
        }
    }

    private suspend fun serve(root: Path, services: PikoServices) = coroutineScope {
        val jobs = root.resolve("jobs")
        Files.createDirectories(jobs)
        require(jobs.toRealPath().parent == root)
        val heartbeat = launch {
            var failures = 0
            while (isActive) {
                if (Files.isRegularFile(root.resolve("enabled"))) {
                    runCatching { write(root.resolve("ready.json"), codec.encodeToString(Ready.serializer(), Ready(instanceId = instanceId, serviceWait =
                        (services.downloadManager as? PikoDownloadCoordinator)?.bridgeRecoveryEnabled() == true))) }.onSuccess {
                        if (failures != 0) PikoLog.i("JasnaBridge", "Heartbeat recovered")
                        failures = 0
                    }.onFailure { e ->
                        failures++
                        if (failures == 1) PikoLog.w("JasnaBridge", "Heartbeat write failed: ${e.javaClass.simpleName}")
                        if (failures >= 15) throw java.io.IOException("Bridge heartbeat failed repeatedly")
                    }
                }
                delay(2_000)
            }
        }
        try {
            while (isActive) {
                val enabled = Files.isRegularFile(root.resolve("enabled"))
                val dirs = Files.list(jobs).use { stream -> stream.filter { Files.isDirectory(it) }.toList() }
                // Only the Windows opt-in bridge shares verified listings within this scan.
                val listings = mutableMapOf<Pair<Any, String>, List<FileStat>>()
                for (dir in dirs) {
                    if (!keyPattern.matches(dir.fileName.toString())) continue
                    try {
                        if (dir.toRealPath().parent != jobs) continue
                        if (withTimeoutOrNull(30_000) { process(dir, enabled, services, listings); true } != true)
                            PikoLog.w("JasnaBridge", "Download bridge request timed out")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        PikoLog.w("JasnaBridge", "Download bridge request: ${e.javaClass.simpleName}")
                    }
                }
                delay(1_000)
            }
        } finally {
            heartbeat.cancel()
            runCatching { Files.deleteIfExists(root.resolve("ready.json")) }
        }
    }

    private suspend fun process(dir: Path, enabled: Boolean, services: PikoServices,
                                listings: MutableMap<Pair<Any, String>, List<FileStat>>) {
        val requestPath = dir.resolve("request.json")
        if (!Files.isRegularFile(requestPath) || Files.isSymbolicLink(requestPath) || Files.size(requestPath) > 16_384) return
        val request = codec.decodeFromString(Request.serializer(), Files.readString(requestPath))
        if (!valid(request, dir.fileName.toString())) return
        val statusPath = dir.resolve("status.json")
        val previous = if (Files.isRegularFile(statusPath) && Files.size(statusPath) <= 16_384)
            runCatching { codec.decodeFromString(Status.serializer(), Files.readString(statusPath)) }.getOrNull()
                ?.takeIf { it.key == request.key && it.version == protocol } else null
        val target = dir.resolve("files")
        Files.createDirectories(target)
        if (target.toRealPath().parent != dir.toRealPath()) return
        val manager = services.downloadManager as? PikoDownloadCoordinator ?: return
        val autoRecovery = manager.bridgeRecoveryEnabled() && request.autoResume && request.generation.isNotEmpty()
        fun matches(t: DownloadTask): Boolean =
            t.fileId == request.fileId && t.gcid.equals(request.gcid, true) &&
                t.totalBytes == request.size && !t.isSegment && t.mediaId == null &&
                t.quality == null && t.qualityCap == 0 &&
                t.targetDirectory?.let { runCatching { Path.of(it).toAbsolutePath().normalize() == target }.getOrDefault(false) } == true

        fun publish(state: String, task: DownloadTask? = null, reason: String = "", name: String = "", detail: String = "", refresh: Boolean = true, origin: String = "", retryAfterSeconds: Long = 0) {
            val status = Status(key = request.key, attempt = request.attempt, state = state,
                done = task?.downloadedBytes?.coerceIn(0, request.size) ?: 0,
                total = request.size, speed = task?.speedBytesPerSec?.coerceAtLeast(0) ?: 0,
                fileName = name, reason = reason, detail = detail, generation = request.generation,
                requestId = request.requestId, instanceId = instanceId,
                origin = origin, retryAfterSeconds = retryAfterSeconds)
            if (refresh || previous != status) write(statusPath, codec.encodeToString(Status.serializer(), status))
        }

        fun publishServiceWait(info: DownloadFailures.Info, task: DownloadTask? = null, origin: String = "local_cooldown") {
            publish("service_wait", task, info.category, detail = info.code, origin = origin,
                retryAfterSeconds = manager.bridgeRecoveryDelaySeconds().coerceAtLeast(1))
        }

        fun publishCompleted(task: DownloadTask, refresh: Boolean = true) {
            val file = runCatching { Path.of(task.destinationPath).toRealPath() }.getOrNull()
            if (file == null || file.parent != target.toRealPath() || !Files.isRegularFile(file) || Files.size(file) != request.size) {
                // An imported file may already have been moved out of the handoff directory.
                if (refresh || previous?.state != "complete") publish("failed", task, "verification", refresh = refresh)
            } else {
                if (autoRecovery) manager.finishBridgeProbe(request.key, true)
                publish("complete", task, name = file.fileName.toString(), refresh = refresh)
            }
        }

        val tasks = manager.tasks.value.values.filter(::matches)
        val live = leaseIsLive(request, enabled, instanceId,
            System.currentTimeMillis() - Files.getLastModifiedTime(requestPath).toMillis())
        if (!live) {
            if (autoRecovery) manager.finishBridgeProbe(request.key, false)
            val account = services.clientManager.currentClient.value?.account
            val paused = tasks.filter { account != null && it.account == account && DownloadControl.canBridgePause(it) }
                .filter { manager.pauseBridgeDownload(it.taskId) }
            if (paused.isNotEmpty()) {
                manager.flushPersistence()
                publish("lease_paused", manager.tasks.value[paused.first().taskId] ?: paused.first(), reason = "lease")
            }
            // Explicit Piko controls own the transfer until the user changes it;
            // an expired Jasna lease cannot repeatedly pause a manual start.
            // Reflect local progress even without a lease, but never start any work.
            if (enabled && paused.isEmpty() && account != null && tasks.size == 1) {
                val task = tasks.single().takeIf { it.account == account }
                if (task != null) when (task.status) {
                    DownloadStatus.COMPLETED -> publishCompleted(task, refresh = false)
                    DownloadStatus.FAILED -> {
                        val error = failure(task)
                        publish("failed", task, error.category, detail = error.code, refresh = false)
                    }
                    DownloadStatus.PAUSED -> {
                        val pressure = DownloadFailures.fromCode(task.controlSource)?.takeIf {
                            it.category in setOf("server_busy", "rate_limit", "transport_stall")
                        }
                        if (pressure != null) publish("paused", task, pressure.category, detail = pressure.code, refresh = false)
                        else if (task.controlSource == DownloadControl.USER) publish("paused", task, "user", refresh = false)
                    }
                    DownloadStatus.DOWNLOADING -> if (task.controlSource == DownloadControl.USER) publish("downloading", task, refresh = false)
                    DownloadStatus.PENDING -> if (task.controlSource == DownloadControl.USER) publish("queued", task, refresh = false)
                }
            }
            return
        }
        val client = services.clientManager.currentClient.value
        if (client == null) {
            publish("waiting_login")
            return
        }
        val matching = tasks.filter { it.account == client.account }
        if (matching.size > 1 || (tasks.isNotEmpty() && matching.isEmpty())) {
            publish("identity_mismatch")
            return
        }
        val task = matching.singleOrNull()
        if (task != null) {
            when (task.status) {
                DownloadStatus.COMPLETED -> publishCompleted(task)
                DownloadStatus.FAILED -> {
                    val failure = failure(task)
                    if (autoRecovery && DownloadControl.canBridgePressureResume(task)) {
                        if (manager.claimBridgeProbe(request.key) && manager.startBridgeRecoveryDownload(task.taskId)) {
                            publish("queued", task)
                        } else {
                            publishServiceWait(failure, task)
                        }
                    } else if (previous != null && previous.attempt < request.attempt &&
                        sameAttemptSeries(request, previous.requestId, previous.instanceId, instanceId) && failure.category == "network" &&
                        manager.startBridgeDownload(task.taskId)) {
                        publish("queued", task)
                    } else {
                        publish("failed", task, failure.category, detail = failure.code)
                    }
                }
                DownloadStatus.PAUSED -> {
                    val pressure = DownloadFailures.fromCode(task.controlSource)?.takeIf {
                        it.category in setOf("server_busy", "rate_limit", "transport_stall")
                    }
                    if (pressure != null) {
                        if (autoRecovery && DownloadControl.canBridgePressureResume(task)) {
                            if (manager.claimBridgeProbe(request.key) && manager.startBridgeRecoveryDownload(task.taskId)) {
                                publish("queued", task)
                            } else {
                                publishServiceWait(pressure, task)
                            }
                        } else publish("paused", task, pressure.category, detail = pressure.code)
                    } else if (previous?.state == "lease_paused" && task.controlSource == DownloadControl.LEASE &&
                        manager.startBridgeDownload(task.taskId)) {
                        publish("queued", task)
                    } else {
                        publish("paused", task, reason = if (task.controlSource == DownloadControl.USER) "user" else "paused")
                    }
                }
                DownloadStatus.DOWNLOADING -> {
                    if (autoRecovery && previous != null && task.downloadedBytes > previous.done) manager.finishBridgeProbe(request.key, true)
                    publish("downloading", task)
                }
                DownloadStatus.PENDING -> publish("queued", task)
            }
            return
        }
        // A pressure hold also blocks new bridge metadata requests for this account.
        val hold = DownloadFailures.fromCode(manager.bridgePressureReason())
        if (hold != null) {
            if (autoRecovery) publishServiceWait(hold) else publish("metadata_error", reason = hold.category, detail = hold.code)
            return
        }
        // The desktop task store restores asynchronously. A short debounce
        // avoids enqueuing repeatedly while its own persisted queue loads.
        if (previous?.state == "queued" &&
            Files.getLastModifiedTime(statusPath).toMillis() > System.currentTimeMillis() - 15_000) return
        // Bound repeated metadata requests without deleting the existing task or cache.
        if (previous?.state == "metadata_error" && previous.attempt == request.attempt &&
            sameAttemptSeries(request, previous.requestId, previous.instanceId, instanceId) &&
            (!autoRecovery || previous.generation == request.generation) &&
            Files.getLastModifiedTime(statusPath).toMillis() > System.currentTimeMillis() -
                (if (previous.reason in setOf("server_busy", "rate_limit", "transport_stall")) 120_000L else 30_000L)) return
        if (autoRecovery && !manager.claimBridgeProbe(request.key)) {
            publishServiceWait(DownloadFailures.classify("server_unavailable"), origin = "recovery_probe")
            return
        }
        suspend fun listing(parent: String): List<FileStat> {
            val cacheKey = Pair<Any, String>(client, parent)
            if (autoRecovery) listings[cacheKey]?.let { return it }
            val files = services.driveRepository.listAllFiles(parent).getOrThrow().toList()
            if (autoRecovery && services.clientManager.currentClient.value === client) listings[cacheKey] = files
            return files
        }
        var lookupFailure = DownloadFailures.classify("timeout")
        val lookup = try {
            withTimeoutOrNull(15_000) {
                val library = listing("")
                if (library.none { it.id == request.libraryId && it.isFolder }) return@withTimeoutOrNull Pair(false, null)
                val listing = if (request.parentId.isEmpty()) library
                    else listing(request.parentId)
                Pair(true, listing.singleOrNull { it.id == request.fileId && !it.isFolder && !it.isUploading &&
                    it.hash.equals(request.gcid, true) && it.sizeBytes == request.size })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lookupFailure = DownloadFailures.fromThrowable(e)
            manager.recordBridgeMetadataFailure(lookupFailure.code)
            PikoLog.w("JasnaBridge", "Download metadata lookup failed", e)
            null
        }
        if (lookup == null) {
            if (autoRecovery) manager.finishBridgeProbe(request.key, false)
            if (autoRecovery && lookupFailure.category in setOf("server_busy", "rate_limit", "transport_stall")) {
                publishServiceWait(lookupFailure, origin = "network_error")
            } else publish("metadata_error", reason = lookupFailure.category, detail = lookupFailure.code)
            return
        }
        if (autoRecovery) manager.finishBridgeProbe(request.key, true)
        val file = lookup.second
        if (!lookup.first || file == null || services.clientManager.currentClient.value !== client) {
            publish("identity_mismatch")
            return
        }
        if (!Files.isRegularFile(rootMarker(dir)) || !Files.isRegularFile(requestPath) ||
            System.currentTimeMillis() - Files.getLastModifiedTime(requestPath).toMillis() !in 0..leaseMillis) return
        val latest = codec.decodeFromString(Request.serializer(), Files.readString(requestPath))
        if (!sameActiveRequest(request, latest)) return
        // maxHeight = 0 means original bytes, irrespective of UI preferences.
        manager.enqueueFiles(listOf(file), maxHeight = 0, targetDirectory = target.toString())
        publish("queued")
    }

    private fun rootMarker(dir: Path): Path = dir.parent.parent.resolve("enabled")

    private fun write(path: Path, content: String) {
        val temp = Files.createTempFile(path.parent, ".bridge-", ".tmp")
        try {
            Files.writeString(temp, content)
            for (attempt in 0..4) {
                try {
                    Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    return
                } catch (e: java.nio.file.FileSystemException) {
                    if (attempt == 4) throw e
                    Thread.sleep(25L * (attempt + 1))
                }
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
