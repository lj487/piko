package dev.piko.ui.ios

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.PlaybackRecoveryMarker
import dev.piko.shared.media.player.PlaybackRecoveryStore
import platform.Foundation.NSUserDefaults

private object IosPlaybackRecovery {
    val marker = PlaybackRecoveryMarker(object : PlaybackRecoveryStore {
        override fun read(key: String): String? = NSUserDefaults.standardUserDefaults.stringForKey(key)
        override fun write(key: String, value: String?) {
            val prefs = NSUserDefaults.standardUserDefaults
            if (value == null) prefs.removeObjectForKey(key) else prefs.setObject(value, forKey = key)
        }
    })
    var interrupted = marker.consumeInterruptedSession() != null
}

/** Avoid reopening a decoder without a user decision after an unclean foreground exit.
 * No alternate iOS backend is assumed to exist in upstream.
 */
@Composable
internal fun IosPlaybackRecoveryGate(onBack: () -> Unit, content: @Composable () -> Unit) {
    var allowed by remember { mutableStateOf(!IosPlaybackRecovery.interrupted) }
    if (!allowed) {
        AlertDialog(
            onDismissRequest = onBack,
            title = { Text(tr("上次播放异常结束", "Previous playback was interrupted", "前回の再生が中断されました", "이전 재생이 중단되었습니다", "上次播放異常結束")) },
            text = { Text(tr("可能是应用退出或系统终止。是否重新尝试播放？", "The app may have exited or been terminated. Try playback again?", "アプリが終了した可能性があります。再生を再試行しますか？", "앱이 종료되었을 수 있습니다. 다시 재생하시겠습니까?", "可能是應用程式退出或系統終止。是否重新嘗試播放？")) },
            confirmButton = {
                TextButton(onClick = { IosPlaybackRecovery.interrupted = false; allowed = true }) {
                    Text(tr("重试", "Retry", "再試行", "다시 시도", "重試"))
                }
            },
            dismissButton = {
                TextButton(onClick = onBack) { Text(tr("返回", "Back", "戻る", "돌아가기", "返回")) }
            },
        )
        return
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val marker = IosPlaybackRecovery.marker
        marker.setVisible(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        marker.begin(PlaybackRecoveryMarker.Backend.NATIVE)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> marker.setVisible(true)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> marker.setVisible(false)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            marker.end()
        }
    }
    content()
}
