/// A terminal color, as crewd sends it (docs/protocol.md, "Row").
public enum TermColor: Hashable, Sendable {
    case defaultForeground
    case defaultBackground
    /// 0–15 are the theme's; 16–255 the xterm palette.
    case indexed(UInt8)
    case rgb(UInt8, UInt8, UInt8)

    public init(packed value: Int64) {
        let type = UInt8(truncatingIfNeeded: value >> 24)
        if type & 0x02 != 0 {
            self = .defaultForeground
        } else if type & 0x04 != 0 {
            self = .defaultBackground
        } else if type & 0x01 != 0 {
            self = .indexed(UInt8(truncatingIfNeeded: value))
        } else {
            self = .rgb(UInt8(truncatingIfNeeded: value >> 16), UInt8(truncatingIfNeeded: value >> 8), UInt8(truncatingIfNeeded: value))
        }
    }

    /// The color of xterm's palette at `index`, for 16–255. (0–15 are the
    /// theme's; this gives xterm's own for them.)
    public static func xterm(_ index: UInt8) -> (UInt8, UInt8, UInt8) {
        let i = Int(index)
        switch i {
        case 0..<16:
            let base: [(UInt8, UInt8, UInt8)] = [
                (0, 0, 0), (205, 0, 0), (0, 205, 0), (205, 205, 0), (0, 0, 238), (205, 0, 205), (0, 205, 205), (229, 229, 229),
                (127, 127, 127), (255, 0, 0), (0, 255, 0), (255, 255, 0), (92, 92, 255), (255, 0, 255), (0, 255, 255), (255, 255, 255),
            ]
            return base[i]
        case 16..<232:
            let levels: [UInt8] = [0, 95, 135, 175, 215, 255]
            let n = i - 16
            return (levels[n / 36], levels[n / 6 % 6], levels[n % 6])
        default:
            let gray = UInt8(8 + (i - 232) * 10)
            return (gray, gray, gray)
        }
    }
}

/// A cell's attributes, packed as crewd packs them.
public struct CellAttributes: Hashable, Sendable {
    public var raw: UInt32

    public init(raw: UInt32 = 0) { self.raw = raw }

    public var bold: Bool { raw & 1 != 0 }
    /// 0 none, 1 single, 2 double, 3 curly.
    public var underline: Int { Int(raw >> 1 & 3) }
    public var italic: Bool { raw >> 3 & 1 != 0 }
    public var blink: Bool { raw >> 4 & 1 != 0 }
    public var reverse: Bool { raw >> 5 & 1 != 0 }
    public var conceal: Bool { raw >> 6 & 1 != 0 }
    public var strike: Bool { raw >> 7 & 1 != 0 }
}

public struct Cell: Hashable, Sendable {
    /// The character and its combining marks; empty for a blank cell.
    public var text: String
    public var attributes: CellAttributes
    public var foreground: TermColor
    public var background: TermColor
    /// 1, or 2 for a wide character. 0 is the right half of a wide character,
    /// which holds nothing of its own.
    public var width: UInt8

    public init(text: String = "", attributes: CellAttributes = .init(), foreground: TermColor = .defaultForeground,
                background: TermColor = .defaultBackground, width: UInt8 = 1) {
        self.text = text
        self.attributes = attributes
        self.foreground = foreground
        self.background = background
        self.width = width
    }

    public static let blank = Cell()

    public var isContinuation: Bool { width == 0 }

    /// Same look, so neighbors can be drawn as one run.
    public func looksLike(_ other: Cell) -> Bool {
        attributes == other.attributes && foreground == other.foreground && background == other.background
    }
}

public typealias Line = [Cell]

public enum Rows {
    /// Decodes a Row (a list of runs) into cells, padded with blanks to
    /// `columns`.
    public static func decode(_ row: CBOR, columns: Int = 0) -> Line {
        var cells: Line = []
        cells.reserveCapacity(max(columns, 16))
        for run in row.array {
            var cell = Cell()
            cell.attributes = CellAttributes(raw: UInt32(truncatingIfNeeded: run[0].int ?? 0))
            cell.foreground = TermColor(packed: run[1].int ?? 0x02 << 24)
            cell.background = TermColor(packed: run[2].int ?? 0x04 << 24)
            cell.width = run[3].intValue >= 2 ? 2 : 1
            let text = run[4].string
            func add(_ cell: Cell) {
                cells.append(cell)
                if cell.width == 2 {
                    var half = cell
                    half.text = ""
                    half.width = 0
                    cells.append(half)
                }
            }
            if run[5].bool {
                cell.text = text
                add(cell)
                continue
            }
            for scalar in text.unicodeScalars {
                cell.text = scalar == " " ? "" : String(scalar)
                add(cell)
            }
        }
        while cells.count < columns { cells.append(.blank) }
        return cells
    }

    /// The text of a line, without the blanks at its end.
    public static func text(_ line: Line) -> String {
        var text = ""
        for cell in line where !cell.isContinuation {
            text += cell.text.isEmpty ? " " : cell.text
        }
        while text.hasSuffix(" ") { text.removeLast() }
        return text
    }
}
