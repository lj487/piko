package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnifiedMetadataTest {
    @Test fun exactCodeAndJavdbPriority() {
        val data = parseMetadataEvidence("""{"version":1,"works":[{"source":"avbase","code":"ABC-001","actors":["Lower"]},{"source":"javdb","code":"ABC-1","actors":["Higher"]}]}""")!!
        assertEquals(listOf("Higher"), weightedWork("abc-001", CodeWork(actors=listOf("Lower"), found=true), data)?.actors)
        assertNull(weightedWork("abc-002", null, data))
    }
    @Test fun conflictingHighWeightEvidenceDoesNotGuess() {
        val data = parseMetadataEvidence("""{"version":1,"works":[{"source":"javdb","code":"ABC-1","actors":["A"]},{"source":"javdb","code":"ABC-001","actors":["B"]}]}""")!!
        assertEquals(emptyMap(), data)
    }
    @Test fun existingStableIdIsKeptOnlyForExactName() {
        val data = parseMetadataEvidence("""{"version":1,"works":[{"source":"javdb","code":"ABC-1","actors":["A","C"]}]}""")!!
        val result = weightedWork("ABC-1", CodeWork(found=true, cast=listOf(AvbaseActor("A","10"),AvbaseActor("B","20"))), data)!!
        assertEquals(listOf(AvbaseActor("A","10"),AvbaseActor("C",null)), result.cast)
    }
}
