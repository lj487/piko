import AVFoundation
import AVKit
import CoreImage
import CoreLocation
import CoreMotion
import Darwin
import MediaPlayer
import Network
import ObjectiveC
import PikoKit
import UIKit

/// 车载与锁屏的“正在播放”：片名、封面、进度，方向盘和车屏上的播放、快退快进、上一个下一个；锁屏和切到导航时声音不断。
/// 连着 CarPlay 且确认停住时，把画面一帧帧当封面送上去（停车小画面，试验）。不需要 CarPlay 权限。
///
/// 送画面的办法来自 Burak4Arslan/video-on-carplay（MIT，见 docs/THIRD-PARTY-CARPLAY.md）；停车锁在 Kotlin 的 ParkingLock 里，没有关掉它的开关。
final class CarPlayback: NSObject, IosCarPlaybackDelegate {
    private var session: CarSession?
    private let network = NWPathMonitor()

    override init() {
        super.init()
        network.start(queue: DispatchQueue(label: "dev.piko.airplay.network"))
    }

    func airPlayNetwork() -> IosAirPlayNetwork? {
        let path = network.currentPath
        let names = Set(path.availableInterfaces.filter {
            ($0.type == .wifi || $0.type == .wiredEthernet) && path.usesInterfaceType($0.type)
        }.map(\.name))
        guard !names.isEmpty else { return nil }
        var first: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&first) == 0, let first else { return nil }
        defer { freeifaddrs(first) }
        for interface in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let item = interface.pointee
            guard names.contains(String(cString: item.ifa_name)), let address = item.ifa_addr,
                  address.pointee.sa_family == UInt8(AF_INET), let mask = item.ifa_netmask,
                  let ip = numericAddress(address), let netmask = numericAddress(mask) else { continue }
            return IosAirPlayNetwork(address: ip, mask: netmask)
        }
        return nil
    }

    private func numericAddress(_ address: UnsafePointer<sockaddr>) -> String? {
        let count = Int(NI_MAXHOST)
        var name = [CChar](repeating: 0, count: count)
        guard getnameinfo(address, socklen_t(address.pointee.sa_len), &name, socklen_t(count), nil, 0, NI_NUMERICHOST) == 0 else { return nil }
        return String(cString: name)
    }

    func attach(view: UIView, player: AVPlayer, host: any IosCarPlaybackHost, title: String, artworkUrl: String?) {
        session?.stop()
        let next = CarSession(view: view, player: player, host: host, title: title)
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

/// 系统来取封面的次数和要的大小：取一次就是真的传出去一张。
private final class DeliveryCount: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    private var largest = CGSize.zero

    func add(_ size: CGSize) {
        lock.lock()
        count += 1
        if size.width * size.height > largest.width * largest.height { largest = size }
        lock.unlock()
    }

    func take() -> (count: Int, size: CGSize) {
        lock.lock()
        defer {
            count = 0
            largest = .zero
            lock.unlock()
        }
        return (count, largest)
    }
}

/// 送上车屏的画面形状。
private enum CarShape: Int, CaseIterable {
    case whole, fill, wide

    var title: String {
        switch self {
        case .whole: return "完整画面（方形，留黑边）"
        case .fill: return "铺满方形（裁两边）"
        case .wide: return "宽屏 16:9"
        }
    }

    func canvas(_ side: CGFloat) -> CGSize {
        self == .wide ? CGSize(width: side, height: (side * 9 / 16).rounded()) : CGSize(width: side, height: side)
    }
}

/// 没有自己选过的项目用车型的默认值。
private enum CarModel: Int, CaseIterable {
    case automatic, bmw, generic

    var title: String {
        switch self {
        case .automatic: return "自动"
        case .bmw: return "宝马"
        case .generic: return "通用"
        }
    }
}

private struct CarDefaults {
    let size: Int
    let shape: CarShape
    let subtitle: Int

