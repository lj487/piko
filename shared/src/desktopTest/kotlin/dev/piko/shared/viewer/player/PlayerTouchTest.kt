package dev.piko.shared.viewer.player

import dev.piko.shared.media.player.PlayerGestureConfig
import dev.piko.shared.media.player.SwipeSeekSensitivity
import dev.piko.shared.media.player.VerticalSwipeAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 横屏 800×400，两小时的片子，放到一小时。 */
class PlayerTouchTest {
    private class Sink : PlayerTouchSink {
        val did = mutableListOf<String>()
        override var durationMs = 7_200_000L
        override var positionMs = 3_600_000L
        override var canFast = true
        override var canPrevious = false
        override var canNext = true
        var levels = mutableMapOf(TouchLevel.BRIGHTNESS to 0.5f, TouchLevel.VOLUME to 1f)
        override fun tapped() { did += "tap" }
        override fun doubleTapped(zone: TapZone) { did += "double $zone" }
        override fun seeking(startMs: Long, targetMs: Long, cancelled: Boolean) { did += "seeking ${(targetMs - startMs) / 1000} $cancelled" }
        override fun seekEnded(targetMs: Long?) { did += "seek $targetMs" }
        override fun level(kind: TouchLevel) = levels.getValue(kind)
        override fun changeLevel(kind: TouchLevel, value: Float): Float {
            levels[kind] = value
            return value
        }
        override fun levelEnded() { did += "level" }
        override fun fast(on: Boolean) { did += "fast $on" }
        override fun pinchStarted(x: Float, y: Float) { did += "pinch $x $y" }
        override fun pinchChanged(scale: Float, x: Float, y: Float) { did += "scale $scale $x $y" }
        override fun pinchEnded(cancelled: Boolean) { did += "pinch ended $cancelled" }
        override fun episodeSwiping(direction: Int, armed: Boolean) { did += "episode? $direction $armed" }
        override fun episodeEnded(direction: Int) { did += "episode $direction" }
        override fun tick(kind: TouchTick) = Unit
    }

    private val sink = Sink()
    private val touch = PlayerTouch(sink).apply { resize(800f, 400f) }
    private var now = 10.0

    private fun wait(seconds: Double) {
        now += seconds
        touch.tick(now)
    }

    private fun tap(x: Float, y: Float = 200f, id: Int = 1) {
        touch.down(id, x, y, now)
        now += 0.05
        touch.up(id, x, y, now)
    }

    private fun drag(x: Float, y: Float, toX: Float, toY: Float) {
        touch.down(1, x, y, now)
        for (step in 1..10) {
            now += 0.016
            touch.move(1, x + (toX - x) * step / 10, y + (toY - y) * step / 10, now)
        }
    }

    private fun lift(x: Float, y: Float) = touch.up(1, x, y, now)

    @Test
    fun `one tap waits for a second one before it counts`() {
        tap(400f)
        assertEquals(emptyList(), sink.did)
        assertTrue(touch.deadline > now)
        wait(0.3)
        assertEquals(listOf("tap"), sink.did)
        assertEquals(-1.0, touch.deadline)
    }

    @Test
    fun `two taps go back, pause or forward by where they land`() {
        for (x in listOf(50f, 400f, 780f)) {
            tap(x)
            wait(0.1)
            tap(x)
            wait(2.0)
        }
        assertEquals(listOf("double REWIND", "double PLAY", "double FORWARD"), sink.did)
    }

    @Test
    fun `after a double tap each further tap on a side adds one more`() {
        tap(780f)
        wait(0.1)
        tap(780f)
        wait(0.4)
        tap(780f)
        wait(0.4)
        tap(50f)
        wait(1.0)
        tap(780f)
        wait(0.5)
        assertEquals(listOf("double FORWARD", "double FORWARD", "double REWIND", "tap"), sink.did)
    }

    @Test
    fun `the sides only count when double tap seeking is on`() {
        touch.config = PlayerGestureConfig(doubleTapSeekEnabled = false)
        tap(50f)
        wait(0.1)
        tap(50f)
        assertEquals(listOf("double PLAY"), sink.did)
    }

    @Test
    fun `holding plays fast until the finger leaves`() {
        touch.down(1, 400f, 200f, now)
        wait(0.3)
        assertEquals(emptyList(), sink.did)
        wait(0.2)
        touch.move(1, 500f, 300f, now)
        touch.up(1, 500f, 300f, now)
        wait(1.0)
        assertEquals(listOf("fast true", "fast false"), sink.did)
    }

