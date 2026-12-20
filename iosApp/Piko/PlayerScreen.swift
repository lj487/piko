import AVFoundation
import AVKit
import SwiftUI
import PikoKit
import UIKit

/// 做自绘的播放界面，在 `PikoApp.swift` 里注册。
final class PlayerMaker: NSObject, IosPlayerMaker {
    func make() -> any IosPlayerScreen { PlayerScreen() }
    func showOnlineSubtitles(controller: UIViewController, subtitles: any IosOnlineSubtitles) {
        guard controller.presentedViewController == nil else { return }
        controller.present(UIHostingController(rootView: OnlineSubtitleSheet(model: subtitles)), animated: true)
    }
}

/// 自绘的播放界面：AVPlayerLayer 放画面，按钮、进度条、面板都用 UIKit 画，播放时不经过 Compose。
///
/// 按钮的样子和布局搬自 VLC for iOS（见 `PlayerControls.swift`）。手势怎么认在 Kotlin 的 `PlayerTouch` 里（电脑上有测试），这里只递手指的坐标、照结果做。
/// 放哪个地址、续播、字幕内容、上一个下一个都归 `IosVideoPlayerHost`。只在主线程用。
final class PlayerScreen: UIViewController, IosPlayerScreen {
    private static let hideAfter = 3.0
    private static let remainingKey = "piko.player.remaining"

    private var player: AVPlayer?
    private var host: (any IosPlayerHost)?
    private var earlyCompatibility: (any IosCompatibilityAction)?
    private var compatibility: VlcPlayback?
    private var compatibilitySurface: UIView?
    private var compatibilityTimer: Timer?
    private var compatibilityFailed = false
    private var compatibilitySeek: CompatibilitySeek?
    private var compatibilityPlayingRequested = false
    private struct CompatibilitySeek {
        let positionMs: Int32
        var resumeFromMs: Int32? = nil
        var deadline: CFTimeInterval = 0
    }
    private struct CompatibilityStart {
        let positionMs: Int32
        var playing: Bool
        let volume: Float
        let deadline: CFTimeInterval
        var seekIssued = false
    }
    private var compatibilityStart: CompatibilityStart?
    private var speed: Float = 1
    private var gravity = AVLayerVideoGravity.resizeAspect
    private var closed = false

    // 画面，从下到上
    private let pictureViewport = UIView()
    private let picture = PictureView()
    private var zoomScale: CGFloat = 1
    private var zoomOffset = CGPoint.zero
    private var pinchOrigin: (scale: CGFloat, offset: CGPoint, focus: CGPoint)?
    private let subtitles = UIView()
    private let fingers = TouchView()
    private let chrome = PassView()
    private let spinner = UIActivityIndicatorView(style: .large)
    private let loadingLabel = UILabel()
    private let notice = UILabel()
    private let retry = UIButton(type: .system)
    private let hud = HudView()
    private let light = LevelView()
    private let sound = LevelView()
    private let preview = PreviewView()
    private var panel: PanelView?

    // 按钮
    private let topShade = ShadeView(up: false)
    private let bottomShade = ShadeView(up: true)
    private let titleLabel = UILabel()
    private let bar = SeekBar()
    private let elapsed = UILabel()
    private let remaining = TouchButton(type: .custom)
    private let line = PassStack()
    private let closeButton = GlassButton()
    private let unlockButton = GlassButton()
    private let transport = TransportControls()
    private let listButton = UIButton(type: .custom)
    private let pipButton = UIButton(type: .custom)
    private let compatibilityButton = UIButton(type: .custom)
    private let lockButton = UIButton(type: .custom)
    private let subtitleButton = UIButton(type: .custom)
    private let speedButton = UIButton(type: .custom)
    private let qualityButton = UIButton(type: .custom)
    private let turnButton = UIButton(type: .custom)
    private let moreButton = UIButton(type: .custom)
    private let route = AVRoutePickerView()
    private lazy var outputs = ControlGroup([listButton, compatibilityButton, route, pipButton])
    private lazy var leftGroup = ControlGroup([lockButton, subtitleButton])
    private lazy var rightGroup = ControlGroup([qualityButton, speedButton, turnButton, moreButton])
    private var lineInRow: [NSLayoutConstraint] = []
    private var lineAboveRow: [NSLayoutConstraint] = []
    private var lineIsAbove: Bool?

    private var chromeShown = true
    private var locked = false
    private var orientationMode: Int32 = 0
    /// 这个片子手机解不了，说明写着。
    private var stuck = false
    private var shownLandscape: Bool?
    private var hiding: DispatchWorkItem?
    private var touchTimer: DispatchWorkItem?

    private var timeObserver: Any?
    private var observations: [NSKeyValueObservation] = []
    private var itemObservations: [NSKeyValueObservation] = []
    private var notes: [NSObjectProtocol] = []

    private var scrubbing = false
    private var pendingSeek: Double?
    private var seekTicket = 0
    private var skipTotal = 0.0
    private var skipAt = 0.0
    private var fastOn = false
    private var savedBrightness: CGFloat?
    private var wantedBrightness: CGFloat?

    private var pip: AVPictureInPictureController?
    static weak var current: PlayerScreen?
    private var media: PlaybackMedia?
    private var choice: ExitMode?
    private weak var prompt: UIAlertController?
    private var sleepTimer: Timer?
    private var privacyBlocked = false
    private var interrupted = false
    private var computerPanel: UIViewController?
    private var casting = false
    private var restoring = false
    private var reason: String?
    private var lockCheck: DispatchWorkItem?
    private var pipCheck: DispatchWorkItem?
    private var pipOn = false
    private var pipByButton = false

    private var generator: AVAssetImageGenerator?
    private weak var generatorItem: AVPlayerItem?
    private var previewWanted: Double?
    private var previewShown = -1.0
    private var previewBusy = false
    private var previewTicket = 0

    private let soft = UIImpactFeedbackGenerator(style: .light)
    private let rigid = UIImpactFeedbackGenerator(style: .rigid)

    // MARK: - IosPlayerScreen

    var controller: UIViewController { self }
    var overlay: UIView {
        loadViewIfNeeded()
        return subtitles
    }

    private var videoRect: CGRect {
        let rect: CGRect
        if let compatibility, compatibility.videoSize != .zero {
            rect = AVMakeRect(aspectRatio: compatibility.videoSize, insideRect: picture.bounds)
        } else {
            rect = picture.playerLayer.videoRect
        }
        let shown = picture.convert(rect, to: pictureViewport).intersection(pictureViewport.bounds)
        return shown.isNull ? .zero : shown
    }

    var videoX: Double { Double(videoRect.minX) }
    var videoY: Double { Double(videoRect.minY) }
    var videoWidth: Double { Double(videoRect.width) }
    var videoHeight: Double { Double(videoRect.height) }

    var coveredBottom: Double {
        guard chromeShown, !locked, isViewLoaded else { return 0 }
        return max(0, Double(view.bounds.height - line.frame.minY))
    }

    func attach(player: AVPlayer, host: any IosPlayerHost) {
        loadViewIfNeeded()
        drop()
        closed = false
        stuck = false
        retry.setTitle("用系统播放器打开", for: .normal)
        route.isHidden = false
        pipButton.isHidden = !AVPictureInPictureController.isPictureInPictureSupported()
        qualityButton.isHidden = false
        subtitleButton.isHidden = false
        loadingLabel.text = nil
        transport.isHidden = false
        leftGroup.isHidden = false
        rightGroup.isHidden = false
        self.player = player
        self.host = host
        player.audiovisualBackgroundPlaybackPolicy = .continuesIfPossible
        activateMedia()
        DispatchQueue.main.async { [weak self] in self?.askIfNeeded() }
        if #available(iOS 16.0, *) { player.defaultRate = speed }
        picture.playerLayer.player = player
        picture.playerLayer.videoGravity = gravity
        titleLabel.text = host.name
        bar.isEnabled = true
        host.touchSize(width: Double(view.bounds.width), height: Double(view.bounds.height))
        host.touchLock(locked: locked)
        observe(player)
        listen()
        preparePip()
        refresh()
        showChrome(true)
    }

    var compatibilityState: IosCompatibilityState {
        guard let compatibility else { return .inactive }
        if compatibilityFailed || compatibility.state == .error { return .failed }
        if compatibilityStart != nil { return .opening }
        if compatibility.state == .ended { return .ended }
        if compatibility.isPlaying { return .playing }
        return compatibilityPlayingRequested ? .opening : .paused
    }

    func playLocalCompatibility(path: String, startMs: Int64, playing: Bool, rate: Float) -> Bool {
        guard FileManager.default.isReadableFile(atPath: path) else { return false }
        return playCompatibility(url: URL(fileURLWithPath: path), startMs: startMs, playing: playing, rate: rate)
    }

    func playCloudCompatibility(proxyUrl: String, startMs: Int64, playing: Bool, rate: Float) -> Bool {
        guard let source = URLComponents(string: proxyUrl), source.scheme == "http", source.host == "127.0.0.1",
              let port = source.port, (1...65535).contains(port), source.user == nil, source.password == nil,
              let url = source.url else { return false }
        return playCompatibility(url: url, startMs: startMs, playing: playing, rate: rate)
    }

