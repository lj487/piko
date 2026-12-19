import AVFoundation
import Darwin
import MediaPlayer
import Network
import PikoKit
import UIKit

/// 监听 AirPlay 路由。只有系统播放器需要在这里接管锁屏媒体控制。
final class PlaybackSessionBridge: NSObject, IosPlaybackSessionDelegate {
    private var session: PlaybackSession?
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

    func attach(player: AVPlayer, host: any IosPlaybackSessionHost, systemPlayer: Bool, title: String, artworkUrl: String?) {
        session?.stop()
        let next = PlaybackSession(player: player, host: host, systemPlayer: systemPlayer, title: title)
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

private final class PlaybackSession {
    private static let skipSeconds = 15.0
    private let player: AVPlayer
    private let host: any IosPlaybackSessionHost
    private let title: String
    private let contentIdentifier = "piko." + UUID().uuidString

    private var stopped = false
    private var cover: UIImage?
    private var coverUrl: String?
    private var targets: [(MPRemoteCommand, Any)] = []
    private var observers: [NSObjectProtocol] = []
    private var observations: [NSKeyValueObservation] = []
    private let systemPlayer: Bool
    private var timeObserver: Any?
    private var coverTask: URLSessionDataTask?
    private var external = false
    private var resumeAfterInterruption = false

    init(player: AVPlayer, host: any IosPlaybackSessionHost, systemPlayer: Bool, title: String) {
        self.player = player
        self.host = host
        self.systemPlayer = systemPlayer
        self.title = title
    }

    func start(artworkUrl: String?) {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] _ in
            self?.checkExternal()
        })
        observations.append(player.observe(\.isExternalPlaybackActive, options: [.initial, .new]) { [weak self] _, _ in
            DispatchQueue.main.async { self?.checkExternal() }
        })

        // PlayerScreen 自行通过 PlaybackMedia 管理锁屏按键、隐私设置和音频中断。
        guard systemPlayer else { return }
        player.audiovisualBackgroundPlaybackPolicy = .continuesIfPossible
        registerCommands()
        observePlayback()
        loadCover(artworkUrl)
        publish()
    }

    func stop() {
        guard !stopped else { return }
        stopped = true
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        observers.removeAll()
        observations.forEach { $0.invalidate() }
        observations.removeAll()
        guard systemPlayer else { return }
        if let timeObserver { player.removeTimeObserver(timeObserver) }
        timeObserver = nil
        coverTask?.cancel()
        coverTask = nil
        targets.forEach { command, target in command.removeTarget(target) }
        targets.removeAll()
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    func queueChanged(artworkUrl: String?) {
        guard systemPlayer, !stopped else { return }
        updateQueueCommands()
        loadCover(artworkUrl)
    }

    private func observePlayback() {
        let center = NotificationCenter.default
        let refresh: (Notification) -> Void = { [weak self] _ in self?.publish() }
        for name in [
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
        // 系统根据速率推进进度。定期校准位置并补齐异步加载的时长。
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 5, preferredTimescale: 600), queue: .main) { [weak self] _ in
            self?.publish()
        }
        observations.append(player.observe(\.rate) { [weak self] _, _ in
            DispatchQueue.main.async { self?.publish() }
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

    // MARK: - 锁屏与耳机按键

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
            guard let self else { return .commandFailed }
            guard self.host.hasNext else { return .noSuchContent }
            self.host.playNext()
            return .success
        }
        add(center.previousTrackCommand) { [weak self] _ in
            guard let self else { return .commandFailed }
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

    private func publish() {
        guard !stopped else { return }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: "Piko",
            MPNowPlayingInfoPropertyPlaybackRate: player.timeControlStatus == .playing ? Double(player.rate) : 0.0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: 1.0,
            // 每次都写：有过一次 true 以后不写不会变回来
            MPNowPlayingInfoPropertyIsLiveStream: false,
            MPNowPlayingInfoPropertyExternalContentIdentifier: contentIdentifier,
        ]
        let elapsed = player.currentTime().seconds
        if elapsed.isFinite { info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = max(0, elapsed) }
        if let duration { info[MPMediaItemPropertyPlaybackDuration] = duration }
        if let image = cover {
            info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }

    private func loadCover(_ address: String?) {
        guard let address, !address.isEmpty, address != coverUrl, let url = URL(string: address), url.scheme == "https" else { return }
        coverUrl = address
        coverTask?.cancel()
        coverTask = URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data, data.count < 8_000_000, let image = UIImage(data: data) else { return }
            DispatchQueue.main.async {
                guard let self, !self.stopped, self.coverUrl == address else { return }
                self.cover = image
                self.publish()
            }
        }
        coverTask?.resume()
    }

    private func checkExternal() {
        guard !stopped else { return }
        let now = player.isExternalPlaybackActive
            || AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .airPlay }
        guard now != external else { return }
        external = now
        host.externalPlayback(active: now)
    }
}
