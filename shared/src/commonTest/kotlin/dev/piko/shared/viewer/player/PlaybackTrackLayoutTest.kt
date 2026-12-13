package dev.piko.shared.viewer.player

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackTrackLayoutTest {
    @Test
    fun observedAudioWithoutVideoConfirmsAnAudioOnlySource() {
        assertEquals(PlaybackTrackLayout.AUDIO_ONLY, playbackTrackLayout(hasVideo = false, hasAudio = true, videoTranscode = false))
        assertEquals(PlaybackTrackLayout.UNKNOWN, playbackTrackLayout(hasVideo = false, hasAudio = false, videoTranscode = false))
    }

    @Test
    fun videoTracksAndVideoTranscodesStillRequireAPicture() {
        assertEquals(PlaybackTrackLayout.VIDEO, playbackTrackLayout(hasVideo = true, hasAudio = true, videoTranscode = false))
        assertEquals(PlaybackTrackLayout.VIDEO, playbackTrackLayout(hasVideo = false, hasAudio = true, videoTranscode = true))
    }
}
