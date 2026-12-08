package dev.piko.shared.state

import dev.piko.shared.data.DriveChange
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.isVaulted
import dev.piko.shared.data.isLocal
import dev.piko.shared.work.WorkJobKind
import dev.piko.shared.work.WorkJobStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class RecoverableMove(val id: String, val name: String, val from: String, val to: String)

@Serializable
data class FolderMoveRecovery(val moves: List<RecoverableMove>)

/** Initial scope: ordinary files, no renames, no folder deletion, no vault mutation.
 * A durable intent is written before each request. An ambiguous result remains recoverable.
 */
class RecoverableFolderMoves(private val repository: PikoDriveRepository) {
    companion object {
        private const val KEY = "folder-move-recovery-v1"
        private val mutex = Mutex()
        fun eligible(plan: FolderStructurePlan): Boolean =
            plan.canExecute && plan.moves.isNotEmpty() && plan.moves.size <= 1000 &&
                plan.moves.all { !it.item.isFolder && !it.item.isVaulted && !it.item.isLocal &&
                    it.renamedTo == null && it.sourceParentId != plan.targetFolderId }
    }

    suspend fun pending(account: String): FolderMoveRecovery? = withContext(Dispatchers.Default) {
        check(repository.currentAccount == account)
        val journal = requireNotNull(repository.workJournal)
        check(journal.isPersistentFor(account))
        journal.listJobs(account, WorkJobKind.FOLDER_MOVE_RECOVERY, strict = true)
            .singleOrNull { it.workId == KEY }?.let { Json.decodeFromString<FolderMoveRecovery>(it.payload) }
    }

    private fun save(account: String, recovery: FolderMoveRecovery) {
        check(repository.currentAccount == account)
        check(repository.workJournal?.upsertJob(account, KEY, WorkJobKind.FOLDER_MOVE_RECOVERY,
            WorkJobStatus.IN_PROGRESS, Json.encodeToString(FolderMoveRecovery.serializer(), recovery)) == true)
    }

    suspend fun execute(account: String, plan: FolderStructurePlan, progress: (Int, Int) -> Unit): Int =
        mutex.withLock {
            withContext(Dispatchers.Default) {
                require(eligible(plan))
                check(pending(account) == null) { "Restore or finish the previous operation first" }
                val access = requireNotNull(repository.writeAccess(account))
                val attempted = mutableListOf<RecoverableMove>()
                var confirmed = 0
                for (item in plan.moves) {
                    check(repository.currentAccount == account)
                    val entry = RecoverableMove(item.item.id, item.item.name, item.sourceParentId, plan.targetFolderId)
                    val from = access.listFolder(entry.from).getOrThrow()
                    check(from.any { it.id == entry.id && it.name == entry.name && !it.trashed })
                    val target = access.listFolder(entry.to).getOrThrow()
                    check(target.none { it.name.equals(entry.name, ignoreCase = true) })
                    attempted += entry
                    save(account, FolderMoveRecovery(attempted.toList()))
                    access.move(listOf(entry.id), entry.to).getOrThrow()
                    check(access.listFolder(entry.to).getOrThrow().any { it.id == entry.id && it.name == entry.name && !it.trashed })
                    access.publish(DriveChange.Moved(listOf(entry.id), setOf(entry.from), entry.to))
                    confirmed++
                    progress(confirmed, plan.moves.size)
                }
                confirmed
            }
        }

    suspend fun restore(account: String): Int = mutex.withLock {
        withContext(Dispatchers.Default) {
            val recovery = pending(account) ?: return@withContext 0
            val access = requireNotNull(repository.writeAccess(account))
            var remaining = recovery.moves
            for (entry in recovery.moves.asReversed()) {
                check(repository.currentAccount == account)
                val source = access.listFolder(entry.from).getOrThrow()
                val target = access.listFolder(entry.to).getOrThrow()
                val decision = recoveryDecision(entry, source, target)
                if (decision == RecoveryDecision.CONFLICT) continue
                if (decision == RecoveryDecision.MOVE_BACK) {
                    access.move(listOf(entry.id), entry.from).getOrThrow()
                    check(access.listFolder(entry.from).getOrThrow().any { it.id == entry.id && it.name == entry.name && !it.trashed })
                    access.publish(DriveChange.Moved(listOf(entry.id), setOf(entry.to), entry.from))
                }
                remaining = remaining.filterNot { it.id == entry.id }
                save(account, FolderMoveRecovery(remaining))
            }
            if (remaining.isEmpty()) check(repository.workJournal?.deleteJob(account, KEY) == true)
            remaining.size
        }
    }

    suspend fun keep(account: String) = mutex.withLock {
        withContext(Dispatchers.Default) {
            check(repository.currentAccount == account)
            check(repository.workJournal?.deleteJob(account, KEY) == true)
        }
    }
}

internal enum class RecoveryDecision { ALREADY_RESTORED, MOVE_BACK, CONFLICT }

internal fun recoveryDecision(
    entry: RecoverableMove,
    source: List<io.github.nihildigit.pikpak.FileStat>,
    target: List<io.github.nihildigit.pikpak.FileStat>,
): RecoveryDecision {
    val atSource = source.any { it.id == entry.id && it.name == entry.name && !it.trashed }
    val atTarget = target.any { it.id == entry.id && it.name == entry.name && !it.trashed }
    if (atSource && !atTarget) return RecoveryDecision.ALREADY_RESTORED
    if (atSource || !atTarget || source.any { it.name.equals(entry.name, ignoreCase = true) }) return RecoveryDecision.CONFLICT
    return RecoveryDecision.MOVE_BACK
}
