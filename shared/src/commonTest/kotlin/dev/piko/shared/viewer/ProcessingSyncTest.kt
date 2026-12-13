package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProcessingSyncTest {
    private val hash = "A".repeat(40)
    @Test
    fun phoneAndComputerRecordsHaveTheSameStrictFormat() {
        val empty = ProcessingRecord("face", hash, emptyList())
        val hit = ProcessingRecord("face", hash, listOf("p0123456789abcdef"))
        assertEquals(hit, mergeProcessing(empty, hit))
        assertEquals(hit, mergeProcessing(hit, empty))
        assertEquals(empty, parseProcessing("""{"version":1,"records":[{"kind":"face","key":"$hash","values":[]}]}""")?.single())
        assertNull(ProcessingRecord("poster", hash, listOf("not a hash")).checked())
        assertNull(ProcessingRecord("head", "../unsafe", listOf(hash)).checked())
        assertNull(parseProcessing("""{"version":2,"records":[]}"""))
    }
}