    static let generic = CarDefaults(size: 900, shape: .whole, subtitle: 1)
    /// 实测一台宝马的 CarPlay 区域高 720 像素，封面框比 600 还小：像素不用多，把框填满、字放大更清楚
    static let bmw = CarDefaults(size: 600, shape: .fill, subtitle: 2)
}

/// 最近十几秒走过的位置。车上来的定位可能不带速度误差，速度也可能填的是 0，用位置变化再核一遍。
private final class MotionTrail {
    private var points: [CLLocation] = []

    /// 这十几秒的平均速度（米每秒）；还不够久、位置不准时为 nil。
    func add(_ location: CLLocation) -> Double? {
        if let last = points.last, location.timestamp <= last.timestamp || location.timestamp.timeIntervalSince(last.timestamp) > 8 {
            points.removeAll()
        }
        points.append(location)
        points.removeAll { location.timestamp.timeIntervalSince($0.timestamp) > 12 }
        guard let first = points.first, first.horizontalAccuracy >= 0, first.horizontalAccuracy <= 30,
              location.horizontalAccuracy >= 0, location.horizontalAccuracy <= 30 else { return nil }
        let seconds = location.timestamp.timeIntervalSince(first.timestamp)
        return seconds >= 6 ? location.distance(from: first) / seconds : nil
    }
}

private final class CarSession: NSObject, CLLocationManagerDelegate {
    private static let pictureKey = "viewer.carPicture"
    private static let sizeKey = "viewer.carSize"
    private static let shapeKey = "viewer.carShape"
    private static let modelKey = "viewer.carModel"
    private static let subtitleKey = "viewer.carSubtitle"
    private static let rateKey = "viewer.carRate"
    private static let wheelSeekKey = "viewer.carWheelSeek"
    private static let sizes = [600, 900, 1200]
    private static let rates = [12, 24, 30]
    private static let subtitleNames = ["小", "中", "大"]
    private static let subtitleScales: [CGFloat] = [0.045, 0.057, 0.085]
    private static let skipSeconds = 15.0
    private static let wheelSeconds = 30.0
    /// 播放器这么久没给新画面（后台、锁屏时系统会停掉），改成自己从文件里取
    private static let silentSeconds = 0.7
    private static let pausedLocationSeconds = 300.0

    private let player: AVPlayer
    private weak var view: UIView?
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
    /// 在后台系统不让用显卡，用处理器画
    private let backgroundContext = CIContext(options: [.useSoftwareRenderer: true])
    private var rendering = false
    private var generator: AVAssetImageGenerator?
    private var generatorRetryAt = 0.0
    private var lastOutputAt = 0.0
    private let delivered = DeliveryCount()
    private var deliveredPerSecond = 0
    private var requestedSize = CGSize.zero
    private var pausedSince: Double?

    private var location: CLLocationManager?
    private var askedLocation = false
    private var trail = MotionTrail()
    private var fromCar = false
    private let motion = CMMotionManager()
    private var shakeSquares = 0.0
    private var shakeCount = 0
    private var shakeAmount = -1.0
    private let button = UIButton(type: .system)
    private var buttonSince = CACurrentMediaTime()

