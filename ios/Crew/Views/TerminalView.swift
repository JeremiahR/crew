import CrewKit
import SwiftUI
import UIKit

/// Font metrics for the terminal: a cell's width and a line's height.
struct TerminalFont {
    var size: CGFloat

    var uiFont: UIFont { UIFont.monospacedSystemFont(ofSize: size, weight: .regular) }
    var cellWidth: CGFloat { ("M" as NSString).size(withAttributes: [.font: uiFont]).width }
    var lineHeight: CGFloat { ceil(uiFont.lineHeight) }

    func font(bold: Bool, italic: Bool) -> Font {
        var font = Font.system(size: size, weight: bold ? .bold : .regular, design: .monospaced)
        if italic { font = font.italic() }
        return font
    }

    /// The terminal size that fits `space`.
    func grid(for space: CGSize) -> (rows: Int, columns: Int) {
        let columns = max(10, Int((space.width - 2 * TerminalView.margin) / cellWidth))
        let rows = max(2, Int(space.height / lineHeight))
        return (rows, columns)
    }
}

/// An agent's terminal: crewd's cells, drawn natively. Scrollback above,
/// the screen at the bottom; it follows the bottom unless you scroll up.
struct TerminalView: View {
    static let margin: CGFloat = 4

    let host: HostModel
    let id: String
    @AppStorage("fontSize") private var fontSize = 13.0
    @Environment(\.colorScheme) private var colorScheme
    @State private var size: CGSize = .zero
    @State private var resize: Task<Void, Never>?
    @State private var bottomLine: Int?

    var body: some View {
        let font = TerminalFont(size: fontSize)
        let theme = TerminalTheme.of(colorScheme)
        // Reading the version redraws this when the screen changes.
        let _ = host.screenVersions[id, default: 0]
        let screen = host.screen(id)
        let count = screen?.lineCount ?? 0

        GeometryReader { geometry in
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(0..<count, id: \.self) { index in
                            TerminalLine(cells: screen?.line(index) ?? [], cursor: cursorColumn(screen, index),
                                         theme: theme, font: font)
                                .frame(height: font.lineHeight)
                                .id(index)
                        }
                    }
                    .scrollTargetLayout()
                    .padding(.horizontal, TerminalView.margin)
                }
                .defaultScrollAnchor(.bottom)
                .scrollPosition(id: $bottomLine, anchor: .bottom)
                .overlay(alignment: .bottomTrailing) {
                    if let bottomLine, count > 0, bottomLine < count - 2 {
                        Button {
                            withAnimation { proxy.scrollTo(count - 1, anchor: .bottom) }
                        } label: {
                            Image(systemName: "arrow.down")
                                .font(.body.weight(.semibold))
                                .padding(10)
                                .background(.regularMaterial, in: Circle())
                        }
                        .padding(12)
                        .accessibilityLabel("Jump to bottom")
                    }
                }
                .overlay {
                    if screen?.hasContent != true {
                        ProgressView()
                    }
                }
            }
            .onAppear { sized(geometry.size, font: font) }
            .onChange(of: geometry.size) { _, new in sized(new, font: font) }
            .onChange(of: fontSize) { _, _ in sized(geometry.size, font: TerminalFont(size: fontSize)) }
        }
        .background(theme.background)
        .onDisappear {
            resize?.cancel()
            host.detach(id)
        }
        .simultaneousGesture(MagnifyGesture().onEnded { value in
            fontSize = min(22, max(8, (fontSize * value.magnification).rounded()))
        })
    }

    private func cursorColumn(_ screen: Screen?, _ index: Int) -> Int? {
        guard let screen, screen.cursorVisible else { return nil }
        return index == screen.scrollback.count + screen.cursorRow ? screen.cursorColumn : nil
    }

    /// Attaches at the size that fits, once the size settles: rotating or
    /// the keyboard opening shouldn't send a storm of resizes.
    private func sized(_ space: CGSize, font: TerminalFont) {
        guard space.width > 0, space.height > 0 else { return }
        let first = size == .zero
        size = space
        let grid = font.grid(for: space)
        resize?.cancel()
        if first {
            host.attach(id, rows: grid.rows, columns: grid.columns)
            return
        }
        resize = Task {
            try? await Task.sleep(for: .milliseconds(250))
            guard !Task.isCancelled else { return }
            host.attach(id, rows: grid.rows, columns: grid.columns)
        }
    }
}

/// One line of cells, as one attributed string.
struct TerminalLine: View, Equatable {
    var cells: Line
    var cursor: Int?
    var theme: TerminalTheme
    var font: TerminalFont

    static func == (a: TerminalLine, b: TerminalLine) -> Bool {
        a.cells == b.cells && a.cursor == b.cursor && a.font.size == b.font.size && a.theme.background == b.theme.background
    }

    var body: some View {
        Text(attributed)
            .lineLimit(1)
            .fixedSize(horizontal: true, vertical: false)
    }

    private var attributed: AttributedString {
        var out = AttributedString()
        var index = 0
        while index < cells.count {
            let first = cells[index]
            if first.isContinuation {
                index += 1
                continue
            }
            // A run of cells that look alike; the cursor's cell is a run of
            // its own.
            var text = first.text.isEmpty ? " " : first.text
            var end = index + 1
            if cursor != index {
                while end < cells.count, end != cursor, cells[end].looksLike(first) {
                    let cell = cells[end]
                    if !cell.isContinuation { text += cell.text.isEmpty ? " " : cell.text }
                    end += 1
                }
            }
            var run = AttributedString(text)
            run.mergeAttributes(attributes(first, isCursor: cursor == index))
            out += run
            index = end
        }
        // The cursor past the end of what's written.
        if let cursor, cursor >= cells.count {
            var run = AttributedString(String(repeating: " ", count: cursor - cells.count))
            run.mergeAttributes(attributes(.blank, isCursor: false))
            out += run
            var block = AttributedString(" ")
            block.mergeAttributes(attributes(.blank, isCursor: true))
            out += block
        }
        return out
    }

    private func attributes(_ cell: Cell, isCursor: Bool) -> AttributeContainer {
        var container = AttributeContainer()
        let a = cell.attributes
        var foreground = theme.color(cell.foreground, foreground: true)
        var background = theme.color(cell.background, foreground: false)
        if cell.foreground == .defaultBackground { foreground = theme.background }
        if cell.background == .defaultForeground { background = theme.foreground }
        if a.reverse { swap(&foreground, &background) }
        if isCursor {
            background = theme.cursor
            foreground = theme.background
        }
        if a.conceal { foreground = background }
        container.font = font.font(bold: a.bold, italic: a.italic)
        container.foregroundColor = foreground
        if background != theme.background { container.backgroundColor = background }
        if a.underline != 0 { container.underlineStyle = .single }
        if a.strike { container.strikethroughStyle = .single }
        return container
    }
}
