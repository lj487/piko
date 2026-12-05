import AVFoundation
import PikoKit
import UIKit

// `PlayerScreen.swift` 用的小部件：画面、手指、提示、预览图、进度条、面板、列表。

final class PictureView: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }
    var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
}

/// 自己不接触摸，只有上面的按钮接。
final class PassView: UIView {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self ? nil : hit
    }
}

final class PassStack: UIStackView {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self ? nil : hit
    }
}

final class ShadeView: UIView {
    override class var layerClass: AnyClass { CAGradientLayer.self }

    init(up: Bool) {
        super.init(frame: .zero)
        isUserInteractionEnabled = false
        let colors = [UIColor.black.withAlphaComponent(0.65).cgColor, UIColor.clear.cgColor]
        (layer as? CAGradientLayer)?.colors = up ? Array(colors.reversed()) : colors
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }
}

/// 把每根手指的坐标递出去。
final class TouchView: UIView {
    weak var owner: PlayerScreen?
    private var numbers: [ObjectIdentifier: Int32] = [:]
    private var last: Int32 = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        isMultipleTouchEnabled = true
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            last += 1
            numbers[ObjectIdentifier(touch)] = last
            owner?.finger(.began, last, touch.location(in: self))
        }
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            if let number = numbers[ObjectIdentifier(touch)] { owner?.finger(.moved, number, touch.location(in: self)) }
        }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            if let number = numbers.removeValue(forKey: ObjectIdentifier(touch)) { owner?.finger(.ended, number, touch.location(in: self)) }
        }
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        touches.forEach { numbers.removeValue(forKey: ObjectIdentifier($0)) }
        owner?.finger(.cancelled, 0, .zero)
    }
}

/// 画面上方的提示：一个图标、一句话。
final class HudView: UIView {
    private let icon = UIImageView()
    private let label = UILabel()
    private var top: CGFloat = 56
    private var area = CGRect.zero
    private var hiding: DispatchWorkItem?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = UIColor.black.withAlphaComponent(0.6)
        layer.cornerRadius = 20
        alpha = 0
        icon.tintColor = .white
        icon.contentMode = .scaleAspectFit
        label.textColor = .white
        label.font = .monospacedDigitSystemFont(ofSize: 15, weight: .semibold)
        addSubview(icon)
        addSubview(label)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func place(in area: CGRect, top: CGFloat) {
        self.area = area
        self.top = top
        arrange()
    }

    func show(_ text: String, symbol: String) {
        hiding?.cancel()
        hiding = nil
        label.text = text
        icon.image = UIImage(systemName: symbol)
        arrange()
        layer.removeAllAnimations()
        alpha = 1
    }

    func hide(after seconds: Double) {
        hiding?.cancel()
        let work = DispatchWorkItem { [weak self] in
            UIView.animate(withDuration: 0.2) { self?.alpha = 0 }
        }
        hiding = work
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    private func arrange() {
        let text = label.sizeThatFits(CGSize(width: 400, height: 40))
        let width = 14 + 22 + 8 + ceil(text.width) + 16
        frame = CGRect(x: area.midX - width / 2, y: top, width: width, height: 40)
        icon.frame = CGRect(x: 14, y: 9, width: 22, height: 22)
        label.frame = CGRect(x: 44, y: 9, width: width - 58, height: 22)
    }
}

/// 拖进度时的预览小图。
final class PreviewView: UIView {
    private let image = UIImageView()

    override init(frame: CGRect) {
        super.init(frame: frame)
        image.contentMode = .scaleAspectFill
        image.clipsToBounds = true
        image.layer.cornerRadius = 8
        image.layer.borderWidth = 1
        image.layer.borderColor = UIColor.white.withAlphaComponent(0.5).cgColor
        isHidden = true
        addSubview(image)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    private var centerX: CGFloat = 0
    private var low: CGFloat = 0
    private var area = CGRect.zero

    func place(centerX: CGFloat, bottom: CGFloat, in area: CGRect) {
        self.centerX = centerX
        low = bottom
        self.area = area
        arrange()
    }

    func show(_ picture: UIImage) {
        image.image = picture
        isHidden = false
        arrange()
    }

    func hide() {
        isHidden = true
        image.image = nil
    }

    private func arrange() {
        guard let size = image.image?.size, size.width > 0, size.height > 0 else { return }
        let scale = min(180 / size.width, 120 / size.height)
        let width = size.width * scale
        let height = size.height * scale
        let x = min(max(centerX - width / 2, area.minX + 8), max(area.minX + 8, area.maxX - width - 8))
        frame = CGRect(x: x, y: low - height, width: width, height: height)
        image.frame = bounds
    }
}

/// 进度条：放过的、缓冲的、可以拖的点。
final class SeekBar: UIControl {
    var onBegin: (() -> Void)?
    var onMove: ((CGFloat) -> Void)?
    /// 被打断时为 nil。
    var onEnd: ((CGFloat?) -> Void)?
    var onAdjust: ((Double) -> Void)?

