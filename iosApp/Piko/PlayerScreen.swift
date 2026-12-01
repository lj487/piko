import AVFoundation
import AVKit
import PikoKit
import UIKit

/// 做自绘的播放界面，在 `PikoApp.swift` 里注册。
final class PlayerMaker: NSObject, IosPlayerMaker {
    func make() -> any IosPlayerScreen { PlayerScreen() }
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
    private var speed: Float = 1
    private var gravity = AVLayerVideoGravity.resizeAspect
    private var closed = false

    // 画面，从下到上
    private let picture = PictureView()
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
    private let remaining = UIButton(type: .custom)
    private let line = UIStackView()
    private let closeButton = GlassButton()
    private let unlockButton = GlassButton()
    private let transport = TransportControls()
    private let listButton = UIButton(type: .custom)
    private let pipButton = UIButton(type: .custom)
    private let lockButton = UIButton(type: .custom)
    private let holdButton = UIButton(type: .custom)
    private let subtitleButton = UIButton(type: .custom)
    private let speedButton = UIButton(type: .custom)
    private let qualityButton = UIButton(type: .custom)
    private let shapeButton = UIButton(type: .custom)
    private let turnButton = UIButton(type: .custom)
    private let moreButton = UIButton(type: .custom)
    private let route = AVRoutePickerView()
    private lazy var outputs = ControlGroup([listButton, route, pipButton])
    private lazy var leftGroup = ControlGroup([lockButton, holdButton, subtitleButton])
    private lazy var rightGroup = ControlGroup([qualityButton, speedButton, shapeButton, turnButton, moreButton])
    private var lineInRow: [NSLayoutConstraint] = []
    private var lineAboveRow: [NSLayoutConstraint] = []
    private var lineIsAbove: Bool?

    private var chromeShown = true
    private var locked = false
    private var held = false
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
    private var pipOn = false
    private var pipByButton = false

    private var generator: AVAssetImageGenerator?
    private weak var generatorItem: AVPlayerItem?
    private var previewWanted: Double?
    private var previewShown = -1.0
    private var previewBusy = false

    private let soft = UIImpactFeedbackGenerator(style: .light)
    private let rigid = UIImpactFeedbackGenerator(style: .rigid)

    // MARK: - IosPlayerScreen

    var controller: UIViewController { self }
    var overlay: UIView {
        loadViewIfNeeded()
        return subtitles
    }

    private var videoRect: CGRect {
        let rect = picture.playerLayer.videoRect
        let shown = rect.intersection(picture.bounds)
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
        self.player = player
        self.host = host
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
        elapsed.text = "--:--"
        remaining.setTitle("--:--", for: .normal)
        showWaiting(true)
        showChrome(true)
    }

    func close() {
        guard !closed else { return }
        closed = true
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
        transport.next.isEnabled = host.hasNext
        listButton.isEnabled = host.queueCount > 1
        let skip = Int(host.skipSeconds)
        transport.back.setImage(Self.skipImage("gobackward", skip), for: .normal)
        transport.forward.setImage(Self.skipImage("goforward", skip), for: .normal)
        speedButton.setTitle(Self.speedText(speed), for: .normal)
        qualityButton.setTitle(host.qualityName, for: .normal)
        (panel?.content as? QueueView)?.reload()
        showState()
    }

    var pictureReady: Bool { picture.playerLayer.isReadyForDisplay }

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

    var durationMs: Int64 {
        guard let seconds = duration else { return 0 }
        return Int64(seconds * 1000)
    }

    var positionMs: Int64 { Int64(position * 1000) }

