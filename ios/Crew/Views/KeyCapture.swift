import CrewKit
import UIKit

/// A strip above the keyboard with the keys it doesn't have, a way to write
/// a message (or dictate one) instead, and one to put the keyboard away.
final class KeyStrip: UIInputView, UIInputViewAudioFeedback {
    /// Hardware keys UIKeyInput doesn't pass on.
    static let hardwareKeys: [UIKeyboardHIDUsage: Key] = [
        .keyboardUpArrow: .up, .keyboardDownArrow: .down, .keyboardLeftArrow: .left, .keyboardRightArrow: .right,
        .keyboardEscape: .escape, .keyboardTab: .tab, .keyboardHome: .home, .keyboardEnd: .end,
        .keyboardPageUp: .pageUp, .keyboardPageDown: .pageDown, .keyboardDeleteForward: .delete,
    ]

    private weak var surface: TerminalSurface?
    private let control = UIButton(configuration: .gray())
    private var repeating: Timer?

    var controlArmed = false {
        didSet { style(control, armed: controlArmed) }
    }

    var enableInputClicksWhenVisible: Bool { true }

    init(surface: TerminalSurface) {
        self.surface = surface
        super.init(frame: CGRect(x: 0, y: 0, width: 320, height: 46), inputViewStyle: .keyboard)
        autoresizingMask = .flexibleWidth

        let keys = UIStackView()
        keys.axis = .horizontal
        keys.spacing = 5
        keys.distribution = .fill
        keys.translatesAutoresizingMaskIntoConstraints = false
        addSubview(keys)
        NSLayoutConstraint.activate([
            keys.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 6),
            keys.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -6),
            keys.topAnchor.constraint(equalTo: topAnchor, constant: 5),
            keys.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -5),
        ])

        keys.addArrangedSubview(key(title: "esc", label: "Escape") { $0.send(.escape) })
        style(control, armed: false)
        control.configuration?.title = "ctrl"
        control.accessibilityLabel = "Control"
        fitToTitle(control)
        control.addAction(UIAction { [weak self] _ in
            UIDevice.current.playInputClick()
            self?.surface?.controlArmed.toggle()
        }, for: .touchUpInside)
        keys.addArrangedSubview(control)
        keys.addArrangedSubview(key(symbol: "arrow.right.to.line", label: "Tab") { $0.send(.tab) })
        keys.addArrangedSubview(key(symbol: "arrow.left.to.line", label: "Shift Tab") { $0.send(.tab, .shift) })
        keys.addArrangedSubview(key(symbol: "arrow.left", label: "Left", repeats: true) { $0.send(.left) })
        keys.addArrangedSubview(key(symbol: "arrow.up", label: "Up", repeats: true) { $0.send(.up) })
        keys.addArrangedSubview(key(symbol: "arrow.down", label: "Down", repeats: true) { $0.send(.down) })
        keys.addArrangedSubview(key(symbol: "arrow.right", label: "Right", repeats: true) { $0.send(.right) })
        keys.addArrangedSubview(key(symbol: "mic", label: "Message or dictate") { $0.message() })
        keys.addArrangedSubview(key(symbol: "keyboard.chevron.compact.down", label: "Hide keyboard") {
            $0.resignFirstResponder()
        })

        // The keys with icons share what the words leave, equally.
        let icons = keys.arrangedSubviews.filter { ($0 as? UIButton)?.configuration?.image != nil }
        for icon in icons.dropFirst() {
            icon.widthAnchor.constraint(equalTo: icons[0].widthAnchor).isActive = true
        }
    }

    /// A key with a word on it is as wide as the word, which never wraps.
    private func fitToTitle(_ button: UIButton) {
        button.configuration?.titleLineBreakMode = .byClipping
        button.configuration?.contentInsets = NSDirectionalEdgeInsets(top: 4, leading: 9, bottom: 4, trailing: 9)
        button.setContentHuggingPriority(.required, for: .horizontal)
        button.setContentCompressionResistancePriority(.required, for: .horizontal)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override var intrinsicContentSize: CGSize { CGSize(width: UIView.noIntrinsicMetric, height: 46) }

    private func key(title: String? = nil, symbol: String? = nil, label: String, repeats: Bool = false,
                     action: @escaping (TerminalSurface) -> Void) -> UIButton {
        let button = UIButton(configuration: .gray())
        style(button, armed: false)
        if let title {
            button.configuration?.title = title
            fitToTitle(button)
        }
        if let symbol {
            button.setContentHuggingPriority(.defaultLow, for: .horizontal)
            button.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
            button.configuration?.image = UIImage(systemName: symbol,
                                                  withConfiguration: UIImage.SymbolConfiguration(pointSize: 14, weight: .medium))
        }
        button.accessibilityLabel = label
        let press = { [weak self] in
            guard let surface = self?.surface else { return }
            UIDevice.current.playInputClick()
            action(surface)
        }
        if repeats {
            // Held down, an arrow keeps going, as a keyboard's does.
            button.addAction(UIAction { [weak self] _ in
                press()
                self?.repeating?.invalidate()
                self?.repeating = Timer.scheduledTimer(withTimeInterval: 0.4, repeats: false) { _ in
                    self?.repeating = Timer.scheduledTimer(withTimeInterval: 0.07, repeats: true) { _ in press() }
                }
            }, for: .touchDown)
            for event: UIControl.Event in [.touchUpInside, .touchUpOutside, .touchCancel] {
                button.addAction(UIAction { [weak self] _ in
                    self?.repeating?.invalidate()
                    self?.repeating = nil
                }, for: event)
            }
        } else {
            button.addAction(UIAction { _ in press() }, for: .touchUpInside)
        }
        return button
    }

    /// The keyboard's own keys: white in light mode, gray in dark.
    private static let keyColor = UIColor { traits in
        traits.userInterfaceStyle == .dark ? UIColor(white: 0.42, alpha: 1) : .white
    }

    private func style(_ button: UIButton, armed: Bool) {
        var configuration = button.configuration ?? .gray()
        configuration.cornerStyle = .medium
        if configuration.title == nil {
            configuration.contentInsets = NSDirectionalEdgeInsets(top: 4, leading: 2, bottom: 4, trailing: 2)
        }
        configuration.baseBackgroundColor = armed ? .tintColor : Self.keyColor
        configuration.baseForegroundColor = armed ? .white : .label
        configuration.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var outgoing = incoming
            outgoing.font = UIFont.monospacedSystemFont(ofSize: 14, weight: .medium)
            return outgoing
        }
        button.configuration = configuration
        button.accessibilityTraits = armed ? [.button, .selected] : .button
    }
}