    var value: CGFloat = 0 {
        didSet { if !isTracking { arrange() } }
    }

    var buffered: CGFloat = 0 {
        didSet { arrange() }
    }

    private(set) var thumbX: CGFloat = 0
    private let track = CALayer()
    private let loaded = CALayer()
    private let played = CALayer()
    private let thumb = CALayer()
    private var held: CGFloat = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        track.backgroundColor = UIColor.white.withAlphaComponent(0.26).cgColor
        loaded.backgroundColor = UIColor.white.withAlphaComponent(0.48).cgColor
        played.backgroundColor = UIColor(red: 0.78, green: 0.73, blue: 1, alpha: 1).cgColor
        thumb.backgroundColor = UIColor.white.cgColor
        thumb.shadowColor = UIColor.black.cgColor
        thumb.shadowRadius = 3
        thumb.shadowOpacity = 0.65
        thumb.shadowOffset = CGSize(width: 0, height: 1)
        for part in [track, loaded, played, thumb] { layer.addSublayer(part) }
        isAccessibilityElement = true
        accessibilityLabel = "播放进度"
        accessibilityTraits.insert(.adjustable)
        setContentHuggingPriority(.init(1), for: .horizontal)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override var intrinsicContentSize: CGSize { CGSize(width: UIView.noIntrinsicMetric, height: 36) }

    override func accessibilityIncrement() {
        if isEnabled { onAdjust?(1) }
    }

    override func accessibilityDecrement() {
        if isEnabled { onAdjust?(-1) }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        arrange()
    }

    private func arrange() {
        let thick: CGFloat = isTracking ? 6 : 4
        let dot: CGFloat = isTracking ? 18 : 12
        let width = bounds.width
        let at = min(1, max(0, isTracking ? held : value)) * width
        thumbX = at
        let y = bounds.midY - thick / 2
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        track.frame = CGRect(x: 0, y: y, width: width, height: thick)
        loaded.frame = CGRect(x: 0, y: y, width: min(1, max(0, buffered)) * width, height: thick)
        played.frame = CGRect(x: 0, y: y, width: at, height: thick)
        thumb.frame = CGRect(x: at - dot / 2, y: bounds.midY - dot / 2, width: dot, height: dot)
        for part in [track, loaded, played] { part.cornerRadius = thick / 2 }
        thumb.cornerRadius = dot / 2
        thumb.isHidden = !isEnabled
        CATransaction.commit()
    }

    /// 上下多留一点，好按。
    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
        bounds.insetBy(dx: -8, dy: -4).contains(point)
    }

    private func follow(_ touch: UITouch) {
        guard bounds.width > 0 else { return }
        held = min(1, max(0, touch.location(in: self).x / bounds.width))
        arrange()
        onMove?(held)
    }

    override func beginTracking(_ touch: UITouch, with event: UIEvent?) -> Bool {
        guard isEnabled else { return false }
        held = value
        onBegin?()
        follow(touch)
        return true
    }

    override func continueTracking(_ touch: UITouch, with event: UIEvent?) -> Bool {
        follow(touch)
        return true
    }

    override func endTracking(_ touch: UITouch?, with event: UIEvent?) {
        super.endTracking(touch, with: event)
        value = held
        arrange()
        onEnd?(held)
    }

    override func cancelTracking(with event: UIEvent?) {
        super.cancelTracking(with: event)
        arrange()
        onEnd?(nil)
    }
}

/// 一行：名字、滑块、现在的值。
final class SliderRow: UIView {
    private let slider = UISlider()
    private let valueLabel = UILabel()
    private let step: Float
    private let text: (Float) -> String
    private let change: (Float) -> Void

