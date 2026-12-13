package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals

class DuplicateReviewKeyTest {
    @Test
    fun organizedGroupsWithTheSameLabelHaveSeparateKeys() {
        fun copy(id: String) = Copy(CatalogRow(id, "folder", "$id.mp4", false), "/日本番号/测试", emptyList())
        val first = SameCode("整理待确认", 0, listOf(copy("a"), copy("b")), organizationGroupId = "a")
        val second = SameCode("整理待确认", 0, listOf(copy("c"), copy("d")), organizationGroupId = "c")
        val ordinary = SameCode("整理待确认", 0, listOf(copy("e"), copy("f")))
        val groups = listOf(first, second, ordinary)
        val byKey = groups.associateBy { it.key }

        assertEquals(groups, groups.map { byKey.getValue(it.key) })
    }
}
