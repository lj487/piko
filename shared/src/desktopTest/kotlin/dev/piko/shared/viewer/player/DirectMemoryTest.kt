package dev.piko.shared.viewer.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectMemoryTest {
    private val kept = mutableMapOf<String, String>()
    private val marks = object : PlayerMarks {
        override fun read(key: String) = kept[key]
        override fun write(key: String, value: String?) {
            if (value == null) kept -= key else kept[key] = value
        }
    }
    private var now = 1_000_000_000L
    private val memory get() = DirectMemory(marks) { now }

    @Test
    fun `one stall is forgiven and two rest for a while`() {
        assertTrue(memory.allows(NetKind.WIFI))
        memory.stalled(NetKind.WIFI)
        assertTrue(memory.allows(NetKind.WIFI))
        memory.stalled(NetKind.WIFI)
        assertFalse(memory.allows(NetKind.WIFI))
        assertTrue(memory.allows(NetKind.OTHER))
        now += DirectMemory.REST - 1
        assertFalse(memory.allows(NetKind.WIFI))
        now += 1
        assertTrue(memory.allows(NetKind.WIFI))
    }

    @Test
    fun `stalling again after the rest means a longer one`() {
        repeat(3) { memory.stalled(NetKind.OTHER) }
        now += DirectMemory.REST
        assertFalse(memory.allows(NetKind.OTHER))
        now += DirectMemory.LONG_REST
        assertTrue(memory.allows(NetKind.OTHER))
        repeat(10) { memory.stalled(NetKind.OTHER) }
        assertEquals("3,$now", kept.values.single())
    }

    @Test
    fun `playing well forgets the stalls`() {
        repeat(3) { memory.stalled(NetKind.WIFI) }
        memory.worked(NetKind.WIFI)
        assertTrue(memory.allows(NetKind.WIFI))
        assertTrue(kept.isEmpty())
    }

    @Test
    fun `odd records and a clock set back do not block it`() {
        for (odd in listOf("x", "9", "a,b", "", "1,2,3")) {
            kept["viewer.direct.wifi"] = odd
            assertTrue(memory.allows(NetKind.WIFI), odd)
        }
        repeat(2) { memory.stalled(NetKind.WIFI) }
        now -= 10
        assertTrue(memory.allows(NetKind.WIFI))
    }
}
