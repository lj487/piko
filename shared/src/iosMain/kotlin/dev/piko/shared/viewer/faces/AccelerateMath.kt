@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.shared.viewer.faces

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Accelerate.vDSP_mmul

/** 用系统的矩阵乘。 */
object AccelerateMath : FaceMath {
    override fun multiply(a: FloatArray, b: FloatArray, c: FloatArray, m: Int, k: Int, n: Int) {
        if (m <= 0 || k <= 0 || n <= 0) return
        require(a.size >= m * k && b.size >= k * n && c.size >= m * n)
        a.usePinned { pa ->
            b.usePinned { pb ->
                c.usePinned { pc ->
                    vDSP_mmul(pa.addressOf(0), 1, pb.addressOf(0), 1, pc.addressOf(0), 1, m.toULong(), n.toULong(), k.toULong())
                }
            }
        }
    }
}
