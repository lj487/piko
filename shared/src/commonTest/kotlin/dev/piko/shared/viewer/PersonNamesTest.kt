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
        assertEquals("萨库拉", japanesePersonDisplay("さくら", emptyMap()))
        assertEquals("萨库拉", japanesePersonDisplay("ｻｸﾗ", emptyMap()))
        assertEquals("乔科", japanesePersonDisplay("きょうこ", emptyMap()))
        assertNull(japanesePersonDisplay("山田", emptyMap()))
        assertNull(japanesePersonDisplay("さくらX", emptyMap()))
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
