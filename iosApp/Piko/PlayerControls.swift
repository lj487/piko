// 播放界面的控件和布局，搬自 VLC for iOS（https://github.com/videolan/vlc-ios，提交 04a8a5eb，2026-12-01）：
// VideoControlBackgroundView、PlayerControlGroupView、VideoPlayerControls、MediaNavigationBar、SliderInfoView、
// PlaybackSpeedControlsView、OverlayCardBackgroundView。去掉了 VLC 自己的播放服务、主题和资源，换成这里的写法。
//
// Copyright © 2019-2026 VideoLAN and VLC authors. All rights reserved.
// Copyright © 2020-2026 Videolabs
// Authors: Soomin Lee, Felix Paul Kühne, Diogo Simao Marques, Malek Barkaoui, Robert Gordon
//
// VLC for iOS 以 GPLv2（或以后的版本）与 MPL 2.0 双许可发布，这里按 MPL 2.0 使用，本文件也是 MPL 2.0：
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
// If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

import UIKit

/// 胶囊形的底：iOS 26 起是系统的玻璃，之前是暗色的模糊；系统开了“降低透明度”时是实底。
final class GlassView: UIVisualEffectView {
    private static let legacyInset: CGFloat = 4
    private var shownEffect: UIVisualEffect?
    private var shown = true
    private let legacyMask: UIView = {
        let view = UIView()
        view.backgroundColor = .black
        return view
    }()

    init() {
        super.init(effect: nil)
        clipsToBounds = true
        isUserInteractionEnabled = false
        overrideUserInterfaceStyle = .dark
        if #available(iOS 26.0, *) { cornerConfiguration = .capsule() }
        restyle()
        NotificationCenter.default.addObserver(
            self, selector: #selector(restyle), name: UIAccessibility.reduceTransparencyStatusDidChangeNotification, object: nil
        )
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if #available(iOS 26.0, *) { return }
        // 模糊的底比玻璃显大，收一圈
        let frame = bounds.insetBy(dx: Self.legacyInset, dy: Self.legacyInset)
        legacyMask.frame = frame
        legacyMask.layer.cornerRadius = min(frame.width, frame.height) / 2
        if mask !== legacyMask { mask = legacyMask }
    }

    @objc private func restyle() {
        shownEffect = UIAccessibility.isReduceTransparencyEnabled ? nil : Self.glass() ?? UIBlurEffect(style: .systemChromeMaterialDark)
        setVisible(shown)
    }

    private static func glass() -> UIVisualEffect? {
        guard #available(iOS 26.0, *) else { return nil }
        let effect = UIGlassEffect(style: .clear)
        // 画面很亮时白图标也看得清
        effect.tintColor = UIColor.black.withAlphaComponent(0.35)
        return effect
    }

    /// 放在动画里叫。自己和外面的 alpha 都留在 1：玻璃跟着 alpha 淡会先变成没有效果的一块。
    func setVisible(_ visible: Bool) {
        shown = visible
        effect = visible ? shownEffect : nil
        backgroundColor = visible && UIAccessibility.isReduceTransparencyEnabled ? UIColor(white: 0.12, alpha: 0.95) : .clear
    }
}

/// 按的范围比看得见的大一圈。
class TouchButton: UIButton {
    var outset: CGFloat = 0

    override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
        bounds.insetBy(dx: -outset, dy: -outset).contains(point)
    }
}

/// 一个圆的玻璃按钮。
final class GlassButton: TouchButton {
    private let glass = GlassView()

    override init(frame: CGRect) {
        super.init(frame: frame)
        tintColor = .white
        insertSubview(glass, at: 0)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        glass.frame = bounds
        sendSubviewToBack(glass)
    }

    func setVisible(_ visible: Bool) {
        isUserInteractionEnabled = visible
        accessibilityElementsHidden = !visible
        imageView?.alpha = visible ? 1 : 0
        glass.setVisible(visible)
    }
}

/// 一排按钮放在一个胶囊里，每个 44 点见方。
final class ControlGroup: UIView {
    static let side: CGFloat = 44
    private static let padding: CGFloat = 4
    private let glass = GlassView()
    private let row: UIStackView

