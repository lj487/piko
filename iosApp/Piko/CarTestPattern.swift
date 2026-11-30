import UIKit

/// 测试图案版：送上车屏的图。只有色块、格子、帧号和读数，没有任何视频画面。
struct CarTestReading {
    var frame = 0
    var elapsed = 0.0
    var sent = 0
    var delivered = 0
    var asked = CGSize.zero
    var speed = -1.0
    var speedError = -1.0
    var fromCar = false
    var shake = -1.0
    var parked = false
    var state = ""
}

enum CarTestPattern {
    private static let bars: [UIColor] = [.white, .yellow, .cyan, .green, .magenta, .red, .blue, .darkGray]

    static func draw(_ canvas: CGSize, _ reading: CarTestReading) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: canvas, format: format).image { drawing in
            let unit = canvas.width / 100
            let high = canvas.height / 100
            UIColor.black.setFill()
            drawing.fill(CGRect(origin: .zero, size: canvas))
            // 色条
            let width = canvas.width / CGFloat(bars.count)
            for (index, color) in bars.enumerated() {
                color.setFill()
                drawing.fill(CGRect(x: CGFloat(index) * width, y: 0, width: width, height: high * 10))
            }
            // 每帧走一格的方块：跳格就是丢帧
            let steps = 24
            let cell = canvas.width / CGFloat(steps)
            UIColor.white.setFill()
            drawing.fill(CGRect(x: CGFloat(reading.frame % steps) * cell, y: high * 11, width: cell, height: high * 4))
            // 1、2、3 像素的黑白线：糊成灰的就是没到那个清晰度
            for pixels in 1...3 {
                let left = unit * 4 + CGFloat(pixels - 1) * unit * 32
                var x = left.rounded()
                while x < left + unit * 28 {
                    drawing.fill(CGRect(x: x, y: (high * 17).rounded(), width: CGFloat(pixels), height: (high * 10).rounded()))
                    x += CGFloat(pixels * 2)
                }
            }
            text("\(reading.frame)", at: CGPoint(x: unit * 4, y: high * 28), size: unit * 13, .white)
            text(String(format: "%02d:%06.3f", Int(reading.elapsed) / 60, reading.elapsed.truncatingRemainder(dividingBy: 60)),
                 at: CGPoint(x: unit * 4, y: high * 44), size: unit * 7, .white)
            // 三种字幕大小
            var y = high * 54
            for scale in [0.045, 0.057, 0.085] as [CGFloat] {
                text("字幕大小测试 AaBb", at: CGPoint(x: unit * 4, y: y), size: canvas.width * scale, .white)
                y += canvas.width * scale * 1.25
            }
            let speed = reading.speed < 0 ? "读不到" : String(format: "%.1f±%.1f 公里/时", reading.speed * 3.6, max(0, reading.speedError) * 3.6)
            let shake = reading.shake < 0 ? "读不到" : String(format: "%.4f", reading.shake)
            let lines = [
                "锁的判断：\(reading.parked ? "停住" : "没停住")  \(reading.state)",
                "速度 \(speed)（\(reading.fromCar ? "车" : "手机")）  晃动 \(shake)",
                "每秒发 \(reading.sent) 收 \(reading.delivered)  要 \(Int(reading.asked.width))×\(Int(reading.asked.height))",
                "测试图案，不是视频",
            ]
            y = canvas.height - unit * 4.6 * CGFloat(lines.count) - high
            for line in lines {
                text(line, at: CGPoint(x: unit * 4, y: y), size: unit * 3.6, .green)
                y += unit * 4.6
            }
        }
    }

    private static func text(_ value: String, at point: CGPoint, size: CGFloat, _ color: UIColor) {
        (value as NSString).draw(at: point, withAttributes: [
            .font: UIFont.monospacedDigitSystemFont(ofSize: size, weight: .semibold),
            .foregroundColor: color,
        ])
    }
}
