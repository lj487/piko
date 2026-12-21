package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals

class IosViewerSettingsTest {
    @Test fun subtitleConsentIsExplicitAndSurvivesRoundTrip() {
        assertEquals(false, parseChoices("""{"version":1}""")!!.subtitles.searchable)
        val prefs = ViewerSubtitleOptions(enabled = true, mode = 2)
        val saved = choicesText(ViewerChoices(subtitles = prefs))
        assertEquals(prefs, parseChoices(saved)!!.subtitles)
        assertEquals(false, parseChoices("""{"subtitles":{"enabled":"broken"}}""")!!.subtitles.enabled)
    }

    @Test fun iosKeepsPlaybackAndForcesUnifiedNavigation() = kotlinx.coroutines.runBlocking {
        val store = object : dev.piko.shared.data.PikoCacheStore {
            var saved = choicesText(ViewerChoices(unifiedUi = false, keepAlive = true))
            override suspend fun read(key: String) = saved
            override suspend fun write(key: String, value: String) { saved = value }
        }
        val settings = ViewerSettings(store, this, unifiedOnly = true)
        settings.open("account")
        assertEquals(true, settings.unifiedUi)
        assertEquals(true, settings.flow.value.keepAlive)
        settings.change { it.copy(keepAlive = false, unifiedUi = false) }
        assertEquals(true, settings.flow.value.unifiedUi)
        assertEquals(false, settings.flow.value.keepAlive)
        val desktop = ViewerSettings(store, this)
        desktop.open("account")
        desktop.change { it.copy(unifiedUi = false) }
        assertEquals(false, desktop.unifiedUi)
    }
}
