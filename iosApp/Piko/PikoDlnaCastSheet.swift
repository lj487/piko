import SwiftUI
import UIKit
import PikoKit

final class PikoDlnaCastPresenter: NSObject, IosDlnaCastDelegate {
    static let shared = PikoDlnaCastPresenter()

    func present(url: String, title: String, startSeconds: Int32, result: any IosDlnaCastResult) {
        guard let media = URL(string: url), media.scheme?.lowercased() == "https",
              let host = media.host, !host.isEmpty, host.contains("."),
              host != "localhost", IPv4AddressGuard.isHostname(host),
              media.user == nil, media.password == nil,
              let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene })
                .first(where: { $0.activationState == .foregroundActive }),
              var top = scene.windows.first(where: { $0.isKeyWindow })?.rootViewController else {
            result.failed()
            return
        }
        while let next = top.presentedViewController { top = next }
        let sheet = UIHostingController(rootView: PikoDlnaCastSheet(
            media: media, title: title, startSeconds: Int(startSeconds), result: result))
        sheet.modalPresentationStyle = .formSheet
        top.present(sheet, animated: true)
    }
}

// Only HTTPS hostname CDN URLs are supported. Never hand a local proxy or IP literal to a renderer.
private enum IPv4AddressGuard {
    static func isHostname(_ host: String) -> Bool {
        let lower = host.lowercased()
        return lower.range(of: #"^[a-z0-9.-]+$"#, options: .regularExpression) != nil
            && lower.last?.isLetter == true && !lower.hasSuffix(".local")
            && !lower.hasSuffix(".localhost") && !lower.hasSuffix(".internal")
    }
}

private struct PikoDlnaCastSheet: View {
    let media: URL
    let title: String
    let startSeconds: Int
    let result: any IosDlnaCastResult

    @Environment(\.dismiss) private var dismiss
    @State private var devices: [DLNARenderer] = []
    @State private var address = ""
    @State private var selected: DLNARenderer?
    @State private var casting: DLNARenderer?
    @State private var busy = false
    @State private var message = ""
    @State private var confirm = false

    var body: some View {
        NavigationView {
            Form {
                Section {
                    Text("Only choose a trusted device. The selected device receives a temporary media URL and may retain it.")
                        .font(.footnote)
                    TextField("Device IPv4 or description URL", text: $address)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("Find devices") {
                        let input = address.trimmingCharacters(in: .whitespacesAndNewlines)
                        run { devices = try await DLNARenderer.discover(input.isEmpty ? nil : input) }
                    }.disabled(busy || casting != nil)
                }
                Section("Devices") {
                    ForEach(devices) { device in
                        Button(device.name) {
                            selected = device
                            confirm = true
                        }.disabled(busy || casting != nil)
                    }
                }
                if let device = casting {
                    Section("Remote playback") {
                        Button("Play") { run { try await device.play() } }.disabled(busy)
                        Button("Pause") { run { _ = try await device.call("Pause") } }.disabled(busy)
                        Button("Position") { run {
                            let values = try await device.call("GetPositionInfo")
                            message = values["RelTime"] ?? "Unavailable"
                        }}.disabled(busy)
                        Button("Stop") { run {
                            _ = try await device.call("Stop")
                            casting = nil
                        }}.disabled(busy)
                    }
                }
                if busy { ProgressView() }
                if !message.isEmpty { Text(message).font(.footnote) }
            }
            .navigationTitle("DLNA")
            .toolbar { ToolbarItem(placement: .cancellationAction) {
                Button("Close") { dismiss() }.disabled(busy)
            }}
            .confirmationDialog("Send this video to the selected device?", isPresented: $confirm, titleVisibility: .visible) {
                Button("Start casting") {
                    guard let device = selected else { return }
                    run {
                        try await device.open(url: media, mime: "video/mp4", title: title)
                        casting = device
                        if startSeconds > 0 { try? await device.seek(startSeconds) }
                        result.started()
                    }
                }
                Button("Cancel", role: .cancel) { selected = nil }
            }
            .interactiveDismissDisabled(busy)
        }.navigationViewStyle(.stack)
    }

    private func run(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        message = ""
        Task { @MainActor in
            defer { busy = false }
            do { try await action() }
            catch { message = "Device request failed. Check local network permission and format compatibility." }
        }
    }
}
