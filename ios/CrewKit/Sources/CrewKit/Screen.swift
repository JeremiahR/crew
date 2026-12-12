/// One terminal, as crewd last described it: scrollback, then the screen.
/// It follows `snapshot` and `update` the way the window's Session does
/// (src/session.cpp).
public final class Screen {
    /// Lines kept above the screen, as crewd keeps them.
    public static let scrollbackLimit = 10_000

    public private(set) var rows = 24
    public private(set) var columns = 80
    public private(set) var screen: [Line]
    public private(set) var scrollback: [Line] = []
    public private(set) var cursorRow = 0
    public private(set) var cursorColumn = 0
    public private(set) var cursorVisible = true
    /// The agent uses the alternate screen: a full-screen UI.
    public private(set) var alternateScreen = false
    /// 0 none, 1 clicks, 2 drags, 3 all moves.
    public private(set) var mouseMode = 0
    /// Whether a snapshot has come yet.
    public private(set) var hasContent = false
    /// Goes up by one each time anything changes.
    public private(set) var version = 0

    public init() {
        screen = Array(repeating: Line(repeating: .blank, count: 80), count: 24)
    }

    /// Scrollback and screen together.
    public var lineCount: Int { scrollback.count + rows }

    /// Line `index` of scrollback and screen together.
    public func line(_ index: Int) -> Line {
        if index < scrollback.count { return index >= 0 ? scrollback[index] : [] }
        let row = index - scrollback.count
        return row < rows ? screen[row] : []
    }

    /// All of it as text, one line each, for tests and for copying.
    public var text: String {
        (0..<lineCount).map { Rows.text(line($0)) }.joined(separator: "\n")
    }

    public var screenText: String {
        screen.map(Rows.text).joined(separator: "\n")
    }

    private func setSize(rows: Int, columns: Int) {
        self.rows = max(1, rows)
        self.columns = max(1, columns)
        screen = Array(repeating: Line(repeating: .blank, count: self.columns), count: self.rows)
    }

    private func applyCursor(_ message: CBOR) {
        let cursor = message["cur"]
        cursorRow = cursor[0].intValue
        cursorColumn = cursor[1].intValue
        cursorVisible = cursor[2].bool
        alternateScreen = message["alt"].bool
        mouseMode = message["mouse"].intValue
    }

    public func apply(snapshot message: CBOR) {
        let size = message["size"]
        setSize(rows: size[0].intValue, columns: size[1].intValue)
        scrollback = message["sb"].array.map { Rows.decode($0) }
        for (row, encoded) in message["rows"].array.prefix(rows).enumerated() {
            screen[row] = Rows.decode(encoded, columns: columns)
        }
        applyCursor(message)
        hasContent = true
        version += 1
    }

    /// Applies an update. False means this is out of step with crewd, and
    /// the terminal should be attached again for a fresh snapshot.
    @discardableResult
    public func apply(update message: CBOR) -> Bool {
        guard hasContent else { return true }
        if message.contains("size") {
            let size = message["size"]
            setSize(rows: size[0].intValue, columns: size[1].intValue)
        }
        for what in message["lines"].array {
            if what.isArray {
                scrollback.append(Rows.decode(what))
                if scrollback.count > Screen.scrollbackLimit {
                    scrollback.removeFirst(scrollback.count - Screen.scrollbackLimit)
                }
            } else if what.int == -1 {
                if !scrollback.isEmpty { scrollback.removeLast() }
            } else {
                scrollback.removeAll()
            }
        }
        for entry in message["rows"].array {
            let row = entry[0].intValue
            if row >= 0 && row < rows {
                screen[row] = Rows.decode(entry[1], columns: columns)
            }
        }
        applyCursor(message)
        version += 1
        if message.contains("sb"), message["sb"].intValue != scrollback.count {
            return false
        }
        return true
    }
}
