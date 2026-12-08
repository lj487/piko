package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.PikPakImportCloud
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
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
            "face", "poster", "oshash" -> processedVideoKey(key)
            else -> null
        } ?: return null
        val good = when (kind) {
            "face" -> values.size <= 64 && values.all { personKey.matches(it) }
            "poster", "head" -> values.size == 1 && processedVideoKey(values.single()) == values.single()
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

/** Immutable batches, shared by phone and computer. No overwrites, deletes, vectors or URLs. */
internal class ProcessingSync(private val context: WorkContext) {
    private val lock = Mutex()
    private val ledger = KeptState(context.kept, ProcessingLedger.serializer(), ProcessingLedger(), "processing-cloud")
    private var lastRead = 0L

    suspend fun open(owner: String) = lock.withLock { ledger.open(owner); lastRead = 0L }

    fun get(kind: String, key: String): ProcessingRecord? = ledger.value.records["$kind:$key"]

    suspend fun refresh(owner: String): Boolean = lock.withLock {
        if (context.owner != owner) return@withLock false
        if (lastRead != 0L && context.now() - lastRead < 60_000L) return@withLock true
        try {
            val files = context.shelf.files(PROCESSING_FOLDER).orEmpty()
            for (file in files) {
                if (context.owner != owner) return@withLock false
                val mark = recordName.matchEntire(file.name)?.groupValues?.get(1) ?: continue
                if (file.isFolder || file.trashed || file.sizeBytes !in 1..PROCESSING_MAX.toLong() || file.hash.uppercase() != mark || mark in ledger.value.received) continue
                val text = context.shelf.read(file)
                val bytes = text.encodeToByteArray()
                if (bytes.size != file.sizeBytes.toInt() || gcidOf(bytes) != mark) continue
                val records = parseProcessing(text) ?: continue
                if (!keep(owner, mark, records)) return@withLock false
            }
            lastRead = context.now()
            true
        } catch (e: CancellationException) { throw e } catch (e: Exception) { context.note(e); false }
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
            val drive = context.drive()
            val gate = context.gate()
            val root = context.shelf.folder() ?: return@withLock
            val existing = drive.listFiles(root).filter { it.isFolder && !it.trashed && it.name == PROCESSING_FOLDER }
            if (existing.size > 1) return@withLock
            val folder = existing.singleOrNull()?.id ?: PikPakImportCloud(drive, gate).mkdir(root, PROCESSING_FOLDER)
            for (batch in pending.chunked(256)) {
                if (context.owner != owner) return@withLock
                val data = Json.encodeToString(ProcessingBatch.serializer(), ProcessingBatch(records = batch)).encodeToByteArray()
                require(data.size <= PROCESSING_MAX)
                val mark = gcidOf(data)
                val name = processingFileName(mark)
                if (drive.listFiles(folder).none { !it.trashed && !it.isFolder && it.name == name && it.hash.uppercase() == mark }) {
                    gate.permittingProcessing(folder, name, data.size.toLong(), mark) { context.repository().uploadBytes(folder, name, data).getOrThrow() }
                }
                if (!keep(owner, mark, batch)) return@withLock
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { context.note(e) }
    }
}
