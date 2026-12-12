package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportProblem
import kotlinx.serialization.json.*
import kotlin.test.*

class CloudPeopleEditsTest {
    private val initial = """{"version":1,"updated":"20261212-010000","people":[{"id":"p1","name":"A","videos":["v1"]},{"id":"p2","name":"B","videos":["v2"]}],"files":{"v1":["a",10,"","h1"],"v2":["b",10,"","h2"]},"edits":[],"ops":[]}"""
    private fun base(raw: String = initial) = PhoneIndexBase("lib", "file", "people-20261212-010000.json", raw)
    private fun project(b: PhoneIndexBase, vararg ops: PeopleEdit) = projectCloudPeople(b, uneditedPeople(b)!!, ops.toList())
    private fun result(root: JsonObject) = parsePeopleIndex(root.toString())!!
    @Test fun commandsFromDifferentClientsDeduplicateAndReplay() {
        val rename = PeopleEdit("edit001", 1, EditKind.NAME, person="p1", name="C", source="ios")
        val join = PeopleEdit("edit002", 2, EditKind.JOIN, person="p1", into="p2", source="windows")
        val first = project(base(), join, rename, rename)
        assertEquals(listOf("p2"), result(first).people.map { it.id })
        assertEquals(setOf("v1","v2"), result(first).person("p2")!!.videoIds.toSet())
        val again = project(base(first.toString()), rename, join)
        assertFalse(cloudProjectionChanged(base(first.toString()), again))
        assertEquals(2, cloudCommands(again.toString()).size)
        val undo = PeopleEdit("edit003", 3, EditKind.UNDO, undo="edit002", source="android")
        val restored = result(project(base(first.toString()), undo))
        assertEquals("C", restored.person("p1")!!.name)
        assertEquals(listOf("v1"), restored.person("p1")!!.videoIds)
        assertEquals(listOf("v2"), restored.person("p2")!!.videoIds)
        assertEquals(DoneEdit.State.UNDONE, restored.edits!!.first { it.id=="edit002" }.state)
    }
    @Test fun putTakeHideAndUndoUseStableIds() {
        val put = PeopleEdit("edit004", 1, EditKind.PUT, person="p1", name="New", video="v1")
        val first = project(base(), put)
        val newId = result(first).people.single { it.name=="New" }.id
        assertFalse(newId.startsWith("new-"))
        val take = PeopleEdit("edit005", 2, EditKind.TAKE, person=newId, video="v1")
        val hide = PeopleEdit("edit006", 3, EditKind.HIDE, person="p2")
        val second = project(base(first.toString()), take, hide)
        assertTrue(result(second).people.isEmpty())
        val undo = PeopleEdit("edit007", 4, EditKind.UNDO, undo="edit005")
        assertEquals(newId, result(project(base(second.toString()), undo)).people.single().id)
    }
    @Test fun reusedIdWithDifferentCommandFailsClosed() {
        val a = PeopleEdit("edit008", 1, EditKind.NAME, person="p1", name="X")
        assertFailsWith<ImportProblem> { project(base(), a, a.copy(name="Y")) }
    }
    @Test fun oldHubReceiptIsNotReplayedAndCannotBeUndone() {
        val root = cloudRoot(initial)
        val legacy = Json.parseToJsonElement("""[{"i":"edit009","t":1,"o":"name","s":"ok","a":"Old","b":"A"}]""")
        val old = base(JsonObject(root+("edits" to legacy)).toString())
        val r = result(project(old, PeopleEdit("edit009",1,EditKind.NAME,person="p1",name="Wrong")))
        assertEquals("A", r.person("p1")!!.name)
        assertFalse(r.edits!!.single().canUndo)
    }
    @Test fun newScanCannotReviveHiddenPeople() {
        val hide = PeopleEdit("edit011", 1, EditKind.HIDE, person="p1")
        val first = project(base(), hide)
        val source = base(first.toString())
        val plain = uneditedPeople(source)!!
        val expanded = plain.changed(people = plain.people.map {
            if (it.id == "p1") it.changed(videoIds = it.videoIds + "v3") else it
        }, files = plain.files + ("v3" to IndexedVideo("new", 10, "", "h3")))
        val next = projectCloudPeople(source, expanded, emptyList())
        assertNull(result(next).person("p1"))
        val undo = PeopleEdit("edit012", 2, EditKind.UNDO, undo="edit011")
        val restored = result(project(base(next.toString()), undo))
        assertEquals(listOf("v1", "v3"), restored.person("p1")!!.videoIds)
        assertEquals("edit011", restored.edits!!.first { it.id == "edit012" }.undoTarget)
    }

    @Test fun longNamesUseLosslessJsonCommand() {
        val edit = PeopleEdit("edit013", 123, EditKind.NAME, person="p1", name="长".repeat(60), source="windows")
        assertNull(folderName(edit))
        assertEquals(edit, parseCloudEditText(editJson(edit).toString()))
    }

    @Test fun queueFolderRoundTripsOrigin() {
        val edit = PeopleEdit("edit010", 123, EditKind.NAME, person="p1",name="New",source="ios")
        assertEquals(edit, parseCloudEditFolder(folderName(edit)!!))
    }

    @Test fun portraitCommandsReplayAcrossPlatformsAndUndo() {
        val a = "A".repeat(40)
        val b = "B".repeat(40)
        val old = PeopleEdit("look001", 1, EditKind.LOOK, person="p1", video=a, source="ios")
        val newer = PeopleEdit("look002", 2, EditKind.LOOK, person="p1", video=b, source="windows")
        val first = project(base(), newer, old, newer)
        assertEquals(b, result(first).person("p1")!!.avatarHash)
        assertEquals(2, cloudCommands(first.toString()).size)
        val undo = PeopleEdit("look003", 3, EditKind.UNDO, undo="look002", source="ios")
        assertEquals(a, result(project(base(first.toString()), undo)).person("p1")!!.avatarHash)
    }
}
