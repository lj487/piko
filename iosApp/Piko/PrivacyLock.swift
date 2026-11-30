import LocalAuthentication
import PikoKit
import UIKit

/// 打开应用时验证，离开时遮住画面。可以在「我的」里关掉，默认开着。
///
/// 遮罩是盖在最上面的一个窗口，不动下面的界面：后台播放、画中画和车上都照常。
/// 只有系统说验证过了才撤掉；手机没设锁屏密码时没法验证，只在后台遮住。
final class PrivacyLock: NSObject, IosPrivacyLockDelegate {
    static let shared = PrivacyLock()

    private static let key = "viewer.privacyLock"
    /// 离开这么久以内回来不用再验证
    private static let grace: TimeInterval = 15

    private var window: UIWindow?
    private var locked = false
    private var asking = false
    /// 每次回到前台自动问一次，取消了就等用户点按钮，不反复弹
    private var askOnActive = false
    private var leftAt: Date?
    /// 验证期间要留着，不然可能中途被释放
    private var context: LAContext?

    private var wanted: Bool { UserDefaults.standard.object(forKey: Self.key) as? Bool ?? true }

    func start() {
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(connected(_:)), name: UIScene.willConnectNotification, object: nil)
        center.addObserver(self, selector: #selector(left), name: UIApplication.didEnterBackgroundNotification, object: nil)
        center.addObserver(self, selector: #selector(returned), name: UIApplication.didBecomeActiveNotification, object: nil)
    }

    // MARK: - IosPrivacyLockDelegate

    func isEnabled() -> Bool { wanted && canAsk().able }

    func change(enabled: Bool, result: any IosPrivacyLockResult) {
        guard canAsk().able else {
            if !enabled { UserDefaults.standard.set(false, forKey: Self.key) }
            result.done(enabled: false)
            return
        }
        let context = LAContext()
        self.context = context
        context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: enabled ? "打开验证" : "关闭验证") { ok, _ in
            DispatchQueue.main.async {
                self.context = nil
                if ok { UserDefaults.standard.set(enabled, forKey: Self.key) }
                result.done(enabled: self.isEnabled())
            }
        }
    }

    // MARK: - 进出前后台

    @objc private func connected(_ note: Notification) {
        guard wanted, window == nil, let scene = note.object as? UIWindowScene, scene.session.role == .windowApplication else { return }
        locked = canAsk().able
        askOnActive = true
        if locked { show(in: scene) }
    }

    @objc private func left() {
        guard wanted else { return }
        // 已经锁着时再离开，时间不从头算
        if !locked { leftAt = Date() }
        askOnActive = true
        let scene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first { $0.session.role == .windowApplication }
        if let scene { show(in: scene) }
    }

    @objc private func returned() {
        guard window != nil else { return }
        if !locked {
            let away = leftAt.map { Date().timeIntervalSince($0) } ?? .infinity
            locked = wanted && away >= Self.grace && canAsk().able
            if !locked { return hide() }
        }
        guard askOnActive else { return }
        askOnActive = false
        ask()
    }

    // MARK: - 验证

    /// 能不能验证；不能是不是因为没设锁屏密码
    private func canAsk() -> (able: Bool, noPasscode: Bool) {
        var error: NSError?
        let able = LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: &error)
        return (able, error?.code == LAError.Code.passcodeNotSet.rawValue)
    }

    private func ask() {
        guard locked, !asking else { return }
        let state = canAsk()
        guard state.able else {
            if state.noPasscode { hide() } else { cover?.offerRetry() }
            return
        }
        asking = true
        let context = LAContext()
        self.context = context
        context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "打开看片版") { ok, _ in
            DispatchQueue.main.async {
                self.context = nil
                self.asking = false
                if ok { self.hide() } else { self.cover?.offerRetry() }
            }
        }
    }

    // MARK: - 遮罩

    private var cover: CoverController? { window?.rootViewController as? CoverController }

    private func show(in scene: UIWindowScene) {
        if window == nil {
            let window = UIWindow(windowScene: scene)
            window.windowLevel = UIWindow.Level(rawValue: UIWindow.Level.alert.rawValue + 1)
            window.rootViewController = CoverController { [weak self] in self?.ask() }
            self.window = window
        }
        cover?.waiting()
        // 不设成 key：下面的界面找最上层控制器时认的是 key 窗口
        window?.isHidden = false
    }

    private func hide() {
        locked = false
        leftAt = nil
        window?.isHidden = true
        window?.rootViewController = nil
        window = nil
    }
}

private final class CoverController: UIViewController {
    private let onRetry: () -> Void
    private let button = UIButton(type: .system)

    init(onRetry: @escaping () -> Void) {
        self.onRetry = onRetry
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        let icon = UIImageView(image: UIImage(systemName: "lock.fill"))
        icon.tintColor = .secondaryLabel
        icon.contentMode = .scaleAspectFit
        button.setTitle("解锁", for: .normal)
        button.titleLabel?.font = .preferredFont(forTextStyle: .headline)
        button.addTarget(self, action: #selector(retry), for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [icon, button])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 24
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            icon.heightAnchor.constraint(equalToConstant: 40),
            icon.widthAnchor.constraint(equalToConstant: 40),
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            stack.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: view.centerYAnchor),
        ])
        waiting()
    }

    func waiting() { button.alpha = 0 }
    func offerRetry() { button.alpha = 1 }

    @objc private func retry() { onRetry() }
}
