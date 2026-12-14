import CoreText
import CrewKit
import SwiftUI
import UIKit

/// Font metrics for the terminal: a cell's width and a line's height, and
/// the four faces it draws with.
final class TerminalFont {
    let size: CGFloat
    let regular: CTFont
    let bold: CTFont
    let italic: CTFont
    let boldItalic: CTFont
    let cellWidth: CGFloat
    let lineHeight: CGFloat
    /// From a line's top to its baseline.
    let baseline: CGFloat

    init(size: CGFloat) {
        self.size = size
        let regular = UIFont.monospacedSystemFont(ofSize: size, weight: .regular)
        let bold = UIFont.monospacedSystemFont(ofSize: size, weight: .bold)
        func italic(_ font: UIFont) -> UIFont {
            guard let descriptor = font.fontDescriptor.withSymbolicTraits(font.fontDescriptor.symbolicTraits.union(.traitItalic))
            else { return font }
            return UIFont(descriptor: descriptor, size: size)
        }
        self.regular = regular as CTFont
        self.bold = bold as CTFont
        self.italic = italic(regular) as CTFont
        self.boldItalic = italic(bold) as CTFont
        cellWidth = ("M" as NSString).size(withAttributes: [.font: regular]).width
        lineHeight = ceil(regular.lineHeight)
        baseline = ((lineHeight - regular.lineHeight) / 2 + regular.ascender).rounded()
    }

    func face(bold: Bool, italic: Bool) -> CTFont {
        bold ? (italic ? boldItalic : self.bold) : (italic ? self.italic : regular)
    }

    /// The terminal size that fits `space`.
    func grid(for space: CGSize) -> (rows: Int, columns: Int) {
        let columns = max(10, Int((space.width - 2 * TerminalView.margin) / cellWidth))
        let rows = max(2, Int(space.height / lineHeight))
        return (rows, columns)
    }
}

/// An agent's terminal: scrollback above, the screen at the bottom. It
/// follows the bottom unless you scroll up; tap it to type.
struct TerminalView: View {
    static let margin: CGFloat = 4

    let host: HostModel
    let id: String
    /// Typing went to the terminal, or stopped.
    var onTyping: (Bool) -> Void = { _ in }
    /// The strip's message button.
    var onMessage: () -> Void = {}
    /// Bumped to take the keyboard.
    var typeRequest = 0

    @Environment(ConfigModel.self) private var config
    @Environment(\.colorScheme) private var colorScheme
    @State private var following = true
    @State private var jump = 0
    @State private var loaded = false