    var playing: Bool { (player?.rate ?? 0) > 0 }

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
        scrubbing = true
        let delta = Double(targetMs - startMs) / 1000
        let sign = delta < 0 ? "−" : "+"
        let text = "\(Self.timeText(Double(targetMs) / 1000))  \(sign)\(Self.timeText(abs(delta)))"
        hud.show(cancelled ? "松手取消" : text, symbol: cancelled ? "xmark.circle" : (delta < 0 ? "backward.fill" : "forward.fill"))
        guard !cancelled else { return preview.hide() }
        showPreview(at: Double(targetMs) / 1000, x: nil)
        if let duration { bar.value = CGFloat(Double(targetMs) / 1000 / duration) }
    }

    func seekEnded(targetMs: Int64) {
        scrubbing = false
        preview.hide()
        hud.hide(after: 0.4)
        if targetMs >= 0 {
            host?.step(word: "划进度")
            seek(to: Double(targetMs) / 1000, loose: true)
        }
        tickUi()
    }

    var brightness: Float { Float(screen.brightness) }
    var volume: Float { player?.volume ?? 1 }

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
        player?.volume = value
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
            guard player.rate > 0 else { return }
            fastOn = true
            player.rate = host.fastRate
            hud.show("\(Self.speedText(host.fastRate)) 快放", symbol: "forward.fill")
        } else if fastOn {
            fastOn = false
            if player.rate > 0 { player.rate = speed }
            hud.hide(after: 0)
        }
    }

    func pinched(fill: Bool) {
        use(fill ? .resizeAspectFill : .resizeAspect)
        hud.show(fill ? "铺满" : "完整画面", symbol: fill ? "arrow.up.left.and.arrow.down.right" : "arrow.down.right.and.arrow.up.left")
        hud.hide(after: 0.6)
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
        for part in [picture, subtitles, fingers, chrome] {
            part.frame = view.bounds
            part.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            view.addSubview(part)
        }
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
        let above = view.bounds.width < 600
        // 窄的时候放不下，画面比例在“更多”里
        shapeButton.isHidden = above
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
        setUp(pipButton, "pip.enter", 17, "小窗") { [weak self] in self?.startPip() }
        pipButton.isHidden = !AVPictureInPictureController.isPictureInPictureSupported()
        route.tintColor = .white
        route.activeTintColor = .systemYellow
        route.prioritizesVideoDevices = true
        route.accessibilityLabel = "投屏"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 16, weight: .semibold)
        titleLabel.lineBreakMode = .byTruncatingMiddle
        titleLabel.layer.shadowColor = UIColor.black.cgColor
        titleLabel.layer.shadowOffset = CGSize(width: 0, height: 1)
        titleLabel.layer.shadowRadius = 3
        titleLabel.layer.shadowOpacity = 0.45
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        titleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        let top = PassStack(arrangedSubviews: [closeButton, titleLabel, outputs])
        top.alignment = .center
        top.spacing = 12

        setUp(lockButton, "lock.open", 17, "锁住屏幕") { [weak self] in self?.toggleLock() }
        setUp(holdButton, "lock.rotation", 18, "固定方向") { [weak self] in self?.toggleHold() }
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
            host.loadQualities(reply: PlayerReply { [weak self] ok in done(self?.qualityMenu(known: ok) ?? []) })
        }])
        qualityButton.addAction(UIAction { [weak self] _ in self?.keepChrome(10) }, for: .menuActionTriggered)
        setUp(shapeButton, "aspectratio", 17, "画面比例", menu: { [weak self] in self?.shapeMenu() ?? [] })
        setUp(turnButton, "rotate.right", 18, "转成横屏") { [weak self] in self?.turn() }
        turnButton.menu = UIMenu(title: "", children: [
            UIAction(title: "跟着手机转", image: UIImage(systemName: "iphone")) { [weak self] _ in self?.orient(0) },
            UIAction(title: "横屏", image: UIImage(systemName: "rectangle")) { [weak self] _ in self?.orient(1) },
            UIAction(title: "竖屏", image: UIImage(systemName: "rectangle.portrait")) { [weak self] _ in self?.orient(2) },
        ])
        setUp(moreButton, "ellipsis", 18, "更多", menu: { [weak self] in self?.moreMenu() ?? [] })

        for label in [elapsed, remaining.titleLabel].compactMap({ $0 }) {
            label.textColor = .white
            label.font = .monospacedDigitSystemFont(ofSize: 13, weight: .semibold)
        }
        elapsed.text = "--:--"
        elapsed.setContentCompressionResistancePriority(.required, for: .horizontal)
        elapsed.setContentHuggingPriority(.required, for: .horizontal)
        remaining.setTitle("--:--", for: .normal)
        remaining.setTitleColor(.white, for: .normal)
        remaining.accessibilityLabel = "总长或还剩多久"
        remaining.setContentCompressionResistancePriority(.required, for: .horizontal)
        remaining.setContentHuggingPriority(.required, for: .horizontal)
        remaining.addAction(UIAction { [weak self] _ in self?.switchRemaining() }, for: .touchUpInside)
        bar.onBegin = { [weak self] in self?.barBegan() }
        bar.onMove = { [weak self] value in self?.barMoved(value) }
        bar.onEnd = { [weak self] value in self?.barEnded(value) }
        for part in [elapsed, bar, remaining] as [UIView] { line.addArrangedSubview(part) }
        line.alignment = .center
        line.spacing = 10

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
            line.centerYAnchor.constraint(equalTo: leftGroup.centerYAnchor),
        ]
        lineAboveRow = [
            line.leadingAnchor.constraint(equalTo: area.leadingAnchor, constant: 4),
            line.trailingAnchor.constraint(equalTo: area.trailingAnchor, constant: -4),
            line.bottomAnchor.constraint(equalTo: leftGroup.topAnchor, constant: -8),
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
            line.heightAnchor.constraint(equalToConstant: 40),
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
        setUp(transport.next, nil, 0, "下一个") { [weak self] in self?.host?.playNext() }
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
        UIView.animate(withDuration: 0.25, delay: 0, options: [.beginFromCurrentState, .allowUserInteraction]) {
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
            // 停着、在拖、开着面板、还没放起来时留着
            let busy = !self.locked && (!self.playing || self.scrubbing || self.panel != nil || self.player == nil)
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

    fileprivate func finger(_ phase: UITouch.Phase, _ number: Int32, _ point: CGPoint) {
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
        guard let seconds = player?.currentItem?.duration.seconds, seconds.isFinite, seconds > 0 else { return nil }
        return seconds
    }

    private var position: Double {
        if let pendingSeek { return pendingSeek }
        guard let seconds = player?.currentTime().seconds, seconds.isFinite else { return 0 }
        return max(0, seconds)
    }

    private func togglePlay() {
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
        let step = Double(host.skipSeconds) * side
        let now = CACurrentMediaTime()
        // 接着点的加在一起显示
        skipTotal = now - skipAt < 1 && skipTotal * step > 0 ? skipTotal + step : step
        skipAt = now
        seek(to: position + step, loose: false)
        hud.show("\(side < 0 ? "后退" : "前进") \(Int(abs(skipTotal))) 秒", symbol: side < 0 ? "backward.fill" : "forward.fill")
        hud.hide(after: 0.8)
    }

    /// 拖出来的位置不用太准，准了要多等。
    private func seek(to seconds: Double, loose: Bool) {
        guard let player, player.currentItem?.status == .readyToPlay else { return }
        let end = duration.map { max(0, $0 - 0.5) } ?? .greatestFiniteMagnitude
        let target = max(0, min(seconds, end))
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
        if let player {
            if #available(iOS 16.0, *) { player.defaultRate = speed }
            if player.rate > 0, !fastOn { player.rate = speed }
        }
        speedButton.setTitle(Self.speedText(speed), for: .normal)
    }

    private func use(_ value: AVLayerVideoGravity) {
        gravity = value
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
        generator?.cancelAllCGImageGeneration()
        generator = nil
        generatorItem = nil
        previewWanted = nil
        previewBusy = false
        previewShown = -1
        scrubbing = false
        pendingSeek = nil
        seekTicket += 1
        fastOn = false
        picture.playerLayer.player = nil
        player = nil
        host = nil
        if isViewLoaded {
            preview.hide()
            hud.hide(after: 0)
        }
    }

    private func showState() {
        guard isViewLoaded, let player else { return }
        let item = player.currentItem
        let failed = item?.status == .failed
        let waiting = player.timeControlStatus == .waitingToPlayAtSpecifiedRate || item == nil || item?.status == .unknown
        let going = player.timeControlStatus != .paused
        transport.play.setImage(Self.symbol(going ? "pause.fill" : "play.fill", 28), for: .normal)
        showWaiting(waiting && !failed)
        if failed, !stuck {
            notice.text = "放不了这个视频"
        } else if player.isExternalPlaybackActive {
            notice.text = "正在投屏"
        }
        notice.isHidden = !(failed || stuck || player.isExternalPlaybackActive)
        retry.isHidden = !(failed || stuck)
        if #unavailable(iOS 16.0), player.rate > 0, !fastOn, abs(player.rate - speed) > 0.01 { player.rate = speed }
        pip?.canStartPictureInPictureAutomaticallyFromInline = going && !failed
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
        guard chromeShown, !locked, isViewLoaded, player != nil else { return }
        let length = duration
        let left = UserDefaults.standard.bool(forKey: Self.remainingKey)
        let end = length.map { left ? "-" + Self.timeText(max(0, $0 - position)) : Self.timeText($0) } ?? "--:--"
        if remaining.title(for: .normal) != end {
            UIView.performWithoutAnimation {
                remaining.setTitle(end, for: .normal)
                remaining.layoutIfNeeded()
            }
        }
        bar.isEnabled = length != nil
        if let length {
            bar.buffered = CGFloat(bufferedEnd / length)
            if !scrubbing { bar.value = CGFloat(position / length) }
        }
        if !scrubbing { elapsed.text = Self.timeText(position) }
    }

    private var bufferedEnd: Double {
        let now = position
        for value in player?.currentItem?.loadedTimeRanges ?? [] {
            let range = value.timeRangeValue
            if range.start.seconds <= now + 0.5, range.end.seconds >= now { return range.end.seconds }
        }
        return now
    }

    // MARK: - 进度条与预览图

    private func barBegan() {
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
        preview.hide()
        if let value, let duration {
            host?.step(word: "拖进度")
            seek(to: Double(value) * duration, loose: true)
        }
        tickUi()
        keepChrome()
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
        let time = NSValue(time: CMTime(seconds: wanted, preferredTimescale: 600))
        generator.generateCGImagesAsynchronously(forTimes: [time]) { [weak self] _, image, _, _, _ in
            let shot = image.map { UIImage(cgImage: $0) }
            DispatchQueue.main.async {
                guard let self, self.generator === generator else { return }
                self.previewBusy = false
                if let shot, self.scrubbing {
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
        let style = UIAction(title: "字幕样式", image: UIImage(systemName: "textformat.size")) { [weak self] _ in self?.openStyle() }
        let shape = UIMenu(title: "画面比例", image: UIImage(systemName: "aspectratio"), children: shapeMenu())
        let system = UIAction(title: "这个用系统播放器放", image: UIImage(systemName: "play.rectangle")) { [weak self] _ in self?.host?.useSystemPlayer() }
        return [shape, gestures, style, system]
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

    private func subtitleMenu() -> [UIMenuElement] {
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
        var menu: [UIMenuElement] = [UIMenu(title: "字幕", options: .displayInline, children: lines)]
        if let voices = group(.audible), voices.options.count > 1 {
            let chosen = item.currentMediaSelection.selectedMediaOption(in: voices)
            menu.append(UIMenu(title: "声音", options: .displayInline, children: voices.options.map { option in
                UIAction(title: option.displayName, state: option == chosen ? .on : .off) { _ in item.select(option, in: voices) }
            }))
        }
        menu.append(UIAction(title: "字幕样式", image: UIImage(systemName: "textformat.size")) { [weak self] _ in self?.openStyle() })
        return menu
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
        var delay = Float(host.subtitleDelayMs) / 1000
        let apply: () -> Void = { [weak self] in
            self?.host?.changeSubtitles(size: Int32(size), position: Int32(place), shade: Int32(shade), delayMs: Int32((delay * 1000).rounded()))
        }
        let rows = [
            SliderRow("大小", low: 20, high: 72, step: 2, value: size, text: { "\(Int($0))" }) { size = $0; apply() },
            SliderRow("位置", low: 0, high: 100, step: 2, value: place, text: { $0 >= 100 ? "最下" : ($0 <= 0 ? "最上" : "\(Int($0))") }) { place = $0; apply() },
            SliderRow("底色", low: 0, high: 100, step: 5, value: shade, text: { $0 <= 0 ? "没有" : "\(Int(max(10, $0)))%" }) { shade = $0; apply() },
            SliderRow("早晚", low: -10, high: 10, step: 0.1, value: delay, text: { abs($0) < 0.05 ? "不动" : String(format: $0 > 0 ? "晚 %.1f 秒" : "早 %.1f 秒", abs($0)) }) { delay = $0; apply() },
        ]
        let note = UILabel()
        note.text = "只管外挂字幕；早晚只对这一次有效"
        note.textColor = UIColor.white.withAlphaComponent(0.6)
        note.font = .systemFont(ofSize: 12)
        showPanel("字幕样式", Self.column((rows as [UIView]) + [note]), reset: { [weak self] in
            self?.host?.resetSubtitles()
            // 和 SubtitleStylePrefs 的默认值一样
            (size, place, shade, delay) = (38, 100, 0, 0)
            for (row, value) in zip(rows, [size, place, shade, delay]) { row.set(value) }
        })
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

    /// 固定在现在这个方向，再按一下又跟着手机转。
    private func toggleHold() {
        orient(held ? 0 : (landscape ? 1 : 2))
        hud.show(held ? "方向固定了" : "跟着手机转", symbol: held ? "lock.rotation" : "iphone")
        hud.hide(after: 0.8)
    }

    private func orient(_ mode: Int32) {
        held = mode != 0
        holdButton.tintColor = held ? .systemYellow : .white
        holdButton.accessibilityLabel = held ? "跟着手机转" : "固定方向"
        host?.step(word: "转屏")
        host?.orient(mode: mode)
        // 上面那一步要等一轮才改好。全屏盖着时外层界面不在窗口里，它发的转屏请求到不了，这里自己发
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if #available(iOS 16.0, *) {
                self.setNeedsUpdateOfSupportedInterfaceOrientations()
                let wanted = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: PikoAppDelegate.orientationMask)
                self.view.window?.windowScene?.requestGeometryUpdate(wanted) { _ in }
            }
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
        on(UIApplication.didBecomeActiveNotification) { $0.returned() }
    }

    /// 关掉以后又被拿来用：重新听。
    private func listen() {
        if notes.isEmpty { listenToApp() }
    }

    private func returned() {
        if let wantedBrightness, view.window != nil {
            savedBrightness = screen.brightness
            screen.brightness = wantedBrightness
        }
        // 从桌面回来，界面还在：小窗收回来
        if pip?.isPictureInPictureActive == true, view.window != nil { pip?.stopPictureInPicture() }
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
        guard let pip, pip.isPictureInPicturePossible, !pip.isPictureInPictureActive else { return }
        pipByButton = true
        pip.startPictureInPicture()
    }
}

extension PlayerScreen: AVPictureInPictureControllerDelegate {
    func pictureInPictureControllerWillStartPictureInPicture(_ controller: AVPictureInPictureController) {
        pipOn = true
        closePanel()
        host?.pipStarting()
    }

    func pictureInPictureControllerDidStartPictureInPicture(_ controller: AVPictureInPictureController) {
        // 点按钮进的小窗：收起界面，接着翻别的。回桌面时自动进的留着界面
        if pipByButton { presentingViewController?.dismiss(animated: true) }
        pipByButton = false
    }

    func pictureInPictureController(_ controller: AVPictureInPictureController, failedToStartPictureInPictureWithError error: any Error) {
        pipOn = false
        pipByButton = false
        host?.pipFailed()
    }

    func pictureInPictureControllerDidStopPictureInPicture(_ controller: AVPictureInPictureController) {
        pipOn = false
        host?.pipStopped()
    }

    @objc(pictureInPictureController:restoreUserInterfaceForPictureInPictureStopWithCompletionHandler:)
    func pictureInPictureController(
        _ controller: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        guard let host else { return completionHandler(false) }
        host.pipRestore(reply: Reply(completionHandler))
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

// MARK: - 小部件

private final class PictureView: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }
    var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
}

/// 自己不接触摸，只有上面的按钮接。
private final class PassView: UIView {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self ? nil : hit
    }
}

private final class PassStack: UIStackView {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self ? nil : hit
    }
}

private final class ShadeView: UIView {
    override class var layerClass: AnyClass { CAGradientLayer.self }

    init(up: Bool) {
        super.init(frame: .zero)
        isUserInteractionEnabled = false
        let colors = [UIColor.black.withAlphaComponent(0.65).cgColor, UIColor.clear.cgColor]
        (layer as? CAGradientLayer)?.colors = up ? Array(colors.reversed()) : colors
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }
}

/// 把每根手指的坐标递出去。
private final class TouchView: UIView {
    weak var owner: PlayerScreen?
    private var numbers: [ObjectIdentifier: Int32] = [:]
    private var last: Int32 = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        isMultipleTouchEnabled = true
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            last += 1
            numbers[ObjectIdentifier(touch)] = last
            owner?.finger(.began, last, touch.location(in: self))
        }
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            if let number = numbers[ObjectIdentifier(touch)] { owner?.finger(.moved, number, touch.location(in: self)) }
        }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            if let number = numbers.removeValue(forKey: ObjectIdentifier(touch)) { owner?.finger(.ended, number, touch.location(in: self)) }
        }
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        touches.forEach { numbers.removeValue(forKey: ObjectIdentifier($0)) }
        owner?.finger(.cancelled, 0, .zero)
    }
}

