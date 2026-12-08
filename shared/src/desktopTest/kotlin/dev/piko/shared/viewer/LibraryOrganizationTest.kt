package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.FakeCloud
import dev.piko.shared.viewer.imports.ImportProblem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.assertFailsWith
import dev.piko.shared.viewer.imports.beforeVersionSuffix
import dev.piko.shared.viewer.imports.normalizeVersionSuffix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryOrganizationTest {
    private val rules = ImportRules(organizationRules)

    @Test
    fun plansAliasesVersionsAndManualReviewInTheSameFolder() {
        val rows = listOf(
            CatalogRow("root", "", "日本番号", true),
            CatalogRow("actor", "root", "Example Actor", true),
            CatalogRow("label", "root", "QXZA", true),
            CatalogRow("a", "actor", "QXZA-557-LTX.mp4", false, duration = 300.0),
            CatalogRow("b", "label", "qxza557-c.MKV", false, duration = 311.0),
            CatalogRow("c", "label", "qxza557-uc.mkv", false, duration = 430.0),
        )
        val index = PeopleIndex(listOf(Person("test", "Example Actor", videoIds = listOf("a", "b", "c"), kinds = setOf(PersonKind.CODE))))
        val batches = planLibraryOrganization(CatalogView(rows.associateBy { it.id }), index, rules, setOf("QXZA-557"))
        val together = batches.single { it.review }
        assertEquals(setOf("a", "b"), together.files.map { it.row.id }.toSet())
        assertTrue(together.files.all { it.destination == "/日本番号/QXZA" })
        assertEquals(setOf("QXZA-557-LTX.mp4", "qxza557-c.MKV"), together.files.map { it.name }.toSet())
        val other = batches.single { !it.review }.files.single()
        assertEquals("qxza557-uc.mkv", other.name)
        assertEquals("/日本番号/QXZA", other.destination)
        assertFalse(other.row.id in together.files.map { it.row.id })
    }

    @Test
    fun unconfirmedCodeCannotMoveAnExistingPersonFile() {
        val rows = listOf(
            CatalogRow("root", "", "按人物", true),
            CatalogRow("person", "root", "Example Actor", true),
            CatalogRow("file", "person", "QXZA-557.mp4", false, duration = 300.0),
        )
        val view = CatalogView(rows.associateBy { it.id })
        val placements = planLibraryOrganization(view, PeopleIndex(emptyList()), rules).flatMap { it.files }
        assertEquals("/按人物/Example Actor", placements.single().destination)
        assertEquals("QXZA-557.mp4", placements.single().name)
    }

    @Test
    fun keepsTheSubtitleLanguageSourceExtensionAndVersion() {
        assertEquals("A-U", normalizeVersionSuffix("A-LTX"))
        assertEquals("A-UC", normalizeVersionSuffix("A-C-LTX"))
        for (suffix in listOf("-U", "-C", "-UC")) {
            assertEquals("A$suffix", normalizeVersionSuffix("A$suffix"))
            assertEquals("A (2)$suffix", beforeVersionSuffix("A$suffix", " (2)"))
        }
        assertEquals("New-UC.zh.source.ass", relatedSubtitleName("Old-LTX.zh.source.ass", "Old-LTX.mp4", "New-UC.mkv"))
    }

    @Test
    fun previewListsVideoAndSubtitleWithoutChangingCloud() = runBlocking {
        val cloud = FakeCloud()
        val source = cloud.folder("/其他/新下载")
        val video = cloud.put("/其他/新下载/QXZA-557.mp4", hash = "VIDEO")
        val subtitle = cloud.put("/其他/新下载/QXZA-557.zh.srt", size = 1000, hash = "SUB")
        val view = CatalogView(cloud.nodes.mapValues { (id, node) ->
            CatalogRow(id, node.parent, node.name, node.item.isFolder, node.item.size, node.item.hash)
        })
        val before = cloud.all()
        val plan = buildOrganizationPreview(1, view, planLibraryOrganization(view, PeopleIndex(emptyList()), rules, setOf("QXZA-557")))
        assertEquals(before, cloud.all())
        assertTrue(cloud.calls.isEmpty())
        assertEquals(setOf(video, subtitle), plan.changes.map { it.id }.toSet())
        assertEquals(setOf("/日本番号/QXZA/QXZA-557.mp4", "/日本番号/QXZA/字幕/QXZA-557.zh.srt"), plan.changes.map { it.after }.toSet())
        val batch = plan.batches.single()
        val serialized = Json.encodeToString(OrganizationRecovery.serializer(), OrganizationRecovery(1, plan.batches))
        val restoredPlan = Json.decodeFromString(OrganizationRecovery.serializer(), serialized)
        for ((change, destination) in preflightOrganizationBatch(cloud, batch)) {
            relocateCloudFile(cloud, CatalogRow(change.id, change.originalParent, change.originalName, false, change.size, change.hash), destination, change.name)
        }
        assertEquals("/日本番号/QXZA/QXZA-557.mp4", cloud.pathOf(video))
        for (change in restoredPlan.batches.single().changes.asReversed()) restoreOrganizationChange(cloud, change)
        assertEquals("/其他/新下载/QXZA-557.mp4", cloud.pathOf(video))
        assertEquals("/其他/新下载/QXZA-557.zh.srt", cloud.pathOf(subtitle))
        assertEquals(source, cloud.nodes.getValue(video).parent)
        // Idempotent after an interrupted restoration.
        for (change in batch.changes.asReversed()) restoreOrganizationChange(cloud, change)
    }

    @Test
    fun conflictingTargetIsSkippedAndRestoreNeverOverwrites() = runBlocking {
        val cloud = FakeCloud()
        val video = cloud.put("/其他/新下载/QXZA-557.mp4", hash = "A")
        cloud.put("/日本番号/QXZA/QXZA-557.mp4", hash = "B")
        val view = CatalogView(cloud.nodes.mapValues { (id, node) ->
            CatalogRow(id, node.parent, node.name, node.item.isFolder, node.item.size, node.item.hash)
        })
        val plan = buildOrganizationPreview(1, view, planLibraryOrganization(view, PeopleIndex(emptyList()), rules, setOf("QXZA-557")))
        assertTrue(plan.changes.none { it.id == video })
        assertTrue(plan.skipped.isNotEmpty())
        val original = cloud.nodes.getValue(video).parent
        val target = cloud.folder("/其他/恢复测试")
        val change = OrganizationChange(video, original, "/其他/新下载", "QXZA-557.mp4", "/其他/恢复测试", "new.mp4", cloud.nodes.getValue(video).item.size, "A")
        cloud.rename(video, "new.mp4")
        // A crash after rename but before move is recoverable.
        restoreOrganizationChange(cloud, change)
        assertEquals("/其他/新下载/QXZA-557.mp4", cloud.pathOf(video))
        cloud.rename(video, "new.mp4")
        cloud.move(listOf(video), target)
        cloud.rename(video, "QXZA-557.mp4")
        restoreOrganizationChange(cloud, change)
        assertEquals("/其他/新下载/QXZA-557.mp4", cloud.pathOf(video))
        cloud.rename(video, "new.mp4")
        cloud.move(listOf(video), target)
        val unrelated = cloud.put("/其他/新下载/QXZA-557.mp4", hash = "C")
        assertFailsWith<ImportProblem> { restoreOrganizationChange(cloud, change) }
        assertEquals("/其他/恢复测试/new.mp4", cloud.pathOf(video))
        assertEquals("/其他/新下载/QXZA-557.mp4", cloud.pathOf(unrelated))
    }
}