    var body: some View {
        // Screen changes go straight to the terminal, not through here.
        TerminalSurfaceView(
            host: host, id: id, theme: .of(colorScheme), fontSize: config.fontSize,
            jump: jump, typeRequest: typeRequest,
            onFollowing: { following = $0 },
            onLoaded: { loaded = true },
            onZoom: { scale in config.fontSize = min(22, max(8, (config.fontSize * scale).rounded())) },
            onTyping: onTyping, onMessage: onMessage)
            .overlay(alignment: .bottomTrailing) {
                if !following {
                    Button {
                        jump += 1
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
                if !loaded {
                    ProgressView()
                }
            }
            .background(Color(uiColor: TerminalTheme.of(colorScheme).background))
            .onDisappear { host.detach(id) }
    }
}

/// The UIKit terminal, for SwiftUI.
private struct TerminalSurfaceView: UIViewRepresentable {
    let host: HostModel
    let id: String
    let theme: TerminalTheme
    let fontSize: Double
    let jump: Int
    let typeRequest: Int
    let onFollowing: (Bool) -> Void
    let onLoaded: () -> Void
    let onZoom: (CGFloat) -> Void
    let onTyping: (Bool) -> Void
    let onMessage: () -> Void

    final class Coordinator {
        var host: HostModel?
        var id = ""
        var jump = 0
        var typeRequest = 0
        var resize: Task<Void, Never>?
        var attached = false
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> TerminalSurface {
        let surface = TerminalSurface()
        let coordinator = context.coordinator
        coordinator.host = host
        coordinator.id = id
        coordinator.jump = jump
        coordinator.typeRequest = typeRequest
        let host = host, id = id
        surface.screenOf = { host.screen(id) }
        host.watchScreen(id) { [weak surface] in surface?.screenChanged() }
        return surface
    }

    func updateUIView(_ surface: TerminalSurface, context: Context) {
        let coordinator = context.coordinator
        let host = host, id = id
        surface.onGrid = { rows, columns in
            // Attaches at once the first time, then once the size settles:
            // rotating or the keyboard opening shouldn't send a storm of
            // resizes.
            coordinator.resize?.cancel()
            if !coordinator.attached {
                coordinator.attached = true
                host.attach(id, rows: rows, columns: columns)
                return
            }
            coordinator.resize = Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(250))
                guard !Task.isCancelled else { return }
                host.attach(id, rows: rows, columns: columns)
            }
        }
        surface.onKey = { key, modifiers in host.key(id, key, modifiers) }
        surface.onCharacter = { scalar, modifiers in host.character(id, scalar, modifiers) }
        // These change SwiftUI state, which mustn't happen mid-update.
        let onFollowing = onFollowing, onTyping = onTyping
        surface.onFollowing = { value in DispatchQueue.main.async { onFollowing(value) } }
        surface.onTyping = { value in DispatchQueue.main.async { onTyping(value) } }
        let onLoaded = onLoaded
        surface.onLoaded = { DispatchQueue.main.async { onLoaded() } }
        surface.onZoom = onZoom
        surface.onMessage = onMessage
        surface.configure(theme: theme, fontSize: CGFloat(fontSize))
        if jump != coordinator.jump {
            coordinator.jump = jump
            surface.scrollToBottom(animated: true)
        }
        if typeRequest != coordinator.typeRequest {
            coordinator.typeRequest = typeRequest
            DispatchQueue.main.async { surface.becomeFirstResponder() }
        }
    }

    static func dismantleUIView(_ surface: TerminalSurface, coordinator: Coordinator) {
        coordinator.resize?.cancel()
        coordinator.host?.watchScreen(coordinator.id, nil)
        surface.resignFirstResponder()
    }
}

/// Scrolls through the terminal's lines and takes the keyboard. Each line in
/// view is a view of its own, placed where the line is: scrolling only moves
/// them, and a line that changes redraws just itself.
final class TerminalSurface: UIScrollView, UIKeyInput {
    var onGrid: ((Int, Int) -> Void)?
    var onKey: ((Key, Modifiers) -> Void)?
    var onCharacter: ((Unicode.Scalar, Modifiers) -> Void)?
    var onFollowing: ((Bool) -> Void)?
    var onLoaded: (() -> Void)?
    /// Where the screen is: the connection may make a new one.
    var screenOf: () -> Screen? = { nil }
    var onZoom: ((CGFloat) -> Void)?
    var onTyping: ((Bool) -> Void)?
    var onMessage: (() -> Void)?

    private var screen: Screen?
    private var theme = TerminalTheme.latte
    private var font = TerminalFont(size: 13)
    /// The views of the lines in view, by line, and ones not in use.
    private var lineViews: [Int: LineView] = [:]
    private var spare: [LineView] = []
    private lazy var strip = KeyStrip(surface: self)
    private var grid: (rows: Int, columns: Int)?
    private var following = true
    private var lineCount = 0
    private var styled = false
    private var loaded = false

