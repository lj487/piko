package dev.piko.ui.screens.settings

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfileNavigationTest {
    @Test
    fun compactProfileDoesNotDuplicateClickableStorageCard() {
        assertFalse(profileShowsSpaceUsageRow(compact = true, hasQuota = true))
    }

    @Test
    fun spaceMapRemainsAccessibleBeforeQuotaLoadsAndOnOtherLayouts() {
        assertTrue(profileShowsSpaceUsageRow(compact = true, hasQuota = false))
        assertTrue(profileShowsSpaceUsageRow(compact = false, hasQuota = true))
        assertTrue(profileShowsSpaceUsageRow(compact = false, hasQuota = false))
    }
}
