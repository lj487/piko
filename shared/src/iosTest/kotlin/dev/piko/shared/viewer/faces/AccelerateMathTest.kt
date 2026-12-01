package dev.piko.shared.viewer.faces

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

class AccelerateMathTest {
    @Test
    fun theSystemMultipliesLikeThePlainWay() {
        val random = Random(3)
        for ((m, k, n) in listOf(Triple(1, 1, 1), Triple(3, 4, 5), Triple(16, 27, 400), Triple(64, 576, 196))) {
            val a = FloatArray(m * k + 3) { random.nextFloat() * 2 - 1 }
            val b = FloatArray(k * n + 7) { random.nextFloat() * 2 - 1 }
            val plain = FloatArray(m * n)
            val fast = FloatArray(m * n)
            PlainMath.multiply(a, b, plain, m, k, n)
            AccelerateMath.multiply(a, b, fast, m, k, n)
            assertTrue(plain.indices.all { abs(plain[it] - fast[it]) < 1e-3f }, "$m $k $n")
        }
    }
}
