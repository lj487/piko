package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportProblem
import kotlin.test.assertFailsWith
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneIndexTest {
    private val base = """{"version":1,"updated":"20261201-100000","people":[{"id":"p1","name":"Amy","avatar":"A1","kinds":["person"],"latest":"2026-11-01","videos":["v1","v2"],"also":["Amie"]}],""" +
        """"posters":{"v1":"P1"},"recent":["v2"],"subtitled":["v1"],"edits":[{"id":"e1","at":1700000000,"o":"name","a":"Amy","b":"Amy B","state":"ok"}],"ops":["hide","name"],""" +
        """"future":{"x":1},"files":{"v1":["a.mp4",10,"2026-11-01T00:00:00","H1"],"v2":["b.mp4",20,"2026-11-02T00:00:00","H2"]}}"""

    private fun root(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `what the phone writes reads back the same and keeps what the computer wrote`() {
        val index = assertNotNull(parsePeopleIndex(base))
        val newcomer = Person("p2", "Bea", "B2", listOf("v3"), kinds = setOf(PersonKind.CODE), latest = "2026-12-02T00:00:00")
        val grown = index.changed(
            people = index.people + newcomer,
            recent = listOf("v3", "v2"),
            files = index.files + ("v3" to IndexedVideo("c.mp4", 30, "2026-12-02T00:00:00", "H3")),
        )
        val text = phoneIndexText(grown, base, "20261203-120000")
        val back = assertNotNull(parsePeopleIndex(text))
        assertEquals(grown.people.map { listOf(it.id, it.name, it.avatarHash, it.videoIds, it.kinds, it.latest, it.also) }, back.people.map { listOf(it.id, it.name, it.avatarHash, it.videoIds, it.kinds, it.latest, it.also) })
        assertEquals(grown.posters, back.posters)
        assertEquals(grown.recent, back.recent)
        assertEquals(grown.subtitled, back.subtitled)
        assertEquals(grown.files.mapValues { listOf(it.value.name, it.value.size, it.value.created, it.value.hash) }, back.files.mapValues { listOf(it.value.name, it.value.size, it.value.created, it.value.hash) })
        assertEquals(index.ops, back.ops)
        assertEquals("20261203-120000", back.updated)
        // 电脑写的改动记录、以后加的项原样带上
        assertEquals(root(base)["edits"], root(text)["edits"])
        assertEquals(root(base)["future"], root(text)["future"])
        assertTrue(isPhoneIndex(text))
        assertFalse(isPhoneIndex(base))
        assertTrue(PHONE_INDEX_NAME.matches("people-20261203-120000$PHONE_INDEX_SUFFIX"))
        // 电脑同一秒写的排在前面，时间晚的总是新的
        assertTrue("people-20261203-120000.json" > "people-20261203-120000$PHONE_INDEX_SUFFIX")
        assertTrue("people-20261203-120001.json" > "people-20261203-120000$PHONE_INDEX_SUFFIX")
    }

    @Test
    fun `a first phone index needs no computer metadata`() {
        val first = Person("p1", "Amy", "", listOf("v1"), kinds = setOf(PersonKind.PERSON))
        val text = phoneIndexText(PeopleIndex(listOf(first)), "", "20261203-120000")
        assertTrue(isPhoneIndex(text))
        assertEquals("p1", assertNotNull(parsePeopleIndex(text)).withVideo("v1")?.id)
        assertFalse(assertNotNull(parseChoices(choicesText(ViewerChoices()))).autoPeopleIndex)
        assertTrue(assertNotNull(parseChoices(choicesText(ViewerChoices(autoPeopleIndex = true)))).autoPeopleIndex)
    }

    @Test
    fun `the time in the name goes both ways and odd ones are refused`() {
        val millis = assertNotNull(stampMillis("20261203-120000", TimeZone.UTC))
        assertEquals("20261203-120000", stampOf(millis, TimeZone.UTC))
        assertNull(stampMillis("2026-12-03", TimeZone.UTC))
        assertNull(stampMillis("20261340-990000", TimeZone.UTC))
    }

    @Test
    fun `the digest changes with what is shown and nothing else`() {
        val index = assertNotNull(parsePeopleIndex(base))
        assertEquals(indexDigest(index), indexDigest(assertNotNull(parsePeopleIndex(base))))
        assertNotEquals(indexDigest(index), indexDigest(index.changed(people = index.people.map { it.changed(avatarHash = "NEW") })))
        assertNotEquals(indexDigest(index), indexDigest(index.without(setOf("v2"))))
    }

    @Test
    fun `manual preview records exact content and rejects a changed base or account`() {
        val source = PhoneIndexBase("folder", "file", "people-20261201-100000.json", base)
        val index = assertNotNull(source.index)
        val draft = makePhoneIndexDraft(42, "owner", source, index, "directory-a")
        assertEquals(42L, draft.preview.id)
        assertEquals(1, draft.preview.people)
        assertEquals(2, draft.preview.videos)
        assertEquals(2, draft.preview.assigned)
        assertEquals(1, draft.preview.subtitles)
        assertTrue(draft.preview.unchanged)
        assertEquals(root(base)["future"], root(draft.text)["future"])
        requireCurrentIndexDraft(draft, "owner", source, "directory-a")
        assertFailsWith<ImportProblem> { requireCurrentIndexDraft(draft, "other", source, "directory-a") }
        assertFailsWith<ImportProblem> { requireCurrentIndexDraft(draft, "owner", source.copy(file = "new"), "directory-a") }
        assertFailsWith<ImportProblem> { requireCurrentIndexDraft(draft, "owner", source.copy(raw = base.replace("Amy", "New")), "directory-a") }
        assertFailsWith<ImportProblem> { requireCurrentIndexDraft(draft, "owner", source, "directory-b") }
        val changed = index.changed(people = index.people.map { it.changed(also = listOf("Different")) })
        assertFalse(makePhoneIndexDraft(43, "owner", source, changed, "directory-a").preview.unchanged)
        assertFailsWith<ImportProblem> { makePhoneIndexDraft(44, "owner", source, PeopleIndex(emptyList()), "directory-a") }
    }

    @Test
    fun `draft directory fingerprint notices video and subtitle changes`() {
        val root = CatalogRow("folder", "", "按人物", true)
        val child = CatalogRow("person", "folder", "Example", true)
        val video = CatalogRow("video", "person", "a.mp4", false, 100, "HASH")
        val sub = CatalogRow("sub", "person", "a.srt", false, 5, "SUB")
        fun digest(vararg rows: CatalogRow) = indexCatalogDigest(CatalogView(rows.associateBy { it.id }))
        val before = digest(root, child, video, sub)
        assertEquals(before, digest(sub, video, child, root))
        assertNotEquals(before, digest(root, child, video))
        assertNotEquals(before, digest(root, child, CatalogRow("video", "person", "b.mp4", false, 100, "HASH"), sub))
        assertNotEquals(before, digest(root, CatalogRow("person", "folder", "Renamed", true), video, sub))
    }
}
