import AVFoundation
import AVKit
import CoreImage
import CoreLocation
import MediaPlayer
import ObjectiveC
import PikoKit
import UIKit

/// 车载与锁屏的“正在播放”：片名、封面、进度，方向盘和车屏上的播放、快退快进、上一个下一个；锁屏和切到导航时声音不断。
/// 连着 CarPlay 且确认停住时，把画面一帧帧当封面送上去（停车小画面，试验）。不需要 CarPlay 权限。
///
/// 送画面的办法来自 Burak4Arslan/video-on-carplay（MIT，见 docs/THIRD-PARTY-CARPLAY.md）；停车锁在 Kotlin 的 ParkingLock 里，没有关掉它的开关。
final class CarPlayback: NSObject, IosCarPlaybackDelegate {
    private var session: CarSession?

    func attach(controller: AVPlayerViewController, player: AVPlayer, host: any IosCarPlaybackHost, title: String, artworkUrl: String?) {
        session?.stop()
        let next = CarSession(controller: controller, player: player, host: host, title: title)
        session = next
        next.start(artworkUrl: artworkUrl)
    }

    func queueChanged(artworkUrl: String?) {
        session?.queueChanged(artworkUrl: artworkUrl)
    }

    func detach() {
        session?.stop()
        session = nil
    }
}

/// 系统默认每半秒才把“正在播放”的变化传出去一次。把它记着的上次时间拨到很久以前，下一次就立刻传。
/// 这是系统内部的字段：名字或类型对不上就什么都不做，画面降到每秒约两张。
private enum NowPlayingRate {
    static let canSkip: Bool = {
        let cls: AnyClass = MPNowPlayingInfoCenter.self
        return encoding("_pushDate", cls).contains("NSDate") && encoding("_accessQueue", cls).contains("dispatch_queue")
    }()

    private static func encoding(_ name: String, _ cls: AnyClass) -> String {
        guard let ivar = class_getInstanceVariable(cls, name), let encoding = ivar_getTypeEncoding(ivar) else { return "" }
        return String(cString: encoding)
    }

    static func skipWait(_ center: MPNowPlayingInfoCenter) {
        guard canSkip, let queue = center.value(forKey: "accessQueue") as? DispatchQueue else { return }
        queue.sync { center.setValue(Date.distantPast, forKey: "pushDate") }
    }
}

/// 系统来取封面的次数：取一次就是真的传出去一张。
private final class DeliveryCount: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0

    func add() {
        lock.lock()
        count += 1
        lock.unlock()
    }

    func take() -> Int {
        lock.lock()
        defer {
            count = 0
            lock.unlock()
        }
        return count
    }
}

private final class CarSession: NSObject, CLLocationManagerDelegate {
    private static let pictureKey = "viewer.carPicture"
    private static let framesPerSecond = 24.0
    private static let side: CGFloat = 600
    private static let skipSeconds = 15.0

    private let player: AVPlayer
    private weak var controller: AVPlayerViewController?
    private let host: any IosCarPlaybackHost
    private let title: String
    private let contentIdentifier = "piko." + UUID().uuidString

    private var stopped = false
    private var cover: UIImage?
    private var coverUrl: String?
    private var lastFrame: UIImage?
    private var targets: [(MPRemoteCommand, Any)] = []
    private var observers: [NSObjectProtocol] = []
    private var observations: [NSKeyValueObservation] = []
    private var slowTimer: DispatchSourceTimer?
    private var frameTimer: DispatchSourceTimer?
    private var external = false
    private var resumeAfterInterruption = false

    private var output: AVPlayerItemVideoOutput?
    private weak var outputItem: AVPlayerItem?
    private var orientation = CGImagePropertyOrientation.up
    private let renderQueue = DispatchQueue(label: "piko.car.render", qos: .userInitiated)
    private let context = CIContext()
    private var rendering = false
    private let delivered = DeliveryCount()
    private var deliveredPerSecond = 0

    private var location: CLLocationManager?
    private var askedLocation = false
    private let button = UIButton(type: .system)
    private var buttonSince = CACurrentMediaTime()
    private var buttonState = ""

