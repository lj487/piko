import AVFoundation
import AVKit
import SwiftUI
import UIKit
import PikoKit

/// 供 SwiftUI 根窗口统一裁决屏幕方向，避免子 VC 的 `supportedInterfaceOrientations` 被系统忽略。
final class PikoAppDelegate: NSObject, UIApplicationDelegate {
    /// 播放器和界面里要的方向（横、竖、跟着手机转）。
    static var orientationMask: UIInterfaceOrientationMask =
        UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        PikoAppDelegate.allowed(in: window)
    }

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // 系统在后台叫醒要用的，启动完之前登记
        Background.shared.registerTasks()
        IosBackgroundBridge.shared.register(delegate: Background.shared)
        return true
    }

    /// 手机上只有盖在最上面的播放器能转，别的页面竖着；界面里明确要横屏的（原版的横屏锁）照旧。平板照旧。
    /// 用户 2026-12-02 定的：主界面跟着转，关掉横着的播放器以后会留在横屏，弹出的面板也照横屏摆。
    static func allowed(in window: UIWindow?) -> UIInterfaceOrientationMask {
        guard UIDevice.current.userInterfaceIdiom == .phone, window?.windowScene?.session.role == .windowApplication else { return orientationMask }
        if playerOnTop(in: window) { return orientationMask }
        return orientationMask == .landscape ? .landscape : .portrait
    }

    /// 最上面（不算正在收起的）是不是播放器。
    static func playerOnTop(in window: UIWindow?) -> Bool {
        var top = window?.rootViewController
        while let next = top?.presentedViewController, !next.isBeingDismissed { top = next }
        return top is PlayerScreen || top is AVPlayerViewController || top is DLNACastController
            || (top as? UINavigationController)?.visibleViewController is TelevisionDiscovery
    }

    /// 方向变了：场景里每个窗口从最底下的控制器到最上面的都说一声，系统才会重新问 [allowed]。
    /// 只说最上面的不够：播放器盖着时，系统还拿最底下那个的旧答案。然后照现在该有的方向要一次，被拒了隔一会儿再要。
    @available(iOS 16.0, *)
    static func turn(in scene: UIWindowScene?, tries: Int = 3) {
        DispatchQueue.main.async {
            let found = scene ?? UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first { $0.activationState == .foregroundActive }
            guard let target = found else { return }
            for window in target.windows {
                var controller = window.rootViewController
                while let each = controller {
                    each.setNeedsUpdateOfSupportedInterfaceOrientations()
                    controller = each.presentedViewController
                }
            }
            let window = target.keyWindow ?? target.windows.first
            let wanted = PikoAppDelegate.allowed(in: window)
            let onTop = PikoAppDelegate.playerOnTop(in: window)
            print("Piko geometry: ask \(wanted.rawValue) player=\(onTop) bounds=\(Int(window?.bounds.width ?? 0))x\(Int(window?.bounds.height ?? 0))")
            target.requestGeometryUpdate(.iOS(interfaceOrientations: wanted)) { error in
                print("Piko geometry: \(error.localizedDescription)")
                guard tries > 1 else { return }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { PikoAppDelegate.turn(in: target, tries: tries - 1) }
            }
        }
    }
}

/// SwiftUI 只当壳：界面全在 Kotlin 的 Compose 里，这里把 `MainViewController()` 包进
/// `PikoContainerViewController` 以便精确控制状态栏显隐、浅色状态栏与横竖屏锁定；
/// 服务、日志、Keychain 会话都在 Kotlin 侧建好并保持进程级，视图重建也不会重连一遍。
@main
struct PikoApp: App {
    @UIApplicationDelegateAdaptor(PikoAppDelegate.self) private var appDelegate
    @StateObject private var hostState = PikoHostUiState()
    @ObservedObject private var probe = LiveProbe.shared

    init() {
        IosPlaybackSessionBridge.shared.register(delegate: PlaybackSessionBridge())
        IosPlayerBridge.shared.register(maker: PlayerMaker())
        if #available(iOS 17.0, *) { IosAssetBridge.shared.mimeKey = AVURLAssetOverrideMIMETypeKey }
        IosPrivacyLockBridge.shared.register(delegate: PrivacyLock.shared)
        IosPowerBridge.shared.register(delegate: PowerState())
        IosActivityBridge.shared.register(delegate: LiveProbe.shared)
        PrivacyLock.shared.start()
    }

