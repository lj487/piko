package dev.piko.ui.viewer

import dev.piko.shared.viewer.Operation
import dev.piko.shared.viewer.ViewerChoices
import dev.piko.data.auth.PikoPreferencesSnapshot
import dev.piko.ui.theme.ThemeMode
import dev.piko.ui.theme.initialIosMode
import kotlin.test.*

class IosProfileRoutesTest {
    @Test fun overviewHasOnlyShortcutsAndFiveSections() {
        assertEquals(listOf("星标", "云端播放历史", "下载", "回收站"), profileShortcuts.map { it.title })
        assertEquals(listOf("网盘管理", "片库管理", "播放与字幕", "安全与隐私", "应用设置"),
            (profileMain + profilePreferences).map { it.title })
    }

    @Test fun oldNamesFindTheNewDestinations() {
        val terms = mapOf(
            "索引管理" to ProfilePage.Library, "查重" to ProfilePage.Duplicates, "服务管理" to ProfilePage.Computer,
            "tpdb" to ProfilePage.Metadata, "Face ID" to ProfilePage.Privacy, "锁屏" to ProfilePage.Background,
            " VLC " to ProfilePage.Player, "JASNA" to ProfilePage.Computer, "插件" to ProfilePage.Plugins,
            "统一界面" to ProfilePage.Display, "任务通知" to ProfilePage.Transfer,
            "播放历史" to ProfilePage.History, "清空观看记录" to ProfilePage.Privacy,
        )
        terms.forEach { (term, target) -> assertTrue(target.matches(term), term) }
        assertFalse(ProfilePage.entries.any { it.matches("   ") })
    }

    @Test fun legacyAppearanceIsReadOnceWithoutOverwritingOtherPlatforms() {
        val defaults = PikoPreferencesSnapshot()
        fun mode(prefs: PikoPreferencesSnapshot, dark: Boolean, installed: Boolean = true, saved: String? = null) =
            initialIosMode(saved, prefs, dark, installed)
        assertEquals(ThemeMode.LIGHT, mode(defaults, true, installed = false))
        assertEquals(ThemeMode.DARK, mode(defaults, true))
        assertEquals(ThemeMode.LIGHT, mode(defaults.copy(themeMode = "SYSTEM"), false))
        assertEquals(ThemeMode.DARK, mode(defaults.copy(themeMode = "system"), true))
        assertEquals(ThemeMode.LIGHT, mode(defaults.copy(themeMode = "light", pureBlack = true), true))
        val old = defaults.copy(themeMode = "DARK", pureBlack = true, themeSeed = "RED")
        assertEquals(ThemeMode.DARK, mode(old, false))
        assertEquals(ThemeMode.LIGHT, mode(old.copy(einkMode = true), true))
        assertEquals(ThemeMode.LIGHT, mode(old.copy(themeSeed = "eink"), true))
        assertEquals(ThemeMode.LIGHT, mode(old, true, saved = "LIGHT"))
        assertEquals(ThemeMode.DARK, mode(old.copy(einkMode = true), false, saved = "DARK"))
        assertEquals("RED", old.themeSeed)
    }

    @Test fun compactSettingsExposeAdvancedToolsAndDropRetiredRoutes() {
        for (key in listOf("经典界面", "灵动岛", "自签测试", "唤醒视频", "水墨屏", "纯黑模式")) {
            assertFalse(ProfilePage.entries.any { it.matches(key) })
        }
        assertTrue(ProfilePage.Advanced.matches("高级设置"))
        assertTrue(ProfilePage.Plugins.matches("插件管理"))
        assertTrue(ProfilePage.Metadata.matches("TPDB"))
        assertTrue(ProfilePage.Background.matches("画中画"))
    }

    @Test fun mergedSettingsDoNotExposeLegacyColorOrForbiddenWrites() {
        assertEquals(listOf(ProfilePage.Settings), ProfilePage.entries.filter { it.matches("主题") })
        assertFalse(ProfilePage.entries.any { it.matches("主题色") || it.matches("调色板") })
        assertTrue(ProfilePage.Browse.matches("保存与命名"))
        assertTrue(ProfilePage.Network.matches("同步与数据"))
        assertFalse(ProfilePage.Drive.matches("导入视频", driveWrites = false))
        assertFalse(ProfilePage.Browse.matches("保存配套字幕", fileWrites = false))
        assertTrue(ProfilePage.Duplicates.matches("查重", driveWrites = false))
    }

    @Test fun moduleDragAndArrowsPreserveVisibilityAndOtherSettings() {
        val old = dev.piko.shared.viewer.TaskPreferences(hidden = setOf("精选"), columns = 4)
        val moved = old.moveModule("精选", 999)
        assertEquals("精选", moved.modules.last())
        assertEquals(old, moved.moveModule("精选", -999))
        assertEquals(old, old.moveModule("不存在", 1))
        assertEquals(old, old.moveModule("精选", -1))
    }

    @Test fun personCardKeepsManualPhotosAndLooksPastMissingPosters() {
        val poster = "A".repeat(40)
        val head = "B".repeat(40)
        val videoIds = listOf("first", "second")
        val person = dev.piko.shared.viewer.Person("p", "Sample", videoIds = videoIds)
        val index = dev.piko.shared.viewer.PeopleIndex(listOf(person), posters = mapOf("second" to poster))
        val card = dev.piko.ui.viewer.personCard(person, index, emptyMap())
        assertTrue(card.thumbnailLink.isNotBlank())
        val manual = dev.piko.shared.viewer.Person("p", "Sample", avatarHash = head, videoIds = videoIds)
        val chosen = dev.piko.ui.viewer.personCard(manual, index, emptyMap(), mapOf(head to "picked.jpg"))
        assertEquals("picked.jpg", chosen.thumbnailLink)
    }

    @Test fun tasksHaveOneDestination() {
        val computer = profileTaskGroup(true)
        val library = profileTaskGroup(false)
        assertEquals(listOf(Operation.JASNA), computer)
        assertEquals(Operation.entries.size, library.size + computer.size)
        assertEquals(Operation.entries.toSet(), (library + computer).toSet())
    }

    @Test fun loadingChoiceRoundTripsWithoutChangingOtherPreferences() {
        for (fast in listOf(true, false)) for (direct in listOf(true, false)) {
            val old = ViewerChoices(fastPlayback = fast, directPlay = direct, quality = 720, ownPlayer = false)
            val fallback = if (direct) LoadingMode.Direct else LoadingMode.Default
            assertEquals(fallback, LoadingMode.current(old, false))
            assertEquals(if (fast) LoadingMode.Fast else fallback, LoadingMode.current(old, true))
            LoadingMode.entries.forEach { mode ->
                val next = mode.applyTo(old)
                assertEquals(mode, LoadingMode.current(next, true))
                assertEquals(old, next.copy(fastPlayback = fast, directPlay = direct))
            }
        }
    }
}
