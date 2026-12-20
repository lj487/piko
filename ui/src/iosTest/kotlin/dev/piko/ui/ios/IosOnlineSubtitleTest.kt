package dev.piko.ui.ios

import dev.piko.shared.media.player.parseSubtitleCues
import dev.piko.shared.media.subtitle.OnlineSubtitleValidator
import dev.piko.shared.media.subtitle.OnlineSubtitleDownloadResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class IosOnlineSubtitleTest {
    @Test fun decodesLegacySubtitlesWithoutChangingUtf8() {
        fun decoded(tag: String, vararg bytes: Int) = iosSubtitleUtf8(ByteArray(bytes.size) { bytes[it].toByte() }, tag).decodeToString()
        assertEquals("中文", decoded("zh-CN", 0xd6, 0xd0, 0xce, 0xc4))
        assertEquals("中文", decoded("zh-TW", 0xa4, 0xa4, 0xa4, 0xe5))
        assertEquals("あ", decoded("ja", 0x82, 0xa0))
        assertEquals("简体", iosSubtitleUtf8("简体".encodeToByteArray(), "ja").decodeToString())
    }

    @Test fun downloadedTextUsesTheSameTimelineAfterSeeking() {
        val bytes = "1\n00:00:01,000 --> 00:00:04,000\n这是第一条中文字幕\n".encodeToByteArray()
        val ready = assertIs<OnlineSubtitleDownloadResult.Success>(OnlineSubtitleValidator.validateAndNormalize(bytes, "movie.srt"))
        val track = parseSubtitleCues(ready.subtitle.utf8Bytes.decodeToString())
        assertEquals("这是第一条中文字幕", track.textAt(1200))
        assertEquals(null, track.textAt(4200))
        assertEquals("这是第一条中文字幕", track.textAt(1100))
    }
}
