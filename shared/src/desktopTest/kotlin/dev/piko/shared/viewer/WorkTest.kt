package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.viewer.imports.Answer
import dev.piko.shared.viewer.imports.AddedTask
import dev.piko.shared.viewer.imports.FakeCloud
import dev.piko.shared.viewer.imports.IMPORT_RULES_FIXTURE_FOR_TESTS
import dev.piko.shared.viewer.imports.IMPORT_ROOT
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.ImportJobs
import dev.piko.shared.viewer.imports.ImportProblem
import dev.piko.shared.viewer.imports.JobState
import dev.piko.shared.viewer.imports.RuleData
import dev.piko.shared.viewer.imports.TaskState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 导入任务、海报怎么挑怎么裁、外来的磁力。 */
class WorkTest {
    private class Memory : PikoCacheStore {
        val files = mutableMapOf<String, String>()
        override suspend fun read(key: String): String? = files[key]
        override suspend fun write(key: String, value: String) {
            files[key] = value
        }
    }

    private val table = assertNotNull(RuleData.parse(IMPORT_RULES_FIXTURE_FOR_TESTS))
    private fun magnet(n: Int) = "magnet:?xt=urn:btih:" + n.toString().padStart(40, '0')

    private class World(var table: RuleData?, private val similar: suspend (dev.piko.shared.viewer.imports.CloudItem) -> List<dev.piko.shared.viewer.imports.ExistingItem> = { emptyList() }) {
        val cloud = FakeCloud().apply {
            folder(IMPORT_ROOT)
            folder("/按人物/张三 Zhang San")
            folder("/欧美片商")
        }
        val memory = Memory()
        var now = 1_800_000_000_000
        var placed = 0
        private val make = { ImportJobs(memory, { now }, { cloud }, { table }, similar, verifiedCode = { true }) { placed++ } }
        var jobs = make()
        suspend fun restart() {
            jobs = make()
            jobs.open("me")
        }

        fun finish(id: String, name: String, vararg files: String, message: String = "") {
            files.forEach { cloud.put("/_导入中/$name/$it", 2_000_000_000) }
            val folder = cloud.folder("/_导入中/$name")
            cloud.tasks[id] = TaskState("PHASE_TYPE_COMPLETE", 100, message, folder, name)
        }

        val states get() = jobs.flow.value.map { it.state }
    }

    @Test
    fun missingCloudReceiptRemainsRetryable() = runBlocking {
        val w = World(table)
        val cloud = object : ImportCloud by w.cloud {
            override suspend fun add(magnet: String, folderId: String) = AddedTask("", "", "empty")
        }
        val jobs = ImportJobs(w.memory, { w.now }, { cloud }, { table }, verifiedCode = { true })
        jobs.open("me")
        val result = jobs.submit(listOf(magnet(1)))
        assertEquals(0, result.added)
        assertEquals(magnet(1), result.failed.single().link)
        assertTrue(jobs.flow.value.isEmpty())
    }

    @Test
    fun emptyDownloadWaitsForFilesBeforeOrganizing() = runBlocking {
        val w = World(table)
        w.restart()
        w.jobs.submit(listOf(magnet(1)))
        w.finish("t1", "Zhang San show")
        w.jobs.tick()
        assertEquals(listOf(JobState.ORGANIZING), w.states)
        assertEquals(0, w.placed)
        w.now += 120_000
        w.finish("t1", "Zhang San show", "Zhang San show.mp4")
        w.jobs.tick()
        assertEquals(listOf(JobState.DONE), w.states)
        assertEquals(1, w.jobs.flow.value.single().report.placed.size)
    }

