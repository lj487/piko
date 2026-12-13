package dev.piko.shared.viewer.player

import dev.piko.shared.media.player.MAX_DOUBLE_TAP_ZONE_FRACTION
import dev.piko.shared.media.player.MAX_VERTICAL_ZONE_FRACTION
import dev.piko.shared.media.player.MIN_DOUBLE_TAP_ZONE_FRACTION
import dev.piko.shared.media.player.MIN_VERTICAL_ZONE_FRACTION
import dev.piko.shared.media.player.PlayerGestureConfig
import dev.piko.shared.media.player.VerticalSwipeAction
import kotlin.math.abs
import kotlin.math.hypot

enum class TapZone { REWIND, PLAY, FORWARD }

enum class TouchLevel { BRIGHTNESS, VOLUME }

enum class TouchTick { START, EDGE, TAP }

/** 手势认出来以后做什么。 */
interface PlayerTouchSink {
    /** 时长；还不知道为 0，这时不能划进度。 */
    val durationMs: Long
    val positionMs: Long

    /** 长按能不能快放：没在放时不能。 */
    val canFast: Boolean
    val canPrevious: Boolean
    val canNext: Boolean

    fun tapped()
    fun doubleTapped(zone: TapZone)

    /** 正在划进度；[cancelled] 时松手不跳。 */
    fun seeking(startMs: Long, targetMs: Long, cancelled: Boolean)

    /** 划完了；不跳为 null。 */
    fun seekEnded(targetMs: Long?)
    fun level(kind: TouchLevel): Float

    /** 返回真正设成了多少。 */
    fun changeLevel(kind: TouchLevel, value: Float): Float
    fun levelEnded()
    fun fast(on: Boolean)
    fun pinchStarted(x: Float, y: Float)
    fun pinchChanged(scale: Float, x: Float, y: Float)
    fun pinchEnded(cancelled: Boolean)

    /** 竖划换视频：1 下一个，-1 上一个，0 还没定；[armed] 时松手就换。 */
    fun episodeSwiping(direction: Int, armed: Boolean)
    fun episodeEnded(direction: Int)
    fun tick(kind: TouchTick)
}

/**
 * 播放画面上的手势，规则和默认值照原作者的 `PlayerGestures.kt`。
 *
 * 单击、双击、长按、拖、捏互斥：一次触摸只认一种。只收手指的坐标（点）和时间（秒），不碰界面，
 * 到时间才有结果的（长按、单击等第二下）由调用方按 [deadline] 叫 [tick]。
 */
class PlayerTouch(private val sink: PlayerTouchSink) {
    var config: PlayerGestureConfig = PlayerGestureConfig.Default

    /** 锁着时只认单击。 */
    var locked: Boolean = false
        set(value) {
            if (field == value) return
            cancel()
            field = value
        }

    private var width = 1f
    private var height = 1f

    private sealed interface State {
        data object Idle : State

        class Pressed(val id: Int, val x: Float, val y: Float, val second: Boolean, val continues: Boolean) : State

        class Seek(val id: Int, val x: Float, val y: Float, val startMs: Long, val durationMs: Long, val canCancel: Boolean, var cancelled: Boolean = false, var targetMs: Long = startMs) : State

        class Adjust(val id: Int, val y: Float, val kind: TouchLevel, val base: Float, var value: Float) : State

        class Episode(val id: Int, val y: Float, var direction: Int = 0, var armed: Boolean = false) : State

        class Fast(val id: Int) : State

        class Pinch(val first: Int, val other: Int, val distance: Float) : State

        /** 这次触摸不再认任何东西，等手指全抬起来。 */
        data object Over : State
    }

    private var state: State = State.Idle
    private val fingers = LinkedHashMap<Int, Pair<Float, Float>>()
    private var longPressAt = 0.0
    private var tapAt = 0.0
    private var continueUntil = 0.0

    /** 该在这个时刻叫一次 [tick]；没有为负数。 */
    val deadline: Double
        get() {
            val long = if (state is State.Pressed && longPressAt > 0) longPressAt else 0.0
            return when {
                long > 0 && tapAt > 0 -> minOf(long, tapAt)
                long > 0 -> long
                tapAt > 0 -> tapAt
                else -> -1.0
            }
        }

    fun resize(width: Float, height: Float) {
        val w = width.coerceAtLeast(1f)
        val h = height.coerceAtLeast(1f)
        if (w == this.width && h == this.height) return
        // 转屏时手里的拖动没有意义了
        cancel()
        this.width = w
        this.height = h
    }

