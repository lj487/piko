package dev.piko.ui.ios

import dev.piko.shared.viewer.player.PlayerMarks
import platform.AVFoundation.AVPlayer
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import kotlin.concurrent.Volatile

/** 小窗要收回来时，界面摆好了没有。 */
interface IosPlayerReply {
    fun done(ok: Boolean)
}

interface IosCompatibilityAction {
    fun choose()
}

class IosDlnaSource(val url: String, val mime: String)

interface IosDlnaReply {
    fun done(sources: List<IosDlnaSource>)
}

/** 播放会话给 `PlayerScreen.swift` 用的那一面。只在主线程调用；[detach] 以后的会话什么都不做。 */
interface IosPlayerHost {
    val name: String
    val hasNext: Boolean
    val hasPrevious: Boolean

    val unifiedControls: Boolean

    /** 双击、按钮一下跳多少秒。 */
    val skipSeconds: Int

    /** 长按时放多快。 */
    val fastRate: Float

    /** 这时拖进度可不可以取预览图。 */
    val previewAllowed: Boolean
    fun playNext()
    fun playPrevious()

    val castFileId: String?
    val queueCount: Int

    /** 现在放的是第几个；不在列表里为 -1。 */
    val queueIndex: Int
    fun queueName(index: Int): String
    fun queuePicture(index: Int): String?
    fun playAt(index: Int)
    fun dlnaSources(index: Int, reply: IosDlnaReply)

    val onlineSubtitles: IosOnlineSubtitles?
    val subtitleCount: Int

    /** 画着的是第几条外挂字幕；没有为 -1。 */
    val subtitleIndex: Int
    fun subtitleName(index: Int): String

    /** -1 是不画外挂字幕。 */
    fun chooseSubtitle(index: Int)
    val subtitleSize: Int
    val subtitlePosition: Int

    /** 底色的不透明度；没有底色为 0。 */
    val subtitleShade: Int

    /** 按钮上写的：正在放哪一档。 */
    val qualityName: String

    /** 去网盘问这个视频有哪几档，问过了叫 [reply]。 */
    fun loadQualities(reply: IosPlayerReply)

    /** 0 是原画，后面是网盘转好的，大的在前。 */
    val qualityCount: Int
    val qualityIndex: Int
    fun qualityTitle(index: Int): String
    fun chooseQuality(index: Int)

    /** 默认清晰度可以选的。 */
    val usualQualityCount: Int
    val usualQualityIndex: Int
    fun usualQualityTitle(index: Int): String
    fun chooseUsualQuality(index: Int)

    /** 正数是字幕晚出来。 */
    val subtitleDelayMs: Int
    fun changeSubtitles(size: Int, position: Int, shade: Int, delayMs: Int)
    fun resetSubtitles()

    /** 手势的开关，顺序见 [gestureName]。 */
    val gestureCount: Int
    fun gestureName(index: Int): String
    fun gestureOn(index: Int): Boolean
    fun changeGesture(index: Int, on: Boolean)

    /** 0 跟着手机，1 横，2 竖。 */
    fun orient(mode: Int)
    fun pipStarting()
    fun pipFailed()
    fun pipStopped()
    fun pipRestore(reply: IosPlayerReply)

    /** 给异常退出的记录用：做到哪一步了。 */
    fun step(word: String)

    /** 这个片子在这里放不了，换系统播放器。 */
    fun useSystemPlayer()

    val canUseCompatibility: Boolean
    fun useCompatibilityPlayer()
    fun useNativePlayback()

    /** 手机解不了，挑别的播放器。 */
    fun openElsewhere()

    // 手指的坐标（点）和时间（秒）；规则见 PlayerTouch
    fun touchSize(width: Double, height: Double)
    fun touchDown(finger: Int, x: Double, y: Double, now: Double)
    fun touchMove(finger: Int, x: Double, y: Double, now: Double)
    fun touchUp(finger: Int, x: Double, y: Double, now: Double)
    fun touchCancel()
    fun touchLock(locked: Boolean)

    /** 到点了。返回下一次什么时候叫，没有为负数。 */
    fun touchTick(now: Double): Double
}

