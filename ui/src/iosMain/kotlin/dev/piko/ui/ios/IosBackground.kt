package dev.piko.ui.ios

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.ViewerBusy
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerNotices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.Volatile

/** `Background.swift` 做的那一面：系统的后台时间、后台任务、通知、保活。 */
interface IosBackgroundDelegate {
    /** 离开应用以后再要一点时间做完手上的，返回编号；要不到为 0。 */
    fun hold(): Long
    fun release(id: Long)

    /** 排下一次系统叫醒：[refresh] 平时隔一阵看看导入，[idle] 充电、连 Wi-Fi 时做海报和认脸。 */
    fun schedule(refresh: Boolean, idle: Boolean)
    fun notify(title: String, body: String)

    /** 问能不能发通知；[reply] 说答应了没有。 */
    fun askNotifications(reply: IosPlayerReply)

    /** 放没有声音的音频不让系统挂起；false 停下，交还给播放器。 */
    fun keepAlive(on: Boolean)
}

/** 正在放片子：后台放着的时候不用保活，也不能改声音的设置。 */
internal object IosPlaying {
    @Volatile
    var on = false
}

/** One system wake-up. Expiration cancels only the job for that task. */
class IosBackgroundRun internal constructor(private val job: Job) {
    fun cancel() = job.cancel()
}

internal fun startIosBackgroundRun(
    scope: CoroutineScope,
    limit: Long,
    signInLimit: Long,
    signIn: suspend () -> Unit,
    work: suspend () -> Boolean,
    reply: (Boolean) -> Unit,
): IosBackgroundRun {
    val job = scope.launch {
        val completed = try {
            withTimeout(limit) {
                withTimeout(signInLimit) { signIn() }
                work()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PikoLog.w("Background", "Background work stopped: ${e::class.simpleName}")
            false
        }
        if (!completed) throw CancellationException("Background work could not complete")
    }
    job.invokeOnCompletion { failure -> reply(failure == null) }
    return IosBackgroundRun(job)
}

/**
 * 应用在后台时：
 * - 离开时还有活在做（[ViewerBusy]），向系统多要一点时间，做完就还；
 * - 系统隔一阵叫醒（[refresh]）看导入，充电时叫醒（[idle]）做海报和认脸，应用没开着也会叫；
 * - 设置里开了保活，离开时放没有声音的音频，回来就停。
 */
object IosBackgroundBridge {
    @Volatile
    private var delegate: IosBackgroundDelegate? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var holding: Job? = null

    fun register(delegate: IosBackgroundDelegate) {
        this.delegate = delegate
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ -> left() }
        center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue) { _ -> back() }
    }

    private fun left() {
        val mine = delegate ?: return
        mine.schedule(refresh = true, idle = true)
        if (ViewerMode.data?.settings?.flow?.value?.keepAlive == true && !IosPlaying.on) mine.keepAlive(true)
        holding?.cancel()
        holding = scope.launch {
            if (ViewerBusy.working.value == 0) return@launch
            val id = mine.hold()
            try {
                ViewerBusy.working.first { it == 0 }
            } finally {
                mine.release(id)
            }
        }
    }

    private fun back() {
        holding?.cancel()
        holding = null
        delegate?.keepAlive(false)
    }

    /** 系统平时叫醒：看导入，下好的整理进库。 */
    fun refresh(reply: IosPlayerReply) = run(reply, REFRESH_MS) { it.wake() }

    /** 充电、连 Wi-Fi 时叫醒：海报、大头照、认脸。 */
    fun idle(reply: IosPlayerReply) = run(reply, IDLE_MS) { it.idle() }

    private fun run(reply: IosPlayerReply, limit: Long, block: suspend (ViewerData) -> Boolean): IosBackgroundRun =
        startIosBackgroundRun(scope, limit, SIGN_IN_MS, ::iosSignedIn, work = {
            iosViewerData()?.let { block(it) } == true
        }) { ok -> dispatch_async(dispatch_get_main_queue()) { reply.done(ok) } }

    internal fun notify(title: String, body: String) {
        dispatch_async(dispatch_get_main_queue()) {
            if (UIApplication.sharedApplication.applicationState != UIApplicationState.UIApplicationStateActive) delegate?.notify(title, body)
        }
    }

    internal fun ask(answer: (Boolean) -> Unit) {
        val mine = delegate ?: return answer(false)
        mine.askNotifications(object : IosPlayerReply {
            override fun done(ok: Boolean) = answer(ok)
        })
    }

    private const val REFRESH_MS = 25_000L
    private const val IDLE_MS = 10 * 60_000L
    private const val SIGN_IN_MS = 10_000L
}

/** 通知：只在应用不在前台时发。 */
internal object IosViewerNotices : ViewerNotices {
    override fun say(title: String, body: String) = IosBackgroundBridge.notify(title, body)
    override fun ask(done: (Boolean) -> Unit) = IosBackgroundBridge.ask(done)
}
