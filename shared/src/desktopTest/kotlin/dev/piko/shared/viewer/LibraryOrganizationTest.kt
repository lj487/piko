package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportRules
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
}
