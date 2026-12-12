import CrewKit
import SwiftUI
import UIKit

/// The terminal's colors. Cosmos Latte in light mode, as Crew's
/// screenshot has it; Catppuccin Mocha, its dark sibling, in dark mode.
struct TerminalTheme: Equatable {
    var foreground: UIColor
    var background: UIColor
    var cursor: UIColor
    /// ANSI 0–15.
    var palette: [UIColor]

    static let latte = TerminalTheme(
        foreground: UIColor(hex: 0x4c4f69), background: UIColor(hex: 0xeff1f5), cursor: UIColor(hex: 0xdc8a78),
        palette: [0x5c5f77, 0xd20f39, 0x40a02b, 0xdf8e1d, 0x1e66f5, 0xea76cb, 0x179299, 0xacb0be,
                  0x6c6f85, 0xd20f39, 0x40a02b, 0xdf8e1d, 0x1e66f5, 0xea76cb, 0x179299, 0xbcc0cc].map(UIColor.init(hex:)))

    static let mocha = TerminalTheme(
        foreground: UIColor(hex: 0xcdd6f4), background: UIColor(hex: 0x1e1e2e), cursor: UIColor(hex: 0xf5e0dc),
        palette: [0x45475a, 0xf38ba8, 0xa6e3a1, 0xf9e2af, 0x89b4fa, 0xf5c2e7, 0x94e2d5, 0xbac2de,
                  0x585b70, 0xf38ba8, 0xa6e3a1, 0xf9e2af, 0x89b4fa, 0xf5c2e7, 0x94e2d5, 0xa6adc8].map(UIColor.init(hex:)))

    static func of(_ scheme: ColorScheme) -> TerminalTheme { scheme == .dark ? mocha : latte }

    func color(_ color: TermColor) -> UIColor {
        switch color {
        case .defaultForeground: return foreground
        case .defaultBackground: return background
        case .indexed(let index) where index < 16: return palette[Int(index)]
        case .indexed(let index):
            let (r, g, b) = TermColor.xterm(index)
            return UIColor(red: CGFloat(r) / 255, green: CGFloat(g) / 255, blue: CGFloat(b) / 255, alpha: 1)
        case .rgb(let r, let g, let b):
            return UIColor(red: CGFloat(r) / 255, green: CGFloat(g) / 255, blue: CGFloat(b) / 255, alpha: 1)
        }
    }
}

extension UIColor {
    convenience init(hex: Int) {
        self.init(red: CGFloat(hex >> 16 & 0xff) / 255, green: CGFloat(hex >> 8 & 0xff) / 255,
                  blue: CGFloat(hex & 0xff) / 255, alpha: 1)
    }
}

extension Color {
    init(hex: Int) {
        self.init(red: Double(hex >> 16 & 0xff) / 255, green: Double(hex >> 8 & 0xff) / 255, blue: Double(hex & 0xff) / 255)
    }

    /// Crew's accent: Cosmos Latte's blue.
    static let crewAccent = Color(hex: 0x1e66f5)
}

/// The status dot, as the window's sidebar draws it.
struct StatusDot: View {
    var status: Agent.Status
    @State private var pulse = false

    var body: some View {
        ZStack {
            switch status {
            case .notStarted, .stopped:
                Circle().strokeBorder(Color.secondary, lineWidth: 1.5)
            case .running:
                Circle().fill(Color.green)
            case .busy:
                Circle().fill(Color.crewAccent)
                    .opacity(pulse ? 0.35 : 1)
                    .animation(.easeInOut(duration: 0.8).repeatForever(autoreverses: true), value: pulse)
                    .onAppear { pulse = true }
            case .attention:
                Circle().fill(Color.crewAccent)
            case .failed:
                Circle().fill(Color.red)
            }
        }
        .frame(width: 10, height: 10)
        .accessibilityLabel(label)
    }

    private var label: String {
        switch status {
        case .notStarted: return "Not started"
        case .running: return "Running"
        case .busy: return "Working"
        case .attention: return "Waiting for you"
        case .stopped: return "Stopped"
        case .failed: return "Stopped with a problem"
        }
    }
}
