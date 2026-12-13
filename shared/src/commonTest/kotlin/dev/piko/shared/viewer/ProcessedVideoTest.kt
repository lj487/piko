package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProcessedVideoTest {
    private class Memory : PikoCacheStore {
        val files = mutableMapOf<String, String>()
        override suspend fun read(key: String) = files[key]
        override suspend fun write(key: String, value: String) { files[key] = value }
    }

    @Test
    fun contentKeyIgnoresCaseButRejectsMissingAndInvalidHashes() {
        val hash = "AB".repeat(20)
        assertEquals(hash, processedVideoKey(hash.lowercase()))
        assertNull(processedVideoKey(""))
        assertNull(processedVideoKey("Z".repeat(40)))
        assertEquals(mapOf(hash to "saved"), normalizeProcessedKeys(mapOf(hash to "saved", hash.lowercase() to "duplicate")) { a, _ -> a })
    }

    @Test
    fun completedNoMatchIsNotReprocessedAndFailureCanRetry() {
        assertFalse(shouldProcessFace(SavedFace(0), 1000, 10))
        assertFalse(shouldProcessFace(SavedFace(0, listOf("p1")), 1000, 10))
        assertFalse(shouldProcessFace(SavedFace(0, failed = true), 9, 10))
        assertTrue(shouldProcessFace(SavedFace(0, failed = true), 10, 10))
        assertTrue(shouldProcessFace(null, 0, 10))
    }

    @Test
    fun resultSurvivesRestartAndNewFileIdOnlyNeedsSync() = runBlocking {
        val memory = Memory()
        val key = "A".repeat(40)
        fun state() = KeptState(memory, MapSerializer(String.serializer(), SavedFace.serializer()), emptyMap(), "faces")
        val first = state()
        first.open("a")
        first.changeFor("a") { mapOf(key to SavedFace(1, listOf("p1", "p2"), sent = true, delivered = mapOf("v1" to setOf("p1", "p2")))) }
        val reopened = state()
        reopened.open("a")
        val record = reopened.value.getValue(key)
        assertFalse(shouldProcessFace(record, 999, 10))
        assertTrue(pendingFacePeople(record, "v1").isEmpty())
        assertEquals(listOf("p1", "p2"), pendingFacePeople(record, "v2"))
        reopened.open("b")
        assertTrue(reopened.value.isEmpty())
        assertFalse(reopened.changeFor("a") { mapOf(key to record) })
        assertTrue(reopened.value.isEmpty())
    }
}
