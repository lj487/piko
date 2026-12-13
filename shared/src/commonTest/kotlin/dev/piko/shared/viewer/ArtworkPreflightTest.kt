package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ArtworkPreflightTest {
    @Test fun rejectsBlankAndTruncatedJpeg() {
        assertFalse(artworkDetail(ByteArray(120 * 120 * 3) { 120 }, 120, 120))
        val textured = ByteArray(120 * 120 * 3) { i -> if ((i / 3 + i / 360) % 2 == 0) 30 else 210.toByte() }
        assertTrue(artworkDetail(textured, 120, 120))
        assertFalse(jpegSignature(ByteArray(5000)))
        assertFalse(jpegSignature(ByteArray(5000).apply { this[0] = 0xff.toByte(); this[1] = 0xd8.toByte() }))
    }

    @Test fun candidateRecordsAreContentAddressed() {
        val a = "A".repeat(40)
        val b = "B".repeat(40)
        val c = "C".repeat(40)
        val first = ProcessingRecord(CANDIDATE_KIND, a, listOf(b))
        val other = ProcessingRecord(CANDIDATE_KIND, a, listOf(c))
        assertEquals(first, first.checked())
        assertEquals(first, mergeProcessing(first, other))
        assertEquals(first, mergeProcessing(other, first))
        assertNull(ProcessingRecord(CANDIDATE_KIND, "../invalid", listOf(b)).checked())
        assertNull(ProcessingRecord(CANDIDATE_KIND, a, listOf("bad")).checked())
    }
}
