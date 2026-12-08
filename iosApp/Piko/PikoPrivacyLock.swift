import LocalAuthentication
import PikoKit
import UIKit

/// Device-local, opt-in protection. Each application scene has its own privacy cover.
final class PikoPrivacyLock: NSObject, IosAppLockDelegate {
    static let shared = PikoPrivacyLock()
    private let key = "piko.appLock.enabled"
    private let grace: TimeInterval = 15
    private var covers: [String: UIWindow] = [:]
    private var lockedScenes = Set<String>()
    private var backgroundAt: [String: TimeInterval] = [:]
    private var context: LAContext?

    func isEnabled() -> Bool { UserDefaults.standard.bool(forKey: key) }

    func canAuthenticate() -> Bool {
        LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil)
    }

    func start() {
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(connected(_:)), name: UIScene.willConnectNotification, object: nil)
        center.addObserver(self, selector: #selector(inactive(_:)), name: UIScene.willDeactivateNotification, object: nil)
        center.addObserver(self, selector: #selector(background(_:)), name: UIScene.didEnterBackgroundNotification, object: nil)
        center.addObserver(self, selector: #selector(active(_:)), name: UIScene.didActivateNotification, object: nil)
        center.addObserver(self, selector: #selector(disconnected(_:)), name: UIScene.didDisconnectNotification, object: nil)
    }

    func changeEnabled(enabled: Bool, result: any IosAppLockResult) {
        guard enabled != isEnabled() else { result.completed(enabled: isEnabled()); return }
        guard context == nil, canAuthenticate() else { result.completed(enabled: isEnabled()); return }
        let authentication = LAContext()
        context = authentication
        authentication.evaluatePolicy(.deviceOwnerAuthentication,
            localizedReason: NSLocalizedString("Change Piko app lock", comment: "")) { [weak self] ok, _ in
            DispatchQueue.main.async {
                guard let self else { return }
                self.context = nil
                if ok {
                    UserDefaults.standard.set(enabled, forKey: self.key)
                    if !enabled {
                        self.lockedScenes.removeAll()
                        self.backgroundAt.removeAll()
                        for id in Array(self.covers.keys) { self.hide(id) }
                    }
                }
                result.completed(enabled: self.isEnabled())
            }
        }
    }

    private func scene(_ note: Notification) -> UIWindowScene? {
        guard let scene = note.object as? UIWindowScene,
              scene.session.role == .windowApplication else { return nil }
        return scene
    }

    @objc private func connected(_ note: Notification) {
        guard isEnabled(), let scene = scene(note) else { return }
        lockedScenes.insert(scene.session.persistentIdentifier)
        show(scene)
    }

    @objc private func inactive(_ note: Notification) {
        guard isEnabled(), let scene = scene(note) else { return }
        show(scene)
    }

    @objc private func background(_ note: Notification) {
        guard isEnabled(), let scene = scene(note) else { return }
        backgroundAt[scene.session.persistentIdentifier] = ProcessInfo.processInfo.systemUptime
        show(scene)
    }

    @objc private func active(_ note: Notification) {
        guard let scene = scene(note) else { return }
        let id = scene.session.persistentIdentifier
        guard isEnabled() else { hide(id); return }
        if let left = backgroundAt.removeValue(forKey: id),
           ProcessInfo.processInfo.systemUptime - left >= grace {
            lockedScenes.insert(id)
        }
        if lockedScenes.contains(id) {
            show(scene)
            authenticate(id)
        } else {
            hide(id)
        }
    }

    @objc private func disconnected(_ note: Notification) {
        guard let scene = scene(note) else { return }
        let id = scene.session.persistentIdentifier
        hide(id)
        lockedScenes.remove(id)
        backgroundAt.removeValue(forKey: id)
    }

    private func authenticate(_ id: String) {
        guard isEnabled(), lockedScenes.contains(id), context == nil else { return }
        let authentication = LAContext()
        guard authentication.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return }
        context = authentication
        authentication.evaluatePolicy(.deviceOwnerAuthentication,
            localizedReason: NSLocalizedString("Unlock Piko", comment: "")) { [weak self] ok, _ in
            DispatchQueue.main.async {
                guard let self else { return }
                self.context = nil
                guard ok, self.isEnabled() else { return }
                self.lockedScenes.remove(id)
                if self.covers[id]?.windowScene?.activationState == .foregroundActive {
                    self.hide(id)
                }
            }
        }
    }

    private func show(_ scene: UIWindowScene) {
        let id = scene.session.persistentIdentifier
        if covers[id] == nil {
            let window = UIWindow(windowScene: scene)
            window.windowLevel = UIWindow.Level(rawValue: UIWindow.Level.alert.rawValue + 1)
            window.rootViewController = PikoPrivacyCover { [weak self] in self?.authenticate(id) }
            covers[id] = window
        }
        covers[id]?.isHidden = false
    }

    private func hide(_ id: String) {
        let window = covers.removeValue(forKey: id)
        window?.isHidden = true
        window?.rootViewController = nil
    }
}

private final class PikoPrivacyCover: UIViewController {
    private let unlock: () -> Void

    init(unlock: @escaping () -> Void) {
        self.unlock = unlock
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        view.accessibilityViewIsModal = true
        let button = UIButton(type: .system)
        button.setTitle(NSLocalizedString("Unlock Piko", comment: ""), for: .normal)
        button.titleLabel?.font = .preferredFont(forTextStyle: .headline)
        button.addTarget(self, action: #selector(retry), for: .touchUpInside)
        button.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(button)
        NSLayoutConstraint.activate([
            button.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            button.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
        ])
    }

    @objc private func retry() { unlock() }
}
