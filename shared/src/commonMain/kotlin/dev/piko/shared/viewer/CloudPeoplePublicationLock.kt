package dev.piko.shared.viewer

import dev.piko.shared.data.isPikPakDuplicateNameError
import dev.piko.shared.log.PikoLog
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.batchTrash
import io.github.nihildigit.pikpak.createFolder
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Instant

internal class CloudIndexConflict(message: String = "另一端正在发布索引，请自动重试") : Exception(message)
internal const val PEOPLE_PUBLICATION_LOCK = "索引发布锁"
private const val LEASE_MILLIS = 30L * 60 * 1000

/** PikPak rejects duplicate folder creation. Verify the returned ID rather than adopting
 * an existing folder; do not delete a lock held by another live publisher. */
internal class CloudPeoplePublicationLock(
    private val drive: PikPakClient, private val gate: ViewOnlyGate,
    private val library: String, private val now: () -> Long, private val stillOwner: () -> Boolean,
) {
    private var id: String? = null
    private suspend fun claims() = drive.listFiles(library).filter { !it.trashed && it.name == PEOPLE_PUBLICATION_LOCK }

    suspend fun acquire() {
        if (!stillOwner()) throw CloudIndexConflict("账号已变化")
        val existing = claims()
        if (existing.isNotEmpty()) {
            val old = existing.singleOrNull()?.takeIf { it.isFolder }
                ?: throw CloudIndexConflict("网盘发布锁重名或类型异常")
            val started = runCatching { Instant.parse(old.createdTime).toEpochMilliseconds() }.getOrNull()
            if (started == null || now() - started < LEASE_MILLIS || drive.listFiles(old.id).isNotEmpty())
                throw CloudIndexConflict()
            if (!stillOwner() || claims().singleOrNull()?.id != old.id) throw CloudIndexConflict()
            gate.permittingIndexTrash(setOf(old.id)) { drive.batchTrash(listOf(old.id)) }
        }
        if (claims().isNotEmpty()) throw CloudIndexConflict()
        try {
            id = gate.permittingNewFolder(library, PEOPLE_PUBLICATION_LOCK) { drive.createFolder(library, PEOPLE_PUBLICATION_LOCK) }
        } catch (e: CancellationException) { throw e }
        catch (e: Throwable) { if (e.isPikPakDuplicateNameError()) throw CloudIndexConflict() else throw e }
        assertHeld()
    }

    suspend fun assertHeld() {
        val mine = id?.takeIf { it.isNotBlank() } ?: throw CloudIndexConflict()
        val row = claims().singleOrNull()?.takeIf { it.isFolder && it.id == mine } ?: throw CloudIndexConflict()
        val started = runCatching { Instant.parse(row.createdTime).toEpochMilliseconds() }.getOrNull()
        if (!stillOwner() || (started != null && now() - started >= LEASE_MILLIS)) throw CloudIndexConflict("发布锁已失效")
    }

    suspend fun release() = withContext(NonCancellable) {
        val mine = id ?: return@withContext
        try {
            if (stillOwner() && claims().singleOrNull()?.let { it.id == mine && it.isFolder } == true && drive.listFiles(mine).isEmpty())
                gate.permittingIndexTrash(setOf(mine)) { drive.batchTrash(listOf(mine)) }
        } catch (e: Exception) {
            PikoLog.i("ViewerWork", "People publication lock release failed; lease will expire")
        }
    }
}
