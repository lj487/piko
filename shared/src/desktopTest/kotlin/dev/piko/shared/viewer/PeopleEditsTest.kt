package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 手动改人物：写成什么、手机上先怎么显示、电脑读到以后不再算、发不出去就没改。 */
class PeopleEditsTest {
    private class Memory : PikoCacheStore {
        val files = mutableMapOf<String, String>()
        override suspend fun read(key: String): String? = files[key]
        override suspend fun write(key: String, value: String) {
            files[key] = value
        }
    }

    private var count = 0L

    private fun edit(kind: EditKind, person: String = "", into: String = "", name: String = "", video: String = "", id: String = "edit${count + 1}") =
        PeopleEdit(id, 1_800_000_000 + ++count, kind, person, into, name, video)

    private val index = PeopleIndex(
        people = listOf(
            Person("a", "Amy", "GA", listOf("a1", "a2"), kinds = setOf(PersonKind.PERSON), latest = "2026-01-01"),
            Person("b", "Bea", "", listOf("b1", "a2"), kinds = setOf(PersonKind.CODE), latest = "2026-03-01"),
            Person("u", "未命名人物3", "", listOf("u1"), kinds = setOf(PersonKind.UNNAMED)),
        ),
        posters = mapOf("a1" to "P"), updated = "20261201-100000", recent = listOf("a1"), subtitled = setOf("a1"), edits = emptyList(),
    )

    private fun PeopleIndex.map() = people.associate { it.name to it.videoIds }

    // --- 写成什么 ---

