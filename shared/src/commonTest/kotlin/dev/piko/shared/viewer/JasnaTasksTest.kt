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

    @Test fun requestNameIsStableAndScoped() {
        assertEquals(jasnaRequestName("person1", "req1"), jasnaRequestName("person1", "req1"))
        assertTrue(jasnaRequestName("person1", "req1").startsWith("j1-"))
    }
}
