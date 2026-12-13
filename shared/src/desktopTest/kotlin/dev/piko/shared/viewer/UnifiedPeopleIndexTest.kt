package dev.piko.shared.viewer

import io.github.nihildigit.pikpak.FileStat
import kotlinx.serialization.json.*
import kotlin.test.*

class UnifiedPeopleIndexTest {
    @Test fun generationSelectionMatchesCloudContract() {
        fun file(name: String, id: String, changed: String = "") =
            FileStat(kind = "drive#file", id = id, name = name, size = "10", modifiedTime = changed)
        val rows = listOf(
            file("people-20261212-030000.json", "pending").copy(phase = "PHASE_TYPE_PENDING"),
            file("people-20261399-010000.json", "invalid"),
            file("people-20261212-020000.json.tmp", "temp"),
            file("people-20261211-090000.json", "old", "2099"),
            file("people-20261212-010000.json", "desktop", "2026-12-12T01:00:00Z"),
            file("people-20261212-010000-phone.json", "phone", "2026-12-12T02:00:00Z")
        )
        assertEquals("phone", selectPeopleGeneration(rows)?.id)
        assertNull(peopleGeneration("people-20260230-000000.json"))
    }

    @Test fun publicationAuditOnlyDescribesActualChanges() {
        val before = """{"version":1,"people":[{"id":"p1","name":"old","videos":["v1"]}],"files":{"v1":["a",1,"","h"]}}"""
        val after = Json.parseToJsonElement("""{"version":1,"people":[{"id":"p1","name":"new","videos":["v1"]}],"files":{"v1":["a",1,"","h"]}}""").jsonObject
        val audit = peoplePublication(before, after, "windows", 1000, "manual", "people-20261212-010000.json")
        assertEquals("windows", audit["source"]?.jsonPrimitive?.content)
        assertEquals(1, audit["people"]?.jsonObject?.get("updatedCount")?.jsonPrimitive?.int)
        assertEquals(0, audit["files"]?.jsonObject?.get("updatedCount")?.jsonPrimitive?.int)
    }
}
