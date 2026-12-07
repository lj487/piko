package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportJob
import dev.piko.shared.viewer.imports.JobState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BackgroundTest {
    private fun job(id: String, state: JobState) = ImportJob(id, "magnet:?xt=urn:btih:$id", 1, name = "secret title $id", state = state)

    @Test
    fun `only changes are told and no titles are in them`() {
        val before = mapOf("a" to JobState.ORGANIZING, "b" to JobState.ORGANIZING, "c" to JobState.DOWNLOADING, "d" to JobState.DONE)
        val now = listOf(job("a", JobState.DONE), job("b", JobState.DONE), job("c", JobState.ASKING), job("d", JobState.DONE), job("e", JobState.FAILED))
        val said = importNotices(before, now)
        assertEquals(listOf("导入整理好了" to "2 个已经放进库里", "导入要你选" to "有 1 个和库里的同一集分不出留哪个，打开应用选"), said)
        assertTrue(said.none { (title, body) -> "secret" in title + body })
        // 刚打开、什么也没变
        assertEquals(emptyList(), importNotices(null, now))
        assertEquals(emptyList(), importNotices(now.associate { it.id to it.state }, now))
    }

    @Test
    fun `work being done is counted until it ends, also when it fails`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val running = async(Dispatchers.Default) { ViewerBusy.holding { gate.await() } }
        while (ViewerBusy.working.value == 0) kotlinx.coroutines.yield()
        assertEquals(1, ViewerBusy.working.value)
        assertFailsWith<IllegalStateException> { ViewerBusy.holding { error("boom") } }
        assertEquals(1, ViewerBusy.working.value)
        gate.complete(Unit)
        running.await()
        assertEquals(0, ViewerBusy.working.value)
    }

    @Test
    fun `a submitted task holds the process before it can run`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val task = ViewerBusy.launch(this) { release.await() }
        assertEquals(1, ViewerBusy.working.value)
        release.complete(Unit)
        task.join()
        assertEquals(0, ViewerBusy.working.value)
    }

    @Test
    fun `the two new switches are kept and are off at first`() {
        assertEquals(false to false, ViewerChoices().let { it.notify to it.keepAlive })
        val back = parseChoices(choicesText(ViewerChoices(notify = true, keepAlive = true)))!!
        assertEquals(true to true, back.notify to back.keepAlive)
        assertEquals(false to false, parseChoices("""{"version":1}""")!!.let { it.notify to it.keepAlive })
    }

    @Test
    fun `the portrait match and angle are kept`() {
        assertEquals(FaceMatch.NORMAL to FaceAngle.SLIGHT, ViewerChoices().let { it.faceMatch to it.faceAngle })
        val back = parseChoices(choicesText(ViewerChoices(faceMatch = FaceMatch.STRICT, faceAngle = FaceAngle.FRONT)))!!
        assertEquals(FaceMatch.STRICT to FaceAngle.FRONT, back.faceMatch to back.faceAngle)
        assertEquals(FaceMatch.NORMAL to FaceAngle.SLIGHT, parseChoices("""{"version":1,"faceMatch":"X"}""")!!.let { it.faceMatch to it.faceAngle })
    }

    @Test
    fun `how far the drive may be changed is kept and starts at view only`() {
        assertEquals(ViewerWrites.VIEW, ViewerChoices().writes)
        for (each in ViewerWrites.entries) assertEquals(each, parseChoices(choicesText(ViewerChoices(writes = each)))!!.writes)
        assertEquals(ViewerWrites.VIEW, parseChoices("""{"version":1,"writes":"WHATEVER"}""")!!.writes)
    }
}