    @Test
    fun `an edit is written the way the computer reads it`() {
        val name = assertNotNull(folderName(PeopleEdit("edit0001", 1_800_000_000, EditKind.PUT, person = "p1", into = "p2", video = "V")))
        assertTrue(name.startsWith("e1-") && isEditFolderName(name))
        val json = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(name.removePrefix("e1-")))).jsonObject
        assertEquals(mapOf("i" to "edit0001", "t" to "1800000000", "o" to "put", "p" to "p1", "q" to "p2", "v" to "V"), json.mapValues { it.value.jsonPrimitive.content })
        assertTrue(!json.getValue("t").jsonPrimitive.isString)
    }

    @Test
    fun `names that do not fit are refused before anything is sent`() {
        assertNotNull(folderName(PeopleEdit("edit0001", 1, EditKind.NAME, person = "p0123456789abcdef", name = "三十个字的名字".repeat(4))))
        assertNull(folderName(PeopleEdit("edit0001", 1, EditKind.NAME, person = "p0123456789abcdef", name = "长".repeat(60))))
        assertEquals("Amy Lee", cleanPersonName("  Amy \t  Lee "))
        for (bad in listOf("", "  ", "x".repeat(61), "a\u0007b")) assertNull(cleanPersonName(bad), bad)
        val ids = List(200) { newEditId(1_800_000_000_000, Random(it)) }
        assertTrue(ids.all { Regex("[0-9a-z]{6,20}").matches(it) } && ids.toSet().size > 190)
    }

    @Test
    fun `names for the log are kept on the phone and not sent`() {
        val edit = PeopleEdit("edit0001", 1, EditKind.JOIN, "a", "b", from = "Amy", to = "Bea")
        assertEquals(folderName(edit.copy(from = "", to = "")), folderName(edit))
        assertEquals(listOf(edit), parseEdits(editsText(listOf(edit))))
    }

    // --- 手机上先怎么显示 ---

    @Test
    fun `a rename shows at once and keeps everything else`() {
        val shown = index.with(listOf(edit(EditKind.NAME, "u", name = "Eve")))
        assertEquals("Eve", shown.person("u")?.name)
        assertEquals(index.posters, shown.posters)
        assertEquals(listOf("a1"), shown.recent)
        assertEquals("GA", shown.person("a")?.avatarHash)
    }

    @Test
    fun `a name somebody has, and joining, put the videos together`() {
        for (one in listOf(edit(EditKind.NAME, "a", name = "Bea"), edit(EditKind.JOIN, "a", "b"))) {
            val shown = index.with(listOf(one))
            assertEquals(mapOf("Bea" to listOf("b1", "a2", "a1"), "未命名人物3" to listOf("u1")), shown.map())
            assertEquals(setOf(PersonKind.CODE, PersonKind.PERSON), shown.person("b")?.kinds)
            assertEquals("2026-03-01", shown.person("b")?.latest)
        }
    }

    @Test
    fun `a video moves, is added or is taken out`() {
        assertEquals(mapOf("Amy" to listOf("a2"), "Bea" to listOf("b1", "a2", "a1"), "未命名人物3" to listOf("u1")), index.with(listOf(edit(EditKind.PUT, "a", "b", video = "a1"))).map())
        assertEquals(listOf("a1", "a2", "u1"), index.with(listOf(edit(EditKind.PUT, into = "a", video = "u1"))).person("a")?.videoIds)
        assertNull(index.with(listOf(edit(EditKind.TAKE, "u", video = "u1"))).person("u"))
        assertEquals(listOf("x"), index.with(listOf(edit(EditKind.PUT, name = "New", video = "x"))).map()["New"])
        assertTrue(index.with(listOf(edit(EditKind.PUT, name = "New", video = "x"))).people.single { it.name == "New" }.isDraft)
        assertEquals(listOf("a1", "a2", "x"), index.with(listOf(edit(EditKind.PUT, name = "Amy", video = "x"))).person("a")?.videoIds)
    }

    @Test
    fun `edits apply in the order they were made`() {
        val first = edit(EditKind.NAME, "a", name = "One")
        val second = edit(EditKind.NAME, "a", name = "Two")
        assertEquals("Two", index.with(listOf(second, first)).person("a")?.name)
    }

    @Test
    fun `what does not fit changes nothing`() {
        for (one in listOf(edit(EditKind.NAME, "zz", name = "X"), edit(EditKind.JOIN, "a", "zz"), edit(EditKind.JOIN, "a", "a"), edit(EditKind.PUT, into = "zz", video = "a1"),
            edit(EditKind.TAKE, "a", video = "zz"), edit(EditKind.UNDO), edit(EditKind.PUT, "a", "a", video = "a1"))) {
            assertEquals(index.map(), index.with(listOf(one)).map(), one.toString())
        }
        val folders = PeopleIndex(listOf(Person("f", "F", folderId = "f")))
        assertEquals("F", folders.with(listOf(edit(EditKind.NAME, "f", name = "X"))).people.single().name)
    }

    // --- 电脑读到以后 ---

    private val text = """{"version":1,"people":[{"id":"a","name":"Amy","videos":["a1"]}],
        "edits":[{"i":"e2","t":20,"o":"name","a":"X","b":"Amy","v":"","s":"ok"},{"i":"e1","t":10,"o":"put","a":"","b":"Bea","v":"v","s":"failed"},
                 {"i":"e0","t":5,"o":"join","s":"undone"},{"i":"e9","t":1,"o":"new kind","s":"ok"},"junk",{"i":"eu","t":30,"o":"undo","s":"done"}]}"""

    @Test
    fun `the index says which edits the computer has read`() {
        val edits = assertNotNull(parsePeopleIndex(text)?.edits)
        assertEquals(listOf("e2", "e1", "e0", "eu"), edits.map { it.id })
        assertEquals(listOf(DoneEdit.State.OK, DoneEdit.State.FAILED, DoneEdit.State.UNDONE, DoneEdit.State.OK), edits.map { it.state })
        assertEquals(listOf(true, false, false, false), edits.map { it.canUndo })
        assertEquals("X" to "Amy", edits.first().from to edits.first().to)
        assertNull(parsePeopleIndex("""{"version":1,"people":[]}""")?.edits)
    }

    @Test
    fun `a person who was removed is not listed and the videos stay with the others`() {
        val shown = index.with(listOf(edit(EditKind.HIDE, "a")))
        assertEquals(mapOf("Bea" to listOf("b1", "a2"), "未命名人物3" to listOf("u1")), shown.map())
        assertEquals("""{"i":"edit0001","t":1800000000,"o":"hide","p":"a"}""", editJson(PeopleEdit("edit0001", 1_800_000_000, EditKind.HIDE, person = "a")).toString())
    }

    @Test
    fun `an edit the index already has is not shown twice`() {
        val read = assertNotNull(parsePeopleIndex(text))
        assertEquals("Amy", read.with(listOf(edit(EditKind.NAME, "a", name = "Old", id = "e2"))).people.single().name)
        assertEquals("New", read.with(listOf(edit(EditKind.NAME, "a", name = "New", id = "e3"))).people.single().name)
    }

    // --- 发出去、存着 ---

    @Test
    fun `an edit that cannot be sent is not made`() = runBlocking {
        val edits = PeopleEdits(Memory(), { 0 }) { error("offline") }
        edits.open("me")
        assertFailsWith<IllegalStateException> { edits.add(edit(EditKind.NAME, "a", name = "X")) }
        assertEquals(emptyList(), edits.pending.value)
    }

    @Test
    fun `what was sent waits until the index has it, also after a restart`() = runBlocking {
        val memory = Memory()
        val sent = mutableListOf<PeopleEdit>()
        var now = 1_800_000_000_000
        fun open() = PeopleEdits(memory, { now }) { sent += it }
        val one = edit(EditKind.NAME, "a", name = "名字 ☆", id = "e2").copy(from = "Amy", to = "名字 ☆")
        val two = edit(EditKind.PUT, "a", "b", video = "a1", id = "e3")
        open().run {
            open("me")
            add(one)
            add(two)
        }
        assertEquals(listOf(one, two), sent)
        val again = open().apply { open("me") }
        assertEquals(listOf(one, two), again.pending.value)
        again.settle(assertNotNull(parsePeopleIndex(text)?.edits))
        assertEquals(listOf(two), again.pending.value)
        again.open("somebody else")
        assertEquals(emptyList(), again.pending.value)
        now += 15L * 24 * 3600 * 1000
        again.open("me")
        again.settle(emptyList())
        assertEquals(emptyList(), again.pending.value)
        assertTrue(memory.files.keys.none { "me" == it || "somebody" in it })
    }
}
