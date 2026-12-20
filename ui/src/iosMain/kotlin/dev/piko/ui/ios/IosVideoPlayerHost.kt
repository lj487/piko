@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.ComposeUIViewController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.data.auth.AppLanguage
import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.i18n.PikoLocale
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFile
import dev.piko.shared.media.IosAvPlayerMediaBridge
import dev.piko.shared.media.ORIGINAL_QUALITY
import dev.piko.shared.media.PlayableMediaInfo
import dev.piko.shared.media.PlayableMediaKind
import dev.piko.shared.media.PreparedPlayback
import dev.piko.shared.media.UnreadableTranscodeException
import dev.piko.shared.media.WrappedAvPlayerUrl
import dev.piko.shared.media.transcodeName
import dev.piko.shared.media.player.ExternalSubtitle
import dev.piko.shared.media.player.IosSubtitleLoader
import dev.piko.shared.media.player.PlayHistoryReporter
import dev.piko.shared.media.player.SubtitleStylePrefs
import dev.piko.shared.media.player.isChineseSubtitle
import dev.piko.shared.media.player.isTextSubtitleName
import dev.piko.shared.notice.PikoErrorMapper
import dev.piko.shared.state.launchOnAccountLeave
import dev.piko.shared.data.ThumbnailClarity
import dev.piko.shared.viewer.QUALITIES
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.media.player.PlayerGestureConfig
import dev.piko.shared.viewer.player.BlackWatch
import dev.piko.shared.viewer.player.ConnectionWatch
import dev.piko.shared.viewer.player.DirectMemory
import dev.piko.shared.viewer.player.DirectWatch
import dev.piko.shared.viewer.player.NetKind
import dev.piko.shared.viewer.player.OwnPlayer
import dev.piko.shared.viewer.player.PlaybackTrackLayout
import dev.piko.shared.viewer.player.PlayerTouch
import dev.piko.shared.viewer.player.PlayerTouchSink
import dev.piko.shared.viewer.player.SpeedMeter
import dev.piko.shared.viewer.player.TapZone
import dev.piko.shared.viewer.player.Transcode
import dev.piko.shared.viewer.player.playbackTrackLayout
import dev.piko.shared.viewer.player.transcodes
import dev.piko.shared.viewer.player.recoveryTranscodes
import dev.piko.shared.viewer.player.TouchLevel
import dev.piko.shared.viewer.player.TouchTick
import dev.piko.ui.components.resolveThumbnailModelForClarity
import dev.piko.shared.viewer.subtitleOwners
import dev.piko.ui.ClipFeedLinks
import dev.piko.ui.LocalAppLanguage
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.PikoServices
import dev.piko.ui.VideoPlayerHost
import dev.piko.ui.VideoPlayerRequest
import dev.piko.ui.viewer.qualityLabel
import dev.piko.ui.components.LocalPointerSource
import dev.piko.ui.components.PointerSource
import dev.piko.ui.platform.IosExternalVideoPlayer
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.screens.clips.ClipFeedScreen
import dev.piko.ui.screens.player.LocalPlayerLayoutPrefs
import dev.piko.ui.screens.player.siblingMedia
import dev.piko.ui.theme.PikoTheme
import io.github.nihildigit.pikpak.ApiRequestPriority
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.ServiceIntent
import io.github.nihildigit.pikpak.getFile
import io.github.nihildigit.pikpak.withApiPriority
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.*
import platform.AVKit.AVPlayerViewController
import platform.AVKit.AVPlayerViewControllerDelegateProtocol
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMTimeZero
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.UIKit.*
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol
import kotlin.coroutines.resume
import kotlin.math.roundToLong
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** The process-owned session serializes UIKit state on the main dispatcher. */
fun iosVideoPlayerHost(
    services: PikoServices,
    scope: CoroutineScope,
    platform: PikoPlatform? = null,
): VideoPlayerHost.Detached {
    val session = PlayerSession(services, scope, platform)
    scope.launchOnAccountLeave(services.clientManager) { session.close() }
    return VideoPlayerHost.Detached(
        open = session::open,
        openClipFeed = session::openClipFeed,
        isClipFeedOpen = session::isClipFeedOpen,
        closeClipFeed = session::closeClipFeed,
        hasActivePlayer = session::isActive,
        isVideoPlaying = session::isVideoPlaying,
    )
}

/**
 * 一个播放界面；[own] 为 null 时是系统播放器。自绘的换片子时接着用同一个。
 * 认是不是同一个界面比这个对象，不比 [controller]：从系统那边拿回来的引用不一定是同一个。
 */
private class Frame(val controller: UIViewController, val own: IosPlayerScreen?) {
    val presented: Boolean get() = controller.presentingViewController != null
}

/** 正在放的一个。 */
private class Showing(val frame: Frame, val player: AVPlayer, val system: AVPlayerViewController?) {
    val controller: UIViewController get() = frame.controller
    val own: IosPlayerScreen? get() = frame.own
}