    init(_ items: [UIView]) {
        row = UIStackView(arrangedSubviews: items)
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        for part in [glass, row] as [UIView] {
            part.translatesAutoresizingMaskIntoConstraints = false
            addSubview(part)
        }
        row.axis = .horizontal
        row.alignment = .center
        row.semanticContentAttribute = .forceLeftToRight
        NSLayoutConstraint.activate([
            glass.topAnchor.constraint(equalTo: topAnchor),
            glass.leadingAnchor.constraint(equalTo: leadingAnchor),
            glass.trailingAnchor.constraint(equalTo: trailingAnchor),
            glass.bottomAnchor.constraint(equalTo: bottomAnchor),
            row.leadingAnchor.constraint(equalTo: leadingAnchor, constant: Self.padding),
            row.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -Self.padding),
            row.topAnchor.constraint(equalTo: topAnchor),
            row.bottomAnchor.constraint(equalTo: bottomAnchor),
            heightAnchor.constraint(equalToConstant: Self.side),
        ])
        for item in items {
            item.translatesAutoresizingMaskIntoConstraints = false
            // 很窄的屏上让它缩一点，不要出屏
            let width = item.widthAnchor.constraint(equalToConstant: Self.side)
            width.priority = .required - 1
            NSLayoutConstraint.activate([width, item.heightAnchor.constraint(equalToConstant: Self.side)])
        }
        setContentHuggingPriority(.required, for: .horizontal)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    /// 放在动画里叫。
    func setVisible(_ visible: Bool) {
        isUserInteractionEnabled = visible
        accessibilityElementsHidden = !visible
        row.alpha = visible ? 1 : 0
        glass.setVisible(visible)
    }
}

/// 画面中间的一排：上一个、后退、放或停、前进、下一个。没有上一个下一个时只有三个。
final class TransportControls: UIStackView {
    let previous = TransportControls.plain("backward.end.fill", 20)
    let back = TransportControls.plain("gobackward", 26)
    let play = GlassButton()
    let forward = TransportControls.plain("goforward", 26)
    let following = TransportControls.plain("forward.end.fill", 20)

    private static let playSide: CGFloat = 72
    private static let skipSide: CGFloat = 56
    private static let endSide: CGFloat = 44

    init() {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        semanticContentAttribute = .forceLeftToRight
        axis = .horizontal
        alignment = .center
        overrideUserInterfaceStyle = .dark
        play.outset = 14
        for (button, side) in [(previous, Self.endSide), (back, Self.skipSide), (play, Self.playSide), (forward, Self.skipSide), (following, Self.endSide)] as [(UIButton, CGFloat)] {
            addArrangedSubview(button)
            let width = button.widthAnchor.constraint(equalToConstant: side)
            width.priority = .defaultHigh
            NSLayoutConstraint.activate([width, button.heightAnchor.constraint(equalTo: button.widthAnchor)])
            button.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
            button.setContentCompressionResistancePriority(.defaultLow, for: .vertical)
        }
        // 后退前进按得到的范围优先
        sendSubviewToBack(play)
        showEnds(false)
    }

    @available(*, unavailable)
    required init(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    private static func plain(_ symbol: String, _ size: CGFloat) -> TouchButton {
        let button = TouchButton(type: .custom)
        button.tintColor = .white
        button.setImage(UIImage(systemName: symbol, withConfiguration: UIImage.SymbolConfiguration(pointSize: size, weight: .semibold)), for: .normal)
        button.layer.shadowColor = UIColor.black.cgColor
        button.layer.shadowOffset = CGSize(width: 0, height: 1)
        button.layer.shadowRadius = 3
        button.layer.shadowOpacity = 0.45
        return button
    }

    /// 按钮之间的空当不接手指。
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let hit = super.hitTest(point, with: event)
        return hit === self ? nil : hit
    }

    func showEnds(_ shown: Bool) {
        previous.isHidden = !shown
        following.isHidden = !shown
        spacing = shown ? 18 : 40
    }

    /// 放在动画里叫。
    func setVisible(_ visible: Bool) {
        isUserInteractionEnabled = visible
        accessibilityElementsHidden = !visible
        for button in [previous, back, forward, following] { button.alpha = visible ? 1 : 0 }
        play.setVisible(visible)
    }
}

/// 调亮度、音量时边上的一条：上面图标，下面竖着的格子。
final class LevelView: UIView {
    static let width: CGFloat = 44
    static let height: CGFloat = 170
    private let icon = UIImageView()
    private let track = UIView()
    private let filled = UIView()
    private var level: CGFloat = 0
    private var hiding: DispatchWorkItem?

