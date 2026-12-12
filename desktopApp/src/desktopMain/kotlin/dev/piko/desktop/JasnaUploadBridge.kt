package dev.piko.desktop

import dev.piko.shared.log.PikoLog
import dev.piko.shared.upload.UploadStatus
import dev.piko.shared.upload.UploadTask
import dev.piko.ui.PikoServices
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong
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

/** Same-user opt-in upload handoff, separate from the download protocol. */
internal object JasnaUploadBridge {
    private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val keyPattern = Regex("[a-f0-9]{64}")
    private val batchPattern = Regex("[0-9]{8}-[0-9]{6}-[a-f0-9]{8}")
    private val namePattern = Regex("jasna-[a-f0-9]{24}\\.[A-Za-z0-9]{1,10}")
    private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
    private const val leaseMs = 120_000L
    private const val scanTimeoutMs = 25_000L
    private const val TAG = "JasnaUploadBridge"

    internal fun shouldResume(autoPaused: Boolean?, previousState: String?): Boolean =
        autoPaused ?: (previousState == "accepted" || previousState == "lease_paused")

    @Serializable
    internal data class Request(
        val version: Int, val key: String, val batch: String, val row: Int,
        val source: String, val name: String, val staging: String, val libraryId: String,
        val gcid: String, val size: Long, val active: Boolean, val attempt: Int = 0,
    )

    @Serializable
    private data class Status(
        val version: Int = 1, val key: String, val attempt: Int,
        val state: String, val done: Long = 0, val total: Long = 0,
        val speed: Long = 0, val fileId: String = "", val reason: String = "",
    )

    internal fun valid(r: Request, key: String): Boolean =
        r.version == 1 && r.key == key && keyPattern.matches(key) &&
            batchPattern.matches(r.batch) && r.row in 1..999999 &&
            namePattern.matches(r.name) && idPattern.matches(r.staging) && idPattern.matches(r.libraryId) &&
            Regex("[A-Fa-f0-9]{40}").matches(r.gcid) && r.size > 0 && r.attempt in 0..1 &&
            r.source.split('/').let { parts -> parts.size == 3 && parts[0] == "output" &&
                parts[1] == r.row.toString().padStart(4, '0') &&
                parts[2].isNotBlank() && parts[2] !in setOf(".", "..") &&
                parts[2].none { it == '\\' || it == ':' || it == '\u0000' } }