    private func playCompatibility(url: URL, startMs: Int64, playing: Bool, rate: Float) -> Bool {
        guard let player, compatibility == nil else { return false }
        let surface = UIView(frame: picture.bounds)
        surface.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        surface.isUserInteractionEnabled = false
        picture.addSubview(surface)
        #if targetEnvironment(simulator)
        let options = ["--avcodec-hw=none"]
        #else
        let options: [String] = []
        #endif
        let engine = VlcPlayback(url: url, surface: surface, options: options)
        let desiredVolume = player.volume
        player.pause()
        clearPreview()
        pendingSeek = nil
        scrubbing = false
        seekTicket += 1
        fastOn = false
        picture.playerLayer.player = nil
        closePanel()
        compatibility = engine
        activateMedia()
        compatibilitySurface = surface
        compatibilityFailed = false
        compatibilityPlayingRequested = playing
        speed = rate
        compatibilityStart = CompatibilityStart(
            positionMs: Int32(clamping: startMs), playing: playing, volume: desiredVolume,
            deadline: CACurrentMediaTime() + 12
        )
        route.isHidden = true
        pipButton.isHidden = true
        qualityButton.isHidden = true
        subtitleButton.isHidden = false
        pip?.canStartPictureInPictureAutomaticallyFromInline = false
        stuck = false
        engine.volume = 0
        engine.play()
        compatibilityTimer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] _ in
            DispatchQueue.main.async { self?.updateCompatibility() }
        }
        refresh()
        return true
    }

    private func updateCompatibility() {
        guard let compatibility else { return }
        if compatibility.state == .error || compatibilityStart.map({ CACurrentMediaTime() >= $0.deadline }) == true {
            compatibilityFailed = true
            compatibilityTimer?.invalidate()
            compatibilityTimer = nil
            compatibility.close()
            compatibilityStart = nil
            compatibilitySeek = nil
            compatibilityPlayingRequested = false
        } else if var start = compatibilityStart, compatibility.videoSize != .zero, compatibility.positionMs > 0 {
            if start.positionMs > 0, !start.seekIssued {
                if compatibility.seek(to: start.positionMs) {
                    start.seekIssued = true
                    compatibilityStart = start
                }
            } else if !start.seekIssued || abs(Int64(compatibility.positionMs) - Int64(start.positionMs)) <= 1_250 {
                compatibilityStart = nil
                compatibility.rate = speed
                if let host {
                    if host.subtitleIndex >= 0 { compatibility.selectSubtitleTrack(-1) }
                    compatibility.setSubtitleDelay(ms: host.subtitleDelayMs)
                }
                if !start.playing { compatibility.pause() }
                compatibility.volume = start.volume
            }
        }
        if let seek = compatibilitySeek, let resumeFromMs = seek.resumeFromMs,
           compatibilityPlayingRequested, compatibility.isPlaying,
           abs(Int64(compatibility.positionMs) - Int64(resumeFromMs)) >= 100 || CACurrentMediaTime() >= seek.deadline {
            // Submit the seek after the input has resumed, so a paused Matroska seek cannot stall it.
            compatibilitySeek = nil
            if !compatibility.seek(to: seek.positionMs) { showCannotSeek() }
        }
        showState()
    }

    func cancelCompatibility() {
        guard compatibility != nil else { return }
        removeCompatibility()
        activateMedia()
        picture.playerLayer.player = player
        route.isHidden = false
        pipButton.isHidden = !AVPictureInPictureController.isPictureInPictureSupported()
        qualityButton.isHidden = false
        subtitleButton.isHidden = false
        stuck = false
        refresh()
    }

    private func removeCompatibility() {
        compatibilityTimer?.invalidate()
        compatibilityTimer = nil
        compatibility?.close()
        compatibility = nil
        compatibilitySurface?.removeFromSuperview()
        compatibilitySurface = nil
        compatibilityStart = nil
        compatibilityFailed = false
        compatibilitySeek = nil
        compatibilityPlayingRequested = false
    }

    func detach(waitingFor: String) {
        loadViewIfNeeded()
        drop()
        if !waitingFor.isEmpty { titleLabel.text = waitingFor }
        closePanel()
        stuck = false
        notice.isHidden = true
        retry.isHidden = true
        bar.isEnabled = false
        bar.value = 0
        bar.buffered = 0
        bar.accessibilityValue = nil
        elapsed.text = "--:--"
        remaining.setTitle("--:--", for: .normal)
        remaining.accessibilityValue = nil
        showWaiting(true)
        showChrome(true)
    }

    func preparingCompatibility(action: (any IosCompatibilityAction)?) {
        earlyCompatibility = action
        locked = false
        transport.isHidden = true
        leftGroup.isHidden = true
        rightGroup.isHidden = true
        listButton.isHidden = true
        route.isHidden = true
        pipButton.isHidden = true
        compatibilityButton.isHidden = action == nil
        loading(text: action == nil ? "正在准备兼容播放…" : "正在加载，可点右上角切换兼容播放")
        showChrome(true)
    }

    func close() {
        guard !closed else { return }
        closed = true
        sleepTimer?.invalidate()
        sleepTimer = nil
        drop()
        restoreBrightness(forget: true)
        hiding?.cancel()
        notes.forEach { NotificationCenter.default.removeObserver($0) }
        notes.removeAll()
        pip?.delegate = nil
        if pip?.isPictureInPictureActive == true { pip?.stopPictureInPicture() }
        pip = nil
        pipOn = false
    }

    func refresh() {
        guard isViewLoaded, let host else { return }
        transport.showEnds(host.hasPrevious || host.hasNext)
        transport.previous.isEnabled = host.hasPrevious
        transport.following.isEnabled = host.hasNext
        listButton.isHidden = host.queueCount <= 1
        let skip = Int(host.skipSeconds)
        if host.unifiedControls {
            transport.back.accessibilityLabel = "后退\(skip)秒"
            transport.forward.accessibilityLabel = "前进\(skip)秒"
            route.activeTintColor = .systemBlue
            pipButton.accessibilityLabel = "画中画"
            for button in [transport.previous, transport.back, transport.forward, transport.following] {
                button.layer.shadowOpacity = 0
                button.backgroundColor = UIColor.black.withAlphaComponent(
                    UIAccessibility.isReduceTransparencyEnabled ? 1 : 0.45
                )
                button.layer.cornerRadius = button.bounds.height / 2
                button.layer.masksToBounds = true
            }
        }
        transport.back.setImage(Self.skipImage("gobackward", skip), for: .normal)
        transport.forward.setImage(Self.skipImage("goforward", skip), for: .normal)
        speedButton.setTitle(Self.speedText(speed), for: .normal)
        speedButton.accessibilityValue = Self.speedText(speed)
        qualityButton.setTitle(host.qualityName, for: .normal)
        qualityButton.accessibilityValue = host.qualityName
        (panel?.content as? QueueView)?.reload()
        showState()
    }

    var pictureReady: Bool { compatibility.map { $0.videoSize != .zero } ?? picture.playerLayer.isReadyForDisplay }
    var nativePictureReady: Bool { picture.playerLayer.isReadyForDisplay }
    var playbackRate: Float { speed }

    func setNativeProbe(visible: Bool) {
        guard compatibility != nil else { return }
        picture.playerLayer.player = visible ? player : nil
    }

    func loading(text: String) {
        loadingLabel.text = text
        loadingLabel.isHidden = !spinner.isAnimating
    }

    func tell(text: String) {
        hud.show(text, symbol: "info.circle")
        hud.hide(after: 4)
    }

    func unplayable(text: String) {
        loadViewIfNeeded()
        stuck = true
        notice.text = text
        notice.isHidden = false
        retry.setTitle("用别的播放器打开", for: .normal)
        retry.isHidden = false
        showChrome(true)
    }

    func clearPlaybackFailure() {
        stuck = false
        showState()
    }

    var compatibilitySubtitleKind: Int32 {
        guard let tracks = compatibility?.subtitleTracks, !tracks.isEmpty else { return 0 }
        return tracks.contains { track in
            track.title.range(of: #"中文|简体|繁体|簡體|繁體|chinese|\b(zh|zho|chi|chs|cht)\b"#,
                              options: [.regularExpression, .caseInsensitive]) != nil
        } ? 2 : 1
    }

    func disableCompatibilitySubtitles() { compatibility?.selectSubtitleTrack(-1) }

    func applyCompatibilitySubtitleDelay(delayMs: Int32) { compatibility?.setSubtitleDelay(ms: delayMs) }

    var durationMs: Int64 {
        guard let seconds = duration else { return 0 }
        return Int64(seconds * 1000)
    }

    var positionMs: Int64 { Int64(position * 1000) }

    var playing: Bool { compatibility?.isPlaying ?? ((player?.rate ?? 0) > 0) }

    func tapped() {
        if panel != nil { return closePanel() }
        showChrome(!chromeShown)
    }

    func doubleTapped(side: Int32) {
        if panel != nil { return closePanel() }
        if side == 0 { return togglePlay() }
        skip(side < 0 ? -1 : 1)
    }

    func seeking(startMs: Int64, targetMs: Int64, cancelled: Bool) {
        guard compatibility?.isSeekable != false else { return showCannotSeek() }
        scrubbing = true
        let delta = Double(targetMs - startMs) / 1000
        let sign = delta < 0 ? "−" : "+"
        let text = "\(Self.timeText(Double(targetMs) / 1000))  \(sign)\(Self.timeText(abs(delta)))"
        hud.show(cancelled ? "松手取消" : text, symbol: cancelled ? "xmark.circle" : (delta < 0 ? "backward.fill" : "forward.fill"))
        guard !cancelled else { return clearPreview() }
        showPreview(at: Double(targetMs) / 1000, x: nil)
        if let duration { bar.value = CGFloat(Double(targetMs) / 1000 / duration) }
    }

    func seekEnded(targetMs: Int64) {
        scrubbing = false
        clearPreview()
        if compatibility?.isSeekable == false { return showCannotSeek() }
        hud.hide(after: 0.4)
        if targetMs >= 0 {
            host?.step(word: "划进度")
            seek(to: Double(targetMs) / 1000, loose: true)
        }
        tickUi()
    }

    var brightness: Float { Float(screen.brightness) }
    var volume: Float { compatibility?.volume ?? player?.volume ?? 1 }

    func changeBrightness(value: Float) -> Float {
        if savedBrightness == nil { savedBrightness = screen.brightness }
        // 全黑了就看不见在干什么
        let wanted = max(0.02, value)
        wantedBrightness = CGFloat(wanted)
        screen.brightness = CGFloat(wanted)
        light.show(wanted, symbol: wanted < 0.4 ? "sun.min.fill" : "sun.max.fill")
        return wanted
    }

    func changeVolume(value: Float) -> Float {
        if let compatibility { compatibility.volume = value } else { player?.volume = value }
        sound.show(value, symbol: value <= 0 ? "speaker.slash.fill" : value < 0.4 ? "speaker.wave.1.fill" : value < 0.7 ? "speaker.wave.2.fill" : "speaker.wave.3.fill")
        return value
    }

    func levelEnded() {
        light.hide(after: 0.5)
        sound.hide(after: 0.5)
    }

    func fast(on: Bool) {
        guard let player, let host else { return }
        if on {
            guard playing, compatibilityStart == nil else { return }
            fastOn = true
            if let compatibility { compatibility.rate = host.fastRate } else { player.rate = host.fastRate }
            hud.show("\(Self.speedText(host.fastRate)) 快放", symbol: "forward.fill")
        } else if fastOn {
            fastOn = false
            if playing {
                if let compatibility { compatibility.rate = speed } else { player.rate = speed }
            }
            hud.hide(after: 0)
        }
    }

    func pinchStarted(x: Float, y: Float) {
        guard player != nil else { return }
        pinchOrigin = (zoomScale, zoomOffset, CGPoint(x: CGFloat(x), y: CGFloat(y)))
    }

    func pinchChanged(scale: Float, x: Float, y: Float) {
        guard let origin = pinchOrigin, scale.isFinite else { return }
        let bounds = pictureViewport.bounds
        zoomScale = min(5, max(1, origin.scale * CGFloat(scale)))
        let change = zoomScale / origin.scale
        zoomOffset = CGPoint(
            x: CGFloat(x) - bounds.midX - (origin.focus.x - bounds.midX - origin.offset.x) * change,
            y: CGFloat(y) - bounds.midY - (origin.focus.y - bounds.midY - origin.offset.y) * change
        )
        applyZoom()
        hud.show("\(Int((zoomScale * 100).rounded()))%", symbol: "magnifyingglass")
    }

    func pinchEnded(cancelled: Bool) {
        guard let origin = pinchOrigin else { return }
        pinchOrigin = nil
        if cancelled {
            zoomScale = origin.scale
            zoomOffset = origin.offset
            applyZoom()
        }
        hud.hide(after: 0.6)
    }

    private func applyZoom() {
        let bounds = pictureViewport.bounds
        let maxX = bounds.width * (zoomScale - 1) / 2
        let maxY = bounds.height * (zoomScale - 1) / 2
        zoomOffset.x = min(maxX, max(-maxX, zoomOffset.x))
        zoomOffset.y = min(maxY, max(-maxY, zoomOffset.y))
        picture.transform = CGAffineTransform(scaleX: zoomScale, y: zoomScale)
        picture.center = CGPoint(x: bounds.midX + zoomOffset.x, y: bounds.midY + zoomOffset.y)
    }

    private func resetZoom() {
        pinchOrigin = nil
        zoomScale = 1
        zoomOffset = .zero
        applyZoom()
    }

    func episodeSwiping(direction: Int32, armed: Bool) {
        let word = direction == 1 ? "下一个" : "上一个"
        hud.show(direction == 0 ? "换视频" : (armed ? "松手放\(word)" : word), symbol: direction == 1 ? "chevron.up" : "chevron.down")
    }

    func episodeEnded() { hud.hide(after: 0) }

    func haptic(kind: Int32) {
        if kind == 1 { rigid.impactOccurred() } else { soft.impactOccurred() }
    }

    // MARK: - 界面

    override var prefersStatusBarHidden: Bool { !chromeShown || locked }
    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }
    override var prefersHomeIndicatorAutoHidden: Bool { !chromeShown || locked }
    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
    }

    private var screen: UIScreen { view.window?.windowScene?.screen ?? UIScreen.main }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        overrideUserInterfaceStyle = .dark
        subtitles.isUserInteractionEnabled = false
        fingers.owner = self
        pictureViewport.clipsToBounds = true
        pictureViewport.addSubview(picture)
        for part in [pictureViewport, subtitles, fingers, chrome] {
            part.frame = view.bounds
            part.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            view.addSubview(part)
        }
        picture.frame = pictureViewport.bounds
        buildChrome()
        buildCenter()
        // 等画面和提示都不该挡手指
        for part in [hud, light, sound, preview] as [UIView] {
            part.isUserInteractionEnabled = false
            view.addSubview(part)
        }
        listenToApp()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        picture.bounds = CGRect(origin: .zero, size: pictureViewport.bounds.size)
        applyZoom()
        host?.touchSize(width: Double(view.bounds.width), height: Double(view.bounds.height))
        hud.place(in: view.bounds, top: view.safeAreaInsets.top + 64)
        panel?.place(in: view.bounds, insets: view.safeAreaInsets)
        let safe = view.bounds.inset(by: view.safeAreaInsets)
        light.center = CGPoint(x: max(safe.minX, 12) + LevelView.width / 2 + 4, y: view.bounds.midY)
        sound.center = CGPoint(x: min(safe.maxX, view.bounds.width - 12) - LevelView.width / 2 - 4, y: view.bounds.midY)
        // 只在变了的时候换图：每次排版都换会没完没了地排
        if shownLandscape != landscape {
            shownLandscape = landscape
            turnButton.setImage(Self.turnImage(landscape), for: .normal)
            turnButton.accessibilityLabel = landscape ? "转成竖屏" : "转成横屏"
        }
    }

    override func viewWillLayoutSubviews() {
        super.viewWillLayoutSubviews()
        placeLine()
    }

    /// 窄的时候进度条自己一行，在按钮上面；宽的时候放在两组按钮中间。
    private func placeLine() {
        if host?.unifiedControls == true {
            for button in [transport.previous, transport.back, transport.forward, transport.following] {
                button.layer.cornerRadius = button.bounds.height / 2
            }
        }
        let insets = view.safeAreaInsets
        let usable = view.bounds.width - max(16, insets.left) - max(16, insets.right)
        turnButton.isHidden = usable < 288
        let above = usable < 540
        guard above != lineIsAbove else { return }
        lineIsAbove = above
        NSLayoutConstraint.deactivate(above ? lineInRow : lineAboveRow)
        NSLayoutConstraint.activate(above ? lineAboveRow : lineInRow)
    }

    private var landscape: Bool { view.bounds.width > view.bounds.height }

    private func buildChrome() {
        for shade in [topShade, bottomShade] {
            shade.translatesAutoresizingMaskIntoConstraints = false
            chrome.addSubview(shade)
        }
        setUp(closeButton, "xmark", 18, "关闭") { [weak self] in self?.leave() }
        closeButton.outset = 8
        setUp(listButton, "list.bullet", 17, "列表") { [weak self] in self?.openQueue() }
        setUp(compatibilityButton, "play.square", 17, "优先兼容播放") { [weak self] in
            guard let self else { return }
            if let earlyCompatibility {
                self.earlyCompatibility = nil
                earlyCompatibility.choose()
            } else {
                host?.useCompatibilityPlayer()
            }
        }
        compatibilityButton.isHidden = true
        setUp(pipButton, "pip.enter", 17, "小窗") { [weak self] in self?.startPip() }
        pipButton.isHidden = !AVPictureInPictureController.isPictureInPictureSupported()
        route.tintColor = .white
        route.activeTintColor = .systemYellow
        route.prioritizesVideoDevices = true
        route.accessibilityLabel = "AirPlay 投屏"
        titleLabel.textColor = .white
        titleLabel.font = UIFontMetrics(forTextStyle: .subheadline).scaledFont(
            for: .systemFont(ofSize: 15, weight: .semibold), maximumPointSize: 21
        )
        titleLabel.adjustsFontForContentSizeCategory = true
        titleLabel.numberOfLines = 2
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.layer.shadowColor = UIColor.black.cgColor
        titleLabel.layer.shadowOffset = CGSize(width: 0, height: 1)
        titleLabel.layer.shadowRadius = 3
        titleLabel.layer.shadowOpacity = 0.45
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        titleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        let top = PassStack(arrangedSubviews: [closeButton, titleLabel, outputs])
        top.alignment = .center
        top.spacing = 10

        setUp(lockButton, "lock.open", 17, "锁住屏幕") { [weak self] in self?.toggleLock() }
        setUp(subtitleButton, "captions.bubble", 17, "字幕和声音", menu: { [weak self] in self?.subtitleMenu() ?? [] })
        setUp(speedButton, nil, 14, "倍速") { [weak self] in self?.openSpeed() }
        speedButton.titleLabel?.adjustsFontSizeToFitWidth = true
        speedButton.titleLabel?.minimumScaleFactor = 0.7
        setUp(qualityButton, nil, 13, "清晰度")
        qualityButton.titleLabel?.adjustsFontSizeToFitWidth = true
        qualityButton.titleLabel?.minimumScaleFactor = 0.6
        qualityButton.showsMenuAsPrimaryAction = true
        // 有哪几档要去网盘问，问到以前菜单里转圈
        qualityButton.menu = UIMenu(title: "清晰度", children: [UIDeferredMenuElement.uncached { [weak self] done in
            guard let host = self?.host else { return done([]) }
            host.loadQualities(reply: Reply { [weak self] ok in done(self?.qualityMenu(known: ok) ?? []) })
        }])
        qualityButton.addAction(UIAction { [weak self] _ in self?.keepChrome(10) }, for: .menuActionTriggered)
        setUp(turnButton, "rotate.right", 18, "转成横屏") { [weak self] in self?.turn() }
        setUp(moreButton, "ellipsis", 18, "更多", menu: { [weak self] in self?.moreMenu() ?? [] })

        for label in [elapsed, remaining.titleLabel].compactMap({ $0 }) {
            label.textColor = .white
            label.font = .monospacedDigitSystemFont(ofSize: 14, weight: .semibold)
        }
        elapsed.text = "--:--"
        elapsed.setContentCompressionResistancePriority(.required, for: .horizontal)
        elapsed.setContentHuggingPriority(.required, for: .horizontal)
        elapsed.isAccessibilityElement = false
        remaining.setTitle("--:--", for: .normal)
        remaining.setTitleColor(UIColor.white.withAlphaComponent(0.85), for: .normal)
        remaining.accessibilityLabel = "总时长"
        remaining.accessibilityHint = "切换总时长和剩余时间"
        remaining.setContentCompressionResistancePriority(.required, for: .horizontal)
        remaining.setContentHuggingPriority(.required, for: .horizontal)
        remaining.outset = 8
        remaining.widthAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        remaining.heightAnchor.constraint(greaterThanOrEqualToConstant: 28).isActive = true
        remaining.contentHorizontalAlignment = .trailing
        remaining.addAction(UIAction { [weak self] _ in self?.switchRemaining() }, for: .touchUpInside)
        bar.onBegin = { [weak self] in self?.barBegan() }
        bar.onMove = { [weak self] value in self?.barMoved(value) }
        bar.onEnd = { [weak self] value in self?.barEnded(value) }
        bar.onAdjust = { [weak self] direction in
            self?.skip(direction)
            self?.keepChrome()
        }
        let clocks = PassStack(arrangedSubviews: [elapsed, PassView(), remaining])
        clocks.semanticContentAttribute = .forceLeftToRight
        line.axis = .vertical
        line.addArrangedSubview(clocks)
        line.addArrangedSubview(bar)

        for part in [top, line, leftGroup, rightGroup] as [UIView] {
            part.translatesAutoresizingMaskIntoConstraints = false
            chrome.addSubview(part)
        }
        let safe = chrome.safeAreaLayoutGuide
        // 左右在安全区里，离屏幕边至少 16
        let area = UILayoutGuide()
        chrome.addLayoutGuide(area)
        let leading = area.leadingAnchor.constraint(equalTo: safe.leadingAnchor)
        let trailing = area.trailingAnchor.constraint(equalTo: safe.trailingAnchor)
        let low = leftGroup.bottomAnchor.constraint(equalTo: safe.bottomAnchor)
        for constraint in [leading, trailing, low] { constraint.priority = .defaultHigh }
        lineInRow = [
            line.leadingAnchor.constraint(equalTo: leftGroup.trailingAnchor, constant: 14),
            line.trailingAnchor.constraint(equalTo: rightGroup.leadingAnchor, constant: -14),
            line.bottomAnchor.constraint(equalTo: leftGroup.bottomAnchor),
        ]
        lineAboveRow = [
            line.leadingAnchor.constraint(equalTo: area.leadingAnchor, constant: 4),
            line.trailingAnchor.constraint(equalTo: area.trailingAnchor, constant: -4),
            line.bottomAnchor.constraint(equalTo: leftGroup.topAnchor, constant: -4),
        ]
        NSLayoutConstraint.activate([
            leading, trailing, low,
            area.leadingAnchor.constraint(greaterThanOrEqualTo: safe.leadingAnchor),
            area.leadingAnchor.constraint(greaterThanOrEqualTo: chrome.leadingAnchor, constant: 16),
            area.trailingAnchor.constraint(lessThanOrEqualTo: safe.trailingAnchor),
            area.trailingAnchor.constraint(lessThanOrEqualTo: chrome.trailingAnchor, constant: -16),
            area.topAnchor.constraint(equalTo: chrome.topAnchor),
            area.bottomAnchor.constraint(equalTo: chrome.bottomAnchor),
            top.topAnchor.constraint(equalTo: safe.topAnchor, constant: 10),
            top.leadingAnchor.constraint(equalTo: area.leadingAnchor),
            top.trailingAnchor.constraint(equalTo: area.trailingAnchor),
            closeButton.widthAnchor.constraint(equalToConstant: 44),
            closeButton.heightAnchor.constraint(equalToConstant: 44),
            leftGroup.leadingAnchor.constraint(equalTo: area.leadingAnchor),
            leftGroup.bottomAnchor.constraint(lessThanOrEqualTo: chrome.bottomAnchor, constant: -12),
            rightGroup.trailingAnchor.constraint(equalTo: area.trailingAnchor),
            rightGroup.centerYAnchor.constraint(equalTo: leftGroup.centerYAnchor),
            rightGroup.leadingAnchor.constraint(greaterThanOrEqualTo: leftGroup.trailingAnchor, constant: 8),
            topShade.topAnchor.constraint(equalTo: chrome.topAnchor),
            topShade.leadingAnchor.constraint(equalTo: chrome.leadingAnchor),
            topShade.trailingAnchor.constraint(equalTo: chrome.trailingAnchor),
            topShade.bottomAnchor.constraint(equalTo: top.bottomAnchor, constant: 32),
            bottomShade.bottomAnchor.constraint(equalTo: chrome.bottomAnchor),
            bottomShade.leadingAnchor.constraint(equalTo: chrome.leadingAnchor),
            bottomShade.trailingAnchor.constraint(equalTo: chrome.trailingAnchor),
            bottomShade.topAnchor.constraint(equalTo: line.topAnchor, constant: -40),
        ])
    }

    private func buildCenter() {
        setUp(transport.previous, nil, 0, "上一个") { [weak self] in self?.host?.playPrevious() }
        setUp(transport.back, nil, 0, "后退") { [weak self] in self?.skip(-1) }
        setUp(transport.play, "play.fill", 28, "播放或暂停") { [weak self] in self?.togglePlay() }
        setUp(transport.forward, nil, 0, "前进") { [weak self] in self?.skip(1) }
        setUp(transport.following, nil, 0, "下一个") { [weak self] in self?.host?.playNext() }
        chrome.addSubview(transport)

        spinner.color = .white
        spinner.hidesWhenStopped = true
        spinner.isUserInteractionEnabled = false
        notice.textColor = .white
        notice.font = .systemFont(ofSize: 15)
        notice.textAlignment = .center
        notice.numberOfLines = 0
        notice.isHidden = true
        retry.setTitle("用系统播放器打开", for: .normal)
        retry.tintColor = .white
        retry.titleLabel?.font = .systemFont(ofSize: 15, weight: .semibold)
        retry.isHidden = true
        retry.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            if self.stuck { self.host?.openElsewhere() } else { self.host?.useSystemPlayer() }
        }, for: .touchUpInside)
        loadingLabel.textColor = .white
        loadingLabel.font = .monospacedDigitSystemFont(ofSize: 13, weight: .semibold)
        loadingLabel.textAlignment = .center
        loadingLabel.isHidden = true
        loadingLabel.layer.shadowColor = UIColor.black.cgColor
        loadingLabel.layer.shadowOffset = CGSize(width: 0, height: 1)
        loadingLabel.layer.shadowRadius = 3
        loadingLabel.layer.shadowOpacity = 0.6
        setUp(unlockButton, "lock.fill", 20, "解锁") { [weak self] in self?.toggleLock() }
        unlockButton.setVisible(false)
        for part in [spinner, loadingLabel, notice, retry, unlockButton] as [UIView] {
            part.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(part)
        }
        let safe = view.safeAreaLayoutGuide
        let middle = transport.centerYAnchor.constraint(equalTo: chrome.centerYAnchor)
        middle.priority = .defaultHigh
        NSLayoutConstraint.activate([
            transport.centerXAnchor.constraint(equalTo: chrome.centerXAnchor),
            middle,
            transport.bottomAnchor.constraint(lessThanOrEqualTo: line.topAnchor, constant: -8),
            transport.leadingAnchor.constraint(greaterThanOrEqualTo: chrome.safeAreaLayoutGuide.leadingAnchor, constant: 8),
            spinner.centerXAnchor.constraint(equalTo: transport.play.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: transport.play.centerYAnchor),
            loadingLabel.centerXAnchor.constraint(equalTo: spinner.centerXAnchor),
            loadingLabel.topAnchor.constraint(equalTo: transport.bottomAnchor, constant: 4),
            notice.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            notice.topAnchor.constraint(equalTo: transport.bottomAnchor, constant: 28),
            notice.leadingAnchor.constraint(greaterThanOrEqualTo: safe.leadingAnchor, constant: 24),
            retry.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            retry.topAnchor.constraint(equalTo: notice.bottomAnchor, constant: 4),
            retry.heightAnchor.constraint(equalToConstant: 44),
            unlockButton.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 16),
            unlockButton.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            unlockButton.widthAnchor.constraint(equalToConstant: 52),
            unlockButton.heightAnchor.constraint(equalToConstant: 52),
        ])
    }

    /// 图标、说明、按下去做什么。大小由放它的地方定。
    private func setUp(
        _ button: UIButton,
        _ symbol: String?,
        _ size: CGFloat,
        _ label: String,
        action: (() -> Void)? = nil,
        menu: (() -> [UIMenuElement])? = nil
    ) {
        button.tintColor = .white
        button.accessibilityLabel = label
        if let symbol {
            button.setImage(Self.symbol(symbol, size), for: .normal)
        } else if size > 0 {
            button.setTitleColor(.white, for: .normal)
            button.titleLabel?.font = .monospacedDigitSystemFont(ofSize: size, weight: .semibold)
        }
        if let menu {
            button.showsMenuAsPrimaryAction = true
            // 每次打开时现做
            button.menu = UIMenu(title: "", children: [UIDeferredMenuElement.uncached { done in done(menu()) }])
            button.addAction(UIAction { [weak self] _ in self?.keepChrome(10) }, for: .menuActionTriggered)
        }
        if let action {
            button.addAction(UIAction { [weak self] _ in
                self?.keepChrome()
                action()
            }, for: .touchUpInside)
        }
    }

    private static func symbol(_ name: String, _ size: CGFloat) -> UIImage? {
        UIImage(systemName: name, withConfiguration: UIImage.SymbolConfiguration(pointSize: size, weight: .semibold))
    }

    private static func skipImage(_ name: String, _ seconds: Int) -> UIImage? {
        symbol([5, 10, 15, 30, 45, 60, 75, 90].contains(seconds) ? "\(name).\(seconds)" : name, 26) ?? symbol(name, 26)
    }

    private static func turnImage(_ landscape: Bool) -> UIImage? {
        // 带转圈箭头的是 iOS 18 起才有
        symbol(landscape ? "rectangle.portrait.rotate" : "rectangle.landscape.rotate", 18) ?? symbol("rotate.right", 18)
    }

    private nonisolated static func speedText(_ speed: Float) -> String {
        var text = String(format: "%.2f", speed)
        while text.hasSuffix("0") { text.removeLast() }
        if text.hasSuffix(".") { text.removeLast() }
        return text + "x"
    }

    nonisolated static func timeText(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "--:--" }
        let whole = Int(seconds.rounded(.down))
        let hours = whole / 3600
        return hours > 0
            ? String(format: "%d:%02d:%02d", hours, whole / 60 % 60, whole % 60)
            : String(format: "%d:%02d", whole / 60, whole % 60)
    }

    // MARK: - 按钮显示与隐藏

    private func showChrome(_ shown: Bool) {
        chromeShown = shown
        let full = shown && !locked
        chrome.isUserInteractionEnabled = full
        chrome.accessibilityElementsHidden = !full
        let duration = host?.unifiedControls == true && UIAccessibility.isReduceMotionEnabled ? 0.0 : 0.25
        UIView.animate(withDuration: duration, delay: 0, options: [.beginFromCurrentState, .allowUserInteraction]) {
            for part in [self.topShade, self.bottomShade, self.titleLabel, self.line] as [UIView] { part.alpha = full ? 1 : 0 }
            for group in [self.outputs, self.leftGroup, self.rightGroup] { group.setVisible(full) }
            self.closeButton.setVisible(full)
            self.transport.setVisible(full)
            self.unlockButton.setVisible(shown && self.locked)
            if self.spinner.isAnimating { self.transport.play.imageView?.alpha = 0 }
        }
        setNeedsStatusBarAppearanceUpdate()
        setNeedsUpdateOfHomeIndicatorAutoHidden()
        if shown {
            tickUi()
            keepChrome()
        } else {
            hiding?.cancel()
        }
    }

    private func keepChrome(_ seconds: Double = PlayerScreen.hideAfter) {
        hiding?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.chromeShown else { return }
            if self.host?.unifiedControls == true && UIAccessibility.isVoiceOverRunning { return }
            // 停着、在拖、开着面板、还没放起来时留着
            let busy = !self.locked && (!self.playing || self.spinner.isAnimating || self.scrubbing || self.panel != nil || self.player == nil)
            if busy { self.keepChrome() } else { self.showChrome(false) }
        }
        hiding = work
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    private func toggleLock() {
        locked.toggle()
        if locked { closePanel() }
        host?.touchLock(locked: locked)
        showChrome(true)
    }

    private func switchRemaining() {
        let defaults = UserDefaults.standard
        defaults.set(!defaults.bool(forKey: Self.remainingKey), forKey: Self.remainingKey)
        tickUi()
        keepChrome()
    }

    private func leave() {
        host?.step(word: "关闭")
        presentingViewController?.dismiss(animated: true)
    }

    // MARK: - 手指

    func finger(_ phase: UITouch.Phase, _ number: Int32, _ point: CGPoint) {
        guard let host else { return }
        let now = CACurrentMediaTime()
        switch phase {
        case .began: host.touchDown(finger: number, x: Double(point.x), y: Double(point.y), now: now)
        case .moved: host.touchMove(finger: number, x: Double(point.x), y: Double(point.y), now: now)
        case .ended: host.touchUp(finger: number, x: Double(point.x), y: Double(point.y), now: now)
        default: host.touchCancel()
        }
        tickTouch()
    }

    private func tickTouch() {
        touchTimer?.cancel()
        touchTimer = nil
        guard let host else { return }
        let now = CACurrentMediaTime()
        let next = host.touchTick(now: now)
        guard next >= 0 else { return }
        let work = DispatchWorkItem { [weak self] in self?.tickTouch() }
        touchTimer = work
        DispatchQueue.main.asyncAfter(deadline: .now() + max(0.01, next - now), execute: work)
    }

    // MARK: - 播放

    private var duration: Double? {
        if let compatibility {
            return compatibility.durationMs > 0 ? Double(compatibility.durationMs) / 1_000 : nil
        }
        guard let seconds = player?.currentItem?.duration.seconds, seconds.isFinite, seconds > 0 else { return nil }
        return seconds
    }

    private var position: Double {
        if let pendingSeek { return pendingSeek }
        if let compatibility { return Double(compatibility.positionMs) / 1_000 }
        guard let seconds = player?.currentTime().seconds, seconds.isFinite else { return 0 }
        return max(0, seconds)
    }

    private var timelinePosition: Double {
        if let seek = compatibilitySeek {
            return Double(seek.positionMs) / 1_000
        }
        return position
    }

    private func togglePlay() {
        if !requested {
            guard !interrupted else { return }
            do { try AVAudioSession.sharedInstance().setActive(true) }
            catch { tell(text: "无法启用音频，请稍后重试"); return }
            casting = false
            if media == nil { activateMedia() }
        }
        if let compatibility {
            guard compatibilityStart == nil, !compatibilityFailed, compatibility.state != .error else { return }
            compatibilityPlayingRequested = !compatibilityPlayingRequested || compatibility.state == .ended
            if compatibilityPlayingRequested {
                compatibilitySeek?.resumeFromMs = compatibility.positionMs
                compatibilitySeek?.deadline = CACurrentMediaTime() + 0.8
                compatibility.play()
            } else {
                compatibilitySeek?.resumeFromMs = nil
                compatibility.pause()
            }
            showState()
            return
        }
        guard let player else { return }
        if player.rate > 0 || player.timeControlStatus == .waitingToPlayAtSpecifiedRate {
            player.pause()
        } else {
            if let duration, position >= duration - 0.5 { seek(to: 0, loose: false) }
            play()
        }
        hud.show(player.rate > 0 ? "播放" : "暂停", symbol: player.rate > 0 ? "play.fill" : "pause.fill")
        hud.hide(after: 0.4)
        showState()
    }

    private func play() {
        guard let player else { return }
        if #available(iOS 16.0, *) { player.play() } else { player.rate = speed }
    }

    private func skip(_ side: Double) {
        guard let host else { return }
        guard compatibility?.isSeekable != false else { return showCannotSeek() }
        let step = Double(host.skipSeconds) * side
        let now = CACurrentMediaTime()
        // 接着点的加在一起显示
        skipTotal = now - skipAt < 1 && skipTotal * step > 0 ? skipTotal + step : step
        skipAt = now
        seek(to: timelinePosition + step, loose: false)
        hud.show("\(side < 0 ? "后退" : "前进") \(Int(abs(skipTotal))) 秒", symbol: side < 0 ? "backward.fill" : "forward.fill")
        hud.hide(after: 0.8)
    }

    private func showCannotSeek() {
        hud.show("当前来源暂时无法定位", symbol: "exclamationmark.circle")
        hud.hide(after: 1.2)
    }

    /// 拖出来的位置不用太准，准了要多等。
    private func seek(to seconds: Double, loose: Bool) {
        guard seconds.isFinite else { return }
        let end = duration.map { max(0, $0 - 0.5) } ?? .greatestFiniteMagnitude
        let target = max(0, min(seconds, end))
        if let compatibility {
            guard compatibilityStart == nil else { return }
            let milliseconds = Int32(min(Double(Int32.max), target * 1_000))
            guard compatibility.isSeekable else { return showCannotSeek() }
            if compatibilityPlayingRequested && compatibility.isPlaying && compatibilitySeek == nil {
                if !compatibility.seek(to: milliseconds) { showCannotSeek() }
            } else {
                compatibilitySeek = CompatibilitySeek(positionMs: milliseconds)
                if compatibilityPlayingRequested {
                    compatibilitySeek?.resumeFromMs = compatibility.positionMs
                    compatibilitySeek?.deadline = CACurrentMediaTime() + 0.8
                }
            }
            tickUi()
            return
        }
        guard let player, player.currentItem?.status == .readyToPlay else { return }
        pendingSeek = target
        seekTicket += 1
        let ticket = seekTicket
        let tolerance = CMTime(seconds: loose ? 1 : 0.4, preferredTimescale: 600)
        player.seek(to: CMTime(seconds: target, preferredTimescale: 600), toleranceBefore: tolerance, toleranceAfter: tolerance) { [weak self] _ in
            DispatchQueue.main.async {
                guard let self, self.seekTicket == ticket else { return }
                self.pendingSeek = nil
                self.tickUi()
            }
        }
        tickUi()
    }

    private func use(speed value: Float) {
        speed = min(3, max(0.25, value))
        host?.step(word: "倍速")
        if let compatibility {
            if !fastOn { compatibility.rate = speed }
        } else if let player {
            if #available(iOS 16.0, *) { player.defaultRate = speed }
            if player.rate > 0, !fastOn { player.rate = speed }
        }
        speedButton.setTitle(Self.speedText(speed), for: .normal)
        speedButton.accessibilityValue = Self.speedText(speed)
        updateMedia()
    }

    private func use(_ value: AVLayerVideoGravity) {
        gravity = value
        resetZoom()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        picture.playerLayer.videoGravity = value
        CATransaction.commit()
    }

    private func observe(_ player: AVPlayer) {
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 0.5, preferredTimescale: 600), queue: .main) { [weak self] _ in
            DispatchQueue.main.async { self?.tickUi() }
        }
        observations = [
            player.observe(\.timeControlStatus) { [weak self] _, _ in
                DispatchQueue.main.async { self?.showState() }
            },
            player.observe(\.currentItem) { [weak self] _, _ in
                DispatchQueue.main.async { self?.observeItem() }
            },
            player.observe(\.isExternalPlaybackActive) { [weak self] _, _ in
                DispatchQueue.main.async { self?.showState() }
            },
        ]
        observeItem()
    }

    private func observeItem() {
        itemObservations.forEach { $0.invalidate() }
        itemObservations = []
        pendingSeek = nil
        if let item = player?.currentItem {
            itemObservations = [item.observe(\.status) { [weak self] _, _ in
                DispatchQueue.main.async { self?.showState() }
            }]
        }
        showState()
    }

    /// 放下现在这个片子，界面还在。
    private func drop() {
        lockCheck?.cancel()
        pipCheck?.cancel()
        computerPanel = nil
        choice = nil
        casting = false
        restoring = false
        reason = nil
        interrupted = false
        clearMedia()
        if Self.current === self {
            player?.pause()
            compatibility?.pause()
            if closed { releaseAudio() }
            Self.current = nil
        }
        earlyCompatibility = nil
        touchTimer?.cancel()
        touchTimer = nil
        fast(on: false)
        host?.touchCancel()
        observations.forEach { $0.invalidate() }
        observations = []
        itemObservations.forEach { $0.invalidate() }
        itemObservations = []
        if let timeObserver { player?.removeTimeObserver(timeObserver) }
        timeObserver = nil
        clearPreview()
        generator = nil
        generatorItem = nil
        scrubbing = false
        pendingSeek = nil
        seekTicket += 1
        fastOn = false
        resetZoom()
        removeCompatibility()
        picture.playerLayer.player = nil
        player = nil
        host = nil
        if isViewLoaded {
            hud.hide(after: 0)
        }
    }

    private func showState() {
        guard isViewLoaded, let player else { return }
        compatibilityButton.isHidden = host?.canUseCompatibility != true
        if compatibility != nil {
            let state = compatibilityState
            let going = state == .opening || state == .playing
            transport.play.setImage(Self.symbol(going ? "pause.fill" : "play.fill", 28), for: .normal)
            transport.play.accessibilityLabel = going ? "暂停" : "播放"
            showWaiting(state == .opening)
            notice.isHidden = !stuck
            retry.isHidden = !stuck
            tickUi()
            return
        }
        let item = player.currentItem
        let failed = item?.status == .failed
        let waiting = player.timeControlStatus == .waitingToPlayAtSpecifiedRate || item == nil || item?.status == .unknown
        let going = player.timeControlStatus != .paused
        transport.play.setImage(Self.symbol(going ? "pause.fill" : "play.fill", 28), for: .normal)
        transport.play.accessibilityLabel = going ? "暂停" : "播放"
        showWaiting(waiting && !failed)
        if failed, !stuck {
            notice.text = "放不了这个视频"
        } else if player.isExternalPlaybackActive {
            notice.text = "正在投屏"
        }
        notice.isHidden = !(failed || stuck || player.isExternalPlaybackActive)
        retry.isHidden = !(failed || stuck)
        if #unavailable(iOS 16.0), player.rate > 0, !fastOn, abs(player.rate - speed) > 0.01 { player.rate = speed }
        pip?.canStartPictureInPictureAutomaticallyFromInline = going && !failed && exitMode == .pip && !privacyBlocked && !casting && !player.isExternalPlaybackActive
        tickUi()
    }

    /// 转圈时不和中间的图标叠在一起。
    private func showWaiting(_ waiting: Bool) {
        if waiting {
            if !spinner.isAnimating { loadingLabel.text = nil }
            spinner.startAnimating()
        } else {
            spinner.stopAnimating()
        }
        loadingLabel.isHidden = !waiting
        transport.play.imageView?.alpha = waiting || !chromeShown || locked ? 0 : 1
    }

    private func tickUi() {
        updateMedia()
        guard chromeShown, !locked, isViewLoaded, player != nil else { return }
        let length = duration
        let shown = timelinePosition
        let left = UserDefaults.standard.bool(forKey: Self.remainingKey)
        let end = length.map { left ? "-" + Self.timeText(max(0, $0 - shown)) : Self.timeText($0) } ?? "--:--"
        remaining.accessibilityLabel = left ? "剩余时间" : "总时长"
        if remaining.title(for: .normal) != end {
            UIView.performWithoutAnimation {
                remaining.setTitle(end, for: .normal)
                remaining.accessibilityValue = end
                remaining.layoutIfNeeded()
            }
        }
        let canSeek = compatibility?.isSeekable != false
        bar.isEnabled = length != nil && canSeek
        bar.accessibilityHint = canSeek ? nil : "当前来源暂时无法定位"
        if let length {
            bar.buffered = CGFloat(bufferedEnd / length)
            if !scrubbing { bar.value = CGFloat(shown / length) }
        }
        if !scrubbing {
            let time = Self.timeText(shown)
            elapsed.text = time
            bar.accessibilityValue = length.map { "\(time)，共 \(Self.timeText($0))" } ?? time
        }
    }

    private var bufferedEnd: Double {
        if compatibility != nil { return duration ?? position }
        let now = position
        for value in player?.currentItem?.loadedTimeRanges ?? [] {
            let range = value.timeRangeValue
            if range.start.seconds <= now + 0.5, range.end.seconds >= now { return range.end.seconds }
        }
        return now
    }

    // MARK: - 进度条与预览图

    private func barBegan() {
        clearPreview()
        scrubbing = true
        hiding?.cancel()
        soft.impactOccurred()
    }

    private func barMoved(_ value: CGFloat) {
        guard let duration else { return }
        let target = Double(value) * duration
        elapsed.text = Self.timeText(target)
        showPreview(at: target, x: bar.convert(CGPoint(x: bar.thumbX, y: 0), to: view).x)
    }

    private func barEnded(_ value: CGFloat?) {
        scrubbing = false
        clearPreview()
        if let value, let duration {
            host?.step(word: "拖进度")
            seek(to: Double(value) * duration, loose: true)
        }
        tickUi()
        keepChrome()
    }

    private func clearPreview() {
        previewTicket += 1
        previewWanted = nil
        previewShown = -1
        previewBusy = false
        generator?.cancelAllCGImageGeneration()
        preview.hide()
    }

    /// [x] 为 nil 时放在中间。
    private func showPreview(at seconds: Double, x: CGFloat?) {
        guard host?.previewAllowed == true, let item = player?.currentItem, item.status == .readyToPlay else { return }
        previewWanted = seconds
        let lowest = chromeShown && !locked ? line.frame.minY - 8 : view.bounds.height * 0.8
        preview.place(centerX: x ?? view.bounds.midX, bottom: lowest, in: view.bounds.inset(by: view.safeAreaInsets))
        makePreview(item)
    }

    /// 一次只取一张，取的时候又拖动了就接着取最新的位置。
    private func makePreview(_ item: AVPlayerItem) {
        guard !previewBusy, let wanted = previewWanted else { return }
        previewWanted = nil
        guard abs(wanted - previewShown) >= 1 else { return }
        if generator == nil || generatorItem !== item {
            let made = AVAssetImageGenerator(asset: item.asset)
            made.appliesPreferredTrackTransform = true
            made.maximumSize = CGSize(width: 360, height: 360)
            made.requestedTimeToleranceBefore = CMTime(seconds: 4, preferredTimescale: 600)
            made.requestedTimeToleranceAfter = CMTime(seconds: 4, preferredTimescale: 600)
            generator = made
            generatorItem = item
        }
        guard let generator else { return }
        previewBusy = true
        let ticket = previewTicket
        let time = NSValue(time: CMTime(seconds: wanted, preferredTimescale: 600))
        generator.generateCGImagesAsynchronously(forTimes: [time]) { [weak self] _, image, _, _, _ in
            let shot = image.map { UIImage(cgImage: $0) }
            DispatchQueue.main.async {
                guard let self, self.generator === generator, self.previewTicket == ticket else { return }
                self.previewBusy = false
                if let shot, self.scrubbing, self.player?.currentItem === item {
                    self.previewShown = wanted
                    self.preview.show(shot)
                }
                if self.scrubbing, let item = self.player?.currentItem { self.makePreview(item) }
            }
        }
    }

    // MARK: - 菜单与面板

    private func moreMenu() -> [UIMenuElement] {
        guard let host else { return [] }
        let gestures = UIMenu(title: "手势", image: UIImage(systemName: "hand.draw"), children: (0 ..< host.gestureCount).map { index in
            let on = host.gestureOn(index: index)
            return UIAction(title: host.gestureName(index: index), state: on ? .on : .off) { [weak self] _ in
                self?.host?.changeGesture(index: index, on: !on)
            }
        })
        let orientations: [(Int32, String, String)] = [
            (0, "跟随手机", "iphone"),
            (1, "固定横屏", "rectangle"),
            (2, "固定竖屏", "rectangle.portrait"),
        ]
        let direction = UIMenu(title: "屏幕方向", image: UIImage(systemName: "rotate.right"), children: orientations.map { mode, name, symbol in
            UIAction(title: name, image: UIImage(systemName: symbol), state: orientationMode == mode ? .on : .off) { [weak self] _ in
                self?.orient(mode)
            }
        })
        let television = UIAction(title: "投屏到 Piko 电脑", image: UIImage(systemName: "desktopcomputer")) { [weak self] _ in
            guard let self else { return }
            guard let id = host.castFileId else {
                self.tell(text: "只能投屏当前账号的网盘影片")
                return
            }
            let discovery = TelevisionDiscovery(style: .insetGrouped)
            discovery.media = { [weak self] in
                guard let self, host.castFileId == id else { return nil }
                return (id, Int(max(0, min(self.timelinePosition * 1000, 604_800_000))))
            }
            discovery.started = { [weak self] panel in
                guard let self, host.castFileId == id else { return }
                self.pauseForCast()
                self.computerPanel = panel
                self.present(panel, animated: true)
            }
            self.present(UINavigationController(rootViewController: discovery), animated: true)
        }
        let dlna = UIAction(title: "DLNA 投屏", image: UIImage(systemName: "tv.and.mediabox")) { [weak self] _ in
            self?.openDLNA()
        }
        if compatibility != nil {
            var actions: [UIMenuElement] = [playbackMenu(), direction, gestures, television, dlna]
            if let audio = compatibilityAudioMenu() {
                actions.append(audio)
            } else {
                let loading = compatibilityStart != nil || compatibility?.audioTracks.isEmpty == true
                actions.append(UIAction(title: loading ? "音轨尚未就绪" : "当前来源只有一条音轨",
                                        image: UIImage(systemName: "waveform"), attributes: .disabled) { _ in })
            }
            if zoomScale > 1 { actions.append(resetZoomAction()) }
            actions.append(UIAction(title: "切回系统解码，可用小窗和投屏", image: UIImage(systemName: "pip.enter")) { [weak self] _ in
                self?.host?.useNativePlayback()
            })
            return actions
        }
        let shape = UIMenu(title: "画面比例", image: UIImage(systemName: "aspectratio"), children: shapeMenu())
        let system = UIAction(title: "这个用系统播放器放", image: UIImage(systemName: "play.rectangle")) { [weak self] _ in self?.host?.useSystemPlayer() }
        var actions: [UIMenuElement] = [playbackMenu(), direction, shape, gestures, television, dlna, system]
        if zoomScale > 1 { actions.append(resetZoomAction()) }
        return actions
    }

    private func pauseLocal() {
        if let compatibility {
            compatibilityPlayingRequested = false
            compatibilityStart?.playing = false
            compatibilitySeek?.resumeFromMs = nil
            compatibility.pause()
        } else {
            player?.pause()
        }
        showState()
    }

    private func openDLNA() {
        guard let host else { return }
        let controls = DLNACastControls(host: host, startPosition: Int(max(0, min(timelinePosition, 35_999_999))), pausePhone: { [weak self] in
            self?.pauseForCast()
        }, close: { [weak self] message in
            self?.presentedViewController?.dismiss(animated: true) { [weak self] in
                if let message { self?.tell(text: message) }
            }
        })
        let controller = DLNACastController(rootView: controls)
        controller.modalPresentationStyle = .formSheet
        controller.isModalInPresentation = true
        present(controller, animated: true)
    }

    private func resetZoomAction() -> UIAction {
        UIAction(title: "恢复画面大小", image: UIImage(systemName: "arrow.down.right.and.arrow.up.left")) { [weak self] _ in
            self?.resetZoom()
        }
    }

    private func compatibilityAudioMenu() -> UIMenu? {
        guard let engine = compatibility, compatibilityStart == nil else { return nil }
        let tracks = engine.audioTracks
        guard tracks.count > 1 else { return nil }
        let selected = engine.selectedAudioTrack
        let rows = tracks.map { track in
            UIAction(title: track.title, state: track.id == selected ? .on : .off) { [weak self, weak engine] _ in
                guard let engine, self?.compatibility === engine else { return }
                engine.selectAudioTrack(track.id)
            }
        }
        return UIMenu(title: "音轨", image: UIImage(systemName: "waveform"), children: rows)
    }

    private func qualityMenu(known: Bool) -> [UIMenuElement] {
        guard let host else { return [] }
        let count = Int(host.qualityCount)
        let chosen = Int(host.qualityIndex)
        var rows: [UIMenuElement] = (0 ..< count).map { index in
            UIAction(title: host.qualityTitle(index: Int32(index)), state: index == chosen ? .on : .off) { [weak self] _ in
                self?.host?.chooseQuality(index: Int32(index))
            }
        }
        if !known || count < 2 {
            rows.append(UIAction(title: known ? "网盘没有转码" : "没问到别的清晰度", attributes: .disabled) { _ in })
        }
        let usual = Int(host.usualQualityIndex)
        let later = UIMenu(title: "默认清晰度", image: UIImage(systemName: "gearshape"), children: (0 ..< Int(host.usualQualityCount)).map { index in
            UIAction(title: host.usualQualityTitle(index: Int32(index)), state: index == usual ? .on : .off) { [weak self] _ in
                self?.host?.chooseUsualQuality(index: Int32(index))
            }
        })
        return [UIMenu(title: "", options: .displayInline, children: rows), later]
    }

    private func shapeMenu() -> [UIMenuElement] {
        let shapes: [(String, AVLayerVideoGravity)] = [("完整画面", .resizeAspect), ("铺满（裁掉边）", .resizeAspectFill), ("拉伸", .resize)]
        return shapes.map { name, value in
            UIAction(title: name, state: gravity == value ? .on : .off) { [weak self] _ in self?.use(value) }
        }
    }

    private func group(_ characteristic: AVMediaCharacteristic) -> AVMediaSelectionGroup? {
        // 没读好时问会卡住界面
        guard let item = player?.currentItem, item.status == .readyToPlay else { return nil }
        return item.asset.mediaSelectionGroup(forMediaCharacteristic: characteristic)
    }

    private func onlineSubtitleAction() -> UIAction {
        UIAction(title: "在线字幕", image: UIImage(systemName: "magnifyingglass")) { [weak self] _ in
            guard let self, let model = self.host?.onlineSubtitles else { return }
            PlayerMaker().showOnlineSubtitles(controller: self, subtitles: model)
        }
    }

    private func subtitleMenu() -> [UIMenuElement] {
        if let compatibility { return compatibilitySubtitleMenu(compatibility) }
        guard let host, let item = player?.currentItem else { return [] }
        let inner = group(.legible)
        let innerChosen = inner.flatMap { item.currentMediaSelection.selectedMediaOption(in: $0) }
        let outerChosen = Int(host.subtitleIndex)
        var lines: [UIMenuElement] = [UIAction(title: "不要字幕", state: outerChosen < 0 && innerChosen == nil ? .on : .off) { [weak self] _ in
            self?.host?.chooseSubtitle(index: -1)
            if let inner { item.select(nil, in: inner) }
        }]
        for index in 0 ..< Int(host.subtitleCount) {
            lines.append(UIAction(title: host.subtitleName(index: Int32(index)), state: index == outerChosen ? .on : .off) { [weak self] _ in
                if let inner { item.select(nil, in: inner) }
                self?.host?.chooseSubtitle(index: Int32(index))
            })
        }
        for option in inner?.options ?? [] {
            lines.append(UIAction(title: "内封 · " + option.displayName, state: option == innerChosen ? .on : .off) { [weak self] _ in
                self?.host?.chooseSubtitle(index: -1)
                if let inner { item.select(option, in: inner) }
            })
        }
        lines.append(onlineSubtitleAction())
        var menu: [UIMenuElement] = [UIMenu(title: "字幕", options: .displayInline, children: lines)]
        if let voices = group(.audible), voices.options.count > 1 {
            let chosen = item.currentMediaSelection.selectedMediaOption(in: voices)
            menu.append(UIMenu(title: "声音", options: .displayInline, children: voices.options.map { option in
                UIAction(title: option.displayName, state: option == chosen ? .on : .off) { _ in item.select(option, in: voices) }
            }))
        } else {
            let title = item.status == .readyToPlay ? "当前来源没有可切换的音轨" : "音轨尚未就绪"
            menu.append(UIAction(title: title, image: UIImage(systemName: "waveform"), attributes: .disabled) { _ in })
        }
        menu.append(UIAction(title: "字幕样式", image: UIImage(systemName: "textformat.size")) { [weak self] _ in self?.openStyle() })
        return menu
    }

    private func compatibilitySubtitleMenu(_ engine: VlcPlayback) -> [UIMenuElement] {
        guard let host else { return [] }
        let external = host.subtitleIndex
        let embedded = engine.selectedSubtitleTrack
        var rows: [UIMenuElement] = [UIAction(title: "不要字幕", state: external < 0 && embedded < 0 ? .on : .off) { [weak self] _ in
            self?.host?.chooseSubtitle(index: -1)
            self?.disableCompatibilitySubtitles()
        }]
        for index in 0 ..< host.subtitleCount {
            rows.append(UIAction(title: host.subtitleName(index: index), state: index == external ? .on : .off) { [weak self] _ in
                self?.disableCompatibilitySubtitles()
                self?.host?.chooseSubtitle(index: index)
            })
        }
        for track in engine.subtitleTracks {
            rows.append(UIAction(title: "内封 · " + track.title, state: track.id == embedded ? .on : .off) { [weak self, weak engine] _ in
                guard let engine, self?.compatibility === engine else { return }
                self?.host?.chooseSubtitle(index: -1)
                engine.selectSubtitleTrack(track.id)
            })
        }
        rows.append(onlineSubtitleAction())
        rows.append(UIAction(title: "字幕样式与时间偏移", image: UIImage(systemName: "textformat.size")) { [weak self] _ in
            self?.openStyle()
        })
        return rows
    }

    private func showPanel(_ title: String, _ content: UIView, reset: (() -> Void)? = nil) {
        closePanel()
        let made = PanelView(title: title, content: content, reset: reset) { [weak self] in self?.closePanel() }
        panel = made
        view.addSubview(made)
        made.place(in: view.bounds, insets: view.safeAreaInsets)
        made.alpha = 0
        UIView.animate(withDuration: 0.2) { made.alpha = 1 }
    }

    private func closePanel() {
        guard let panel else { return }
        self.panel = nil
        UIView.animate(withDuration: 0.15, animations: { panel.alpha = 0 }, completion: { _ in panel.removeFromSuperview() })
        keepChrome()
    }

    private func openSpeed() {
        let content = SpeedView(speed: speed, text: Self.speedText) { [weak self] value in self?.use(speed: value) }
        showPanel("倍速", content, reset: { [weak content] in content?.reset() })
    }

    private func openStyle() {
        guard let host else { return }
        var size = Float(host.subtitleSize)
        var place = Float(host.subtitlePosition)
        var shade = Float(host.subtitleShade)
        var delay = host.subtitleDelayMs
        let apply: () -> Void = { [weak self] in
            self?.host?.changeSubtitles(size: Int32(size), position: Int32(place), shade: Int32(shade), delayMs: delay)
        }
        let rows = [
            SliderRow("大小", low: 20, high: 72, step: 2, value: size, text: { "\(Int($0))" }) { size = $0; apply() },
            SliderRow("位置", low: 0, high: 100, step: 2, value: place, text: { $0 >= 100 ? "最下" : ($0 <= 0 ? "最上" : "\(Int($0))") }) { place = $0; apply() },
            SliderRow("底色", low: 0, high: 100, step: 5, value: shade, text: { $0 <= 0 ? "没有" : "\(Int(max(10, $0)))%" }) { shade = $0; apply() },
        ]
        let timing = UIButton(type: .system)
        timing.contentHorizontalAlignment = .fill
        timing.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
        var timingStyle = UIButton.Configuration.tinted()
        timingStyle.title = "字幕时间偏移"
        timingStyle.titleAlignment = .leading
        timingStyle.baseForegroundColor = .white
        timingStyle.baseBackgroundColor = .white
        timingStyle.cornerStyle = .medium
        timingStyle.image = Self.symbol("chevron.right", 11)
        timingStyle.imagePlacement = .trailing
        timingStyle.imagePadding = 10
        timingStyle.contentInsets = NSDirectionalEdgeInsets(top: 10, leading: 12, bottom: 10, trailing: 12)
        func showDelay(_ button: UIButton) {
            var configuration = timingStyle
            let sign = delay > 0 ? "+" : ""
            configuration.subtitle = "\(sign)\(Self.subtitleSeconds(delay)) 秒"
            button.configuration = configuration
        }
        showDelay(timing)
        timing.addAction(UIAction { [weak self, weak timing] _ in
            self?.editSubtitleDelay(delay) { [weak timing] value in
                guard let timing else { return }
                delay = value
                apply()
                showDelay(timing)
            }
        }, for: .touchUpInside)
        let note = UILabel()
        note.text = compatibility == nil ? "只影响外挂字幕，时间偏移仅在本次播放有效" : "样式用于外挂字幕，时间偏移也适用于内封字幕"
        note.textColor = UIColor.white.withAlphaComponent(0.6)
        note.font = .systemFont(ofSize: 12)
        note.numberOfLines = 0
        showPanel("字幕样式", Self.column([timing] + (rows as [UIView]) + [note]), reset: { [weak self] in
            self?.host?.resetSubtitles()
            // 和 SubtitleStylePrefs 的默认值一样
            (size, place, shade, delay) = (38, 100, 0, 0)
            for (row, value) in zip(rows, [size, place, shade]) { row.set(value) }
            showDelay(timing)
        })
    }

    private func editSubtitleDelay(_ delay: Int32, apply: @escaping (Int32) -> Void) {
        let alert = UIAlertController(
            title: "字幕时间偏移（秒）",
            message: "输入 −10 到 10 秒。负数提前，正数延后，0 恢复原时间。",
            preferredStyle: .alert
        )
        alert.addTextField {
            $0.keyboardType = .numbersAndPunctuation
            $0.clearButtonMode = .whileEditing
            $0.text = Self.subtitleSeconds(delay)
        }
        guard let field = alert.textFields?.first else { return }
        let confirm = UIAlertAction(title: "应用", style: .default) { _ in
            if let value = Self.subtitleDelayValue(field.text) { apply(value) }
        }
        confirm.isEnabled = Self.subtitleDelayValue(field.text) != nil
        field.addAction(UIAction { [weak field, weak confirm] _ in
            confirm?.isEnabled = Self.subtitleDelayValue(field?.text) != nil
        }, for: .editingChanged)
        alert.addAction(UIAlertAction(title: "取消", style: .cancel))
        alert.addAction(confirm)
        present(alert, animated: true)
    }

    private static func subtitleSeconds(_ delay: Int32) -> String {
        (Double(delay) / 1000).formatted(.number.locale(Locale(identifier: "en_US_POSIX")).precision(.fractionLength(0...3)))
    }

    private static func subtitleDelayValue(_ input: String?) -> Int32? {
        let text = input?.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: Locale.current.decimalSeparator ?? ".", with: ".")
            .replacingOccurrences(of: "−", with: "-")
        guard let text, let seconds = Double(text), (-10.0...10.0).contains(seconds) else { return nil }
        return Int32((seconds * 1000).rounded())
    }

    private func openQueue() {
        guard let host else { return }
        showPanel("列表", QueueView(host: host) { [weak self] index in
            self?.closePanel()
            self?.host?.playAt(index: index)
        })
    }

    private static func column(_ rows: [UIView]) -> UIView {
        let stack = UIStackView(arrangedSubviews: rows)
        stack.axis = .vertical
        stack.spacing = 14
        return stack
    }

    // MARK: - 横竖屏

    private func turn() {
        orient(landscape ? 2 : 1)
    }

    private func orient(_ mode: Int32) {
        orientationMode = mode
        turnButton.tintColor = mode == 0 ? .white : .systemYellow
        turnButton.accessibilityValue = mode == 0 ? "跟随手机" : "已固定方向"
        host?.step(word: "转屏")
        host?.orient(mode: mode)
        // 上面那一步要等一轮才改好。全屏盖着时外层界面不在窗口里，它发的转屏请求到不了，这里自己发
        DispatchQueue.main.async { [weak self] in
            if #available(iOS 16.0, *) { PikoAppDelegate.turn(in: self?.view.window?.windowScene) }
        }
    }

    // MARK: - 进出前后台、亮度

    private func listenToApp() {
        let center = NotificationCenter.default
        let on: (Notification.Name, @escaping (PlayerScreen) -> Void) -> Void = { name, act in
            self.notes.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                if let self { act(self) }
            })
        }
        on(UIApplication.willResignActiveNotification) { $0.restoreBrightness(forget: false) }
        on(UIApplication.didEnterBackgroundNotification) {
            $0.prompt?.dismiss(animated: false)
            $0.schedulePrivacyLock()
            $0.handleBackground()
        }
        on(UIApplication.protectedDataWillBecomeUnavailableNotification) { $0.handleBackground(lock: true) }
        on(AVPlayerItem.didPlayToEndTimeNotification) { screen in
            guard screen.compatibility == nil, let duration = screen.duration, screen.position >= duration - 0.5 else { return }
            screen.clearMedia()
            screen.releaseAudio()
        }
        notes.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            guard let self, let type = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt else { return }
            self.interrupted = type == AVAudioSession.InterruptionType.began.rawValue
            if self.interrupted { self.pauseLocal() }
        })
        notes.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] note in
            guard let reason = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  reason == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue else { return }
            self?.pauseLocal()
        })
        on(UIApplication.didBecomeActiveNotification) { $0.returned() }
    }

    /// 关掉以后又被拿来用：重新听。
    private func listen() {
        if notes.isEmpty { listenToApp() }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        askIfNeeded()
    }

    private func schedulePrivacyLock() {
        guard PrivacyLock.shared.isEnabled(), Self.current === self else { return }
        lockCheck?.cancel()
        let delay = TimeInterval(PrivacyLock.shared.delaySeconds())
        if delay == 0 { privacyChanged(true); return }
        let check = DispatchWorkItem { [weak self] in
            guard UIApplication.shared.applicationState == .background else { return }
            self?.privacyChanged(true)
        }
        lockCheck = check
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: check)
    }

    private func returned() {
        lockCheck?.cancel()
        pipCheck?.cancel()
        guard !privacyBlocked, Self.current === self else { return }
        if compatibility == nil { picture.playerLayer.player = player }
        if let reason { tell(text: reason); self.reason = nil }
        choice = nil
        showState()
        askIfNeeded()
        if let wantedBrightness, view.window != nil {
            savedBrightness = screen.brightness
            screen.brightness = wantedBrightness
        }
        // 从桌面回来，界面还在：小窗收回来
        if pip?.isPictureInPictureActive == true, view.window != nil { restoring = true; pip?.stopPictureInPicture() }
    }

    private func restoreBrightness(forget: Bool) {
        if let savedBrightness { screen.brightness = savedBrightness }
        savedBrightness = nil
        if forget { wantedBrightness = nil }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        restoreBrightness(forget: true)
    }

    // MARK: - 小窗

    private func preparePip() {
        guard pip == nil, AVPictureInPictureController.isPictureInPictureSupported() else { return }
        let made = AVPictureInPictureController(contentSource: .init(playerLayer: picture.playerLayer))
        made.delegate = self
        pip = made
    }

    private func startPip() {
        guard let pip, !privacyBlocked, pip.isPictureInPicturePossible, !pip.isPictureInPictureActive else {
            return reportPipFailure("当前视频暂时无法使用画中画")
        }
        pipByButton = true
        pip.startPictureInPicture()
    }

    #if DEBUG && targetEnvironment(simulator)
    func checkCompatibilityWhileLoading() {
        final class Choice: NSObject, IosCompatibilityAction {
            var count = 0
            func choose() { count += 1 }
        }
        let choice = Choice()
        detach(waitingFor: "Loading fixture")
        preparingCompatibility(action: choice)
        precondition(player == nil && !compatibilityButton.isHidden && compatibilityButton.isEnabled)
        precondition(chrome.isUserInteractionEnabled && outputs.isUserInteractionEnabled)
        compatibilityButton.sendActions(for: .touchUpInside)
        precondition(choice.count == 1 && earlyCompatibility == nil)
        preparingCompatibility(action: nil)
        precondition(compatibilityButton.isHidden)
        close()
    }

    var compatibilityCheckTimelineMs: Int64 { Int64(Double(bar.value) * Double(durationMs)) }
    var compatibilityCheckZoom: CGFloat { picture.transform.a }
    var compatibilityCheckCanSeek: Bool { bar.isEnabled }
    var compatibilityCheckAudioMenuCount: Int { compatibilityAudioMenu()?.children.count ?? 0 }
    var compatibilityCheckAudioTrack: Int32? { compatibility?.selectedAudioTrack }
    var compatibilityCheckSubtitleTrack: Int32? { compatibility?.selectedSubtitleTrack }

    func compatibilityCheckSelectSubtitle() -> Int32? {
        guard let engine = compatibility, let track = engine.subtitleTracks.first else { return nil }
        engine.selectSubtitleTrack(track.id)
        return track.id
    }

    func compatibilityCheckSwitchAudio() -> Int32? {
        guard let engine = compatibility,
              let other = engine.audioTracks.first(where: { $0.id != engine.selectedAudioTrack }) else { return nil }
        engine.selectAudioTrack(other.id)
        return other.id
    }

    func startLocalCompatibilityCheck(path: String) -> Bool {
        loadViewIfNeeded()
        player = AVPlayer()
        return playLocalCompatibility(path: path, startMs: 0, playing: true, rate: 1)
    }
    #endif
}

