package dev.piko.shared.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParkingLockTest {
    private val lock = ParkingLock()
    private var now = 1_000.0

    private fun feed(seconds: Int, speed: Double = 0.0, error: Double = 0.5, age: Double = 0.2, precise: Boolean = true) {
        repeat(seconds) {
            now += 1.0
            lock.update(now, precise, age, speed, error)
        }
    }

    @Test
    fun `nothing known is not parked`() {
        assertFalse(lock.isParked(now))
        assertNull(lock.secondsLeft(now))
    }

    @Test
    fun `it opens only after ten still seconds`() {
        feed(10)
        assertFalse(lock.isParked(now))
        assertEquals(2, lock.secondsLeft(now))
        feed(1)
        assertTrue(lock.isParked(now))
        assertEquals(0, lock.secondsLeft(now))
    }

    @Test
    fun `a short stop does not open it`() {
        feed(30, speed = 12.0)
        feed(9)
        assertFalse(lock.isParked(now))
        feed(5, speed = 8.0)
        feed(9)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `moving locks at once and the wait starts over`() {
        feed(20)
        assertTrue(lock.isParked(now))
        feed(1, speed = 2.1)
        assertFalse(lock.isParked(now))
        feed(10)
        assertFalse(lock.isParked(now))
        feed(1)
        assertTrue(lock.isParked(now))
    }

    @Test
    fun `creeping keeps an open lock open but restarts a closed one`() {
        feed(130)
        feed(3, speed = 1.5)
        assertTrue(lock.isParked(now))
        feed(1, speed = 5.0)
        feed(8)
        feed(1, speed = 1.5)
        feed(8)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `losing the position closes it`() {
        feed(130)
        assertTrue(lock.isParked(now + 8.0))
        assertFalse(lock.isParked(now + 8.1))
        now += 9.0
        feed(1)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `readings that cannot be trusted do not count`() {
        feed(130)
        feed(9, speed = -1.0)
        assertFalse(lock.isParked(now))
        lock.reset()
        feed(200, error = 2.6)
        assertFalse(lock.isParked(now))
        feed(200, error = -1.0)
        assertFalse(lock.isParked(now))
        feed(200, age = 5.5)
        assertFalse(lock.isParked(now))
        feed(200, age = -30.0)
        assertFalse(lock.isParked(now))
        feed(200, speed = Double.NaN)
        assertFalse(lock.isParked(now))
        feed(200, error = Double.NaN)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `approximate location closes it at once`() {
        feed(130)
        feed(1, precise = false)
        assertFalse(lock.isParked(now))
        feed(1)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `a clock that goes back starts over`() {
        feed(130)
        assertFalse(lock.isParked(now - 10.0))
        feed(1)
        assertFalse(lock.isParked(now))
    }
}
