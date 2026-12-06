package dev.piko.shared.viewer.player

enum class PlaybackTrackLayout { VIDEO, AUDIO_ONLY, UNKNOWN }

fun playbackTrackLayout(hasVideo: Boolean, hasAudio: Boolean, videoTranscode: Boolean): PlaybackTrackLayout = when {
    hasVideo || videoTranscode -> PlaybackTrackLayout.VIDEO
    hasAudio -> PlaybackTrackLayout.AUDIO_ONLY
    else -> PlaybackTrackLayout.UNKNOWN
}

/**
 * 直接放（系统自己从网盘取）顺不顺。只看时间，播放器那边每秒报一次在不在等、在不在放、坏没坏。
 * 换一次地址用一个新的。
 */
class DirectWatch(
    private val worry: Long = 2_000,
    private val stall: Long = 8_000,
    private val steady: Long = 45_000,
    /** 还没放起来时等这么久就换路：起播慢比中途卡一下更让人等不住。 */
    private val startStall: Long = 5_000,
) {
    private var waitingSince: Long? = null
    private var steadySince: Long? = null
    private var played = false

    /** [prepare]：该备着别的路了；[leave]：该换过去了；[proven]：顺顺当当放了一阵，这种网络可以直接放。 */
    data class Verdict(val prepare: Boolean, val leave: Boolean, val proven: Boolean)

    fun see(now: Long, waiting: Boolean, playing: Boolean, broken: Boolean): Verdict {
        waitingSince = if (waiting) waitingSince ?: now else null
        val waited = waitingSince?.let { now - it } ?: 0
        if (playing) played = true
        if (waiting) steadySince = null else if (playing && steadySince == null) steadySince = now
        return Verdict(
            prepare = broken || waited >= worry,
            leave = broken || waited >= if (played) stall else startStall,
            proven = !broken && playing && steadySince?.let { now - it >= steady } == true,
        )
    }
}

/** 放着、有声音，这么久还没有画面，就当手机解不了。 */
class BlackWatch(private val limit: Long = 4_000) {
    private var since: Long? = null

    /** 返回该不该当作解不了。[black] 是正放着却没有画面。 */
    fun see(now: Long, black: Boolean): Boolean {
        since = if (black) since ?: now else null
        return since?.let { now - it >= limit } == true
    }
}

/** 连接期间有新字节或播放阶段有进展，就从当前时刻重新计算。 */
class ConnectionWatch(private val limit: Long = 15_000) {
    private var lastBytes = 0L
    private var since: Long? = null

    fun see(now: Long, connecting: Boolean, bytes: Long): Boolean {
        since = when {
            !connecting -> null
            bytes != lastBytes -> now
            else -> since ?: now
        }
        lastBytes = bytes
        return since?.let { now - it >= limit } == true
    }
}