    init() {
        super.init(frame: CGRect(x: 0, y: 0, width: Self.width, height: Self.height))
        backgroundColor = UIColor.black.withAlphaComponent(0.5)
        layer.cornerRadius = Self.width / 2
        isUserInteractionEnabled = false
        alpha = 0
        icon.tintColor = .white
        icon.contentMode = .scaleAspectFit
        track.backgroundColor = UIColor(white: 1, alpha: 0.2)
        filled.backgroundColor = .white
        for part in [track, filled] {
            part.layer.cornerRadius = 2
            addSubview(part)
        }
        addSubview(icon)
        icon.frame = CGRect(x: 10, y: 12, width: 24, height: 24)
        track.frame = CGRect(x: 20, y: 46, width: 4, height: Self.height - 46 - 14)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func show(_ value: Float, symbol: String) {
        hiding?.cancel()
        icon.image = UIImage(systemName: symbol)
        level = CGFloat(min(1, max(0, value)))
        let high = track.frame.height * level
        filled.frame = CGRect(x: track.frame.minX, y: track.frame.maxY - high, width: 4, height: high)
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
}

/// 面板的底：圆角大一点的一块。
final class CardView: UIVisualEffectView {
    init() {
        super.init(effect: nil)
        clipsToBounds = true
        overrideUserInterfaceStyle = .dark
        layer.cornerRadius = 30
        layer.cornerCurve = .continuous
        restyle()
        NotificationCenter.default.addObserver(
            self, selector: #selector(restyle), name: UIAccessibility.reduceTransparencyStatusDidChangeNotification, object: nil
        )
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    @objc private func restyle() {
        let solid = UIAccessibility.isReduceTransparencyEnabled
        effect = solid ? nil : UIBlurEffect(style: .systemMaterialDark)
        backgroundColor = solid ? UIColor(white: 0.12, alpha: 1) : .clear
    }
}

/// 倍速：现在的倍速和加减、滑块、几个常用的。
final class SpeedView: UIView {
    static let low: Float = 0.25
    static let high: Float = 3
    private static let presets: [Float] = [0.75, 1, 1.25, 1.5, 2, 3]
    private let valueLabel = UILabel()
    private let slider = UISlider()
    private var buttons: [UIButton] = []
    private var speed: Float
    private let text: (Float) -> String
    private let change: (Float) -> Void

    init(speed: Float, text: @escaping (Float) -> String, change: @escaping (Float) -> Void) {
        self.speed = speed
        self.text = text
        self.change = change
        super.init(frame: .zero)
        valueLabel.font = .monospacedDigitSystemFont(ofSize: 28, weight: .semibold)
        valueLabel.textColor = .white
        valueLabel.textAlignment = .center
        let stepper = UIStackView(arrangedSubviews: [round("minus", "慢一点", -0.05), valueLabel, round("plus", "快一点", 0.05)])
        stepper.alignment = .center
        slider.minimumValue = Self.low
        slider.maximumValue = Self.high
        slider.minimumTrackTintColor = .white
        slider.accessibilityLabel = "倍速"
        slider.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            self.use((self.slider.value / 0.05).rounded() * 0.05, moved: true)
        }, for: .valueChanged)
        buttons = Self.presets.map { value -> UIButton in
            let button = UIButton(type: .custom)
            button.setTitle(text(value), for: .normal)
            button.titleLabel?.font = .systemFont(ofSize: 15, weight: .semibold)
            button.titleLabel?.adjustsFontSizeToFitWidth = true
            button.layer.cornerRadius = 20
            button.heightAnchor.constraint(equalToConstant: 40).isActive = true
            button.addAction(UIAction { [weak self] _ in self?.use(value, moved: false) }, for: .touchUpInside)
            return button
        }
        let presets = UIStackView(arrangedSubviews: buttons)
        presets.distribution = .fillEqually
        presets.spacing = 6
        let all = UIStackView(arrangedSubviews: [stepper, slider, presets])
        all.axis = .vertical
        all.spacing = 10
        all.translatesAutoresizingMaskIntoConstraints = false
        addSubview(all)
        NSLayoutConstraint.activate([
            all.topAnchor.constraint(equalTo: topAnchor),
            all.bottomAnchor.constraint(equalTo: bottomAnchor),
            all.leadingAnchor.constraint(equalTo: leadingAnchor),
            all.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
        show()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    func reset() { use(1, moved: false) }

    private func round(_ symbol: String, _ label: String, _ step: Float) -> UIButton {
        let button = UIButton(type: .custom)
        button.setImage(UIImage(systemName: symbol, withConfiguration: UIImage.SymbolConfiguration(pointSize: 18, weight: .semibold)), for: .normal)
        button.tintColor = .white
        button.backgroundColor = UIColor.white.withAlphaComponent(0.14)
        button.layer.cornerRadius = 22
        button.accessibilityLabel = label
        button.widthAnchor.constraint(equalToConstant: 44).isActive = true
        button.heightAnchor.constraint(equalToConstant: 44).isActive = true
        button.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            self.use(((self.speed + step) / 0.05).rounded() * 0.05, moved: false)
        }, for: .touchUpInside)
        return button
    }

    private func use(_ value: Float, moved: Bool) {
        speed = min(Self.high, max(Self.low, value))
        change(speed)
        show(moved: moved)
    }

    private func show(moved: Bool = false) {
        valueLabel.text = text(speed)
        if !moved { slider.value = speed }
        for (button, value) in zip(buttons, Self.presets) {
            let on = abs(value - speed) < 0.001
            button.backgroundColor = on ? .white : UIColor.white.withAlphaComponent(0.14)
            button.setTitleColor(on ? .black : .white, for: .normal)
        }
    }
}
