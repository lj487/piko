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

    private fun shake(seconds: Int, amount: Double = 0.003, allowed: Boolean = true) {
        repeat(seconds) {
            now += 1.0
            lock.shake(now, amount, allowed)
        }
    }

    /** 速度和晃动都有的普通情形。 */
    private fun drive(seconds: Int, speed: Double, amount: Double) {
        repeat(seconds) {
            now += 1.0
            lock.shake(now, amount, allowed = true)
            lock.update(now, precise = true, ageSeconds = 0.2, speed = speed, speedAccuracy = 0.5)
        }
    }

    @Test
    fun `nothing known is not parked`() {
        assertFalse(lock.isParked(now))
        assertNull(lock.secondsLeft(now))
    }

    @Test
    fun `it opens after five still seconds`() {
        feed(5)
        assertFalse(lock.isParked(now))
        assertEquals(2, lock.secondsLeft(now))
        feed(1)
        assertTrue(lock.isParked(now))
        assertEquals(0, lock.secondsLeft(now))
    }

    @Test
    fun `a short stop does not open it`() {
        feed(30, speed = 12.0)
        feed(4)
        assertFalse(lock.isParked(now))
        feed(5, speed = 8.0)
        feed(4)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `moving locks at once and the wait starts over`() {
        feed(20)
        assertTrue(lock.isParked(now))
        feed(1, speed = 2.1)
        assertFalse(lock.isParked(now))
        feed(5)
        assertFalse(lock.isParked(now))
        feed(1)
        assertTrue(lock.isParked(now))
    }

    @Test
    fun `creeping keeps an open lock open but restarts a closed one`() {
        feed(20)
        feed(3, speed = 1.5)
        assertTrue(lock.isParked(now))
        feed(1, speed = 5.0)
        feed(4)
        feed(1, speed = 1.5)
        feed(4)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `losing the position closes it when there is no motion sensor`() {
        feed(20)
        assertTrue(lock.isParked(now + 8.0))
        assertFalse(lock.isParked(now + 8.1))
        now += 9.0
        feed(1)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `readings that cannot be trusted do not count`() {
        feed(20)
        feed(9, speed = -1.0)
        assertFalse(lock.isParked(now))
        lock.reset()
        feed(200, error = 3.1)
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
        feed(20)
        feed(1, precise = false)
        assertFalse(lock.isParked(now))
        feed(1)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `a clock that goes back starts over`() {
        feed(20)
        now -= 100.0
        feed(1)
        assertFalse(lock.isParked(now))
    }

    // 读不到速度：看晃动

    @Test
    fun `without a speed it opens after thirty quiet seconds`() {
        shake(30)
        assertFalse(lock.isParked(now))
        assertEquals(2, lock.secondsLeft(now))
        shake(1)
        assertTrue(lock.isParked(now))
    }

    @Test
    fun `a road is never quiet enough`() {
        shake(600, amount = 0.015)
        assertFalse(lock.isParked(now))
        repeat(20) {
            shake(25)
            shake(1, amount = 0.009)
        }
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `starting to move in a garage locks at once`() {
        shake(40)
        assertTrue(lock.isParked(now))
        shake(1, amount = 0.021)
        assertFalse(lock.isParked(now))
        shake(30)
        assertFalse(lock.isParked(now))
        shake(1)
        assertTrue(lock.isParked(now))
    }

    @Test
    fun `a known speed beats a quiet phone`() {
        drive(120, speed = 25.0, amount = 0.001)
        assertFalse(lock.isParked(now))
        drive(1, speed = 2.1, amount = 0.001)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `driving into a tunnel stays locked`() {
        drive(60, speed = 25.0, amount = 0.03)
        shake(300, amount = 0.02)
        assertFalse(lock.isParked(now))
        drive(60, speed = 25.0, amount = 0.001)
        shake(29, amount = 0.001)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `parked outside and then losing the position stays open while nothing shakes`() {
        drive(20, speed = 0.0, amount = 0.004)
        assertTrue(lock.isParked(now))
        shake(60, amount = 0.015)
        assertTrue(lock.isParked(now))
        shake(1, amount = 0.03)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `losing both closes it`() {
        shake(40)
        assertTrue(lock.isParked(now + 3.0))
        assertFalse(lock.isParked(now + 3.1))
        now += 10.0
        shake(1)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `unreadable motion does not count`() {
        shake(100, amount = -1.0)
        assertFalse(lock.isParked(now))
        shake(100, amount = Double.NaN)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `it never opens without permission`() {
        shake(200, allowed = false)
        assertFalse(lock.isParked(now))
        shake(40)
        assertTrue(lock.isParked(now))
        shake(1, allowed = false)
        assertFalse(lock.isParked(now))
    }

    @Test
    fun `the speed coming back while parked does not close it`() {
        shake(40)
        assertTrue(lock.isParked(now))
        drive(1, speed = 0.0, amount = 0.003)
        assertTrue(lock.isParked(now))
        drive(1, speed = 3.0, amount = 0.003)
        assertFalse(lock.isParked(now))
    }
}
