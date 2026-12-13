package dev.piko.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class PullToCloseTest {
    private var closed = 0
    private val pull = PullToClose(distance = 80f, fling = 800f) { closed++ }

    /** 列表到顶以后手指又往下走了 [dy]，再以 [speed] 松手。 */
    private fun drag(dy: Float, speed: Float) = runBlocking {
        pull.onPostScroll(Offset.Zero, Offset(0f, dy), NestedScrollSource.UserInput)
        pull.onPreFling(Velocity(0f, speed))
    }

    @Test
    fun `pulling far enough or flinging down after a little closes`() {
        drag(60f, 0f)
        assertEquals(0, closed, "拉得不够、也没甩")
        drag(90f, 0f)
        assertEquals(1, closed)
        drag(20f, 1_000f)
        assertEquals(2, closed, "拉了一点又往下甩")
        drag(10f, 1_000f)
        assertEquals(2, closed, "只是碰了一下")
    }

    @Test
    fun `scrolling the list itself or pushing back does not close`() = runBlocking {
        // 列表自己滚掉的不算：没有剩下的
        pull.onPostScroll(Offset(0f, 200f), Offset.Zero, NestedScrollSource.UserInput)
        pull.onPreFling(Velocity.Zero)
        assertEquals(0, closed)
        // 拉下去又推回来
        pull.onPostScroll(Offset.Zero, Offset(0f, 100f), NestedScrollSource.UserInput)
        pull.onPreScroll(Offset(0f, -60f), NestedScrollSource.UserInput)
        pull.onPreFling(Velocity.Zero)
        assertEquals(0, closed)
        // 每次松手重新算
        pull.onPostScroll(Offset.Zero, Offset(0f, 50f), NestedScrollSource.UserInput)
        pull.onPreFling(Velocity.Zero)
        pull.onPostScroll(Offset.Zero, Offset(0f, 50f), NestedScrollSource.UserInput)
        pull.onPreFling(Velocity.Zero)
        assertEquals(0, closed)
    }
}
