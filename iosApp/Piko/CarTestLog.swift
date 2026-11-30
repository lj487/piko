import Foundation

/// 测试图案版：每秒记一行，存在「文件」App 里这个应用的文件夹。不记位置坐标、片名和账号，不上传。
final class CarTestLog {
    private static let prefix = "车屏测试-"
    private static let keep = 5
    private static let maxRows = 14_400

    private let handle: FileHandle?
    private var rows = 0

    init() {
        let manager = FileManager.default
        guard let folder = manager.urls(for: .documentDirectory, in: .userDomainMask).first else {
            handle = nil
            return
        }
        // 只留最近几份，只认自己起的名字
        let old = ((try? manager.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.lastPathComponent.hasPrefix(Self.prefix) && $0.pathExtension == "csv" }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
        for file in old.dropLast(Self.keep - 1) { try? manager.removeItem(at: file) }
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyyMMdd-HHmmss"
        let url = folder.appendingPathComponent(Self.prefix + format.string(from: Date()) + ".csv")
        // 开头的记号让表格软件认得出中文
        let head = "\u{FEFF}时间,手机状态,车名,每秒发,每秒收,要的宽,要的高,图的边长,形状,设定张数,能跳过等待,速度,速度误差,定位来自车,晃动,锁判断停住,还要等,发热,省电\n"
        guard (try? Data(head.utf8).write(to: url)) != nil, let opened = try? FileHandle(forWritingTo: url) else {
            handle = nil
            return
        }
        opened.seekToEndOfFile()
        handle = opened
    }

    func add(_ fields: [String]) {
        guard let handle, rows < Self.maxRows else { return }
        rows += 1
        let line = fields.map { $0.replacingOccurrences(of: ",", with: " ").replacingOccurrences(of: "\n", with: " ") }.joined(separator: ",")
        try? handle.write(contentsOf: Data((line + "\n").utf8))
    }

    deinit {
        try? handle?.close()
    }
}
