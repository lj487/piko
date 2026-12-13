package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProcessingOverviewTest {
    @Test
    fun countsDistinctKeysAndKeepsSyncState() {
        val h = "A".repeat(40)
        val j = "B".repeat(40)
        val rows = listOf(
            ProcessingRecord("face", h, listOf("p0123456789abcdef", "p1234567890abcdef")),
            ProcessingRecord("face", j, emptyList()),
            ProcessingRecord("poster", h, listOf(j)),
            ProcessingRecord("oshash", h, listOf("0123456789abcdef")),
        )
        val state = ProcessingLedger(rows.associateBy { it.id }, setOf(h, j)).overview(ProcessingOverview(reading = true, readError = "offline", lastRead = 123))
        assertEquals(1, state.facesMatched)
        assertEquals(1, state.facesUnmatched)
        assertEquals(1, state.posters)
        assertEquals(1, state.fingerprints)
        assertEquals(2, state.batches)
        assertEquals(0, state.heads)
        assertEquals("offline", state.readError)
        assertEquals(123L, state.lastRead)
        assertTrue(state.busy)
    }
}