    init(view: UIView, player: AVPlayer, host: any IosCarPlaybackHost, title: String) {
        self.view = view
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
        // 宝马等很多车的方向盘只有上一个下一个，可以改成快退快进
        add(center.nextTrackCommand) { [weak self] _ in
            guard let self else { return .commandFailed }
            if self.wheelSeeks {
                self.seek(by: Self.wheelSeconds)
                return .success
            }
            guard self.host.hasNext else { return .noSuchContent }
            self.host.playNext()
            return .success
        }
        add(center.previousTrackCommand) { [weak self] _ in
            guard let self else { return .commandFailed }
            if self.wheelSeeks {
                self.seek(by: -Self.wheelSeconds)
                return .success
            }
            guard self.host.hasPrevious else { return .noSuchContent }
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
        center.nextTrackCommand.isEnabled = wheelSeeks || host.hasNext
        center.previousTrackCommand.isEnabled = wheelSeeks || host.hasPrevious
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
            info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { size in
                counter.add(size)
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

    private var carName: String {
        AVAudioSession.sharedInstance().currentRoute.outputs.first { $0.portType == .carAudio }?.portName ?? ""
    }

    private func saved(_ key: String) -> Int? {
        UserDefaults.standard.object(forKey: key) as? Int
    }

    private var model: CarModel {
        saved(Self.modelKey).flatMap(CarModel.init(rawValue:)) ?? .automatic
    }

    private var isBmw: Bool {
        switch model {
        case .bmw: return true
        case .generic: return false
        case .automatic: return carName.lowercased().contains("bmw")
        }
    }

    private var defaults: CarDefaults { isBmw ? .bmw : .generic }

    private var side: CGFloat {
        let value = saved(Self.sizeKey) ?? defaults.size
        return CGFloat(Self.sizes.contains(value) ? value : defaults.size)
    }

    private var shape: CarShape {
        saved(Self.shapeKey).flatMap(CarShape.init(rawValue:)) ?? defaults.shape
    }

    private var subtitleSize: Int {
        let value = saved(Self.subtitleKey) ?? defaults.subtitle
        return Self.subtitleScales.indices.contains(value) ? value : defaults.subtitle
    }

    private var rate: Int {
        let value = saved(Self.rateKey) ?? 24
        return Self.rates.contains(value) ? value : 24
    }

    private var wheelSeeks: Bool { UserDefaults.standard.bool(forKey: Self.wheelSeekKey) }

    private func slowTick() {
        guard !stopped else { return }
        let taken = delivered.take()
        deliveredPerSecond = taken.count
        if taken.count > 0 { requestedSize = taken.size }
        if player.rate == 0 {
            if pausedSince == nil { pausedSince = CACurrentMediaTime() }
        } else {
            pausedSince = nil
        }
        reportShake()
        checkExternal()
        evaluate()
        if frameTimer == nil { publish() }
        updateButton()
    }

    /// 速度读不出时（地下车库）停车锁靠它判断
    private func reportShake() {
        guard let manager = location else { return }
        let status = manager.authorizationStatus
        let allowed = (status == .authorizedWhenInUse || status == .authorizedAlways) && manager.accuracyAuthorization == .fullAccuracy
        let amount = shakeCount >= 10 ? (shakeSquares / Double(shakeCount)).squareRoot() : -1
        shakeSquares = 0
        shakeCount = 0
        shakeAmount = amount
        host.shake(now: CACurrentMediaTime(), amount: amount, allowed: allowed)
    }

    private func startMotion() {
        guard motion.isDeviceMotionAvailable, !motion.isDeviceMotionActive else { return }
        motion.deviceMotionUpdateInterval = 0.04
        motion.startDeviceMotionUpdates(to: .main) { [weak self] data, _ in
            guard let self, let force = data?.userAcceleration else { return }
            self.shakeSquares += force.x * force.x + force.y * force.y + force.z * force.z
            self.shakeCount += 1
        }
    }

    private func checkExternal() {
        guard !stopped else { return }
        let now = player.isExternalPlaybackActive
            || AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .airPlay }
        guard now != external else { return }
        external = now
        host.externalPlayback(active: now)
    }

    /// 连着 CarPlay、开着开关、没投出去、确认停住，就送。前台、小窗、后台都一样。
    private func evaluate() {
        guard !stopped else { return }
        // 暂停久了就不再占着定位
        let idle = pausedSince.map { CACurrentMediaTime() - $0 > Self.pausedLocationSeconds } ?? false
        let wanted = carConnected && pictureWanted && !idle
        if wanted { startLocation() } else { stopLocation() }
        if wanted && !external && host.parked(now: CACurrentMediaTime()) { startFrames() } else { stopFrames() }
    }

    private func startFrames() {
        attachOutput()
        guard frameTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(flags: .strict, queue: .main)
        timer.schedule(deadline: .now(), repeating: 1 / Double(rate), leeway: .milliseconds(1))
        timer.setEventHandler { [weak self] in self?.frameTick() }
        timer.resume()
        frameTimer = timer
    }

    private func stopFrames() {
        lastFrame = nil
        dropOutput()
        guard let timer = frameTimer else { return }
        timer.cancel()
        frameTimer = nil
        // 车一动就换回封面，不等下一秒
        publish(fast: true)
    }

    private func dropOutput() {
        if let output, let outputItem { outputItem.remove(output) }
        output = nil
        outputItem = nil
        generator?.cancelAllCGImageGeneration()
        generator = nil
    }

    private func attachOutput() {
        guard let item = player.currentItem, item.status == .readyToPlay, item !== outputItem else { return }
        dropOutput()
        let side = self.side
        let track = item.tracks.compactMap { $0.assetTrack }.first { $0.mediaType == .video }
        let size = track?.naturalSize ?? item.presentationSize
        orientation = Self.orientation(of: track?.preferredTransform ?? .identity)
        var attributes: [String: Any] = [kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA)]
        if size.width > 0, size.height > 0 {
            // 铺满要按短边够大来取
            let reference = shape == .fill ? min(size.width, size.height) : max(size.width, size.height)
            let scale = min(1, side / reference)
            attributes[kCVPixelBufferWidthKey as String] = max(2, Int((size.width * scale).rounded()))
            attributes[kCVPixelBufferHeightKey as String] = max(2, Int((size.height * scale).rounded()))
        }
        let next = AVPlayerItemVideoOutput(pixelBufferAttributes: attributes)
        item.add(next)
        output = next
        outputItem = item
        lastOutputAt = CACurrentMediaTime()
        generatorRetryAt = 0
        // 转码流（m3u8）没法单独取画面
        if let asset = item.asset as? AVURLAsset,
           asset.url.isFileURL || ["mp4", "m4v", "mov"].contains(asset.url.pathExtension.lowercased()) {
            let maker = AVAssetImageGenerator(asset: asset)
            maker.appliesPreferredTrackTransform = true
            let limit = shape == .fill ? side * 2 : side
            maker.maximumSize = CGSize(width: limit, height: limit)
            maker.requestedTimeToleranceBefore = CMTime(seconds: 0.15, preferredTimescale: 600)
            maker.requestedTimeToleranceAfter = CMTime(seconds: 0.15, preferredTimescale: 600)
            generator = maker
        }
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
        guard host.parked(now: now), !external else {
            evaluate()
            return
        }
        attachOutput()
        guard !rendering, let output else { return }
        let text = host.subtitleText()
        let canvas = shape.canvas(side)
        let fill = shape == .fill
        let letters = Self.subtitleScales[subtitleSize]
        let direction = orientation
        let painter = UIApplication.shared.applicationState == .background ? backgroundContext : context
        let time = output.itemTime(forHostTime: now)
        if output.hasNewPixelBuffer(forItemTime: time),
           let buffer = output.copyPixelBuffer(forItemTime: time, itemTimeForDisplay: nil) {
            lastOutputAt = now
            rendering = true
            renderQueue.async { [weak self] in
                let image = CIImage(cvPixelBuffer: buffer).oriented(direction)
                let frame = painter.createCGImage(image, from: image.extent).map { CarSession.compose($0, canvas, fill, text, letters) }
                DispatchQueue.main.async { self?.finish(frame) }
            }
        } else if let generator, player.rate > 0, now - lastOutputAt > Self.silentSeconds, now >= generatorRetryAt {
            rendering = true
            let request = [NSValue(time: player.currentTime())]
            generator.generateCGImagesAsynchronously(forTimes: request) { [weak self] _, picture, _, _, _ in
                let frame = picture.map { CarSession.compose($0, canvas, fill, text, letters) }
                DispatchQueue.main.async {
                    // 取不到就过几秒再试
                    if frame == nil { self?.generatorRetryAt = CACurrentMediaTime() + 5 }
                    self?.finish(frame)
                }
            }
        }
    }

    private func finish(_ frame: UIImage?) {
        rendering = false
        // 画这一帧的时候车可能动了
        guard !stopped, frameTimer != nil, let frame, host.parked(now: CACurrentMediaTime()) else { return }
        lastFrame = frame
        publish(fast: true)
    }

    /// 黑底，画面按比例放中间或铺满，字幕放最下面（方形完整画面时正好在黑边里）。
    private static func compose(_ picture: CGImage, _ canvas: CGSize, _ fill: Bool, _ text: String?, _ letters: CGFloat) -> UIImage {
        let width = CGFloat(max(1, picture.width))
        let height = CGFloat(max(1, picture.height))
        let across = canvas.width / width
        let down = canvas.height / height
        let scale = fill ? max(across, down) : min(across, down)
        let size = CGSize(width: width * scale, height: height * scale)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: canvas, format: format).image { drawing in
            UIColor.black.setFill()
            drawing.fill(CGRect(origin: .zero, size: canvas))
            UIImage(cgImage: picture).draw(in: CGRect(
                x: (canvas.width - size.width) / 2,
                y: (canvas.height - size.height) / 2,
                width: size.width,
                height: size.height
            ))
            if let text, !text.isEmpty { draw(text, canvas, letters) }
        }
    }

