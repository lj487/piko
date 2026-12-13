package dev.piko.desktop.cast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.desktop.ui.player.PlayerWindowSlot
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.ui.VideoPlayerRequest
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put

/** All window and player state is accessed on the Compose UI dispatcher. */
internal class DesktopCastPlayer(
    private val slots: MutableList<PlayerWindowSlot>,
    private val resolve: suspend (String, Long) -> VideoPlayerRequest,
    private val ui: CoroutineDispatcher = Dispatchers.Main.immediate,
) : CastPlayer {
    var slot by mutableStateOf<PlayerWindowSlot?>(null)
        private set
    private var state: PlayerScreenState? = null
    private var playbackId: String? = null
    private var openedAt = 0L

    override suspend fun open(fileId: String, positionMillis: Long, checkSession: () -> Unit) = withContext(ui) {
        checkSession()
        val request = resolve(fileId, positionMillis)
        checkSession()
        state = null
        playbackId = UUID.randomUUID().toString()
        openedAt = System.currentTimeMillis()
        val retained = slot?.takeIf { it in slots }
        if (retained == null) {
            slot = PlayerWindowSlot(request).also(slots::add)
        } else {
            retained.request = request
            retained.requestGeneration++
            retained.raise++
        }
        snapshot()
    }

    val attach: (PlayerScreenState) -> AutoCloseable = { attached ->
        state = attached
        AutoCloseable { if (state === attached) state = null }
    }

    fun forgetWindow() {
        slot = null
        state = null
        playbackId = null
    }

    override suspend fun status(checkSession: () -> Unit) = withContext(ui) {
        checkSession()
        snapshot()
    }

    override suspend fun control(action: String, playbackId: String, positionMillis: Long?, checkSession: () -> Unit) = withContext(ui) {
        checkSession()
        if (this@DesktopCastPlayer.playbackId != playbackId || slot !in slots) throw CastFailure(409, "stale_playback")
        val active = state ?: throw CastFailure(409, "player_not_ready")
        if (active.isPreparing || active.isRecovering || active.errorMessage != null || !active.isFirstFrameReady) {
            throw CastFailure(409, "player_not_ready")
        }
        when (action) {
            "pause" -> active.pause()
            "resume" -> active.play()
            "seek" -> active.seekTo(positionMillis!!)
            else -> throw CastFailure(400, "invalid_command")
        }
        snapshot()
    }

    private fun snapshot() = castJson {
        val currentSlot = slot?.takeIf { it in slots }
        val active = state.takeIf { currentSlot != null }
        val timedOut = active == null && currentSlot != null && System.currentTimeMillis() - openedAt > 30_000
        val error = when {
            timedOut -> "player_start_timeout"
            active?.errorMessage != null -> "playback_failed"
            else -> null
        }
        put("state", when {
            currentSlot == null -> "idle"
            error != null -> "error"
            active?.isPlaybackEnded == true && !active.isPreparing -> "ended"
            active == null || active.isPreparing || active.isRecovering || !active.isFirstFrameReady -> "preparing"
            active.isPlaying -> "playing"
            else -> "paused"
        })
        put("playbackId", playbackId.takeIf { currentSlot != null })
        put("fileId", active?.fileId ?: currentSlot?.request?.fileId)
        put("positionMillis", active?.positionMillis?.coerceAtLeast(0) ?: 0)
        put("durationMillis", active?.durationMillis?.coerceAtLeast(0) ?: 0)
        put("buffering", active?.isLoading ?: (currentSlot != null && !timedOut))
        put("error", error)
        put("sampledAt", System.currentTimeMillis())
    }
}