    /// Ctrl from the strip: the next key typed goes with it.
    var controlArmed = false {
        didSet { strip.controlArmed = controlArmed }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        contentInsetAdjustmentBehavior = .never
        alwaysBounceVertical = true
        showsHorizontalScrollIndicator = false
        keyboardDismissMode = .interactive
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped)))
        addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(pinched(_:))))
        isAccessibilityElement = true
        accessibilityLabel = "Terminal"
        accessibilityTraits = .allowsDirectInteraction
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    func configure(theme: TerminalTheme, fontSize: CGFloat) {
        guard !styled || self.theme != theme || font.size != fontSize else { return }
        styled = true
        self.theme = theme
        if font.size != fontSize { font = TerminalFont(size: fontSize) }
        // Every line is laid out again.
        for view in lineViews.values {
            view.painted = nil
        }
        backgroundColor = theme.background
        indicatorStyle = theme == .mocha ? .white : .black
        setNeedsLayout()
        screenChanged()
    }

    /// The screen changed: catch up with it.
    func screenChanged() {
        screen = screenOf()
        if !loaded, screen?.hasContent == true {
            loaded = true
            onLoaded?()
        }
        refresh()
    }

    /// The screen changed: size the content to its lines, keep to the
    /// bottom if that's where it was, and draw.
    private func refresh() {
        let count = screen?.lineCount ?? 0
        let height = CGFloat(count) * font.lineHeight
        if count != lineCount || contentSize.height != height || contentSize.width != bounds.width {
            lineCount = count
            contentSize = CGSize(width: bounds.width, height: height)
            // Short of a screenful, the lines sit at the bottom.
            contentInset.top = max(0, bounds.height - height)
        }
        if following { scrollToBottom(animated: false) }
        placeLines()
    }

    /// Puts a view at each line in view, and has the ones whose line
    /// changed draw it again.
    private func placeLines() {
        let height = font.lineHeight
        var range: ClosedRange<Int>?
        if let screen, screen.lineCount > 0, bounds.height > 0 {
            let first = max(0, Int(floor(contentOffset.y / height)))
            let last = min(screen.lineCount - 1, Int(floor((contentOffset.y + bounds.height) / height)))
            if first <= last { range = first...last }
        }
        for (index, view) in lineViews where range?.contains(index) != true {
            view.isHidden = true
            view.painted = nil
            view.checked = nil
            spare.append(view)
            lineViews[index] = nil
        }
        guard let screen, let range else { return }
        let cursorLine = screen.scrollback.count + screen.cursorRow
        for index in range {
            let view: LineView
            if let existing = lineViews[index] {
                view = existing
            } else {
                view = spare.popLast() ?? {
                    let made = LineView()
                    // Under the scroll indicators.
                    insertSubview(made, at: 0)
                    return made
                }()
                view.isHidden = false
                lineViews[index] = view
            }
            let frame = CGRect(x: 0, y: CGFloat(index) * height, width: bounds.width, height: height)
            if view.frame != frame { view.frame = frame }
            if view.backgroundColor != theme.background { view.backgroundColor = theme.background }
            view.font = font
            // Scrolling alone doesn't change a line.
            let seen = (ObjectIdentifier(screen), screen.version)
            if view.painted != nil, let checked = view.checked, checked == seen { continue }
            view.checked = seen
            let cells = screen.line(index)
            let cursor = screen.cursorVisible && index == cursorLine ? screen.cursorColumn : nil
            if let painted = view.painted, painted.cells == cells, painted.cursor == cursor { continue }
            view.painted = PaintedLine(cells: cells, cursor: cursor, theme: theme, font: font)
        }
    }

    func scrollToBottom(animated: Bool) {
        let bottom = max(-contentInset.top, contentSize.height - bounds.height)
        if contentOffset.y != bottom { setContentOffset(CGPoint(x: 0, y: bottom), animated: animated) }
        if !following {
            following = true
            onFollowing?(true)
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if bounds.width > 0, bounds.height > 0 {
            let fits = font.grid(for: bounds.size)
            if grid == nil || grid! != fits {
                grid = fits
                onGrid?(fits.rows, fits.columns)
            }
            if contentSize.width != bounds.width || contentInset.top != max(0, bounds.height - contentSize.height) {
                refresh()
            }
        }
        placeLines()

        let bottom = max(-contentInset.top, contentSize.height - bounds.height)
        let atBottom = contentOffset.y >= bottom - font.lineHeight / 2
        // Only scrolling by hand lets go of the bottom.
        if atBottom != following, isTracking || isDecelerating || atBottom {
            following = atBottom
            onFollowing?(atBottom)
        }
    }

    @objc private func tapped() {
        if !isFirstResponder { becomeFirstResponder() }
    }

    @objc private func pinched(_ pinch: UIPinchGestureRecognizer) {
        if pinch.state == .ended { onZoom?(pinch.scale) }
    }

    override var accessibilityValue: String? {
        get { screen?.screenText }
        set {}
    }

    // MARK: The keyboard

    override var canBecomeFirstResponder: Bool { true }
    override var inputAccessoryView: UIView? { strip }

    @discardableResult
    override func becomeFirstResponder() -> Bool {
        let became = super.becomeFirstResponder()
        if became { onTyping?(true) }
        return became
    }

    @discardableResult
    override func resignFirstResponder() -> Bool {
        let resigned = super.resignFirstResponder()
        if resigned {
            controlArmed = false
            onTyping?(false)
        }
        return resigned
    }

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

    func insertText(_ text: String) {
        for scalar in text.unicodeScalars {
            if scalar == "\n" || scalar == "\r" {
                send(.enter)
            } else if controlArmed {
                controlArmed = false
                onCharacter?(scalar, .control)
            } else {
                onCharacter?(scalar, [])
            }
        }
    }

    func deleteBackward() { send(.backspace) }

    func send(_ key: Key, _ modifiers: Modifiers = []) {
        var modifiers = modifiers
        if controlArmed {
            controlArmed = false
            modifiers.insert(.control)
        }
        onKey?(key, modifiers)
    }

    func character(_ scalar: Unicode.Scalar, _ modifiers: Modifiers) { onCharacter?(scalar, modifiers) }

    func message() {
        resignFirstResponder()
        onMessage?()
    }

    // A hardware keyboard: what UIKeyInput doesn't see.
    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        var handled = false
        for press in presses {
            guard let key = press.key else { continue }
            var modifiers: Modifiers = []
            if key.modifierFlags.contains(.shift) { modifiers.insert(.shift) }
            if key.modifierFlags.contains(.alternate) { modifiers.insert(.alt) }
            if key.modifierFlags.contains(.control) { modifiers.insert(.control) }
            if let special = KeyStrip.hardwareKeys[key.keyCode] {
                onKey?(special, modifiers)
                handled = true
            } else if modifiers.contains(.control) || modifiers.contains(.alt),
                      let scalar = key.charactersIgnoringModifiers.unicodeScalars.first {
                onCharacter?(scalar, modifiers)
                handled = true
            }
        }
        if !handled { super.pressesBegan(presses, with: event) }
    }
}

