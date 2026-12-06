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
}
