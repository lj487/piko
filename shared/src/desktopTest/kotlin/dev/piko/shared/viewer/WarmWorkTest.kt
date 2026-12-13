package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WarmWorkTest {
    private class Memory : PikoCacheStore {
        val map = HashMap<String, String>()
        override suspend fun read(key: String): String? = map[key]
        override suspend fun write(key: String, value: String) {
            map[key] = value
        }
    }

    private class Fake(val cold: Set<String>, val missing: Set<String> = emptySet()) : WarmProbe {
        var down = false
        val asked = mutableListOf<List<String>>()
        val checked = mutableListOf<String>()

        override suspend fun links(ids: List<String>): Map<String, String> {
            if (down) throw IllegalStateException("offline")
            asked += ids
            return ids.filter { it !in missing }.associateWith { "https://cdn.test/$it" }
        }

        override suspend fun check(url: String): Warmth {
            val id = url.substringAfterLast('/')
            synchronized(checked) { checked += id }
            return if (id in cold) Warmth.COLD else Warmth.WARM
        }
    }

    private val ids = (1..250).map { "v" + it.toString().padStart(3, '0') }
    private var now = 1_000_000L
    private fun work(probe: WarmProbe, store: PikoCacheStore = Memory()) = WarmWork(store, { now }, { ids.shuffled() }, probe)

    @Test
    fun `a round checks the whole library in batches and counts the cold ones`() = runBlocking {
        val probe = Fake(cold = setOf("v001", "v150", "v250"), missing = setOf("v007"))
        val warm = work(probe).apply { open("me") }
        warm.all()
        assertEquals(listOf(100, 100, 50), probe.asked.map { it.size })
        assertEquals(249, probe.checked.size)
        val record = warm.state.value.record
        assertEquals(listOf(0L, 250, 3, 1, now), listOf(record.started, record.lastChecked.toLong(), record.lastCold.toLong(), record.lastFailed.toLong(), record.finished))
        assertTrue(!warm.state.value.running)
    }

    @Test
    fun `a round stopped halfway or cut off goes on from where it was`() = runBlocking {
        val store = Memory()
        val probe = Fake(cold = setOf("v120"))
        var batches = 0
        work(probe, store).apply { open("me") }.all { batches++ < 1 }
        // 放下以后重开（换了一个对象，进度从手机上读回来）
        val again = work(probe, store).apply { open("me") }
        assertEquals(listOf(100, 1), again.state.value.record.let { listOf(it.checked, if (it.started > 0) 1 else 0) })
        assertEquals("v100", again.state.value.record.after)
        probe.down = true
        assertFailsWith<IllegalStateException> { again.all() }
        assertEquals("v100", again.state.value.record.after, "断网不往前走")
        probe.down = false
        again.all()
        assertEquals(listOf(100, 100, 50), probe.asked.map { it.size })
        assertEquals(listOf(250, 1), again.state.value.record.let { listOf(it.lastChecked, it.lastCold) })
    }

    @Test
    fun `the regular check waits a week after a finished round`() = runBlocking {
        val probe = Fake(cold = emptySet())
        val warm = work(probe).apply { open("me") }
        warm.periodic { true }
        assertEquals(3, probe.asked.size, "还没查过：查一轮")
        now += 24 * 3600_000L
        warm.periodic { true }
        assertEquals(3, probe.asked.size, "一天以后不查")
        now += 7 * 24 * 3600_000L
        warm.periodic { true }
        assertEquals(6, probe.asked.size, "满一周再查")
    }

    @Test
    fun `a person's videos are checked once in a while`() = runBlocking {
        val probe = Fake(cold = setOf("v002"))
        val warm = work(probe).apply { open("me") }
        warm.soon(listOf("v001", "v002", "v002"))
        assertEquals(listOf("v001", "v002"), probe.checked.sorted())
        warm.soon(listOf("v001", "v002", "v003"))
        assertEquals(listOf("v001", "v002", "v003"), probe.checked.sorted(), "刚查过的不再查")
        now += 13 * 3600_000L
        warm.soon(listOf("v001"))
        assertEquals(4, probe.checked.size)
    }

    @Test
    fun `the real probe reads one byte and wakes a cold file with a plain get`() = runBlocking {
        val ranges = mutableMapOf<String, MutableList<String?>>()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { request ->
            when {
                request.url.host == "cdn.test" -> {
                    val path = request.url.encodedPath.trim('/')
                    synchronized(ranges) { ranges.getOrPut(path) { mutableListOf() } += request.headers[HttpHeaders.Range] }
                    if (path == "cold") {
                        respond("", HttpStatusCode.Forbidden, headersOf("X-Xos-Storage-Class", "archive"))
                    } else {
                        respond("x", HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange to listOf("bytes 0-0/10"), HttpHeaders.ContentLength to listOf("1")))
                    }
                }
                request.url.encodedPath.endsWith("/v1/shield/captcha/init") -> respond("""{"captcha_token":"C","expires_in":300,"url":""}""", headers = json)
                request.url.encodedPath.endsWith("/v1/auth/signin") -> respond("""{"access_token":"AT","refresh_token":"RT","sub":"U","expires_in":3600}""", headers = json)
                request.url.encodedPath.endsWith("/drive/v1/files:batchGet") -> {
                    assertEquals("FETCH", request.url.parameters["usage"])
                    val files = request.url.parameters.getAll("ids").orEmpty().filter { it != "gone" }.joinToString(",") { id ->
                        """{"id":"$id","kind":"drive#file","name":"$id.mp4","size":"10","phase":"PHASE_TYPE_COMPLETE","links":{"application/octet-stream":{"url":"https://cdn.test/$id"}}}"""
                    }
                    respond("""{"files":[$files]}""", headers = json)
                }
                else -> error("unexpected ${request.url}")
            }
        }
        val http = HttpClient(engine)
        val client = PikPakClient("mock@example.com", "pw", sessionStore = InMemorySessionStore(), httpClient = http, cdnHttpClient = http)
        try {
            val probe = PikPakWarmProbe { client }
            val links = probe.links(listOf("warm", "cold", "gone"))
            assertEquals(setOf("warm", "cold"), links.keys)
            assertEquals(Warmth.WARM, probe.check(links.getValue("warm")))
            assertEquals(Warmth.COLD, probe.check(links.getValue("cold")))
            assertEquals<List<String?>?>(listOf("bytes=0-0"), ranges["warm"])
            // 先读 1 字节看出是冷的，再发一次不带 Range 的唤醒
            assertEquals<List<String?>?>(listOf("bytes=0-0", null), ranges["cold"])
        } finally {
            http.close()
            engine.close()
        }
    }
}
