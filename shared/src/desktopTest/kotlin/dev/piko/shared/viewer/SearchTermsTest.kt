package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals

class SearchTermsTest {
    private fun terms(vararg added: String, most: Int = 4) = SearchTerms(most).apply { added.forEach(::add) }

    @Test
    fun `the newest first and each once`() {
        assertEquals(listOf("c", "b", "a"), terms("a", "b", "c").flow.value)
        assertEquals(listOf("A", "c", "b"), terms("a", "b", "c", "A").flow.value)
        assertEquals(listOf("f", "e", "d", "c"), terms("a", "b", "c", "d", "e", "f").flow.value)
    }

    @Test
    fun `a word typed on is one word`() {
        assertEquals(listOf("anna bell", "x"), terms("x", "an", "anna", "anna  bell ").flow.value)
        assertEquals(listOf("an", "y", "anna"), terms("anna", "y", "an").flow.value)
    }

    @Test
    fun `nothing and far too long is not kept`() {
        assertEquals(emptyList(), terms("", "   ", "x".repeat(61)).flow.value)
    }

    @Test
    fun `one or all can be taken away`() {
        val some = terms("a", "b", "c")
        some.remove("b")
        assertEquals(listOf("c", "a"), some.flow.value)
        some.clear()
        assertEquals(emptyList(), some.flow.value)
    }
}