    init(controller: AVPlayerViewController, player: AVPlayer, host: any IosCarPlaybackHost, title: String) {
        self.controller = controller
        self.player = player
        self.host = host
        self.title = title
        super.init()
    }

    // MARK: - 开始与结束

    func start(artworkUrl: String?) {
        // 锁屏、切到别的应用时声音接着放
        player.audiovisualBackgroundPlaybackPolicy = .continuesIfPossible
        registerCommands()
        observe()
        installButton()
        loadCover(artworkUrl)
        publish()
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + 1, repeating: 1)
        timer.setEventHandler { [weak self] in self?.slowTick() }
        timer.resume()
        slowTimer = timer
    }

    func stop() {
        guard !stopped else { return }
        stopped = true
        slowTimer?.cancel()
        slowTimer = nil
        stopFrames()
        stopLocation()
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        observers.removeAll()
        observations.forEach { $0.invalidate() }
        observations.removeAll()
        targets.forEach { command, target in command.removeTarget(target) }
        targets.removeAll()
        button.removeFromSuperview()
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    func queueChanged(artworkUrl: String?) {
        guard !stopped else { return }
        updateQueueCommands()
        loadCover(artworkUrl)
    }

    private func observe() {
        let center = NotificationCenter.default
        let refresh: (Notification) -> Void = { [weak self] _ in
            self?.checkExternal()
            self?.evaluate()
            self?.publish()
        }
        for name in [
            AVAudioSession.routeChangeNotification,
            UIApplication.didBecomeActiveNotification,
            UIApplication.willResignActiveNotification,
            UIApplication.didEnterBackgroundNotification,
            AVPlayerItem.timeJumpedNotification,
        ] {
            observers.append(center.addObserver(forName: name, object: nil, queue: .main, using: refresh))
        }
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            self?.interrupted(note)
        })
        observations.append(player.observe(\.timeControlStatus) { [weak self] _, _ in
            DispatchQueue.main.async { self?.publish() }
        })
        observations.append(player.observe(\.isExternalPlaybackActive) { [weak self] _, _ in
            DispatchQueue.main.async { self?.checkExternal() }
        })
    }

    private func interrupted(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
        switch type {
        case .began:
            resumeAfterInterruption = player.rate > 0 || player.timeControlStatus == .waitingToPlayAtSpecifiedRate
        case .ended:
            let options = AVAudioSession.InterruptionOptions(rawValue: note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0)
            if resumeAfterInterruption, options.contains(.shouldResume) { player.play() }
            resumeAfterInterruption = false
        @unknown default:
            break
        }
    }

    // MARK: - 方向盘、车屏、锁屏按键

    private func registerCommands() {
        let center = MPRemoteCommandCenter.shared()
        add(center.playCommand) { [weak self] _ in
            self?.player.play()
            return .success
        }
        add(center.pauseCommand) { [weak self] _ in
            self?.player.pause()
            return .success
        }
        add(center.togglePlayPauseCommand) { [weak self] _ in
            guard let self else { return .commandFailed }
            if self.player.rate > 0 { self.player.pause() } else { self.player.play() }
            return .success
        }
        center.skipForwardCommand.preferredIntervals = [NSNumber(value: Self.skipSeconds)]
        center.skipBackwardCommand.preferredIntervals = [NSNumber(value: Self.skipSeconds)]
        add(center.skipForwardCommand) { [weak self] _ in
            self?.seek(by: Self.skipSeconds)
            return .success
        }
        add(center.skipBackwardCommand) { [weak self] _ in
            self?.seek(by: -Self.skipSeconds)
            return .success
        }
        add(center.changePlaybackPositionCommand) { [weak self] event in
            guard let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            self?.seek(to: event.positionTime)
            return .success
        }
        add(center.nextTrackCommand) { [weak self] _ in
            guard let self, self.host.hasNext else { return .noSuchContent }
            self.host.playNext()
            return .success
        }
        add(center.previousTrackCommand) { [weak self] _ in
            guard let self, self.host.hasPrevious else { return .noSuchContent }
            self.host.playPrevious()
            return .success
        }
        updateQueueCommands()
    }

    private func add(_ command: MPRemoteCommand, _ handler: @escaping (MPRemoteCommandEvent) -> MPRemoteCommandHandlerStatus) {
        command.isEnabled = true
        targets.append((command, command.addTarget { event in
            if Thread.isMainThread { return handler(event) }
            return DispatchQueue.main.sync { handler(event) }
        }))
    }

    private func updateQueueCommands() {
        let center = MPRemoteCommandCenter.shared()
        center.nextTrackCommand.isEnabled = host.hasNext
        center.previousTrackCommand.isEnabled = host.hasPrevious
    }

    private func seek(by seconds: Double) {
        let now = player.currentTime().seconds
        if now.isFinite { seek(to: now + seconds) }
    }

    private func seek(to seconds: Double) {
        let end = duration ?? .greatestFiniteMagnitude
        let target = max(0, min(seconds, end))
        player.seek(to: CMTime(seconds: target, preferredTimescale: 600)) { [weak self] _ in
            DispatchQueue.main.async { self?.publish() }
        }
    }

    private var duration: Double? {
        guard let seconds = player.currentItem?.duration.seconds, seconds.isFinite, seconds > 0 else { return nil }
        return seconds
    }

    // MARK: - 正在播放

    private func publish(fast: Bool = false) {
        guard !stopped else { return }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: "Piko",
            MPNowPlayingInfoPropertyPlaybackRate: player.timeControlStatus == .playing ? Double(player.rate) : 0.0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: 1.0,
            // 每次都写：有过一次 true 以后不写不会变回来
            MPNowPlayingInfoPropertyIsLiveStream: false,
            // 同一个编号：每一帧都算同一条的新封面，不算换了一条
            MPNowPlayingInfoPropertyExternalContentIdentifier: contentIdentifier,
        ]
        let elapsed = player.currentTime().seconds
        if elapsed.isFinite { info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = max(0, elapsed) }
        if let duration { info[MPMediaItemPropertyPlaybackDuration] = duration }
        // 没在送画面时只放封面，不留着最后一帧
        if let image = (frameTimer != nil ? lastFrame : nil) ?? cover {
            let counter = delivered
            info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { _ in
                counter.add()
                return image
            }
        }
        let center = MPNowPlayingInfoCenter.default()
        if fast { NowPlayingRate.skipWait(center) }
        center.nowPlayingInfo = info
    }

    private func loadCover(_ address: String?) {
        guard let address, !address.isEmpty, address != coverUrl, let url = URL(string: address), url.scheme == "https" else { return }
        coverUrl = address
        URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data, data.count < 8_000_000, let image = UIImage(data: data) else { return }
            DispatchQueue.main.async {
                guard let self, !self.stopped else { return }
                self.cover = image
                self.publish()
            }
        }.resume()
    }

    // MARK: - 什么时候送画面

    private var carConnected: Bool {
        AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .carAudio }
    }

    private var pictureWanted: Bool {
        get { UserDefaults.standard.object(forKey: Self.pictureKey) as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: Self.pictureKey) }
    }

    private func slowTick() {
        guard !stopped else { return }
        deliveredPerSecond = delivered.take()
        checkExternal()
        evaluate()
        if frameTimer == nil { publish() }
        updateButton()
    }

    private func checkExternal() {
        guard !stopped else { return }
        let now = player.isExternalPlaybackActive
            || AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .airPlay }
        guard now != external else { return }
        external = now
        host.externalPlayback(active: now)
    }

    /// 连着 CarPlay、开着开关、应用在前台、没投出去、确认停住，缺一样都不送。
    private func evaluate() {
        guard !stopped else { return }
        let wanted = carConnected && pictureWanted
        if wanted { startLocation() } else { stopLocation() }
        let ready = wanted && UIApplication.shared.applicationState == .active && !external
            && host.parked(now: CACurrentMediaTime())
        if ready { startFrames() } else { stopFrames() }
    }

    private func startFrames() {
        attachOutput()
        guard frameTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(flags: .strict, queue: .main)
        timer.schedule(deadline: .now(), repeating: 1 / Self.framesPerSecond, leeway: .milliseconds(1))
        timer.setEventHandler { [weak self] in self?.frameTick() }
        timer.resume()
        frameTimer = timer
    }

    private func stopFrames() {
        lastFrame = nil
        if let output, let outputItem { outputItem.remove(output) }
        output = nil
        outputItem = nil
        guard let timer = frameTimer else { return }
        timer.cancel()
        frameTimer = nil
        // 车一动就换回封面，不等下一秒
        publish(fast: true)
    }

    private func attachOutput() {
        guard let item = player.currentItem, item.status == .readyToPlay, item !== outputItem else { return }
        if let output, let outputItem { outputItem.remove(output) }
        let track = item.tracks.compactMap { $0.assetTrack }.first { $0.mediaType == .video }
        let size = track?.naturalSize ?? item.presentationSize
        orientation = Self.orientation(of: track?.preferredTransform ?? .identity)
        var attributes: [String: Any] = [kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA)]
        if size.width > 0, size.height > 0 {
            let scale = min(1, Self.side / max(size.width, size.height))
            attributes[kCVPixelBufferWidthKey as String] = max(2, Int((size.width * scale).rounded()))
            attributes[kCVPixelBufferHeightKey as String] = max(2, Int((size.height * scale).rounded()))
        }
        let next = AVPlayerItemVideoOutput(pixelBufferAttributes: attributes)
        item.add(next)
        output = next
        outputItem = item
    }

    /// 手机竖着拍的视频存成横的，方向记在变换里。
    private static func orientation(of t: CGAffineTransform) -> CGImagePropertyOrientation {
        switch (t.a, t.b, t.c, t.d) {
        case (0, 1, -1, 0): return .right
        case (0, -1, 1, 0): return .left
        case (-1, 0, 0, -1): return .down
        default: return .up
        }
    }

    private func frameTick() {
        guard !stopped, frameTimer != nil else { return }
        let now = CACurrentMediaTime()
        guard host.parked(now: now), UIApplication.shared.applicationState == .active, !external else {
            evaluate()
            return
        }
        attachOutput()
        guard !rendering, let output else { return }
        let time = output.itemTime(forHostTime: now)
        guard output.hasNewPixelBuffer(forItemTime: time),
              let buffer = output.copyPixelBuffer(forItemTime: time, itemTimeForDisplay: nil) else { return }
        rendering = true
        let text = host.subtitleText()
        let direction = orientation
        renderQueue.async { [weak self] in
            let image = self?.render(buffer, direction, text)
            DispatchQueue.main.async {
                guard let self else { return }
                self.rendering = false
                guard !self.stopped, self.frameTimer != nil, let image else { return }
                self.lastFrame = image
                self.publish(fast: true)
            }
        }
    }

    /// 方形黑底，画面按比例放中间，字幕放最下面（横的视频正好在黑边里）。
    private func render(_ buffer: CVPixelBuffer, _ direction: CGImagePropertyOrientation, _ text: String?) -> UIImage? {
        let side = Self.side
        var image = CIImage(cvPixelBuffer: buffer).oriented(direction)
        let longest = max(image.extent.width, image.extent.height)
        guard longest > 0 else { return nil }
        let scale = side / longest
        image = image.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        guard let cut = context.createCGImage(image, from: image.extent) else { return nil }
        let size = CGSize(width: cut.width, height: cut.height)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).image { drawing in
            UIColor.black.setFill()
            drawing.fill(CGRect(x: 0, y: 0, width: side, height: side))
            UIImage(cgImage: cut).draw(in: CGRect(x: (side - size.width) / 2, y: (side - size.height) / 2, width: size.width, height: size.height))
            if let text, !text.isEmpty { Self.draw(text, side: side) }
        }
    }

    private static func draw(_ text: String, side: CGFloat) {
        let style = NSMutableParagraphStyle()
        style.alignment = .center
        let attributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 34, weight: .semibold),
            .foregroundColor: UIColor.white,
            .strokeColor: UIColor.black,
            .strokeWidth: -3.0,
            .paragraphStyle: style,
        ]
        let line = NSAttributedString(string: text, attributes: attributes)
        let width = side - 24
        let height = min(line.boundingRect(
            with: CGSize(width: width, height: side / 2),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            context: nil
        ).height.rounded(.up), side / 2)
        line.draw(
            with: CGRect(x: 12, y: side - height - 10, width: width, height: height),
            options: [.usesLineFragmentOrigin, .usesFontLeading, .truncatesLastVisibleLine],
            context: nil
        )
    }

    // MARK: - 定位，只用来判断停没停住；不保存，不发出去

    private func startLocation() {
        if let manager = location {
            if manager.authorizationStatus == .notDetermined { startUpdates(manager) }
            return
        }
        let manager = CLLocationManager()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBestForNavigation
        manager.distanceFilter = kCLDistanceFilterNone
        manager.activityType = .automotiveNavigation
        manager.pausesLocationUpdatesAutomatically = false
        location = manager
        startUpdates(manager)
    }

    private func startUpdates(_ manager: CLLocationManager) {
        switch manager.authorizationStatus {
        case .notDetermined:
            // 只问一次：反复调用也只会弹一次，但没必要
            guard !askedLocation, UIApplication.shared.applicationState == .active else { return }
            askedLocation = true
            manager.requestWhenInUseAuthorization()
        case .authorizedWhenInUse, .authorizedAlways:
            manager.startUpdatingLocation()
        default:
            break
        }
    }

    private func stopLocation() {
        guard let manager = location else { return }
        manager.stopUpdatingLocation()
        manager.delegate = nil
        location = nil
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        guard manager === location else { return }
        startUpdates(manager)
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard manager === location, !stopped, let last = locations.last else { return }
        host.location(
            now: CACurrentMediaTime(),
            precise: manager.accuracyAuthorization == .fullAccuracy,
            ageSeconds: -last.timestamp.timeIntervalSinceNow,
            speed: last.speed,
            speedAccuracy: last.speedAccuracy
        )
        evaluate()
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {}

    // MARK: - 手机上的「车屏」按钮：开关小画面、看它在干什么

    private func installButton() {
        button.setTitle("车屏", for: .normal)
        button.setTitleColor(.white, for: .normal)
        button.backgroundColor = UIColor.black.withAlphaComponent(0.45)
        button.layer.cornerRadius = 8
        button.showsMenuAsPrimaryAction = true
        button.isHidden = true
        controller?.view.addSubview(button)
    }

    private func updateButton() {
        guard let view = controller?.view else { return }
        let connected = carConnected
        if !connected { buttonSince = CACurrentMediaTime() }
        let visible = connected && (player.rate == 0 || CACurrentMediaTime() - buttonSince < 8)
        if button.isHidden == visible { button.isHidden = !visible }
        guard visible else { return }
        button.frame = CGRect(x: view.bounds.width - view.safeAreaInsets.right - 76, y: view.bounds.height * 0.5 - 20, width: 64, height: 36)
        let state = stateText()
        guard state != buttonState else { return }
        buttonState = state
        let wanted = pictureWanted
        let toggle = UIAction(title: wanted ? "✓ 停车小画面" : "停车小画面") { [weak self] _ in
            guard let self else { return }
            self.pictureWanted = !wanted
            self.evaluate()
            self.buttonState = ""
            self.updateButton()
        }
        let status = UIAction(title: state, attributes: .disabled) { _ in }
        button.menu = UIMenu(title: "", children: [toggle, status])
    }

    private func stateText() -> String {
        guard pictureWanted else { return "小画面已关，只放声音和封面" }
        guard let location else { return "准备中" }
        switch location.authorizationStatus {
        case .notDetermined: return "等你允许定位"
        case .denied, .restricted: return "没有定位权限，只放封面"
        default: break
        }
        guard location.accuracyAuthorization == .fullAccuracy else { return "要打开“精确位置”，现在只放封面" }
        if external { return "正在投屏，不送小画面" }
        if frameTimer != nil {
            return NowPlayingRate.canSkip ? "已停住，系统每秒收 \(deliveredPerSecond) 张" : "已停住；这个系统版本只能每秒约 2 张"
        }
        let left = Int(host.secondsUntilParked(now: CACurrentMediaTime()))
        return left > 0 ? "停住了，再等 \(left) 秒" : "在走或定位不准，只放封面"
    }
}
