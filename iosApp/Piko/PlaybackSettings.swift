import SwiftUI

enum PlaybackPreferences {
    static let exit = "player.exitMode"
    static let lock = "player.lockAudio"
    static let fallback = "player.pipAudioFallback"
    static let reveal = "player.revealMedia"
    static let skip = "player.remoteSkip"
    static var mode: ExitMode { ExitMode(rawValue: UserDefaults.standard.string(forKey: exit) ?? "") ?? .pause }
    static var seconds: Int {
        let value = UserDefaults.standard.integer(forKey: skip)
        return [15, 30].contains(value) ? value : 10
    }
}

struct PlaybackOptions: View {
    @AppStorage(PlaybackPreferences.exit) private var mode = ExitMode.pause
    @AppStorage(PlaybackPreferences.lock) private var lockAudio = false
    @AppStorage(PlaybackPreferences.fallback) private var audioFallback = false
    @AppStorage(PlaybackPreferences.reveal) private var reveal = false
    @AppStorage(PlaybackPreferences.skip) private var seconds = 10
    @State private var confirm = false

    var body: some View {
        Section {
            Picker("离开应用时", selection: Binding(get: { mode }, set: { next in
                if next == .pip { confirm = true } else { mode = next }
            })) {
                ForEach(ExitMode.allCases) { Text($0.label).tag($0) }
            }.pickerStyle(.menu)
            Toggle("锁屏后继续播放声音", isOn: $lockAudio)
            Toggle("画中画不可用时继续播放声音", isOn: $audioFallback)
            Toggle("系统媒体面板显示真实标题和封面", isOn: $reveal)
            Picker("系统快进快退", selection: $seconds) {
                ForEach([10, 15, 30], id: \.self) { Text("\($0) 秒").tag($0) }
            }.pickerStyle(.menu)
        } header: {
            Text("后台与画中画")
        } footer: {
            Text("默认隐藏媒体信息。兼容解码暂不支持画中画。选择每次询问后，直接离开且未选择时会暂停。")
        }
        .alert("允许自动画中画？", isPresented: $confirm) {
            Button("允许") { mode = .pip }
            Button("取消", role: .cancel) {}
        } message: { Text("浮窗会在其他应用上方显示真实视频画面，即使已隐藏媒体信息。") }
        .onChange(of: mode) { _ in PlayerScreen.current?.preferencesChanged(resetChoice: true) }
        .onChange(of: reveal) { _ in PlayerScreen.current?.preferencesChanged() }
        .onChange(of: seconds) { _ in PlayerScreen.current?.preferencesChanged() }
        OnlineSubtitleOptions()
    }
}

struct PlaybackSettings: View {
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        NavigationView {
            Form { PlaybackOptions() }
                .navigationTitle("后台与画中画")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("完成") { dismiss() } }
        }.navigationViewStyle(.stack)
    }
}
