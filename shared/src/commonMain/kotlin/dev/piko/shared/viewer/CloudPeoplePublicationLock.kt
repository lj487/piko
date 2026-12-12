package dev.piko.shared.viewer

import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.log.PikoLog
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant

internal class CloudIndexConflict(message: String = "另一端正在发布索引，请自动重试") : Exception(message)
internal val INDEX_COORDINATION_NAME = Regex("people-publish-(claim|done)-([0-9a-z]{6,20})\\.json")
private const val LEASE_MILLIS = 30L * 60 * 1000
private const val SETTLE_MILLIS = 2000L

/** Idempotent, verified upload. No existing object is changed. */
internal suspend fun PikPakClient.uploadImmutableIndexRecord(
    gate: ViewOnlyGate, repo: PikoDriveRepository, folder: String,
    name: String, bytes: ByteArray, editCommand: Boolean = false,
) {
    val hash = gcidOf(bytes)
    suspend fun verify(): Boolean {
        check(repo.currentAccount == account)
        val found = listFiles(folder).filter { !it.trashed && it.name == name }
        if (found.isEmpty()) return false
        for (row in found) {
            if (row.isFolder || row.sizeBytes != bytes.size.toLong() ||
                !repo.readBytes(row.id).getOrThrow().contentEquals(bytes))
                throw CloudIndexConflict("云端记录编号冲突")
        }
        check(repo.currentAccount == account)
        return true
    }
    if (verify()) return
    try {
        val upload: suspend () -> Unit = { repo.uploadBytes(folder, name, bytes).getOrThrow(); Unit }
        if (editCommand) gate.permittingEditCommand(folder, name, bytes.size.toLong(), hash, upload)
        else gate.permittingIndexCoordination(folder, name, bytes.size.toLong(), hash, upload)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { if (!verify()) throw e }
    if (!verify()) throw CloudIndexConflict("云端上传尚不可见")
}

internal fun activePublicationWinner(rows: List<FileStat>, now: Long): String? {
    val records = rows.filter { !it.trashed && !it.isFolder && !it.isPendingUpload }.mapNotNull { row ->
        val match = INDEX_COORDINATION_NAME.matchEntire(row.name) ?: return@mapNotNull null
        Triple(match.groupValues[1], match.groupValues[2], row)
    }
    val done = records.filter { it.first == "done" }.mapTo(mutableSetOf()) { it.second }
    return records.asSequence().filter { it.first == "claim" && it.second !in done }.mapNotNull { (_, id, row) ->
        val at = runCatching { Instant.parse(row.createdTime).toEpochMilliseconds() }.getOrNull()
            ?: id.dropLast(8).toLongOrNull(36) ?: throw CloudIndexConflict("发布声明时间无法识别")
        if (now - at >= LEASE_MILLIS) null else id to at
    }.minWithOrNull(compareBy<Pair<String, Long>> { it.second }.thenBy { it.first })?.first
}

/** Upload-only, best-effort publication election. This is not an atomic distributed mutex:
 * directory visibility and simultaneous uploads still require post-write reconciliation. */
internal class CloudPeoplePublicationLock(
    private val drive: PikPakClient, private val gate: ViewOnlyGate, private val repository: PikoDriveRepository,
    private val library: String, private val now: () -> Long, private val stillOwner: () -> Boolean,
) {
    private var id: String? = null
    private suspend fun rows() = drive.listFiles(library)
    private suspend fun write(kind: String, token: String) {
        val bytes = buildJsonObject {
            put("version", 1); put("kind", kind); put("id", token)
            put("source", peopleIndexSource())
        }.toString().encodeToByteArray()
        drive.uploadImmutableIndexRecord(gate, repository, library, "people-publish-$kind-$token.json", bytes)
    }

    suspend fun acquire() {
        if (!stillOwner()) throw CloudIndexConflict("账号已变化")
        if (activePublicationWinner(rows(), now()) != null) throw CloudIndexConflict()
        val token = newEditId(now())
        id = token
        write("claim", token)
        delay(SETTLE_MILLIS)
        assertHeld()
    }

    suspend fun assertHeld() {
        val mine = id ?: throw CloudIndexConflict()
        if (!stillOwner() || activePublicationWinner(rows(), now()) != mine)
            throw CloudIndexConflict("发布声明已失效或另一端优先发布")
    }

    suspend fun release() = withContext(NonCancellable) {
        val mine = id ?: return@withContext
        try {
            if (stillOwner()) write("done", mine)
        } catch (e: Exception) {
            PikoLog.i("ViewerWork", "Publication completion upload failed; claim will expire")
        }
    }
}
