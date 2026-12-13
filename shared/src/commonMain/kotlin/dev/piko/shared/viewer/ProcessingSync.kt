package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.PikPakImportCloud
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val PROCESSING_FOLDER = "处理记录"
internal const val PROCESSING_MAX = 256_000
internal fun processingFileName(hash: String) = "r1-$hash.json"
private val recordName = Regex("r1-([0-9A-F]{40})\\.json")
private val personKey = Regex("p[0-9a-f]{16}")
private val osKey = Regex("[0-9a-f]{16}")

@Serializable
internal data class ProcessingRecord(val kind: String, val key: String, val values: List<String>) {
    fun checked(): ProcessingRecord? {
        val normalized = when (kind) {
            "head" -> key.takeIf { personKey.matches(it) }
            "face", "poster", "oshash", CANDIDATE_KIND -> processedVideoKey(key)
            else -> null
        } ?: return null
        val good = when (kind) {
            "face" -> values.size <= 64 && values.all { personKey.matches(it) }
            "poster", "head", CANDIDATE_KIND -> values.size == 1 && processedVideoKey(values.single()) == values.single()
            "oshash" -> values.size == 1 && osKey.matches(values.single())
            else -> false
        }
        return if (good) copy(key = normalized, values = values.distinct().sorted()) else null
    }
    val id: String get() = "$kind:$key"
}

@Serializable
internal data class ProcessingBatch(val version: Int = 1, val records: List<ProcessingRecord>)

@Serializable
internal data class ProcessingLedger(val records: Map<String, ProcessingRecord> = emptyMap(), val received: Set<String> = emptySet())

/** Deterministic merge: positive face result wins over a completed miss; conflicting positives are not combined. */
internal fun mergeProcessing(a: ProcessingRecord?, b: ProcessingRecord): ProcessingRecord =
    if (a == null || a.values.isEmpty() && b.values.isNotEmpty()) b
    else if (b.values.isEmpty() || a.values.joinToString(",") <= b.values.joinToString(",")) a else b

internal fun parseProcessing(text: String): List<ProcessingRecord>? {
    val batch = runCatching { Json.decodeFromString(ProcessingBatch.serializer(), text) }.getOrNull() ?: return null
    if (batch.version != 1 || batch.records.isEmpty() || batch.records.size > 256) return null
    return batch.records.map { it.checked() ?: return null }
}

/** Account-scoped UI projection. Counts are distinct processing keys, not physical video files. */
data class ProcessingOverview(
    val facesMatched: Int = 0,
    val facesUnmatched: Int = 0,
    val posters: Int = 0,
    val heads: Int = 0,
    val fingerprints: Int = 0,
    val batches: Int = 0,
    val reading: Boolean = false,
    val writing: Boolean = false,
    val folderPresent: Boolean? = null,
    val lastRead: Long? = null,
    val lastWrite: Long? = null,
    val invalidBatches: Int = 0,
    val readError: String = "",
    val writeError: String = "",
) {
    val busy: Boolean get() = reading || writing
}

internal fun ProcessingLedger.overview(previous: ProcessingOverview = ProcessingOverview()): ProcessingOverview {
    val all = records.values
    return previous.copy(
        facesMatched = all.count { it.kind == "face" && it.values.isNotEmpty() },
        facesUnmatched = all.count { it.kind == "face" && it.values.isEmpty() },
        posters = all.count { it.kind == "poster" },
        heads = all.count { it.kind == "head" },
        fingerprints = all.count { it.kind == "oshash" },
        batches = received.size,
    )
}

/** Immutable batches, shared by phone and computer. No overwrites, deletes, vectors or URLs. */
internal class ProcessingSync(private val context: WorkContext) {
    private val lock = Mutex()
    private val ledger = KeptState(context.kept, ProcessingLedger.serializer(), ProcessingLedger(), "processing-cloud")
    private var lastRead = 0L
    private val progress = MutableStateFlow(ProcessingOverview())
    val state: StateFlow<ProcessingOverview> = progress.asStateFlow()

    suspend fun open(owner: String) = lock.withLock {
        ledger.open(owner)
        lastRead = 0L
        progress.value = ledger.value.overview()
    }

    fun get(kind: String, key: String): ProcessingRecord? = ledger.value.records["$kind:$key"]

