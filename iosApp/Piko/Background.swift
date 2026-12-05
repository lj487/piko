import AVFoundation
import BackgroundTasks
import Foundation
import PikoKit
import UIKit
import UserNotifications

/// 后台：离开以后把手上的做完、系统隔一阵叫醒看导入、充电时做海报和认脸、做完了发通知、后台保活。
/// 怎么用由 Kotlin 的 `IosBackgroundBridge` 管，这里只管和系统打交道。
final class Background: NSObject, IosBackgroundDelegate {
    static let shared = Background()
    static let refreshTask = "dev.piko.viewer.refresh"
    static let idleTask = "dev.piko.viewer.idle"

    private var silent: AVAudioPlayer?

    /// 要在应用启动完之前登记，名字要和 Info.plist 的 BGTaskSchedulerPermittedIdentifiers 一样。
    func registerTasks() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.refreshTask, using: .main) { task in
            self.run(task, idle: false)
        }
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.idleTask, using: .main) { task in
            self.run(task, idle: true)
        }
    }

    private func run(_ task: BGTask, idle: Bool) {
        // 先排好下一次
        schedule(refresh: !idle, idle: idle)
        let reply = BackgroundReply { ok in
            task.expirationHandler = nil
            task.setTaskCompleted(success: ok)
        }
        let request = idle ? IosBackgroundBridge.shared.idle(reply: reply) : IosBackgroundBridge.shared.refresh(reply: reply)
        task.expirationHandler = { request.cancel() }
    }

    // MARK: - IosBackgroundDelegate

    func hold() -> Int64 {
        var id = UIBackgroundTaskIdentifier.invalid
        id = UIApplication.shared.beginBackgroundTask(withName: "piko-work") {
            // 系统给的时间到了
            UIApplication.shared.endBackgroundTask(id)
            id = .invalid
        }
        return Int64(id.rawValue)
    }

    func release(id: Int64) {
        let task = UIBackgroundTaskIdentifier(rawValue: Int(id))
        if task != .invalid { UIApplication.shared.endBackgroundTask(task) }
    }

    func schedule(refresh: Bool, idle: Bool) {
        if refresh {
            let request = BGAppRefreshTaskRequest(identifier: Self.refreshTask)
            request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
            do { try BGTaskScheduler.shared.submit(request) } catch { print("Piko background: \(error.localizedDescription)") }
        }
        if idle {
            let request = BGProcessingTaskRequest(identifier: Self.idleTask)
            request.requiresExternalPower = true
            request.requiresNetworkConnectivity = true
            do { try BGTaskScheduler.shared.submit(request) } catch { print("Piko background: \(error.localizedDescription)") }
        }
    }

    func notify(title: String, body: String) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
    }

    func askNotifications(reply: any IosPlayerReply) {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { ok, _ in
            DispatchQueue.main.async { reply.done(ok: ok) }
        }
    }

    /// 不让系统挂起：放一段没有声音的音频，和别的应用的声音混着放，不打断音乐。
    func keepAlive(on: Bool) {
        let session = AVAudioSession.sharedInstance()
        if on {
            guard silent == nil else { return }
            do {
                try session.setCategory(.playback, options: [.mixWithOthers])
                try session.setActive(true)
                let player = try AVAudioPlayer(data: Self.silence())
                player.numberOfLoops = -1
                player.play()
                silent = player
            } catch {
                print("Piko background: \(error.localizedDescription)")
            }
        } else {
            guard let player = silent else { return }
            player.stop()
            silent = nil
            // 交还给播放器那一套：不混音，锁屏上能控制
            try? session.setCategory(.playback, options: [])
        }
    }

    /// 一秒没有声音的 WAV（8 kHz、16 位、单声道）。
    private static func silence() -> Data {
        let rate = 8000
        var data = Data()
        func text(_ value: String) { data.append(contentsOf: Array(value.utf8)) }
        func four(_ value: Int) { data.append(contentsOf: withUnsafeBytes(of: UInt32(value).littleEndian) { Array($0) }) }
        func two(_ value: Int) { data.append(contentsOf: withUnsafeBytes(of: UInt16(value).littleEndian) { Array($0) }) }
        text("RIFF"); four(36 + rate * 2); text("WAVE")
        text("fmt "); four(16); two(1); two(1); four(rate); four(rate * 2); two(2); two(16)
        text("data"); four(rate * 2)
        data.append(Data(count: rate * 2))
        return data
    }
}

/// 后台的活做完了回一句，只回一次。
private final class BackgroundReply: NSObject, IosPlayerReply {
    private var answer: ((Bool) -> Void)?

    init(_ answer: @escaping (Bool) -> Void) {
        self.answer = answer
    }

    func done(ok: Bool) {
        answer?(ok)
        answer = nil
    }
}