    var body: some Scene {
        WindowGroup {
            PikoRootView(hostState: hostState)
                // Compose 自己处理安全区与键盘避让，SwiftUI 再加一层会重复留白
                .ignoresSafeArea()
                .statusBar(hidden: hostState.statusBarHidden)
                .sheet(isPresented: $probe.presented) { ProbeSettings(probe: probe) }
                .onOpenURL { url in PikoApp.open(url) }
        }
    }
}

extension PikoApp {
    /// 浏览器里的磁力、ED2K 链接，以及在“文件”打开的种子。提交前先确认。
    static func open(_ url: URL) {
        if url.scheme?.lowercased() == "piko-live" {
            LiveProbe.shared.open(url)
            return
        }
        if let scheme = url.scheme?.lowercased(), scheme == "magnet" || scheme == "ed2k" {
            IosOpenBridge.shared.openLink(text: url.absoluteString)
            return
        }
        guard url.isFileURL, url.pathExtension.lowercased() == "torrent" else { return }
        let limit = Int(IosOpenBridge.shared.torrentSizeLimit)
        DispatchQueue.global(qos: .userInitiated).async {
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let result = Result { try readTorrent(url, limit: limit) }
            DispatchQueue.main.async {
                switch result {
                case .success(.some(let data)): IosOpenBridge.shared.openTorrent(data: data)
                case .success(.none): IosOpenBridge.shared.openTooLarge()
                case .failure: IosOpenBridge.shared.openFailed()
                }
            }
        }
    }

    private nonisolated static func readTorrent(_ url: URL, limit: Int) throws -> Data? {
        if let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size > limit {
            return nil
        }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        var data = Data()
        while data.count <= limit {
            let count = min(64 * 1024, limit + 1 - data.count)
            guard let chunk = try file.read(upToCount: count), !chunk.isEmpty else { return data }
            data.append(chunk)
        }
        return nil
    }
}

private final class PikoHostUiState: ObservableObject {
    @Published var statusBarHidden: Bool = false
}

private struct PikoRootView: UIViewControllerRepresentable {
    let hostState: PikoHostUiState

    func makeUIViewController(context: Context) -> PikoContainerViewController {
        PikoContainerViewController(hostState: hostState)
    }

    func updateUIViewController(_ controller: PikoContainerViewController, context: Context) {
        // 界面状态在 Compose 内，系统栏与方向经 IosHostBridge 实时同步
    }
}

private final class WeakSystemUiDelegate: NSObject, IosSystemUiDelegate {
    weak var owner: PikoContainerViewController?

    init(owner: PikoContainerViewController) {
        self.owner = owner
    }

    func updateSystemUi(statusBarHidden: Bool, lightStatusBarContent: Bool) {
        owner?.updateSystemUi(statusBarHidden: statusBarHidden, lightStatusBarContent: lightStatusBarContent)
    }

    func setLandscapeLocked(locked: Bool) {
        owner?.setOrientationMode(mode: locked ? 1 : 0)
    }

    func setOrientationMode(mode: Int32) {
        owner?.setOrientationMode(mode: mode)
    }

    func updateUserInterfaceStyle(style: Int32) {
        owner?.updateUserInterfaceStyle(style: style)
    }
}

/// 点状态栏时系统会叫一个能滚的视图回到顶。Compose 的列表不是系统的滚动视图，垫一个空的在下面收这一下。
private final class StatusTap: UIScrollView, UIScrollViewDelegate {
    var tapped: (() -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        delegate = self
        scrollsToTop = true
        showsVerticalScrollIndicator = false
        contentInsetAdjustmentBehavior = .never
        accessibilityElementsHidden = true
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        // 已经在顶上时系统不叫，所以总是停在差一点的地方
        let wanted = CGSize(width: bounds.width, height: bounds.height + 1)
        if contentSize != wanted { contentSize = wanted }
        if contentOffset.y != 1 { contentOffset = CGPoint(x: 0, y: 1) }
    }

    func scrollViewShouldScrollToTop(_ scrollView: UIScrollView) -> Bool {
        tapped?()
        return false
    }
}

