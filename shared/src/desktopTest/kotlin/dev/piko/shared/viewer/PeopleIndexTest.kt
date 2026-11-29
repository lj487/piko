package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PeopleIndexTest {
    @Test
    fun `an index lists the same video under several people`() {
        val index = assertNotNull(
            parsePeopleIndex(
                """{"version":1,"updated":"2026-11-30","extra":true,
                   "people":[{"id":"a","name":" 甲 ","avatar":"GA","videos":["v1","v2","v1"]},{"id":"b","name":"乙","videos":["v1"],"x":1}],
                   "posters":{"v1":"P1","v2":""}}""",
            ),
        )
        assertEquals(listOf("甲", "乙"), index.people.map { it.name })
        assertEquals(listOf("v1", "v2"), index.person("a")?.videoIds)
        assertEquals(listOf("v1"), index.person("b")?.videoIds)
        assertEquals("", index.person("b")?.avatarHash)
        assertEquals(mapOf("v1" to "P1"), index.posters)
        assertNull(index.person("c"))
        assertFalse(index.fromFolders)
    }

    @Test
    fun `incomplete people are skipped, repeated ids are kept once`() {
        val index = assertNotNull(
            parsePeopleIndex(
                """{"version":1,"people":[{"id":"","name":"x","videos":["v"]},{"id":"a","name":"","videos":["v"]},{"id":"b","name":"乙","videos":[]},
                   {"id":"c","name":"丙"},"junk",{"id":"d","name":"丁","videos":["v",1,""]},{"id":"d","name":"戊","videos":["w"]}]}""",
            ),
        )
        assertEquals(listOf("丁"), index.people.map { it.name })
        assertEquals(listOf("v"), index.people.single().videoIds)
    }

    @Test
    fun `anything else is not an index`() {
        for (text in listOf("", "null", "[]", "{}", "not json", """{"version":2,"people":[]}""", """{"version":1}""", """{"version":1,"people":{}}""")) {
            assertNull(parsePeopleIndex(text), text)
        }
        assertEquals(emptyList(), parsePeopleIndex("""{"version":1,"people":[]}""")?.people)
    }
}
