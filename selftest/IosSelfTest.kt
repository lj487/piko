@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.ui.ios

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import dev.piko.shared.viewer.ViewerMode
import dev.piko.ui.VideoPlayerHost
import dev.piko.ui.VideoPlayerRequest
import io.github.nihildigit.pikpak.FileStat
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.AVFoundation.*
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.NSBundle
import platform.Foundation.NSURL
import platform.Foundation.base64EncodedStringWithOptions
import platform.QuartzCore.CACurrentMediaTime
import platform.UIKit.*
import kotlin.math.abs

/**
 * 模拟器自测。只在 `scripts/viewer/selftest_branch.py` 做出来的分支上编译，不进发布的包。
 *
 * 流程里模拟器只看十几秒，加上收日志一共一分钟左右：要紧的排前面，合起来不超过 45 秒。
 * 结果打在标准输出里：`SELFTEST …` 是文字，`SHOT …` 是截图，用 `scripts/viewer/selftest_read.py` 看。
 */
internal object IosSelfTest {
    private var last: IosPlayerScreen? = null
    private var host: IosPlayerHost? = null
    private var player: AVPlayer? = null
    var sheet by mutableStateOf(false)
    var sheetAt = ""
    var sheetOff = false
    var container = ""
    var layers: UIViewController? = null

    private class Spy(private val real: IosPlayerScreen) : IosPlayerScreen by real {
        override fun attach(player: AVPlayer, host: IosPlayerHost) {
            IosSelfTest.player = player
            IosSelfTest.host = host
            real.attach(player, host)
        }
    }

    fun start(videoPlayer: VideoPlayerHost, scope: CoroutineScope) {
        val path = NSBundle.mainBundle.pathForResource("selftest", ofType = "mp4") ?: return
        val detached = videoPlayer as? VideoPlayerHost.Detached ?: return
        scope.launch {
            delay(1_200)
            val real = IosPlayerBridge.current() ?: return@launch say("no maker")
            IosPlayerBridge.register(object : IosPlayerMaker {
                override fun make(): IosPlayerScreen = Spy(real.make()).also { last = it }
            })
            ViewerMode.data?.settings?.change { it.copy(ownPlayer = true) }
            try {
                run(detached, path)
            } catch (e: Throwable) {
                say("FAILED ${e::class.simpleName} ${e.message}")
            }
            say("DONE")
        }
    }

    private fun say(text: String) = println("SELFTEST $text")

    private suspend fun run(video: VideoPlayerHost.Detached, path: String) {
        val probes = direct()
        for (on in listOf(false, true)) {
            IosLayers.on = on
            closing(video, path, "after-player-$on")
            turning("turn-$on")
        }
        background()
        for ((name, probe, item) in probes) say("direct $name status=${item.status} why=${if (item.status == AVPlayerItemStatusFailed) item.whyFailed() else "-"} at=${CMTimeGetSeconds(probe.currentTime())}")
        screens(video, path)
    }

    // ---- 直连：没有扩展名、类型是 octet-stream 的地址，说不说是 mp4 的差别 ----

    private fun direct(): List<Triple<String, AVPlayer, AVPlayerItem>> {
        val remote = NSURL.URLWithString("https://raw.githubusercontent.com/lj487/piko/viewer-selftest/selftest/video") ?: return emptyList()
        say("key=${IosAssetBridge.mimeKey}")
        return listOf("plain" to AVURLAsset.URLAssetWithURL(remote, options = null), "named" to directAsset(remote, "a.mp4")).map { (name, asset) ->
            val item = AVPlayerItem.playerItemWithAsset(asset)
            Triple(name, AVPlayer.playerWithPlayerItem(item), item)
        }
    }

    // ---- 面板摆没摆歪 ----

    private suspend fun turn(mode: Int, wait: Long) {
        IosHostBridge.setOrientationMode(mode)
        delay(wait)
    }

    /** 横着放完退出来：界面自己转回竖的，再开面板。 */
    private suspend fun closing(video: VideoPlayerHost.Detached, path: String, name: String) {
        turn(0, 300)
        video.open(VideoPlayerRequest("", "selftest.mp4", localPath = path))
        delay(900)
        press("转成横屏")
        delay(1_100)
        press("关闭")
        delay(1_600)
        say("closed window=${UIApplication.sharedApplication.keyWindow?.bounds?.useContents { "${size.width.toInt()}x${size.height.toInt()}" }}")
        look(name)
    }

    /** 开着面板转一圈。 */
    private suspend fun turning(name: String) {
        sheet = true
        delay(800)
        turn(1, 1_100)
        report("$name-landscape")
        turn(0, 1_400)
        say("unlocked window=${UIApplication.sharedApplication.keyWindow?.bounds?.useContents { "${size.width.toInt()}x${size.height.toInt()}" }}")
        report("$name-back")
        sheet = false
        delay(400)
    }

    private suspend fun look(name: String) {
        sheetAt = ""
        sheet = true
        delay(900)
        report(name)
        sheet = false
        delay(400)
    }

