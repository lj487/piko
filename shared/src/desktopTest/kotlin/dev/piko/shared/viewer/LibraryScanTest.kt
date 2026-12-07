package dev.piko.shared.viewer

import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LibraryScanTest {
    private val store = object : PikoCacheStore {
        val entries = mutableMapOf<String, String>()
        override suspend fun read(key: String): String? = entries[key]
        override suspend fun write(key: String, value: String) { entries[key] = value }
    }
    private var time = 100L

    @Test
    fun `scan period persists and a scan prefers the latest Windows index`() {
        assertEquals(24, parseChoices(choicesText(ViewerChoices(libraryScanHours = 24)))?.libraryScanHours)
        assertEquals(0, parseChoices("""{"version":1}""")?.libraryScanHours)
        fun index(name: String) = FileStat(kind = "drive#file", name = name, size = "42")
        val formal = index("people-20261205-120000.json")
        val newerPhone = index("people-20261206-100000-phone.json")
        assertEquals(formal.name, newestPeopleFile(listOf(formal, newerPhone), preferFormal = true)?.name)
        assertEquals(newerPhone.name, newestPeopleFile(listOf(newerPhone), preferFormal = true)?.name)
        assertEquals(newerPhone.name, newestPeopleFile(listOf(formal, newerPhone))?.name)
    }

    @Test
    fun `only completed scans advance the schedule and manual runs bypass the interval`() = runBlocking {
        val scan = LibraryScan(store) { time }
        scan.open("A")
        scan.run("A", 0, manual = false) { error("disabled") }
        assertEquals(LibraryScanPhase.IDLE, scan.flow.value.phase)
        scan.run("A", 6, manual = false) { LibraryScanPhase.WAITING_DIRECTORY }
        assertEquals(LibraryScanPhase.WAITING_DIRECTORY, scan.flow.value.phase)
        assertNull(scan.flow.value.lastSuccess)
        scan.run("A", 6, manual = false) { LibraryScanPhase.COMPLETED }
        assertEquals(time, scan.flow.value.lastSuccess)
        time += 5_000
        scan.run("A", 6, manual = false) { error("not due") }
        assertEquals(LibraryScanPhase.COMPLETED, scan.flow.value.phase)
        scan.run("A", 0, manual = true) { LibraryScanPhase.FAILED }
        assertEquals(LibraryScanPhase.FAILED, scan.flow.value.phase)
        assertEquals(100L, scan.flow.value.lastSuccess)
        val restarted = LibraryScan(store) { time }
        restarted.open("A")
        assertEquals(100L, restarted.flow.value.lastSuccess)
        restarted.open("B")
        assertNull(restarted.flow.value.lastSuccess)
    }

    @Test
    fun `manual scan applies a drive delta and consumes the formal index`() = smoke { scope ->
        val directory = Files.createTempDirectory("piko-library-scan").toFile()
        val server = FakePikPakServer()
        val library = server.addFolder("_片库")
        val peopleFolder = server.addFolder("按人物")
        val personFolder = server.addFolder("Person", peopleFolder.id)
        val old = server.addVideo("old.mp4", personFolder.id)
        fun index(name: String) = """{"version":1,"people":[{"id":"p","name":"$name","videos":["${old.id}"]}]}""".encodeToByteArray()
        val formalName = "people-20261205-120000.json"
        server.addFile("people-20261206-120000-phone.json", library.id, content = index("Phone"))
        val http = server.httpClient()
        val client = PikPakClient("smoke@piko.dev", "pw", sessionStore = InMemorySessionStore(), httpClient = http)
        val repository = PikoDriveRepository(server.provider(client), treeDatabaseFactory = DesktopPikoTreeDatabaseFactory(directory))
        try {
            repository.warmDriveTree().getOrThrow()
            val added = server.addVideo("new.mp4", personFolder.id)
            val web = object : ViewerWeb {
                override suspend fun page(url: String) = ""
                override suspend fun part(url: String, start: Long, length: Int) = ByteArray(0)
                override suspend fun picture(url: String) = ByteArray(0)
                override suspend fun ask(url: String, key: String, body: String) = "{}"
            }
            val data = ViewerData(store, store, scope, { client }, { repository }, web = web, now = { time })
            withTimeout(5_000) { data.scanLibrary(manual = true) }
            val waiting = data.libraryScan.value
            assertEquals(LibraryScanPhase.WAITING_INDEX, waiting.phase)
            assertNull(waiting.lastSuccess)
            server.addFile(formalName, library.id, content = index("Formal"))
            withTimeout(5_000) { data.scanLibrary(manual = true) }
            val result = data.libraryScan.value
            assertEquals(LibraryScanPhase.COMPLETED, result.phase)
            assertEquals(time, result.lastSuccess)
            assertEquals(formalName, data.people.state.value.fileName)
            assertEquals("Formal", data.people.state.value.index?.people?.single()?.name)
            assertEquals("new.mp4", repository.driveTreeIndex.file(added.id)?.name)
        } finally {
            repository.enterAccount(null)
            http.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `a second scan cannot overlap or update a different account status`() = runBlocking {
        withTimeout(5_000) {
            val scan = LibraryScan(store) { time }
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            scan.open("A")
            val task = launch {
                scan.run("A", 0, manual = true) {
                    started.complete(Unit)
                    finish.await()
                    LibraryScanPhase.COMPLETED
                }
            }
            started.await()
            scan.run("A", 0, manual = true) { error("overlap") }
            assertEquals(LibraryScanPhase.RUNNING, scan.flow.value.phase)
            scan.open("B")
            finish.complete(Unit)
            task.join()
            assertNull(scan.flow.value.lastSuccess)
            scan.open("A")
            assertEquals(time, scan.flow.value.lastSuccess)
        }
    }
}