    fun start(services: PikoServices) {
        val root = Path.of(System.getenv("PIKO_BATCH_ROOT") ?: "D:\\jasna\\batches")
            .toAbsolutePath().normalize().resolve(".piko-bridge")
        PikoLog.i(TAG, "Upload bridge initialized")
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var lastState = ""
            fun state(value: String) {
                if (lastState != value) {
                    PikoLog.i(TAG, "Upload bridge: $value")
                    lastState = value
                }
            }
            while (isActive) {
                try {
                    if (Files.isDirectory(root) && Files.isRegularFile(root.resolve("enabled"))) {
                        FileChannel.open(root.resolve("upload.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                            val lock = channel.tryLock()
                            if (lock == null) state("waiting for lock")
                            else lock.use {
                                state("lock acquired")
                                serve(root.toRealPath(), services)
                            }
                        }
                    } else state("waiting for enabled directory")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { state("startup/loop failure: ${e.javaClass.simpleName}") }
                delay(2_000)
            }
        }
    }

    private suspend fun serve(root: Path, services: PikoServices) = coroutineScope {
        val jobs = root.resolve("uploads")
        Files.createDirectories(jobs)
        require(jobs.toRealPath().parent == root)
        val ready = root.resolve("upload-ready.json")
        val lastScan = AtomicLong(System.nanoTime())
        val heartbeat = launch {
            var failures = 0
            while (isActive) {
                if (Files.isRegularFile(root.resolve("enabled")))
                    runCatching { write(ready, "{\"version\":1,\"scanAgeMs\":${(System.nanoTime() - lastScan.get()) / 1_000_000L}}") }.onSuccess {
                        if (failures != 0) PikoLog.i(TAG, "Heartbeat recovered")
                        failures = 0
                    }.onFailure { e ->
                        failures++
                        if (failures == 1) PikoLog.w(TAG, "Heartbeat write failed: ${e.javaClass.simpleName}")
                        if (failures >= 15) throw java.io.IOException("Bridge heartbeat failed repeatedly")
                    }
                delay(2_000)
            }
        }
        try {
            while (isActive) {
                val enabled = Files.isRegularFile(root.resolve("enabled"))
                val dirs = Files.list(jobs).use { stream -> stream.filter { Files.isDirectory(it) }.toList() }
                // Bound concurrent metadata/persistence work. One slow request
                // must not hold up every other upload or the scan heartbeat.
                val manager = services.uploadManager
                val pending = dirs.filter { dir ->
                    keyPattern.matches(dir.fileName.toString()) &&
                        (fresh(dir.resolve("request.json")) ||
                            manager.tasks.value["jasna-" + dir.fileName.toString()]?.status?.isActive == true)
                }
                for (chunk in pending.chunked(4)) {
                    coroutineScope {
                        chunk.forEach { dir ->
                            launch {
                                try {
                                    if (dir.toRealPath().parent == jobs &&
                                        withTimeoutOrNull(scanTimeoutMs) { process(root, dir, enabled, services); true } != true) {
                                        PikoLog.w(TAG, "Upload bridge request timed out")
                                    }
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { PikoLog.w(TAG, "Upload bridge request: ${e.javaClass.simpleName}") }
                                finally { lastScan.set(System.nanoTime()) }
                            }
                        }
                    }
                }
                // A deleted request must not leave an unowned running upload.
                manager.tasks.value.values.filter { it.expectedGcid != null && it.status.isActive }.forEach { task ->
                    val request = jobs.resolve(task.taskId.removePrefix("jasna-")).resolve("request.json")
                    if (!enabled || !fresh(request)) manager.pauseForBridge(task.taskId)
                }
                lastScan.set(System.nanoTime())
                delay(1_000)
            }
        } finally {
            heartbeat.cancel()
            runCatching { Files.deleteIfExists(ready) }
        }
    }

    private fun fresh(path: Path): Boolean = runCatching {
        Files.isRegularFile(path) && !Files.isSymbolicLink(path) &&
            System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis() in 0..leaseMs
    }.getOrDefault(false)

    private suspend fun process(root: Path, dir: Path, enabled: Boolean, services: PikoServices) {
        val path = dir.resolve("request.json")
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path) || Files.size(path) > 16_384) return
        val r = codec.decodeFromString(Request.serializer(), Files.readString(path))
        if (!valid(r, dir.fileName.toString())) return
        val statusPath = dir.resolve("status.json")
        val previous = if (Files.isRegularFile(statusPath) && Files.size(statusPath) <= 16_384)
            runCatching { codec.decodeFromString(Status.serializer(), Files.readString(statusPath)) }.getOrNull()
                ?.takeIf { it.key == r.key } else null
        val intent = dir.resolve("submitted")
        val id = "jasna-" + r.key
        val manager = services.uploadManager
        fun publish(state: String, task: UploadTask? = null, reason: String = "", fileId: String = "") {
            val status = Status(key = r.key, attempt = r.attempt, state = state,
                done = task?.processedBytes?.coerceIn(0, r.size) ?: 0,
                total = r.size, speed = task?.speedBytesPerSec?.coerceAtLeast(0) ?: 0,
                reason = reason, fileId = fileId)
            write(statusPath, codec.encodeToString(Status.serializer(), status))
        }
        val task = manager.tasks.value[id]
        if (!enabled || !r.active || !fresh(path)) {
            if (task?.status?.isActive == true) {
                manager.pauseForBridge(id)
                publish("lease_paused", task)
                withTimeoutOrNull(10_000) { manager.flushPersistence() }
            }
            return
        }
        val client = services.clientManager.currentClient.value ?: run { publish("waiting_login", task); return }
        if (manager.isRestoring.value) { publish("restoring"); return }
        // Do not consume the durable submission intent while the Viewer disallows file uploads.
        if (dev.piko.shared.viewer.ViewerMode.locked && task?.status != UploadStatus.COMPLETED) {
            if (task?.status?.isActive == true) manager.pauseForBridge(id)
            publish("paused", task, reason = "viewer_locked")
            return
        }
        val source = root.parent.resolve(r.batch).resolve(r.source).normalize()
        if (!source.startsWith(root.parent.resolve(r.batch).resolve("output")) ||
            !Files.isRegularFile(source) || Files.isSymbolicLink(source) ||
            source.toRealPath() != source || Files.size(source) != r.size) {
            if (task?.status?.isActive == true) manager.pause(id)
            publish("failed", reason = "verification")
            return
        }
        if (task != null) {
            if (task.account != client.account || task.parentId != r.staging || task.sourceUri != source.toString() ||
                task.fileName != r.name || task.size != r.size || !task.expectedGcid.equals(r.gcid, true)) {
                publish("identity_mismatch")
                return
            }
            when (task.status) {
                UploadStatus.COMPLETED -> publish("complete", task, fileId = task.fileId.orEmpty())
                UploadStatus.QUEUED -> publish("queued", task)
                UploadStatus.HASHING -> publish("hashing", task)
                UploadStatus.UPLOADING -> publish("uploading", task)
                UploadStatus.PAUSED -> {
                    if (shouldResume(task.bridgeAutoPaused, previous?.state)) {
                        manager.resumeForBridge(id, shouldResume(null, previous?.state))
                        publish(if (manager.tasks.value[id]?.status?.isActive == true) "queued" else "paused", task)
                    } else publish("paused", task)
                }
                UploadStatus.FAILED -> {
                    val category = JasnaDownloadBridge.category(task.errorMessage)
                    val reason = if (category == "network" && task.session == null && task.bridgeSubmissionRequested) "submission_unknown" else category
                    if (reason == "network" && previous?.attempt == 0 && r.attempt == 1) {
                        manager.resume(id)
                        publish("queued", task)
                    } else publish("failed", task, reason)
                }
            }
            return
        }
        // A recorded intent without a restored native task is ambiguous: never enqueue again.
        if (Files.exists(intent)) { publish("submission_unknown"); return }
        val validTarget = try {
            withTimeoutOrNull(15_000) {
                val roots = services.driveRepository.listAllFiles("").getOrThrow()
                if (roots.none { it.id == r.libraryId && it.isFolder && it.name == "_片库" } ||
                    roots.none { it.id == r.staging && it.isFolder && it.name == "_Jasna暂存" }) return@withTimeoutOrNull false
                val files = services.driveRepository.listAllFiles(r.staging).getOrThrow()
                val stem = r.name.substringBeforeLast('.')
                val suffix = r.name.substringAfterLast('.')
                files.none { it.name.equals(r.name, true) ||
                    Regex(Regex.escape(stem) + """(?:\s*[（(][1-9][0-9]*[）)])+\.""" + Regex.escape(suffix),
                        RegexOption.IGNORE_CASE).matches(it.name) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        if (validTarget == null) { publish("metadata_error"); return }
        if (!validTarget || services.clientManager.currentClient.value !== client) { publish("identity_mismatch"); return }
        if (!fresh(path) || !Files.isRegularFile(root.resolve("enabled")) ||
            codec.decodeFromString(Request.serializer(), Files.readString(path)) != r) return
        // Record before enqueue. If the process dies between these operations,
        // require reconciliation instead of silently creating a second task.
        Files.writeString(intent, id, StandardOpenOption.CREATE_NEW)
        if (manager.enqueueVerifiedLocal(id, client.account, source.toString(), r.staging, "_Jasna暂存",
                r.name, r.size, r.gcid)) {
            publish("accepted")
        } else publish("submission_unknown")
    }

    private fun write(path: Path, content: String) {
        val tmp = Files.createTempFile(path.parent, ".upload-", ".tmp")
        try {
            Files.writeString(tmp, content)
            for (attempt in 0..4) {
                try {
                    Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    return
                } catch (e: java.nio.file.FileSystemException) {
                    if (attempt == 4) throw e
                    Thread.sleep(25L * (attempt + 1))
                }
            }
        } finally { Files.deleteIfExists(tmp) }
    }
}
