package dev.piko.shared.viewer

import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.PikPakException
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 看片版的目录读原版那一份，从没列全到跟着变。 */
class RepositoryTreeTest {
    private class Memory : PikoCacheStore {
        val files = mutableMapOf<String, String>()
        override suspend fun read(key: String): String? = files[key]
        override suspend fun write(key: String, value: String) {
            files[key] = value
        }
    }

    @Test
    fun `the tree is followed and the own list is left alone`() = smoke {
        val directory = Files.createTempDirectory("piko-viewer-tree").toFile()
        val server = FakePikPakServer()
        val first = server.addFile("first.mp4")
        server.addFile("picture.jpg")
        val offline = AtomicBoolean(false)
        val asked = AtomicInteger()
        val http = server.httpClient()
        http.plugin(HttpSend).intercept { request ->
            if (request.url.parameters["with_audit"] == "true") {
                asked.incrementAndGet()
                if (offline.get()) throw PikPakException(7, "permission_denied", httpStatus = 403)
            }
            execute(request)
        }
        val account = "smoke@piko.dev"
        val client = PikPakClient(account, "pw", sessionStore = InMemorySessionStore(), httpClient = http)
        val repository = PikoDriveRepository(server.provider(client), treeDatabaseFactory = DesktopPikoTreeDatabaseFactory(directory))
        try {
            val memory = Memory()
            val tree = RepositoryTree { repository }
            val catalog = DriveCatalog.of({ client }, memory, tree) { 0L }
            // 没列全：不等它，自己列
            assertNull(tree.sync(account, force = false))
            assertTrue(first.id in catalog.view(account).rows)
            assertEquals(1, memory.files.size)
            val own = memory.files.toMap()

            repository.warmDriveTree().getOrThrow()
            val version = assertNotNull(tree.sync(account, force = true))
            assertEquals(version, tree.sync(account, force = false), "刚对过、没变就还是这一版")
            assertNull(tree.sync("someone-else", force = true))
            val view = catalog.view(account, fresh = 0)
            assertEquals(listOf("first.mp4"), view.rows.values.filter { !it.isFolder }.map { it.name })

            val second = server.addFile("second.mp4")
            first.name = "renamed.mp4"
            assertNotEquals(version, tree.sync(account, force = true))
            val later = catalog.view(account, fresh = 0).rows
            assertEquals(setOf("renamed.mp4", "second.mp4"), later.values.filter { !it.isFolder }.map { it.name }.toSet())
            assertTrue(second.id in later)
            assertEquals(own, memory.files, "用这一份时不写自己的")

            offline.set(true)
            assertFails { catalog.view(account, fresh = 0) }
            assertTrue(second.id in catalog.view(account).rows, "平常取不到就用已有的")
            val before = asked.get()
            catalog.view(account)
            assertEquals(before, asked.get(), "刚对过的不再去")
            assertFalse(memory.files != own)
        } finally {
            repository.enterAccount(null)
            http.close()
            directory.deleteRecursively()
        }
    }
}
