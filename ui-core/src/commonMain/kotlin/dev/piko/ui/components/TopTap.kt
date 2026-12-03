package dev.piko.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest

/** 点屏幕最上面（iOS 的状态栏、各页标题栏的空白处），正在看的列表回到最上面。不放按钮。 */
object TopTap {
    private val taps = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val flow: SharedFlow<Unit> = taps.asSharedFlow()

    fun tap() {
        taps.tryEmit(Unit)
    }
}

// 滚到一半被手指打断只取消那一次，不是不再听
@Composable
fun ToTopOnTap(state: LazyGridState) = LaunchedEffect(state) { TopTap.flow.collectLatest { state.animateScrollToItem(0) } }

@Composable
fun ToTopOnTap(state: LazyListState) = LaunchedEffect(state) { TopTap.flow.collectLatest { state.animateScrollToItem(0) } }

@Composable
fun ToTopOnTap(state: ScrollState) = LaunchedEffect(state) { TopTap.flow.collectLatest { state.animateScrollTo(0) } }

/** 点这里回到最上面。标题栏上用；里面能点的照样能点。 */
fun Modifier.tapsToTop(): Modifier = pointerInput(Unit) { detectTapGestures { TopTap.tap() } }
