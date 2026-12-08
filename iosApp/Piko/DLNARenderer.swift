import Darwin
import Foundation
import Network

struct DLNARenderer: Identifiable, Sendable {
    let name: String
    let control: URL
    let service: String
    var id: URL { control }

    enum Failure: LocalizedError {
        case address, discovery, description, response, action(String, Int?), playback

        var errorDescription: String? {
            switch self {
            case .address: return "请输入电视的局域网 IPv4 地址，或完整的设备描述地址。"
            case .discovery: return "无法搜索设备。请检查本地网络权限，或手动输入电视 IP。"
            case .description: return "电视未返回可用的 DLNA 播放服务。"
            case .response: return "电视未返回有效的播放状态。"
            case let .action(name, code): return "电视拒绝了 \(name) 操作" + (code.map { "（\($0)）" } ?? "") + "。"
            case .playback: return "电视未能播放原画或可用的网盘转码。"
            }
        }
    }

    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 4
        config.timeoutIntervalForResource = 6
        config.httpShouldSetCookies = false
        return URLSession(configuration: config, delegate: NoRedirects(), delegateQueue: nil)
    }()

    static func discover(_ address: String? = nil) async throws -> [Self] {
        let input = address?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let input, input.contains("://") {
            guard let url = URL(string: input), let host = url.host, isLocalIPv4(host) else { throw Failure.address }
            return [try await load(url)]
        }
        if let input, !isLocalIPv4(input) { throw Failure.address }
        let descriptions = try await Task.detached(priority: .userInitiated) { try searchLocations(input) }.value
        return await withTaskGroup(of: Self?.self) { group in
            for url in descriptions {
                group.addTask { try? await load(url) }
            }
            var found: [URL: Self] = [:]
            for await device in group {
                if let device { found[device.id] = device }
            }
            return found.values.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
        }
    }

    private static func isLocalIPv4(_ host: String) -> Bool {
        guard let octets = IPv4Address(host)?.rawValue else { return false }
        return octets[0] == 10 || (octets[0] == 172 && (16...31).contains(octets[1]))
            || (octets[0] == 192 && octets[1] == 168) || (octets[0] == 169 && octets[1] == 254)
    }

    private static func endpoint(_ url: URL, host: String) -> Bool {
        (url.scheme == "http" || url.scheme == "https") && url.host == host
            && isLocalIPv4(host) && url.user == nil && url.password == nil
    }

    private static func load(_ url: URL) async throws -> Self {
        guard let host = url.host, endpoint(url, host: host) else { throw Failure.address }
        let (data, response) = try await session.data(from: url)
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode),
              let xml = DLNAXML(data), let av = xml.services.first(where: {
                  $0["serviceType"]?.hasPrefix("urn:schemas-upnp-org:service:AVTransport:") == true
              }), let service = av["serviceType"],
              Int(service.split(separator: ":").last ?? "") != nil,
              let path = av["controlURL"] else { throw Failure.description }
        let base = xml.fields["URLBase"].flatMap { URL(string: $0) }.flatMap { endpoint($0, host: host) ? $0 : nil } ?? url
        guard let control = URL(string: path, relativeTo: base)?.absoluteURL,
              endpoint(control, host: host) else { throw Failure.description }
        return Self(name: xml.fields["friendlyName"] ?? host, control: control, service: service)
    }

    private static func searchLocations(_ host: String?) throws -> Set<URL> {
        let address = host ?? "239.255.255.250"
        let socketFD = socket(AF_INET, SOCK_DGRAM, Int32(IPPROTO_UDP))
        guard socketFD >= 0 else { throw Failure.discovery }
        defer { close(socketFD) }
        var destination = sockaddr_in()
        destination.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        destination.sin_family = sa_family_t(AF_INET)
        destination.sin_port = UInt16(1900).bigEndian
        guard inet_pton(AF_INET, address, &destination.sin_addr) == 1 else { throw Failure.address }
        let request = Data(("M-SEARCH * HTTP/1.1\r\nHOST: \(address):1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").utf8)
        let sent = withUnsafePointer(to: &destination) { target in
            target.withMemoryRebound(to: sockaddr.self, capacity: 1) { target in
                request.withUnsafeBytes { sendto(socketFD, $0.baseAddress, $0.count, 0, target, socklen_t(MemoryLayout<sockaddr_in>.size)) }
            }
        }
        guard sent == request.count else { throw Failure.discovery }
        var results = Set<URL>()
        var buffer = [UInt8](repeating: 0, count: 8192)
        let end = ProcessInfo.processInfo.systemUptime + 3
        var ready = pollfd(fd: socketFD, events: Int16(POLLIN), revents: 0)
        while results.count < 24 {
            let remaining = end - ProcessInfo.processInfo.systemUptime
            guard remaining > 0, poll(&ready, 1, Int32(remaining * 1000)) > 0, ready.revents & Int16(POLLIN) != 0 else { break }
            var sender = sockaddr_in()
            var length = socklen_t(MemoryLayout<sockaddr_in>.size)
            let count = withUnsafeMutablePointer(to: &sender) { peer in
                peer.withMemoryRebound(to: sockaddr.self, capacity: 1) { peer in
                    buffer.withUnsafeMutableBytes { recvfrom(socketFD, $0.baseAddress, $0.count, 0, peer, &length) }
                }
            }
            guard count > 0 else { continue }
            var ip = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &sender.sin_addr, &ip, socklen_t(INET_ADDRSTRLEN)) != nil else { continue }
            let senderHost = String(cString: ip)
            if let host, senderHost != host { continue }
            let reply = String(decoding: buffer.prefix(count), as: UTF8.self)
            for line in reply.components(separatedBy: "\r\n") {
                let pair = line.split(separator: ":", maxSplits: 1)
                if pair.count == 2, pair[0].lowercased() == "location",
                   let url = URL(string: pair[1].trimmingCharacters(in: .whitespaces)), endpoint(url, host: senderHost) {
                    results.insert(url)
                }
            }
        }
        return results
    }

    func call(_ action: String, _ args: [(String, String)] = []) async throws -> [String: String] {
        guard ["SetAVTransportURI", "Play", "Pause", "Stop", "Seek", "GetTransportInfo", "GetPositionInfo"].contains(action) else { throw Failure.response }
        let fields = ([("InstanceID", "0")] + args).map { "<\($0.0)>\(Self.escape($0.1))</\($0.0)>" }.joined()
        let body = """
        <?xml version="1.0" encoding="utf-8"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:\(action) xmlns:u="\(service)">\(fields)</u:\(action)></s:Body></s:Envelope>
        """
        var request = URLRequest(url: control)
        request.httpMethod = "POST"
        request.setValue("text/xml; charset=\"utf-8\"", forHTTPHeaderField: "Content-Type")
        request.setValue("\"\(service)#\(action)\"", forHTTPHeaderField: "SOAPAction")
        request.httpBody = Data(body.utf8)
        let (data, response) = try await Self.session.data(for: request)
        let values = DLNAXML(data)?.fields
        guard let http = response as? HTTPURLResponse,
              (200..<300).contains(http.statusCode), values?["errorCode"] == nil
        else { throw Failure.action(action, values?["errorCode"].flatMap(Int.init)) }
        return values ?? [:]
    }

    func open(url: URL, mime: String, title: String) async throws {
        let escapedURL = Self.escape(url.absoluteString)
        let protocolInfo = "http-get:*:\(mime):*"
        let metadata = """
        <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>\(Self.escape(title))</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo="\(protocolInfo)">\(escapedURL)</res></item></DIDL-Lite>
        """
        _ = try await call("SetAVTransportURI", [("CurrentURI", url.absoluteString), ("CurrentURIMetaData", metadata)])
        do {
            try await play()
            for _ in 0..<5 {
                let phase = try await state()
                if phase == "PLAYING" { return }
                try await Task.sleep(nanoseconds: 650_000_000)
            }
            throw Failure.playback
        } catch {
            _ = try? await call("Stop")
            throw error
        }
    }

    func play() async throws { _ = try await call("Play", [("Speed", "1")]) }

    func seek(_ seconds: Int) async throws {
        _ = try await call("Seek", [("Unit", "REL_TIME"), ("Target", Self.clock(seconds))])
    }

    func state() async throws -> String {
        let fields = try await call("GetTransportInfo")
        guard let state = fields["CurrentTransportState"] else { throw Failure.response }
        if fields["CurrentTransportStatus"] == "ERROR_OCCURRED" { throw Failure.playback }
        return state
    }

    static func clock(_ seconds: Int) -> String {
        String(format: "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    static func seconds(_ text: String?) -> Int? {
        guard let text else { return nil }
        let pieces = text.split(separator: ":")
        guard pieces.count == 3, let hours = Int(pieces[0]), (0...9999).contains(hours),
              let minutes = Int(pieces[1]), (0..<60).contains(minutes),
              let seconds = Double(pieces[2]), seconds >= 0, seconds < 60 else { return nil }
        return hours * 3600 + minutes * 60 + Int(seconds)
    }

    private static func escape(_ value: String) -> String {
        value.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;").replacingOccurrences(of: "\"", with: "&quot;")
    }
}

private final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

private final class DLNAXML: NSObject, XMLParserDelegate {
    private var stack: [(name: String, text: String)] = []
    private var currentService: [String: String]?
    private(set) var services: [[String: String]] = []
    private(set) var fields: [String: String] = [:]

    init?(_ data: Data) {
        super.init()
        guard data.count <= 512 * 1024 else { return nil }
        let parser = XMLParser(data: data)
        parser.shouldProcessNamespaces = true
        parser.shouldResolveExternalEntities = false
        parser.delegate = self
        guard parser.parse() else { return nil }
    }

    func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?, qualifiedName qName: String?,
                attributes attributeDict: [String: String]) {
        stack.append((elementName, ""))
        if elementName == "service" { currentService = [:] }
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        if !stack.isEmpty { stack[stack.count - 1].text += string }
    }

    func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) {
        guard let node = stack.popLast() else { return }
        let value = node.text.trimmingCharacters(in: .whitespacesAndNewlines)
        if elementName == "service", let currentService {
            services.append(currentService)
            self.currentService = nil
        } else if !value.isEmpty {
            if currentService != nil { currentService?[elementName] = value }
            else if fields[elementName] == nil { fields[elementName] = value }
        }
    }
}
