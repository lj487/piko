import ActivityKit
import Foundation

@available(iOS 16.1, *)
struct PikoActivity: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        let step: Int
        let updated: Date
        let finished: Bool

        var label: String { finished ? "测试已结束" : "测试进度 \(step) / 3" }
    }

    // The extension never receives an account, filename, task log or credential.
    let token: UUID
    var link: URL? { URL(string: "piko-live://probe/\(token.uuidString)") }
}