private class PlayerSession(
    private val services: PikoServices,
    private val scope: CoroutineScope,
    private val platform: PikoPlatform?,
) {
    private var generation = 0L
    private var preparing: Job? = null
    private var monitorJob: Job? = null
    private var playback: PreparedPlayback? = null
    private var wrappedUrl: WrappedAvPlayerUrl? = null
    private var showing: Showing? = null

    /** 自绘的界面开着，等下一个片子。 */
    private var waiting: Frame? = null
    private var orientation = IosHostBridge.ORIENTATION_UNSPECIFIED
    private var dismissalObserver: PlayerDismissalObserver? = null
    private var pipDelegate: PlayerPiPDelegate? = null
    private var pipActive: Boolean = false
    private var pipRestoringUi: Boolean = false
    private var modalDismissedIntoPip: Boolean = false
    private val activeObservers = mutableListOf<NSObjectProtocol>()

    // 当前活跃播放上下文：用于暂停、退后台、自然播完与关闭时的续播进度保存与云端上报
    private var activeSessionClient: PikPakClient? = null
    private var activeFileId: String = ""
    private var activePositionKey: String = ""
    private var activeTitle: String = ""
    private var activeRequest: VideoPlayerRequest? = null
    private var activeLocalPath: String? = null

    /** 这一次打开以后放起来过。 */
    private var everPlayed: Boolean = false

    /** 这次起播各段用了多久，放起来时写进日志（只有时间，没有片名）。 */
    private var startNote: String = ""
    private var startMark: TimeSource.Monotonic.ValueTimeMark? = null

    /** 取过的网盘下载链接：放着这一个时把下一个的先取好，十分钟内直接用。只在主线程用。 */
    private val links = HashMap<Pair<String, String>, Pair<NSURL, TimeSource.Monotonic.ValueTimeMark>>()

    private val failedQualities = mutableSetOf<String>()
    private var recoveryAttempts = 0
    private var directLinkRefreshed = false
    private var checkingQuality = false

    /** 正在放的那一档的名字，原画为空；这个视频有哪几档，没问过为 null。 */
    private var quality: String = ""
    private var qualities: List<Transcode>? = null
    private var qualityJob: Job? = null
    private val qualityTurn = Mutex()
    private val speed = SpeedMeter()
    private val started = TimeSource.Monotonic.markNow()
    private var activeDurationMs: Long = 0L
    private var pendingInitialSeekMs: Long = 0L
    private var lastReportedCloudSec: Long = -1L
    private var wasPlaying: Boolean = false
    private var subtitlesAutoSelected: Boolean = false
    private var subtitleOverlay: IosSubtitleOverlay? = null
    private var triedPreferredCompatibility = false
    private var activeSubtitleDelayMs = 0
    private var subtitleJob: Job? = null
    private var online: IosOnlineSubtitleCoordinator? = null
    private var folderSubtitleKind = 0

    // 锁屏播放控制、播放队列与 AirPlay 路由
    private var sessionDelegate: IosPlaybackSessionDelegate? = null
    private var mediaQueue: List<FileStat> = emptyList()
    private var activePlaylist: List<FileStat> = emptyList()
    private var externalJob: Job? = null
    private var proxiedUrl: NSURL? = null
    private var directUrl: NSURL? = null
    private var usingDirect: Boolean = false

    /** 这一部不投屏时也由系统直接放；卡住、放不了就改回本机地址，不再试。 */
    private var preferDirect: Boolean = false
    private var externalActive: Boolean = false
    private var airPlaySource: AirPlaySource? = null
    private var airPlayTriedTranscode = false

    /** 直接放时本机地址不急着备好，快卡住了才去备。 */
    private var backing: Job? = null
    private var backingTries: Int = 0

    /** 这一次直接放算过顺不顺了。 */
    private var directJudged: Boolean = false
    private val directMemory = DirectMemory(IosPlayerMarks) { Clock.System.now().toEpochMilliseconds() }

    /** 还没放起来时该从哪里开始，换地址时用。 */
    private var startHintMs: Long = 0L
    private var playAfterSeek: Boolean = true
    private var playAfterSeekRate: Float = 1f
    private var lastPlaybackRate = 1f
    private var lastPlaybackPosition = 0L

    // 独立弹出信息流状态（iPad/宽屏从信息流顶栏点击「在独立窗口播放」时以全屏模态页呈现）
    private var clipFeedOpenState by mutableStateOf(false)
    private var clipFeedController: UIViewController? = null
    private var clipFeedDismissalObserver: PlayerDismissalObserver? = null
    private var clipFeedDismissing: CompletableDeferred<Unit>? = null

    init {
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationWillResignActiveNotification, null, NSOperationQueue.mainQueue) { _ -> OwnPlayer.guard?.left() }
        center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ -> OwnPlayer.guard?.returned() }
    }

    fun isActive(): Boolean = showing != null || preparing?.isActive == true

    fun isVideoPlaying(): Boolean {
        if (preparing?.isActive == true) return true
        val current = showing ?: return false
        return when (current.own?.compatibilityState) {
            IosCompatibilityState.OPENING, IosCompatibilityState.PLAYING -> true
            IosCompatibilityState.PAUSED, IosCompatibilityState.ENDED, IosCompatibilityState.FAILED -> false
            else -> current.player.timeControlStatus != AVPlayerTimeControlStatusPaused
        }
    }

    fun isClipFeedOpen(): Boolean = clipFeedOpenState

    fun openClipFeed(links: ClipFeedLinks) {
        val currentPlatform = platform ?: run {
            PikoLog.d(TAG, "Detached clip feed host skipped: platform not bound")
            return
        }
        val host = IosHostBridge.topViewController() ?: return
        if (clipFeedController != null) return
        val modal = ComposeUIViewController {
            val effectiveLanguage by PikoLocale.effectiveLanguageState
            val layoutPrefs by services.preferences.playerLayoutPrefsFlow.collectAsStateWithLifecycle(
                initialValue = services.preferences.currentSnapshot.playerLayout,
            )
            val pointerSource = remember { PointerSource(initialTouchLike = true) }
            CompositionLocalProvider(
                LocalAppLanguage provides effectiveLanguage,
                LocalPikoServices provides services,
                LocalPikoPlatform provides currentPlatform,
                LocalPointerSource provides pointerSource,
                LocalPlayerLayoutPrefs provides layoutPrefs,
            ) {
                PikoTheme(appearance = dev.piko.ui.theme.Appearance(mode = dev.piko.ui.theme.ThemeMode.DARK, iosUnified = true)) {
                    ClipFeedScreen(
                        onBackClick = {
                            closeClipFeed()
                            links.close()
                        },
                        onPlayFull = { file, startMs ->
                            closeClipFeed()
                            links.playFull(file, startMs)
                        },
                        onLocate = { file ->
                            closeClipFeed()
                            links.locate(file)
                        },
                        compact = false,
                        onDock = {
                            closeClipFeed()
                            links.dock()
                        },
                    )
                }
            }
        }
        modal.modalPresentationStyle = UIModalPresentationFullScreen
        val observer = PlayerDismissalObserver {
            if (clipFeedController === modal) {
                clipFeedController = null
                clipFeedDismissalObserver?.onClosed = null
                clipFeedDismissalObserver = null
                clipFeedOpenState = false
            }
        }
        modal.transitioningDelegate = observer
        clipFeedController = modal
        clipFeedDismissalObserver = observer
        clipFeedOpenState = true
        host.presentViewController(modal, animated = true, completion = null)
    }

    fun closeClipFeed() {
        val current = clipFeedController
        clipFeedController = null
        clipFeedDismissalObserver?.onClosed = null
        clipFeedDismissalObserver = null
        clipFeedOpenState = false
        current?.transitioningDelegate = null
        if (current != null && (current.presentingViewController != null || !current.beingDismissed)) {
            val done = CompletableDeferred<Unit>()
            clipFeedDismissing = done
            current.dismissViewControllerAnimated(true) {
                done.complete(Unit)
                if (clipFeedDismissing === done) {
                    clipFeedDismissing = null
                }
            }
        }
    }

    fun close() {
        generation++
        preparing?.cancel()
        preparing = null
        closeClipFeed()
        dropWaiting(dismiss = true)
        val previous = releasePlayer()
        if (previous != null && (previous.presentingViewController != null || previous.presentedViewController != null)) {
            previous.dismissViewControllerAnimated(false, completion = null)
        }
    }

    private fun wantsOwn(): Boolean =
        ViewerMode.data?.settings?.flow?.value?.ownPlayer == true && canUseOwn()

    private fun canUseOwn(): Boolean = OwnPlayer.guard?.broken?.value == null && IosPlayerBridge.current() != null

    /** 开着的自绘界面，换片子时接着用，不闪回列表。小窗里的不留。 */
    private fun keptFrame(): Frame? {
        if (pipActive || modalDismissedIntoPip) return null
        val frame = showing?.frame?.takeIf { it.own != null } ?: waiting ?: return null
        return frame.takeIf { it.presented && !it.controller.beingDismissed }
    }

    private fun dropWaiting(dismiss: Boolean) {
        val frame = waiting ?: return
        waiting = null
        frame.own?.close()
        forgetScreen()
        frame.controller.transitioningDelegate = null
        if (dismiss && frame.presented) frame.controller.dismissViewControllerAnimated(false, completion = null)
    }

    /** 自绘的界面收起来以后。 */
    private fun forgetScreen() {
        dismissalObserver?.onClosed = null
        dismissalObserver = null
        OwnPlayer.guard?.end()
        orient(IosHostBridge.ORIENTATION_UNSPECIFIED)
    }

    private fun orient(mode: Int) {
        if (orientation == mode) return
        orientation = mode
        IosHostBridge.setOrientationMode(mode)
    }

    /**
     * Detach the native input before closing the bridge and proxy it was reading.
     * [keep] 是接着要用的自绘界面：只放下片子，不收界面，也不返回它。
     */
    private fun releasePlayer(flushProgress: Boolean = true, keep: Frame? = null): UIViewController? {
        if (flushProgress) {
            flushActiveProgress(urgent = true, triggerFlush = true)
        }
        monitorJob?.cancel()
        monitorJob = null
        subtitleJob?.cancel()
        subtitleJob = null
        online?.dispose()
        online = null
        folderSubtitleKind = 0
        externalJob?.cancel()
        externalJob = null
        sessionDelegate?.detach()
        sessionDelegate = null
        mediaQueue = emptyList()
        activePlaylist = emptyList()
        proxiedUrl = null
        directUrl = null
        usingDirect = false
        preferDirect = false
        externalActive = false
        airPlayTriedTranscode = false
        backing?.cancel()
        backing = null
        backingTries = 0
        directJudged = false
        qualityJob?.cancel()
        qualityJob = null
        failedQualities.clear()
        recoveryAttempts = 0
        directLinkRefreshed = false
        checkingQuality = false
        quality = ""
        qualities = null
        playAfterSeek = true
        playAfterSeekRate = 1f
        lastPlaybackRate = 1f
        lastPlaybackPosition = 0L
        subtitleOverlay?.dispose()
        IosPlaying.on = false
        subtitleOverlay = null
        triedPreferredCompatibility = false
        activeSubtitleDelayMs = 0
        val center = NSNotificationCenter.defaultCenter
        activeObservers.forEach { center.removeObserver(it) }
        activeObservers.clear()

        val previous = showing
        showing = null
        val kept = keep != null && previous?.frame === keep
        val previousOwn = previous?.own
        when {
            kept -> previousOwn?.detach(waitingFor = "")
            previousOwn != null -> {
                previousOwn.close()
                forgetScreen()
            }
            waiting == null -> {
                dismissalObserver?.onClosed = null
                dismissalObserver = null
            }
        }
        pipDelegate?.clearCallbacks()
        pipDelegate = null
        pipActive = false
        pipRestoringUi = false
        modalDismissedIntoPip = false
        previous?.system?.delegate = null
        if (!kept) previous?.controller?.transitioningDelegate = null
        previous?.player?.pause()
        previous?.player?.replaceCurrentItemWithPlayerItem(null)
        airPlaySource?.close()
        airPlaySource = null
        previous?.system?.player = null
        wrappedUrl?.close()
        wrappedUrl = null
        playback?.close()
        playback = null

        activeSessionClient = null
        activeFileId = ""
        activePositionKey = ""
        activeTitle = ""
        activeRequest = null
        activeLocalPath = null
        everPlayed = false
        activeDurationMs = 0L
        pendingInitialSeekMs = 0L
        lastReportedCloudSec = -1L
        wasPlaying = false
        subtitlesAutoSelected = false
        return if (kept) null else previous?.controller
    }

    private suspend fun awaitPresentableHost(): UIViewController? {
        clipFeedDismissing?.let { pending ->
            withTimeoutOrNull(MODAL_TRANSITION_TIMEOUT_MS) { pending.await() }
        }
        val deadline = TimeSource.Monotonic.markNow() + MODAL_TRANSITION_TIMEOUT_MS.milliseconds
        while (TimeSource.Monotonic.markNow() < deadline) {
            var host = IosHostBridge.topViewController() ?: return null
            while (host.beingDismissed) {
                host = host.presentingViewController ?: break
            }
            val dismissing = when {
                host.beingDismissed -> host
                host.presentedViewController?.beingDismissed == true -> host.presentedViewController
                else -> null
            }
            if (dismissing == null) {
                return host
            }
            val coordinator = dismissing.transitionCoordinator
            if (coordinator != null) {
                withTimeoutOrNull(400L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        val scheduled = coordinator.animateAlongsideTransition(animation = null) { _ ->
                            if (cont.isActive) cont.resume(Unit)
                        }
                        if (!scheduled && cont.isActive) cont.resume(Unit)
                    }
                }
            } else {
                delay(32L)
            }
        }
        var fallback = IosHostBridge.topViewController() ?: return null
        while (fallback.beingDismissed) {
            fallback = fallback.presentingViewController ?: break
        }
        return fallback
    }

    fun open(request: VideoPlayerRequest) = start(request, system = false)

    /** A compatibility retry opens the in-app controls for this source. */
    private fun start(
        request: VideoPlayerRequest, system: Boolean, compatibilityResume: ResumeSnapshot? = null,
        forceCompatibility: Boolean = false,
    ) {
        val ticket = ++generation
        val sessionClient = services.clientManager.currentClient.value
        val account = sessionClient?.account
        preparing?.cancel()
        preparing = scope.launch(Dispatchers.Main.immediate) {
            var prepared: PreparedPlayback? = null
            var bridgeHandle: WrappedAvPlayerUrl? = null
            try {
                val own = !system && (forceCompatibility || compatibilityResume != null || wantsOwn())
                val kept = if (own) keptFrame() else null
                if (waiting !== kept) dropWaiting(dismiss = true)
                val previousController = releasePlayer(flushProgress = true, keep = kept)
                waiting = kept
                kept?.own?.detach(waitingFor = request.fileName.substringBeforeLast('.').ifBlank { request.fileName })
                previousController?.let { previous ->
                    if (previous.presentingViewController != null || previous.presentedViewController != null) {
                        // 锁屏时换下一个，界面可能迟迟不回话：不等到底
                        withTimeoutOrNull(MODAL_TRANSITION_TIMEOUT_MS) {
                            suspendCancellableCoroutine<Unit> { continuation ->
                                previous.dismissViewControllerAnimated(false) {
                                    if (continuation.isActive) continuation.resume(Unit)
                                }
                            }
                        }
                    }
                }
                // Show a cancellable, reusable frame before any link, resume or AVFoundation work.
                if (own && waiting == null) {
                    val presenter = awaitPresentableHost() ?: return@launch
                    if (ticket != generation || sessionClient !== services.clientManager.currentClient.value) return@launch
                    val early = IosPlayerBridge.current()?.make() ?: return@launch
                    val frame = Frame(early.controller, early)
                    waiting = frame
                    val observer = PlayerDismissalObserver { onDismissed(frame) }
                    dismissalObserver = observer
                    frame.controller.transitioningDelegate = observer
                    frame.controller.modalPresentationStyle = UIModalPresentationFullScreen
                    early.detach(waitingFor = request.fileName.substringBeforeLast('.').ifBlank { request.fileName })
                    presenter.presentViewController(frame.controller, animated = true, completion = null)
                }
                waiting?.own?.preparingCompatibility(
                    if (forceCompatibility || compatibilityResume != null) null else object : IosCompatibilityAction {
                        override fun choose() {
                            if (ticket != generation || waiting == null || sessionClient !== services.clientManager.currentClient.value) return
                            start(request, system = false, forceCompatibility = true)
                        }
                    }
                )
                if (ticket != generation || sessionClient !== services.clientManager.currentClient.value) return@launch
                val targetLog = logFile(request.fileId, request.fileName)
                val positionKey = request.fileId.ifBlank { request.localPath.orEmpty() }
                val explicitStart = request.startMillis?.coerceAtLeast(0L)
                val prepareStarted = TimeSource.Monotonic.markNow()
                val cloudPosJob = if (explicitStart == null && request.fileId.isNotBlank()) {
                    async { services.mediaRepository.cloudPlaybackPosition(request.fileId) }
                } else {
                    null
                }
                val localSaved = if (explicitStart == null && positionKey.isNotBlank()) {
                    services.mediaRepository.getPlaybackPosition(positionKey).takeIf { it > RESUME_THRESHOLD_MILLIS }
                } else {
                    null
                }

                // 选过默认清晰度的要先问有没有那么小的转码，不走快链接
                val most = ViewerMode.data?.settings?.flow?.value?.quality ?: 0
                val fast = fastPlaybackEnabled()
                // 找手机上下好的和向网盘要链接同时做
                val quickJob = if (!forceCompatibility && request.localPath.isNullOrBlank() && most == 0) async(Dispatchers.Main.immediate) { quickLink(sessionClient, request) } else null
                val localPath = request.localPath?.takeIf { it.isNotBlank() } ?: downloaded(request)
                val localMs = prepareStarted.elapsedNow().inWholeMilliseconds
                val quick = if (localPath == null) quickJob?.await() else null
                if (localPath != null) quickJob?.cancel()
                val linkMs = prepareStarted.elapsedNow().inWholeMilliseconds
                val url: NSURL? = if (localPath != null) {
                    bridgeHandle = IosAvPlayerMediaBridge.Shared.wrapLocalTsFile(localPath)
                    if (bridgeHandle != null) {
                        NSURL.URLWithString(bridgeHandle.playbackUrl)
                    } else {
                        NSURL.fileURLWithPath(localPath)
                    }
                } else if (quick != null) {
                    quick
                } else {
                    val result = withTimeoutOrNull(QUALITY_TIMEOUT_MS) {
                        services.mediaRepository.preparePlayback(
                            request.fileId,
                            preferredResolution = if (forceCompatibility) ORIGINAL_QUALITY else null,
                            defaultMaxHeight = if (forceCompatibility) 0 else most,
                            startPositionMillis = if (fast) explicitStart ?: localSaved ?: 0L else 0L,
                            fastPlayback = fast,
                        )
                            .logFailure(TAG, "Failed to prepare playback for $targetLog")
                            .also { prepared = it.getOrNull() }
                    }
                    if (result == null) {
                        cloudPosJob?.cancel()
                        if (ticket == generation && account == services.clientManager.currentClient.value?.account) fail(connectionTimeoutText())
                        return@launch
                    }
                    val first = prepared
                    if ((first?.info?.kind == PlayableMediaKind.Video && first.sourceUrl() == null) ||
                        result.exceptionOrNull() is UnreadableTranscodeException
                    ) {
                        // 取到媒体资料却没有可读的播放地址，按原上限找备用转码。
                        val available = withTimeoutOrNull(QUALITY_TIMEOUT_MS) { knownQualities(request.fileId) }.orEmpty()
                        first?.info?.transcodeName?.let(failedQualities::add)
                        for (name in recoveryTranscodes(available, most, failedQualities, 2)) {
                            if (ticket != generation || account != services.clientManager.currentClient.value?.account) break
                            failedQualities += name
                            recoveryAttempts++
                            val alternate = prepareExactQuality(request.fileId, name, explicitStart ?: localSaved ?: 0L)
                            if (alternate != null) {
                                prepared?.close()
                                prepared = alternate
                                break
                            }
                        }
                    }
                    if (ticket != generation || account != services.clientManager.currentClient.value?.account) {
                        cloudPosJob?.cancel()
                        return@launch
                    }
                    // Audio files and unindexed videos without a GCID bypass the loopback proxy and expose a direct CDN URL.
                    val rawUrl = prepared?.sourceUrl()
                    if (rawUrl == null) {
                        cloudPosJob?.cancel()
                        if (result.isSuccess) {
                            PikoLog.w(TAG, "No playable URL available for $targetLog")
                        }
                        val message = result.exceptionOrNull()?.let {
                            PikoErrorMapper.failure(tr("播放", "Play", "再生", "재생", "播放"), it)
                        } ?: tr("无法播放此文件", "Unable to play this file", "このファイルを再生できません", "이 파일을 재생할 수 없습니다", "無法播放此檔案")
                        fail(message)
                        return@launch
                    }
                    val durationSec = prepared?.info?.durationSeconds?.takeIf { it > 0L } ?: DEFAULT_HLS_DURATION_SECONDS
                    val isTranscodeTs = prepared?.info?.isOrigin == false
                    bridgeHandle = IosAvPlayerMediaBridge.Shared.wrap(
                        url = rawUrl,
                        durationSeconds = durationSec,
                        forceHlsTs = isTranscodeTs,
                    )
                    NSURL.URLWithString(bridgeHandle.playbackUrl)
                }

                // A stale preparation never acquires ownership of a newly opened player.
                if (ticket != generation || account != services.clientManager.currentClient.value?.account) {
                    cloudPosJob?.cancel()
                    return@launch
                }
                if (url == null) {
                    cloudPosJob?.cancel()
                    PikoLog.w(TAG, "Invalid playback URL for $targetLog")
                    fail(tr("无法播放此文件", "Unable to play this file", "このファイルを再生できません", "이 파일을 재생할 수 없습니다", "無法播放此檔案"))
                    return@launch
                }

                val resumeStartMs = if (explicitStart != null) {
                    explicitStart
                } else {
                    // 看片版的进度记在手机上，网盘上的进度不多等
                    val waitBudget = if (localSaved != null) LOCAL_RESUME_WAIT_MILLIS else if (ViewerMode.active) VIEWER_CLOUD_RESUME_WAIT_MILLIS else CLOUD_RESUME_WAIT_MILLIS
                    val remaining = (waitBudget - prepareStarted.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
                    val cloud = if (cloudPosJob?.isCompleted == true) {
                        runCatching { cloudPosJob.await() }.getOrNull()
                    } else {
                        withTimeoutOrNull(remaining) { runCatching { cloudPosJob?.await() }.getOrNull() }
                    }
                    cloudPosJob?.cancel()
                    val candidate = (cloud ?: localSaved)?.takeIf { it > RESUME_THRESHOLD_MILLIS } ?: 0L
                    val knownDurationMs = (prepared?.info?.durationSeconds ?: knownSeconds(request)) * 1_000L
                    if (knownDurationMs > 0L && candidate >= knownDurationMs - NEAR_END_MILLIS) 0L else candidate
                }

                startMark = prepareStarted
                if (fast && localPath == null) {
                    PikoLog.i(TAG, "Fast playback: download cache=${prepared?.proxyUrl != null}, network=${netKind()}")
                }
                startNote = "local ${localMs}ms, link ${linkMs}ms (${if (localPath != null) "local" else if (quick != null) "quick" else "prepared"}), resume ${prepareStarted.elapsedNow().inWholeMilliseconds}ms"
                val fastRate = services.preferences.playerBoostSpeedFlow.first()
                val host = waiting?.controller ?: awaitPresentableHost()
                if (ticket != generation || sessionClient !== services.clientManager.currentClient.value) {
                    return@launch
                }
                if (host == null) {
                    PikoLog.w(TAG, "Cannot present player for $targetLog: no active UIViewController")
                    return@launch
                }

                IosHostBridge.configurePlaybackAudioSession(TAG)

                val isBridgedHls = bridgeHandle?.isHls == true
                val deferInitialSeek = resumeStartMs > 0L && isBridgedHls

                // 系统自己从网盘取，数据不在应用里转两手：省电，不烫
                val straight = quick ?: prepared?.info?.let(::airPlayUrl)?.takeIf { !isBridgedHls && maySkipProxy(request.fileName) }
                val asset = if (straight != null) directAsset(straight, request.fileName) else AVURLAsset.URLAssetWithURL(url, options = null)
                val item = AVPlayerItem.playerItemWithAsset(asset)
                val avPlayer = AVPlayer.playerWithPlayerItem(item)
                val sessionBridge = IosPlaybackSessionBridge.current()
                val reused = waiting?.takeIf { own }
                waiting = null
                val screen = if (own) reused?.own ?: IosPlayerBridge.current()?.make() else null
                val systemPlayer = if (screen == null) AVPlayerViewController() else null
                val frame = reused ?: Frame(screen?.controller ?: systemPlayer ?: return@launch, screen)
                val next = Showing(frame, avPlayer, systemPlayer)
                next.system?.let { vc ->
                    vc.player = avPlayer
                    vc.allowsPictureInPicturePlayback = true
                    vc.updatesNowPlayingInfoCenter = sessionBridge == null
                }
                next.controller.modalPresentationStyle = UIModalPresentationFullScreen
                showing = next
                if (reused == null) {
                    val observer = PlayerDismissalObserver { onDismissed(frame) }
                    next.controller.transitioningDelegate = observer
                    dismissalObserver = observer
                }
                next.system?.let { vc ->
                    val delegate = PlayerPiPDelegate(
                        onWillStart = { pipStarting(next) },
                        onFailed = { pipFailed(next) },
                        onDidStop = { pipStopped(next) },
                        onRestoreUi = { _, complete -> pipRestore(next, complete) },
                    )
                    vc.delegate = delegate
                    pipDelegate = delegate
                }
                pipActive = false
                pipRestoringUi = false
                modalDismissedIntoPip = false
                wrappedUrl = bridgeHandle
                bridgeHandle = null
                playback = prepared
                prepared = null

                activeSessionClient = sessionClient
                activeFileId = request.fileId
                activePositionKey = positionKey
                activeTitle = request.fileName
                activeRequest = request
                activeLocalPath = localPath
                everPlayed = false
                quality = playback?.info?.transcodeName.orEmpty()
                speed.reset()
                activeDurationMs = (playback?.info?.durationSeconds ?: knownSeconds(request)) * 1_000L
                pendingInitialSeekMs = if (deferInitialSeek) resumeStartMs else 0L
                lastReportedCloudSec = -1L
                wasPlaying = false
                subtitlesAutoSelected = false
                proxiedUrl = url.takeIf { quick == null }
                directUrl = quick ?: playback?.info?.let(::airPlayUrl)
                preferDirect = straight != null
                usingDirect = straight != null
                startHintMs = resumeStartMs
                activePlaylist = request.playlist
                mediaQueue = request.playlist.filter { it.isPlayableVideo() }.takeIf { list -> list.any { it.id == request.fileId } }.orEmpty()

                attachSessionObservers(next, item, ticket)
                sessionDelegate = sessionBridge
                if (screen != null) {
                    OwnPlayer.guard?.begin(aboutPlayback(request.fileName, straight != null))
                    screen.attach(avPlayer, OwnHost(next, screen, ticket, fastRate))
                }
                sessionBridge?.attach(
                    player = avPlayer,
                    systemPlayer = systemPlayer != null,
                    host = PlaybackSessionHost(next, ticket),
                    title = request.fileName.substringBeforeLast('.').ifBlank { request.fileName },
                    artworkUrl = artworkUrl(request.fileId),
                )
                prepareSubtitles(next, request, ticket)
                attachSubtitles(next, request.fileId, ticket)
                online?.start(subtitleJob)
                fun startNative() {
                    monitorJob = scope.launch { monitorPlaybackLoop(next, item, ticket, targetLog) }
                    if (!deferInitialSeek) {
                        if (resumeStartMs > 0L) avPlayer.seekToTime(CMTimeMake(resumeStartMs, 1000))
                        avPlayer.play()
                    }
                }

                if (reused == null) host.presentViewController(next.controller, animated = true, completion = null)
                if (compatibilityResume != null) {
                    if (!startLocalCompatibility(next, ticket, compatibilityResume)) playbackFailed(next, compatibilityFailureText())
                } else if (screen != null && (forceCompatibility || prefersCompatibilityFor(request.fileName) || localPath?.let(::prefersCompatibilityFor) == true)) {
                    launchQualityChange {
                        if (!stillShowing(next, ticket)) return@launchQualityChange
                        triedPreferredCompatibility = true
                        checkingQuality = true
                        screen.refresh()
                        val resume = ResumeSnapshot(resumeStartMs, playing = true, rate = 1f)
                        val switched = try {
                            if (localPath != null) {
                                startLocalCompatibility(next, ticket, resume, verifyBeforeSwitch = true, restoreNativeOnFailure = false)
                            } else {
                                startCloudCompatibility(next, ticket, resume, verifyBeforeSwitch = true, restoreNativeOnFailure = false)
                            }
                        } finally {
                            if (stillShowing(next, ticket)) {
                                checkingQuality = false
                                screen.refresh()
                            }
                        }
                        if (!switched && stillShowing(next, ticket)) {
                            if (forceCompatibility) screen.tell("兼容播放未能打开，正在尝试系统解码")
                            startNative()
                        }
                    }
                } else startNative()
            } finally {
                // Includes missing proxy URLs, cancelled preparations, and unavailable UIKit hosts.
                bridgeHandle?.close()
                prepared?.close()
                // 没放起来，也没有更新的一次来接手
                if (ticket == generation && showing == null) dropWaiting(dismiss = true)
            }
        }
    }

    // --- 直接放 ---

    private fun netKind(): NetKind = if (ViewerMode.data?.onWifi == true) NetKind.WIFI else NetKind.OTHER

    private fun fastPlaybackEnabled() = ViewerMode.data?.settings?.flow?.value?.fastPlayback == true

    private fun maySkipProxy(name: String): Boolean =
        !fastPlaybackEnabled() && ViewerMode.data?.settings?.flow?.value?.directPlay == true &&
            name.substringAfterLast('.', "").lowercase() in AIRPLAY_EXTENSIONS && directMemory.allows(netKind())

    /** 下载链接比完整的播放信息取得快，分到的节点也稳。取不到、太慢为 null，照原来的办法。 */
    private suspend fun quickLink(client: PikPakClient?, request: VideoPlayerRequest): NSURL? {
        if (client == null || request.fileId.isBlank() || !maySkipProxy(request.fileName)) return null
        val key = client.account to request.fileId
        links[key]?.let { (url, at) -> if (at.elapsedNow().inWholeMilliseconds < LINK_KEEP_MS) return url }
        return try {
            withTimeoutOrNull(QUICK_LINK_MS) {
                withApiPriority(ApiRequestPriority.INTERACTIVE) { client.getFile(request.fileId, "FETCH").downloadUrl }
            }?.takeIf { it.startsWith("https://") }?.let { NSURL.URLWithString(it) }
                ?.also { links[key] = it to TimeSource.Monotonic.markNow() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** 备好本机地址：直接放快卡住时才做。 */
    private fun prepareBacking(current: Showing, ticket: Long) {
        if (backing?.isActive == true || backingTries >= BACKING_TRIES || proxiedUrl != null || activeFileId.isBlank()) return
        val fileId = activeFileId
        backingTries++
        backing = scope.launch(Dispatchers.Main.immediate) {
            var prepared: PreparedPlayback? = null
            var bridge: WrappedAvPlayerUrl? = null
            try {
                prepared = services.mediaRepository.preparePlayback(
                    fileId, preferredResolution = ORIGINAL_QUALITY,
                    startPositionMillis = resumeSnapshot(current).position, fastPlayback = true,
                ).getOrNull() ?: return@launch
                val raw = (prepared.proxyUrl ?: prepared.info.currentUrl).takeIf { it.isNotBlank() } ?: return@launch
                bridge = IosAvPlayerMediaBridge.Shared.wrap(
                    url = raw,
                    durationSeconds = prepared.info.durationSeconds.takeIf { it > 0L } ?: DEFAULT_HLS_DURATION_SECONDS,
                    forceHlsTs = !prepared.info.isOrigin,
                )
                val url = NSURL.URLWithString(bridge.playbackUrl)
                if (url == null || showing !== current || ticket != generation || playback != null) return@launch
                playback = prepared
                wrappedUrl = bridge
                proxiedUrl = url
                prepared = null
                bridge = null
            } finally {
                bridge?.close()
                prepared?.close()
            }
        }
    }

    /** 下到手机上、系统又放得了的：完整的才用。 */
    private suspend fun downloaded(request: VideoPlayerRequest): String? {
        if (request.fileId.isBlank() || request.fileName.substringAfterLast('.', "").lowercase() !in LOCAL_EXTENSIONS) return null
        val file = request.playlist.firstOrNull { it.id == request.fileId } ?: services.driveRepository.knownFile(request.fileId) ?: return null
        return try {
            withTimeoutOrNull(LOCAL_LOOKUP_MS) { services.downloadManager.findCompletedLocalPath(file) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun knownSeconds(request: VideoPlayerRequest): Long {
        val file = request.playlist.firstOrNull { it.id == request.fileId } ?: services.driveRepository.knownFile(request.fileId)
        return file?.params?.get("duration")?.toDoubleOrNull()?.toLong() ?: 0L
    }

    private suspend fun fail(message: String) {
        if (waiting != null) {
            dropWaiting(dismiss = true)
            awaitPresentableHost()
        }
        presentPlaybackError(message)
    }

    /** 给异常退出的记录用：没有片名和网址。 */
    private fun aboutPlayback(name: String, straight: Boolean): String {
        val version = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleVersion") as? String
        val type = name.substringAfterLast('.', "").lowercase().take(5)
        return "$version · iOS ${UIDevice.currentDevice.systemVersion} · $type · ${if (straight) "直连" else "本机"}"
    }

    /** 界面收起来了：用户关的，或者进了小窗。 */
    private fun onDismissed(frame: Frame) {
        when {
            showing?.frame === frame -> if (pipActive) {
                modalDismissedIntoPip = true
            } else {
                generation++
                releasePlayer(flushProgress = true)
            }
            waiting === frame -> {
                generation++
                preparing?.cancel()
                preparing = null
                dropWaiting(dismiss = false)
            }
        }
    }

    // --- 小窗 ---

    private fun pipStarting(current: Showing) {
        if (showing !== current) return
        pipActive = true
        pipRestoringUi = false
    }

    private fun pipFailed(current: Showing) {
        if (showing !== current) return
        pipActive = false
        pipRestoringUi = false
        if (modalDismissedIntoPip) {
            generation++
            releasePlayer(flushProgress = true)
        }
    }

    private fun pipStopped(current: Showing) {
        if (showing !== current) return
        pipActive = false
        val wasRestoring = pipRestoringUi
        pipRestoringUi = false
        if (!wasRestoring && (modalDismissedIntoPip || current.controller.presentingViewController == null)) {
            generation++
            releasePlayer(flushProgress = true)
        }
    }

    private fun pipRestore(current: Showing, complete: (Boolean) -> Unit) {
        if (showing !== current) return complete(false)
        pipRestoringUi = true
        val vc = current.controller
        if (!modalDismissedIntoPip && vc.presentingViewController != null) return complete(true)
        scope.launch(Dispatchers.Main.immediate) {
            val restoreHost = awaitPresentableHost()
            if (showing !== current || restoreHost == null) {
                pipRestoringUi = false
                complete(false)
                return@launch
            }
            modalDismissedIntoPip = false
            vc.transitioningDelegate = dismissalObserver
            restoreHost.presentViewController(vc, animated = true) {
                complete(true)
            }
        }
    }

    private fun attachSessionObservers(
        current: Showing,
        item: AVPlayerItem,
        ticket: Long,
    ) {
        val center = NSNotificationCenter.defaultCenter
        activeObservers += center.addObserverForName(
            name = AVPlayerItemDidPlayToEndTimeNotification,
            `object` = item,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            if (showing !== current || ticket != generation) return@addObserverForName
            val durMs = resolveDurationMillis(item)
            if (activePositionKey.isNotBlank()) {
                services.mediaRepository.savePlaybackPositionAsync(activePositionKey, 0L)
            }
            if (activeFileId.isNotBlank() && durMs > 0L) {
                services.mediaRepository.enqueuePlayHistory(
                    fileId = activeFileId,
                    positionMillis = durMs,
                    durationMillis = durMs,
                    urgent = true,
                    title = activeTitle,
                    client = activeSessionClient,
                )
            }
            ViewerMode.data?.let { viewer ->
                viewer.history.record(activeFileId, activeTitle, durMs, durMs, last = true)
                // 小窗里换下一个会没有画面只剩声音，不换
                if (viewer.settings.flow.value.playNext && !pipActive) playAdjacent(1)
            }
        }
        activeObservers += center.addObserverForName(
            name = UIApplicationDidEnterBackgroundNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            if (showing !== current || ticket != generation) return@addObserverForName
            flushActiveProgress(urgent = true, triggerFlush = true)
        }
    }

    /**
     * 找同文件夹与“字幕”子文件夹里属于这个视频的字幕，中文在前，读出来画在叠层上。
     * 只按“视频名.”开头配，不跑整个文件夹的命名解析；哪一步出错都只是没有字幕，不影响播放。
     */
    private fun prepareSubtitles(current: Showing, request: VideoPlayerRequest, ticket: Long) {
        val surface = current.own?.let(::OwnSubtitleSurface) ?: SystemSubtitleSurface(current.system ?: return)
        val overlay = IosSubtitleOverlay(
            surface = surface,
            player = current.player,
            stylePrefs = services.preferences.currentSnapshot.subtitleStyle,
            compatibilityPositionMs = {
                current.own?.takeIf { it.compatibilityState != IosCompatibilityState.INACTIVE }?.positionMs
            },
            onExternalShown = {
                current.own?.disableCompatibilitySubtitles()
                if (airPlaySource == null) current.player.currentItem?.let(::hideEmbeddedSubtitle)
            },
            openSearch = {
                if (stillShowing(current, ticket)) online?.let {
                    IosPlayerBridge.current()?.showOnlineSubtitles(current.controller, it)
                }
            },
            manual = { if (stillShowing(current, ticket)) online?.userChoice() },
        )
        subtitleOverlay = overlay
        overlay.delayMs = activeSubtitleDelayMs
        online = IosOnlineSubtitleCoordinator(
            services, activeSessionClient, request.fileId, request.fileName, scope,
            current = { stillShowing(current, ticket) },
            duration = { current.own?.durationMs?.takeIf { it > 0L } ?: activeDurationMs },
            available = { availableSubtitleKind(current) },
            mount = { title, cues ->
                overlay.showOnline(title, cues)
                current.own?.refresh()
            },
            selected = { overlay.selectedCues },
            tell = { current.own?.tell(it) },
        )
    }

    private fun availableSubtitleKind(current: Showing): Int {
        if (airPlaySource != null || checkingQuality) return -1
        val screen = current.own
        if (screen != null && screen.compatibilityState != IosCompatibilityState.INACTIVE) {
            if (screen.compatibilityState !in setOf(IosCompatibilityState.PLAYING, IosCompatibilityState.PAUSED)) return -1
            return maxOf(folderSubtitleKind, screen.compatibilitySubtitleKind)
        }
        val item = current.player.currentItem ?: return -1
        if (item.status != AVPlayerItemStatusReadyToPlay) return -1
        val options = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible)
            ?.options?.filterIsInstance<AVMediaSelectionOption>().orEmpty()
        if (options.any { isChineseSubtitle(it.extendedLanguageTag, it.displayName) }) return 2
        return maxOf(folderSubtitleKind, if (options.isEmpty()) 0 else 1)
    }

    private fun attachSubtitles(
        current: Showing,
        fileId: String,
        ticket: Long,
    ) {
        if (fileId.isBlank()) return
        subtitleJob?.cancel()
        subtitleJob = scope.launch {
            try {
                val siblings = services.driveRepository.siblingMedia(fileId)
                if (showing === current && ticket == generation) {
                    if (mediaQueue.isEmpty()) mediaQueue = siblings.videos
                    current.own?.refresh()
                    sessionDelegate?.queueChanged(artworkUrl(fileId))
                }
                val mine = siblings.subtitles
                    .filter { isTextSubtitleName(it.name) }
                    .filter { subtitle -> subtitleOwners(subtitle.name, siblings.videos) { it.name }.any { it.id == fileId } }
                    .sortedBy { if (isChineseSubtitle(subtitleLabel(it.name), null)) 0 else 1 }
                    .take(MAX_SUBTITLES)
                for (subtitle in mine) {
                    val label = subtitleLabel(subtitle.name)
                    // 给出语言，免得再去正文里猜
                    val prepared = services.mediaRepository.prepareExternalSubtitle(subtitle.id, knownLanguage = label.ifBlank { "und" }) ?: continue
                    val cues = try {
                        IosSubtitleLoader.load(ExternalSubtitle(prepared.stream.url, label, label))
                    } finally {
                        prepared.stream.close()
                    } ?: continue
                    if (showing !== current || ticket != generation) return@launch
                    val hasChinese = isChineseSubtitle(label, null) ||
                        isChineseSubtitle(dev.piko.shared.media.player.detectSubtitleLanguageFromText(
                            cues.cues.take(60).joinToString("\n") { it.text }, null), null)
                    folderSubtitleKind = maxOf(folderSubtitleKind, if (hasChinese) 2 else 1)
                    val overlay = subtitleOverlay ?: return@launch
                    overlay.add(if (isChineseSubtitle(label, null)) tr("中文", "Chinese", "中国語", "중국어", "中文") + " · $label" else label.ifBlank { tr("字幕", "Subtitles", "字幕", "자막", "字幕") }, cues)
                    current.own?.refresh()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(TAG, "Failed to attach external subtitles: ${e::class.simpleName}")
            }
        }
    }

    /** “片名.zh.2.srt”里扩展名前的那一段或两段：“zh.2”。 */
    private fun subtitleLabel(name: String): String {
        val parts = name.substringBeforeLast('.').split('.')
        val last = parts.lastOrNull().orEmpty()
        return if (last.toIntOrNull() != null && parts.size >= 3) parts[parts.size - 2] else last
    }

    private fun hideEmbeddedSubtitle(item: AVPlayerItem) {
        val group = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible) ?: return
        item.selectMediaOption(null, inMediaSelectionGroup = group)
    }

    private suspend fun monitorPlaybackLoop(
        current: Showing,
        item: AVPlayerItem,
        ticket: Long,
        targetLog: String,
    ) {
        var lastPeriodicPersistAt = TimeSource.Monotonic.markNow()
        val directWatch = DirectWatch()
        var lastService: ServiceIntent? = null
        val blackWatch = BlackWatch()
        val connection = ConnectionWatch()
        var lastPositionMs: Long? = null
        var hasShownPicture = false
        var brokenSaid = false
        var measuredAt: TimeSource.Monotonic.ValueTimeMark? = null
        while (scope.isActive && stillShowing(current, ticket)) {
            val avPlayer = current.player
            val now = started.elapsedNow().inWholeMilliseconds
            if (avPlayer.rate > 0f) lastPlaybackRate = avPlayer.rate
            IosPlaying.on = avPlayer.rate > 0f
            val broken = item.status == AVPlayerItemStatusFailed
            val failure = if (broken) item.playbackFailure() else null
            if (usingDirect && !externalActive && !directLinkRefreshed && failure == IosPlaybackFailure.AUTHORIZATION) {
                directLinkRefreshed = true
                activeSessionClient?.let { links.remove(it.account to activeFileId) }
                val renewed = activeRequest?.let { quickLink(activeSessionClient, it) }
                if (showing !== current || ticket != generation) return
                if (renewed != null && renewed != directUrl) {
                    directUrl = renewed
                    replaceItem(current, renewed, ticket)
                    return
                }
            }
            if (preferDirect && usingDirect && !externalActive) {
                if (broken && !brokenSaid) {
                    brokenSaid = true
                    PikoLog.w(TAG, "Direct link failed (${item.whyFailed()}): $targetLog")
                }
                val waitingForDirect = avPlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
                val direct = directWatch.see(
                    now,
                    waiting = waitingForDirect,
                    playing = avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying,
                    broken = broken,
                    transferred = if (waitingForDirect) item.transferredBytes() else 0L,
                )
                if (direct.prepare) prepareBacking(current, ticket)
                if (direct.proven && !directJudged) {
                    directJudged = true
                    directMemory.worked(netKind())
                }
                val fallback = proxiedUrl
                if (direct.leave && fallback != null) {
                    if (!directJudged) {
                        directJudged = true
                        directMemory.stalled(netKind())
                    }
                    preferDirect = false
                    usingDirect = false
                    replaceItem(current, fallback, ticket)
                    return
                }
            }
            if (measuredAt?.let { it.elapsedNow().inWholeMilliseconds < SPEED_POLL_MS } != true) {
                measuredAt = TimeSource.Monotonic.markNow()
                showSpeed(current, item)
            }
            val seconds = CMTimeGetSeconds(avPlayer.currentTime())
            val positionMs = seconds.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1_000).roundToLong() }
            val advancing = positionMs?.let { pos -> lastPositionMs?.let { pos > it } } == true
            lastPositionMs = positionMs
            if (positionMs != null && !broken && pendingInitialSeekMs == 0L) lastPlaybackPosition = positionMs
            val ready = pictureReady(current)
            if (ready == true && item.status == AVPlayerItemStatusReadyToPlay) hasShownPicture = true
            val fetchingBackup = broken && usingDirect && backing?.isActive == true
            val waitingForData = avPlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate ||
                (pendingInitialSeekMs > 0L && playAfterSeek && item.status == AVPlayerItemStatusUnknown)
            // 与 VLC 保持一致。尚未起播时 AVPlayer 可能短暂报告暂停，不能提前取消预取。
            if (!usingDirect && !externalActive && playback?.proxyUrl != null) {
                val service = when {
                    waitingForData -> ServiceIntent.WAITING
                    avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying -> ServiceIntent.PLAYING
                    !everPlayed || pendingInitialSeekMs > 0L -> ServiceIntent.WAITING
                    else -> ServiceIntent.PAUSED
                }
                if (service != lastService) {
                    playback?.updateIntent { it.copy(service = service) }
                    lastService = service
                }
            }
            val connecting = (watched(current) || externalActive && UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive) &&
                (fetchingBackup || waitingForData && !advancing) &&
                playback?.isReactivating?.value != true
            val timeout = connection.see(now, connecting, if (connecting) receivedBytes(item) else 0L)
            if ((broken || timeout) && externalActive && !airPlayTriedTranscode && airPlaySource == null && activeFileId.isNotBlank()) {
                onExternalPlayback(true, current, ticket, forceTranscode = true)
                return
            }
            if (timeout) {
                playbackFailed(current, connectionTimeoutText())
                return
            }
            if (broken && !fetchingBackup) {
                PikoLog.w(TAG, "Playback source failed (${item.whyFailed()}, $failure): $targetLog")
                if (failure == IosPlaybackFailure.FORMAT || failure == IosPlaybackFailure.UNREADABLE) {
                    recoverTranscode(current, ticket, failure)
                } else {
                    playbackFailed(current, failureText(failure ?: IosPlaybackFailure.UNKNOWN))
                }
                return
            }
            if (item.status == AVPlayerItemStatusReadyToPlay) {
                val playing = avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying
                val observed = watched(current) && playing && !hasShownPicture
                val black = blackWatch.see(now, black = observed && advancing && ready == false && expectsPicture(item))
                if (black || observed && undecodable(item)) {
                    recoverTranscode(current, ticket, IosPlaybackFailure.FORMAT)
                    return
                }
            }
            when (item.status) {
                AVPlayerItemStatusReadyToPlay -> {
                    if (!subtitlesAutoSelected) {
                        subtitlesAutoSelected = true
                        if (airPlaySource?.hasSubtitle == true) {
                            val group = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible)
                            val option = group?.options?.filterIsInstance<AVMediaSelectionOption>()?.firstOrNull()
                            if (group != null && option != null) item.selectMediaOption(option, inMediaSelectionGroup = group)
                        } else if (subtitleOverlay?.hasExternal == true) hideEmbeddedSubtitle(item)
                        else if (online?.userSelected != true) selectPreferredEmbeddedSubtitle(item)
                    }
                    val deferredSeek = pendingInitialSeekMs
                    if (deferredSeek > 0L) {
                        pendingInitialSeekMs = 0L
                        val resume = playAfterSeek
                        val resumeRate = playAfterSeekRate
                        playAfterSeek = true
                        PikoLog.d(TAG, "Resuming bridged iOS AVPlayer at ${deferredSeek}ms: $targetLog")
                        val tolerance = kCMTimeZero.readValue()
                        avPlayer.seekToTime(CMTimeMake(deferredSeek, 1000), toleranceBefore = tolerance, toleranceAfter = tolerance) { _ ->
                            if (resume && stillShowing(current, ticket) && avPlayer.currentItem == item) {
                                resumeAtRate(avPlayer, resume, resumeRate)
                            }
                        }
                    }
                }
            }
            subtitleOverlay?.refresh()
            val durMs = resolveDurationMillis(item)
            if (durMs > 0L) activeDurationMs = durMs
            val playingNow = avPlayer.rate > 0f &&
                avPlayer.timeControlStatus != AVPlayerTimeControlStatusPaused
            if (playingNow) {
                wasPlaying = true
                // 还在等数据时 rate 也是 1，那不算放起来
                if (avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying && !everPlayed) {
                    everPlayed = true
                    startMark?.let { mark ->
                        PikoLog.i(TAG, "Start: $startNote, playing after ${mark.elapsedNow().inWholeMilliseconds}ms via ${if (usingDirect) "direct" else "app"}")
                    }
                    startMark = null
                    prefetchNext()
                }
                startHintMs = 0L
                if (lastPeriodicPersistAt.elapsedNow().inWholeMilliseconds >= PERIODIC_PERSIST_INTERVAL_MS) {
                    lastPeriodicPersistAt = TimeSource.Monotonic.markNow()
                    flushActiveProgress(urgent = false, triggerFlush = false)
                }
            } else if (wasPlaying) {
                // 从播放转为暂停时立即持久化本地进度并触发紧急云端上报
                wasPlaying = false
                flushActiveProgress(urgent = true, triggerFlush = false)
            }
            val pollInterval = if (pendingInitialSeekMs > 0L || !subtitlesAutoSelected) {
                READY_POLL_MS
            } else {
                MONITOR_POLL_MS
            }
            delay(pollInterval)
        }
    }

    // --- 加载时的速度、没有画面时改放转码 ---

    private fun showSpeed(current: Showing, item: AVPlayerItem) {
        val own = current.own ?: return
        val waiting = current.player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate || item.status == AVPlayerItemStatusUnknown
        if (!waiting) return speed.reset()
        // 长期没看的在云端恢复：可能要几分钟，说清楚，不只是转圈
        if (!usingDirect && playback?.isReactivating?.value == true) {
            return own.loading(tr("文件长期没打开，云端正在唤醒，可能要几分钟…", "Waking a file not opened for long, this can take minutes…", "長く開いていないファイルを復元中です…", "오래 안 연 파일을 복원하는 중…", "檔案長期沒打開，雲端正在喚醒，可能要幾分鐘…"))
        }
        val now = started.elapsedNow().inWholeMilliseconds
        val rate = speed.add(now, receivedBytes(item))
        own.loading(if (rate == null || rate <= 0L) tr("正在连接…", "Connecting…", "接続中…", "연결 중…", "正在連線…") else SpeedMeter.text(rate))
    }

    /** 人正看着：在前台、界面在、没投屏、没进小窗。不然没有画面是应该的。 */
    private fun watched(current: Showing): Boolean =
        !externalActive && !pipActive && current.controller.view.window != null && UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive

    private fun pictureReady(current: Showing): Boolean? = current.own?.pictureReady ?: current.system?.readyForDisplay

    private fun videoTracks(item: AVPlayerItem): List<AVAssetTrack> =
        item.tracks.mapNotNull { (it as? AVPlayerItemTrack)?.assetTrack }.filter { it.mediaType == AVMediaTypeVideo }

    private fun undecodable(item: AVPlayerItem): Boolean = videoTracks(item).let { tracks -> tracks.isNotEmpty() && tracks.none { it.decodable } }

    private fun AVPlayerItem.transferredBytes(): Long =
        accessLog()?.events.orEmpty().filterIsInstance<AVPlayerItemAccessLogEvent>().sumOf { it.numberOfBytesTransferred.coerceAtLeast(0L) }

    private fun receivedBytes(item: AVPlayerItem): Long =
        if (usingDirect) item.transferredBytes() else maxOf(playback?.receivedBytes ?: 0L, item.transferredBytes())

    private fun trackLayout(item: AVPlayerItem, videoTranscode: Boolean): PlaybackTrackLayout {
        val types = item.tracks.mapNotNull { (it as? AVPlayerItemTrack)?.assetTrack?.mediaType }
        return playbackTrackLayout(AVMediaTypeVideo in types, AVMediaTypeAudio in types, videoTranscode)
    }

    private fun expectsPicture(item: AVPlayerItem): Boolean {
        val info = playback?.info
        val isVideoTranscode = info?.isOrigin == false && info.kind == PlayableMediaKind.Video
        return when (trackLayout(item, isVideoTranscode)) {
            PlaybackTrackLayout.VIDEO -> true
            PlaybackTrackLayout.AUDIO_ONLY -> false
            PlaybackTrackLayout.UNKNOWN -> info?.kind == PlayableMediaKind.Video || wrappedUrl?.isHls == true || activeTitle.isPlayableVideo()
        }
    }

    private fun stillShowing(current: Showing, ticket: Long): Boolean =
        showing === current && ticket == generation &&
            activeSessionClient?.account == services.clientManager.currentClient.value?.account

    private fun playbackFailed(current: Showing, message: String) {
        IosPlaying.on = false
        current.player.pause()
        val own = current.own
        if (own != null) own.unplayable(message) else presentPlaybackError(message)
    }

    private fun connectionTimeoutText(): String =
        tr("连接超时，请检查网络后重试", "Connection timed out. Check the network and retry.", "接続がタイムアウトしました", "연결 시간이 초과되었습니다", "連線逾時，請檢查網路後重試")

    private fun failureText(failure: IosPlaybackFailure): String = when (failure) {
        IosPlaybackFailure.FORMAT -> tr("设备无法解码此视频", "This device cannot decode the video", "この端末では動画をデコードできません", "이 기기에서 동영상을 디코딩할 수 없습니다", "裝置無法解碼此影片")
        IosPlaybackFailure.UNREADABLE -> tr("设备无法读取这个媒体文件", "This device cannot read the media file", "この端末ではメディアを読み取れません", "이 기기에서 미디어 파일을 읽을 수 없습니다", "裝置無法讀取這個媒體檔案")
        IosPlaybackFailure.AUTHORIZATION -> tr("播放地址已失效或没有访问权限", "Playback link expired or access was denied", "再生リンクの期限切れ、またはアクセス権限がありません", "재생 링크가 만료되었거나 접근 권한이 없습니다", "播放網址已失效或沒有存取權限")
        IosPlaybackFailure.NETWORK -> tr("无法读取播放数据，请检查网络后重试", "Could not read playback data. Check the network and retry.", "再生データを読み込めません", "재생 데이터를 읽을 수 없습니다", "無法讀取播放資料，請檢查網路後重試")
        IosPlaybackFailure.UNKNOWN -> tr("无法播放此文件", "Unable to play this file", "このファイルを再生できません", "이 파일을 재생할 수 없습니다", "無法播放此檔案")
    }

    private fun launchQualityChange(block: suspend () -> Unit) {
        qualityJob?.cancel()
        qualityJob = scope.launch(Dispatchers.Main) {
            qualityTurn.withLock { block() }
        }
    }

    private fun recoverTranscode(current: Showing, ticket: Long, failure: IosPlaybackFailure) {
        failedQualities += quality
        val resume = resumeSnapshot(current, afterFailure = true)
        launchQualityChange {
            if (!stillShowing(current, ticket)) return@launchQualityChange
            if (!externalActive && !pipActive) {
                if (!triedPreferredCompatibility && startLocalCompatibility(current, ticket, resume)) return@launchQualityChange
                val path = activeLocalPath
                val request = activeRequest
                if (current.own == null && path != null && request != null && canUseOwn()) {
                    val retry = VideoPlayerRequest(request.fileId, request.fileName, path, request.playlist, resume.position)
                    start(retry, system = false, compatibilityResume = resume)
                    return@launchQualityChange
                }
            }
            if (activeFileId.isBlank() || externalActive || pipActive) {
                playbackFailed(current, failureText(failure))
                return@launchQualityChange
            }
            val available = withTimeoutOrNull(QUALITY_TIMEOUT_MS) { knownQualities(activeFileId) }
            if (!stillShowing(current, ticket)) return@launchQualityChange
            if (available == null) {
                playbackFailed(current, tr("源文件播放失败，未能查询网盘转码", "Source failed and cloud qualities could not be fetched", "変換画質を取得できません", "클라우드 화질을 가져올 수 없습니다", "來源檔案播放失敗，未能查詢網盤轉碼"))
                return@launchQualityChange
            }
            val cap = ViewerMode.data?.settings?.flow?.value?.quality ?: 0
            val alternatives = recoveryTranscodes(available, cap, failedQualities, 2 - recoveryAttempts)
            for (name in alternatives) {
                failedQualities += name
                recoveryAttempts++
                if (changeSource(current, ticket, name, resume, restoreOnFailure = false)) {
                    current.own?.tell(tr("已改放 $name", "Playing $name instead", "$name で再生します", "$name(으)로 재생합니다", "已改放 $name"))
                    return@launchQualityChange
                }
                if (!stillShowing(current, ticket)) return@launchQualityChange
            }
            if (!triedPreferredCompatibility && startCloudCompatibility(current, ticket, resume)) return@launchQualityChange
            val message = if (available.none { cap <= 0 || it.height in 1..cap }) {
                tr("源文件播放失败，网盘没有符合当前清晰度设置的转码", "Source failed and no cloud quality matches the setting", "指定画質の変換版がありません", "설정에 맞는 변환본이 없습니다", "來源檔案播放失敗，網盤沒有符合目前畫質設定的轉碼")
            } else {
                tr("源文件和已尝试的网盘转码均无法播放", "The source and the cloud qualities tried could not play", "原本と変換版を再生できません", "원본과 변환본을 재생할 수 없습니다", "來源檔案和已嘗試的網盤轉碼均無法播放")
            }
            playbackFailed(current, message)
        }
    }

    private suspend fun startLocalCompatibility(
        current: Showing, ticket: Long, resume: ResumeSnapshot, verifyBeforeSwitch: Boolean = false,
        restoreNativeOnFailure: Boolean = true,
    ): Boolean {
        val path = activeLocalPath ?: return false
        val screen = current.own ?: return false
        if (verifyBeforeSwitch) flushActiveProgress(urgent = false, triggerFlush = false)
        if (!screen.playLocalCompatibility(path, resume.position, resume.playing, resume.rate)) return false
        if (verifyBeforeSwitch && !confirmCompatibility(current, screen, ticket, resume, restoreNativeOnFailure)) return false
        beginCompatibility(current, screen, ticket, stream = null)
        return true
    }

    private suspend fun startCloudCompatibility(
        current: Showing, ticket: Long, resume: ResumeSnapshot, verifyBeforeSwitch: Boolean = false,
        restoreNativeOnFailure: Boolean = true,
    ): Boolean {
        val screen = current.own ?: return false
        if (activeFileId.isBlank()) return false
        val existing = playback?.takeIf { it.info.isOrigin && it.proxyUrl != null }
        val candidate = existing ?: prepareExactQuality(activeFileId, "", resume.position) ?: return false
        var adopted = false
        try {
            val proxy = candidate.proxyUrl ?: return false
            if (!stillShowing(current, ticket) || externalActive || pipActive) return false
            if (verifyBeforeSwitch) flushActiveProgress(urgent = false, triggerFlush = false)
            if (!screen.playCloudCompatibility(proxy, resume.position, resume.playing, resume.rate)) return false
            if (verifyBeforeSwitch && !confirmCompatibility(current, screen, ticket, resume, restoreNativeOnFailure)) return false
            adopted = true
            beginCompatibility(current, screen, ticket, stream = candidate)
            return true
        } finally {
            if (!adopted && candidate !== existing) candidate.close()
        }
    }

    private suspend fun confirmCompatibility(
        current: Showing, screen: IosPlayerScreen, ticket: Long, resume: ResumeSnapshot,
        restoreNativeOnFailure: Boolean,
    ): Boolean {
        monitorJob?.cancel()
        monitorJob = null
        checkingQuality = true
        var confirmed = false
        try {
            withTimeoutOrNull(COMPATIBILITY_SWITCH_TIMEOUT_MS) {
                while (stillShowing(current, ticket) && screen.compatibilityState == IosCompatibilityState.OPENING) {
                    delay(READY_POLL_MS)
                }
            }
            confirmed = stillShowing(current, ticket) && !externalActive && !pipActive && screen.pictureReady &&
                (screen.compatibilityState == IosCompatibilityState.PLAYING || screen.compatibilityState == IosCompatibilityState.PAUSED)
            return confirmed
        } finally {
            checkingQuality = false
            if (!confirmed && stillShowing(current, ticket)) {
                screen.cancelCompatibility()
                if (restoreNativeOnFailure) {
                    stopMonitoring()
                    resumeAtRate(current.player, resume.playing, resume.rate)
                    current.player.currentItem?.let { startMonitoring(current, it, ticket) }
                }
            }
        }
    }

    private fun beginCompatibility(current: Showing, screen: IosPlayerScreen, ticket: Long, stream: PreparedPlayback?) {
        current.player.replaceCurrentItemWithPlayerItem(null)
        wrappedUrl?.close()
        wrappedUrl = null
        if (playback !== stream) playback?.close()
        playback = stream
        if (subtitleOverlay?.hasExternal == true) screen.disableCompatibilitySubtitles()
        screen.applyCompatibilitySubtitleDelay(activeSubtitleDelayMs)
        sessionDelegate?.detach()
        sessionDelegate = null
        pendingInitialSeekMs = 0L
        screen.tell(tr("切换到兼容播放", "Using compatibility playback", "互換再生に切り替えます", "호환 재생으로 전환합니다", "切換到相容播放"))

        monitorJob?.cancel()
        monitorJob = scope.launch(Dispatchers.Main.immediate) {
            var last = IosCompatibilityState.OPENING
            var savedAt = TimeSource.Monotonic.markNow()
            while (stillShowing(current, ticket)) {
                val state = screen.compatibilityState
                subtitleOverlay?.refresh()
                IosPlaying.on = state == IosCompatibilityState.PLAYING
                if (state != last) stream?.updateIntent {
                    val service = when (state) {
                        IosCompatibilityState.OPENING -> ServiceIntent.WAITING
                        IosCompatibilityState.PLAYING -> ServiceIntent.PLAYING
                        else -> ServiceIntent.PAUSED
                    }
                    it.copy(service = service)
                }
                if (state == IosCompatibilityState.FAILED) {
                    stream?.close()
                    playback = null
                    playbackFailed(current, compatibilityFailureText())
                    return@launch
                }
                if (state != last && (state == IosCompatibilityState.PAUSED || state == IosCompatibilityState.ENDED)) {
                    flushActiveProgress(urgent = true, triggerFlush = false)
                    if (state == IosCompatibilityState.ENDED && !checkingQuality && ViewerMode.data?.settings?.flow?.value?.playNext == true) {
                        playAdjacent(1)
                    }
                }
                if (state == IosCompatibilityState.PLAYING && savedAt.elapsedNow().inWholeMilliseconds >= PERIODIC_PERSIST_INTERVAL_MS) {
                    savedAt = TimeSource.Monotonic.markNow()
                    flushActiveProgress(urgent = false, triggerFlush = false)
                }
                last = state
                delay(250)
            }
        }
    }

    private fun compatibilityFailureText(): String =
        tr("兼容引擎也无法播放这个文件", "Compatibility playback could not open this file", "互換再生でもこのファイルを開けません", "호환 재생에서도 이 파일을 열 수 없습니다", "相容引擎也無法播放這個檔案")

    // --- 清晰度 ---

    /** 这个视频有哪几档转码；问不到为 null，下次再问。 */
    private suspend fun knownQualities(fileId: String): List<Transcode>? {
        qualities?.let { return it }
        if (fileId.isBlank()) return null
        val info = playback?.info?.takeIf { it.availableVariants.isNotEmpty() } ?: services.mediaRepository.prepareMedia(fileId).getOrNull() ?: return null
        val found = info.transcodes()
        if (fileId == activeFileId) qualities = found
        return found
    }

    private fun switchQuality(current: Showing, ticket: Long, name: String) {
        val label = name.ifEmpty { originalName() }
        launchQualityChange {
            if (!stillShowing(current, ticket)) return@launchQualityChange
            current.own?.tell(tr("正在换成 $label", "Switching to $label", "$label に切り替え中", "${label}(으)로 바꾸는 중", "正在換成 $label"))
            val changed = changeSource(current, ticket, name)
            if (!stillShowing(current, ticket)) return@launchQualityChange
            if (changed) {
                failedQualities.clear()
                recoveryAttempts = 0
            } else {
                current.own?.tell(tr("没换成，还是原来的", "Could not switch", "切り替えできませんでした", "바꾸지 못했습니다", "沒換成，還是原來的"))
            }
        }
    }

    private class ResumeSnapshot(val position: Long, val playing: Boolean, val rate: Float)

    private fun resumeSnapshot(current: Showing, afterFailure: Boolean = false): ResumeSnapshot {
        val player = current.player
        val seconds = CMTimeGetSeconds(player.currentTime())
        val position = when {
            pendingInitialSeekMs > 0L -> pendingInitialSeekMs
            seconds.isFinite() && seconds > 0 -> (seconds * 1_000.0).roundToLong()
            afterFailure && everPlayed -> lastPlaybackPosition
            else -> startHintMs
        }
        val playing = if (pendingInitialSeekMs > 0L) playAfterSeek else
            player.timeControlStatus != AVPlayerTimeControlStatusPaused || afterFailure && (wasPlaying || !everPlayed)
        val rate = player.rate.takeIf { it > 0f } ?: lastPlaybackRate
        return ResumeSnapshot(position, playing, rate)
    }

    private fun resumeAtRate(player: AVPlayer, playing: Boolean, rate: Float) {
        if (!playing) return player.pause()
        player.play()
        if (rate != 1f) player.rate = rate
    }

    private fun PreparedPlayback.sourceUrl(): String? = (proxyUrl ?: info.currentUrl).takeIf { it.isNotBlank() }

    private suspend fun prepareExactQuality(fileId: String, name: String, position: Long): PreparedPlayback? {
        var received: PreparedPlayback? = null
        try {
            val prepared = withTimeoutOrNull(QUALITY_TIMEOUT_MS) {
                services.mediaRepository.preparePlayback(
                    fileId,
                    preferredResolution = name.ifEmpty { ORIGINAL_QUALITY },
                    startPositionMillis = position,
                    fastPlayback = fastPlaybackEnabled(),
                )
                    .logFailure(TAG, "Failed to prepare requested playback quality").getOrNull()
                    ?.also { received = it }
            } ?: return null
            val matching = if (name.isEmpty()) prepared.info.isOrigin else !prepared.info.isOrigin && prepared.info.transcodeName == name
            if (!matching || prepared.sourceUrl() == null) return null
            received = null
            return prepared
        } finally {
            received?.close()
        }
    }

    /** 保留原来的播放租约，确认候选源能播放以后再换清晰度和释放旧源。 */
    private suspend fun changeSource(
        current: Showing,
        ticket: Long,
        name: String,
        recoveryPosition: ResumeSnapshot? = null,
        restoreOnFailure: Boolean = true,
        fromCompatibility: Boolean = false,
    ): Boolean {
        val request = activeRequest ?: return false
        val fileId = activeFileId
        val local = activeLocalPath.takeIf { fromCompatibility }
        if (fileId.isBlank() && local == null) return false
        var prepared: PreparedPlayback? = null
        var bridge: WrappedAvPlayerUrl? = null
        try {
            val direct = if (local != null) NSURL.fileURLWithPath(local)
                else if (name.isEmpty()) quickLink(activeSessionClient, request) else null
            if (direct == null) {
                val position = recoveryPosition?.position ?: resumeSnapshot(current).position
                val made = prepareExactQuality(fileId, name, position) ?: return false
                prepared = made
                val raw = made.sourceUrl() ?: return false
                bridge = IosAvPlayerMediaBridge.Shared.wrap(
                    url = raw,
                    durationSeconds = made.info.durationSeconds.takeIf { it > 0L } ?: DEFAULT_HLS_DURATION_SECONDS,
                    forceHlsTs = !made.info.isOrigin,
                )
            }
            val url = direct ?: bridge?.let { NSURL.URLWithString(it.playbackUrl) } ?: return false
            if (!stillShowing(current, ticket) || externalActive || pipActive) return false
            val player = current.player
            val screen = current.own
            if (fromCompatibility && screen?.compatibilityState !in setOf(IosCompatibilityState.PLAYING, IosCompatibilityState.PAUSED)) return false
            val oldItem = player.currentItem
            if (oldItem == null && !fromCompatibility) return false
            var resume = recoveryPosition ?: resumeSnapshot(current)
            val asset = if (direct != null) directAsset(url, activeTitle) else AVURLAsset.URLAssetWithURL(url, options = null)
            val candidate = AVPlayerItem.playerItemWithAsset(asset)
            val muted = player.muted

            if (recoveryPosition == null) flushActiveProgress(urgent = false, triggerFlush = false)
            backing?.cancel()
            backing = null
            backingTries = 0
            if (!fromCompatibility) stopMonitoring()
            checkingQuality = true
            player.pause()
            player.muted = true
            player.replaceCurrentItemWithPlayerItem(candidate)
            if (fromCompatibility) screen?.setNativeProbe(true)
            var committed = false
            try {
                val candidateInfo = prepared?.info
                val videoTranscode = candidateInfo?.isOrigin == false && candidateInfo.kind == PlayableMediaKind.Video
                val usable = verifyCandidate(current, candidate, resume, prepared, videoTranscode, fromCompatibility)
                if (!usable || !stillShowing(current, ticket) || externalActive || pipActive) return false
                if (fromCompatibility && screen != null) {
                    val latest = ResumeSnapshot(screen.positionMs, screen.playing, screen.playbackRate)
                    if (kotlin.math.abs(latest.position - resume.position) > 250 &&
                        withTimeoutOrNull(QUALITY_TIMEOUT_MS) { seekCandidate(player, latest.position) } != true
                    ) return false
                    if (!stillShowing(current, ticket)) return false
                    resume = latest
                }
                val before = playback
                val beforeUrl = wrappedUrl
                playback = prepared
                wrappedUrl = bridge
                prepared = null
                bridge = null
                quality = name
                proxiedUrl = url.takeIf { direct == null }
                directUrl = direct ?: playback?.info?.let(::airPlayUrl)
                preferDirect = direct != null
                usingDirect = direct != null
                pendingInitialSeekMs = 0L
                subtitlesAutoSelected = false
                speed.reset()
                if (fromCompatibility && screen != null) {
                    stopMonitoring()
                    player.volume = screen.volume
                    screen.cancelCompatibility()
                    if (subtitleOverlay?.hasExternal == true) hideEmbeddedSubtitle(candidate)
                }
                committed = true
                beforeUrl?.close()
                before?.close()
                current.own?.clearPlaybackFailure()
                current.own?.refresh()
                return true
            } finally {
                if (showing === current && ticket == generation && player.currentItem == candidate) {
                    player.muted = muted
                    checkingQuality = false
                    if (committed) {
                        resumeAtRate(player, resume.playing, resume.rate)
                        startMonitoring(current, candidate, ticket)
                    } else {
                        player.pause()
                        player.replaceCurrentItemWithPlayerItem(oldItem)
                        if (fromCompatibility) {
                            screen?.setNativeProbe(false)
                        } else if (oldItem != null && (restoreOnFailure || !currentCoroutineContext().isActive) && stillShowing(current, ticket)) {
                            pendingInitialSeekMs = resume.position
                            playAfterSeek = resume.playing
                            playAfterSeekRate = resume.rate
                            subtitlesAutoSelected = false
                            startMonitoring(current, oldItem, ticket)
                            if (resume.position <= 0L) resumeAtRate(player, resume.playing, resume.rate)
                        }
                    }
                } else {
                    player.muted = muted
                }
            }
        } finally {
            bridge?.close()
            prepared?.close()
        }
    }

    private suspend fun verifyCandidate(
        current: Showing,
        item: AVPlayerItem,
        resume: ResumeSnapshot,
        prepared: PreparedPlayback?,
        videoTranscode: Boolean,
        nativePictureOnly: Boolean,
    ): Boolean {
        val player = current.player
        return withTimeoutOrNull(QUALITY_TIMEOUT_MS) {
            while (item.status == AVPlayerItemStatusUnknown) delay(READY_POLL_MS)
            if (item.status != AVPlayerItemStatusReadyToPlay) return@withTimeoutOrNull false
            if (resume.position > 0L && !seekCandidate(player, resume.position)) return@withTimeoutOrNull false
            player.play()
            var previousPosition: Double? = null
            while (item.status == AVPlayerItemStatusReadyToPlay) {
                val audioOnly = trackLayout(item, videoTranscode) == PlaybackTrackLayout.AUDIO_ONLY
                if (nativePictureOnly && audioOnly) return@withTimeoutOrNull false
                val position = if ((audioOnly || nativePictureOnly) && player.timeControlStatus == AVPlayerTimeControlStatusPlaying) {
                    CMTimeGetSeconds(player.currentTime()).takeIf { it.isFinite() }
                } else null
                val advancing = position != null && previousPosition?.let { position > it } == true
                previousPosition = position
                val confirmed = if (audioOnly) advancing
                    else if (nativePictureOnly) current.own?.nativePictureReady == true && advancing
                    else pictureReady(current) == true
                if (confirmed) {
                    if (!resume.playing) {
                        player.pause()
                        if (!seekCandidate(player, resume.position)) return@withTimeoutOrNull false
                    }
                    return@withTimeoutOrNull true
                }
                if (!audioOnly && undecodable(item)) return@withTimeoutOrNull false
                if (prepared?.isReactivating?.value == true) return@withTimeoutOrNull false
                delay(READY_POLL_MS)
            }
            false
        } == true
    }

    private suspend fun seekCandidate(player: AVPlayer, position: Long): Boolean =
        suspendCancellableCoroutine { waiting ->
            val tolerance = kCMTimeZero.readValue()
            player.seekToTime(CMTimeMake(position, 1_000), toleranceBefore = tolerance, toleranceAfter = tolerance) { ok ->
                if (waiting.isActive) waiting.resume(ok)
            }
        }

    private fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
        val center = NSNotificationCenter.defaultCenter
        activeObservers.forEach { center.removeObserver(it) }
        activeObservers.clear()
    }

    private fun startMonitoring(current: Showing, item: AVPlayerItem, ticket: Long) {
        attachSessionObservers(current, item, ticket)
        monitorJob = scope.launch {
            monitorPlaybackLoop(current, item, ticket, logFile(activeFileId, activeTitle))
        }
    }

    private fun originalName(): String = tr("原画", "Original", "オリジナル", "원본", "原畫")

    // --- 播放队列：上一个下一个 ---

    private fun adjacent(step: Int): FileStat? {
        val index = mediaQueue.indexOfFirst { it.id == activeFileId }
        return if (index < 0) null else mediaQueue.getOrNull(index + step)
    }

    private fun playAdjacent(step: Int) {
        play(adjacent(step) ?: return)
    }

    /** 放起来了：把列表里下一个的链接先取好，接着放时少等一下。选了默认清晰度的不走快链接，不取。 */
    private fun prefetchNext() {
        val next = adjacent(1) ?: return
        val client = services.clientManager.currentClient.value ?: return
        if ((ViewerMode.data?.settings?.flow?.value?.quality ?: 0) != 0) return
        scope.launch(Dispatchers.Main.immediate) { quickLink(client, VideoPlayerRequest(next.id, next.name, localPath = null)) }
    }

    private fun play(target: FileStat) {
        val queue = activePlaylist.ifEmpty { mediaQueue }
        keepAwakeBriefly()
        open(VideoPlayerRequest(target.id, target.name, localPath = null, playlist = queue))
    }

    /** 锁屏时换下一个，中间有几秒没有声音：请系统别在这时把应用停掉。 */
    private fun keepAwakeBriefly() {
        val application = UIApplication.sharedApplication
        var task = UIBackgroundTaskInvalid
        val finish = {
            if (task != UIBackgroundTaskInvalid) {
                application.endBackgroundTask(task)
                task = UIBackgroundTaskInvalid
            }
        }
        task = application.beginBackgroundTaskWithExpirationHandler { finish() }
        scope.launch(Dispatchers.Main.immediate) {
            delay(ADJACENT_BACKGROUND_MS)
            finish()
        }
    }

    private fun artworkUrl(fileId: String): String? =
        (services.driveRepository.knownFile(fileId) ?: mediaQueue.firstOrNull { it.id == fileId })?.thumbnailLink?.takeIf { it.isNotBlank() }
            ?.let { resolveThumbnailModelForClarity(it, ThumbnailClarity.HIGH) as? String }

    // --- 投屏 ---

    /** 平时走本机地址，接收端取不到；投出去时换成网盘直链。转码流和它放不了的格式没有直链可换。 */
    private fun airPlayUrl(info: PlayableMediaInfo): NSURL? {
        if (!info.isOrigin || !info.currentUrl.startsWith("https://")) return null
        if (info.name.substringAfterLast('.', "").lowercase() !in AIRPLAY_EXTENSIONS) return null
        return NSURL.URLWithString(info.currentUrl)
    }

    private class AirPlaySource(
        val url: NSURL,
        val bridge: IosAvPlayerMediaBridge,
        val playback: PreparedPlayback,
        val hasSubtitle: Boolean,
    ) : AutoCloseable {
        override fun close() {
            bridge.close()
            playback.close()
        }
    }

    private suspend fun prepareAirPlaySource(current: Showing, ticket: Long): AirPlaySource? {
        val network = sessionDelegate?.airPlayNetwork() ?: return null
        val fileId = activeFileId.takeIf { it.isNotBlank() } ?: return null
        val name = playback?.info?.transcodeName
            ?: withTimeoutOrNull(QUALITY_TIMEOUT_MS) { knownQualities(fileId)?.firstOrNull()?.name }
            ?: return null
        val position = resumeSnapshot(current, afterFailure = true).position
        val made = prepareExactQuality(fileId, name, position) ?: return null
        var bridge: IosAvPlayerMediaBridge? = null
        var transferred = false
        try {
            val upstream = made.proxyUrl ?: return null
            val duration = made.info.durationSeconds.takeIf { it > 0 } ?: (activeDurationMs / 1000).takeIf { it > 0 } ?: return null
            if (!stillShowing(current, ticket) || !externalActive) return null
            val subtitles = subtitleOverlay?.selectedCues?.cues
            val relay = IosAvPlayerMediaBridge(bindAddress = network.address, lanMask = network.mask)
            bridge = relay
            val bandwidth = (made.estimatedBytesPerSecond ?: 1_000_000L).coerceAtMost(100_000_000L) * 8
            val wrapped = relay.wrapAirPlayTs(upstream, duration, bandwidth, subtitles, activeSubtitleDelayMs)
            val url = NSURL.URLWithString(wrapped.playbackUrl) ?: return null
            transferred = true
            return AirPlaySource(url, relay, made, subtitles != null)
        } finally {
            if (!transferred) {
                bridge?.close()
                made.close()
            }
        }
    }

    private fun onExternalPlayback(active: Boolean, current: Showing, ticket: Long, forceTranscode: Boolean = false) {
        externalJob?.cancel()
        externalJob = scope.launch(Dispatchers.Main.immediate) {
            if (active) externalActive = true
            // 换地址的那一下系统会短暂报“没在投”，收回来要等一等再信
            if (!active) delay(EXTERNAL_RETURN_DELAY_MS)
            externalActive = active
            if (!stillShowing(current, ticket) || active && airPlaySource != null) return@launch
            qualityJob?.cancelAndJoin()
            qualityTurn.withLock {
                if (!stillShowing(current, ticket)) return@withLock
                if (!active) {
                    airPlayTriedTranscode = false
                    val old = airPlaySource
                    val local = (if (preferDirect) directUrl else proxiedUrl) ?: directUrl ?: return@withLock
                    if (old != null || usingDirect != preferDirect) {
                        airPlaySource = null
                        usingDirect = preferDirect
                        replaceItem(current, local, ticket)
                        old?.close()
                    }
                    return@withLock
                }
                val wantsSubtitle = subtitleOverlay?.selectedCues != null
                if (!airPlayTriedTranscode && (forceTranscode || directUrl == null || wantsSubtitle)) {
                    airPlayTriedTranscode = true
                    val alternate = try {
                        prepareAirPlaySource(current, ticket)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        PikoLog.w(TAG, "Could not prepare the AirPlay relay: ${e::class.simpleName}")
                        null
                    }
                    if (alternate != null) {
                        if (!stillShowing(current, ticket) || !externalActive) {
                            alternate.close()
                            return@withLock
                        }
                        airPlaySource = alternate
                        usingDirect = false
                        replaceItem(current, alternate.url, ticket)
                        return@withLock
                    }
                }
                if (forceTranscode) {
                    playbackFailed(current, "AirPlay 无法播放原画，也未找到可投屏的转码。")
                } else if (directUrl == null) {
                    current.own?.tell("未找到可用于 AirPlay 的网盘转码，请确认设备在同一局域网。")
                } else if (!usingDirect) {
                    usingDirect = true
                    replaceItem(current, checkNotNull(directUrl), ticket)
                }
            }
        }
    }

    private fun replaceItem(current: Showing, url: NSURL, ticket: Long) {
        val avPlayer = current.player
        flushActiveProgress(urgent = false, triggerFlush = false)
        val resume = resumeSnapshot(current, afterFailure = avPlayer.currentItem?.status == AVPlayerItemStatusFailed)
        val item = AVPlayerItem.playerItemWithAsset(if (usingDirect) directAsset(url, activeTitle) else AVURLAsset.URLAssetWithURL(url, options = null))
        stopMonitoring()
        subtitlesAutoSelected = false
        pendingInitialSeekMs = resume.position
        playAfterSeek = resume.playing
        playAfterSeekRate = resume.rate
        avPlayer.replaceCurrentItemWithPlayerItem(item)
        PikoLog.d(TAG, "Switched AVPlayer source (direct=$usingDirect): ${logFile(activeFileId, activeTitle)}")
        startMonitoring(current, item, ticket)
        if (resume.position <= 0L) resumeAtRate(avPlayer, resume.playing, resume.rate)
    }

    private inner class PlaybackSessionHost(
        private val mine: Showing,
        private val ticket: Long,
    ) : IosPlaybackSessionHost {
        private val current: Boolean get() = showing === mine && ticket == generation

        override val hasNext: Boolean get() = current && adjacent(1) != null
        override val hasPrevious: Boolean get() = current && adjacent(-1) != null

        override fun playNext() {
            if (current) playAdjacent(1)
        }

        override fun playPrevious() {
            if (current) playAdjacent(-1)
        }

        override fun externalPlayback(active: Boolean) {
            if (current) onExternalPlayback(active, mine, ticket)
        }
    }

    /** 自绘界面用的那一面：列表、字幕、手势。换了片子以后旧的什么都不做。 */
    private inner class OwnHost(
        private val mine: Showing,
        private val screen: IosPlayerScreen,
        private val ticket: Long,
        override val fastRate: Float,
    ) : IosPlayerHost, PlayerTouchSink {
        private val current: Boolean get() = showing === mine && ticket == generation
        private val touch = PlayerTouch(this).also { it.config = services.preferences.currentSnapshot.playerLayout.gestures }

        override val name: String = activeTitle.substringBeforeLast('.').ifBlank { activeTitle }

        override val hasNext: Boolean get() = current && adjacent(1) != null
        override val hasPrevious: Boolean get() = current && adjacent(-1) != null
        override val unifiedControls: Boolean
            get() = platform?.usesIosProfile == true && ViewerMode.active && ViewerMode.data?.settings?.unifiedUi == true
        override val skipSeconds: Int get() = services.preferences.currentSnapshot.playerLayout.effectiveDoubleTapSeekSeconds

        // 本机转出来的分段流取不了单张画面
        override val previewAllowed: Boolean
            get() = current && screen.compatibilityState == IosCompatibilityState.INACTIVE && wrappedUrl?.isHls != true &&
                ViewerMode.data?.let { it.settings.flow.value.scrubPreview && it.onWifi } == true

        override fun playNext() {
            if (current) playAdjacent(1)
        }

        override fun playPrevious() {
            if (current) playAdjacent(-1)
        }

        override val castFileId: String?
            get() = activeFileId.takeIf {
                stillShowing(mine, ticket) && activeSessionClient != null &&
                    activeSessionClient === services.clientManager.currentClient.value &&
                    it.matches(Regex("[A-Za-z0-9_-]{1,128}"))
            }
        override val queueCount: Int get() = if (current) mediaQueue.size else 0
        override val queueIndex: Int get() = if (current) mediaQueue.indexOfFirst { it.id == activeFileId } else -1
        override fun queueName(index: Int): String = mediaQueue.getOrNull(index)?.name?.let { it.substringBeforeLast('.').ifBlank { it } }.orEmpty()
        override fun queuePicture(index: Int): String? = mediaQueue.getOrNull(index)?.let { artworkUrl(it.id) }

        override fun playAt(index: Int) {
            if (current && index != queueIndex) mediaQueue.getOrNull(index)?.let { play(it) }
        }

        override fun dlnaSources(index: Int, reply: IosDlnaReply) {
            val file = if (current) mediaQueue.getOrNull(index) else null
            if (file == null) return reply.done(emptyList())
            val account = services.clientManager.currentClient.value ?: return reply.done(emptyList())
            scope.launch(Dispatchers.Main.immediate) {
                try {
                    val info = withTimeoutOrNull(QUALITY_TIMEOUT_MS) {
                        services.mediaRepository.prepareMedia(file.id, ORIGINAL_QUALITY).getOrNull()
                    }
                    if (!current || account !== services.clientManager.currentClient.value || info == null) {
                        return@launch reply.done(emptyList())
                    }
                    val sources = buildList<IosDlnaSource> {
                        if (info.isOrigin && info.currentUrl.startsWith("https://")) {
                            val mime = when (file.name.substringAfterLast('.').lowercase()) {
                                "mp4", "m4v" -> "video/mp4"
                                "mov" -> "video/quicktime"
                                "mkv" -> "video/x-matroska"
                                "ts", "m2ts", "mts" -> "video/mp2t"
                                "webm" -> "video/webm"
                                "avi" -> "video/x-msvideo"
                                else -> "application/octet-stream"
                            }
                            add(IosDlnaSource(info.currentUrl, mime))
                        }
                        info.availableVariants.filter {
                            !it.isOrigin && it.video != null && it.link.url.startsWith("https://")
                        }.maxByOrNull { it.video?.height ?: 0 }?.let { variant ->
                            val url = variant.link.url
                            val mime = when (url.substringBefore('?').substringAfterLast('.').lowercase()) {
                                "m3u8" -> "application/vnd.apple.mpegurl"
                                "mp4" -> "video/mp4"
                                else -> "video/mp2t"
                            }
                            if (none { it.url == url }) add(IosDlnaSource(url, mime))
                        }
                    }
                    reply.done(sources)
                } catch (e: CancellationException) {
                    reply.done(emptyList())
                    throw e
                } catch (e: Exception) {
                    reply.done(emptyList())
                }
            }
        }

        override val qualityName: String get() = if (current) quality.ifEmpty { originalName() } else ""

        override fun loadQualities(reply: IosPlayerReply) {
            if (!current) return reply.done(false)
            scope.launch(Dispatchers.Main.immediate) {
                val found = try {
                    knownQualities(activeFileId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    reply.done(false)
                    throw e
                }
                reply.done(current && found != null)
            }
        }

        private val choices: List<Transcode> get() = if (current) qualities.orEmpty() else emptyList()
        override val qualityCount: Int get() = if (current) 1 + choices.size else 0
        override val qualityIndex: Int get() = if (quality.isEmpty()) 0 else choices.indexOfFirst { it.name == quality }.let { if (it < 0) -1 else it + 1 }
        override fun qualityTitle(index: Int): String = if (index == 0) originalName() else choices.getOrNull(index - 1)?.name.orEmpty()

        override fun chooseQuality(index: Int) {
            if (!current || index == qualityIndex) return
            switchQuality(mine, ticket, if (index == 0) "" else choices.getOrNull(index - 1)?.name ?: return)
        }

        private val usual: Int get() = ViewerMode.data?.settings?.flow?.value?.quality ?: 0
        override val usualQualityCount: Int get() = QUALITIES.size
        override val usualQualityIndex: Int get() = QUALITIES.indexOf(usual)
        override fun usualQualityTitle(index: Int): String = QUALITIES.getOrNull(index)?.let(::qualityLabel).orEmpty()

        override fun chooseUsualQuality(index: Int) {
            val wanted = QUALITIES.getOrNull(index) ?: return
            ViewerMode.data?.settings?.change { it.copy(quality = wanted) }
        }

        private val subtitles: IosSubtitleOverlay? get() = if (current) subtitleOverlay else null
        private val subtitleStyle get() = services.preferences.currentSnapshot.subtitleStyle
        override val onlineSubtitles: IosOnlineSubtitles? get() = if (current) online else null
        override val subtitleCount: Int get() = subtitles?.titles?.size ?: 0
        override val subtitleIndex: Int get() = subtitles?.selectedIndex ?: -1
        override fun subtitleName(index: Int): String = subtitles?.titles?.getOrNull(index).orEmpty()

        override fun chooseSubtitle(index: Int) {
            if (current) online?.userChoice()
            subtitles?.choose(index)
        }

        override val subtitleSize: Int get() = subtitleStyle.fontSize
        override val subtitlePosition: Int get() = subtitleStyle.position
        override val subtitleShade: Int get() = subtitleStyle.let { if (it.showBackground) it.backgroundOpacity else 0 }
        override val subtitleDelayMs: Int get() = if (current) activeSubtitleDelayMs else 0

        override fun changeSubtitles(size: Int, position: Int, shade: Int, delayMs: Int) {
            if (!current) return
            val before = subtitleStyle
            val style = before.copy(
                fontSize = size,
                position = position,
                showBackground = shade > 0,
                backgroundOpacity = if (shade > 0) shade else before.backgroundOpacity,
            ).sanitize()
            activeSubtitleDelayMs = delayMs
            subtitles?.delayMs = delayMs
            screen.applyCompatibilitySubtitleDelay(delayMs)
            subtitles?.restyle(style)
            if (style != before) scope.launch { services.preferences.setSubtitleStylePrefs(style) }
        }

        override fun resetSubtitles() {
            if (!current) return
            val style = SubtitleStylePrefs.DEFAULT
            activeSubtitleDelayMs = 0
            subtitles?.delayMs = 0
            screen.applyCompatibilitySubtitleDelay(0)
            subtitles?.restyle(style)
            scope.launch { services.preferences.setSubtitleStylePrefs(style) }
        }

        // --- 手势开关 ---

        private val gestures = listOf<Triple<String, (PlayerGestureConfig) -> Boolean, (PlayerGestureConfig, Boolean) -> PlayerGestureConfig>>(
            Triple(tr("双击两侧快退快进", "Double-tap sides to seek", "両側ダブルタップで移動", "양쪽 두 번 눌러 이동", "雙擊兩側快退快進"), { it.doubleTapSeekEnabled }, { c, on -> c.copy(doubleTapSeekEnabled = on) }),
            Triple(tr("长按快放", "Hold to speed up", "長押しで倍速", "길게 눌러 빠르게", "長按快放"), { it.longPressSpeedEnabled }, { c, on -> c.copy(longPressSpeedEnabled = on) }),
            Triple(tr("横划调进度", "Swipe to seek", "横スワイプで移動", "가로로 밀어 이동", "橫划調進度"), { it.swipeSeekEnabled }, { c, on -> c.copy(swipeSeekEnabled = on) }),
            Triple(tr("划到顶上两角取消", "Cancel in the top corners", "上の角でキャンセル", "위쪽 모서리에서 취소", "划到頂上兩角取消"), { it.swipeSeekCancelZone }, { c, on -> c.copy(swipeSeekCancelZone = on) }),
            Triple(tr("竖划调亮度和音量", "Swipe for brightness and volume", "縦スワイプで明るさと音量", "세로로 밀어 밝기와 음량", "豎划調亮度和音量"), { it.swipeBrightnessVolumeEnabled }, { c, on -> c.copy(swipeBrightnessVolumeEnabled = on) }),
        )

        override val gestureCount: Int get() = gestures.size + 1

        override fun gestureName(index: Int): String =
            gestures.getOrNull(index)?.first ?: tr("进度预览（仅 Wi‑Fi，HLS 不支持）", "Seek preview (Wi‑Fi only, HLS excluded)", "シークプレビュー（Wi‑Fi のみ、HLS 非対応）", "탐색 미리보기(Wi‑Fi 전용, HLS 미지원)", "進度預覽（僅 Wi‑Fi，HLS 不支援）")

        override fun gestureOn(index: Int): Boolean =
            gestures.getOrNull(index)?.second?.invoke(touch.config) ?: (ViewerMode.data?.settings?.flow?.value?.scrubPreview == true)

        override fun changeGesture(index: Int, on: Boolean) {
            val change = gestures.getOrNull(index)?.third
            if (change == null) {
                ViewerMode.data?.settings?.change { it.copy(scrubPreview = on) }
                return
            }
            touch.config = change(touch.config, on)
            scope.launch { services.preferences.setPlayerLayoutPrefs(services.preferences.currentSnapshot.playerLayout.updateGestures { change(it, on) }) }
        }

        override fun orient(mode: Int) {
            if (current) this@PlayerSession.orient(mode)
        }

        override fun pipStarting() {
            OwnPlayer.guard?.step("小窗")
            this@PlayerSession.pipStarting(mine)
        }

        override fun pipFailed() {
            this@PlayerSession.pipFailed(mine)
        }

        override fun pipStopped() {
            this@PlayerSession.pipStopped(mine)
        }

        override fun pipRestore(reply: IosPlayerReply) {
            this@PlayerSession.pipRestore(mine) { reply.done(it) }
        }

        override fun step(word: String) {
            if (current) OwnPlayer.guard?.step(word)
        }

        override fun useSystemPlayer() {
            val request = activeRequest ?: return
            if (current) start(request, system = true)
        }

        private var switchingCompatibility = false

        override val canUseCompatibility: Boolean
            get() = stillShowing(mine, ticket) && !externalActive && !pipActive && !switchingCompatibility &&
                (!checkingQuality || (!everPlayed && !triedPreferredCompatibility)) &&
                screen.compatibilityState == IosCompatibilityState.INACTIVE &&
                (activeLocalPath != null || activeFileId.isNotBlank())

        override fun useCompatibilityPlayer() {
            if (!canUseCompatibility) return
            launchQualityChange {
                if (!canUseCompatibility) return@launchQualityChange
                val resume = resumeSnapshot(mine, afterFailure = !everPlayed)
                // The AVPlayer failure monitor must not replace the user's choice with a transcode.
                switchingCompatibility = true
                monitorJob?.cancel()
                monitorJob = null
                screen.refresh()
                screen.tell("正在切换到兼容播放")
                val switched = try {
                    if (activeLocalPath == null) startCloudCompatibility(mine, ticket, resume, verifyBeforeSwitch = true)
                    else startLocalCompatibility(mine, ticket, resume, verifyBeforeSwitch = true)
                } finally {
                    switchingCompatibility = false
                    if (stillShowing(mine, ticket)) {
                        if (monitorJob == null && screen.compatibilityState == IosCompatibilityState.INACTIVE) {
                            mine.player.currentItem?.let { item ->
                                stopMonitoring()
                                startMonitoring(mine, item, ticket)
                            }
                        }
                        screen.refresh()
                    }
                }
                if (!switched && stillShowing(mine, ticket)) {
                    screen.tell(tr("兼容播放未能打开，已保留当前来源", "Compatibility playback could not open; current source retained",
                        "互換再生を開始できませんでした", "호환 재생을 열 수 없습니다", "相容播放未能開啟，已保留目前來源"))
                }
            }
        }

        override fun useNativePlayback() {
            if (!current || checkingQuality) return
            launchQualityChange {
                if (!current || screen.compatibilityState !in setOf(IosCompatibilityState.PLAYING, IosCompatibilityState.PAUSED)) {
                    return@launchQualityChange
                }
                val candidates = if (activeLocalPath != null) listOf("") else {
                    val cap = ViewerMode.data?.settings?.flow?.value?.quality ?: 0
                    val available = withTimeoutOrNull(QUALITY_TIMEOUT_MS) { knownQualities(activeFileId) }.orEmpty()
                    recoveryTranscodes(available, cap, failedQualities, 2) + ""
                }
                for (source in candidates) {
                    if (!current) return@launchQualityChange
                    val resume = ResumeSnapshot(screen.positionMs, screen.playing, screen.playbackRate)
                    if (changeSource(mine, ticket, source, resume, fromCompatibility = true)) {
                        screen.tell("已切回系统解码，可使用小窗和投屏")
                        return@launchQualityChange
                    }
                }
                if (current) screen.tell("当前没有可用的系统播放源，继续兼容播放")
            }
        }

        override fun openElsewhere() {
            if (!current) return
            val path = activeLocalPath
            val files = platform?.localFiles
            if (path != null && files?.exists(path) == true) {
                files.openExternally(path, isMedia = true)
                return
            }
            val client = activeSessionClient ?: return
            val fileId = activeFileId
            val title = activeTitle
            if (fileId.isBlank()) return
            mine.player.pause()
            scope.launch {
                try {
                    client.getFile(fileId, "FETCH").downloadUrl?.takeIf { it.isNotBlank() }?.let { IosExternalVideoPlayer().open(it, title) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    PikoLog.w(TAG, "Other player: no link (${e::class.simpleName})")
                }
            }
        }

        // --- 手指 ---

        override fun touchSize(width: Double, height: Double) = touch.resize(width.toFloat(), height.toFloat())
        override fun touchDown(finger: Int, x: Double, y: Double, now: Double) = touch.down(finger, x.toFloat(), y.toFloat(), now)
        override fun touchMove(finger: Int, x: Double, y: Double, now: Double) = touch.move(finger, x.toFloat(), y.toFloat(), now)
        override fun touchUp(finger: Int, x: Double, y: Double, now: Double) = touch.up(finger, x.toFloat(), y.toFloat(), now)
        override fun touchCancel() = touch.cancel()

        override fun touchLock(locked: Boolean) {
            touch.locked = locked
        }

        override fun touchTick(now: Double): Double {
            touch.tick(now)
            return touch.deadline
        }

        override val durationMs: Long get() = screen.durationMs
        override val positionMs: Long get() = screen.positionMs
        override val canFast: Boolean get() = current && screen.playing
        override val canPrevious: Boolean get() = hasPrevious
        override val canNext: Boolean get() = hasNext
        override fun tapped() = screen.tapped()

        override fun doubleTapped(zone: TapZone) = screen.doubleTapped(
            when (zone) {
                TapZone.REWIND -> -1
                TapZone.PLAY -> 0
                TapZone.FORWARD -> 1
            },
        )

        override fun seeking(startMs: Long, targetMs: Long, cancelled: Boolean) = screen.seeking(startMs, targetMs, cancelled)
        override fun seekEnded(targetMs: Long?) = screen.seekEnded(targetMs ?: -1L)
        override fun level(kind: TouchLevel): Float = if (kind == TouchLevel.BRIGHTNESS) screen.brightness else screen.volume
        override fun changeLevel(kind: TouchLevel, value: Float): Float = if (kind == TouchLevel.BRIGHTNESS) screen.changeBrightness(value) else screen.changeVolume(value)
        override fun levelEnded() = screen.levelEnded()
        override fun fast(on: Boolean) = screen.fast(on)
        override fun pinchStarted(x: Float, y: Float) = screen.pinchStarted(x, y)
        override fun pinchChanged(scale: Float, x: Float, y: Float) = screen.pinchChanged(scale, x, y)
        override fun pinchEnded(cancelled: Boolean) = screen.pinchEnded(cancelled)
        override fun episodeSwiping(direction: Int, armed: Boolean) = screen.episodeSwiping(direction, armed)

        override fun episodeEnded(direction: Int) {
            screen.episodeEnded()
            if (direction != 0 && current) playAdjacent(direction)
        }

        override fun tick(kind: TouchTick) = screen.haptic(kind.ordinal)
    }

    private fun flushActiveProgress(urgent: Boolean, triggerFlush: Boolean) {
        if (checkingQuality || pendingInitialSeekMs > 0L) return
        val current = showing ?: return
        val screen = current.own
        val compat = screen?.compatibilityState ?: IosCompatibilityState.INACTIVE
        val posMs: Long
        val durMs: Long
        if (screen != null && compat != IosCompatibilityState.INACTIVE) {
            if (compat == IosCompatibilityState.OPENING || compat == IosCompatibilityState.FAILED) return
            durMs = screen.durationMs.takeIf { it > 0L } ?: activeDurationMs
            posMs = if (compat == IosCompatibilityState.ENDED && durMs > 0L) durMs else screen.positionMs
        } else {
            val avPlayer = current.player
            val posSec = CMTimeGetSeconds(avPlayer.currentTime())
            if (!posSec.isFinite() || posSec < 0.0) return
            posMs = (posSec * 1_000.0).roundToLong().coerceAtLeast(0L)
            durMs = avPlayer.currentItem?.let(::resolveDurationMillis)?.takeIf { it > 0L } ?: activeDurationMs
        }

        if (activePositionKey.isNotBlank()) {
            val toSave = when {
                durMs > 0L && posMs >= durMs - NEAR_END_MILLIS -> 0L
                posMs > MIN_PERSIST_MILLIS -> posMs
                else -> null
            }
            if (toSave != null) {
                services.mediaRepository.savePlaybackPositionAsync(activePositionKey, toSave)
            }
        }
        ViewerMode.data?.history?.record(activeFileId, activeTitle, posMs, durMs, last = urgent)
        if (activeFileId.isNotBlank() && posMs >= PlayHistoryReporter.MIN_REPORT_POSITION_MILLIS && durMs > 0L) {
            val posSecLong = posMs / 1_000L
            if (urgent || posSecLong != lastReportedCloudSec) {
                if (services.mediaRepository.enqueuePlayHistory(
                        fileId = activeFileId,
                        positionMillis = posMs,
                        durationMillis = durMs,
                        urgent = urgent,
                        title = activeTitle,
                        client = activeSessionClient,
                    )
                ) {
                    lastReportedCloudSec = posSecLong
                }
            }
        }
        if (triggerFlush) {
            scope.launch {
                services.mediaRepository.flushPlayHistory(BACKGROUND_FLUSH_TIMEOUT_MS)
            }
        }
    }

    private fun resolveDurationMillis(item: AVPlayerItem): Long {
        val sec = CMTimeGetSeconds(item.duration)
        if (sec.isFinite() && sec > 0.0) {
            return (sec * 1_000.0).roundToLong()
        }
        return activeDurationMs
    }

    /** 按应用当前有效语言自动优先选中匹配的内封字幕轨（仍可在系统播放器内自由切换）。 */
    private fun selectPreferredEmbeddedSubtitle(item: AVPlayerItem) {
        val group = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible) ?: return
        val options = group.options.filterIsInstance<AVMediaSelectionOption>()
        if (options.isEmpty()) return
        val preferredTags = when (PikoLocale.effectiveLanguage) {
            AppLanguage.ZH_HANT -> listOf("zh-hant", "zh-tw", "zh-hk", "cht", "zht", "zh")
            AppLanguage.JA -> listOf("ja", "jpn")
            AppLanguage.KO -> listOf("ko", "kor")
            AppLanguage.EN -> listOf("en", "eng")
            AppLanguage.ZH_CN, AppLanguage.SYSTEM -> listOf("zh-hans", "zh-cn", "chs", "zhs", "zh")
        }
        val matched = preferredTags.firstNotNullOfOrNull { tag ->
            options.firstOrNull { option ->
                val lang = option.extendedLanguageTag?.lowercase().orEmpty()
                val title = option.displayName.lowercase()
                lang == tag || lang.startsWith("$tag-") || title.contains(tag)
            }
        } ?: return
        item.selectMediaOption(matched, inMediaSelectionGroup = group)
    }

    private companion object {
        const val DEFAULT_HLS_DURATION_SECONDS = 180L
        const val RESUME_THRESHOLD_MILLIS = 3_000L
        const val MIN_PERSIST_MILLIS = 3_000L
        const val NEAR_END_MILLIS = 10_000L
        const val LOCAL_RESUME_WAIT_MILLIS = 350L
        const val CLOUD_RESUME_WAIT_MILLIS = 1_500L
        const val VIEWER_CLOUD_RESUME_WAIT_MILLIS = 500L
        const val LINK_KEEP_MS = 10 * 60_000L
        const val PERIODIC_PERSIST_INTERVAL_MS = 10_000L
        const val SPEED_POLL_MS = 700L
        const val QUALITY_TIMEOUT_MS = 15_000L

        const val READY_POLL_MS = 50L
        const val COMPATIBILITY_SWITCH_TIMEOUT_MS = 13_000L
        const val MONITOR_POLL_MS = 1_000L
        const val BACKGROUND_FLUSH_TIMEOUT_MS = 2_000L
        const val MODAL_TRANSITION_TIMEOUT_MS = 1_500L
        const val MAX_SUBTITLES = 6
        const val EXTERNAL_RETURN_DELAY_MS = 8_000L
        const val ADJACENT_BACKGROUND_MS = 20_000L

        const val QUICK_LINK_MS = 3_000L
        const val LOCAL_LOOKUP_MS = 1_000L
        const val BACKING_TRIES = 3
        val AIRPLAY_EXTENSIONS = setOf("mp4", "m4v", "mov")
        val LOCAL_EXTENSIONS = AIRPLAY_EXTENSIONS + setOf("ts", "m2ts", "mts")
    }
}

private class PlayerPiPDelegate(
    var onWillStart: (() -> Unit)?,
    var onFailed: (() -> Unit)?,
    var onDidStop: (() -> Unit)?,
    var onRestoreUi: ((AVPlayerViewController, (Boolean) -> Unit) -> Unit)?,
) : NSObject(), AVPlayerViewControllerDelegateProtocol {
    fun clearCallbacks() {
        onWillStart = null
        onFailed = null
        onDidStop = null
        onRestoreUi = null
    }

    override fun playerViewControllerWillStartPictureInPicture(
        playerViewController: AVPlayerViewController,
    ) {
        onWillStart?.invoke()
    }

    override fun playerViewController(
        playerViewController: AVPlayerViewController,
        failedToStartPictureInPictureWithError: NSError,
    ) {
        onFailed?.invoke()
    }

    override fun playerViewControllerDidStopPictureInPicture(
        playerViewController: AVPlayerViewController,
    ) {
        onDidStop?.invoke()
    }

    override fun playerViewController(
        playerViewController: AVPlayerViewController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler: (Boolean) -> Unit,
    ) {
        val handler = onRestoreUi
        if (handler != null) {
            handler(playerViewController, restoreUserInterfaceForPictureInPictureStopWithCompletionHandler)
        } else {
            restoreUserInterfaceForPictureInPictureStopWithCompletionHandler(false)
        }
    }
}

/**
 * Observe modal dismissal without subclassing [AVPlayerViewController] (Apple forbids subclassing it,
 * and Kotlin/Native rejects calling its non-designated parameterless initializer as a super constructor).
 */
private class PlayerDismissalObserver(
    var onClosed: (() -> Unit)?,
) : NSObject(), UIViewControllerTransitioningDelegateProtocol {
    override fun animationControllerForDismissedController(
        dismissed: UIViewController,
    ): UIViewControllerAnimatedTransitioningProtocol? {
        val coordinator = dismissed.transitionCoordinator
        if (coordinator != null) {
            coordinator.animateAlongsideTransition(animation = null) { context ->
                if (context?.isCancelled() != true) onClosed?.invoke()
            }
        } else {
            onClosed?.invoke()
        }
        return null
    }
}

private fun presentPlaybackError(message: String) {
    val host = IosHostBridge.topViewController() ?: return
    val dialog = UIAlertController.alertControllerWithTitle(
        title = null,
        message = message,
        preferredStyle = UIAlertControllerStyleAlert,
    )
    dialog.addAction(
        UIAlertAction.actionWithTitle(
            tr("确定", "OK", "OK", "확인", "確定"),
            UIAlertActionStyleDefault,
            handler = null,
        ),
    )
    host.presentViewController(dialog, animated = true, completion = null)
}

private const val TAG = "Player"