    @Test
    fun `holding does nothing when paused or switched off`() {
        sink.canFast = false
        touch.down(1, 400f, 200f, now)
        wait(1.0)
        touch.up(1, 400f, 200f, now)
        wait(1.0)
        sink.canFast = true
        touch.config = PlayerGestureConfig(longPressSpeedEnabled = false)
        touch.down(1, 400f, 200f, now)
        wait(1.0)
        assertTrue(sink.did.none { "fast" in it })
    }

    @Test
    fun `a sideways drag seeks by at most five minutes a screen`() {
        drag(200f, 200f, 600f, 210f)
        lift(600f, 210f)
        assertEquals("seeking 150 false", sink.did[sink.did.lastIndex - 1])
        assertEquals("seek ${3_600_000 + 150_000}", sink.did.last())
        assertEquals(300_000, seekSpanMs(7_200_000, PlayerGestureConfig()))
        assertEquals(60_000, seekSpanMs(100_000, PlayerGestureConfig()))
        assertEquals(40_000, seekSpanMs(40_000, PlayerGestureConfig()))
        assertEquals(480_000, seekSpanMs(7_200_000, PlayerGestureConfig(swipeSeekSensitivity = SwipeSeekSensitivity.High)))
    }

    @Test
    fun `seeking stops at both ends`() {
        sink.positionMs = 7_190_000
        drag(100f, 200f, 700f, 200f)
        lift(700f, 200f)
        assertEquals("seek 7200000", sink.did.last())
    }

    @Test
    fun `dragging into a top corner cancels and out of it goes on`() {
        drag(400f, 200f, 780f, 40f)
        assertTrue(sink.did.last().endsWith("true"))
        touch.move(1, 600f, 200f, now)
        assertTrue(sink.did.last().endsWith("false"))
        touch.move(1, 780f, 40f, now)
        lift(780f, 40f)
        assertEquals("seek null", sink.did.last())
    }

    @Test
    fun `a drag that starts in the corner is not cancelled by it`() {
        drag(700f, 50f, 760f, 45f)
        lift(760f, 45f)
        assertTrue(sink.did.last().startsWith("seek 36"))
    }

    @Test
    fun `nothing seeks before the length is known or when switched off`() {
        sink.durationMs = 0
        drag(200f, 200f, 600f, 200f)
        lift(600f, 200f)
        sink.durationMs = 7_200_000
        touch.config = PlayerGestureConfig(swipeSeekEnabled = false)
        drag(200f, 200f, 600f, 200f)
        lift(600f, 200f)
        wait(1.0)
        assertEquals(emptyList(), sink.did)
    }

    @Test
    fun `the left side is brightness and the right side is volume`() {
        drag(100f, 200f, 100f, 110f)
        lift(100f, 110f)
        assertEquals(0.8f, sink.levels[TouchLevel.BRIGHTNESS]!!, 0.001f)
        drag(700f, 100f, 700f, 250f)
        lift(700f, 250f)
        assertEquals(0.5f, sink.levels[TouchLevel.VOLUME]!!, 0.001f)
        assertEquals(listOf("level", "level"), sink.did)
    }

    @Test
    fun `the middle and switched off levels do nothing`() {
        drag(400f, 200f, 400f, 100f)
        lift(400f, 100f)
        touch.config = PlayerGestureConfig(swipeBrightnessVolumeEnabled = false)
        drag(100f, 200f, 100f, 100f)
        lift(100f, 100f)
        wait(1.0)
        assertEquals(emptyList(), sink.did)
    }

    @Test
    fun `swiping to another video needs to go far enough and there has to be one`() {
        touch.config = PlayerGestureConfig(rightVerticalSwipe = VerticalSwipeAction.Episode)
        drag(700f, 300f, 700f, 270f)
        lift(700f, 270f)
        drag(700f, 300f, 700f, 200f)
        lift(700f, 200f)
        drag(700f, 100f, 700f, 300f)
        lift(700f, 300f)
        assertEquals(listOf("episode 0", "episode 1", "episode 0"), sink.did.filter { !it.startsWith("episode?") })
    }

    @Test
    fun `a drag from the edge belongs to the system but a tap there is still a tap`() {
        drag(5f, 200f, 400f, 200f)
        lift(400f, 200f)
        drag(400f, 395f, 400f, 100f)
        lift(400f, 100f)
        assertEquals(emptyList(), sink.did)
        tap(400f, 398f)
        wait(0.5)
        assertEquals(listOf("tap"), sink.did)
    }

