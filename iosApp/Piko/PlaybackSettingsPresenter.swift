import SwiftUI
import PikoKit

final class PlaybackSettingsPresenter: NSObject, ObservableObject, IosActivityDelegate {
    static let shared = PlaybackSettingsPresenter()
    @Published var presented = false

    func showPlaybackSettings() {
        DispatchQueue.main.async { self.presented = true }
    }
}
