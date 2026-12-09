package dev.piko.desktop

import dev.piko.shared.upload.UploadStatus
import dev.piko.shared.upload.UploadTask
import dev.piko.ui.PikoServices
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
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
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (isActive) {
                try {
                    if (Files.isDirectory(root) && Files.isRegularFile(root.resolve("enabled"))) {
                        FileChannel.open(root.resolve("upload.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                            channel.tryLock()?.use { serve(root.toRealPath(), services) }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Never leak session details. */ }
                delay(2_000)
            }
        }
    }

    private suspend fun serve(root: Path, services: PikoServices) = coroutineScope {
        val jobs = root.resolve("uploads")
        Files.createDirectories(jobs)
        require(jobs.toRealPath().parent == root)
        val ready = root.resolve("upload-ready.json")
        val heartbeat = launch {
            while (isActive) {
                if (Files.isRegularFile(root.resolve("enabled")))
                    runCatching { write(ready, "{\"version\":1}") }
                delay(2_000)
            }
        }
        try {
            while (isActive) {
                val enabled = Files.isRegularFile(root.resolve("enabled"))
                val dirs = Files.list(jobs).use { stream -> stream.filter { Files.isDirectory(it) }.toList() }
                for (dir in dirs) {
                    if (!keyPattern.matches(dir.fileName.toString())) continue
                    try {
                        if (dir.toRealPath().parent == jobs) process(root, dir, enabled, services)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Malformed handoffs are never submitted. */ }
                }
                // A deleted request must not leave an unowned running upload.
                val manager = services.uploadManager
                manager.tasks.value.values.filter { it.expectedGcid != null && it.status.isActive }.forEach { task ->
                    val request = jobs.resolve(task.taskId.removePrefix("jasna-")).resolve("request.json")
                    if (!enabled || !fresh(request)) manager.pause(task.taskId)
                }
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
                manager.pause(id)
                manager.flushPersistence()
                publish("lease_paused", task)
            }
            return
        }
        val client = services.clientManager.currentClient.value ?: run { publish("waiting_login"); return }
        if (manager.isRestoring.value) { publish("restoring"); return }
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
                    if (previous?.state in setOf("lease_paused", "accepted")) {
                        manager.resume(id)
                        publish("queued", task)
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
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }
}
