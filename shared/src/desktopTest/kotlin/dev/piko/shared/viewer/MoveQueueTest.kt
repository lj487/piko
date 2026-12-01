package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.FakeCloud
import dev.piko.shared.viewer.imports.ImportCloud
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
        override suspend fun list(folderId: String): List<CloudItem> = fake.list(folderId).also { listed++ }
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
        queue.add(jobs.mapIndexed { i, (leave, stay) -> MoveJob(leave.size, { leave to stay }) { moved, problem -> results[i].complete(Outcome(moved, problem)) } })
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
        mine.add(listOf(MoveJob(1, { listOf(one) to listOf(two) }) { moved, problem -> first.complete(Outcome(moved, problem)) }))
        withTimeout(10_000) { while (cloud.sent.isEmpty()) kotlinx.coroutines.delay(5) }
        kotlinx.coroutines.delay(100)
        mine.add(listOf(MoveJob(1, { listOf(two) to listOf(one) }) { moved, problem -> second.complete(Outcome(moved, problem)) }))
        assertEquals(emptyList(), withTimeout(10_000) { second.await() }.moved)
        assertEquals(1, cloud.sent.size)
        cloud.hold?.complete(Unit)
        assertTrue(withTimeout(10_000) { first.await() }.problem != null)
    }

    @Test
    fun `subtitles go first and a video whose subtitle did not go stays`() = runBlocking {
        val good = copy("/其他/Good.mp4", "Good.zh.srt")
        val bad = copy("/按人物/Someone/Bad.mp4", "Bad.zh.srt")
        val stays = copy("/其他/Stay.mp4")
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
