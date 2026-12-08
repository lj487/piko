package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.RuleData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PersonNamesTest {
    @Test
    fun resolvesCompatibilityFormsAndConfirmedAliases() {
        val prior = PeopleIndex(listOf(Person("stable", "中文名")))
        val rules = RuleData(Json.parseToJsonElement(
            """{"names":{"原かな":"中文名"},"person_aliases":[["ＡＢ　かな","中文名"]]}""",
        ).jsonObject)
        val resolver = PersonNames(prior, rules)
        assertEquals("中文名", resolver.resolve("ab かな"))
        assertEquals("中文名", resolver.resolve(" 原かな "))
        assertEquals("中文名", resolver.resolve("中文名　"))
    }

    @Test
    fun ambiguousNamesStayUnassigned() {
        val prior = PeopleIndex(listOf(Person("one", "甲"), Person("two", "乙"), Person("three", "乙")))
        val rules = RuleData(Json.parseToJsonElement("""{"person_aliases":[["かな","甲"],["かな","乙"]]}""").jsonObject)
        val resolver = PersonNames(prior, rules)
        assertNull(resolver.resolve("かな"))
        assertNull(resolver.resolve("乙"))
    }

    @Test
    fun generatesDisplayNamesWithoutGuessingKanjiReadings() {
        assertEquals("樱泽", japanesePersonDisplay("桜沢", emptyMap()))
        assertEquals("樱泽", japanesePersonDisplay("桜澤", emptyMap()))
        assertEquals("樱々㐀", japanesePersonDisplay("桜々㐀", emptyMap()))
        assertEquals("萨库拉", japanesePersonDisplay("さくら", emptyMap()))
        assertEquals("萨库拉", japanesePersonDisplay("ｻｸﾗ", emptyMap()))
        assertEquals("乔科", japanesePersonDisplay("きょうこ", emptyMap()))
        assertNull(japanesePersonDisplay("山田", emptyMap()))
        assertNull(japanesePersonDisplay("さくらX", emptyMap()))
    }

    @Test
    fun translatesExistingOriginalCodeNamesButPreservesManualNamesAndIds() {
        val raw = "桜沢"
        val original = Person(personIdOf(raw), raw, videoIds = listOf("v1"), kinds = setOf(PersonKind.CODE))
        val sameDisplay = Person(personIdOf("桜澤"), "桜澤", videoIds = listOf("v2"), kinds = setOf(PersonKind.CODE))
        val manual = Person("stable-manual", "さくら", videoIds = listOf("v3"), kinds = setOf(PersonKind.CODE))
        val index = PeopleIndex(listOf(original, sameDisplay, manual))
        val result = PersonNames(index, null).applyConfirmedDisplay(index)
        assertEquals(listOf(original.id, sameDisplay.id, manual.id), result.people.map { it.id })
        assertEquals(listOf("樱泽", "樱泽", "さくら"), result.people.map { it.name })
        assertEquals(raw, result.people.first().automaticNameSource)
        assertEquals(listOf(raw), result.people.first().also)
        assertEquals(listOf("v1"), result.people.first().videoIds)
        assertEquals(result.people, PersonNames(result, null).applyConfirmedDisplay(result).people)
        assertEquals("爱绘", japanesePersonDisplay("愛絵", emptyMap()))
    }

    @Test
    fun confirmedMergePreservesBothSourceIdentitiesAndVideoAssignments() {
        val first = Person("one", "甲", videoIds = listOf("v1"), sourceIds = setOf("avbase:7"))
        val second = Person("two", "乙", videoIds = listOf("v2"), sourceIds = setOf("avbase:8"))
        val index = PeopleIndex(listOf(first, second))
        val joined = index.with(listOf(PeopleEdit("merge", 1, EditKind.JOIN, person = first.id, into = second.id)))
        val result = parsePeopleIndex(phoneIndexText(joined, "{}", "20261206-120000"))!!.people.single()
        assertEquals(second.id, result.id)
        assertEquals(setOf("v1", "v2"), result.videoIds.toSet())
        assertEquals(setOf("avbase:7", "avbase:8"), result.sourceIds)
        assertEquals(listOf("甲"), result.also)
    }

    @Test
    fun confirmedNameReplacesAutomaticDisplayWithoutChangingIdentity() {
        val raw = "さくら"
        val person = Person("stable", "萨库拉", videoIds = listOf("video"), automaticNameSource = raw)
        val rules = RuleData(Json.parseToJsonElement("""{"names":{"さくら":"小樱"}}""").jsonObject)
        val index = PeopleIndex(listOf(person))
        val resolved = PersonNames(index, rules).applyConfirmedDisplay(index).people.single()
        assertEquals("stable", resolved.id)
        assertEquals("小樱", resolved.name)
        assertEquals(listOf("video"), resolved.videoIds)
        assertEquals(listOf(raw), resolved.also)
        assertNull(resolved.automaticNameSource)
        val manuallyRenamed = index.changed(people = listOf(person.changed(name = "人工名")))
        assertEquals("人工名", PersonNames(manuallyRenamed, rules).applyConfirmedDisplay(manuallyRenamed).people.single().name)
    }
}