    fun down(id: Int, x: Float, y: Float, now: Double) {
        tick(now)
        fingers[id] = x to y
        when (val s = state) {
            State.Idle -> {
                val zone = zoneAt(x)
                val continues = !locked && zone != TapZone.PLAY && now < continueUntil
                val second = !locked && tapAt > 0 && !continues
                tapAt = 0.0
                longPressAt = if (!locked && config.longPressSpeedEnabled && sink.canFast) now + LONG_PRESS else 0.0
                state = State.Pressed(id, x, y, second, continues)
            }
            is State.Pressed -> {
                longPressAt = 0.0
                if (locked) {
                    state = State.Over
                } else {
                    val (firstX, firstY) = fingers.getValue(s.id)
                    state = State.Pinch(s.id, id, hypot(firstX - x, firstY - y).coerceAtLeast(1f))
                    sink.pinchStarted((firstX + x) / 2, (firstY + y) / 2)
                }
            }
            // 拖着、按着时多出来的手指不管
            else -> Unit
        }
    }

    fun move(id: Int, x: Float, y: Float, now: Double) {
        tick(now)
        if (id !in fingers) return
        fingers[id] = x to y
        when (val s = state) {
            is State.Pressed -> if (id == s.id && hypot(x - s.x, y - s.y) > SLOP) {
                longPressAt = 0.0
                state = if (locked) State.Over else startDrag(s, x, y)
                drag(x, y)
            }
            is State.Pinch -> if (id == s.first || id == s.other) pinch(s)
            else -> if (id == owner()) drag(x, y)
        }
    }

    fun up(id: Int, x: Float, y: Float, now: Double) {
        tick(now)
        if (fingers.remove(id) == null) return
        when (val s = state) {
            is State.Pressed -> if (id == s.id) {
                longPressAt = 0.0
                state = State.Idle
                release(s, x, now)
            }
            is State.Pinch -> if (id == s.first || id == s.other) {
                state = State.Over
                finish(s, commit = true)
            }
            State.Idle, State.Over -> Unit
            else -> if (id == owner()) {
                state = State.Over
                finish(s, commit = true)
            }
        }
        if (fingers.isEmpty() && state == State.Over) state = State.Idle
    }

    /** 被系统打断：什么都不做就收起来。 */
    fun cancel() {
        val s = state
        state = State.Idle
        fingers.clear()
        longPressAt = 0.0
        tapAt = 0.0
        finish(s, commit = false)
    }

    fun tick(now: Double) {
        val s = state
        if (s is State.Pressed && longPressAt > 0 && now >= longPressAt) {
            longPressAt = 0.0
            if (sink.canFast) {
                state = State.Fast(s.id)
                sink.tick(TouchTick.START)
                sink.fast(true)
            }
        }
        if (tapAt > 0 && now >= tapAt) {
            tapAt = 0.0
            sink.tapped()
        }
    }

    private fun owner(): Int? = when (val s = state) {
        is State.Seek -> s.id
        is State.Adjust -> s.id
        is State.Episode -> s.id
        is State.Fast -> s.id
        is State.Pressed -> s.id
        else -> null
    }

    private fun zoneAt(x: Float): TapZone {
        if (!config.doubleTapSeekEnabled) return TapZone.PLAY
        val side = config.doubleTapZoneFraction.coerceIn(MIN_DOUBLE_TAP_ZONE_FRACTION, MAX_DOUBLE_TAP_ZONE_FRACTION)
        return when {
            x <= width * side -> TapZone.REWIND
            x >= width * (1f - side) -> TapZone.FORWARD
            else -> TapZone.PLAY
        }
    }

    private fun release(s: State.Pressed, x: Float, now: Double) {
        if (locked) return sink.tapped()
        if (!s.second && !s.continues) {
            tapAt = now + DOUBLE_TAP
            return
        }
        val zone = zoneAt(x)
        sink.tick(TouchTick.TAP)
        sink.doubleTapped(zone)
        // 读数还在的时候接着点同一侧，一下算一次
        continueUntil = if (zone == TapZone.PLAY) 0.0 else now + CONTINUE
    }

