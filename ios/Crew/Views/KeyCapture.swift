import CrewKit
import SwiftUI
import UIKit

/// Takes the keyboard, on-screen or hardware, and passes each key on,
/// instead of editing text.
struct KeyCapture: UIViewRepresentable {
    enum Event {
        case text(String)
        case key(Key, Modifiers)
        case character(Unicode.Scalar, Modifiers)
    }

    @Binding var active: Bool
    var onEvent: (Event) -> Void

    func makeUIView(context: Context) -> KeyCaptureView {
        let view = KeyCaptureView()
        view.onEvent = onEvent
        return view
    }

    func updateUIView(_ view: KeyCaptureView, context: Context) {
        view.onEvent = onEvent
        DispatchQueue.main.async {
            if active && !view.isFirstResponder {
                view.becomeFirstResponder()
            } else if !active && view.isFirstResponder {
                view.resignFirstResponder()
            }
        }
    }

    static func dismantleUIView(_ view: KeyCaptureView, coordinator: ()) {
        view.resignFirstResponder()
    }
}

final class KeyCaptureView: UIView, UIKeyInput {
    var onEvent: ((KeyCapture.Event) -> Void)?

    override var canBecomeFirstResponder: Bool { true }

    // Plain keys: no corrections, capitals or smart quotes.
    var autocorrectionType: UITextAutocorrectionType = .no
    var autocapitalizationType: UITextAutocapitalizationType = .none
    var spellCheckingType: UITextSpellCheckingType = .no
    var smartQuotesType: UITextSmartQuotesType = .no
    var smartDashesType: UITextSmartDashesType = .no
    var smartInsertDeleteType: UITextSmartInsertDeleteType = .no
    var keyboardType: UIKeyboardType = .asciiCapable
    var returnKeyType: UIReturnKeyType = .default

    var hasText: Bool { true }

    func insertText(_ text: String) { onEvent?(.text(text)) }

    func deleteBackward() { onEvent?(.key(.backspace, [])) }

    // A hardware keyboard: what UIKeyInput doesn't see.
    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        var handled = false
        for press in presses {
            guard let key = press.key else { continue }
            var modifiers: Modifiers = []
            if key.modifierFlags.contains(.shift) { modifiers.insert(.shift) }
            if key.modifierFlags.contains(.alternate) { modifiers.insert(.alt) }
            if key.modifierFlags.contains(.control) { modifiers.insert(.control) }
            if let special = Self.keys[key.keyCode] {
                onEvent?(.key(special, modifiers))
                handled = true
            } else if modifiers.contains(.control) || modifiers.contains(.alt),
                      let scalar = key.charactersIgnoringModifiers.unicodeScalars.first {
                onEvent?(.character(scalar, modifiers))
                handled = true
            }
        }
        if !handled { super.pressesBegan(presses, with: event) }
    }

    private static let keys: [UIKeyboardHIDUsage: Key] = [
        .keyboardUpArrow: .up, .keyboardDownArrow: .down, .keyboardLeftArrow: .left, .keyboardRightArrow: .right,
        .keyboardEscape: .escape, .keyboardTab: .tab, .keyboardHome: .home, .keyboardEnd: .end,
        .keyboardPageUp: .pageUp, .keyboardPageDown: .pageDown, .keyboardDeleteForward: .delete,
    ]
}
