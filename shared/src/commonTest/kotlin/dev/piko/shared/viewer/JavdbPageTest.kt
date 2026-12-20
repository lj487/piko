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
    @Test fun verifiedActorAndRestrictedPhotoSource() {
        val detail = """<strong>ID:</strong><span class="value">ABC-001</span><strong>Actor:</strong><span class="value"><a href="/actors/a">A</a><a href="/actors/b">B</a></span>"""
        assertEquals("/actors/b", JavdbPage.actorPath(detail, "ABC-1", "B"))
        assertNull(JavdbPage.actorPath(detail, "ABC-2", "B"))
        assertNull(JavdbPage.actorPath(detail, "ABC-1", "C"))
        assertNull(JavdbPage.actorPath(detail.replace(">A<", ">B<"), "ABC-1", "B"))
        val image = """<span class="actor-avatar" style="background-image:url('//c0.javedge.example/actors/b.jpg')"></span>"""
        assertNull(JavdbPage.portrait(image))
        assertEquals("https://cdn.javdb.com/actors/b.jpg", JavdbPage.portrait(image.replace("c0.javedge.example", "cdn.javdb.com")))
        assertEquals("https://javdb.com/actors/b.jpg", JavdbPage.portrait("""<img src="/actors/b.jpg">"""))
        assertNull(JavdbPage.portrait("""<img src="/actors/default.jpg">"""))
        assertNull(JavdbPage.portrait("""<img src="https://javdb.com.example/actors/b.jpg">"""))
        assertNull(JavdbPage.portrait("""<img src="/actors/a.jpg"><img src="/actors/b.jpg">"""))
    }
    @Test fun portraitUsesOnlySoloPostersEvenWhenTheLatestVideoHasNone() {
        val a = Person("a", "A", videoIds = listOf("missing", "shared", "solo", "another"))
        val b = Person("b", "B", videoIds = listOf("shared"))
        val index = PeopleIndex(people = listOf(a, b), posters = mapOf("shared" to "bad", "solo" to "good", "another" to "good"))
        assertEquals(listOf("good"), index.portraitPosters(a))
        assertEquals(emptyList(), index.portraitPosters(b))
    }
    @Test fun conflictFallsBack() {
        val a = MetadataEvidence("javdb","abc1",listOf("A"))
        val b = MetadataEvidence("javdb","abc1",listOf("B"))
        assertEquals(emptyMap(), mergeOnlineEvidence(mapOf("abc1" to a), mapOf("abc1" to b)))
    }
}