/// 问完了回一句。
private final class PlayerReply: NSObject, IosPlayerReply {
    private let block: (Bool) -> Void

    init(_ block: @escaping (Bool) -> Void) {
        self.block = block
    }

    func done(ok: Bool) {
        block(ok)
    }
}

/// 画面上方的提示：一个图标、一句话。
private final class HudView: UIView {
    private let icon = UIImageView()
    private let label = UILabel()
    private var top: CGFloat = 56
    private var area = CGRect.zero
    private var hiding: DispatchWorkItem?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = UIColor.black.withAlphaComponent(0.6)
        layer.cornerRadius = 20
        alpha = 0
        icon.tintColor = .white
        icon.contentMode = .scaleAspectFit
        label.textColor = .white
        label.font = .monospacedDigitSystemFont(ofSize: 15, weight: .semibold)
        addSubview(icon)
        addSubview(label)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func place(in area: CGRect, top: CGFloat) {
        self.area = area
        self.top = top
        arrange()
    }

    func show(_ text: String, symbol: String) {
        hiding?.cancel()
        hiding = nil
        label.text = text
        icon.image = UIImage(systemName: symbol)
        arrange()
        layer.removeAllAnimations()
        alpha = 1
    }

    func hide(after seconds: Double) {
        hiding?.cancel()
        let work = DispatchWorkItem { [weak self] in
            UIView.animate(withDuration: 0.2) { self?.alpha = 0 }
        }
        hiding = work
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    private func arrange() {
        let text = label.sizeThatFits(CGSize(width: 400, height: 40))
        let width = 14 + 22 + 8 + ceil(text.width) + 16
        frame = CGRect(x: area.midX - width / 2, y: top, width: width, height: 40)
        icon.frame = CGRect(x: 14, y: 9, width: 22, height: 22)
        label.frame = CGRect(x: 44, y: 9, width: width - 58, height: 22)
    }
}

/// 拖进度时的预览小图。
private final class PreviewView: UIView {
    private let image = UIImageView()

