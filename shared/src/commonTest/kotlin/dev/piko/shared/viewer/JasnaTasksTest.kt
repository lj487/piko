package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JasnaTasksTest {
    private val worker = "a".repeat(32)
    private val batch = "b".repeat(32)
    private val name = "jasna-$worker-$batch-1760000000000-0000000000000000.json"

    @Test fun parseSnapshot() {
        val json = """{"version":1,"worker":"$worker","batch":"$batch","updated_at":1760000000000,"rows":[{"id":"old","gcid":"${"A".repeat(40)}","size":100,"stage":"download","state":"active","done":20,"total":100}]}"""
        val parsed = parseJasnaSnapshot(name, json)
        assertEquals(20L, parsed?.rows?.single()?.done)
        assertNull(parseJasnaSnapshot(name, json.replace("1760000000000", "1760000000001")))
        assertNull(parseJasnaSnapshot(name, json.replace("\"version\":1", "\"version\":2")))
    }

    @Test fun onlyLatestSnapshotPerWorkerAndBatchIsListed() {
        val newer = "jasna-$worker-$batch-1760000000001-0000000000000001.json"
        val other = "jasna-$worker-${"c".repeat(32)}-1760000000002-0000000000000002.json"
        assertEquals(listOf(other, newer), latestJasnaSnapshots(listOf(name, newer, other, "bad.json")) { it })
    }

    @Test fun controlNameIsScopedToApproval() {
        val snapshot = JasnaSnapshot(worker, batch, 1760000000000, emptyList(), JasnaControl("c".repeat(16), true, false, ""))
        assertEquals("c1-$worker-$batch-${"c".repeat(16)}-1760000000000-000001-p",
            jasnaControlName(snapshot, true, 1760000000000, "000001"))
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            jasnaControlName(snapshot, false, 1760000600001, "000002")
        }
    }

    @Test fun requestNameIsStableAndScoped() {
        assertEquals(jasnaRequestName("person1", "req1"), jasnaRequestName("person1", "req1"))
        assertTrue(jasnaRequestName("person1", "req1").startsWith("j1-"))
    }
}
