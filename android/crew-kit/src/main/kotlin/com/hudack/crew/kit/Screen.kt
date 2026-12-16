package com.hudack.crew.kit

/**
 * One terminal, as crewd last described it: scrollback, then the screen.
 * Follows `snapshot` and `update` the way the desktop window does (src/session.cpp).
 */
class Screen {
    var rows: Int = 24
        private set
    var columns: Int = 80
        private set
    private var _screen: MutableList<Line> = MutableList(24) { List(80) { Cell.BLANK } }
    private var _scrollback: ArrayDeque<Line> = ArrayDeque()

    val screen: List<Line> get() = _screen
    val scrollback: List<Line> get() = _scrollback

    var cursorRow: Int = 0
        private set
    var cursorColumn: Int = 0
        private set
    var cursorVisible: Boolean = true
        private set
    /** The agent uses the alternate screen: a full-screen UI. */
    var alternateScreen: Boolean = false
        private set
    /** 0 none, 1 clicks, 2 drags, 3 all moves. */
    var mouseMode: Int = 0
        private set
    /** Whether a snapshot has arrived yet. */
    var hasContent: Boolean = false
        private set
    /** Increments on each applied snapshot or update. */
    var version: Int = 0
        private set

    /** Scrollback and screen together. */
    val lineCount: Int get() = _scrollback.size + rows

    /** Line [index] of scrollback and screen together. */
    fun line(index: Int): Line {
        if (index < _scrollback.size) return if (index >= 0) _scrollback[index] else emptyList()
        val row = index - _scrollback.size
        return if (row < rows) _screen[row] else emptyList()
    }

    /** All lines (scrollback + screen) as text, for tests and copying. */
    val text: String
        get() = (0 until lineCount).joinToString("\n") { Rows.text(line(it)) }

    val screenText: String
        get() = _screen.joinToString("\n") { Rows.text(it) }

    private fun setSize(rows: Int, columns: Int) {
        this.rows = maxOf(1, rows)
        this.columns = maxOf(1, columns)
        val blankRow = List(this.columns) { Cell.BLANK }
        _screen = MutableList(this.rows) { blankRow }
    }

    private fun applyCursor(message: CBOR) {
        val cur = message["cur"]
        cursorRow = cur[0].intValue
        cursorColumn = cur[1].intValue
        cursorVisible = cur[2].boolValue
        alternateScreen = message["alt"].boolValue
        mouseMode = message["mouse"].intValue
    }

    fun applySnapshot(message: CBOR) {
        val size = message["size"]
        setSize(size[0].intValue, size[1].intValue)
        _scrollback = ArrayDeque()
        for (encoded in message["sb"].arrayValue) {
            _scrollback.addLast(Rows.decode(encoded))
        }
        val incomingRows = message["rows"].arrayValue
        for (row in 0 until minOf(rows, incomingRows.size)) {
            _screen[row] = Rows.decode(incomingRows[row], columns)
        }
        applyCursor(message)
        hasContent = true
        version++
    }

    /**
     * Applies an update. Returns false if scrollback count is out of step with crewd,
     * signaling that the terminal should be attached again for a fresh snapshot.
     */
    fun applyUpdate(message: CBOR): Boolean {
        if (!hasContent) return true
        if (message.containsKey("size")) {
            val size = message["size"]
            setSize(size[0].intValue, size[1].intValue)
        }
        for (what in message["lines"].arrayValue) {
            when {
                what.isArray -> {
                    _scrollback.addLast(Rows.decode(what))
                    while (_scrollback.size > SCROLLBACK_LIMIT) {
                        _scrollback.removeFirst()
                    }
                }
                what.longOrNull == -1L -> {
                    if (_scrollback.isNotEmpty()) _scrollback.removeLast()
                }
                else -> _scrollback.clear()
            }
        }
        for (entry in message["rows"].arrayValue) {
            val row = entry[0].intValue
            if (row in 0 until rows) {
                _screen[row] = Rows.decode(entry[1], columns)
            }
        }
        applyCursor(message)
        version++
        if (message.containsKey("sb") && message["sb"].intValue != _scrollback.size) {
            return false
        }
        return true
    }

    companion object {
        /** Lines kept above the screen, as crewd keeps them. */
        const val SCROLLBACK_LIMIT = 10_000
    }
}
