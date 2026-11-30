package dev.piko.shared.viewer

/**
 * 车屏小画面的停车锁：只有确认车停住了才放画面，拿不准一律不放。没有关掉它的开关。
 *
 * - 一有速度就锁，连续停满 [STILL_SECONDS] 秒才开；
 * - 没有精确定位、定位不新、速度读不出或误差大，都不算停住；中断超过 [GAP_SECONDS] 秒就重新数。
 */
class ParkingLock {
    private var stillSince: Double? = null
    private var lastGood: Double? = null
    private var unlocked = false

    /**
     * 收到一次定位。[now] 是单调时钟的秒数；[ageSeconds] 是这次定位距现在多久；
     * [speed]、[speedAccuracy] 单位米每秒，读不出时系统给负数。
     */
    fun update(now: Double, precise: Boolean, ageSeconds: Double, speed: Double, speedAccuracy: Double) {
        if (!precise) {
            reset()
            return
        }
        val fresh = ageSeconds >= -1.0 && ageSeconds <= MAX_AGE_SECONDS
        if (!fresh || !(speed >= 0.0) || !(speedAccuracy >= 0.0) || speedAccuracy > MAX_SPEED_ERROR) return
        val last = lastGood
        if (last == null || now - last > GAP_SECONDS || now < last) reset()
        lastGood = now
        when {
            speed > MOVING_SPEED -> {
                unlocked = false
                stillSince = null
            }
            speed <= STILL_SPEED -> {
                val since = stillSince ?: now.also { stillSince = it }
                if (now - since >= STILL_SECONDS) unlocked = true
            }
            // 慢慢挪：还没开的重新数，已经开的不动
            !unlocked -> stillSince = null
        }
    }

    fun isParked(now: Double): Boolean {
        val last = lastGood ?: return false
        if (now - last > GAP_SECONDS || now < last) {
            reset()
            return false
        }
        return unlocked
    }

    /** 还要停多少秒才开；正在走、定位不行时为 null，已经开了为 0。 */
    fun secondsLeft(now: Double): Int? {
        if (isParked(now)) return 0
        val since = stillSince ?: return null
        return (STILL_SECONDS - (now - since)).coerceAtLeast(0.0).toInt() + 1
    }

    fun reset() {
        stillSince = null
        lastGood = null
        unlocked = false
    }

    companion object {
        const val STILL_SECONDS = 10.0
        const val GAP_SECONDS = 8.0
        const val MAX_AGE_SECONDS = 5.0

        /** 7.2 公里每小时 */
        const val MOVING_SPEED = 2.0

        /** 3.6 公里每小时 */
        const val STILL_SPEED = 1.0

        /** 9 公里每小时 */
        const val MAX_SPEED_ERROR = 2.5
    }
}
