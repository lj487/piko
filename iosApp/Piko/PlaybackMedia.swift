import AVFoundation
import MediaPlayer
import UIKit
import PikoKit

/// One set of targets for the current engine. Invalidated before changing tracks.
@MainActor
final class PlaybackMedia {
    enum Command { case play, pause, toggle, skip(Double), seek(Double), next, previous }
    private let center = MPRemoteCommandCenter.shared()
    private var targets: [(MPRemoteCommand, Any)] = []
    private var artworkTask: URLSessionDataTask?
    private var coverURL: URL?
    private var artwork: MPMediaItemArtwork?
    private var last: Snapshot?
    private var dirty = true
    private struct Snapshot: Equatable {
        let title: String
        let duration: Double?
        let time: Double
        let rate: Float
        let seekable: Bool
        let step: Int
        let next: Bool
        let previous: Bool
    }

    init(_ perform: @escaping (Command) -> Bool) {
        func bind(_ target: MPRemoteCommand, _ action: @escaping (MPRemoteCommandEvent) -> Command?) {
            let token = target.addTarget { [weak self] event in
                guard let command = action(event) else { return .commandFailed }
                let apply = { [weak self] in self?.targets.isEmpty == false && perform(command) }
                return (Thread.isMainThread ? apply() : DispatchQueue.main.sync(execute: apply)) ? .success : .commandFailed
            }
            targets.append((target, token))
            target.isEnabled = true
        }
        bind(center.playCommand) { _ in .play }
        bind(center.pauseCommand) { _ in .pause }
        bind(center.togglePlayPauseCommand) { _ in .toggle }
        bind(center.skipForwardCommand) { _ in .skip(Double(PlaybackPreferences.seconds)) }
        bind(center.skipBackwardCommand) { _ in .skip(-Double(PlaybackPreferences.seconds)) }
        bind(center.changePlaybackPositionCommand) { ($0 as? MPChangePlaybackPositionCommandEvent).map { .seek($0.positionTime) } }
        bind(center.nextTrackCommand) { _ in .next }
        bind(center.previousTrackCommand) { _ in .previous }
    }

    func end() {
        artworkTask?.cancel()
        for (command, token) in targets {
            command.removeTarget(token)
            command.isEnabled = false
        }
        targets.removeAll()
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }

    func update(host: any IosPlayerHost, duration: Double?, time: Double, rate: Float, seekable: Bool, privateMode: Bool) {
        let address = !privateMode && host.queueIndex >= 0 && host.queueIndex < host.queueCount
            ? host.queuePicture(index: host.queueIndex) : nil
        let url = address.flatMap { URL(string: $0) }
        if url != coverURL {
            artworkTask?.cancel()
            coverURL = url
            artwork = nil
            dirty = true
            if let url, url.scheme == "https" {
                artworkTask = URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
                    guard let data, data.count < 4_000_000,
                          let image = UIImage(data: data)?.preparingThumbnail(of: CGSize(width: 512, height: 512)) else { return }
                    DispatchQueue.main.async {
                        guard let self, self.coverURL == url, !self.targets.isEmpty else { return }
                        self.artwork = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
                        self.dirty = true
                        if let last = self.last { self.publish(last) }
                    }
                }
                artworkTask?.resume()
            }
        }
        let state = Snapshot(title: privateMode ? "Piko 播放中" : host.name, duration: duration,
                             time: time, rate: rate, seekable: seekable, step: PlaybackPreferences.seconds,
                             next: host.hasNext, previous: host.hasPrevious)
        if state != last || dirty { publish(state) }
    }

    private func publish(_ state: Snapshot) {
        if last?.step != state.step {
            center.skipForwardCommand.preferredIntervals = [NSNumber(value: state.step)]
            center.skipBackwardCommand.preferredIntervals = [NSNumber(value: state.step)]
        }
        if last?.seekable != state.seekable {
            center.skipForwardCommand.isEnabled = state.seekable
            center.skipBackwardCommand.isEnabled = state.seekable
            center.changePlaybackPositionCommand.isEnabled = state.seekable
        }
        center.nextTrackCommand.isEnabled = state.next
        center.previousTrackCommand.isEnabled = state.previous
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: state.title,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: state.time,
            MPNowPlayingInfoPropertyPlaybackRate: state.rate
        ]
        if let duration = state.duration { info[MPMediaItemPropertyPlaybackDuration] = duration }
        if let artwork { info[MPMediaItemPropertyArtwork] = artwork }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        last = state
        dirty = false
    }
}
