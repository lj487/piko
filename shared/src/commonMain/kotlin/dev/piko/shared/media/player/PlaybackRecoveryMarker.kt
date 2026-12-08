package dev.piko.shared.media.player

/** Local, durable marker storage. Keys must not be synchronized between devices. */
internal interface PlaybackRecoveryStore {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

/** A residual marker is evidence of an interrupted session, not proof of a crash.
 * Persist only an enumerated backend and stage; never persist a file name or URL.
 * Invoke from a single serialized lifecycle owner.
 */
internal class PlaybackRecoveryMarker(private val store: PlaybackRecoveryStore) {
    enum class Backend { NATIVE, COMPATIBILITY }
    enum class Stage { PREPARING, READY, PLAYING }

    private var backend: Backend? = null
    private var stage = Stage.PREPARING
    private var visible = true

    /** Consumes the previous process's marker so recovery cannot loop on the same marker. */
    fun consumeInterruptedSession(): Backend? {
        val raw = store.read(KEY)
        store.write(KEY, null)
        val parts = raw?.split(':') ?: return null
        if (parts.size != 2 || Stage.entries.none { it.name == parts[1] }) return null
        return Backend.entries.firstOrNull { it.name == parts[0] }
    }

    fun begin(value: Backend) {
        backend = value
        stage = Stage.PREPARING
        persist()
    }

    fun advance(value: Stage) {
        stage = value
        persist()
    }

    fun setVisible(value: Boolean) {
        visible = value
        persist()
    }

    fun end() {
        backend = null
        persist()
    }

    private fun persist() {
        store.write(KEY, if (visible) backend?.let { "${it.name}:${stage.name}" } else null)
    }

    private companion object {
        const val KEY = "playback.recovery.active"
    }
}
