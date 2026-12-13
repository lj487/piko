import LocalAuthentication
import PikoKit
import UIKit

/// Local device-owner access control, independent of the drive write gate.
/// All lifecycle and authentication transitions are serialized on the main queue.
final class PrivacyLock: NSObject, IosPrivacyLockDelegate {
    static let shared = PrivacyLock()
    private static let key = "viewer.privacyLock"
    private static let delayKey = "viewer.privacyLock.delay"
    private static let delays: Set<Int32> = [0, 15, 60, 300]

    private final class SceneAccess {
        let scene: UIWindowScene
        var policy: PrivacyAccessPolicy
        var coverWindow: UIWindow?
        var asked = false
        var suppressed: [(window: UIWindow, interaction: Bool, accessibility: Bool)] = []
        init(_ scene: UIWindowScene, required: Bool) {
            self.scene = scene
            policy = PrivacyAccessPolicy(required: required)
        }
        var cover: CoverController? { coverWindow?.rootViewController as? CoverController }
    }

    private var scenes: [ObjectIdentifier: SceneAccess] = [:]
    private var started = false
    private var authContext: LAContext?
    private var authScene: SceneAccess?
    private var authSerial: UInt64 = 0
    private var cancelSetting: (() -> Void)?

    private var wanted: Bool {
        let defaults = UserDefaults.standard
        if let explicit = defaults.object(forKey: Self.key) as? Bool { return explicit }
        // Existing default-on behavior when device authentication is available. A first-run
        // device without a passcode is not silently enrolled into an unusable lock.
        let state = capability()
        if state.able {
            defaults.set(true, forKey: Self.key)
            return true
        }
        return false // never-enrolled devices must explicitly enable when authentication becomes available
    }