    private fun startDrag(s: State.Pressed, x: Float, y: Float): State {
        // 从屏幕边缘划进来的是系统手势：返回、通知、回桌面
        if (s.x < EDGE || s.x > width - EDGE || s.y < EDGE || s.y > height - EDGE) return State.Over
        if (abs(x - s.x) >= abs(y - s.y)) {
            val duration = sink.durationMs
            if (!config.swipeSeekEnabled || duration <= 0) return State.Over
            sink.tick(TouchTick.START)
            // 起手就在取消的角里，这次不算取消
            return State.Seek(s.id, s.x, s.y, sink.positionMs.coerceIn(0, duration), duration, config.swipeSeekCancelZone && !inCancelCorner(s.x, s.y))
        }
        if (!config.swipeBrightnessVolumeEnabled) return State.Over
        val side = config.verticalZoneFraction.coerceIn(MIN_VERTICAL_ZONE_FRACTION, MAX_VERTICAL_ZONE_FRACTION)
        val action = when {
            s.x < width * side -> config.leftVerticalSwipe
            s.x > width * (1f - side) -> config.rightVerticalSwipe
            else -> VerticalSwipeAction.None
        }
        val started = when (action) {
            VerticalSwipeAction.Brightness -> adjust(s, TouchLevel.BRIGHTNESS)
            VerticalSwipeAction.Volume -> adjust(s, TouchLevel.VOLUME)
            VerticalSwipeAction.Episode -> if (sink.canPrevious || sink.canNext) State.Episode(s.id, s.y) else State.Over
            VerticalSwipeAction.None -> State.Over
        }
        if (started != State.Over) sink.tick(TouchTick.START)
        return started
    }

    private fun adjust(s: State.Pressed, kind: TouchLevel): State {
        val base = sink.level(kind)
        return State.Adjust(s.id, s.y, kind, base, base)
    }

    private fun drag(x: Float, y: Float) {
        when (val s = state) {
            is State.Seek -> {
                s.targetMs = (s.startMs + ((x - s.x) / width * seekSpanMs(s.durationMs, config)).toLong()).coerceIn(0, s.durationMs)
                val cancelled = s.canCancel && inCancelCorner(x, y)
                if (cancelled && !s.cancelled) sink.tick(TouchTick.EDGE)
                s.cancelled = cancelled
                sink.seeking(s.startMs, s.targetMs, cancelled)
            }
            is State.Adjust -> {
                val wanted = (s.base - (y - s.y) / (height * TRAVEL)).coerceIn(0f, 1f)
                val value = sink.changeLevel(s.kind, wanted)
                if (value != s.value && (value <= 0f || value >= 1f)) sink.tick(TouchTick.EDGE)
                s.value = value
            }
            is State.Episode -> {
                val dy = y - s.y
                s.direction = if (dy < -8f) 1 else if (dy > 8f) -1 else 0
                val can = (s.direction == 1 && sink.canNext) || (s.direction == -1 && sink.canPrevious)
                val armed = can && abs(dy) >= maxOf(height * EPISODE, EPISODE_LEAST)
                if (armed && !s.armed) sink.tick(TouchTick.EDGE)
                s.armed = armed
                sink.episodeSwiping(s.direction, armed)
            }
            else -> Unit
        }
    }

    private fun pinch(s: State.Pinch) {
        val (firstX, firstY) = fingers.getValue(s.first)
        val (otherX, otherY) = fingers.getValue(s.other)
        val ratio = hypot(firstX - otherX, firstY - otherY) / s.distance
        sink.pinchChanged(ratio, (firstX + otherX) / 2, (firstY + otherY) / 2)
    }

    private fun finish(s: State, commit: Boolean) {
        when (s) {
            is State.Seek -> sink.seekEnded(if (commit && !s.cancelled) s.targetMs else null)
            is State.Adjust -> sink.levelEnded()
            is State.Episode -> sink.episodeEnded(if (commit && s.armed) s.direction else 0)
            is State.Fast -> sink.fast(false)
            is State.Pinch -> sink.pinchEnded(cancelled = !commit)
            else -> Unit
        }
    }

    private fun inCancelCorner(x: Float, y: Float): Boolean =
        y <= height * CORNER && (x <= width * CORNER || x >= width * (1f - CORNER))

    companion object {
        const val SLOP = 10f
        const val EDGE = 24f
        const val LONG_PRESS = 0.45
        const val DOUBLE_TAP = 0.28
        const val CONTINUE = 0.8
        private const val CORNER = 0.15f
        private const val TRAVEL = 0.75f
        private const val EPISODE = 0.14f
        private const val EPISODE_LEAST = 48f
    }
}

/** 从屏幕一边划到另一边走多少。 */
fun seekSpanMs(durationMs: Long, config: PlayerGestureConfig): Long {
    val base = if (durationMs <= 60_000L) durationMs.coerceAtLeast(1L) else (durationMs / 4).coerceIn(60_000L, 300_000L)
    return (base * config.swipeSeekSensitivity.spanMultiplier).toLong().coerceAtLeast(1L)
}
