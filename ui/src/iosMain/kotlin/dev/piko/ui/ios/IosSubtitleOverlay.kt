@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.SubtitleCueTrack
import dev.piko.shared.media.player.SubtitleStylePrefs
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.addPeriodicTimeObserverForInterval
import platform.AVFoundation.currentTime
import platform.AVFoundation.rate
import platform.AVFoundation.removeTimeObserver
import platform.AVKit.AVPlayerViewController
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.UIKit.*
import platform.darwin.dispatch_get_main_queue
import kotlin.math.roundToLong
import kotlin.time.TimeSource

/**
 * 系统播放器上的外挂字幕：文字画在 `contentOverlayView`（画面之上、系统控件之下），按播放位置换句。
 *
 * 系统的字幕菜单只列内封字幕，所以另放一个「字幕」按钮，刚打开几秒与暂停时出现，用来换一条或关掉。
 * 只在主线程用；不用自动布局，每次刷新按画面位置重新摆，转屏和画面比例变化都跟得上。
 */
internal class IosSubtitleOverlay(
    private val controller: AVPlayerViewController,
    private val player: AVPlayer,
    stylePrefs: SubtitleStylePrefs,
    /** 开始画外挂字幕时叫一次，让系统别再画内封的。 */
    private val onExternalShown: () -> Unit,
) {
    private class Track(val title: String, val cues: SubtitleCueTrack)

    private val style = stylePrefs.sanitize()
    private val label = UILabel(frame = CGRectMake(0.0, 0.0, 0.0, 0.0))
    private val button = UIButton.buttonWithType(UIButtonTypeSystem)
    private val tracks = ArrayList<Track>()
    private var selected: Track? = null
    private var chosen = false
    private var shownText: String? = null
    private var buttonSince = TimeSource.Monotonic.markNow()
    private var timeObserver: Any? = null
    private var disposed = false

    val hasExternal: Boolean get() = selected != null

    /** 现在画着的那句。 */
    val currentText: String? get() = shownText

    init {
        label.numberOfLines = 0
        label.textAlignment = NSTextAlignmentCenter
        label.textColor = UIColor.whiteColor
        label.hidden = true
        label.userInteractionEnabled = false
        if (style.showBackground) {
            val rgb = style.backgroundColorRgb
            label.backgroundColor = UIColor(
                red = ((rgb shr 16) and 0xFF) / 255.0,
                green = ((rgb shr 8) and 0xFF) / 255.0,
                blue = (rgb and 0xFF) / 255.0,
                alpha = style.backgroundOpacity.coerceIn(10, 100) / 100.0,
            )
            label.layer.cornerRadius = 6.0
            label.layer.masksToBounds = true
        } else {
            label.layer.shadowColor = UIColor.blackColor.CGColor
            label.layer.shadowOpacity = 1f
            label.layer.shadowRadius = 2.0
            label.layer.shadowOffset = CGSizeMake(0.0, 0.0)
            label.layer.masksToBounds = false
        }
        button.setTitle(tr("字幕", "Subtitles", "字幕", "자막", "字幕"), forState = UIControlStateNormal)
        button.setTitleColor(UIColor.whiteColor, forState = UIControlStateNormal)
        button.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.45)
        button.layer.cornerRadius = 8.0
        button.showsMenuAsPrimaryAction = true
        button.hidden = true
        controller.contentOverlayView?.addSubview(label)
        controller.view.addSubview(button)
        timeObserver = player.addPeriodicTimeObserverForInterval(
            interval = CMTimeMakeWithSeconds(TICK_SECONDS, 600),
            queue = dispatch_get_main_queue(),
        ) { _ -> refresh() }
    }

    /** 加一条；还没有人选过时，第一条自动显示。 */
    fun add(title: String, cues: SubtitleCueTrack) {
        if (disposed) return
        val track = Track(title, cues)
        tracks += track
        buttonSince = TimeSource.Monotonic.markNow()
        if (!chosen && selected == null) select(track) else rebuildMenu()
        refresh()
    }

    fun refresh() {
        if (disposed) return
        val seconds = CMTimeGetSeconds(player.currentTime())
        val text = if (seconds.isFinite() && seconds >= 0.0) selected?.cues?.textAt((seconds * 1_000.0).roundToLong()) else null
        if (text != shownText) {
            shownText = text
            label.text = text
            label.hidden = text == null
        }
        if (text != null) placeLabel()
        placeButton()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        timeObserver?.let { player.removeTimeObserver(it) }
        timeObserver = null
        label.removeFromSuperview()
        button.removeFromSuperview()
        tracks.clear()
        selected = null
    }

    private fun select(track: Track?) {
        selected = track
        rebuildMenu()
        if (track != null) onExternalShown()
        refresh()
    }

    private fun rebuildMenu() {
        val items = ArrayList<UIMenuElement>()
        for (track in tracks) {
            items += menuItem(track.title, track === selected) {
                chosen = true
                select(track)
            }
        }
        items += menuItem(tr("关闭字幕", "Off", "オフ", "끄기", "關閉字幕"), selected == null) {
            chosen = true
            select(null)
        }
        button.menu = UIMenu.menuWithTitle("", children = items)
    }

    private fun menuItem(title: String, checked: Boolean, onSelect: () -> Unit): UIAction {
        return UIAction.actionWithTitle(if (checked) "✓ $title" else title, image = null, identifier = null) { _ -> onSelect() }
    }

    /** 画面区域；还不知道时用整个叠层。 */
    private fun videoFrame(): DoubleArray {
        val video = controller.videoBounds.useContents { doubleArrayOf(origin.x, origin.y, size.width, size.height) }
        if (video[2] > 1.0 && video[3] > 1.0) return video
        val overlay = controller.contentOverlayView ?: return doubleArrayOf(0.0, 0.0, 0.0, 0.0)
        return overlay.bounds.useContents { doubleArrayOf(0.0, 0.0, size.width, size.height) }
    }

    private fun placeLabel() {
        val (x, y, width, height) = videoFrame()
        if (width <= 1.0 || height <= 1.0) return
        val fontSize = (style.fontSize / 720.0 * height).coerceIn(MIN_FONT, MAX_FONT)
        label.font = UIFont.systemFontOfSize(fontSize, weight = UIFontWeightSemibold)
        val maxWidth = width * 0.92
        val fitted = label.sizeThatFits(CGSizeMake(maxWidth, height)).useContents { doubleArrayOf(this.width, this.height) }
        val padding = if (style.showBackground) 8.0 else 0.0
        val labelWidth = (fitted[0] + padding * 2).coerceAtMost(maxWidth)
        val labelHeight = fitted[1] + padding
        val margin = height * 0.04
        val travel = (height - labelHeight - margin * 2).coerceAtLeast(0.0)
        label.setFrame(
            CGRectMake(
                x + (width - labelWidth) / 2,
                y + margin + travel * (style.position.coerceIn(0, 100) / 100.0),
                labelWidth,
                labelHeight,
            ),
        )
    }

    private fun placeButton() {
        val paused = player.rate == 0f
        val recent = buttonSince.elapsedNow().inWholeMilliseconds < BUTTON_VISIBLE_MS
        val visible = tracks.isNotEmpty() && (paused || recent)
        if (button.hidden == visible) button.hidden = !visible
        if (!visible) return
        val (width, height) = controller.view.bounds.useContents { size.width to size.height }
        val inset = controller.view.safeAreaInsets.useContents { right }
        button.setFrame(CGRectMake(width - inset - BUTTON_WIDTH - 12.0, height * 0.5 - BUTTON_HEIGHT * 1.8, BUTTON_WIDTH, BUTTON_HEIGHT))
    }

    private companion object {
        const val TICK_SECONDS = 0.1
        const val MIN_FONT = 15.0
        const val MAX_FONT = 34.0
        const val BUTTON_WIDTH = 64.0
        const val BUTTON_HEIGHT = 36.0
        const val BUTTON_VISIBLE_MS = 6_000L
    }
}
