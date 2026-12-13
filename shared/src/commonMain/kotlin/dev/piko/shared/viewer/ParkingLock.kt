package dev.piko.shared.viewer

/**
 * 车屏小画面的停车锁：只有确认车停住了才放画面，拿不准一律不放。没有关掉它的开关。
 *
 * - 一有速度就锁，连续停满 [STILL_SECONDS] 秒就开；
 * - 速度读不出时（地下车库）看手机的晃动：连续 [QUIET_SECONDS] 秒几乎不晃才算停住；已经停住的，一晃就锁；
 * - 没允许精确定位、速度和晃动都读不到，不算停住。
 */
class ParkingLock {
    private var stillSince: Double? = null
    private var lastGood: Double? = null
    private var unlocked = false

    private var allowed = false
    private var lastShake: Double? = null
    private var quietSince: Double? = null

    /**
     * 收到一次定位。[now] 是单调时钟的秒数；[ageSeconds] 是这次定位距现在多久；
     * [speed]、[speedAccuracy] 单位米每秒，读不出时系统给负数。
     */
    fun update(now: Double, precise: Boolean, ageSeconds: Double, speed: Double, speedAccuracy: Double) {
        if (!precise) {
            reset()
            return
        }
        allowed = true
        val fresh = ageSeconds >= -1.0 && ageSeconds <= MAX_AGE_SECONDS
        if (!fresh || !(speed >= 0.0) || !(speedAccuracy >= 0.0) || speedAccuracy > MAX_SPEED_ERROR) return
        val last = lastGood
        if (last != null && now < last) reset()
        // 断过的重新数；晃动没断、一直停着的不用
        if (last == null || now - last > GAP_SECONDS) {
            stillSince = null
            if (!parkedByShake(now)) unlocked = false
        }
        allowed = true
        lastGood = now
        // 还在走的时候再稳也不算，速度一断就从头数
        if (speed > STILL_SPEED) quietSince = null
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

    /** 大约每秒一次：这一秒手机晃得多厉害（重力加速度的倍数），读不到给负数；[allowed] 是允许了精确定位没有。 */
    fun shake(now: Double, amount: Double, allowed: Boolean) {
        if (!allowed) {
            reset()
            return
        }
        this.allowed = true
        if (!(amount >= 0.0)) return
        val last = lastShake
        if (last == null || now - last > SHAKE_GAP_SECONDS || now < last) {
            quietSince = null
            if (!speedKnown(now)) unlocked = false
        }
        lastShake = now
        if (amount > QUIET_SHAKE) quietSince = null else if (quietSince == null) quietSince = now
        if (!speedKnown(now)) {
            if (amount > MOVING_SHAKE) unlocked = false
            quietSince?.let { if (now - it >= QUIET_SECONDS) unlocked = true }
        }
    }

    private fun speedKnown(now: Double): Boolean = lastGood?.let { now >= it && now - it <= GAP_SECONDS } == true

    private fun parkedByShake(now: Double): Boolean =
        unlocked && lastShake?.let { now >= it && now - it <= SHAKE_GAP_SECONDS } == true

    fun isParked(now: Double): Boolean {
        if (!allowed || !unlocked) return false
        if (speedKnown(now) || parkedByShake(now)) return true
        unlocked = false
        stillSince = null
        return false
    }

    /** 还要停多少秒才开；正在走、定位不行时为 null，已经开了为 0。 */
    fun secondsLeft(now: Double): Int? {
        if (isParked(now)) return 0
        if (!allowed) return null
        val (since, wait) = if (speedKnown(now)) stillSince to STILL_SECONDS else quietSince to QUIET_SECONDS
        if (since == null || now < since) return null
        return (wait - (now - since)).coerceAtLeast(0.0).toInt() + 1
    }

    fun reset() {
        stillSince = null
        lastGood = null
        unlocked = false
        allowed = false
        lastShake = null
        quietSince = null
    }

    companion object {
        const val STILL_SECONDS = 5.0
        const val GAP_SECONDS = 8.0
        const val MAX_AGE_SECONDS = 5.0
        const val QUIET_SECONDS = 30.0
        const val SHAKE_GAP_SECONDS = 3.0

        /** 按一般数据估的，没有在车上量过：停着熄火时手机自己的噪声约 0.002 到 0.004，平路上开着一般在 0.02 以上 */
        const val QUIET_SHAKE = 0.008
        const val MOVING_SHAKE = 0.02

        /** 7.2 公里每小时 */
        const val MOVING_SPEED = 2.0

        /** 3.6 公里每小时 */
        const val STILL_SPEED = 1.0

        /** 10.8 公里每小时 */
        const val MAX_SPEED_ERROR = 3.0
    }
}