    private static func draw(_ text: String, _ canvas: CGSize, _ letters: CGFloat) {
        let style = NSMutableParagraphStyle()
        style.alignment = .center
        let attributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: canvas.width * letters, weight: .semibold),
            .foregroundColor: UIColor.white,
            .strokeColor: UIColor.black,
            .strokeWidth: -3.0,
            .paragraphStyle: style,
        ]
        let line = NSAttributedString(string: text, attributes: attributes)
        let width = canvas.width - 24
        let height = min(line.boundingRect(
            with: CGSize(width: width, height: canvas.height / 2),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            context: nil
        ).height.rounded(.up), canvas.height / 2)
        line.draw(
            with: CGRect(x: 12, y: canvas.height - height - 10, width: width, height: height),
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
        // 小窗和后台也要知道车停没停。没声明后台定位时打开它会闪退
        if (Bundle.main.object(forInfoDictionaryKey: "UIBackgroundModes") as? [String])?.contains("location") == true {
            manager.allowsBackgroundLocationUpdates = true
            manager.showsBackgroundLocationIndicator = true
        }
        location = manager
        trail = MotionTrail()
        startMotion()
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
        motion.stopDeviceMotionUpdates()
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
        var speed = last.speed
        var error = last.speedAccuracy
        let measured = trail.add(last)
        fromCar = last.sourceInformation?.isProducedByAccessory == true
        if fromCar, error < 0 {
            // 车给的定位不带速度误差：位置也没动才认
            error = measured == nil ? -1 : 1
            if let measured, speed >= 0 { speed = max(speed, measured) }
        } else if let measured, measured > 5, speed >= 0 {
            // 速度说没动、位置却走了很远：按在动算（小的漂移不管）
            speed = max(speed, measured)
        }
        host.location(
            now: CACurrentMediaTime(),
            precise: manager.accuracyAuthorization == .fullAccuracy,
            ageSeconds: -last.timestamp.timeIntervalSinceNow,
            speed: speed,
            speedAccuracy: error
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
        // 每次打开时现做，开着的时候不会被换掉
        button.menu = UIMenu(title: "", children: [UIDeferredMenuElement.uncached { [weak self] done in
            done(self?.menuItems() ?? [])
        }])
        view?.addSubview(button)
    }

    private func updateButton() {
        guard let view else { return }
        let connected = carConnected
        if !connected { buttonSince = CACurrentMediaTime() }
        let visible = connected && (player.rate == 0 || CACurrentMediaTime() - buttonSince < 8)
        if button.isHidden == visible { button.isHidden = !visible }
        guard visible else { return }
        button.frame = CGRect(x: view.bounds.width - view.safeAreaInsets.right - 76, y: view.bounds.height * 0.5 - 20, width: 64, height: 36)
    }

    private func menuItems() -> [UIMenuElement] {
        let wanted = pictureWanted
        let toggle = UIAction(title: wanted ? "✓ 停车小画面" : "停车小画面") { [weak self] _ in
            guard let self else { return }
            self.pictureWanted = !wanted
            self.evaluate()
        }
        let status = UIAction(title: stateText(), attributes: .disabled) { _ in }
        let nowSize = Int(side)
        let sizes = UIMenu(title: "清晰度", children: Self.sizes.map { size in
            UIAction(title: size == nowSize ? "✓ \(size)" : "\(size)") { [weak self] _ in self?.choose(size, for: CarSession.sizeKey) }
        })
        let nowShape = shape
        let shapes = UIMenu(title: "画面", children: CarShape.allCases.map { item in
            UIAction(title: item == nowShape ? "✓ " + item.title : item.title) { [weak self] _ in
                self?.choose(item.rawValue, for: CarSession.shapeKey)
            }
        })
        let nowModel = model
        let models = UIMenu(title: "车型", children: CarModel.allCases.map { item in
            UIAction(title: item == nowModel ? "✓ " + item.title : item.title) { [weak self] _ in
                self?.choose(item.rawValue, for: CarSession.modelKey, clearing: [CarSession.sizeKey, CarSession.shapeKey, CarSession.subtitleKey])
            }
        })
        let nowLetters = subtitleSize
        let letters = UIMenu(title: "字幕大小", children: Self.subtitleNames.enumerated().map { index, name in
            UIAction(title: index == nowLetters ? "✓ " + name : name) { [weak self] _ in self?.choose(index, for: CarSession.subtitleKey) }
        })
        let nowRate = rate
        let rates = UIMenu(title: "每秒张数", children: Self.rates.map { value in
            UIAction(title: value == nowRate ? "✓ \(value)" : "\(value)") { [weak self] _ in self?.choose(value, for: CarSession.rateKey) }
        })
        let seeks = wheelSeeks
        let wheel = UIAction(title: seeks ? "方向盘上一个/下一个：跳 30 秒" : "方向盘上一个/下一个：换视频") { [weak self] _ in
            guard let self else { return }
            UserDefaults.standard.set(!seeks, forKey: CarSession.wheelSeekKey)
            self.updateQueueCommands()
        }
        return [status, toggle, models, sizes, shapes, letters, rates, wheel]
    }

    private func choose(_ value: Int, for key: String, clearing others: [String] = []) {
        UserDefaults.standard.set(value, forKey: key)
        others.forEach { UserDefaults.standard.removeObject(forKey: $0) }
        // 换了设置，重新取画面
        stopFrames()
        evaluate()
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
            let size = requestedSize == .zero ? "" : "，要 \(Int(requestedSize.width))×\(Int(requestedSize.height))"
            return (NowPlayingRate.canSkip ? "已停住，系统每秒收 \(deliveredPerSecond) 张" : "已停住；这个系统版本只能每秒约 2 张") + size
        }
        let left = Int(host.secondsUntilParked(now: CACurrentMediaTime()))
        let source = (fromCar ? "，定位来自车" : "，定位来自手机") + (carName.isEmpty ? "" : "（\(carName)）")
            + (shakeAmount < 0 ? "" : String(format: "，晃动 %.4f", shakeAmount))
        return (left > 0 ? "停住了，再等 \(left) 秒" : "在走，或者还确认不了停住，只放封面") + source
    }
}
