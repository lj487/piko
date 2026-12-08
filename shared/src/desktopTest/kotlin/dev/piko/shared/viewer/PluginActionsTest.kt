package dev.piko.shared.viewer

import dev.piko.shared.viewer.plugins.PluginAction
import dev.piko.shared.viewer.plugins.PluginPermission
import kotlin.test.assertNotEquals
import io.github.nihildigit.pikpak.FileStat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PluginActionsTest {
    private fun folder(id: String, name: String, parent: String = "") = FileStat(kind = "drive#folder", id = id, parentId = parent, name = name)
    private fun video(id: String, name: String, parent: String) = FileStat(kind = "drive#file", id = id, parentId = parent, name = name, size = "1000", createdTime = "2026-12-02T10:00:00")

    private val view = CatalogView(
        listOf(
            folder("jav", "日本番号"), folder("abc", "ABC", "jav"), folder("pack", "My Pack"), folder("trash", "_待删除"), folder("lib", "_片库"), folder("hidden", ".piko"),
            video("v1", "ABC-123.mp4", "pack"), video("v2", "ABC-001.mp4", "abc"), video("v3", "old.mkv", "pack"), video("t1", "gone.mp4", "trash"), video("h1", "x.mp4", "hidden"),
        ).map(::rowOf).associateBy { it.id },
    )
    private val action = PluginAction("sort.js", "pack", "整理")

    private fun plan(ops: String, permissions: Set<PluginPermission> = PluginPermission.entries.toSet()) =
        pluginPlan(action, Json.parseToJsonElement(ops), view, permissions)

    @Test
    fun `the script sees the drive without the pending, library and hidden folders`() {
        val snapshot = pluginSnapshot(view, null)
        assertEquals(setOf("v1", "v2", "v3"), snapshot["videos"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet())
        assertEquals("/My Pack", snapshot["videos"]!!.jsonArray.first { it.jsonObject["id"] == JsonPrimitive("v1") }.jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals(listOf("/My Pack", "/日本番号", "/日本番号/ABC"), snapshot["folders"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `only moves into the library, renames that keep the extension and moves to pending are taken`() {
        val plan = plan(
            """[
              {"op":"move","id":"v1","to":"日本番号/ABC/"},
              {"op":"move","id":"v1","to":"/日本番号/DEF"},
              {"op":"move","id":"v2","to":"/日本番号/ABC"},
              {"op":"move","id":"v3","to":"/My Pack/sub"},
              {"op":"move","id":"v3","to":"/日本番号/_hidden"},
              {"op":"move","id":"v3","to":"/日本番号/../x"},
              {"op":"rename","id":"v3","name":"new.mkv"},
              {"op":"rename","id":"v2","name":"ABC-001.avi"},
              {"op":"rename","id":"v2","name":"a/b.mp4"},
              {"op":"pending","id":"v3"},
              {"op":"move","id":"t1","to":"/日本番号/ABC"},
              {"op":"delete","id":"v2"},
              {"op":"move","id":"nope","to":"/日本番号/ABC"}
            ]""",
        )
        assertEquals(mapOf("/日本番号/ABC" to listOf("v1")), plan.moves)
        assertEquals(mapOf("v3" to "new.mkv"), plan.renames)
        assertEquals(listOf("v3"), plan.pending)
        assertEquals(3, plan.total)
        assertEquals(10, plan.skipped.size, plan.skipped.toString())
        assertTrue("ABC-001.mp4：已经在那里" in plan.skipped)
        assertTrue("ABC-001.mp4：不能改扩展名" in plan.skipped)
        assertTrue("不认得的操作 delete" in plan.skipped)
        assertEquals(listOf("ABC-123.mp4 → /日本番号/ABC", "old.mkv 改名为 new.mkv", "old.mkv 移到待删除"), plan.examples)
    }

    @Test
    fun `a reply that is not a list does nothing`() {
        val plan = pluginPlan(action, JsonPrimitive("hello"), view, setOf(PluginPermission.ACTION_READ))
        assertEquals(0, plan.total)
        assertEquals(listOf("插件回的不是一张单子"), plan.skipped)
    }

    @Test
    fun `denied writes and guessed hidden IDs never enter a confirmed plan`() {
        val result = plan("""[
          {"op":"rename","id":"v1","name":"changed.mp4"},
          {"op":"move","id":"v3","to":"/其他"},
          {"op":"pending","id":"v2"},
          {"op":"move","id":"h1","to":"/其他"}
        ]""", setOf(PluginPermission.ACTION_READ, PluginPermission.RENAME))
        assertEquals(mapOf("v1" to "changed.mp4"), result.renames)
        assertEquals(1, result.total)
        assertEquals(3, result.skipped.size)
        val changed = CatalogView(view.rows + ("v1" to CatalogRow("v1", "pack", "externally-changed.mp4", false)))
        assertNotEquals(result.sourceDigest, pluginSourceDigest(changed, result.sourceIds))
        assertEquals(0, plan("""[{"op":"rename","id":"v1","name":"changed.mp4"}]""", setOf(PluginPermission.RENAME)).total)
    }
}
