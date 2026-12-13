package dev.piko.shared.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class ReadOnlyPluginTest {
    @Test
    fun filtersAndSortsWithoutMutatingInput() {
        val input = listOf(ReadOnlyPlugin.Entry("b.mp4", 20), ReadOnlyPlugin.Entry("a.mp4", 10), ReadOnlyPlugin.Entry("b.txt", 30))
        val rules = ReadOnlyPlugin.parse("""function configure() { return {"extensions":["mp4"],"sort":"SIZE_ASC"}; }""")
        assertEquals(listOf("a.mp4", "b.mp4"), ReadOnlyPlugin.preview(rules, input).map { it.name })
        assertEquals("b.mp4", input.first().name)
    }

    @Test
    fun rejectsExecutableOrUnknownConfiguration() {
        assertFails { ReadOnlyPlugin.parse("function configure() { while(true) {} }") }
        assertFails { ReadOnlyPlugin.parse("""function configure() { return {"contains": fetch("https://example.org")}; }""") }
        assertFails { ReadOnlyPlugin.parse("""{"delete":true}""") }
        assertFails { ReadOnlyPlugin.parse("""{"minimumBytes":-1}""") }
        assertFails { ReadOnlyPlugin.parse(" ".repeat(ReadOnlyPlugin.MAX_SOURCE_CHARS + 1)) }
        assertFails { ReadOnlyPlugin.preview(ReadOnlyPlugin.Rules(), List(ReadOnlyPlugin.MAX_FILES + 1) { ReadOnlyPlugin.Entry("x", 1) }) }
    }
}