    private func capability() -> (able: Bool, noPasscode: Bool) {
        var error: NSError?
        let able = LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: &error)
        return (able, error?.code == LAError.Code.passcodeNotSet.rawValue)
    }

    func start() {
        guard !started else { return }
        started = true
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(connected(_:)), name: UIScene.willConnectNotification, object: nil)
        center.addObserver(self, selector: #selector(deactivated(_:)), name: UIScene.willDeactivateNotification, object: nil)
        center.addObserver(self, selector: #selector(backgrounded(_:)), name: UIScene.didEnterBackgroundNotification, object: nil)
        center.addObserver(self, selector: #selector(activated(_:)), name: UIScene.didActivateNotification, object: nil)
        center.addObserver(self, selector: #selector(disconnected(_:)), name: UIScene.didDisconnectNotification, object: nil)
    }

    func isEnabled() -> Bool { wanted }
    var permitsLiveDetails: Bool { activeAccess?.policy.covered == false }
    func delaySeconds() -> Int32 {
        let raw = UserDefaults.standard.object(forKey: Self.delayKey) as? Int ?? 15
        return Int32(exactly: raw).flatMap { Self.delays.contains($0) ? $0 : nil } ?? 15
    }

    private var activeAccess: SceneAccess? {
        scenes.values.first { $0.scene.activationState == .foregroundActive && !$0.policy.locked }
    }

    func change(enabled: Bool, result: any IosPrivacyLockResult) {
        guard enabled != wanted else { result.done(enabled: wanted); return }
        authenticateSetting(reason: enabled ? "开启应用访问验证" : "关闭应用访问验证", cancelled: { result.done(enabled: self.wanted) }) {
            UserDefaults.standard.set(enabled, forKey: Self.key)
            // Only the scene whose user just authenticated may inherit the grant.
            for access in self.scenes.values {
                access.policy.setRequired(enabled, authenticated: access === self.authScene)
                access.asked = false
                self.render(access)
            }
            result.done(enabled: self.wanted)
        }
    }

    func changeDelay(seconds: Int32, result: any IosPrivacyLockDelayResult) {
        guard Self.delays.contains(seconds), wanted else { result.done(seconds: delaySeconds()); return }
        guard seconds != delaySeconds() else { result.done(seconds: seconds); return }
        authenticateSetting(reason: "更改应用重新验证时间", cancelled: { result.done(seconds: self.delaySeconds()) }) {
            UserDefaults.standard.set(Int(seconds), forKey: Self.delayKey)
            result.done(seconds: self.delaySeconds())
        }
    }

    func lockNow() {
        guard wanted else { return }
        cancelAuthentication()
        for access in scenes.values {
            access.policy.lockNow()
            access.asked = true
            render(access)
        }
    }

    private func accessFor(_ scene: UIWindowScene) -> SceneAccess {
        let id = ObjectIdentifier(scene)
        if let old = scenes[id] { return old }
        let access = SceneAccess(scene, required: wanted)
        scenes[id] = access
        return access
    }

    /// Also called by the root controller, covering scenes registered before the observer.
    func attach(to scene: UIWindowScene) {
        guard scene.session.role == .windowApplication else { return }
        let access = accessFor(scene)
        if scene.activationState == .foregroundActive {
            activate(access)
        } else {
            render(access)
        }
    }

    private func from(_ note: Notification) -> UIWindowScene? {
        guard let scene = note.object as? UIWindowScene, scene.session.role == .windowApplication else { return nil }
        return scene
    }

    @objc private func connected(_ note: Notification) {
        guard let scene = from(note) else { return }
        render(accessFor(scene))
    }

    @objc private func deactivated(_ note: Notification) {
        guard let scene = from(note) else { return }
        let access = accessFor(scene)
        access.policy.deactivate()
        render(access) // cover before the OS app-switcher snapshot
    }

    @objc private func backgrounded(_ note: Notification) {
        guard let scene = from(note) else { return }
        let access = accessFor(scene)
        access.policy.background(now: ProcessInfo.processInfo.systemUptime)
        access.asked = false
        if authScene === access { cancelAuthentication() }
        render(access)
    }

    @objc private func activated(_ note: Notification) {
        guard let scene = from(note) else { return }
        activate(accessFor(scene))
    }

    @objc private func disconnected(_ note: Notification) {
        guard let scene = from(note), let access = scenes.removeValue(forKey: ObjectIdentifier(scene)) else { return }
        if authScene === access { cancelAuthentication() }
        hide(access)
    }

    private func activate(_ access: SceneAccess) {
        let required = wanted
        access.policy.activate(now: ProcessInfo.processInfo.systemUptime, required: required, delay: TimeInterval(delaySeconds()))
        if required && !capability().able && !access.policy.locked { access.policy.lockNow() }
        render(access)
        if access.policy.locked && !access.asked && authContext == nil {
            access.asked = true
            ask(access)
        }
    }

    private func cancelAuthentication() {
        authSerial &+= 1
        let cancellation = cancelSetting
        cancelSetting = nil
        authScene = nil
        let previous = authContext
        authContext = nil
        previous?.invalidate()
        cancellation?()
    }

    private func authenticateSetting(reason: String, cancelled: @escaping () -> Void, success: @escaping () -> Void) {
        guard authContext == nil, let access = activeAccess, capability().able else { cancelled(); return }
        cancelSetting = cancelled
        authenticate(access, reason: reason) { ok in
            self.cancelSetting = nil
            if ok { success() } else { cancelled() }
        }
    }

    private func authenticate(_ access: SceneAccess, reason: String, completion: @escaping (Bool) -> Void) {
        guard authContext == nil, access.policy.phase == .active else { completion(false); return }
        let context = LAContext()
        context.touchIDAuthenticationAllowableReuseDuration = 0
        authSerial &+= 1
        let serial = authSerial
        let epoch = access.policy.epoch
        authContext = context
        authScene = access
        context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) { ok, _ in
            DispatchQueue.main.async {
                guard self.authSerial == serial, self.authContext === context else { return }
                let stillForeground = access.scene.activationState != .background && access.scene.activationState != .unattached
                let valid = access.policy.accept(ticket: epoch, success: ok && stillForeground)
                self.authContext = nil
                for scene in self.scenes.values { self.render(scene) }
                completion(valid)
                self.authScene = nil
            }
        }
    }

    private func ask(_ access: SceneAccess) {
        guard access.policy.locked, access.policy.phase == .active, authContext == nil else { return }
        let state = capability()
        guard state.able else {
            access.cover?.offerRetry(state.noPasscode ? "请先在系统设置中设置锁屏密码，再回来解锁。" : "设备认证暂不可用，请重试。")
            return
        }
        access.cover?.waiting()
        authenticate(access, reason: "验证身份以查看应用内容") { ok in
            if !ok { access.cover?.offerRetry("验证未完成，请重试。") }
        }
    }

    private func render(_ access: SceneAccess) {
        if access.policy.locked { PlayerScreen.current?.privacyChanged(true) }
        if !access.policy.covered { hide(access); return }
        if access.coverWindow == nil {
            let cover = UIWindow(windowScene: access.scene)
            cover.windowLevel = UIWindow.Level(rawValue: UIWindow.Level.alert.rawValue + 1)
            cover.rootViewController = CoverController { [weak self, weak access] in
                if let access { self?.ask(access) }
            }
            access.coverWindow = cover
        }
        // Do not change the key window (the player uses it to find its host). Block the
        // underlying app windows' interaction and accessibility while their content is hidden.
        for window in access.scene.windows where window !== access.coverWindow && window.windowLevel.rawValue < (access.coverWindow?.windowLevel ?? .alert).rawValue {
            if !access.suppressed.contains(where: { $0.window === window }) {
                access.suppressed.append((window, window.isUserInteractionEnabled, window.accessibilityElementsHidden))
                window.isUserInteractionEnabled = false
                window.accessibilityElementsHidden = true
            }
        }
        access.coverWindow?.isHidden = false
        if access.policy.phase == .active && access.policy.locked && authContext == nil {
            access.cover?.offerRetry()
        } else {
            access.cover?.waiting()
        }
    }

    private func hide(_ access: SceneAccess) {
        for item in access.suppressed {
            item.window.isUserInteractionEnabled = item.interaction
            item.window.accessibilityElementsHidden = item.accessibility
        }
        access.suppressed.removeAll()
        access.coverWindow?.isHidden = true
        access.coverWindow?.rootViewController = nil
        access.coverWindow = nil
        if permitsLiveDetails { PlayerScreen.current?.privacyChanged(false) }
        LiveProbe.shared.resumeLink()
    }
}

private final class CoverController: UIViewController {
    private let onRetry: () -> Void
    private let button = UIButton(type: .system)
    private let message = UILabel()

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
        view.accessibilityViewIsModal = true
        message.textAlignment = .center
        message.numberOfLines = 0
        message.font = .preferredFont(forTextStyle: .body)
        message.textColor = .secondaryLabel
        message.text = "应用内容已锁定"
        let icon = UIImageView(image: UIImage(systemName: "lock.fill"))
        icon.tintColor = .secondaryLabel
        icon.contentMode = .scaleAspectFit
        button.setTitle("解锁", for: .normal)
        button.titleLabel?.font = .preferredFont(forTextStyle: .headline)
        button.addTarget(self, action: #selector(retry), for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [icon, message, button])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 24
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            icon.heightAnchor.constraint(equalToConstant: 40),
            icon.widthAnchor.constraint(equalToConstant: 40),
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            stack.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            stack.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24),
            stack.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: view.centerYAnchor),
        ])
        waiting()
    }

    func waiting() { message.text = "应用内容已锁定"; button.isHidden = true }
    func offerRetry(_ reason: String = "请验证身份后继续查看") { message.text = reason; button.isHidden = false }

    @objc private func retry() { onRetry() }
}
