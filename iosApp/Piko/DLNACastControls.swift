import PikoKit
import SwiftUI

final class DLNACastController: UIHostingController<DLNACastControls> {}

private final class DLNASourcesReply: NSObject, IosDlnaReply {
    let finish: ([IosDlnaSource]) -> Void

    init(_ finish: @escaping ([IosDlnaSource]) -> Void) { self.finish = finish }

    func done(sources: [IosDlnaSource]) { finish(sources) }
}

struct DLNACastControls: View {
    let host: IosPlayerHost
    let startPosition: Int
    let pausePhone: () -> Void
    let close: (String?) -> Void

    @State private var devices: [DLNARenderer] = []
    @State private var address = ""
    @State private var message = ""
    @State private var busy = false
    @State private var receiver: DLNARenderer?
    @State private var index = -1
    @Environment(\.scenePhase) private var scene
    @State private var confirmed: Date?
    @State private var phase = ""
    @State private var elapsed: Int?
    @State private var duration: Int?
    @State private var seekValue: Double?

    var body: some View {
        NavigationView {
            Form {
                if let receiver {
                    Section(receiver.name) {
                        if let confirmed {
                            Text("上次确认 \(confirmed.formatted(date: .omitted, time: .standard))")
                                .foregroundColor(.secondary)
                        }
                        if phase.isEmpty { Text("状态已过期，正在重新连接") }
                        Text(host.queueName(index: Int32(index)))
                        Text("\(elapsed.map(DLNARenderer.clock) ?? "–") / \(duration.map(DLNARenderer.clock) ?? "–")")
                            .monospacedDigit()
                        if let duration, duration > 0 {
                            Slider(value: Binding(get: { seekValue ?? Double(min(elapsed ?? 0, duration)) },
                                                  set: { seekValue = $0 }), in: 0...Double(duration)) { editing in
                                if !editing, let seekValue {
                                    run {
                                        try await receiver.seek(Int(seekValue))
                                    }
                                }
                            }
                            .accessibilityLabel("电视播放进度")
                        }
                        Button(phase == "PLAYING" ? "暂停" : "播放") {
                            run {
                                if phase == "PLAYING" { _ = try await receiver.call("Pause") }
                                else { try await receiver.play() }
                            }
                        }
                        .disabled(phase.isEmpty)
                        Button("下一支") { start(receiver, index: index + 1, position: 0) }
                            .disabled(index < 0 || index + 1 >= Int(host.queueCount))
                        Button("停止投屏", role: .destructive) { run { try await stop(receiver) } }
                    }
                    .disabled(busy)
                } else {
                    Section("可用设备") {
                        ForEach(devices) { device in
                            Button(device.name) { start(device, index: Int(host.queueIndex), position: startPosition) }
                        }
                        Button("重新搜索") { search() }
                    }
                    .disabled(busy)
                    Section("手动连接") {
                        TextField("电视 IP 或设备描述 URL", text: $address)
                            .keyboardType(.URL)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("查找设备") { search(address) }
                            .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .disabled(busy)
                }
                if busy { ProgressView() }
                if !message.isEmpty { Text(message).foregroundColor(.secondary) }
            }
            .navigationTitle("DLNA 投屏")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") {
                        guard let receiver else { close(nil); return }
                        run {
                            do {
                                try await stop(receiver)
                                close(nil)
                            } catch {
                                close("未能停止电视播放，请在电视上停止。")
                            }
                        }
                    }.disabled(busy)
                }
            }
        }
        .navigationViewStyle(.stack)
        .task { search() }
        .onChange(of: scene) { value in
            if value != .active { phase = ""; elapsed = nil; duration = nil }
        }
        .task(id: receiver?.id) {
            guard let receiver else { return }
            while !Task.isCancelled {
                if !busy && scene == .active {
                    do { try await progress(receiver) }
                    catch {
                        if !Task.isCancelled && !busy {
                            phase = ""
                            elapsed = nil
                            duration = nil
                            message = "暂时读不到电视进度。"
                        }
                    }
                }
                try? await Task.sleep(nanoseconds: 1_500_000_000)
            }
        }
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        message = ""
        Task { @MainActor in
            defer { busy = false; seekValue = nil }
            do { try await operation() }
            catch let error as DLNARenderer.Failure { message = error.localizedDescription }
            catch { message = "连接电视失败，请检查设备和局域网。" }
        }
    }

    private func search(_ address: String? = nil) {
        run {
            devices = try await DLNARenderer.discover(address)
            if devices.isEmpty {
                message = "未找到 DLNA 播放设备。请确认电视已开启 DLNA，或手动输入电视 IP。"
            }
        }
    }

    private func start(_ device: DLNARenderer, index: Int, position: Int) {
        run {
            guard index >= 0 else { message = "这段视频没有可投屏的网盘来源。"; return }
            let sources = await withCheckedContinuation { continuation in
                host.dlnaSources(index: Int32(index), reply: DLNASourcesReply { continuation.resume(returning: $0) })
            }
            guard !sources.isEmpty else { message = "这段视频没有可投屏的网盘来源。"; return }
            let title = UserDefaults.standard.bool(forKey: PlaybackPreferences.reveal) ? host.queueName(index: Int32(index)) : "Piko 播放中"
            for source in sources {
                guard let url = URL(string: source.url), url.scheme == "https", url.host != nil else { continue }
                do { try await device.open(url: url, mime: source.mime, title: title) }
                catch { continue }
                pausePhone()
                self.receiver = device
                self.index = index
                self.phase = "PLAYING"
                confirmed = Date()
                elapsed = nil
                duration = nil
                if position > 0 {
                    do { try await device.seek(position) }
                    catch { message = "电视已开始播放，但无法跳到手机的当前位置。" }
                }
                return
            }
            if self.receiver?.id == device.id { self.phase = "" }
            throw DLNARenderer.Failure.playback
        }
    }

    private func progress(_ device: DLNARenderer) async throws {
        let track = index
        let state = try await device.state()
        let info = try await device.call("GetPositionInfo")
        guard !Task.isCancelled, !busy, receiver?.id == device.id, index == track else { return }
        guard scene == .active else { return }
        phase = state
        confirmed = Date()
        elapsed = DLNARenderer.seconds(info["RelTime"])
        duration = DLNARenderer.seconds(info["TrackDuration"])
        if message == "暂时读不到电视进度。" { message = "" }
    }

    private func stop(_ device: DLNARenderer) async throws {
        _ = try await device.call("Stop")
        receiver = nil
        elapsed = nil
        duration = nil
    }
}