    override init(frame: CGRect) {
        super.init(frame: frame)
        image.contentMode = .scaleAspectFill
        image.clipsToBounds = true
        image.layer.cornerRadius = 8
        image.layer.borderWidth = 1
        image.layer.borderColor = UIColor.white.withAlphaComponent(0.5).cgColor
        isHidden = true
        addSubview(image)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    private var centerX: CGFloat = 0
    private var low: CGFloat = 0
    private var area = CGRect.zero

    func place(centerX: CGFloat, bottom: CGFloat, in area: CGRect) {
        self.centerX = centerX
        low = bottom
        self.area = area
        arrange()
    }

    func show(_ picture: UIImage) {
        image.image = picture
        isHidden = false
        arrange()
    }

    func hide() {
        isHidden = true
        image.image = nil
    }

    private func arrange() {
        guard let size = image.image?.size, size.width > 0, size.height > 0 else { return }
        let scale = min(180 / size.width, 120 / size.height)
        let width = size.width * scale
        let height = size.height * scale
        let x = min(max(centerX - width / 2, area.minX + 8), max(area.minX + 8, area.maxX - width - 8))
        frame = CGRect(x: x, y: low - height, width: width, height: height)
        image.frame = bounds
    }
}

/// 进度条：放过的、缓冲的、可以拖的点。
private final class SeekBar: UIControl {
    var onBegin: (() -> Void)?
    var onMove: ((CGFloat) -> Void)?
    /// 被打断时为 nil。
    var onEnd: ((CGFloat?) -> Void)?

