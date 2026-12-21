package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.data.isPikoInternalFolderName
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
import io.github.nihildigit.pikpak.rename
import io.github.nihildigit.pikpak.starFiles
import io.github.nihildigit.pikpak.startUpload
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewOnlyGateTest {
    private val drive = "api-drive.mypikpak.com"
    private val user = "user.mypikpak.com"
    private val dav = "api-dav.mypikpak.com"
    private val movePath = "/drive/v1/files:batchMove"

    private fun ViewOnlyGate.ask(
        method: String,
        host: String,
        path: String,
        body: String? = null,
        protocol: String = "https",
        hasQuery: Boolean = false,
    ) = allows(method, protocol, host, path, hasQuery, body)

    @Test
    fun `retention permission only allows verified index ids`() = runBlocking {
        val gate = ViewOnlyGate()
        val path = "/drive/v1/files:batchTrash"
        gate.permittingIndexTrash(setOf("old-index")) {
            assertTrue(gate.ask("POST", drive, path, """{"ids":["old-index"]}"""))
            assertFalse(gate.ask("POST", drive, path, """{"ids":["old-index","video"]}"""))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files:batchDelete", """{"ids":["old-index"]}"""))
        }
        assertFalse(gate.ask("POST", drive, path, """{"ids":["old-index"]}"""))
    }

    @Test
    fun `reading and signing in go through`() {
        val gate = ViewOnlyGate()
        for (path in listOf(
            "/drive/v1/files", "/drive/v1/files/abc", "/drive/v1/files:batchGet", "/drive/v1/about", "/drive/v1/tasks",
            "/drive/v1/events", "/drive/v1/share/list", "/drive/v1/resource/cid", "/vip/v1/quantity/list",
            "/webdav/v1/applications", "/decompress/v1/progress", "/oracle/subtitle",
        )) {
            assertTrue(gate.ask("GET", drive, path), path)
        }
        assertTrue(gate.ask("GET", "dl-z01a-0001.mypikpak.com", "/download/"))
        assertTrue(gate.ask("HEAD", "dl-z01a-0001.mypikpak.com", "/download/"))
        for (root in listOf("mypikpak.com", "mypikpak.net", "pikpak.me", "pikpakdrive.com")) {
            for (path in listOf("/v1/auth/signin", "/v1/auth/token", "/v1/auth/device/code", "/v1/shield/captcha/init")) {
                assertTrue(gate.ask("POST", "user.$root", path), "$root$path")
            }
        }
        assertTrue(gate.ask("POST", "config.mypikpak.com", "/config/v1/high_availability", "{}"))
    }

    /** SDK 3.1.0 里全部会写东西的请求，逐个列出。 */
    @Test
    fun `every writing call is refused`() {
        val gate = ViewOnlyGate()
        val writes = listOf(
            // 新建、秒传、离线下载、分片上传都是它
            "POST" to "/drive/v1/files",
            "PATCH" to "/drive/v1/files/abc",
            "PATCH" to "/drive/v1/files/trash:empty",
            "DELETE" to "/drive/v1/files",
            "DELETE" to "/drive/v1/files/abc",
            "POST" to "/drive/v1/files:batchMove",
            "POST" to "/drive/v1/files:batchCopy",
            "POST" to "/drive/v1/files:batchTrash",
            "POST" to "/drive/v1/files:batchUntrash",
            "POST" to "/drive/v1/files:batchDelete",
            "POST" to "/drive/v1/files:star",
            "POST" to "/drive/v1/files:unstar",
            "POST" to "/drive/v1/files/pack",
            "POST" to "/drive/v1/files/unpack",
            "POST" to "/drive/v1/tasks:clear",
            "DELETE" to "/drive/v1/tasks",
            "POST" to "/drive/v1/events",
            "POST" to "/drive/v1/events:clear",
            "POST" to "/drive/v1/events:delete",
            "POST" to "/drive/v1/share",
            "POST" to "/drive/v1/share/restore",
            "POST" to "/drive/v1/share:batchDelete",
            "POST" to "/drive/v1/resource/list",
            "POST" to "/decompress/v1/list",
            "POST" to "/decompress/v1/decompress",
            "POST" to "/webdav/v1/application",
            "PATCH" to "/webdav/v1/application",
            "DELETE" to "/webdav/v1/application",
            "POST" to "/webdav/v1/renew-password",
            "POST" to "/webdav/v1/toggle-enable",
        )
        for ((method, path) in writes) {
            for (host in listOf(drive, dav, user, "vip-lixian-07.mypikpak.com")) {
                assertFalse(gate.ask(method, host, path, "{}"), "$method $host$path")
            }
        }
        // 上传到对象存储
        assertFalse(gate.ask("PUT", "vip-lixian-07.mypikpak.com", "/upload"))
        assertFalse(gate.ask("POST", "vip-lixian-07.mypikpak.com", "/upload"))
    }

    @Test
    fun `lookalike hosts and other schemes do not pass`() {
        val gate = ViewOnlyGate()
        assertFalse(gate.ask("POST", "user.mypikpak.com.evil.test", "/v1/auth/signin"))
        assertFalse(gate.ask("POST", "evil.test", "/v1/auth/signin"))
        assertFalse(gate.ask("POST", user, "/v1/auth/signin", protocol = "http"))
        assertFalse(gate.ask("POST", user, "/v1/auth/revoke"))
        assertFalse(gate.ask("POST", drive, "/v1/auth/signin"))
        assertFalse(gate.ask("GET", "subs.mypikpak.com", "/ws", protocol = "wss"))
        assertFalse(gate.ask("GET", "subs.mypikpak.com", "/ws", protocol = "ws"))
        assertFalse(gate.ask("OPTIONS", drive, "/drive/v1/files"))
    }

    @Test
    fun `a move passes only for the permitted files and folder`() = runBlocking {
        val gate = ViewOnlyGate()
        gate.writes = ViewerWrites.LIBRARY
        fun body(parent: String, vararg ids: String) =
            """{"ids":[${ids.joinToString(",") { "\"$it\"" }}],"to":{"parent_id":"$parent"}}"""
        assertFalse(gate.ask("POST", drive, movePath, body("pending", "a")))
        gate.permittingMove(setOf("a", "b"), "pending") {
            assertTrue(gate.ask("POST", drive, movePath, body("pending", "a", "b")))
            assertTrue(gate.ask("POST", drive, movePath, body("pending", "a")))
            assertFalse(gate.ask("POST", drive, movePath, body("pending", "a", "c")))
            assertFalse(gate.ask("POST", drive, movePath, body("elsewhere", "a")))
            assertFalse(gate.ask("POST", drive, movePath, body("", "a")))
            assertFalse(gate.ask("POST", drive, movePath, body("pending")))
            assertFalse(gate.ask("POST", drive, movePath, null))
            assertFalse(gate.ask("POST", drive, movePath, "not json"))
            assertFalse(gate.ask("POST", drive, movePath, body("pending", "a"), hasQuery = true))
            assertFalse(gate.ask("POST", "other.test", movePath, body("pending", "a")))
            assertFalse(gate.ask("POST", drive, movePath, """{"ids":["a"],"to":{"parent_id":"pending"},"extra":1}"""))
            assertFalse(gate.ask("POST", drive, movePath, """{"ids":["a"],"to":{"parent_id":"pending","space":"x"}}"""))
            // 许可期间，别的写操作照样拦
            assertFalse(gate.ask("POST", drive, "/drive/v1/files:batchDelete", """{"ids":["a"]}"""))
        }
        assertFalse(gate.ask("POST", drive, movePath, body("pending", "a")))
    }

    @Test
    fun `the permit ends when the move fails`() = runBlocking {
        val gate = ViewOnlyGate()
        gate.writes = ViewerWrites.LIBRARY
        assertFailsWith<IllegalStateException> { gate.permittingMove(setOf("a"), "pending") { error("boom") } }
        assertFalse(gate.ask("POST", drive, movePath, """{"ids":["a"],"to":{"parent_id":"pending"}}"""))
    }

    @Test
    fun `a folder passes only with the permitted name in the permitted place`() = runBlocking {
        val gate = ViewOnlyGate()
        val files = "/drive/v1/files"
        val name = "e1-abcdefgh"
        fun body(parent: String = "changes", folder: String = name, kind: String = "drive#folder", more: String = "") =
            """{"kind":"$kind","parent_id":"$parent","name":"$folder"$more}"""
        assertFalse(gate.ask("POST", drive, files, body()))
        gate.permittingFolder("changes", name) {
            assertTrue(gate.ask("POST", drive, files, body()))
            assertFalse(gate.ask("POST", drive, files, body(parent = "elsewhere")))
            assertFalse(gate.ask("POST", drive, files, body(folder = "e1-abcdefgi")))
            assertFalse(gate.ask("POST", drive, files, body(kind = "drive#file")))
            assertFalse(gate.ask("POST", drive, files, body(more = ""","upload_type":"UPLOAD_TYPE_URL"""")))
            assertFalse(gate.ask("POST", drive, files, """{"kind":"drive#folder","name":"$name"}"""))
            assertFalse(gate.ask("POST", drive, files, null))
            assertFalse(gate.ask("POST", drive, files, body(), hasQuery = true))
            assertFalse(gate.ask("POST", "other.test", files, body()))
            assertFalse(gate.ask("PATCH", drive, "$files/abc", body()))
            assertFalse(gate.ask("POST", drive, movePath, """{"ids":["a"],"to":{"parent_id":"changes"}}"""))
        }
        assertFalse(gate.ask("POST", drive, files, body()))
        for (other in listOf("", "随便", "e2-abcdefgh", "e1-abc", "e1-abc/defgh")) {
            assertFailsWith<IllegalArgumentException>(other) { gate.permittingFolder("changes", other) {} }
        }
        assertFailsWith<IllegalArgumentException> { gate.permittingFolder("", name) {} }
        assertFailsWith<IllegalStateException> { gate.permittingFolder("changes", name) { error("boom") } }
        assertFalse(gate.ask("POST", drive, files, body()))
    }

    // 以下用真实的 SDK 走一遍：请求要么没有发出，要么发得和放行表一致

    private class Cloud(var files: List<FileStat>, private val refuse: (Cloud) -> String? = { null }) {
        val writes = CopyOnWriteArrayList<String>()
        val gate = ViewOnlyGate()
        private fun FileStat.json() =
            """{"kind":"$kind","id":"$id","parent_id":"$parentId","name":"$name","size":"1","mime_type":"","trashed":$trashed,"phase":"PHASE_TYPE_COMPLETE"}"""

        private fun page(files: List<FileStat>) = """{"files":[${files.joinToString(",") { it.json() }}],"next_page_token":""}"""

        private val engine = MockEngine { request ->
            val path = request.url.encodedPath
            if (path.endsWith("files:batchMove")) {
                refuse(this@Cloud)?.let { return@MockEngine respond(it, HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json")) }
            }
            val text = when {
                path.endsWith("/v1/shield/captcha/init") -> """{"captcha_token":"C","expires_in":300,"url":""}"""
                path.endsWith("/v1/auth/signin") -> """{"access_token":"AT","refresh_token":"RT","sub":"U","expires_in":3600}"""
                request.method == HttpMethod.Get && path == "/drive/v1/files" -> page(files.filter { it.parentId == request.url.parameters["parent_id"].orEmpty() })
                request.method == HttpMethod.Get && path == "/drive/v1/files:batchGet" -> {
                    val ids = request.url.parameters.getAll("ids").orEmpty()
                    page(files.filter { it.id in ids })
                }
                request.method == HttpMethod.Get && path.startsWith("/drive/v1/tasks") ->
                    """{"id":"T","phase":"PHASE_TYPE_COMPLETE","tasks":[{"id":"T","phase":"PHASE_TYPE_COMPLETE"}],"next_page_token":""}"""
                else -> {
                    val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
                    writes += "${request.method.value} $path $body"
                    if (path.endsWith("files:batchMove")) {
                        val ids = Regex("\"ids\":\\[([^]]*)]").find(body)?.groupValues?.get(1).orEmpty().split(',').map { it.trim('"') }.toSet()
                        val to = Regex("\"parent_id\":\"([^\"]*)\"").find(body)?.groupValues?.get(1).orEmpty()
                        files = files.map { if (it.id in ids) it.copy(parentId = to) else it }
                    }
                    if (path == "/drive/v1/files" && body.contains("UPLOAD_TYPE_URL")) {
                        """{"task":{"id":"T","phase":"PHASE_TYPE_RUNNING","file_id":"v1","file_name":"clip.mkv"}}"""
                    } else if (path == "/drive/v1/files" && body.contains("drive#folder") && body.contains("\"name\":\"_导入中\"")) {
                        """{"file":{"id":"incoming","kind":"drive#folder","name":"_导入中"}}"""
                    } else {
                        """{"task_id":"T","ids":["x"]}"""
                    }
                }
            }
            respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val http = HttpClient(engine) { installViewOnlyGate(gate) }
        val client = PikPakClient(
            account = "mock@example.com",
            password = "pw",
            sessionStore = InMemorySessionStore(),
            httpClient = http,
        )
    }

    private fun folder(id: String, name: String, parent: String = "") = FileStat(kind = "drive#folder", id = id, parentId = parent, name = name)
    private fun file(id: String, name: String, parent: String) = FileStat(kind = "drive#file", id = id, parentId = parent, name = name)

    @Test
    fun `only library or full mode can create the import folder at the root`() = runBlocking<Unit> {
        val cloud = Cloud(emptyList())
        try {
            val imports = PikPakImportCloud(cloud.client, cloud.gate)
            assertFailsWith<ViewOnlyException> { imports.mkdir("", "_导入中") }
            assertTrue(cloud.writes.isEmpty())
            cloud.gate.writes = ViewerWrites.LIBRARY
            assertEquals("incoming", imports.mkdir("", "_导入中"))
            assertFailsWith<IllegalArgumentException> { imports.mkdir("", "other") }
            assertFailsWith<ViewOnlyException> { cloud.client.createFolder("", "_导入中") }
            assertEquals(1, cloud.writes.size)
        } finally {
            cloud.client.close()
        }
    }

    @Test
    fun `ed2k import requires library permissions and submits the exact URL`() = runBlocking<Unit> {
        val cloud = Cloud(emptyList())
        val link = "ed2k://|file|clip.mkv|123456|0123456789abcdef0123456789abcdef|/"
        try {
            val importer = PikPakImportCloud(cloud.client, cloud.gate)
            assertFailsWith<ViewOnlyException> { importer.add(link, "incoming") }
            assertTrue(cloud.writes.isEmpty())
            cloud.gate.writes = ViewerWrites.LIBRARY
            val result = importer.add(link, "incoming")
            assertEquals("T", result.taskId)
            val request = cloud.writes.single()
            assertTrue(request.contains("\"parent_id\":\"incoming\"") && request.contains("\"url\":\"$link\""), request)
            assertFailsWith<IllegalArgumentException> {
                cloud.gate.permittingOffline("incoming", "ed2k://|server|localhost|4661|/") {}
            }
        } finally {
            cloud.client.close()
        }
    }

    private val library = listOf(
        folder("people", "按人物"),
        folder("pending", "_待删除"),
        folder("p1", "某人", "people"),
        file("v1", "片名.mp4", "p1"),
        file("v2", "片名.第二段.mp4", "p1"),
        folder("subs", "字幕", "p1"),
        file("s1", "片名.zh.srt", "subs"),
        file("s2", "片名.第二段.zh.srt", "subs"),
        file("s3", "片名.ja.2.srt", "subs"),
        file("s4", "别的.zh.srt", "subs"),
        file("n1", "片名.txt", "p1"),
    )

    @Test
    fun `stopping an offline task only allows the requested task with files retained`() = runBlocking {
        val gate = ViewOnlyGate()
        val route = "/drive/v1/tasks"
        val query = mapOf("task_ids" to listOf("one"), "delete_files" to listOf("false"))
        for (mode in listOf(ViewerWrites.VIEW, ViewerWrites.LIBRARY)) {
            gate.writes = mode
            assertFalse(gate.allows("DELETE", "https", drive, route, true, null, query))
            gate.permittingOfflineStop("one") {
                assertTrue(gate.allows("DELETE", "https", drive, route, true, null, query))
                assertFalse(gate.allows("DELETE", "https", drive, route, true, null, query + ("delete_files" to listOf("true"))))
                assertFalse(gate.allows("DELETE", "https", drive, route, true, null, query + ("task_ids" to listOf("one", "two"))))
                assertFalse(gate.allows("POST", "https", drive, "$route:clear", false, "{}"))
            }
        }
    }

    @Test
    fun `the SDK stops a single offline task through the view mode gate`() = runBlocking {
        val cloud = Cloud(emptyList())
        try {
            PikPakImportCloud(cloud.client, cloud.gate).stop("one")
            assertEquals(listOf("DELETE /drive/v1/tasks "), cloud.writes.toList())
        } finally {
            cloud.client.close()
        }
    }

    @Test
    fun `the SDK can read but every mutation stays on the device`() = runBlocking {
        val cloud = Cloud(library)
        assertEquals(2, cloud.client.listFiles("").size)
        val attempts: List<suspend () -> Unit> = listOf(
            { cloud.client.rename("v1", "x.mp4") },
            { cloud.client.createFolder("", ".piko"); Unit },
            { cloud.client.batchTrash(listOf("v1")) },
            { cloud.client.batchDelete(listOf("v1")) },
            { cloud.client.batchUntrash(listOf("v1")) },
            { cloud.client.batchMove(listOf("v1"), "pending") },
            { cloud.client.batchCopy(listOf("v1"), "pending"); Unit },
            { cloud.client.starFiles(listOf("v1")) },
        )
        for (attempt in attempts) assertFailsWith<ViewOnlyException> { attempt() }
        assertEquals(emptyList(), cloud.writes.toList())
        cloud.client.close()
    }

    @Test
    fun `a client derived from the gated one keeps the gate`() = runBlocking {
        val cloud = Cloud(library)
        val derived = cloud.http.config { }
        assertFailsWith<ViewOnlyException> { derived.post("https://$drive/drive/v1/files") }
        derived.get("https://$drive/drive/v1/files")
        assertEquals(emptyList(), cloud.writes.toList())
    }

    @Test
    fun `deleting a video moves it and only its own subtitles`() = runBlocking {
        val cloud = Cloud(library)
        cloud.gate.writes = ViewerWrites.LIBRARY
        val moved = cloud.client.moveToPendingDelete(cloud.gate, listOf("v1"))
        assertEquals("pending", moved.folderId)
        assertEquals(setOf("s1", "s3"), moved.companions.toSet())
        assertEquals(setOf("subs"), moved.companionFolders)
        assertEquals(1, cloud.writes.size)
        assertTrue(cloud.writes.single().startsWith("POST /drive/v1/files:batchMove"), cloud.writes.single())
        assertTrue("\"parent_id\":\"pending\"" in cloud.writes.single(), cloud.writes.single())
        assertFalse("v2" in cloud.writes.single() || "s2" in cloud.writes.single() || "n1" in cloud.writes.single())
        cloud.client.close()
    }

    @Test
    fun `a move that says no but has arrived counts as done`() = runBlocking {
        val already = """{"error":"file_move_or_copy_to_cur","error_code":9,"error_description":"already there"}"""
        val cloud = Cloud(library, refuse = { it.files = it.files.map { f -> if (f.id == "n1") f.copy(parentId = "pending") else f }; already })
        cloud.gate.writes = ViewerWrites.LIBRARY
        cloud.client.moveSurely(cloud.gate, listOf("n1"), "pending", listOf(0L))
        cloud.client.close()
        // 没到就是没移成
        val stuck = Cloud(library, refuse = { already })
        stuck.gate.writes = ViewerWrites.LIBRARY
        assertFailsWith<Exception> { stuck.client.moveSurely(stuck.gate, listOf("n1"), "pending", listOf(0L, 1L)) }
        stuck.client.close()
    }

    @Test
    fun `a move that was accepted is waited for outside the gate`() = runBlocking {
        val cloud = Cloud(library)
        cloud.gate.writes = ViewerWrites.LIBRARY
        assertNull(cloud.client.sendMove(cloud.gate, listOf("n1", "v2"), "pending"))
        // 发出去就不占着放行口，也没留下口子
        assertFailsWith<ViewOnlyException> { cloud.client.batchMove(listOf("v1"), "pending") }
        assertEquals(setOf("n1", "v2"), cloud.client.awaitMoved(mapOf("n1" to "pending", "v2" to "pending"), waits = listOf(0L)))
        assertEquals(setOf("n1"), cloud.client.awaitMoved(mapOf("n1" to "pending", "v1" to "pending"), waits = listOf(0L, 1L)))
        cloud.client.close()
    }

    @Test
    fun `nothing moves without exactly one pending folder`() = runBlocking {
        for (files in listOf(
            library.filter { it.id != "pending" },
            library + folder("pending2", "_待删除"),
        )) {
            val cloud = Cloud(files)
            assertFailsWith<ViewOnlyException> { cloud.client.moveToPendingDelete(cloud.gate, listOf("v1")) }
            assertEquals(emptyList(), cloud.writes.toList())
            cloud.client.close()
        }
    }

    @Test
    fun `library roots and vanished files are refused`() = runBlocking {
        val cloud = Cloud(library)
        assertFailsWith<ViewOnlyException> { cloud.client.moveToPendingDelete(cloud.gate, listOf("people")) }
        assertFailsWith<ViewOnlyException> { cloud.client.moveToPendingDelete(cloud.gate, listOf("pending")) }
        assertFailsWith<ViewOnlyException> { cloud.client.moveToPendingDelete(cloud.gate, listOf("v1", "gone")) }
        assertEquals(emptyList(), cloud.writes.toList())
        cloud.client.close()
    }

    @Test
    fun `the permits for importing pass exactly one request each`() = runBlocking {
        val gate = ViewOnlyGate()
        val files = "/drive/v1/files"
        val magnet = "magnet:?xt=urn:btih:0000000000000000000000000000000000000001"
        fun folder(parent: String = "p", name: String = "QXZA") = """{"kind":"drive#folder","parent_id":"$parent","name":"$name"}"""
        fun offline(parent: String = "p", url: String = magnet, type: String = "UPLOAD_TYPE_URL") = """{"kind":"drive#file","upload_type":"$type","parent_id":"$parent","url":{"url":"$url"}}"""
        gate.permittingNewFolder("p", "QXZA") {
            assertTrue(gate.ask("POST", drive, files, folder()))
            for (body in listOf(folder(parent = "q"), folder(name = "QXZC"), offline(), """{"kind":"drive#folder","name":"QXZA"}""")) assertFalse(gate.ask("POST", drive, files, body), body)
            assertFalse(gate.ask("PATCH", drive, "$files/a", """{"name":"QXZA"}"""))
        }
        gate.writes = ViewerWrites.LIBRARY
        gate.permittingRename("abc", "new.mp4") {
            assertTrue(gate.ask("PATCH", drive, "$files/abc", """{"name":"new.mp4"}"""))
            for ((path, body) in listOf("$files/abd" to """{"name":"new.mp4"}""", "$files/abc" to """{"name":"old.mp4"}""", "$files/abc" to """{"name":"new.mp4","trashed":true}""", "$files/trash:empty" to """{"name":"new.mp4"}""")) {
                assertFalse(gate.ask("PATCH", drive, path, body), path + body)
            }
            assertFalse(gate.ask("POST", drive, "$files/abc", """{"name":"new.mp4"}"""))
            assertFalse(gate.ask("DELETE", drive, "$files/abc"))
        }
        gate.writes = ViewerWrites.VIEW
        gate.permittingOffline("p", magnet) {
            assertTrue(gate.ask("POST", drive, files, offline()))
            for (body in listOf(offline(parent = "q"), offline(url = "https://evil.test/a"), offline(type = "UPLOAD_TYPE_RESUMABLE"), folder())) assertFalse(gate.ask("POST", drive, files, body), body)
        }
        assertFalse(gate.ask("POST", drive, files, offline()))
        for (bad in listOf("https://x.test/a.mp4", "", "thunder://x")) assertFailsWith<IllegalArgumentException>(bad) { gate.permittingOffline("p", bad) {} }
        assertFailsWith<IllegalArgumentException> { gate.permittingNewFolder("", "x") {} }
        assertFailsWith<IllegalArgumentException> { gate.permittingNewFolder("p", "a/b") {} }
        for (id in listOf("", "trash:empty", "a/b", "a?b")) assertFailsWith<IllegalArgumentException>(id) { gate.permittingRename(id, "x") {} }
        Unit
    }

    @Test
    fun protectedModeAllowsMetadataButNeverMovesOriginals() = runBlocking {
        val gate = ViewOnlyGate()
        val host = "upload-a10b.mypikpak.com"
        val path = "/upload_tmp/object"
        assertFailsWith<ViewOnlyException> { gate.permittingMove(setOf("v"), "pending") { error("moved") } }
        assertFailsWith<ViewOnlyException> { gate.permittingRename("v", "new.mp4") { error("renamed") } }
        assertFalse(gate.ask("POST", host, path))
        gate.permittingIndexCoordination("lib", "people-publish-claim-claim001.json", 71, "H") {
            for (verb in listOf("POST", "PUT")) assertTrue(gate.ask(verb, host, path, hasQuery = true))
            assertFalse(gate.ask("DELETE", host, path))
            assertFalse(gate.ask("PUT", host, path, protocol = "http"))
            assertFalse(gate.ask("POST", "$host.example.org", path))
            assertFalse(gate.ask("POST", host, "/drive/v1/files"))
            assertFalse(gate.ask("POST", host, "/upload_tmp/../drive"))
            assertFalse(gate.ask("POST", host, "/upload_tmp/%2e%2e/drive"))
        }
        gate.permittingUpload("heads", "p0123456789abcdef.jpg", 8000, "H") {
            assertTrue(gate.ask("POST", host, path))
        }
        assertFalse(gate.ask("PUT", host, path))
        gate.writes = ViewerWrites.LIBRARY
        gate.permittingMove(setOf("v"), "pending") {
            gate.writes = ViewerWrites.VIEW
            assertFalse(gate.ask("POST", drive, movePath, """{"ids":["v"],"to":{"parent_id":"pending"}}"""))
        }
    }

    @Test
    fun `a picture can be uploaded and nothing else`() = runBlocking {
        val gate = ViewOnlyGate()
        val files = "/drive/v1/files"
        val name = "A".repeat(40) + ".jpg"
        val storage = "vip-lixian-07.mypikpak.com"
        fun body(parent: String = "p", file: String = name, size: String = "50000", hash: String = "H", type: String = "UPLOAD_TYPE_RESUMABLE") =
            """{"kind":"drive#file","name":"$file","size":"$size","hash":"$hash","upload_type":"$type","parent_id":"$parent","body":{"duration":""},"objProvider":{"provider":"UPLOAD_TYPE_UNKNOWN"}}"""
        assertFalse(gate.ask("PUT", storage, "/x", hasQuery = true))
        gate.permittingUpload("p", name, 50_000, "H") {
            assertTrue(gate.ask("POST", drive, files, body()))
            assertTrue(gate.ask("PUT", storage, "/x", hasQuery = true))
            assertTrue(gate.ask("POST", storage, "/x", hasQuery = true))
            for (wrong in listOf(body(parent = "q"), body(file = "B".repeat(40) + ".jpg"), body(size = "50001"), body(hash = "I"), body(type = "UPLOAD_TYPE_URL"))) assertFalse(gate.ask("POST", drive, files, wrong), wrong)
            for (host in listOf("vip-lixian-07.mypikpak.com.evil.test", "evil.test", "vip-lixian-x.mypikpak.com", user)) assertFalse(gate.ask("PUT", host, "/x", hasQuery = true), host)
            assertFalse(gate.ask("DELETE", storage, "/x", hasQuery = true))
            assertFalse(gate.ask("PUT", storage, "/x", hasQuery = true, protocol = "http"))
        }
        assertFalse(gate.ask("PUT", storage, "/x", hasQuery = true))
        for (bad in listOf("a.jpg", "A".repeat(40) + ".mp4", "../" + name, "P" + "a".repeat(16) + ".jpg")) assertFailsWith<IllegalArgumentException>(bad) { gate.permittingUpload("p", bad, 1, "H") {} }
        assertFailsWith<IllegalArgumentException> { gate.permittingUpload("p", name, 3_000_000, "H") {} }
        Unit
    }

    @Test
    fun `the SDK's own upload request passes the picture permit`() = runBlocking {
        val cloud = Cloud(library)
        val bytes = ByteArray(5_357) { (it * 31).toByte() }
        val hash = gcidOf(bytes)
        val name = "p0123456789abcdef-${hash.take(8).lowercase()}.jpg"
        cloud.gate.permittingUpload("heads", name, bytes.size.toLong(), hash) {
            // 回的内容是假的，读不懂也行；只要不是被闸门拦下
            val error = runCatching { cloud.client.startUpload("heads", name, bytes.size.toLong(), hash) }.exceptionOrNull()
            assertFalse(error is ViewOnlyException, error.toString())
        }
        assertTrue(cloud.writes.any { it.startsWith("POST /drive/v1/files ") && name in it }, cloud.writes.toString())
    }

    @Test
    fun `opening the viewer's features lets them through but never what cannot be undone`() = runBlocking {
        val gate = ViewOnlyGate()
        val files = "/drive/v1/files"
        val odd = """{"kind":"drive#file","name":"x.jpg","size":"5","hash":"Z","upload_type":"UPLOAD_TYPE_RESUMABLE","parent_id":"elsewhere"}"""
        gate.writes = ViewerWrites.LIBRARY
        // 没在做看片版的事：照样拦
        assertFalse(gate.ask("POST", drive, files, odd))
        assertFalse(gate.ask("POST", drive, movePath, """{"ids":["a"],"to":{"parent_id":"b"}}"""))
        gate.permittingUpload("p", "A".repeat(40) + ".jpg", 5, "H") {
            assertTrue(gate.ask("POST", drive, files, odd))
            assertTrue(gate.ask("POST", "api-drive.example.test", files, odd))
            assertTrue(gate.ask("POST", drive, movePath, """{"ids":["a"],"to":{"parent_id":"b"}}"""))
            for (path in listOf("/drive/v1/files:batchDelete", "/drive/v1/files:batchTrash", "/drive/v1/files/trash:empty", "/drive/v1/share", "/drive/v1/share/restore")) {
                assertFalse(gate.ask("POST", drive, path, "{}"), path)
            }
        }
        gate.writes = ViewerWrites.VIEW
        gate.permittingUpload("p", "A".repeat(40) + ".jpg", 5, "H") { assertFalse(gate.ask("POST", drive, files, odd)) }
        gate.writes = ViewerWrites.ALL
        assertTrue(gate.ask("POST", drive, "/drive/v1/files:batchDelete", "{}"))
        assertTrue(gate.ask("DELETE", "anything.test", "/x", null))
        Unit
    }

    @Test
    fun `the phone's own people index can be uploaded and nothing else`() = runBlocking {
        val gate = ViewOnlyGate()
        val name = "people-20261203-120000-phone.json"
        fun body(file: String = name, size: String = "5000") =
            """{"kind":"drive#file","name":"$file","size":"$size","hash":"H","upload_type":"UPLOAD_TYPE_RESUMABLE","parent_id":"lib","body":{"duration":""},"objProvider":{"provider":"UPLOAD_TYPE_UNKNOWN"}}"""
        gate.permittingIndex("lib", name, 5_000, "H") {
            assertTrue(gate.ask("POST", drive, "/drive/v1/files", body()))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files", body(file = "people-20261203-120000.json")))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files", body(size = "5001")))
        }
        for (bad in listOf("people-20261203-120000.json", "rules-20261203-120000-phone.json", "../people-20261203-120000-phone.json")) {
            assertFailsWith<IllegalArgumentException>(bad) { gate.permittingIndex("lib", bad, 1, "H") {} }
        }
        assertFailsWith<IllegalArgumentException> { gate.permittingIndex("lib", name, 9_000_000, "H") {} }
        Unit
    }

    @Test
    fun `a plugin file is allowed only into the plugin folder with its exact name and size`() = runBlocking {
        val gate = ViewOnlyGate()
        fun body(file: String = "sort.js", size: String = "120", parent: String = "plugins") =
            """{"kind":"drive#file","name":"$file","size":"$size","hash":"H","upload_type":"UPLOAD_TYPE_RESUMABLE","parent_id":"$parent","body":{"duration":""},"objProvider":{"provider":"UPLOAD_TYPE_UNKNOWN"}}"""
        gate.permittingPlugin("plugins", "sort.js", 120, "H") {
            assertTrue(gate.ask("POST", drive, "/drive/v1/files", body()))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files", body(file = "sort.json")))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files", body(parent = "lib")))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files", body(size = "121")))
        }
        assertFalse(gate.ask("POST", drive, "/drive/v1/files", body()), "做完就不放了")
        val staged = ".piko-plugin-upload-${"a".repeat(32)}.tmp"
        gate.permittingPlugin("plugins", staged, 120, "H") {
            assertTrue(gate.ask("POST", drive, "/drive/v1/files", body(file = staged)))
            assertFalse(gate.ask("POST", drive, "/drive/v1/files", body()))
        }
        for (bad in listOf("sort.exe", "sort.tmp", "a/b.js", "..\\x.js", "x".repeat(81) + ".js")) {
            assertFailsWith<IllegalArgumentException>(bad) { gate.permittingPlugin("plugins", bad, 1, "H") {} }
        }
        assertFailsWith<IllegalArgumentException> { gate.permittingPlugin("plugins", "big.js", 2_000_000, "H") {} }
        Unit
    }

    @Test
    fun `the files page is locked unless everything is open`() {
        val before = ViewerMode.gate
        try {
            ViewerMode.gate = null
            assertFalse(ViewerMode.locked)
            val gate = ViewOnlyGate()
            ViewerMode.gate = gate
            assertTrue(ViewerMode.locked)
            gate.writes = ViewerWrites.LIBRARY
            assertTrue(ViewerMode.locked)
            gate.writes = ViewerWrites.ALL
            assertFalse(ViewerMode.locked)
        } finally {
            ViewerMode.gate = before
        }
    }

    private val edit = PeopleEdit("edit0001", 1_800_000_000, EditKind.NAME, person = "p1", name = "新名字")

    @Test
    fun `edits without upload repository cannot fall back to folder writes`() = runBlocking {
        val cloud = Cloud(library + folder("lib", "_片库") + folder("changes", "改动", "lib"))
        assertFailsWith<ViewOnlyException> { cloud.client.sendEdit(cloud.gate, edit) }
        assertFailsWith<ViewOnlyException> { cloud.client.sendEdit(cloud.gate, edit.copy(name = "长".repeat(60))) }
        assertEquals(emptyList(), cloud.writes.toList())
        assertFailsWith<ViewOnlyException> { cloud.client.createFolder("changes", "e1-abcdefgh") }
        cloud.client.close()
    }

    @Test
    fun `upload coordination election ignores completed and expired claims`() {
        fun claim(id: String, time: String, type: String = "claim") =
            FileStat(kind = "drive#file", id = "$type-$id", name = "people-publish-$type-$id.json", createdTime = time, size = "50")
        val now = kotlin.time.Instant.parse("2026-12-12T01:05:00Z").toEpochMilliseconds()
        val first = claim("claim001", "2026-12-12T01:00:00Z")
        val second = claim("claim002", "2026-12-12T01:00:01Z")
        val expired = claim("claim003", "2026-12-12T00:00:00Z")
        assertEquals("claim001", activePublicationWinner(listOf(second, first, expired), now))
        val done = claim("claim001", "2026-12-12T01:01:00Z", "done")
        assertEquals("claim001", activePublicationWinner(listOf(first, second, done.copy(phase = "PHASE_TYPE_PENDING")), now))
        assertEquals("claim002", activePublicationWinner(listOf(first.copy(phase = "PHASE_TYPE_PENDING"), second), now))
        assertEquals("claim002", activePublicationWinner(listOf(first, second, expired, done), now))
    }

    @Test
    fun `working folders are hidden only in the viewer`() {
        assertFalse(isPikoInternalFolderName("_待删除"))
        ViewerMode.gate = ViewOnlyGate()
        try {
            assertTrue(isPikoInternalFolderName("_待删除"))
            assertTrue(isPikoInternalFolderName("_导入中"))
            assertFalse(isPikoInternalFolderName("按人物"))
        } finally {
            ViewerMode.gate = null
        }
    }
}
