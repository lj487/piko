package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlikeTest {
    private fun h(k: Int) = k.toString().padStart(40, '0')
    private fun file(id: String, k: Int, size: Long = 1_000, seconds: Double = 600.0, more: String = "", folder: String = "/按人物/Amy") =
        """{"id":"$id","name":"$id.mp4","folder":"$folder","size":$size,"hash":"${h(k)}","s":$seconds,"w":1920,"h":1080,"subs":1$more}"""

    private fun group(kind: String, vararg files: String, more: String = "") = """{"k":"$kind","note":"画面 6/6","files":[${files.joinToString(",")}]$more}"""
    private fun report(vararg groups: String) = AlikeReport.parse("""{"version":1,"updated":"20261201-200000","waiting":7,"groups":[${groups.joinToString(",")}]}""")

    @Test
    fun `what the computer wrote is read`() {
        val found = assertNotNull(report(group("same", file("a", 1, 3_000), file("b", 2, 2_000)), group("part", file("c", 3, seconds = 900.0), file("d", 4, seconds = 300.0), more = ""","at":120.0"""), group("live", file("e", 5), file("f", 6, more = ""","lock":1"""))))
        assertEquals(7, found.waiting)
        assertEquals(listOf(AlikeKind.SAME, AlikeKind.PART, AlikeKind.LIVE), found.groups.map { it.kind })
        val (same, part, live) = found.groups
        assertEquals("/按人物/Amy/a.mp4", same.files[0].where)
        assertEquals(setOf("a"), same.kept)
        assertEquals(2_000, same.extra)
        assertEquals(setOf("c", "d"), part.kept)
        assertEquals(120.0, part.at)
        assertTrue(live.files[1].locked && live.extra == 0L && live.kept.size == 2)
    }

    @Test
    fun `files moved away already are not listed, nor groups left with one`() {
        val found = assertNotNull(report(group("same", file("a", 1), file("b", 2)), group("same", file("c", 3), file("d", 4), file("e", 5)), group("same", file("f", 6), file("g", 7))))
        fun row(id: String, k: Int, parent: String = "amy", name: String = "$id.mp4") = CatalogRow(id, parent, name, isFolder = false, size = 1_000, hash = h(k))
        val folders = listOf(CatalogRow("people", "", "按人物", isFolder = true), CatalogRow("amy", "people", "Amy", isFolder = true), CatalogRow("pending", "", "_待删除", isFolder = true))
        val rows = folders + row("a", 1) + row("b", 2, parent = "pending") + row("c", 3) + row("d", 4) + row("e", 5, parent = "pending") + row("f", 6) + row("g", 7, name = "renamed.mp4")
        val shown = found.present(CatalogView(rows.associateBy { it.id }))
        assertEquals(listOf(listOf("c", "d")), shown.groups.map { group -> group.files.map { it.id } })
        assertEquals(7, shown.waiting)
        // 都还在的组原样
        val whole = assertNotNull(report(group("same", file("c", 3), file("d", 4))))
        assertTrue(whole.present(CatalogView(rows.associateBy { it.id })).groups.single() === whole.groups.single())
    }

    @Test
    fun `what cannot be understood is left out`() {
        assertNull(AlikeReport.parse("x"))
        assertNull(AlikeReport.parse("""{"version":2,"groups":[]}"""))
        assertNull(AlikeReport.parse("""{"version":1}"""))
        val odd = listOf(
            group("other", file("a", 1), file("b", 2)), group("same", file("a", 1)), group("same", file("a", 1), file("a", 1)), "7", """{"k":"same"}""",
            group("same", file("a", 1), file("b", 2, folder = "/私人文件")), group("same", file("a", 1), file("b", 2, folder = "/_待删除/重复")),
            group("same", file("a", 1), """{"id":"b","name":"b","folder":"/其他","size":0,"hash":"${h(2)}"}"""), group("same", file("a", 1), """{"id":"b","name":"b","folder":"/其他","size":5,"hash":"x"}"""),
        )
        assertEquals(emptyList(), report(*odd.toTypedArray())?.groups)
    }

    @Test
    fun `files the recorder keeps stay whatever is suggested`() {
        val same = assertNotNull(report(group("same", file("a", 1, 3_000), file("b", 2, 2_000, more = ""","lock":1"""), file("c", 3, 500)))).groups.single()
        assertEquals(setOf("a", "b"), same.kept)
        assertEquals(500, same.extra)
    }

    @Test
    fun `a group that was dealt with is not shown again until it changes`() {
        val found = assertNotNull(report(group("same", file("a", 1), file("b", 2)), group("same", file("c", 3), file("d", 4))))
        val state = AlikeProgress(found, done = setOf(found.groups[0].key))
        assertEquals(listOf("c"), state.groups.map { it.files[0].id })
        assertEquals(assertNotNull(report(group("same", file("b", 2), file("a", 1)))).groups.single().key, found.groups[0].key)
        assertTrue(assertNotNull(report(group("same", file("a", 1), file("b", 2), file("x", 9)))).groups.single().key != found.groups[0].key)
    }

    @Test
    fun `frames of a part are taken where the long one shows the same thing`() {
        val part = assertNotNull(report(group("part", file("long", 1, seconds = 1000.0), file("short", 2, seconds = 200.0), more = ""","at":300"""))).groups.single()
        assertEquals(ALIKE_MOMENTS, part.momentsOf(part.files[1]))
        assertEquals(listOf(0.34, 0.4, 0.46), part.momentsOf(part.files[0]).map { kotlin.math.round(it * 100) / 100 })
        val same = assertNotNull(report(group("same", file("a", 1), file("b", 2)))).groups.single()
        assertEquals(ALIKE_MOMENTS, same.momentsOf(same.files[0]))
    }

    @Test
    fun `every pair is told, but not without end`() {
        val many = assertNotNull(report(group("same", file("a", 1), file("b", 2), file("c", 3)))).groups.single()
        assertEquals(listOf("a" to "b", "a" to "c", "b" to "c"), many.pairs())
        assertEquals(2, many.pairs(2).size)
        val edit = PeopleEdit("abcdef1", 5, EditKind.APART, video = "V".repeat(26), other = "W".repeat(26))
        assertNotNull(folderName(edit))
        assertEquals("""{"i":"abcdef1","t":5,"o":"apart","v":"${"V".repeat(26)}","w":"${"W".repeat(26)}"}""", editJson(edit).toString())
        val index = PeopleIndex(listOf(Person("a", "A", "", listOf("v1"))))
        assertTrue(index.with(listOf(edit)) === index)
    }

    @Test
    fun `the table of prints finds the same length and nearly the same picture`() {
        val table = assertNotNull(PrintTable.parse("""{"version":1,"seconds":1.0,"near":4,"files":{"a":[600.0,"00000000000000ff"],"b":[600.9,"000000000000000f"],"c":[700,"00000000000000ff"],"d":[600,"ffffffffffffffff"],"e":[600],"f":"x"}}"""))
        assertEquals(4, table.size)
        assertEquals(listOf("a", "b"), table.like(600.0, "00000000000000ff"))
        assertEquals(listOf("a"), table.like(599.5, "00000000000000ff"))
        assertEquals(emptyList(), table.like(0.0, "00000000000000ff"))
        assertEquals(emptyList(), table.like(600.0, ""))
        assertNull(PrintTable.parse("""{"version":2,"files":{}}"""))
        assertNull(PrintTable.parse("nothing"))
    }

    @Test
    fun `subtitles the one that stays also uses are not moved`() {
        fun row(id: String, name: String, parent: String = "amy", folder: Boolean = false) = CatalogRow(id, parent, name, folder, size = 5, hash = "H$id")
        val rows = listOf(row("root", "按人物", "", true), row("amy", "Amy", "root", true), row("a", "x.mp4"), row("b", "x.mkv"), row("s", "x.zh.srt"), row("c", "y.mp4"), row("t", "y.zh.srt"))
        val copies = Copies(CatalogView(rows.associateBy { it.id }))
        val (a, b, c) = listOf("a", "b", "c").map { id -> copies.of(rows.first { it.id == id }, "/按人物/Amy") }
        assertEquals(listOf("b" to "/_待删除/重复/按人物/Amy"), movesOf(b, listOf(a)))
        assertEquals(listOf("s", "b"), movesOf(b, listOf(c)).map { it.first })
        assertEquals(listOf("t", "c"), movesOf(c, listOf(a, b)).map { it.first })
    }
}