    var value: CGFloat = 0 {
        didSet { if !isTracking { arrange() } }
    }

    var buffered: CGFloat = 0 {
        didSet { arrange() }
    }

    private(set) var thumbX: CGFloat = 0
    private let track = CALayer()
    private let loaded = CALayer()
    private let played = CALayer()
    private let thumb = CALayer()
    private var held: CGFloat = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        track.backgroundColor = UIColor.white.withAlphaComponent(0.25).cgColor
        loaded.backgroundColor = UIColor.white.withAlphaComponent(0.35).cgColor
        played.backgroundColor = UIColor.white.cgColor
        thumb.backgroundColor = UIColor.white.cgColor
        for part in [track, loaded, played, thumb] { layer.addSublayer(part) }
        accessibilityLabel = "进度"
        setContentHuggingPriority(.init(1), for: .horizontal)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override var intrinsicContentSize: CGSize { CGSize(width: UIView.noIntrinsicMetric, height: 40) }

    override func layoutSubviews() {
        super.layoutSubviews()
        arrange()
    }

    private func arrange() {
        let thick: CGFloat = isTracking ? 6 : 4
        let dot: CGFloat = isTracking ? 18 : 12
        let width = bounds.width
        let at = min(1, max(0, isTracking ? held : value)) * width
        thumbX = at
        let y = bounds.midY - thick / 2
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        track.frame = CGRect(x: 0, y: y, width: width, height: thick)
        loaded.frame = CGRect(x: 0, y: y, width: min(1, max(0, buffered)) * width, height: thick)
        played.frame = CGRect(x: 0, y: y, width: at, height: thick)
        thumb.frame = CGRect(x: at - dot / 2, y: bounds.midY - dot / 2, width: dot, height: dot)
        for part in [track, loaded, played] { part.cornerRadius = thick / 2 }
        thumb.cornerRadius = dot / 2
        thumb.isHidden = !isEnabled
        CATransaction.commit()
    }