enum class IosCompatibilityState { INACTIVE, OPENING, PLAYING, PAUSED, ENDED, FAILED }

/** 自绘的播放界面，由 `PlayerScreen.swift` 实现。 */
interface IosPlayerScreen {
    val controller: UIViewController

    /** 外挂字幕画在这里：画面之上、按钮之下。 */
    val overlay: UIView

    // 画面在 overlay 里的位置
    val videoX: Double
    val videoY: Double
    val videoWidth: Double
    val videoHeight: Double

    /** 下面被按钮挡住多高。 */
    val coveredBottom: Double

    /** 换一个片子放。倍速、画面比例照上一个的。 */
    fun attach(player: AVPlayer, host: IosPlayerHost)

    /** When a local file cannot be decoded by AVPlayer, reuse the current UIKit controls. */
    fun playLocalCompatibility(path: String, startMs: Long, playing: Boolean, rate: Float): Boolean
    fun playCloudCompatibility(proxyUrl: String, startMs: Long, playing: Boolean, rate: Float): Boolean
    fun cancelCompatibility()
    /** Empty, non-Chinese or Chinese tracks, using the active VLC instance. */
    val compatibilitySubtitleKind: Int
    fun disableCompatibilitySubtitles()
    fun applyCompatibilitySubtitleDelay(delayMs: Int)
    fun setNativeProbe(visible: Boolean)
    val nativePictureReady: Boolean
    val playbackRate: Float

    val compatibilityState: IosCompatibilityState

    /** 放下现在这个片子，留着界面等下一个。 */
    fun detach(waitingFor: String)
    fun preparingCompatibility(action: IosCompatibilityAction?)

    /** 不再用了。 */
    fun close()

    /** 列表、字幕有变化。 */
    fun refresh()

    /** 出来画面没有。 */
    val pictureReady: Boolean

    /** 转着圈时圈下面写的字：实时速度。 */
    fun loading(text: String)

    /** 说一句，过一会儿自己消失。 */
    fun tell(text: String)

    /** 手机解不了，也没有别的办法：写着原因，给一个换播放器的按钮。 */
    fun unplayable(text: String)

    fun clearPlaybackFailure()

    // 手势认出来以后
    val durationMs: Long
    val positionMs: Long
    val playing: Boolean
    fun tapped()

    /** -1 后退，0 放或停，1 前进。 */
    fun doubleTapped(side: Int)
    fun seeking(startMs: Long, targetMs: Long, cancelled: Boolean)

    /** 不跳为负数。 */
    fun seekEnded(targetMs: Long)
    val brightness: Float
    val volume: Float
    fun changeBrightness(value: Float): Float
    fun changeVolume(value: Float): Float
    fun levelEnded()
    fun fast(on: Boolean)
    fun pinchStarted(x: Float, y: Float)
    fun pinchChanged(scale: Float, x: Float, y: Float)
    fun pinchEnded(cancelled: Boolean)
    fun episodeSwiping(direction: Int, armed: Boolean)
    fun episodeEnded()

    /** 0 起手，1 到头，2 点一下。 */
    fun haptic(kind: Int)
}

/** 做一个自绘的播放界面，由 `PlayerScreen.swift` 实现。 */
interface IosPlayerMaker {
    fun make(): IosPlayerScreen
    fun showOnlineSubtitles(controller: UIViewController, subtitles: IosOnlineSubtitles)
}

/** 在 `PikoApp.swift` 启动时注册；没注册时只有系统播放器。 */
object IosPlayerBridge {
    @Volatile
    private var maker: IosPlayerMaker? = null

    fun register(maker: IosPlayerMaker) {
        this.maker = maker
    }

    internal fun current(): IosPlayerMaker? = maker
}

internal object IosPlayerMarks : PlayerMarks {
    private val defaults get() = NSUserDefaults.standardUserDefaults

    override fun read(key: String): String? = defaults.stringForKey(key)

    override fun write(key: String, value: String?) {
        if (value == null) defaults.removeObjectForKey(key) else defaults.setObject(value, forKey = key)
        // 应用随时可能崩，别等系统攒着写
        defaults.synchronize()
    }
}
