import Network
import UIKit
import dnssd

final class TelevisionDiscovery: UITableViewController {
    private static let serviceType = "_piko-cast._tcp"
    private static let emptyMessage = "暂未发现 Piko 电视。请确认电视接收端已打开，并和手机连在同一局域网。"

    private var browser: NWBrowser?
    private var names: [String] = []
    private var status = "正在搜索 Piko 电视…"

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Piko 电视"
        tableView.allowsSelection = false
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
        dismiss(animated: true)
    }

    @objc private func search() {
        stop()
        showStatus("正在搜索 Piko 电视…")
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
            let names = results.compactMap { result -> String? in
                guard case .service(let name, _, _, _) = result.endpoint else { return nil }
                return name
            }
            self.names = Set(names).sorted { $0.localizedStandardCompare($1) == .orderedAscending }
            self.tableView.reloadData()
        }
        next.start(queue: .main)
    }

    private func stop() {
        let previous = browser
        browser = nil
        previous?.cancel()
    }

    private func showStatus(_ text: String) {
        status = text
        names = []
        tableView.reloadData()
    }

    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        max(1, names.count)
    }

    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
        names.isEmpty ? nil : "已发现设备。配对和播放需要电视接收端支持。"
    }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "device", for: indexPath)
        var content = cell.defaultContentConfiguration()
        content.text = names.isEmpty ? status : names[indexPath.row]
        content.textProperties.numberOfLines = 0
        cell.contentConfiguration = content
        return cell
    }
}
