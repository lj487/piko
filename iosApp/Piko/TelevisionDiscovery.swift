import Darwin
import SwiftUI
import Network
import UIKit
import dnssd

final class TelevisionDiscovery: UITableViewController, NetServiceDelegate {
    private static let serviceType = "_piko-cast._tcp"
    private static let emptyMessage = "暂未发现电脑。请打开 Windows 版 Piko，并连接同一局域网。"

    private var browser: NWBrowser?
    var media: (() -> (id: String, position: Int)?)?
    var started: ((UIViewController) -> Void)?
    private var devices: [NWEndpoint] = []
    private var resolver: NetService?
    private var operation: Task<Void, Never>?
    private var busy = false
    private var status = "正在搜索 Piko 电脑…"

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "投屏到 Piko 电脑"
        tableView.register(UITableViewCell.self, forCellReuseIdentifier: "device")
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .done, target: self, action: #selector(close)
        )
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .refresh, target: self, action: #selector(search)
        )
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        search()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        stop()
    }

    @objc private func close() {
        stop()
        dismiss(animated: true)
    }

    @objc private func search() {
        stop()
        setBusy(false)
        showStatus("正在搜索 Piko 电脑…")
        let next = NWBrowser(for: .bonjour(type: Self.serviceType, domain: "local."), using: .tcp)
        browser = next
        next.stateUpdateHandler = { [weak self, weak next] state in
            guard let self, let next, self.browser === next else { return }
            switch state {
            case .ready:
                self.status = Self.emptyMessage
                self.tableView.reloadData()
            case .waiting(let error), .failed(let error):
                if case .dns(let code) = error, Int(code) == kDNSServiceErr_PolicyDenied {
                    self.showStatus("请在 iPhone 设置中允许 Piko 访问本地网络，然后重新搜索。")
                } else {
                    self.showStatus("暂时无法搜索。请检查局域网连接后重试。")
                }
            default:
                break
            }
        }
        next.browseResultsChangedHandler = { [weak self, weak next] results, _ in
            guard let self, let next, self.browser === next else { return }
            self.devices = results.map(\.endpoint).filter {
                if case .service = $0 { return true }
                return false
            }.sorted { self.name($0).localizedStandardCompare(self.name($1)) == .orderedAscending }
            self.tableView.reloadData()
        }
        next.start(queue: .main)
    }

    private func name(_ endpoint: NWEndpoint) -> String {
        if case .service(let name, _, _, _) = endpoint { return name }
        return ""
    }

    private func stop() {
        browser?.cancel()
        browser = nil
        resolver?.delegate = nil
        resolver?.stop()
        resolver = nil
        operation?.cancel()
        operation = nil
    }

    private func setBusy(_ value: Bool, _ message: String? = nil) {
        busy = value
        navigationItem.prompt = message
        navigationItem.rightBarButtonItem?.isEnabled = !value
        tableView.allowsSelection = !value
    }

    private func showStatus(_ text: String) {
        status = text
        devices = []
        tableView.reloadData()
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        max(1, devices.count)
    }

    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        devices.isEmpty ? nil : "请选择可信局域网中的电脑。配对码显示在电脑上，投屏连接未加密。"
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "device", for: indexPath)
        var content = cell.defaultContentConfiguration()
        content.text = devices.isEmpty ? status : name(devices[indexPath.row])
        content.textProperties.numberOfLines = 0
        cell.contentConfiguration = content
        cell.accessoryType = devices.isEmpty ? .none : .disclosureIndicator
        cell.selectionStyle = devices.isEmpty ? .none : .default
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        guard !busy, devices.indices.contains(indexPath.row),
              case .service(let name, let type, let domain, _) = devices[indexPath.row] else { return }
        stop()
        setBusy(true, "正在连接 \(name)…")
        let service = NetService(domain: domain, type: type.hasSuffix(".") ? type : type + ".", name: name)
        resolver = service
        service.delegate = self
        service.resolve(withTimeout: 6)
    }

    #if DEBUG && targetEnvironment(simulator)
    func checkDeviceSelection() {
        loadViewIfNeeded()
        devices = [.service(name: "Piko Test", type: Self.serviceType, domain: "local.", interface: nil)]
        tableView.reloadData()
        tableView(tableView, didSelectRowAt: IndexPath(row: 0, section: 0))
        guard let service = resolver else { preconditionFailure("Selection did not start resolution") }
        precondition(busy && !tableView.allowsSelection && navigationItem.prompt?.contains("Piko Test") == true)
        precondition(service.type == "_piko-cast._tcp.")
        netService(service, didNotResolve: [:])
        service.stop()
        precondition(!busy && resolver == nil && tableView.allowsSelection)
        precondition(navigationItem.prompt?.contains("无法解析") == true)
    }
    #endif

    func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
        guard resolver === sender else { return }
        resolver = nil
        sender.delegate = nil
        setBusy(false, "无法解析电脑地址，请刷新后重试")
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        guard resolver === sender else { return }
        resolver = nil
        sender.delegate = nil
        let txt = sender.txtRecordData().map { NetService.dictionary(fromTXTRecord: $0) }
        let deviceID = txt?["id"].flatMap { String(data: $0, encoding: .utf8) }
        let addresses = (sender.addresses ?? []).compactMap { data -> URL? in
            var address = sockaddr_in()
            guard data.count >= MemoryLayout<sockaddr_in>.size, (1...65535).contains(sender.port) else { return nil }
            _ = withUnsafeMutableBytes(of: &address) { data.copyBytes(to: $0) }
            guard address.sin_family == AF_INET else { return nil }
            var text = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &address.sin_addr, &text, socklen_t(INET_ADDRSTRLEN)) != nil else { return nil }
            let ip = String(cString: text)
            guard DLNARenderer.isLocalIPv4(ip) else { return nil }
            return URL(string: "http://\(ip):\(sender.port)/v1/")
        }
        guard !addresses.isEmpty else { setBusy(false, "未找到可用的局域网 IPv4 地址"); return }
        operation = Task { [weak self] in
            guard let self else { return }
            do {
                var receiver: URL?
                for address in addresses {
                    try Task.checkCancellation()
                    guard let info = try? await request(address, "info"),
                          info["protocolVersion"] as? Int == 1, info["pairing"] as? String == "one-time-code" else { continue }
                    guard let reportedID = info["deviceId"] as? String, UUID(uuidString: reportedID) != nil,
                          deviceID == nil || deviceID == reportedID else { continue }
                    guard info["signedIn"] as? Bool == true else { throw Failure("请先在电脑端登录 PikPak") }
                    receiver = address
                    break
                }
                guard let receiver else { throw Failure("无法连接，请检查电脑防火墙和接收端版本") }
                setBusy(true, "正在请求配对码…")
                _ = try await request(receiver, "pairing/request", body: [:])
                showCodePrompt(receiver)
            } catch { report(error) }
        }
    }

    private func showCodePrompt(_ receiver: URL, retry: Bool = false) {
        guard !Task.isCancelled else { return }
        setBusy(true, "等待配对")
        let prompt = UIAlertController(title: retry ? "配对码有误，请重新输入" : "输入电脑上的六位配对码",
                                       message: "在 Windows 版 Piko 中按 Ctrl+Shift+C 可查看配对码。", preferredStyle: .alert)
        prompt.addTextField { field in
            field.keyboardType = .numberPad
            field.placeholder = "六位数字"
            field.isSecureTextEntry = true
        }
        prompt.addAction(UIAlertAction(title: "取消", style: .cancel) { [weak self] _ in self?.setBusy(false) })
        prompt.addAction(UIAlertAction(title: "投屏", style: .default) { [weak self, weak prompt] _ in
            guard let self else { return }
            let code = prompt?.textFields?.first?.text ?? ""
            guard code.utf8.count == 6, code.utf8.allSatisfy({ (48...57).contains($0) }) else {
                self.setBusy(false, "请输入六位数字，请重新选择设备")
                return
            }
            self.play(receiver, code: code)
        })
        present(prompt, animated: true)
    }

    private func play(_ receiver: URL, code: String) {
        setBusy(true, "正在配对…")
        operation = Task { [weak self] in
            guard let self else { return }
            do {
                let pair = try await request(receiver, "pair", body: ["code": code])
                guard let token = pair["token"] as? String, token.utf8.count == 43,
                      token.range(of: "^[A-Za-z0-9_-]+$", options: .regularExpression) != nil else {
                    throw Failure("电脑端配对响应无效")
                }
                guard let movie = media?() else { throw Failure("当前影片或账号已变化，请重新投屏") }
                setBusy(true, "电脑正在打开影片…")
                var state = try await request(receiver, "play", body: ["fileId": movie.id, "positionMillis": movie.position], token: token)
                guard let id = state["playbackId"] as? String else { throw Failure("未收到播放确认") }
                let deadline = ProcessInfo.processInfo.systemUptime + 35
                while true {
                    guard state["playbackId"] as? String == id, state["fileId"] as? String == movie.id else {
                        throw Failure("电脑端已切换或关闭影片")
                    }
                    switch state["state"] as? String {
                    case "playing", "paused":
                        guard let current = media?(), current.id == movie.id else { throw Failure("手机已切换影片") }
                        let panel = WindowsControls(initial: state) { [self] action, position in
                            guard self.media?()?.id == movie.id else { throw Failure("手机已切换影片") }
                            var body: [String: Any] = ["playbackId": id]
                            if let position { body["positionMillis"] = position }
                            let result = try await self.request(receiver, action, body: action == "status" ? nil : body, token: token)
                            guard result["playbackId"] as? String == id, result["fileId"] as? String == movie.id else {
                                throw Failure("电脑端已切换或关闭影片")
                            }
                            return result
                        }
                        let controller = UIHostingController(rootView: panel)
                        let confirmed = started
                        started = nil
                        dismiss(animated: true) { confirmed?(controller) }
                        return
                    case "preparing":
                        guard ProcessInfo.processInfo.systemUptime < deadline else { throw Failure("电脑仍在加载，请查看电脑端") }
                    default: throw Failure("电脑播放失败，请检查电脑端的影片访问权限和播放器")
                    }
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                    state = try await request(receiver, "status", token: token)
                }
            } catch let failure as Failure where failure.code == "invalid_code" {
                showCodePrompt(receiver, retry: true)
            } catch { report(error) }
        }
    }

    private struct Failure: Error {
        let message: String
        let code: String
        init(_ message: String, code: String = "") { self.message = message; self.code = code }
    }

    private func report(_ error: Error) {
        guard !Task.isCancelled else { return }
        setBusy(false, (error as? Failure)?.message ?? "连接中断或超时，请检查电脑和局域网")
    }

    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForResource = 25
        return URLSession(configuration: config, delegate: NoRedirects(), delegateQueue: nil)
    }()

    private func request(_ receiver: URL, _ path: String, body: [String: Any]? = nil, token: String? = nil) async throws -> [String: Any] {
        try Task.checkCancellation()
        var request = URLRequest(url: receiver.appendingPathComponent(path))
        request.timeoutInterval = ["info", "status"].contains(path) ? 4 : 24
        if let body {
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
        }
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        let (bytes, response) = try await Self.session.bytes(for: request)
        var data = Data()
        for try await byte in bytes {
            guard data.count < 8192 else { throw Failure("电脑端响应过大") }
            data.append(byte)
        }
        try Task.checkCancellation()
        guard let http = response as? HTTPURLResponse,
              let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw Failure("电脑端响应无效") }
        guard (200...299).contains(http.statusCode) else {
            let code = json["error"] as? String ?? ""
            switch code {
            case "login_required", "account_changed": throw Failure("请在电脑端重新登录后再配对")
            case "invalid_code": throw Failure("配对码有误", code: code)
            case "pairing_locked", "pairing_rate_limited": throw Failure("配对过于频繁，请稍后重试")
            case "pairing_expired", "pairing_required", "session_expired", "unauthorized": throw Failure("配对已失效，请重新选择电脑")
            case "file_unavailable", "unsupported_media": throw Failure("电脑无法访问或播放这部影片")
            default: throw Failure("电脑端请求失败（HTTP \(http.statusCode)）")
            }
        }
        return json
    }
}

