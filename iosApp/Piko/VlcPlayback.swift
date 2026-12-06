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
    var durationMs: Int32 { max(0, player.media?.length.intValue ?? 0) }
    var videoSize: CGSize { player.hasVideoOut ? player.videoSize : .zero }
    var isPlaying: Bool { player.isPlaying }
    var isSeekable: Bool { player.isSeekable }
    var rate: Float {
        get { player.rate }
        set { player.rate = newValue }
    }
    var volume: Float {
        get {
            let audio: VLCAudio? = player.audio
            return min(1, max(0, Float(audio?.volume ?? 100) / 100))
        }
        set {
            let audio: VLCAudio? = player.audio
            audio?.volume = Int32((min(1, max(0, newValue)) * 100).rounded())
        }
    }

    func play() { player.play() }

    func pause() { player.pause() }

    @discardableResult
    func seek(to positionMs: Int32) -> Bool {
        guard isSeekable else { return false }
        player.time = VLCTime(int: max(0, positionMs))
        return true
    }

    func close() {
        guard player.media != nil else { return }
        player.stop()
        player.drawable = nil
        player.media = nil
    }
}