    @Test
    fun `pinching reports continuous scale and focus until one finger lifts`() {
        touch.down(1, 350f, 200f, now)
        touch.down(2, 450f, 200f, now)
        touch.move(2, 459f, 200f, now)
        touch.move(2, 520f, 200f, now)
        touch.move(2, 420f, 200f, now)
        touch.up(1, 350f, 200f, now)
        touch.move(2, 700f, 200f, now)
        touch.up(2, 700f, 200f, now)
        wait(1.0)
        assertEquals(listOf(
            "pinch 400.0 200.0", "scale 1.09 404.5 200.0", "scale 1.7 435.0 200.0",
            "scale 0.7 385.0 200.0", "pinch ended false",
        ), sink.did)
        tap(400f)
        wait(1.0)
        assertEquals("tap", sink.did.last())
    }

    @Test
    fun `an interruption cancels a pinch without triggering a tap or completing it`() {
        touch.down(1, 350f, 200f, now)
        touch.down(2, 450f, 200f, now)
        touch.move(2, 550f, 200f, now)
        touch.cancel()
        touch.up(1, 350f, 200f, now)
        touch.up(2, 550f, 200f, now)
        wait(1.0)
        assertEquals(listOf("pinch 400.0 200.0", "scale 2.0 450.0 200.0", "pinch ended true"), sink.did)
    }

    @Test
    fun `an extra finger during a drag changes nothing`() {
        drag(200f, 200f, 400f, 200f)
        touch.down(2, 600f, 100f, now)
        touch.move(2, 700f, 300f, now)
        touch.up(2, 700f, 300f, now)
        touch.move(1, 600f, 200f, now)
        lift(600f, 200f)
        assertEquals("seek ${3_600_000 + 150_000}", sink.did.last())
        assertEquals(1, sink.did.count { it.startsWith("seek ") })
    }

    @Test
    fun `locked only knows taps, at once`() {
        touch.locked = true
        tap(50f)
        tap(50f)
        drag(200f, 200f, 600f, 200f)
        lift(600f, 200f)
        touch.down(1, 400f, 200f, now)
        wait(1.0)
        touch.up(1, 400f, 200f, now)
        assertEquals(listOf("tap", "tap", "tap"), sink.did)
    }

    @Test
    fun `a break ends whatever was going on without doing it`() {
        drag(200f, 200f, 600f, 200f)
        touch.cancel()
        assertEquals("seek null", sink.did.last())
        touch.down(1, 400f, 200f, now)
        wait(0.5)
        touch.cancel()
        assertEquals("fast false", sink.did.last())
        val before = sink.did.size
        tap(400f)
        touch.cancel()
        wait(1.0)
        assertEquals(before, sink.did.size)
        touch.up(1, 400f, 200f, now)
        assertEquals(before, sink.did.size)
    }

    @Test
    fun `turning the phone drops the drag in hand`() {
        drag(200f, 200f, 600f, 200f)
        touch.resize(400f, 800f)
        assertEquals("seek null", sink.did.last())
        touch.move(1, 100f, 100f, now)
        lift(100f, 100f)
        assertEquals("seek null", sink.did.last())
    }

    @Test
    fun `no mix of touches leaves it stuck`() {
        val random = kotlin.random.Random(7)
        repeat(20_000) {
            now += random.nextDouble() * 0.3
            val id = random.nextInt(3)
            val x = random.nextFloat() * 800
            val y = random.nextFloat() * 400
            when (random.nextInt(8)) {
                0, 1 -> touch.down(id, x, y, now)
                2, 3, 4 -> touch.move(id, x, y, now)
                5, 6 -> touch.up(id, x, y, now)
                else -> if (random.nextInt(20) == 0) touch.locked = !touch.locked else touch.tick(now)
            }
        }
        touch.locked = false
        for (id in 0..2) touch.up(id, 1f, 1f, now)
        wait(5.0)
        sink.did.clear()
        // 随机里开过的快放、划进度都收了尾，之后的单击照常
        tap(400f)
        wait(1.0)
        assertEquals(listOf("tap"), sink.did)
    }

    @Test
    fun `fast and slow always come in pairs`() {
        val random = kotlin.random.Random(3)
        repeat(5_000) {
            now += random.nextDouble() * 0.6
            val id = random.nextInt(2)
            when (random.nextInt(5)) {
                0 -> touch.down(id, 400f, 200f, now)
                1 -> touch.move(id, 400f + random.nextInt(30), 200f, now)
                2, 3 -> touch.up(id, 400f, 200f, now)
                else -> if (random.nextInt(10) == 0) touch.cancel()
            }
        }
        touch.cancel()
        val fast = sink.did.filter { it.startsWith("fast") }
        assertTrue(fast.size > 10)
        assertEquals(List(fast.size) { if (it % 2 == 0) "fast true" else "fast false" }, fast)
        assertEquals(sink.did.count { it.startsWith("seek ") } > 0, sink.did.any { it.startsWith("seeking") })
    }
}