extension PlayerScreen: AVPictureInPictureControllerDelegate {
    func pictureInPictureControllerWillStartPictureInPicture(_ controller: AVPictureInPictureController) {
        pipOn = true
        restoring = false
        closePanel()
        host?.pipStarting()
    }

    func pictureInPictureControllerDidStartPictureInPicture(_ controller: AVPictureInPictureController) {
        // 点按钮进的小窗：收起界面，接着翻别的。回桌面时自动进的留着界面
        if privacyBlocked || !UIApplication.shared.isProtectedDataAvailable { handleBackground(lock: true) }
        else if pipByButton { presentingViewController?.dismiss(animated: true) }
        pipByButton = false
    }

    func pictureInPictureController(_ controller: AVPictureInPictureController, failedToStartPictureInPictureWithError error: any Error) {
        pipOn = false
        pipByButton = false
        host?.pipFailed()
        reportPipFailure("画中画启动失败（\((error as NSError).code)）")
    }

    func pictureInPictureControllerDidStopPictureInPicture(_ controller: AVPictureInPictureController) {
        pipOn = false
        if !restoring { pauseLocal() }
        restoring = false
        host?.pipStopped()
    }

    @objc(pictureInPictureController:restoreUserInterfaceForPictureInPictureStopWithCompletionHandler:)
    func pictureInPictureController(
        _ controller: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        guard let host else { return completionHandler(false) }
        restoring = true
        host.pipRestore(reply: Reply { [weak self] ok in
            if !ok { self?.restoring = false }
            completionHandler(ok)
        })
    }
}