private final class PikoContainerViewController: UIViewController {
    private let hostState: PikoHostUiState
    private let composeController: UIViewController = MainViewControllerKt.MainViewController()
    private var bridgeDelegate: WeakSystemUiDelegate?
    private var statusBarHiddenState: Bool = false
    private var lightStatusBarState: Bool = false
    private var orientationModeState: Int32 = 0

    init(hostState: PikoHostUiState) {
        self.hostState = hostState
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        let status = StatusTap(frame: view.bounds)
        status.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        status.tapped = { IosHostBridge.shared.topTapped() }
        view.addSubview(status)
        addChild(composeController)
        composeController.view.frame = view.bounds
        composeController.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(composeController.view)
        composeController.didMove(toParent: self)
        let delegate = WeakSystemUiDelegate(owner: self)
        bridgeDelegate = delegate
        IosHostBridge.shared.attachDelegate(delegate: delegate)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if let scene = view.window?.windowScene { PrivacyLock.shared.attach(to: scene) }
        #if DEBUG && targetEnvironment(simulator)
        VlcSimulatorPlaybackCheck.start(in: view)
        #endif
        view.window?.overrideUserInterfaceStyle = overrideUserInterfaceStyle
        IosHostBridge.shared.turned()
        // 播放器收起来了：手机上主界面竖着（已经是该有的方向就不动）
        if #available(iOS 16.0, *) { PikoAppDelegate.turn(in: view.window?.windowScene) }
    }

    /// 转完屏，弹出面板那一层要重新排一次。
    override func viewWillTransition(to size: CGSize, with coordinator: UIViewControllerTransitionCoordinator) {
        super.viewWillTransition(to: size, with: coordinator)
        coordinator.animate(alongsideTransition: nil) { [weak self] _ in
            self?.view.setNeedsLayout()
            self?.view.layoutIfNeeded()
            self?.composeController.view.setNeedsLayout()
            self?.composeController.view.layoutIfNeeded()
            IosHostBridge.shared.turned()
        }
    }

    deinit {
        if let delegate = bridgeDelegate {
            IosHostBridge.shared.detachDelegate(delegate: delegate)
        }
    }

    override var childForStatusBarHidden: UIViewController? { nil }
    override var childForStatusBarStyle: UIViewController? { nil }
    override var childForHomeIndicatorAutoHidden: UIViewController? { nil }

    override var prefersStatusBarHidden: Bool { statusBarHiddenState }

    override var preferredStatusBarStyle: UIStatusBarStyle {
        if lightStatusBarState {
            return .lightContent
        }
        switch overrideUserInterfaceStyle {
        case .dark:
            return .lightContent
        case .light:
            return .darkContent
        default:
            return .default
        }
    }

    override var prefersHomeIndicatorAutoHidden: Bool { statusBarHiddenState }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        PikoAppDelegate.allowed(in: view.window)
    }

    private func resolvedOrientationMask(for mode: Int32) -> UIInterfaceOrientationMask {
        switch mode {
        case 1:
            return .landscape
        case 2:
            return .portrait
        default:
            return UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
        }
    }

    func updateUserInterfaceStyle(style: Int32) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let resolved: UIUserInterfaceStyle = switch style {
            case 1: .light
            case 2: .dark
            default: .unspecified
            }
            self.overrideUserInterfaceStyle = resolved
            self.view.window?.overrideUserInterfaceStyle = resolved
            self.setNeedsStatusBarAppearanceUpdate()
        }
    }

    func updateSystemUi(statusBarHidden: Bool, lightStatusBarContent: Bool) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.statusBarHiddenState = statusBarHidden
            self.lightStatusBarState = lightStatusBarContent
            if self.hostState.statusBarHidden != statusBarHidden {
                self.hostState.statusBarHidden = statusBarHidden
            }
            self.setNeedsStatusBarAppearanceUpdate()
            self.setNeedsUpdateOfHomeIndicatorAutoHidden()
        }
    }

    func setOrientationMode(mode: Int32) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.orientationModeState = mode
            let mask = self.resolvedOrientationMask(for: mode)
            PikoAppDelegate.orientationMask = mask
            if #available(iOS 16.0, *) {
                PikoAppDelegate.turn(in: self.view.window?.windowScene)
            } else {
                UIViewController.attemptRotationToDeviceOrientation()
            }
        }
    }
}