private struct WindowsControls: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    let request: (String, Int?) async throws -> [String: Any]
    @State private var data: [String: Any]
    @State private var confirmed = Date()
    @State private var stale = false
    @State private var busy = false
    @State private var epoch = 0

    init(initial: [String: Any], request: @escaping (String, Int?) async throws -> [String: Any]) {
        _data = State(initialValue: initial)
        self.request = request
    }

    var body: some View {
        NavigationView {
            Form {
                let phase = data["state"] as? String ?? ""
                let time = data["positionMillis"] as? Int ?? 0
                let duration = data["durationMillis"] as? Int ?? 0
                Section("Piko 电脑") {
                    if stale {
                        Text("状态已过期，正在重新连接")
                    } else {
                        Text(["paused": "已暂停", "playing": "播放中", "ended": "已结束", "error": "播放失败"][phase] ?? "正在加载")
                        Text("\(DLNARenderer.clock(time / 1000)) / \(DLNARenderer.clock(duration / 1000))").monospacedDigit()
                    }
                    Text("上次确认 \(confirmed.formatted(date: .omitted, time: .standard))").foregroundColor(.secondary)
                }
                Section {
                    Button(phase == "playing" ? "暂停" : "继续") { send(phase == "playing" ? "pause" : "resume") }
                    Button("快退 10 秒") { send("seek", max(0, time - 10000)) }
                    Button("快进 10 秒") { send("seek", min(duration, time + 10000)) }.disabled(duration <= 0)
                }.disabled(stale || busy || !["playing", "paused"].contains(phase))
                Text("关闭面板后电脑可继续播放。从播放器的更多菜单可返回控制页。")
            }
            .navigationTitle("电脑投屏")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() } }
        }
        .navigationViewStyle(.stack)
        .onDisappear { stale = true; epoch += 1; busy = false }
        .task(id: scene) {
            guard scene == .active else { stale = true; return }
            while !Task.isCancelled {
                if !busy { await refresh("status", nil) }
                try? await Task.sleep(nanoseconds: 2_000_000_000)
            }
        }
    }

    private func send(_ action: String, _ time: Int? = nil) {
        Task { @MainActor in await refresh(action, time) }
    }

    @MainActor private func refresh(_ action: String, _ time: Int?) async {
        epoch += 1
        let ticket = epoch
        busy = action != "status"
        defer { if epoch == ticket { busy = false } }
        do {
            let result = try await request(action, time)
            guard epoch == ticket, !Task.isCancelled else { return }
            data = result
            confirmed = Date()
            stale = false
        } catch {
            if epoch == ticket { stale = true }
        }
    }
}