/// One line of the terminal, drawn whole whenever it changes.
private final class LineView: UIView {
    var font = TerminalFont(size: 13)
    /// The screen, and its version, this line was last checked against.
    var checked: (ObjectIdentifier, Int)?
    var painted: PaintedLine? {
        didSet { setNeedsDisplay() }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = true
        isUserInteractionEnabled = false
        contentMode = .redraw
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func draw(_ rect: CGRect) {
        guard let context = UIGraphicsGetCurrentContext() else { return }
        context.setFillColor((backgroundColor ?? .black).cgColor)
        context.fill(bounds)
        painted?.draw(in: context, x: TerminalView.margin, y: 0, font: font)
    }
}

/// One line, ready to draw: its backgrounds, its glyphs on the grid, and
/// its underlines and strikes.
private struct PaintedLine {
    struct Glyphs {
        var font: CTFont
        var color: CGColor
        var glyphs: [CGGlyph]
        var positions: [CGPoint]
    }

    struct Span {
        var from: Int
        var to: Int
        var color: CGColor
    }

    let cells: Line
    let cursor: Int?
    private var backgrounds: [Span] = []
    private var underlines: [Span] = []
    private var strikes: [Span] = []
    private var glyphs: [Glyphs] = []

    init(cells: Line, cursor: Int?, theme: TerminalTheme, font: TerminalFont) {
        self.cells = cells
        self.cursor = cursor

        var index = 0
        while index < cells.count {
            let first = cells[index]
            if first.isContinuation {
                index += 1
                continue
            }
            // A run of cells that look alike; the cursor's cell, and a wide
            // character, are runs of their own.
            var end = index + 1
            if cursor != index && first.width < 2 {
                while end < cells.count, end != cursor, cells[end].width < 2,
                      cells[end].isContinuation || cells[end].looksLike(first) {
                    end += 1
                }
            } else if first.width == 2 {
                end = min(cells.count, index + 2)
            }
            add(cells[index..<end], from: index, look: first, isCursor: cursor == index, theme: theme, font: font)
            index = end
        }
        // The cursor past the end of what's written.
        if let cursor, cursor >= cells.count {
            backgrounds.append(Span(from: cursor, to: cursor + 1, color: theme.cursor.cgColor))
        }
    }

