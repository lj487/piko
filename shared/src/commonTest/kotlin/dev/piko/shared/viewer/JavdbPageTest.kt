package dev.piko.shared.viewer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
class JavdbPageTest {
    @Test fun exactSearchAndDetail() {
        val search = """<a href="/v/abc"><strong>ABC-001</strong></a><a href="/v/other"><strong>ABC-010</strong></a>"""
        assertEquals(listOf("/v/abc"), JavdbPage.paths(search, "ABC-1"))
        val detail = """<strong>番號:</strong><span class="value">ABC-001</span><strong>演員:</strong><span class="value"><a href="/actors/a">A</a><a href="/actors/b">B</a></span>"""
        assertEquals(listOf("A","B"), JavdbPage.detail(detail, "ABC-1")?.actors)
        assertNull(JavdbPage.detail(detail, "ABC-2"))
        assertNull(JavdbPage.detail("Access denied", "ABC-1"))
        val clipboard = """<strong>Unrelated</strong><h2>Title</h2><a data-clipboard-text="ABC-001"></a><strong>演員:</strong><span class="value"><a>A</a></span>"""
        assertEquals(listOf("A"), JavdbPage.detail(clipboard, "ABC-1")?.actors)
        assertNull(JavdbPage.detail(clipboard, "ABC-2"))
    }
    @Test fun conflictFallsBack() {
        val a = MetadataEvidence("javdb","abc1",listOf("A"))
        val b = MetadataEvidence("javdb","abc1",listOf("B"))
        assertEquals(emptyMap(), mergeOnlineEvidence(mapOf("abc1" to a), mapOf("abc1" to b)))
    }
}
