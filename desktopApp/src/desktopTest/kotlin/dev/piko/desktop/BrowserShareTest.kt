package dev.piko.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BrowserShareTest {
    @Test
    fun acceptsOnlyPikPakShareIdAndPasscode() {
        assertEquals("https://mypikpak.com/s/File_1?pwd=c0dE", incomingBrowserShare("piko-share://open/File_1?pwd=c0dE"))
        assertEquals("https://mypikpak.com/s/abc", incomingBrowserShare("piko-share://open/abc"))
        for (bad in listOf("piko-share://else/abc", "piko-share://open@else/abc", "piko-share://open/a%2fb",
            "piko-share://open/abc?url=https://mypikpak.com/s/other", "piko-share://open/abc#xyz")) {
            assertNull(incomingBrowserShare(bad))
        }
    }
}