    /// 上下多留一点，好按。
    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
        bounds.insetBy(dx: -8, dy: -4).contains(point)
    }

    private func follow(_ touch: UITouch) {
        guard bounds.width > 0 else { return }
        held = min(1, max(0, touch.location(in: self).x / bounds.width))
        arrange()
        onMove?(held)
    }

    override func beginTracking(_ touch: UITouch, with event: UIEvent?) -> Bool {
        guard isEnabled else { return false }
        held = value
        onBegin?()
        follow(touch)
        return true
    }

    override func continueTracking(_ touch: UITouch, with event: UIEvent?) -> Bool {
        follow(touch)
        return true
    }

    override func endTracking(_ touch: UITouch?, with event: UIEvent?) {
        super.endTracking(touch, with: event)
        value = held
        arrange()
        onEnd?(held)
    }

    override func cancelTracking(with event: UIEvent?) {
        super.cancelTracking(with: event)
        arrange()
        onEnd?(nil)
    }
}

/// 一行：名字、滑块、现在的值。
private final class SliderRow: UIView {
    private let slider = UISlider()
    private let valueLabel = UILabel()
    private let step: Float
    private let text: (Float) -> String
    private let change: (Float) -> Void

    init(_ name: String, low: Float, high: Float, step: Float, value: Float, text: @escaping (Float) -> String, change: @escaping (Float) -> Void) {
        self.step = step
        self.text = text
        self.change = change
        super.init(frame: .zero)
        let nameLabel = UILabel()
        nameLabel.text = name
        for label in [nameLabel, valueLabel] {
            label.textColor = .white
            label.font = .monospacedDigitSystemFont(ofSize: 14, weight: .medium)
        }
        slider.minimumValue = low
        slider.maximumValue = high
        slider.value = value
        slider.minimumTrackTintColor = .white
        slider.accessibilityLabel = name
        slider.addAction(UIAction { [weak self] _ in self?.moved() }, for: .valueChanged)
        valueLabel.text = text(value)
        valueLabel.textAlignment = .right
        let head = UIStackView(arrangedSubviews: [nameLabel, valueLabel])
        head.distribution = .fillEqually
        let all = UIStackView(arrangedSubviews: [head, slider])
        all.axis = .vertical
        all.spacing = 4
        all.translatesAutoresizingMaskIntoConstraints = false
        addSubview(all)
        NSLayoutConstraint.activate([
            all.topAnchor.constraint(equalTo: topAnchor),
            all.bottomAnchor.constraint(equalTo: bottomAnchor),
            all.leadingAnchor.constraint(equalTo: leadingAnchor),
            all.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func set(_ value: Float) {
        slider.value = value
        valueLabel.text = text(value)
    }

    private func moved() {
        let value = (slider.value / step).rounded() * step
        valueLabel.text = text(value)
        change(value)
    }
}

/// 横屏在右边、竖屏在下面的一块面板；点外面关掉。
private final class PanelView: UIView {
    let content: UIView
    private let sheet = CardView()
    private let onClose: () -> Void

    init(title: String, content: UIView, reset: (() -> Void)?, onClose: @escaping () -> Void) {
        self.content = content
        self.onClose = onClose
        super.init(frame: .zero)
        addSubview(sheet)
        let titleLabel = UILabel()
        titleLabel.text = title
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 17, weight: .semibold)
        let close = UIButton(type: .system)
        close.setImage(UIImage(systemName: "xmark"), for: .normal)
        close.tintColor = .white
        close.accessibilityLabel = "关闭"
        close.widthAnchor.constraint(equalToConstant: 44).isActive = true
        close.heightAnchor.constraint(equalToConstant: 44).isActive = true
        close.addAction(UIAction { [weak self] _ in self?.onClose() }, for: .touchUpInside)
        let head = UIStackView(arrangedSubviews: [titleLabel])
        head.alignment = .center
        if let reset {
            let again = UIButton(type: .system)
            again.setTitle("恢复默认", for: .normal)
            again.tintColor = .white
            again.setContentHuggingPriority(.required, for: .horizontal)
            again.heightAnchor.constraint(equalToConstant: 44).isActive = true
            again.addAction(UIAction { _ in reset() }, for: .touchUpInside)
            head.addArrangedSubview(again)
        }
        head.addArrangedSubview(close)
        let inside = sheet.contentView
        // 列表自己会滚，别的放进可以滚的里面
        let body: UIView
        if content is UITableView {
            body = content
        } else {
            let scroll = UIScrollView()
            content.translatesAutoresizingMaskIntoConstraints = false
            scroll.addSubview(content)
            NSLayoutConstraint.activate([
                content.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 8),
                content.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -16),
                content.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor, constant: 16),
                content.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor, constant: -16),
                content.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor, constant: -32),
            ])
            body = scroll
        }
        for part in [head, body] as [UIView] {
            part.translatesAutoresizingMaskIntoConstraints = false
            inside.addSubview(part)
        }
        NSLayoutConstraint.activate([
            head.topAnchor.constraint(equalTo: inside.topAnchor, constant: 4),
            head.leadingAnchor.constraint(equalTo: inside.leadingAnchor, constant: 16),
            head.trailingAnchor.constraint(equalTo: inside.trailingAnchor, constant: -4),
            body.topAnchor.constraint(equalTo: head.bottomAnchor),
            body.leadingAnchor.constraint(equalTo: inside.leadingAnchor),
            body.trailingAnchor.constraint(equalTo: inside.trailingAnchor),
            body.bottomAnchor.constraint(equalTo: inside.bottomAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func place(in area: CGRect, insets: UIEdgeInsets) {
        frame = area
        if area.width > area.height {
            let width = min(380, area.width * 0.5)
            let height = min(area.height - 8 - max(8, insets.bottom), needed(width))
            sheet.frame = CGRect(x: area.width - width - max(8, insets.right), y: 8, width: width, height: height)
        } else {
            let height = min(460, area.height * 0.6, needed(area.width - 16))
            sheet.frame = CGRect(x: 8, y: area.height - height - max(8, insets.bottom), width: area.width - 16, height: height)
        }
    }

    /// 内容要多高；列表有多高给多高。
    private func needed(_ width: CGFloat) -> CGFloat {
        if content is UITableView { return .greatestFiniteMagnitude }
        let fitted = content.systemLayoutSizeFitting(
            CGSize(width: max(0, width - 32), height: 0), withHorizontalFittingPriority: .required, verticalFittingPriority: .fittingSizeLevel
        )
        return ceil(fitted.height) + 4 + 44 + 8 + 16
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        if let point = touches.first?.location(in: self), !sheet.frame.contains(point) { onClose() }
    }
}

/// 列表：封面和片名，点一下换过去。
private final class QueueView: UITableView, UITableViewDataSource, UITableViewDelegate {
    private let host: any IosPlayerHost
    private let pick: (Int32) -> Void

    init(host: any IosPlayerHost, pick: @escaping (Int32) -> Void) {
        self.host = host
        self.pick = pick
        super.init(frame: .zero, style: .plain)
        backgroundColor = .clear
        rowHeight = 68
        scrollsToTop = false
        separatorColor = UIColor.white.withAlphaComponent(0.1)
        register(QueueCell.self, forCellReuseIdentifier: "video")
        dataSource = self
        delegate = self
        let now = Int(host.queueIndex)
        if now >= 0 {
            DispatchQueue.main.async { [weak self] in
                guard let self, now < self.numberOfRows(inSection: 0) else { return }
                self.scrollToRow(at: IndexPath(row: now, section: 0), at: .middle, animated: false)
            }
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func reload() { reloadData() }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { Int(host.queueCount) }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "video", for: indexPath)
        let index = Int32(indexPath.row)
        (cell as? QueueCell)?.fill(name: host.queueName(index: index), address: host.queuePicture(index: index), now: index == host.queueIndex)
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        pick(Int32(indexPath.row))
    }
}

private final class QueueCell: UITableViewCell {
    private static let pictures: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.countLimit = 200
        return cache
    }()

    private let cover = UIImageView()
    private let name = UILabel()
    private var loading: URLSessionDataTask?

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        backgroundColor = .clear
        cover.contentMode = .scaleAspectFill
        cover.clipsToBounds = true
        cover.layer.cornerRadius = 6
        cover.backgroundColor = UIColor.white.withAlphaComponent(0.1)
        name.numberOfLines = 2
        name.font = .systemFont(ofSize: 14)
        contentView.addSubview(cover)
        contentView.addSubview(name)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        cover.frame = CGRect(x: 16, y: 8, width: 92, height: 52)
        name.frame = CGRect(x: 120, y: 8, width: max(0, contentView.bounds.width - 132), height: 52)
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        loading?.cancel()
        loading = nil
        cover.image = nil
    }

    func fill(name text: String, address: String?, now: Bool) {
        name.text = text
        name.textColor = now ? .systemYellow : .white
        guard let address, let url = URL(string: address), url.scheme == "https" else { return }
        if let known = Self.pictures.object(forKey: address as NSString) {
            cover.image = known
            return
        }
        let task = URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data, data.count < 4_000_000, let image = UIImage(data: data)?.preparingThumbnail(of: CGSize(width: 276, height: 156)) else { return }
            DispatchQueue.main.async {
                Self.pictures.setObject(image, forKey: address as NSString)
                if self?.loading?.originalRequest?.url == url { self?.cover.image = image }
            }
        }
        loading = task
        task.resume()
    }
}
