package dev.piko.shared.viewer

import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PeopleIndexTest {
    @Test
    fun `other names are only for searching`() {
        val index = parsePeopleIndex("""{"version":1,"people":[{"id":"p1","name":"Amy","videos":["a"],"also":["some girl","x"]},{"id":"p2","name":"Bea","videos":["b"]}]}""")!!
        assertEquals(listOf("some girl", "x"), index.people[0].also)
        assertEquals(emptyList(), index.people[1].also)
        assertEquals(listOf("p1"), arrangePeople(index.people, "SomeG").map { it.id })
        assertEquals(listOf("some girl", "x"), index.without(setOf("b")).people.single().also)
        val joined = index.changed().with(listOf(PeopleEdit("edit01", 1, EditKind.JOIN, person = "p1", into = "p2")))
        assertEquals(listOf("Amy", "some girl", "x"), joined.people.single().also)
    }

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
    fun `the newest index file wins and other files are ignored`() {
        fun file(name: String, size: String = "10", kind: String = "drive#file", trashed: Boolean = false) =
            FileStat(kind = kind, id = name, name = name, size = size, trashed = trashed)
        val files = listOf(
            file("people-20261129-030000.json"), file("people-20261130-030000.json"), file("people-20261201-030000.json", size = "0"),
            file("people-20261202-030000.json", trashed = true), file("people-20261203-030000.json", kind = "drive#folder"),
            file("查重清单-20261204-030000.txt"), file("z.json"),
        )
        // Select the latest generation even when its size is invalid; the reader reports the error instead of silently rolling back.
        assertEquals("people-20261201-030000.json", newestPeopleFile(files)?.name)
        assertNull(newestPeopleFile(emptyList()))
    }

    @Test
    fun `anything else is not an index`() {
        for (text in listOf("", "null", "[]", "{}", "not json", """{"version":2,"people":[]}""", """{"version":1}""", """{"version":1,"people":{}}""")) {
            assertNull(parsePeopleIndex(text), text)
        }
        assertEquals(emptyList(), parsePeopleIndex("""{"version":1,"people":[]}""")?.people)
    }
}