    private fun report(name: String) {
        var chain = ""
        var view: UIView? = layers?.view
        while (view != null) {
            chain += view.frame.useContents { "[${origin.x.toInt()},${origin.y.toInt()} ${size.width.toInt()}x${size.height.toInt()}]" }
            view = view.superview
        }
        say("SHEET $name ${if (sheetAt.isEmpty()) "NOT SHOWN" else if (sheetOff) "WRONG" else "ok"} at=$sheetAt container=$container chain=$chain")
    }

    // ---- 后台 ----

    private suspend fun background() {
        var answer: Boolean? = null
        IosBackgroundBridge.refresh(object : IosPlayerReply {
            override fun done(ok: Boolean) {
                answer = ok
            }
        })
        delay(1_500)
        IosBackgroundBridge.stop()
        delay(200)
        say("background refresh=$answer busy=${dev.piko.shared.viewer.ViewerBusy.working.value} playing=${IosPlaying.on}")
    }

    // ---- 播放界面的样子 ----

    private suspend fun screens(video: VideoPlayerHost.Detached, path: String) {
        val list = (1..3).map { FileStat(id = "v$it", name = "A rather long file name to see how it is cut $it.mp4") }
        video.open(VideoPlayerRequest("v2", list[1].name, localPath = path, playlist = list))
        delay(1_300)
        say("open video=${last?.videoWidth}x${last?.videoHeight} picture=${last?.pictureReady} quality=${host?.qualityName} next=${host?.hasNext}")
        shot("1-portrait")
        press("倍速")
        delay(400)
        shot("2-speed")
        tap(200.0, 100.0)
        delay(400)
        press("转成横屏")
        delay(1_300)
        shot("3-landscape")
        press("转成竖屏")
        delay(1_100)
        last?.unplayable("8192×4096 手机解不了，网盘也没有转码")
        delay(400)
        shot("4-stuck")
        last?.detach("A rather long file name to see how it is cut 3.mp4")
        last?.loading("2.4 MB/s")
        delay(400)
        shot("5-loading")
    }

    private fun tap(x: Double, y: Double) {
        val now = CACurrentMediaTime()
        host?.touchDown(1, x, y, now)
        host?.touchUp(1, x, y, now + 0.02)
        // 单击要等第二下
        host?.touchTick(now + 0.02)
        platform.darwin.dispatch_after(platform.darwin.dispatch_time(platform.darwin.DISPATCH_TIME_NOW, 350_000_000L), platform.darwin.dispatch_get_main_queue()) {
            host?.touchTick(CACurrentMediaTime())
        }
    }

    private fun press(label: String) {
        val found = last?.controller?.view?.let { find(it, label) }
        if (found == null) say("no button $label") else found.sendActionsForControlEvents(UIControlEventTouchUpInside)
    }

    private fun find(view: UIView, label: String): UIButton? {
        if (view is UIButton && view.accessibilityLabel == label) return view
        for (child in view.subviews) find(child as? UIView ?: continue, label)?.let { return it }
        return null
    }

    private fun shot(name: String) {
        val view = IosHostBridge.topViewController()?.view ?: return
        val size = view.bounds.useContents { platform.CoreGraphics.CGSizeMake(size.width, size.height) }
        UIGraphicsBeginImageContextWithOptions(size, true, 1.0)
        view.drawViewHierarchyInRect(view.bounds, afterScreenUpdates = true)
        val image = UIGraphicsGetImageFromCurrentImageContext()
        UIGraphicsEndImageContext()
        val text = image?.let { UIImageJPEGRepresentation(it, 0.5) }?.base64EncodedStringWithOptions(0u)
        text?.chunked(900)?.forEachIndexed { i, part -> println("SHOT $name $i $part") }
        println("SHOTEND $name")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelfTestSheet() {
    if (!IosSelfTest.sheet) return
    ModalBottomSheet(onDismissRequest = {}, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val size = LocalWindowInfo.current.containerSize
        val controller = LocalUIViewController.current
        SideEffect {
            IosSelfTest.container = "${size.width}x${size.height}"
            IosSelfTest.layers = controller
        }
        Box(
            Modifier.fillMaxWidth().height(200.dp).background(Color.Red).onGloballyPositioned {
                val at = it.positionInWindow()
                val window = controller.view.window?.bounds?.useContents { this.size.width to this.size.height } ?: (0.0 to 0.0)
                val scale = UIScreen.mainScreen.scale
                val width = window.first * scale
                val height = window.second * scale
                val right = at.x + it.size.width
                val bottom = at.y + it.size.height
                IosSelfTest.sheetAt = "${at.x.toInt()},${at.y.toInt()} ${it.size.width}x${it.size.height} of ${width.toInt()}x${height.toInt()}"
                IosSelfTest.sheetOff = abs((at.x + right) / 2 - width / 2) > 4 || bottom > height + 4 || bottom < height * 0.8
            },
        )
    }
}
