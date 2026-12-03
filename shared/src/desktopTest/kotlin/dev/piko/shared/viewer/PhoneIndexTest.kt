package dev.piko.shared.viewer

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
    fun `it is written only when the computer has been away and something changed`() {
        val hour = 3600_000L
        val now = 100 * hour
        // 电脑的是一天以内的：不写
        assertFalse(shouldWritePhoneIndex(now, baseAt = now - 10 * hour, lastAt = 0, ours = false))
        assertTrue(shouldWritePhoneIndex(now, baseAt = now - 25 * hour, lastAt = 0, ours = false))
        // 手机刚写过：六小时以内不再写
        assertFalse(shouldWritePhoneIndex(now, baseAt = now - 5 * hour, lastAt = now - 5 * hour, ours = true))
        assertTrue(shouldWritePhoneIndex(now, baseAt = now - 7 * hour, lastAt = now - 7 * hour, ours = true))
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
}