    @Test
    fun `every confirmation submits the magnet and saved downloads are sorted`() = runBlocking {
        val w = World(table)
        w.restart()
        assertEquals(1, w.jobs.submit(listOf(magnet(1))).added)
        assertEquals(1, w.jobs.submit(listOf(magnet(1))).added)
        assertEquals(listOf("add /_导入中", "add /_导入中"), w.cloud.calls)
        assertEquals(2, w.jobs.flow.value.map { it.id }.distinct().size)
        w.jobs.tick()
        assertEquals(listOf(JobState.DOWNLOADING, JobState.DOWNLOADING), w.states)
        assertTrue(w.jobs.waiting)
        w.finish("t1", "Zhang San show", "Zhang San show.mp4", message = "1.5 GB not saved")
        w.restart()                                                  // 重开应用接着看
        w.jobs.tick()
        val done = w.jobs.flow.value.single { it.taskId == "t1" }
        assertEquals(JobState.DONE, done.state)
        assertTrue("/按人物/张三 Zhang San/Zhang San show.mp4" in w.cloud.files() && w.placed == 1)
        assertTrue(done.report.confirm.single().contains("没存成"), done.report.confirm.toString())
        assertTrue(w.memory.files.keys.none { "me" == it })
        assertEquals(1, w.jobs.submit(listOf(magnet(1))).added)
        assertEquals(3, w.cloud.calls.count { it == "add /_导入中" })
    }

    @Test
    fun `a task reused by PikPak is tracked once after both requests are sent`() = runBlocking {
        val w = World(table)
        val cloud = object : ImportCloud by w.cloud {
            override suspend fun add(magnet: String, folderId: String): AddedTask {
                val made = w.cloud.add(magnet, folderId)
                return AddedTask("t1", made.fileId, made.name)
            }
        }
        val jobs = ImportJobs(w.memory, { w.now }, { cloud }, { table }, verifiedCode = { true })
        jobs.open("me")
        repeat(2) { assertEquals(1, jobs.submit(listOf(magnet(1))).added) }
        assertEquals(listOf("add /_导入中", "add /_导入中"), w.cloud.calls)
        w.finish("t1", "Zhang San show", "Zhang San show.mp4")
        jobs.tick()
        assertEquals(JobState.DONE, jobs.flow.value.single().state)
    }

    @Test
    fun `submitting does not wait for the sorting that is going on`() = runBlocking {
        val w = World(table)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : dev.piko.shared.viewer.imports.ImportCloud by w.cloud {
            override suspend fun move(ids: List<String>, folderId: String) {
                gate.await()
                w.cloud.move(ids, folderId)
            }
        }
        val jobs = ImportJobs(w.memory, { w.now }, { slow }, { table }, verifiedCode = { true }) { w.placed++ }
        jobs.open("me")
        jobs.submit(listOf(magnet(1)))
        w.finish("t1", "Zhang San show", "Zhang San show.mp4")
        val sorting = launch(kotlinx.coroutines.Dispatchers.Default) { jobs.tick() }
        while (jobs.flow.value.single().state != JobState.ORGANIZING) kotlinx.coroutines.delay(5)
        // 还在移：照样交得上，再来一轮的不排着等
        kotlinx.coroutines.withTimeout(3_000) {
            assertEquals(1, jobs.submit(listOf(magnet(2))).added)
            jobs.tick()
        }
        assertEquals(2, jobs.flow.value.size)
        gate.complete(Unit)
        sorting.join()
        assertEquals(setOf(JobState.DONE, JobState.DOWNLOADING), jobs.flow.value.map { it.state }.toSet())
        val again = ImportJobs(w.memory, { w.now }, { w.cloud }, { table }, verifiedCode = { true })
        again.open("me")
        assertEquals(2, again.flow.value.size)
        assertEquals(1, w.placed)
    }