    private mutating func add(_ run: ArraySlice<Cell>, from column: Int, look: Cell, isCursor: Bool,
                              theme: TerminalTheme, font: TerminalFont) {
        let a = look.attributes
        var foreground = theme.color(look.foreground)
        var background = theme.color(look.background)
        if look.foreground == .defaultBackground { foreground = theme.background }
        if look.background == .defaultForeground { background = theme.foreground }
        if a.reverse { swap(&foreground, &background) }
        if isCursor {
            background = theme.cursor
            foreground = theme.background
        }
        let to = column + run.count
        if background != theme.background {
            backgrounds.append(Span(from: column, to: to, color: background.cgColor))
        }
        if a.conceal { return }
        if a.underline != 0 { underlines.append(Span(from: column, to: to, color: foreground.cgColor)) }
        if a.strike { strikes.append(Span(from: column, to: to, color: foreground.cgColor)) }

        // The text, and for each UTF-16 unit of it, the column it's in.
        var text = ""
        var columnOf: [Int] = []
        for (offset, cell) in run.enumerated() where !cell.isContinuation && !cell.text.isEmpty {
            text += cell.text
            columnOf += Array(repeating: column + offset, count: cell.text.utf16.count)
        }
        guard !text.isEmpty else { return }

        let face = font.face(bold: a.bold, italic: a.italic)
        let attributed = NSAttributedString(string: text, attributes: [
            NSAttributedString.Key(kCTFontAttributeName as String): face,
        ])
        let line = CTLineCreateWithAttributedString(attributed)
        let color = foreground.cgColor
        for run in CTLineGetGlyphRuns(line) as! [CTRun] {
            let count = CTRunGetGlyphCount(run)
            guard count > 0 else { continue }
            let attributes = CTRunGetAttributes(run) as NSDictionary
            let runFont = attributes[kCTFontAttributeName as String].map { $0 as! CTFont } ?? face
            var ids = [CGGlyph](repeating: 0, count: count)
            var positions = [CGPoint](repeating: .zero, count: count)
            var indices = [CFIndex](repeating: 0, count: count)
            CTRunGetGlyphs(run, CFRange(location: 0, length: count), &ids)
            CTRunGetPositions(run, CFRange(location: 0, length: count), &positions)
            CTRunGetStringIndices(run, CFRange(location: 0, length: count), &indices)
            // Each glyph goes to its cell's column; marks that share a cell
            // keep their offset from the cell's first glyph.
            var cellStart: [Int: CGFloat] = [:]
            for i in 0..<count {
                let at = columnOf[min(max(0, indices[i]), columnOf.count - 1)]
                let start = cellStart[at] ?? positions[i].x
                cellStart[at] = start
                positions[i] = CGPoint(x: CGFloat(at) * font.cellWidth + positions[i].x - start, y: 0)
            }
            glyphs.append(Glyphs(font: runFont, color: color, glyphs: ids, positions: positions))
        }
    }

    func draw(in context: CGContext, x: CGFloat, y: CGFloat, font: TerminalFont) {
        let width = font.cellWidth
        let height = font.lineHeight
        for span in backgrounds {
            context.setFillColor(span.color)
            context.fill(CGRect(x: x + CGFloat(span.from) * width, y: y, width: CGFloat(span.to - span.from) * width,
                                height: height))
        }
        let thickness = max(1, (font.size / 14).rounded())
        for span in underlines {
            context.setFillColor(span.color)
            context.fill(CGRect(x: x + CGFloat(span.from) * width, y: y + font.baseline + thickness,
                                width: CGFloat(span.to - span.from) * width, height: thickness))
        }
        guard !glyphs.isEmpty else { return drawStrikes(in: context, x: x, y: y, font: font) }
        context.saveGState()
        context.translateBy(x: x, y: y + font.baseline)
        context.scaleBy(x: 1, y: -1)
        context.textMatrix = .identity
        for run in glyphs {
            context.setFillColor(run.color)
            run.positions.withUnsafeBufferPointer { positions in
                run.glyphs.withUnsafeBufferPointer { ids in
                    CTFontDrawGlyphs(run.font, ids.baseAddress!, positions.baseAddress!, run.glyphs.count, context)
                }
            }
        }
        context.restoreGState()
        drawStrikes(in: context, x: x, y: y, font: font)
    }

    private func drawStrikes(in context: CGContext, x: CGFloat, y: CGFloat, font: TerminalFont) {
        let thickness = max(1, (font.size / 14).rounded())
        for span in strikes {
            context.setFillColor(span.color)
            context.fill(CGRect(x: x + CGFloat(span.from) * font.cellWidth, y: y + font.lineHeight / 2,
                                width: CGFloat(span.to - span.from) * font.cellWidth, height: thickness))
        }
    }
}
