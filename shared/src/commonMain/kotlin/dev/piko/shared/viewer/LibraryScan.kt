package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

enum class LibraryScanPhase { IDLE, RUNNING, WAITING_DIRECTORY, WAITING_INDEX, COMPLETED, FAILED }

data class LibraryScanState(
    val phase: LibraryScanPhase = LibraryScanPhase.IDLE,
    val lastSuccess: Long? = null,
    internal val account: String = "",
)

/** Status and last successful run are local to the current account. */
internal class LibraryScan(private val store: PikoCacheStore, private val now: () -> Long) {
    private val running = Mutex()
    private val state = MutableStateFlow(LibraryScanState())
    val flow = state.asStateFlow()

    suspend fun open(account: String) {
        if (state.value.account == account) return
        val saved = store.read(key(account))?.toLongOrNull()
        state.value = LibraryScanState(lastSuccess = saved, account = account)
    }

    suspend fun run(account: String, hours: Int, manual: Boolean, scan: suspend () -> LibraryScanPhase) {
        if (!manual && (hours == 0 || hours !in LIBRARY_SCAN_HOURS)) return
        if (!running.tryLock()) return
        try {
            val current = state.value
            if (current.account != account) return
            if (!manual && current.lastSuccess?.let { now() - it in 0 until hours * 3_600_000L } == true) return
            update(account, LibraryScanPhase.RUNNING)
            val result = scan()
            if (result == LibraryScanPhase.COMPLETED) {
                val completedAt = now()
                store.write(key(account), completedAt.toString())
                update(account, result, completedAt)
            } else {
                update(account, result)
            }
        } catch (e: CancellationException) {
            update(account, LibraryScanPhase.FAILED)
            throw e
        } catch (_: Exception) {
            update(account, LibraryScanPhase.FAILED)
        } finally {
            running.unlock()
        }
    }

    private fun update(account: String, phase: LibraryScanPhase, success: Long? = null) {
        state.update { if (it.account == account) it.copy(phase = phase, lastSuccess = success ?: it.lastSuccess) else it }
    }

    private fun key(account: String) = "library-scan-${accountKey(account)}.txt"
}
