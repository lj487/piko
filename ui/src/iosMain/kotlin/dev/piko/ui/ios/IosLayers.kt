package dev.piko.ui.ios

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile

/**
 * 弹出来的面板自己记着一份窗口大小，只在它那一层排版时才更新：横着放完视频退出来，记的可能还是横屏的，
 * 以后的面板都按横屏的中心摆，歪在一边，还盖着看不见的一大块。转完屏、回到界面时让那一层重新排一次。
 */
internal object IosLayers {
    val turns = MutableStateFlow(0)

    /** 自测时关掉，比较有没有用。 */
    @Volatile
    var on = true

    fun turned() = turns.update { it + 1 }
}

@Composable
internal fun KeepLayersInPlace() {
    val turn by IosLayers.turns.collectAsState()
    var settling by remember { mutableStateOf(false) }
    LaunchedEffect(turn) {
        if (turn == 0 || !IosLayers.on) return@LaunchedEffect
        settling = true
        delay(300)
        settling = false
    }
    if (!settling) return
    Popup(properties = PopupProperties(focusable = false)) {
        val layers = LocalUIViewController.current.view
        LaunchedEffect(turn) {
            layers.setNeedsLayout()
            layers.layoutIfNeeded()
        }
        Spacer(Modifier.size(0.dp))
    }
}