private final class Reply: NSObject, IosPlayerReply {
    private var answer: ((Bool) -> Void)?

    init(_ answer: @escaping (Bool) -> Void) {
        self.answer = answer
    }

    func done(ok: Bool) {
        answer?(ok)
        answer = nil
    }
}

extension PlayerScreen {
    private var exitMode: ExitMode { choice ?? PlaybackPreferences.mode }
    private var requested: Bool {
        if let compatibility { return compatibilityPlayingRequested && compatibility.state != .ended && !compatibilityFailed }
        return player.map { $0.timeControlStatus != .paused } ?? false
    }
    private var canJump: Bool {
        guard duration != nil else { return false }
        if let compatibility { return compatibilityStart == nil && compatibility.isSeekable }
        guard let item = player?.currentItem, item.status == .readyToPlay else { return false }
        return !item.seekableTimeRanges.isEmpty
    }

    private func activateMedia() {
        guard host != nil else { return }
        if let old = Self.current, old !== self {
            old.pauseLocal()
            old.clearMedia()
        }
        Self.current = self
        clearMedia()
        media = PlaybackMedia { [weak self] command in self?.command(command) ?? false }
        updateMedia()
    }

    private func clearMedia() {
        media?.end()
        media = nil
    }

    private func releaseAudio() {
        guard Self.current === self else { return }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    func invalidateAccount() {
        pauseLocal()
        presentedViewController?.dismiss(animated: false)
        close()
        presentingViewController?.dismiss(animated: false)
    }

    private func updateMedia() {
        guard Self.current === self, let host, let player else { return }
        if compatibilityFailed || compatibility?.state == .ended || (compatibility == nil && player.currentItem?.status == .failed) {
            if media != nil { clearMedia(); releaseAudio() }
            return
        }
        guard let media else { return }
        let time: Double
        let rate: Float
        if let compatibility {
            time = Double(compatibility.positionMs) / 1000
            rate = compatibilityStart == nil && compatibilitySeek == nil && compatibility.isPlaying ? compatibility.rate : 0
        } else {
            time = player.currentTime().seconds
            rate = pendingSeek == nil && player.timeControlStatus == .playing ? player.rate : 0
        }
        media.update(host: host, duration: duration, time: time.isFinite ? max(0, time) : 0, rate: rate,
                     seekable: canJump, privateMode: privacyBlocked || !UserDefaults.standard.bool(forKey: PlaybackPreferences.reveal))
    }

    private func command(_ action: PlaybackMedia.Command) -> Bool {
        guard let host, media != nil, Self.current === self, !casting else { return false }
        let blocked = privacyBlocked || !UIApplication.shared.isProtectedDataAvailable
        if blocked && !UserDefaults.standard.bool(forKey: PlaybackPreferences.lock) {
            if case .pause = action { pauseLocal(); return true }
            return false
        }
        switch action {
        case .pause: pauseLocal()
        case .play, .toggle:
            if requested {
                if case .toggle = action { pauseLocal() }
            } else {
                guard !interrupted, compatibilityStart == nil, !privacyBlocked || UserDefaults.standard.bool(forKey: PlaybackPreferences.lock) else { return false }
                togglePlay()
            }
        case .next:
            guard host.hasNext, !blocked else { return false }
            host.playNext()
        case .previous:
            guard host.hasPrevious, !blocked else { return false }
            host.playPrevious()
        case .skip(let seconds):
            guard canJump else { return false }
            seek(to: timelinePosition + seconds, loose: false)
        case .seek(let seconds):
            guard canJump, seconds.isFinite else { return false }
            seek(to: seconds, loose: false)
        }
        return true
    }

    func preferencesChanged(resetChoice: Bool = false) {
        if resetChoice { choice = nil }
        showState()
        if resetChoice { askIfNeeded() }
    }

    private func askIfNeeded() {
        guard exitMode == .ask, !privacyBlocked, !casting, viewIfLoaded?.window != nil,
              presentedViewController == nil, UIApplication.shared.applicationState == .active else { return }
        let alert = UIAlertController(title: "本次离开应用时", message: "画中画会在其他应用上方显示真实视频。未选择时暂停。", preferredStyle: .alert)
        for mode in [ExitMode.pause, .audio, .pip] {
            alert.addAction(UIAlertAction(title: mode.label, style: .default) { [weak self] _ in
                self?.choice = mode
                self?.showState()
            })
        }
        prompt = alert
        present(alert, animated: true)
    }

    private func playbackMenu() -> UIMenu {
        let audio = UIAction(title: "仅音频", image: UIImage(systemName: "headphones"), state: choice == .audio ? .on : .off) { [weak self] _ in
            guard let self else { return }
            self.choice = self.choice == .audio ? nil : .audio
            self.showState()
            self.tell(text: self.choice == .audio ? "本次离开应用后只听声音" : "已恢复后台设置")
        }
        let settings = UIAction(title: "后台与画中画", image: UIImage(systemName: "gearshape")) { [weak self] _ in
            self?.present(UIHostingController(rootView: PlaybackSettings()), animated: true)
        }
        let sleep = UIMenu(title: "睡眠定时器", children: [0, 15, 30, 60].map { minutes in
            UIAction(title: minutes == 0 ? "取消定时" : "\(minutes) 分钟") { [weak self] _ in
                guard let self else { return }
                self.sleepTimer?.invalidate()
                self.sleepTimer = nil
                guard minutes > 0 else { return }
                self.sleepTimer = Timer.scheduledTimer(withTimeInterval: Double(minutes * 60), repeats: false) { [weak self] _ in
                    DispatchQueue.main.async { self?.pauseLocal() }
                }
            }
        })
        var items: [UIMenuElement] = [audio, settings, sleep]
        if computerPanel != nil {
            items.insert(UIAction(title: "返回电脑投屏控制", image: UIImage(systemName: "desktopcomputer")) { [weak self] _ in
                guard let self, let panel = self.computerPanel else { return }
                self.present(panel, animated: true)
            }, at: 0)
        }
        return UIMenu(title: "", options: .displayInline, children: items)
    }

    private func pauseForCast() {
        casting = true
        pauseLocal()
        clearMedia()
        releaseAudio()
    }

    private func handleBackground(lock: Bool = false, failed: Bool = false) {
        guard Self.current === self, !casting, let player else { return }
        let isLocked = lock || privacyBlocked || !UIApplication.shared.isProtectedDataAvailable
        let mode: ExitMode = pipOn || pipByButton ? .pip : exitMode
        let possible = !failed && compatibility == nil && !player.isExternalPlaybackActive &&
            (pipOn || pip?.isPictureInPicturePossible == true)
        let outcome = PlaybackPolicy.exit(mode: mode, playing: requested, locked: isLocked,
                                          lockAudio: UserDefaults.standard.bool(forKey: PlaybackPreferences.lock),
                                          pipPossible: possible, fallbackAudio: UserDefaults.standard.bool(forKey: PlaybackPreferences.fallback))
        if mode == .pip && !possible && !isLocked && requested {
            reason = compatibility == nil ? "系统画中画不可用，请检查系统设置和播放状态" : "兼容解码不支持画中画，可切回系统解码"
        }
        if outcome == .pip {
            if !pipOn {
                let check = DispatchWorkItem { [weak self] in
                    guard let self, !self.pipOn, UIApplication.shared.applicationState == .background else { return }
                    self.handleBackground(failed: true)
                }
                pipCheck?.cancel()
                pipCheck = check
                DispatchQueue.main.asyncAfter(deadline: .now() + 1, execute: check)
            }
            return
        }
        pipCheck?.cancel()
        if pipOn { restoring = true; pip?.stopPictureInPicture() }
        if outcome == .pause { pauseLocal() }
        if compatibility == nil && !player.isExternalPlaybackActive { picture.playerLayer.player = nil }
        updateMedia()
    }

    func privacyChanged(_ blocked: Bool) {
        guard privacyBlocked != blocked else { return }
        privacyBlocked = blocked
        if blocked { handleBackground(lock: true) }
        else if UIApplication.shared.applicationState == .active { returned() }
        updateMedia()
    }

    private func reportPipFailure(_ text: String) {
        if UIApplication.shared.applicationState == .active {
            tell(text: text)
        } else {
            handleBackground(failed: true)
            reason = text
        }
    }
}
