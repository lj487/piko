package dev.piko.shared.state

import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

class RecoverableFolderMovesTest {
    private val entry = RecoverableMove("id", "movie.mp4", "a", "b")
    private val original = FileStat(id = "id", name = "movie.mp4")

    @Test
    fun onlyKnownUnchangedDestinationCanBeRestored() {
        assertEquals(RecoveryDecision.MOVE_BACK, recoveryDecision(entry, emptyList(), listOf(original)))
        assertEquals(RecoveryDecision.ALREADY_RESTORED, recoveryDecision(entry, listOf(original), emptyList()))
        assertEquals(RecoveryDecision.CONFLICT, recoveryDecision(entry, emptyList(), emptyList()))
        assertEquals(RecoveryDecision.CONFLICT, recoveryDecision(entry, emptyList(), listOf(original.copy(name = "other.mp4"))))
        assertEquals(RecoveryDecision.CONFLICT, recoveryDecision(entry, listOf(FileStat(id = "other", name = "MOVIE.mp4")), listOf(original)))
        assertEquals(RecoveryDecision.CONFLICT, recoveryDecision(entry, listOf(original), listOf(original)))
    }

    @Test
    fun journalRoundTripsStableIdsAndOriginalLocations() {
        val record = FolderMoveRecovery(listOf(entry))
        assertEquals(record, Json.decodeFromString<FolderMoveRecovery>(
            Json.encodeToString(FolderMoveRecovery.serializer(), record)
        ))
    }
}
