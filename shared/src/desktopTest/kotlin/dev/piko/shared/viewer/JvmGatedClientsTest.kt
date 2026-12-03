package dev.piko.shared.viewer

import dev.piko.shared.data.GatedHttpClients
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.network.createJvmGatedClients
import dev.piko.shared.smoke.MemorySessionStore
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.batchCopy
import io.github.nihildigit.pikpak.batchDelete
import io.github.nihildigit.pikpak.batchMove
import io.github.nihildigit.pikpak.batchTrash
import io.github.nihildigit.pikpak.batchUntrash
import io.github.nihildigit.pikpak.createFolder
import io.github.nihildigit.pikpak.listFiles
import io.github.nihildigit.pikpak.openAiSubtitleSession
import io.github.nihildigit.pikpak.rename
import io.github.nihildigit.pikpak.starFiles
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 桌面和安卓入口用的就是 [createJvmGatedClients]：真实的 SDK 走一遍，看发出去的是什么。 */
class JvmGatedClientsTest {
    private val sent = CopyOnWriteArrayList<String>()
    private val gate = ViewOnlyGate()

    private val files = listOf(
        FileStat(kind = "drive#folder", id = "pending", parentId = "", name = "_待删除"),
        FileStat(kind = "drive#folder", id = "people", parentId = "", name = "按人物"),
        FileStat(kind = "drive#folder", id = "p1", parentId = "people", name = "甲"),
        FileStat(kind = "drive#file", id = "v1", parentId = "p1", name = "a.mp4"),
    )

    // 移动发出去以后，假网盘把文件放到目标文件夹：删除移完会去核对
    @Volatile
    private var movedTo: Pair<String, String>? = null

    private fun FileStat.json() =
        """{"kind":"$kind","id":"$id","parent_id":"${movedTo?.takeIf { it.first == id }?.second ?: parentId}","name":"$name","size":"1","mime_type":"","trashed":false,"phase":"PHASE_TYPE_COMPLETE"}"""

    private val handler: MockRequestHandler = { request ->
        val path = request.url.encodedPath
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        sent += "${request.method.value} ${request.url.protocol.name} $path $body"
        val text = when {
            path.endsWith("/v1/shield/captcha/init") -> """{"captcha_token":"C","expires_in":300,"url":""}"""
            path.endsWith("/v1/auth/signin") -> """{"access_token":"AT","refresh_token":"RT","sub":"U","expires_in":3600}"""
            request.method == HttpMethod.Get && path == "/drive/v1/files" ->
                """{"files":[${files.filter { it.parentId == request.url.parameters["parent_id"].orEmpty() }.joinToString(",") { it.json() }}],"next_page_token":""}"""
            request.method == HttpMethod.Get && path == "/drive/v1/files:batchGet" ->
                """{"files":[${files.filter { it.id in request.url.parameters.getAll("ids").orEmpty() }.joinToString(",") { it.json() }}],"next_page_token":""}"""
            request.method == HttpMethod.Get && path.startsWith("/drive/v1/tasks") ->
                """{"id":"T","phase":"PHASE_TYPE_COMPLETE","tasks":[{"id":"T","phase":"PHASE_TYPE_COMPLETE"}],"next_page_token":""}"""
            path.endsWith(":batchMove") -> {
                if ("\"v1\"" in body && "\"pending\"" in body) movedTo = "v1" to "pending"
                """{"task_id":"T","ids":["x"]}"""
            }
            else -> """{"task_id":"T","ids":["x"]}"""
        }
        respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    }

    private fun clients(): GatedHttpClients {
        val mock: io.ktor.client.HttpClientConfig<MockEngineConfig>.() -> Unit = { engine { addHandler(handler) } }
        return createJvmGatedClients(gate, MockEngine, api = mock, cdn = mock)
    }

    private fun sdk(clients: GatedHttpClients) = PikPakClient(
        account = "mock@example.com",
        password = "pw",
        sessionStore = InMemorySessionStore(),
        httpClient = clients.api,
        cdnHttpClient = clients.cdn,
    )

    private val writes: List<String>
        get() = sent.filter { !it.startsWith("GET ") && "/v1/auth/" !in it && "/v1/shield/" !in it }

    @AfterTest
    fun reset() {
        ViewerMode.gate = null
        ViewerMode.data = null
    }

    @Test
    fun `nothing that changes the drive leaves the device`() = runBlocking {
        val clients = clients()
        val client = sdk(clients)
        assertEquals(2, client.listFiles("").size)
        val attempts: List<suspend () -> Unit> = listOf(
            { client.rename("v1", "x.mp4") },
            { client.createFolder("", "x"); Unit },
            { client.batchTrash(listOf("v1")) },
            { client.batchDelete(listOf("v1")) },
            { client.batchUntrash(listOf("v1")) },
            { client.batchMove(listOf("v1"), "pending") },
            { client.batchCopy(listOf("v1"), "pending"); Unit },
            { client.starFiles(listOf("v1")) },
            { clients.cdn.put("https://vip-lixian-07.mypikpak.com/upload"); Unit },
            { clients.cdn.post("https://vip-lixian-07.mypikpak.com/upload"); Unit },
            { clients.api.config { }.post("https://api-drive.mypikpak.com/drive/v1/files"); Unit },
        )
        for (attempt in attempts) assertFailsWith<ViewOnlyException> { attempt() }
        assertEquals(emptyList(), writes)
        clients.cdn.get("https://dl-z01a-0001.mypikpak.com/download/")
        client.close()
    }

    @Test
    fun `the AI subtitle socket is refused before it connects`() = runBlocking {
        val client = sdk(clients())
        client.listFiles("")
        val before = sent.size
        val failure = runCatching {
            client.openAiSubtitleSession("wss://subs.mypikpak.com/ws", io.github.nihildigit.pikpak.AiSubtitleStart("g", "v1", "v1", "zh"))
        }.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it is ViewOnlyException }, failure.toString())
        assertEquals(emptyList(), sent.drop(before).filter { " ws" in it })
        client.close()
    }

    @Test
    fun `deleting is one move into the pending folder`() = runBlocking {
        val client = sdk(clients())
        client.moveToPendingDelete(gate, listOf("v1"))
        assertEquals(1, writes.size)
        assertTrue(writes.single().startsWith("POST https /drive/v1/files:batchMove"), writes.single())
        assertTrue("\"parent_id\":\"pending\"" in writes.single(), writes.single())
        client.close()
    }

    @Test
    fun `the viewer refuses to start without gated clients`() {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            ViewerMode.gate = gate
            assertFailsWith<IllegalStateException> { PikoClientManager(MemorySessionStore(), scope) }
            PikoClientManager(MemorySessionStore(), scope, gated = clients())
            ViewerMode.gate = null
            PikoClientManager(MemorySessionStore(), scope)
        } finally {
            scope.cancel()
        }
    }
}