    @Test
    fun `a delayed submission stays with the account that started it`() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val respond = CompletableDeferred<Unit>()
            val first = World(table)
            val second = World(table)
            val slow = object : ImportCloud by first.cloud {
                override suspend fun add(magnet: String, folderId: String) =
                    first.cloud.add(magnet, folderId).also {
                        started.complete(Unit)
                        respond.await()
                    }
            }
            val jobs = ImportJobs(first.memory, { first.now }, { owner -> if (owner == "A") slow else second.cloud }, { table }, verifiedCode = { true })
            jobs.open("B")
            jobs.submit(listOf(magnet(2)))
            jobs.open("A")
            val submitting = launch { jobs.submit(listOf(magnet(1))) }
            started.await()
            jobs.open("B")
            respond.complete(Unit)
            submitting.join()
            assertEquals(listOf(magnet(2)), jobs.flow.value.map { it.magnet })
            jobs.open("A")
            assertEquals(listOf(magnet(1)), jobs.flow.value.map { it.magnet })
            assertEquals(1, first.cloud.calls.count { it.startsWith("add ") })
            assertEquals(1, second.cloud.calls.count { it.startsWith("add ") })
        }
    }

    @Test
    fun `retrying a partially submitted batch does not resubmit its successful link`() = runBlocking {
        val w = World(table)
        val second = magnet(2)
        var failSecond = true
        val cloud = object : ImportCloud by w.cloud {
            override suspend fun add(magnet: String, folderId: String) =
                if (magnet == second && failSecond) throw ImportProblem("test upload failed")
                else w.cloud.add(magnet, folderId)
        }
        val jobs = ImportJobs(w.memory, { w.now }, { cloud }, { table }, verifiedCode = { true })
        jobs.open("me")
        val batch = listOf(magnet(1), magnet(2))
        val first = jobs.submit(batch)
        assertEquals(1, first.added)
        assertEquals(listOf(magnet(2)), first.failed.map { it.link })
        assertEquals(listOf(magnet(1)), jobs.flow.value.map { it.magnet })
        failSecond = false
        val retry = jobs.submit(first.failed.map { it.link })
        assertEquals(1, retry.added)
        assertTrue(retry.failed.isEmpty())
        assertEquals(2, w.cloud.calls.count { it.startsWith("add ") })
    }

    @Test
    fun `stopping a download records success only after PikPak confirms and keeps files`() = runBlocking {
        val w = World(table)
        w.restart()
        val ed2k = "ed2k://|file|clip.mkv|123456|0123456789abcdef0123456789abcdef|/"
        w.jobs.submit(listOf(ed2k))
        val job = w.jobs.flow.value.single()
        val file = w.cloud.put("/_导入中/queued/a.mp4")
        w.cloud.fail = { it == "stop ${job.taskId}" }
        assertFailsWith<IllegalStateException> { w.jobs.stop(job.id) }
        assertEquals(JobState.DOWNLOADING, w.jobs.flow.value.single().state)
        w.jobs.forget(job.id)
        assertEquals(1, w.jobs.flow.value.size)
        w.cloud.fail = { false }
        w.jobs.stop(job.id)
        assertEquals("/_导入中/queued/a.mp4", w.cloud.pathOf(file))
        w.restart()
        assertEquals(JobState.STOPPED, w.jobs.flow.value.single().state)
        w.jobs.forget(job.id)
        w.restart()
        assertTrue(w.jobs.flow.value.isEmpty())
        assertEquals("/_导入中/queued/a.mp4", w.cloud.pathOf(file))
    }

    @Test
    fun `a stop racing with download completion preserves a completed import`() = runBlocking {
        withTimeout(5_000) {
            val w = World(table)
            val checking = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            val cloud = object : ImportCloud by w.cloud {
                override suspend fun tasks(ids: List<String>): Map<String, TaskState> {
                    checking.complete(Unit)
                    reply.await()
                    return w.cloud.tasks(ids)
                }
            }
            val jobs = ImportJobs(w.memory, { w.now }, { cloud }, { table }, verifiedCode = { true })
            jobs.open("me")
            jobs.submit(listOf(magnet(1)))
            val id = jobs.flow.value.single().id
            w.finish("t1", "Zhang San show", "Zhang San show.mp4")
            val refreshing = launch { jobs.tick() }
            checking.await()
            val stopping = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { jobs.stop(id) }
            reply.complete(Unit)
            refreshing.join()
            stopping.join()
            assertEquals(JobState.DONE, jobs.flow.value.single().state)
            assertTrue(w.cloud.calls.none { it.startsWith("stop ") })
            assertTrue("/按人物/张三 Zhang San/Zhang San show.mp4" in w.cloud.files())
        }
    }

    @Test
    fun `stopping organization lets the current move finish and skips further steps`() = runBlocking {
        withTimeout(5_000) {
            val w = World(table)
            val started = CompletableDeferred<Unit>()
            val respond = CompletableDeferred<Unit>()
            val slow = object : ImportCloud by w.cloud {
                override suspend fun move(ids: List<String>, folderId: String) {
                    started.complete(Unit)
                    respond.await()
                    w.cloud.move(ids, folderId)
                }
            }
            val jobs = ImportJobs(w.memory, { w.now }, { slow }, { table }, verifiedCode = { true })
            jobs.open("me")
            jobs.submit(listOf(magnet(1)))
            w.finish("t1", "Zhang San show", "Zhang San show.mp4", "readme.txt")
            val job = jobs.flow.value.single()
            val sorting = launch { jobs.tick() }
            started.await()
            jobs.stop(job.id)
            assertTrue(jobs.flow.value.single().stopRequested)
            respond.complete(Unit)
            sorting.join()
            assertEquals(1, w.cloud.calls.count { it == "move" })
            assertTrue("/_导入中/Zhang San show/readme.txt" in w.cloud.files())
            w.restart()
            assertEquals(JobState.STOPPED, w.jobs.flow.value.single().state)
        }
    }

    @Test
    fun `download is saved before rules exist and sorted when rules arrive`() = runBlocking {
        val w = World(null)
        w.cloud.nodes.entries.removeAll { it.value.name == "_导入中" }
        w.restart()
        assertEquals(1, w.jobs.submit(listOf(magnet(1))).added)
        assertEquals(listOf("mkdir _导入中", "add /_导入中"), w.cloud.calls)
        w.finish("t1", "Zhang San show", "Zhang San show.mp4")
        repeat(6) {
            w.jobs.tick()
            w.now += 60_000
        }
        assertEquals(JobState.ORGANIZING, w.jobs.flow.value.single().state)
        assertEquals(0, w.jobs.flow.value.single().errors)
        assertTrue("/_导入中/Zhang San show/Zhang San show.mp4" in w.cloud.files())
        w.table = table
        w.restart()
        w.jobs.tick()
        assertEquals(JobState.DONE, w.jobs.flow.value.single().state)
        assertTrue("/按人物/张三 Zhang San/Zhang San show.mp4" in w.cloud.files())
    }

    @Test
    fun `a question waits for an answer and then goes on`() = runBlocking {
        var existing: dev.piko.shared.viewer.imports.ExistingItem? = null
        val w = World(table) { listOfNotNull(existing) }
        w.restart()
        val path = "/按人物/张三 Zhang San"
        val id = w.cloud.put("$path/old show.mp4", 3_000_000_000, "A".repeat(40))
        existing = dev.piko.shared.viewer.imports.ExistingItem(path, w.cloud.nodes.getValue(id).item)
        w.jobs.submit(listOf(magnet(1)))
        w.finish("t1", "t", "张三 new show.mp4")
        w.jobs.tick()
        assertEquals(listOf(JobState.ASKING), w.states)
        w.jobs.tick()
        assertEquals(listOf(JobState.ASKING), w.states)
        w.restart()
        val job = w.jobs.flow.value.single()
        w.jobs.answer("someone else", Answer.NEW)
        w.jobs.answer(job.id, Answer.OLD)
        w.jobs.tick()
        assertEquals(listOf(JobState.DONE), w.states)
        assertEquals(1, w.jobs.flow.value.single().report.kept.size)
        assertTrue("$path/old show.mp4" in w.cloud.files())
    }

    @Test
    fun `unknown length code versions complete without overwriting and survive restart`() = runBlocking {
        val w = World(table)
        w.restart()
        val old = "/日本番号/QXZA/QXZA-557.mp4"
        val id = w.cloud.put(old, 3_000_000_000, "A".repeat(40))
        w.jobs.submit(listOf(magnet(1)))
        w.finish("t1", "t", "QXZA-557.mp4")
        w.jobs.tick()
        assertEquals(listOf(JobState.DONE), w.states)
        assertEquals(old, w.cloud.pathOf(id))
        assertTrue("/日本番号/QXZA/QXZA-557 [多版本-1].mp4" in w.cloud.files())
        assertTrue(w.jobs.flow.value.single().report.replaced.isEmpty())
        w.restart()
        w.jobs.tick()
        assertEquals(listOf(JobState.DONE), w.states)
        assertEquals(2, w.cloud.files().count { it.startsWith("/日本番号/QXZA/") })
    }

    @Test
    fun `trouble is tried again later and then given up`() = runBlocking {
        val w = World(table)
        w.restart()
        w.jobs.submit(listOf(magnet(1)))
        w.finish("t1", "t", "Zhang San show.mp4")
        w.cloud.fail = { it == "list" }
        w.jobs.tick()
        assertEquals(1, w.jobs.flow.value.single().errors)
        w.jobs.tick()
        assertEquals(1, w.jobs.flow.value.single().errors)           // 没到时候不再试
        repeat(4) {
            w.now += 3_600_000
            w.jobs.tick()
        }
        assertEquals(listOf(JobState.FAILED), w.states)
        w.cloud.fail = { false }
        w.jobs.retry(w.jobs.flow.value.single().id)
        w.jobs.tick()
        assertEquals(listOf(JobState.DONE), w.states)
        w.jobs.forget(w.jobs.flow.value.single().id)
        assertEquals(emptyList(), w.states)
    }

    @Test
    fun `a download that fails or never ends is said so`() = runBlocking {
        val w = World(table)
        w.restart()
        w.jobs.submit(listOf(magnet(1), magnet(2)))
        w.cloud.tasks["t1"] = TaskState("PHASE_TYPE_ERROR", 0, "no peers", "", "")
        w.jobs.tick()
        assertEquals("no peers", w.jobs.flow.value.single { it.taskId == "t1" }.message)
        w.now += 8L * 24 * 3_600_000
        w.jobs.tick()
        assertEquals(setOf(JobState.FAILED), w.states.toSet())
        assertEquals(1, w.jobs.submit(listOf(magnet(1))).added)       // 失败的可以再交
    }

    @Test
    fun `what PikPak could not save is only mentioned when it matters`() {
        assertNull(ImportJobs.notSaved("Saved"))
        assertNull(ImportJobs.notSaved("3 MB not saved"))
        assertEquals("PikPak 说有 1.6 GB 没存成，可能不全", ImportJobs.notSaved("1.5 GB not saved"))
        assertTrue(assertNotNull(ImportJobs.notSaved("未保存")).contains("未保存"))
    }

    // --- 外来的磁力 ---

    @Test
    fun `links from other apps wait for a yes`() {
        ViewerInbox.clear()
        ViewerInbox.offer("没有")
        ViewerInbox.offer("${magnet(1)} ${magnet(2)}")
        ViewerInbox.offer(magnet(1))
        assertEquals(listOf(magnet(1), magnet(2)), ViewerInbox.waiting.value)
        ViewerInbox.offerTorrent("junk".encodeToByteArray())
        assertNotNull(ViewerInbox.problem.value)
        ViewerInbox.clear()
        assertTrue(ViewerInbox.waiting.value.isEmpty() && ViewerInbox.problem.value == null)
    }

    // --- 海报和大头照 ---

    private class Shot(override val width: Int, override val height: Int, override val faces: List<FaceBox>, override val light: Double = 120.0) : Picture {
        var closed = false
        var cut: PixelBox? = null
        override fun jpeg(box: PixelBox, maxWidth: Int): ByteArray {
            cut = box
            return ByteArray(1)
        }

        override fun close() {
            closed = true
        }
    }

    private fun face(x: Double, pixels: Double, front: Double, y: Double = 0.3, w: Double = 0.1, h: Double = 0.2) = FaceBox(x, y, pixels, front, x - w / 2, y - h / 2, w, h)

    @Test
    fun `posters are two by three around the clearest face`() {
        for ((size, x, want) in listOf(Triple(1920 to 1080, 0.5, listOf(600, 0, 1320, 1080)), Triple(1920 to 1080, 0.0, listOf(0, 0, 720, 1080)), Triple(1920 to 1080, 1.0, listOf(1200, 0, 1920, 1080)), Triple(720 to 1280, 0.5, listOf(0, 0, 720, 1080)))) {
            val box = posterBox(size.first, size.second, x)
            assertEquals(want, listOf(box.left, box.top, box.right, box.bottom))
        }
        val shot = Shot(1920, 1080, listOf(face(0.2, 100.0, 0.1), face(0.8, 90.0, 0.9)))
        shot.poster()
        assertEquals(1176, shot.cut?.left)
    }

    @Test
    fun `a portrait has the face in it and stays inside the picture`() {
        for (f in listOf(face(0.5, 200.0, 1.0), face(0.02, 200.0, 1.0, y = 0.05), face(0.98, 200.0, 1.0, y = 0.97), face(0.5, 900.0, 1.0, w = 0.5, h = 0.9))) {
            val box = headBox(1920, 1080, f)
            assertTrue(box.left >= 0 && box.top >= 0 && box.right <= 1920 && box.bottom <= 1080 && box.width > 0)
            assertTrue(abs(box.width * 1.5 - box.height) < 3, "${box.width}x${box.height}")
            assertTrue((f.x * 1920).toInt() in box.left..box.right && (f.y * 1080).toInt() in box.top..box.bottom)
        }
    }

    @Test
    fun `a spread cover shows only the front, and the portrait comes from it`() {
        val box = frontBox(800, 538)
        assertEquals(listOf(421, 0, 800, 538), listOf(box.left, box.top, box.right, box.bottom))
        assertEquals(400, frontBox(400, 560).width)
        val cover = Shot(800, 538, listOf(face(0.2, 120.0, 1.0), face(0.8, 100.0, 1.0)))
        cover.head(rightHalf = true)
        assertTrue(assertNotNull(cover.cut).left > 400)
        assertNull(Shot(800, 538, listOf(face(0.2, 120.0, 1.0))).head(rightHalf = true))
        assertNull(Shot(800, 538, listOf(face(0.8, 20.0, 1.0))).head())
    }

    @Test
    fun `the first good frame is used, otherwise the best, and all are closed`() = runBlocking {
        fun tools(vararg shots: Shot?) = object : PictureTools {
            var asked = 0
            override val onWifi = true
            override suspend fun frame(url: String, fraction: Double): Picture? = shots.getOrNull(asked++)
            override fun open(bytes: ByteArray): Picture? = null
        }
        val good = Shot(1920, 1080, listOf(face(0.5, 150.0, 0.9)))
        val plain = Shot(1920, 1080, emptyList())
        val small = Shot(1920, 1080, listOf(face(0.5, 30.0, 0.9)))
        val dark = Shot(1920, 1080, listOf(face(0.5, 150.0, 0.9)), light = 5.0)
        val first = tools(plain, good, small)
        assertNotNull(first.posterOf("u"))
        assertEquals(2, first.asked)
        assertTrue(good.cut != null && plain.closed && good.closed)
        assertNotNull(tools(plain, dark, small, null).posterOf("u"))
        assertTrue(small.cut != null && dark.cut == null)
        assertNull(tools(null, null, null, null).posterOf("u"))
        assertTrue(isTall(720, 1280) && !isTall(1920, 1080) && !isTall(0, 0))
    }

    @Test
    fun `pictures made here show until the index has its own`() {
        val index = PeopleIndex(listOf(Person("a", "A", "", listOf("v1")), Person("b", "B", "OLD", listOf("v2"))), posters = mapOf("v2" to "P2"))
        val shown = index.decorated(mapOf("v1" to "N1", "v2" to "N2"), mapOf("a" to "H", "b" to "H2"))
        assertEquals(mapOf("v1" to "N1", "v2" to "P2"), shown.posters)
        assertEquals(listOf("H", "OLD"), shown.people.map { it.avatarHash })
        assertTrue(index.decorated(emptyMap(), emptyMap()) === index)
    }
}
