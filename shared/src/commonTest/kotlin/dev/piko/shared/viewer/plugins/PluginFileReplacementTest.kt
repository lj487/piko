package dev.piko.shared.viewer.plugins

import dev.piko.shared.viewer.PLUGIN_PENDING
import dev.piko.shared.viewer.imports.FakeCloud
import dev.piko.shared.viewer.imports.ImportFolders
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginFileReplacementTest {
    private val cloud = FakeCloud()
    private val path = "/_片库/插件/sort.js"
    private val original = cloud.put(path)
    private val folder = cloud.folder(path.substringBeforeLast('/'))
    private val folders = ImportFolders(cloud)

    @Test
    fun failedUploadKeepsOriginalAtItsName() = runBlocking {
        assertFailsWith<IllegalStateException> {
            installPluginFile(cloud, folders, folder, "sort.js") { error("offline") }
        }
        assertEquals(path, cloud.pathOf(original))
        assertFalse("move" in cloud.calls)
    }

    @Test
    fun publishesUploadedFileAndArchivesOriginal() = runBlocking {
        val replacement = install()
        assertEquals(path, cloud.pathOf(replacement))
        assertEquals("$PLUGIN_PENDING/sort.js", cloud.pathOf(original))
    }

    @Test
    fun failedPublicationRestoresOriginal() = runBlocking {
        cloud.fail = { it == "rename sort.js" }
        assertFailsWith<IllegalStateException> { install() }
        assertEquals(path, cloud.pathOf(original))
        assertEquals(listOf("sort.js"), cloud.list(folder).map { it.name }.filter(PLUGIN_NAME::matches))
    }

    private suspend fun install(): String {
        var replacement = ""
        installPluginFile(cloud, folders, folder, "sort.js") { name ->
            assertEquals(path, cloud.pathOf(original))
            assertTrue(PLUGIN_STAGED_NAME.matches(name))
            assertFalse(PLUGIN_NAME.matches(name))
            cloud.new(name, folder, false).also { replacement = it }
        }
        return replacement
    }
}