    suspend fun refresh(owner: String, force: Boolean = false): Boolean = lock.withLock {
        if (context.owner != owner) return@withLock false
        if (!force && lastRead != 0L && context.now() - lastRead < 60_000L) return@withLock true
        progress.update { it.copy(reading = true, readError = "") }
        var invalid = 0
        try {
            // Distinguish an uninitialized folder from a duplicate folder or a network failure.
            val drive = context.drive()
            val roots = drive.listFiles("").filter { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER }
            require(roots.size <= 1) { "duplicate library directory" }
            val folders = roots.singleOrNull()?.let { root -> drive.listFiles(root.id).filter { it.isFolder && !it.trashed && it.name == PROCESSING_FOLDER } }.orEmpty()
            require(folders.size <= 1) { "duplicate processing directory" }
            val folder = folders.singleOrNull()
            progress.update { it.copy(folderPresent = folder != null) }
            val files = folder?.let { drive.listFiles(it.id) }.orEmpty()
            for (file in files) {
                if (context.owner != owner) return@withLock false
                val mark = recordName.matchEntire(file.name)?.groupValues?.get(1) ?: continue
                if (file.isFolder || file.trashed || file.isPendingUpload) continue
                if (file.sizeBytes !in 1..PROCESSING_MAX.toLong() || file.hash.uppercase() != mark) { invalid++; continue }
                if (mark in ledger.value.received) continue
                val text = context.shelf.read(file)
                val bytes = text.encodeToByteArray()
                if (bytes.size != file.sizeBytes.toInt() || gcidOf(bytes) != mark) { invalid++; continue }
                val records = parseProcessing(text)
                if (records == null) { invalid++; continue }
                if (!keep(owner, mark, records)) return@withLock false
            }
            lastRead = context.now()
            progress.update { ledger.value.overview(it.copy(lastRead = lastRead, invalidBatches = invalid)) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
            progress.update { it.copy(readError = context.reason(e)) }
            false
        } finally {
            progress.update { ledger.value.overview(it.copy(reading = false)) }
        }
    }

    private suspend fun keep(owner: String, mark: String, records: List<ProcessingRecord>): Boolean =
        ledger.changeFor(owner) { old ->
            val merged = old.records.toMutableMap()
            for (record in records) merged[record.id] = mergeProcessing(merged[record.id], record)
            ProcessingLedger(merged, old.received + mark)
        }

    /** Local results are retained by their callers if upload fails; next run publishes them again. */
    suspend fun publish(owner: String, records: List<ProcessingRecord>) = lock.withLock {
        if (context.owner != owner) return@withLock
        try {
            val pending = records.mapNotNull { it.checked() }.distinctBy { it.id }.filter { candidate ->
                val old = ledger.value.records[candidate.id]
                mergeProcessing(old, candidate) != old
            }.sortedBy { it.id }
            if (pending.isEmpty()) return@withLock
            progress.update { it.copy(writing = true, writeError = "") }
            val drive = context.drive()
            val gate = context.gate()
            val root = context.shelf.folder() ?: throw IllegalStateException("library directory unavailable")
            val existing = drive.listFiles(root).filter { it.isFolder && !it.trashed && it.name == PROCESSING_FOLDER }
            require(existing.size <= 1) { "duplicate processing directory" }
            val folder = existing.singleOrNull()?.id ?: PikPakImportCloud(drive, gate).mkdir(root, PROCESSING_FOLDER)
            // Isolate candidates so older readers can still read legacy batches.
            for (batch in pending.groupBy { it.kind == CANDIDATE_KIND }.values.flatMap { it.chunked(256) }) {
                if (context.owner != owner) return@withLock
                val data = Json.encodeToString(ProcessingBatch.serializer(), ProcessingBatch(records = batch)).encodeToByteArray()
                require(data.size <= PROCESSING_MAX)
                val mark = gcidOf(data)
                val name = processingFileName(mark)
                val repository = context.repository()
                if (context.owner != owner || repository.currentAccount != owner) return@withLock
                val existingFile = pictureFile(drive.listFiles(folder), name)
                val id = if (existingFile != null) {
                    requirePictureMatch(existingFile, mark, data.size.toLong())
                    existingFile.id
                } else {
                    if (context.owner != owner || repository.currentAccount != owner) return@withLock
                    gate.permittingProcessing(folder, name, data.size.toLong(), mark) { repository.uploadBytes(folder, name, data).getOrThrow() }
                }
                if (context.owner != owner || repository.currentAccount != owner) return@withLock
                val checked = pictureFile(drive.listFiles(folder), name) ?: error("processing batch not listed")
                require(checked.id == id) { "processing batch identity mismatch" }
                requirePictureMatch(checked, mark, data.size.toLong())
                require(repository.readBytes(id).getOrThrow().contentEquals(data)) { "processing batch content mismatch" }
                if (context.owner != owner || repository.currentAccount != owner) return@withLock
                if (!keep(owner, mark, batch)) return@withLock
                progress.update { ledger.value.overview(it.copy(folderPresent = true, lastWrite = context.now())) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
            progress.update { it.copy(writeError = context.reason(e)) }
        } finally {
            progress.update { ledger.value.overview(it.copy(writing = false)) }
        }
    }
}
