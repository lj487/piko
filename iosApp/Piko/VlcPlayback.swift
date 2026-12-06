import MobileVLCKit
import UIKit

/// Owns a VLC input and its UIKit rendering surface. Its caller owns the playback session.
@MainActor
final class VlcPlayback {
    private let player: VLCMediaPlayer

    init(url: URL, surface: UIView, options: [String] = []) {
        player = VLCMediaPlayer(options: options)
        player.drawable = surface
        player.media = VLCMedia(url: url)
    }

    var state: VLCMediaPlayerState { player.state }
    var positionMs: Int32 { max(0, player.time.intValue) }
    var videoSize: CGSize { player.hasVideoOut ? player.videoSize : .zero }

    func play() { player.play() }

    func pause() { player.pause() }

    @discardableResult
    func seek(to positionMs: Int32) -> Bool {
        guard player.isSeekable else { return false }
        player.time = VLCTime(int: max(0, positionMs))
        return true
    }

    func close() {
        player.stop()
        player.drawable = nil
        player.media = nil
    }
}
