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
import dev.piko.shared.media.PreparedPlayback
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
import dev.piko.shared.viewer.ParkingLock
import dev.piko.shared.viewer.QUALITIES
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.media.player.PlayerGestureConfig
import dev.piko.shared.viewer.player.BlackWatch
import dev.piko.shared.viewer.player.DirectMemory
import dev.piko.shared.viewer.player.DirectWatch
import dev.piko.shared.viewer.player.NetKind
import dev.piko.shared.viewer.player.OwnPlayer
import dev.piko.shared.viewer.player.PlayerTouch
import dev.piko.shared.viewer.player.PlayerTouchSink
import dev.piko.shared.viewer.player.SpeedMeter
import dev.piko.shared.viewer.player.TapZone
import dev.piko.shared.viewer.player.Transcode
import dev.piko.shared.viewer.player.transcodes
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
import dev.piko.ui.theme.appearanceFlow
import io.github.nihildigit.pikpak.ApiRequestPriority
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.getFile
import io.github.nihildigit.pikpak.withApiPriority
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.*
import platform.AVKit.AVPlayerViewController
import platform.AVKit.AVPlayerViewControllerDelegateProtocol
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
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

    /** 这一次打开以后放起来过。 */
    private var everPlayed: Boolean = false

    /** 这次起播各段用了多久，放起来时写进日志（只有时间，没有片名）。 */
    private var startNote: String = ""
    private var startMark: TimeSource.Monotonic.ValueTimeMark? = null

    /** 取过的网盘下载链接：放着这一个时把下一个的先取好，十分钟内直接用。只在主线程用。 */
    private val links = HashMap<String, Pair<NSURL, TimeSource.Monotonic.ValueTimeMark>>()

    /** 原画没有画面、换过转码了。 */
    private var transcodeTried: Boolean = false

    /** 正在放的那一档的名字，原画为空；这个视频有哪几档，没问过为 null。 */
    private var quality: String = ""
    private var qualities: List<Transcode>? = null
    private var qualityJob: Job? = null
    private val speed = SpeedMeter()
    private val started = TimeSource.Monotonic.markNow()
    private var activeDurationMs: Long = 0L
    private var pendingInitialSeekMs: Long = 0L
    private var lastReportedCloudSec: Long = -1L
    private var wasPlaying: Boolean = false
    private var subtitlesAutoSelected: Boolean = false
    private var subtitleOverlay: IosSubtitleOverlay? = null
    private var subtitleJob: Job? = null

    // 车载与锁屏的“正在播放”、方向盘上一个下一个、投屏换地址
    private var carDelegate: IosCarPlaybackDelegate? = null
    private var carQueue: List<FileStat> = emptyList()
    private var activePlaylist: List<FileStat> = emptyList()
    private var externalJob: Job? = null
    private var proxiedUrl: NSURL? = null
    private var directUrl: NSURL? = null
    private var usingDirect: Boolean = false

    /** 这一部不投屏时也由系统直接放；卡住、放不了就改回本机地址，不再试。 */
    private var preferDirect: Boolean = false
    private var externalActive: Boolean = false

    /** 直接放时本机地址不急着备好，快卡住了才去备。 */
    private var backing: Job? = null
    private var backingTries: Int = 0

    /** 这一次直接放算过顺不顺了。 */
    private var directJudged: Boolean = false
    private val directMemory = DirectMemory(IosPlayerMarks) { Clock.System.now().toEpochMilliseconds() }

    /** 还没放起来时该从哪里开始，换地址时用。 */
    private var startHintMs: Long = 0L
    private var playAfterSeek: Boolean = true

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

    fun isClipFeedOpen(): Boolean = clipFeedOpenState

    fun openClipFeed(links: ClipFeedLinks) {
        val currentPlatform = platform ?: run {
            PikoLog.d(TAG, "Detached clip feed host skipped: platform not bound")
            return
        }
        val host = IosHostBridge.topViewController() ?: return
        if (clipFeedController != null) return
        val modal = ComposeUIViewController {
            val initialAppearance = remember {
                val snap = services.preferences.currentSnapshot
                val legacyEink = snap.themeSeed.equals(dev.piko.ui.theme.SeedTheme.EINK.name, ignoreCase = true)
                dev.piko.ui.theme.Appearance(
                    mode = dev.piko.ui.theme.ThemeMode.entries.find { m -> m.name.equals(snap.themeMode, ignoreCase = true) }
                        ?: dev.piko.ui.theme.ThemeMode.SYSTEM,
                    seed = dev.piko.ui.theme.SeedTheme.colorEntries.find { s -> s.name == snap.themeSeed },
                    dynamicColorAvailable = false,
                    pureBlack = snap.pureBlack,
                    einkMode = snap.einkMode || legacyEink,
                    motionPreference = snap.motionPreference,
                )
            }
            val appearance by services.preferences.appearanceFlow(dynamicColorAvailable = false)
                .collectAsStateWithLifecycle(initialValue = initialAppearance)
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
                PikoTheme(appearance = appearance) {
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
        ViewerMode.data?.settings?.flow?.value?.ownPlayer == true && OwnPlayer.guard?.broken?.value == null && IosPlayerBridge.current() != null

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
        externalJob?.cancel()
        externalJob = null
        carDelegate?.detach()
        carDelegate = null
        carQueue = emptyList()
        activePlaylist = emptyList()
        proxiedUrl = null
        directUrl = null
        usingDirect = false
        preferDirect = false
        externalActive = false
        backing?.cancel()
        backing = null
        backingTries = 0
        directJudged = false
        qualityJob?.cancel()
        qualityJob = null
        quality = ""
        qualities = null
        playAfterSeek = true
        subtitleOverlay?.dispose()
        IosPlaying.on = false
        subtitleOverlay = null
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

    /** [system] 时一定用系统播放器。 */
    private fun start(request: VideoPlayerRequest, system: Boolean) {
        val ticket = ++generation
        val sessionClient = services.clientManager.currentClient.value
        val account = sessionClient?.account
        preparing?.cancel()
        preparing = scope.launch(Dispatchers.Main.immediate) {
            var prepared: PreparedPlayback? = null
            var bridgeHandle: WrappedAvPlayerUrl? = null
            try {
                val own = !system && wantsOwn()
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
                val targetLog = logFile(request.fileId, request.fileName)
                val positionKey = request.fileId.ifBlank { request.localPath.orEmpty() }
                val explicitStart = request.startMillis?.coerceAtLeast(0L)
                val prepareStarted = TimeSource.Monotonic.markNow()
                val cloudPosJob = if (explicitStart == null && request.fileId.isNotBlank()) {
                    scope.async { services.mediaRepository.cloudPlaybackPosition(request.fileId) }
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
                // 找手机上下好的和向网盘要链接同时做
                val quickJob = if (request.localPath.isNullOrBlank() && most == 0) scope.async(Dispatchers.Main.immediate) { quickLink(sessionClient, request) } else null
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
                    val result = services.mediaRepository.preparePlayback(request.fileId, defaultMaxHeight = most)
                        .logFailure(TAG, "Failed to prepare playback for $targetLog")
                    prepared = result.getOrNull()
                    if (ticket != generation || account != services.clientManager.currentClient.value?.account) {
                        cloudPosJob?.cancel()
                        return@launch
                    }
                    // Audio files and unindexed videos without a GCID bypass the loopback proxy and expose a direct CDN URL.
                    val rawUrl = (prepared?.proxyUrl ?: prepared?.info?.currentUrl)?.takeIf { it.isNotBlank() }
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
                startNote = "local ${localMs}ms, link ${linkMs}ms (${if (localPath != null) "local" else if (quick != null) "quick" else "prepared"}), resume ${prepareStarted.elapsedNow().inWholeMilliseconds}ms"
                val fastRate = services.preferences.playerBoostSpeedFlow.first()
                val host = awaitPresentableHost()
                if (ticket != generation || account != services.clientManager.currentClient.value?.account) {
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
                val car = IosCarPlaybackBridge.current()
                val reused = waiting?.takeIf { own }
                waiting = null
                val screen = if (own) reused?.own ?: IosPlayerBridge.current()?.make() else null
                val systemPlayer = if (screen == null) AVPlayerViewController() else null
                val frame = reused ?: Frame(screen?.controller ?: systemPlayer ?: return@launch, screen)
                val next = Showing(frame, avPlayer, systemPlayer)
                next.system?.let { vc ->
                    vc.player = avPlayer
                    vc.allowsPictureInPicturePlayback = true
                    vc.updatesNowPlayingInfoCenter = car == null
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
                everPlayed = false
                transcodeTried = false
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
                carQueue = request.playlist.filter { it.isPlayableVideo() }.takeIf { list -> list.any { it.id == request.fileId } }.orEmpty()

                attachSessionObservers(next, item, ticket)
                carDelegate = car
                if (screen != null) {
                    OwnPlayer.guard?.begin(aboutPlayback(request.fileName, straight != null))
                    screen.attach(avPlayer, OwnHost(next, screen, ticket, fastRate))
                }
                car?.attach(
                    view = next.controller.view,
                    player = avPlayer,
                    host = CarHost(next, ticket),
                    title = request.fileName.substringBeforeLast('.').ifBlank { request.fileName },
                    artworkUrl = artworkUrl(request.fileId),
                )
                attachSubtitles(next, item, request.fileId, ticket)
                monitorJob = scope.launch {
                    monitorPlaybackLoop(next, item, ticket, targetLog)
                }

                if (reused == null) host.presentViewController(next.controller, animated = true, completion = null)
                if (!deferInitialSeek) {
                    if (resumeStartMs > 0L) {
                        PikoLog.d(TAG, "Resuming iOS AVPlayer at ${resumeStartMs}ms: $targetLog")
                        avPlayer.seekToTime(CMTimeMake(resumeStartMs, 1000))
                    }
                    avPlayer.play()
                }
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

    private fun maySkipProxy(name: String): Boolean =
        ViewerMode.data?.settings?.flow?.value?.directPlay == true && name.substringAfterLast('.', "").lowercase() in AIRPLAY_EXTENSIONS && directMemory.allows(netKind())

    /** 下载链接比完整的播放信息取得快，分到的节点也稳。取不到、太慢为 null，照原来的办法。 */
    private suspend fun quickLink(client: PikPakClient?, request: VideoPlayerRequest): NSURL? {
        if (client == null || request.fileId.isBlank() || !maySkipProxy(request.fileName)) return null
        links[request.fileId]?.let { (url, at) -> if (at.elapsedNow().inWholeMilliseconds < LINK_KEEP_MS) return url }
        return try {
            withTimeoutOrNull(QUICK_LINK_MS) {
                withApiPriority(ApiRequestPriority.INTERACTIVE) { client.getFile(request.fileId, "FETCH").downloadUrl }
            }?.takeIf { it.startsWith("https://") }?.let { NSURL.URLWithString(it) }
                ?.also { links[request.fileId] = it to TimeSource.Monotonic.markNow() }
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
                prepared = services.mediaRepository.preparePlayback(fileId).getOrNull() ?: return@launch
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
    private fun attachSubtitles(
        current: Showing,
        item: AVPlayerItem,
        fileId: String,
        ticket: Long,
    ) {
        if (fileId.isBlank()) return
        subtitleJob?.cancel()
        subtitleJob = scope.launch {
            try {
                val siblings = services.driveRepository.siblingMedia(fileId)
                if (showing === current && ticket == generation) {
                    if (carQueue.isEmpty()) carQueue = siblings.videos
                    current.own?.refresh()
                    carDelegate?.queueChanged(artworkUrl(fileId))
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
                    val overlay = subtitleOverlay ?: IosSubtitleOverlay(
                        surface = current.own?.let(::OwnSubtitleSurface) ?: SystemSubtitleSurface(current.system ?: return@launch),
                        player = current.player,
                        stylePrefs = services.preferences.currentSnapshot.subtitleStyle,
                        onExternalShown = { if (subtitlesAutoSelected) hideEmbeddedSubtitle(item) },
                    ).also { subtitleOverlay = it }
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
        val blackWatch = BlackWatch()
        var brokenSaid = false
        var measuredAt: TimeSource.Monotonic.ValueTimeMark? = null
        while (scope.isActive && showing === current && ticket == generation) {
            val avPlayer = current.player
            val now = started.elapsedNow().inWholeMilliseconds
            IosPlaying.on = avPlayer.rate > 0f
            if (preferDirect && usingDirect && !externalActive) {
                val broken = item.status == AVPlayerItemStatusFailed
                if (broken && !brokenSaid) {
                    brokenSaid = true
                    PikoLog.w(TAG, "Direct link failed (${item.whyFailed()}): $targetLog")
                }
                val direct = directWatch.see(
                    now,
                    waiting = avPlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate,
                    playing = avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying,
                    broken = broken,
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
            // 有声音没画面：手机解不了这么大的画面，或者不认这种编码
            if (item.status == AVPlayerItemStatusReadyToPlay && !transcodeTried && watched(current)) {
                val playing = avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying
                val black = blackWatch.see(now, black = playing && pictureReady(current) == false)
                if (black || undecodable(item)) {
                    transcodeTried = true
                    showTranscode(current, item, ticket, targetLog)
                }
            }
            when (item.status) {
                AVPlayerItemStatusReadyToPlay -> {
                    if (!subtitlesAutoSelected) {
                        subtitlesAutoSelected = true
                        if (subtitleOverlay?.hasExternal != true) selectPreferredEmbeddedSubtitle(item)
                    }
                    val deferredSeek = pendingInitialSeekMs
                    if (deferredSeek > 0L) {
                        pendingInitialSeekMs = 0L
                        val resume = playAfterSeek
                        playAfterSeek = true
                        PikoLog.d(TAG, "Resuming bridged iOS AVPlayer at ${deferredSeek}ms: $targetLog")
                        avPlayer.seekToTime(CMTimeMake(deferredSeek, 1000)) { _ ->
                            if (resume && showing === current && ticket == generation) {
                                avPlayer.play()
                            }
                        }
                    }
                }
                AVPlayerItemStatusFailed -> {
                    pendingInitialSeekMs = 0L
                    val request = activeRequest
                    // 直接放不了的，本机地址还在备，等它
                    if (current.own != null && !everPlayed && request != null && backing?.isActive != true) {
                        // 自绘的里面没放起来，换系统播放器再试一次
                        PikoLog.w(TAG, "Own player could not start, using the system player: $targetLog")
                        start(request, system = true)
                        return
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
        val total = if (usingDirect) {
            item.accessLog()?.events.orEmpty().filterIsInstance<AVPlayerItemAccessLogEvent>().sumOf { it.numberOfBytesTransferred.coerceAtLeast(0L) }
        } else {
            playback?.receivedBytes ?: 0L
        }
        val now = started.elapsedNow().inWholeMilliseconds
        val rate = speed.add(now, total)
        own.loading(if (rate == null || rate <= 0L) tr("正在连接…", "Connecting…", "接続中…", "연결 중…", "正在連線…") else SpeedMeter.text(rate))
    }

    /** 人正看着：在前台、界面在、没投屏、没进小窗。不然没有画面是应该的。 */
    private fun watched(current: Showing): Boolean =
        !externalActive && !pipActive && current.controller.view.window != null && UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive

    private fun pictureReady(current: Showing): Boolean? = current.own?.pictureReady ?: current.system?.readyForDisplay

    private fun videoTracks(item: AVPlayerItem): List<AVAssetTrack> =
        item.tracks.mapNotNull { (it as? AVPlayerItemTrack)?.assetTrack }.filter { it.mediaType == AVMediaTypeVideo }

    private fun undecodable(item: AVPlayerItem): Boolean = videoTracks(item).let { tracks -> tracks.isNotEmpty() && tracks.none { it.decodable } }

    /** 原画没有画面：改放网盘转好的最大的一档，从现在的地方接着放。没有转码就说清楚，让人换播放器。 */
    private fun showTranscode(current: Showing, item: AVPlayerItem, ticket: Long, targetLog: String) {
        val size = videoTracks(item).firstOrNull()?.naturalSize?.useContents { "${width.toInt()}×${height.toInt()}" }.orEmpty()
        // 没有视频轨的是只有声音的
        if (videoTracks(item).isEmpty() && wrappedUrl?.isHls != true) return
        PikoLog.w(TAG, "No picture (decodable=${!undecodable(item)}, size=$size): $targetLog")
        val fileId = activeFileId
        qualityJob?.cancel()
        qualityJob = scope.launch(Dispatchers.Main.immediate) {
            val name = if (quality.isNotEmpty()) null else knownQualities(fileId)?.firstOrNull()?.name
            val changed = name != null && changeSource(current, ticket, name)
            if (showing !== current || ticket != generation) return@launch
            if (changed) {
                current.own?.tell(tr("原画手机解不了，改放 $name", "Playing $name instead", "$name で再生します", "$name(으)로 재생합니다", "原畫手機解不了，改放 $name"))
            } else {
                current.own?.unplayable(
                    if (size.isEmpty()) tr("手机解不了这个视频，网盘也没有转码", "This phone cannot decode the video and the drive has no transcode", "この端末では再生できず、変換版もありません", "이 기기에서 재생할 수 없고 변환본도 없습니다", "手機解不了這個影片，網盤也沒有轉碼")
                    else tr("$size 手机解不了，网盘也没有转码", "This phone cannot decode $size and the drive has no transcode", "$size は再生できず、変換版もありません", "${size}를 재생할 수 없고 변환본도 없습니다", "$size 手機解不了，網盤也沒有轉碼"),
                )
            }
        }
    }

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
        qualityJob?.cancel()
        qualityJob = scope.launch(Dispatchers.Main.immediate) {
            current.own?.tell(tr("正在换成 $label", "Switching to $label", "$label に切り替え中", "${label}(으)로 바꾸는 중", "正在換成 $label"))
            val changed = changeSource(current, ticket, name)
            if (showing !== current || ticket != generation) return@launch
            // 人自己换回原画的，没画面时还要能再改放转码
            if (changed) transcodeTried = false
            else current.own?.tell(tr("没换成，还是原来的", "Could not switch", "切り替えできませんでした", "바꾸지 못했습니다", "沒換成，還是原來的"))
        }
    }

    /** 换成 [name] 这一档（空是原画），从现在的地方接着放。没有这一档、取不到地址为 false，原来的照放。 */
    private suspend fun changeSource(current: Showing, ticket: Long, name: String): Boolean {
        val request = activeRequest ?: return false
        val fileId = activeFileId
        if (fileId.isBlank()) return false
        var prepared: PreparedPlayback? = null
        var bridge: WrappedAvPlayerUrl? = null
        try {
            val direct = if (name.isEmpty()) quickLink(activeSessionClient, request) else null
            if (direct == null) {
                val made = services.mediaRepository.preparePlayback(fileId, preferredResolution = name.ifEmpty { ORIGINAL_QUALITY })
                    .logFailure(TAG, "Failed to prepare another quality for ${logFile(fileId, activeTitle)}").getOrNull()
                prepared = made
                val raw = made?.takeIf { it.info.isOrigin == name.isEmpty() }?.let { it.proxyUrl ?: it.info.currentUrl }?.takeIf { it.isNotBlank() }
                if (made != null && raw != null) {
                    bridge = IosAvPlayerMediaBridge.Shared.wrap(
                        url = raw,
                        durationSeconds = made.info.durationSeconds.takeIf { it > 0L } ?: DEFAULT_HLS_DURATION_SECONDS,
                        forceHlsTs = !made.info.isOrigin,
                    )
                }
            }
            val url = direct ?: bridge?.let { NSURL.URLWithString(it.playbackUrl) } ?: return false
            if (showing !== current || ticket != generation) return false
            backing?.cancel()
            backing = null
            backingTries = 0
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
            speed.reset()
            replaceItem(current, url, ticket)
            beforeUrl?.close()
            before?.close()
            current.own?.refresh()
            return true
        } finally {
            bridge?.close()
            prepared?.close()
        }
    }

    private fun originalName(): String = tr("原画", "Original", "オリジナル", "원본", "原畫")

    // --- 车载：上一个下一个 ---

    private fun adjacent(step: Int): FileStat? {
        val index = carQueue.indexOfFirst { it.id == activeFileId }
        return if (index < 0) null else carQueue.getOrNull(index + step)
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
        val queue = activePlaylist.ifEmpty { carQueue }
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
        (services.driveRepository.knownFile(fileId) ?: carQueue.firstOrNull { it.id == fileId })?.thumbnailLink?.takeIf { it.isNotBlank() }
            ?.let { resolveThumbnailModelForClarity(it, ThumbnailClarity.HIGH) as? String }

    // --- 投屏 ---

    /** 平时走本机地址，电视和车取不到；投出去时换成网盘直链。转码流和它放不了的格式没有直链可换。 */
    private fun airPlayUrl(info: PlayableMediaInfo): NSURL? {
        if (!info.isOrigin || !info.currentUrl.startsWith("https://")) return null
        if (info.name.substringAfterLast('.', "").lowercase() !in AIRPLAY_EXTENSIONS) return null
        return NSURL.URLWithString(info.currentUrl)
    }

    private fun onExternalPlayback(active: Boolean, current: Showing, ticket: Long) {
        externalJob?.cancel()
        externalJob = scope.launch(Dispatchers.Main.immediate) {
            if (active) externalActive = true
            // 换地址的那一下系统会短暂报“没在投”，收回来要等一等再信
            if (!active) delay(EXTERNAL_RETURN_DELAY_MS)
            externalActive = active
            val direct = active || preferDirect
            if (showing !== current || ticket != generation || direct == usingDirect) return@launch
            val url = (if (direct) directUrl else proxiedUrl) ?: return@launch
            usingDirect = direct
            replaceItem(current, url, ticket)
        }
    }

    private fun replaceItem(current: Showing, url: NSURL, ticket: Long) {
        val avPlayer = current.player
        flushActiveProgress(urgent = false, triggerFlush = false)
        val seconds = CMTimeGetSeconds(avPlayer.currentTime())
        val positionMs = if (seconds.isFinite() && seconds > 0.0) (seconds * 1_000.0).roundToLong() else startHintMs
        val playing = avPlayer.rate > 0f || avPlayer.timeControlStatus != AVPlayerTimeControlStatusPaused
        val item = AVPlayerItem.playerItemWithAsset(if (usingDirect) directAsset(url, activeTitle) else AVURLAsset.URLAssetWithURL(url, options = null))
        val center = NSNotificationCenter.defaultCenter
        activeObservers.forEach { center.removeObserver(it) }
        activeObservers.clear()
        monitorJob?.cancel()
        subtitlesAutoSelected = false
        pendingInitialSeekMs = positionMs
        playAfterSeek = playing
        avPlayer.replaceCurrentItemWithPlayerItem(item)
        attachSessionObservers(current, item, ticket)
        val targetLog = logFile(activeFileId, activeTitle)
        PikoLog.d(TAG, "Switched AVPlayer source (external=$usingDirect): $targetLog")
        monitorJob = scope.launch {
            monitorPlaybackLoop(current, item, ticket, targetLog)
        }
        if (positionMs <= 0L && playing) avPlayer.play()
    }

    private inner class CarHost(
        private val mine: Showing,
        private val ticket: Long,
    ) : IosCarPlaybackHost {
        private val lock = ParkingLock()
        private val current: Boolean get() = showing === mine && ticket == generation

        override val hasNext: Boolean get() = current && adjacent(1) != null
        override val hasPrevious: Boolean get() = current && adjacent(-1) != null

        override fun playNext() {
            if (current) playAdjacent(1)
        }

        override fun playPrevious() {
            if (current) playAdjacent(-1)
        }

        override fun subtitleText(): String? = if (current) subtitleOverlay?.currentText else null

        override fun location(now: Double, precise: Boolean, ageSeconds: Double, speed: Double, speedAccuracy: Double) {
            lock.update(now, precise, ageSeconds, speed, speedAccuracy)
        }

        override fun shake(now: Double, amount: Double, allowed: Boolean) {
            lock.shake(now, amount, allowed)
        }

        override fun parked(now: Double): Boolean = current && lock.isParked(now)

        override fun secondsUntilParked(now: Double): Int = lock.secondsLeft(now) ?: -1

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
        override val skipSeconds: Int get() = services.preferences.currentSnapshot.playerLayout.effectiveDoubleTapSeekSeconds

        // 本机转出来的分段流取不了单张画面
        override val previewAllowed: Boolean
            get() = current && wrappedUrl?.isHls != true && ViewerMode.data?.let { it.settings.flow.value.scrubPreview && it.onWifi } == true

        override fun playNext() {
            if (current) playAdjacent(1)
        }

        override fun playPrevious() {
            if (current) playAdjacent(-1)
        }

        override val queueCount: Int get() = if (current) carQueue.size else 0
        override val queueIndex: Int get() = if (current) carQueue.indexOfFirst { it.id == activeFileId } else -1
        override fun queueName(index: Int): String = carQueue.getOrNull(index)?.name?.let { it.substringBeforeLast('.').ifBlank { it } }.orEmpty()
        override fun queuePicture(index: Int): String? = carQueue.getOrNull(index)?.let { artworkUrl(it.id) }

        override fun playAt(index: Int) {
            if (current && index != queueIndex) carQueue.getOrNull(index)?.let { play(it) }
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
        override val subtitleCount: Int get() = subtitles?.titles?.size ?: 0
        override val subtitleIndex: Int get() = subtitles?.selectedIndex ?: -1
        override fun subtitleName(index: Int): String = subtitles?.titles?.getOrNull(index).orEmpty()

        override fun chooseSubtitle(index: Int) {
            subtitles?.choose(index)
        }

        override val subtitleSize: Int get() = subtitleStyle.fontSize
        override val subtitlePosition: Int get() = subtitleStyle.position
        override val subtitleShade: Int get() = subtitleStyle.let { if (it.showBackground) it.backgroundOpacity else 0 }
        override val subtitleDelayMs: Int get() = subtitles?.delayMs ?: 0

        override fun changeSubtitles(size: Int, position: Int, shade: Int, delayMs: Int) {
            val before = subtitleStyle
            val style = before.copy(
                fontSize = size,
                position = position,
                showBackground = shade > 0,
                backgroundOpacity = if (shade > 0) shade else before.backgroundOpacity,
            ).sanitize()
            subtitles?.delayMs = delayMs
            subtitles?.restyle(style)
            if (style != before) scope.launch { services.preferences.setSubtitleStylePrefs(style) }
        }

        override fun resetSubtitles() {
            val style = SubtitleStylePrefs.DEFAULT
            subtitles?.delayMs = 0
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
            gestures.getOrNull(index)?.first ?: tr("拖进度时出预览图（Wi‑Fi）", "Preview while seeking (Wi‑Fi)", "移動中のプレビュー（Wi‑Fi）", "이동 중 미리보기(Wi‑Fi)", "拖進度時出預覽圖（Wi‑Fi）")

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

        override fun openElsewhere() {
            val client = activeSessionClient ?: return
            val fileId = activeFileId
            val title = activeTitle
            if (!current || fileId.isBlank()) return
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
        override fun pinched(fill: Boolean) = screen.pinched(fill)
        override fun episodeSwiping(direction: Int, armed: Boolean) = screen.episodeSwiping(direction, armed)

        override fun episodeEnded(direction: Int) {
            screen.episodeEnded()
            if (direction != 0 && current) playAdjacent(direction)
        }

        override fun tick(kind: TouchTick) = screen.haptic(kind.ordinal)
    }

    private fun flushActiveProgress(urgent: Boolean, triggerFlush: Boolean) {
        if (pendingInitialSeekMs > 0L) return
        val avPlayer = showing?.player ?: return
        val item = avPlayer.currentItem
        val posSec = CMTimeGetSeconds(avPlayer.currentTime())
        if (!posSec.isFinite() || posSec < 0.0) return
        val posMs = (posSec * 1_000.0).roundToLong().coerceAtLeast(0L)
        val durMs = item?.let(::resolveDurationMillis)?.takeIf { it > 0L } ?: activeDurationMs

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

        const val READY_POLL_MS = 50L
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
