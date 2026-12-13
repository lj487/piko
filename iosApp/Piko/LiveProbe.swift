import ActivityKit
import CryptoKit
import PikoKit
import SwiftUI
import UIKit

/// 本地验签测试。所有请求都来自前台按钮，不调度或控制真实任务。
final class LiveProbe: NSObject, ObservableObject, IosActivityDelegate {
    static let shared = LiveProbe()
    private let defaults = UserDefaults.standard
    private let ownerKey = "live.probe.owner"
    private let tokenKey = "live.probe.token"
    private let enabledKey = "live.probe.enabled"
    private var owner = ""
    private var pending: UUID?
    @Published var presented = false
    @Published private(set) var status = ""
    @Published private(set) var canStart = false
    @Published private(set) var step = 0
    @Published private(set) var busy = false
    @Published private(set) var enabled = UserDefaults.standard.bool(forKey: "live.probe.enabled")

    private var installed: Bool {
        guard let plugins = Bundle.main.builtInPlugInsURL,
              let identifier = Bundle.main.bundleIdentifier,
              let bundle = Bundle(url: plugins.appendingPathComponent("PikoLive.appex")),
              let child = bundle.bundleIdentifier, child.hasPrefix(identifier + "."),
              let executable = bundle.executableURL else { return false }
        return FileManager.default.fileExists(atPath: executable.path)
    }

    func accountChanged(account: String) {
        let next = account.isEmpty ? "" : SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        guard owner != next else { return }
        if !owner.isEmpty { PlayerScreen.current?.invalidateAccount() }
        owner = next
        presented = false
        if defaults.string(forKey: ownerKey) != next {
            clear()
        }
        refresh()
        resumeLink()
    }

    func showSettings() {
        refresh()
        presented = true
    }

    func open(_ url: URL) {
        guard url.host == "probe", let id = UUID(uuidString: url.lastPathComponent),
              url.absoluteString == "piko-live://probe/\(id.uuidString)" else { return }
        pending = id
        resumeLink()
    }

    func resumeLink() {
        guard let id = pending, !owner.isEmpty, PrivacyLock.shared.permitsLiveDetails else { return }
        pending = nil
        refresh()
        if defaults.string(forKey: ownerKey) != owner || defaults.string(forKey: tokenKey) != id.uuidString {
            step = 0
            canStart = false
            status = "该测试记录已失效或账号已切换。"
        } else if step == 0 {
            status = "本轮测试已结束或已被移除。"
        }
        presented = true
    }

    func setEnabled(_ value: Bool) {
        enabled = value
        defaults.set(value, forKey: enabledKey)
        if !value { clear() }
        refresh()
    }

    private func clear() {
        defaults.removeObject(forKey: ownerKey)
        defaults.removeObject(forKey: tokenKey)
        step = 0
        guard #available(iOS 16.1, *) else { return }
        for activity in Activity<PikoActivity>.activities {
            Task { await activity.end(using: nil, dismissalPolicy: .immediate) }
        }
    }

    @available(iOS 16.1, *)
    private var current: Activity<PikoActivity>? {
        guard !owner.isEmpty, defaults.string(forKey: ownerKey) == owner else { return nil }
        return Activity<PikoActivity>.activities.first {
            $0.attributes.token.uuidString == defaults.string(forKey: tokenKey)
                && $0.activityState != .dismissed && $0.activityState != .ended
        }
    }

    func refresh() {
        canStart = false
        step = 0
        guard #available(iOS 16.1, *) else { status = "实时活动需要 iOS 16.1 或更高版本。"; return }
        guard installed else { status = "未找到匹配的扩展，请在重签时保留应用扩展。"; return }
        guard enabled else { status = "开启后可手动测试扩展。"; return }
        guard ActivityAuthorizationInfo().areActivitiesEnabled else {
            status = "系统未允许实时活动，请检查 iPhone 设置中的实时活动权限。"
            return
        }
        guard !owner.isEmpty else { status = "请先登录 Piko。"; return }
        if let activity = current {
            step = activity.contentState.step
            status = "测试进度 \(step) / 3，最近更新于 \(activity.contentState.updated.formatted(date: .omitted, time: .standard))"
        } else {
            canStart = true
            status = "可启动测试。请在锁屏或灵动岛确认卡片是否出现。"
        }
    }

    func start() {
        guard #available(iOS 16.1, *), enabled, installed, !owner.isEmpty,
              !busy, current == nil, UIApplication.shared.applicationState == .active,
              ActivityAuthorizationInfo().areActivitiesEnabled else { refresh(); return }
        let attributes = PikoActivity(token: UUID())
        let state = PikoActivity.ContentState(step: 1, updated: Date(), finished: false)
        do {
            if #available(iOS 16.2, *) {
                _ = try Activity.request(attributes: attributes,
                    content: ActivityContent(state: state, staleDate: Date().addingTimeInterval(90)), pushType: nil)
            } else {
                _ = try Activity.request(attributes: attributes, contentState: state, pushType: nil)
            }
            defaults.set(owner, forKey: ownerKey)
            defaults.set(attributes.token.uuidString, forKey: tokenKey)
            refresh()
        } catch {
            status = "创建失败，请检查实时活动权限、扩展签名和描述文件。"
        }
    }

    func advance(end: Bool) {
        guard #available(iOS 16.1, *), !busy, enabled, let activity = current else { refresh(); return }
        busy = true
        let state = PikoActivity.ContentState(step: end ? step : min(3, step + 1), updated: Date(), finished: end)
        Task { @MainActor in
            if end {
                await activity.end(using: state, dismissalPolicy: .after(Date().addingTimeInterval(30)))
            } else if #available(iOS 16.2, *) {
                await activity.update(ActivityContent(state: state, staleDate: Date().addingTimeInterval(90)))
            } else {
                await activity.update(using: state)
            }
            busy = false
            refresh()
            if end && defaults.string(forKey: tokenKey) == activity.attributes.token.uuidString {
                status = "本轮测试已结束。"
            }
        }
    }
}

struct ProbeSettings: View {
    @ObservedObject var probe: LiveProbe
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase

    var body: some View {
        NavigationView {
            Form {
                PlaybackOptions()
                Section {
                    Toggle("启用本地测试活动", isOn: Binding(get: { probe.enabled }, set: probe.setEnabled))
                    Text(probe.status)
                } footer: {
                    Text("仅用于验证自签扩展，不会启动片库或传输任务。")
                }
                if #available(iOS 16.1, *), probe.enabled {
                    Section("自签测试详情") {
                        if probe.canStart {
                            Button("启动测试活动") { probe.start() }
                        } else if probe.step > 0 {
                            ProgressView(value: Double(probe.step), total: 3)
                            Button("更新测试进度") { probe.advance(end: false) }.disabled(probe.step >= 3)
                            Button("结束测试活动") { probe.advance(end: true) }
                        }
                        Button("重新检查") { probe.refresh() }
                    }
                    .disabled(probe.busy)
                }
            }
            .navigationTitle("灵动岛与实时活动")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() } }
        }
        .navigationViewStyle(.stack)
        .onChange(of: phase) { value in if value == .active { probe.refresh() } }
    }
}
