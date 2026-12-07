package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.FakeCloud
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.Located
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoveQueueTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fake = FakeCloud()

    /** 记下每次发了哪些；可以让到达等一等，或者说没发成。 */
    private inner class Counting : ImportCloud by fake {
        val sent = mutableListOf<List<String>>()
        var listed = 0
        var hold: CompletableDeferred<Unit>? = null
        var refuse: (List<String>) -> Exception? = { null }
        var missing = emptySet<String>()
        val listedIds = mutableListOf<String>()
        override suspend fun list(folderId: String): List<CloudItem> = fake.list(folderId).also { listed++; listedIds += folderId }
        override suspend fun send(ids: List<String>, folderId: String): Exception? {
            sent += ids
            refuse(ids)?.let { return it }
            fake.move(ids, folderId)
            return null
        }
        override suspend fun arrived(where: Map<String, String>, doubtful: Set<String>): Set<String> {
            hold?.await()
            return where.filter { (id, folder) -> id !in missing && fake.nodes.getValue(id).parent == folder }.keys
        }
    }

    private val cloud = Counting()
    private val gone = mutableListOf<String>()
    private val queue = MoveQueue(scope, { cloud }, { it.message.orEmpty() }) { ids -> synchronized(gone) { gone += ids } }

    @AfterTest
    fun stop() = scope.cancel()

    private fun copy(path: String, vararg subtitles: String): Copy {
        fun row(id: String): CatalogRow = fake.nodes.getValue(id).let { CatalogRow(id, it.parent, it.name, isFolder = false, size = it.item.size, hash = it.item.hash) }
        val folder = path.substringBeforeLast('/')
        return Copy(row(fake.put(path, hash = "A".repeat(40))), folder, subtitles.map { row(fake.put("$folder/$it", size = 10)) to folder })
    }

    private class Outcome(val moved: List<String>, val problem: String?)

    private suspend fun move(vararg jobs: Pair<List<Copy>, List<Copy>>): List<Outcome> {
        val results = jobs.map { CompletableDeferred<Outcome>() }
        queue.add(jobs.mapIndexed { i, (leave, stay) -> MoveJob(leave.size, { Prepared(leave, stay) }) { moved, problem -> results[i].complete(Outcome(moved, problem)) } })
        return withTimeout(10_000) { results.map { it.await() } }
    }

    @Test
    fun `many groups go out in one request per folder`() = runBlocking {
        val groups = (1..40).map { listOf(copy("/其他/Extra $it.mp4")) to listOf(copy("/其他/Keep $it.mp4")) }
        val results = move(*groups.toTypedArray())
        assertTrue(results.all { it.problem == null && it.moved.size == 1 })
        assertEquals(1, cloud.sent.size)
        assertEquals(40, cloud.sent.single().size)
        // 看一次 /其他，走到 /_待删除/重复/其他
        assertTrue(cloud.listed <= 5, "${cloud.listed}")
        assertEquals(40, fake.files().count { it.startsWith("/_待删除/重复/其他/Extra ") })
        assertEquals(40, fake.files().count { it.startsWith("/其他/Keep ") })
        assertEquals(40, gone.size)
    }

    /** 能按编号查的网盘。 */
    private val byId = object : ImportCloud by cloud {
        val asked = mutableListOf<Int>()
        override suspend fun locate(ids: Collection<String>): Map<String, Located> {
            asked += ids.size
            return ids.mapNotNull { id -> fake.nodes[id]?.let { node -> id to Located(node.parent, node.item.copy(name = node.name)) } }.toMap()
        }
    }

    private suspend fun moveById(vararg jobs: Pair<List<Copy>, List<Copy>>): List<Outcome> {
        val mine = MoveQueue(scope, { byId }, { it.message.orEmpty() }, pathOf = { id -> fake.nodes[id]?.let { fake.pathOf(id) } })
        val results = jobs.map { CompletableDeferred<Outcome>() }
        mine.add(jobs.mapIndexed { i, (leave, stay) -> MoveJob(leave.size, { Prepared(leave, stay) }) { moved, problem -> results[i].complete(Outcome(moved, problem)) } })
        return withTimeout(10_000) { results.map { it.await() } }
    }

    @Test
    fun `a copy already in the pending folder or gone is not an error, one moved elsewhere is`() = runBlocking {
        val keep = copy("/其他/Keep.mp4")
        val before = copy("/其他/Before.mp4")
        fake.move(listOf(before.row.id), fake.folder("/_待删除/重复/其他"))
        val result = moveById(listOf(before) to listOf(keep)).single()
        assertNull(result.problem)
        assertEquals(emptyList(), result.moved)
        assertTrue(cloud.sent.none { before.row.id in it })
        // 一组里有的移过了、有的已经没了、有的没有：没移过的照样移
        val once = copy("/其他/Once.mp4")
        val deleted = copy("/其他/Deleted.mp4")
        val twice = copy("/其他/Twice.mp4")
        fake.move(listOf(once.row.id), fake.folder("/_待删除/重复/其他"))
        fake.nodes.remove(deleted.row.id)
        val mixed = moveById(listOf(once, deleted, twice) to listOf(keep)).single()
        assertNull(mixed.problem)
        assertEquals(listOf(twice.row.id), mixed.moved)
        // 挪到库里别处的是变了：不动，说一声
        val elsewhere = copy("/其他/Elsewhere.mp4")
        fake.move(listOf(elsewhere.row.id), fake.folder("/按人物/Someone"))
        assertEquals("有 1 个已经变了，没有动", moveById(listOf(elsewhere) to listOf(keep)).single().problem)
        assertTrue("/按人物/Someone/Elsewhere.mp4" in fake.files())
        // 列文件夹看不出去哪了：照样算变了
        val unknown = copy("/其他/Unknown.mp4")
        fake.move(listOf(unknown.row.id), fake.folder("/_待删除/重复/其他"))
        assertEquals("有 1 个已经变了，没有动", move(listOf(unknown) to listOf(keep)).single().problem)
    }

    @Test
    fun `a job prepared with copies already handled does not count them as changed`() = runBlocking {
        val keep = copy("/其他/Keep.mp4")
        val left = copy("/其他/Left.mp4")
        val result = CompletableDeferred<Outcome>()
        queue.add(listOf(MoveJob(3, { Prepared(listOf(left), listOf(keep), handled = 2) }) { moved, problem -> result.complete(Outcome(moved, problem)) }))
        val outcome = withTimeout(10_000) { result.await() }
        assertNull(outcome.problem)
        assertEquals(listOf(left.row.id), outcome.moved)
        val short = CompletableDeferred<Outcome>()
        queue.add(listOf(MoveJob(3, { Prepared(emptyList(), listOf(keep), handled = 2) }) { moved, problem -> short.complete(Outcome(moved, problem)) }))
        assertEquals("有 1 个已经变了，没有动", withTimeout(10_000) { short.await() }.problem)
    }

    @Test
    fun `files are looked up by id instead of listing their folders`() = runBlocking {
        val groups = (1..30).map { listOf(copy("/按人物/P$it/Extra.mp4")) to listOf(copy("/按人物/P$it/Keep.mp4")) }
        val outcomes = moveById(*groups.toTypedArray())
        assertTrue(outcomes.all { it.problem == null && it.moved.size == 1 }, outcomes.map { it.problem }.toString())
        val sources = groups.map { it.first.single().row.parent }.toSet()
        assertTrue(cloud.listedIds.none { it in sources }, "source folders were listed")
        assertEquals(listOf(60), byId.asked)
    }

    @Test
    fun `two groups that each keep the other copy never lose both`() = runBlocking {
        val one = copy("/其他/One.mp4")
        val two = copy("/其他/Two.mp4")
        val results = move(listOf(one) to listOf(two), listOf(two) to listOf(one))
        assertEquals(listOf(1, 0), results.map { it.moved.size })
        assertNull(results[0].problem)
        assertEquals("有 1 个已经变了，没有动", results[1].problem)
        assertTrue("/其他/Two.mp4" in fake.files())
    }

    @Test
    fun `a copy that is still on its way does not count as staying`() = runBlocking {
        val one = copy("/其他/One.mp4")
        val two = copy("/其他/Two.mp4")
        cloud.hold = CompletableDeferred()
        // 网盘慢：发出去了，列目录还在老地方
        val slow = object : ImportCloud by cloud {
            override suspend fun send(ids: List<String>, folderId: String): Exception? = null.also { cloud.sent += ids }
            override suspend fun list(folderId: String): List<CloudItem> = cloud.list(folderId)
            override suspend fun arrived(where: Map<String, String>, doubtful: Set<String>): Set<String> = cloud.arrived(where, doubtful)
        }
        val mine = MoveQueue(scope, { slow }, { it.message.orEmpty() })
        val first = CompletableDeferred<Outcome>()
        val second = CompletableDeferred<Outcome>()
        mine.add(listOf(MoveJob(1, { Prepared(listOf(one), listOf(two)) }) { moved, problem -> first.complete(Outcome(moved, problem)) }))
        withTimeout(10_000) { while (cloud.sent.isEmpty()) kotlinx.coroutines.delay(5) }
        kotlinx.coroutines.delay(100)
        mine.add(listOf(MoveJob(1, { Prepared(listOf(two), listOf(one)) }) { moved, problem -> second.complete(Outcome(moved, problem)) }))
        assertEquals(emptyList(), withTimeout(10_000) { second.await() }.moved)
        assertEquals(1, cloud.sent.size)
        cloud.hold?.complete(Unit)
        assertTrue(withTimeout(10_000) { first.await() }.problem != null)
    }

    @Test
    fun `subtitles go first and a video whose subtitle did not go stays`() = runBlocking {
        val good = copy("/其他/Good.mp4", "Good.zh.srt")
        val bad = copy("/按人物/Someone/Bad.mp4", "Bad.zh.srt")
        val stays = copy("/其他/Stay.mp4", "Stay.zh.srt")
        cloud.refuse = { ids -> if (bad.subtitles.single().first.id in ids) IllegalStateException("offline") else null }
        val results = move(listOf(good) to listOf(stays), listOf(bad) to listOf(stays))
        assertEquals(listOf(good.row.id), results[0].moved)
        assertNull(results[0].problem)
        assertEquals(emptyList(), results[1].moved)
        assertEquals("offline", results[1].problem)
        assertTrue(fake.files().containsAll(listOf("/_待删除/重复/其他/Good.mp4", "/_待删除/重复/其他/Good.zh.srt", "/按人物/Someone/Bad.mp4", "/按人物/Someone/Bad.zh.srt")))
        assertTrue(cloud.sent.indexOf(listOf(good.subtitles.single().first.id)) < cloud.sent.indexOf(listOf(good.row.id)))
    }

    @Test
    fun `a retained video without subtitles inherits the selected duplicate subtitle`() = runBlocking {
        val donor = copy("/其他/Old-LTX.mp4", "Old-LTX.zh.source.ass")
        val keeper = copy("/其他/Kept-U.mkv")
        val results = move(listOf(donor) to listOf(keeper))
        assertEquals(listOf(donor.row.id), results.single().moved)
        assertNull(results.single().problem)
        assertEquals("/其他/字幕/Kept-U.zh.source.ass", fake.pathOf(donor.subtitles.single().first.id))
    }

    @Test
    fun `what did not arrive and what could not be read is said`() = runBlocking {
        val stays = copy("/其他/Stay.mp4")
        val late = copy("/其他/Late.mp4")
        val done = copy("/其他/Done.mp4")
        cloud.missing = setOf(late.row.id)
        val results = move(listOf(late, done) to listOf(stays))
        assertEquals(listOf(done.row.id), results.single().moved)
        assertEquals("有 1 个还没移到，过一会儿再看", results.single().problem)
        cloud.missing = emptySet()
        // 留的那份不在了就不移
        val alone = copy("/其他/Alone.mp4")
        assertEquals("有 1 个已经变了，没有动", move(listOf(alone) to listOf(late)).single().problem)
        fake.fail = { it == "list" }
        val other = copy("/其他/Other.mp4")
        assertEquals("offline", move(listOf(other) to listOf(stays)).single().problem)
        fake.fail = { false }
        assertEquals(1, move(listOf(other) to listOf(stays)).single().moved.size)
    }

    @Test
    fun `only the duplicates folder may be moved into`() = runBlocking {
        val odd = copy("/我的/Odd.mp4")
        val stays = copy("/其他/Stay.mp4")
        val result = move(listOf(odd) to listOf(stays)).single()
        assertEquals("不能放到 /_待删除/重复/我的", result.problem)
        assertTrue("/我的/Odd.mp4" in fake.files())
        assertEquals(emptyList<List<String>>(), cloud.sent)
    }
}