    init(_ name: String, low: Float, high: Float, step: Float, value: Float, text: @escaping (Float) -> String, change: @escaping (Float) -> Void) {
        self.step = step
        self.text = text
        self.change = change
        super.init(frame: .zero)
        let nameLabel = UILabel()
        nameLabel.text = name
        for label in [nameLabel, valueLabel] {
            label.textColor = .white
            label.font = .monospacedDigitSystemFont(ofSize: 14, weight: .medium)
        }
        slider.minimumValue = low
        slider.maximumValue = high
        slider.value = value
        slider.minimumTrackTintColor = .white
        slider.accessibilityLabel = name
        slider.addAction(UIAction { [weak self] _ in self?.moved() }, for: .valueChanged)
        valueLabel.text = text(value)
        valueLabel.textAlignment = .right
        let head = UIStackView(arrangedSubviews: [nameLabel, valueLabel])
        head.distribution = .fillEqually
        let all = UIStackView(arrangedSubviews: [head, slider])
        all.axis = .vertical
        all.spacing = 4
        all.translatesAutoresizingMaskIntoConstraints = false
        addSubview(all)
        NSLayoutConstraint.activate([
            all.topAnchor.constraint(equalTo: topAnchor),
            all.bottomAnchor.constraint(equalTo: bottomAnchor),
            all.leadingAnchor.constraint(equalTo: leadingAnchor),
            all.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func set(_ value: Float) {
        slider.value = value
        valueLabel.text = text(value)
    }

    private func moved() {
        let value = (slider.value / step).rounded() * step
        valueLabel.text = text(value)
        change(value)
    }
}

/// 横屏在右边、竖屏在下面的一块面板；点外面关掉。
final class PanelView: UIView {
    let content: UIView
    private let sheet = CardView()
    private let onClose: () -> Void

    init(title: String, content: UIView, reset: (() -> Void)?, onClose: @escaping () -> Void) {
        self.content = content
        self.onClose = onClose
        super.init(frame: .zero)
        addSubview(sheet)
        let titleLabel = UILabel()
        titleLabel.text = title
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 17, weight: .semibold)
        let close = UIButton(type: .system)
        close.setImage(UIImage(systemName: "xmark"), for: .normal)
        close.tintColor = .white
        close.accessibilityLabel = "关闭"
        close.widthAnchor.constraint(equalToConstant: 44).isActive = true
        close.heightAnchor.constraint(equalToConstant: 44).isActive = true
        close.addAction(UIAction { [weak self] _ in self?.onClose() }, for: .touchUpInside)
        let head = UIStackView(arrangedSubviews: [titleLabel])
        head.alignment = .center
        if let reset {
            let again = UIButton(type: .system)
            again.setTitle("恢复默认", for: .normal)
            again.tintColor = .white
            again.setContentHuggingPriority(.required, for: .horizontal)
            again.heightAnchor.constraint(equalToConstant: 44).isActive = true
            again.addAction(UIAction { _ in reset() }, for: .touchUpInside)
            head.addArrangedSubview(again)
        }
        head.addArrangedSubview(close)
        let inside = sheet.contentView
        // 列表自己会滚，别的放进可以滚的里面
        let body: UIView
        if content is UITableView {
            body = content
        } else {
            let scroll = UIScrollView()
            content.translatesAutoresizingMaskIntoConstraints = false
            scroll.addSubview(content)
            NSLayoutConstraint.activate([
                content.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 8),
                content.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -16),
                content.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor, constant: 16),
                content.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor, constant: -16),
                content.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor, constant: -32),
            ])
            body = scroll
        }
        for part in [head, body] as [UIView] {
            part.translatesAutoresizingMaskIntoConstraints = false
            inside.addSubview(part)
        }
        NSLayoutConstraint.activate([
            head.topAnchor.constraint(equalTo: inside.topAnchor, constant: 4),
            head.leadingAnchor.constraint(equalTo: inside.leadingAnchor, constant: 16),
            head.trailingAnchor.constraint(equalTo: inside.trailingAnchor, constant: -4),
            body.topAnchor.constraint(equalTo: head.bottomAnchor),
            body.leadingAnchor.constraint(equalTo: inside.leadingAnchor),
            body.trailingAnchor.constraint(equalTo: inside.trailingAnchor),
            body.bottomAnchor.constraint(equalTo: inside.bottomAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func place(in area: CGRect, insets: UIEdgeInsets) {
        frame = area
        if area.width > area.height {
            let width = min(380, area.width * 0.5)
            let height = min(area.height - 8 - max(8, insets.bottom), needed(width))
            sheet.frame = CGRect(x: area.width - width - max(8, insets.right), y: 8, width: width, height: height)
        } else {
            let height = min(460, area.height * 0.6, needed(area.width - 16))
            sheet.frame = CGRect(x: 8, y: area.height - height - max(8, insets.bottom), width: area.width - 16, height: height)
        }
    }

    /// 内容要多高；列表有多高给多高。
    private func needed(_ width: CGFloat) -> CGFloat {
        if content is UITableView { return .greatestFiniteMagnitude }
        let fitted = content.systemLayoutSizeFitting(
            CGSize(width: max(0, width - 32), height: 0), withHorizontalFittingPriority: .required, verticalFittingPriority: .fittingSizeLevel
        )
        return ceil(fitted.height) + 4 + 44 + 8 + 16
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        if let point = touches.first?.location(in: self), !sheet.frame.contains(point) { onClose() }
    }
}

/// 列表：封面和片名，点一下换过去。
final class QueueView: UITableView, UITableViewDataSource, UITableViewDelegate {
    private let host: any IosPlayerHost
    private let pick: (Int32) -> Void

    init(host: any IosPlayerHost, pick: @escaping (Int32) -> Void) {
        self.host = host
        self.pick = pick
        super.init(frame: .zero, style: .plain)
        backgroundColor = .clear
        rowHeight = 68
        scrollsToTop = false
        separatorColor = UIColor.white.withAlphaComponent(0.1)
        register(QueueCell.self, forCellReuseIdentifier: "video")
        dataSource = self
        delegate = self
        let now = Int(host.queueIndex)
        if now >= 0 {
            DispatchQueue.main.async { [weak self] in
                guard let self, now < self.numberOfRows(inSection: 0) else { return }
                self.scrollToRow(at: IndexPath(row: now, section: 0), at: .middle, animated: false)
            }
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func reload() { reloadData() }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { Int(host.queueCount) }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "video", for: indexPath)
        let index = Int32(indexPath.row)
        (cell as? QueueCell)?.fill(name: host.queueName(index: index), address: host.queuePicture(index: index), now: index == host.queueIndex)
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        pick(Int32(indexPath.row))
    }
}

final class QueueCell: UITableViewCell {
    private static let pictures: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.countLimit = 200
        return cache
    }()

    private let cover = UIImageView()
    private let name = UILabel()
    private var loading: URLSessionDataTask?

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        backgroundColor = .clear
        cover.contentMode = .scaleAspectFill
        cover.clipsToBounds = true
        cover.layer.cornerRadius = 6
        cover.backgroundColor = UIColor.white.withAlphaComponent(0.1)
        name.numberOfLines = 2
        name.font = .systemFont(ofSize: 14)
        contentView.addSubview(cover)
        contentView.addSubview(name)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        cover.frame = CGRect(x: 16, y: 8, width: 92, height: 52)
        name.frame = CGRect(x: 120, y: 8, width: max(0, contentView.bounds.width - 132), height: 52)
    }

    override func prepareForReuse() {
        super.prepareForReuse()
        loading?.cancel()
        loading = nil
        cover.image = nil
    }

    func fill(name text: String, address: String?, now: Bool) {
        name.text = text
        name.textColor = now ? .systemYellow : .white
        guard let address, let url = URL(string: address), url.scheme == "https" else { return }
        if let known = Self.pictures.object(forKey: address as NSString) {
            cover.image = known
            return
        }
        let task = URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data, data.count < 4_000_000, let image = UIImage(data: data)?.preparingThumbnail(of: CGSize(width: 276, height: 156)) else { return }
            DispatchQueue.main.async {
                Self.pictures.setObject(image, forKey: address as NSString)
                if self?.loading?.originalRequest?.url == url { self?.cover.image = image }
            }
        }
        loading = task
        task.resume()
    }
}
