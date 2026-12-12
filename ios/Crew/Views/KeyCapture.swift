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
        keys.distribution = .fillEqually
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
        control.addAction(UIAction { [weak self] _ in
            UIDevice.current.playInputClick()
            self?.surface?.controlArmed.toggle()
        }, for: .touchUpInside)
        keys.addArrangedSubview(control)
        keys.addArrangedSubview(key(title: "tab", label: "Tab") { $0.send(.tab) })
        keys.addArrangedSubview(key(title: "⇧tab", label: "Shift Tab") { $0.send(.tab, .shift) })
        keys.addArrangedSubview(key(symbol: "arrow.left", label: "Left", repeats: true) { $0.send(.left) })
        keys.addArrangedSubview(key(symbol: "arrow.up", label: "Up", repeats: true) { $0.send(.up) })
        keys.addArrangedSubview(key(symbol: "arrow.down", label: "Down", repeats: true) { $0.send(.down) })
        keys.addArrangedSubview(key(symbol: "arrow.right", label: "Right", repeats: true) { $0.send(.right) })
        keys.addArrangedSubview(key(symbol: "mic", label: "Message or dictate") { $0.message() })
        keys.addArrangedSubview(key(symbol: "keyboard.chevron.compact.down", label: "Hide keyboard") {
            $0.resignFirstResponder()
        })
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override var intrinsicContentSize: CGSize { CGSize(width: UIView.noIntrinsicMetric, height: 46) }

    private func key(title: String? = nil, symbol: String? = nil, label: String, repeats: Bool = false,
                     action: @escaping (TerminalSurface) -> Void) -> UIButton {
        let button = UIButton(configuration: .gray())
        style(button, armed: false)
        if let title { button.configuration?.title = title }
        if let symbol {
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

    private func style(_ button: UIButton, armed: Bool) {
        var configuration = button.configuration ?? .gray()
        configuration.cornerStyle = .medium
        configuration.contentInsets = NSDirectionalEdgeInsets(top: 4, leading: 2, bottom: 4, trailing: 2)
        configuration.baseBackgroundColor = armed ? .tintColor : .systemBackground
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
