package com.hudack.crew.kit

/** A terminal color, as crewd sends it (docs/protocol.md, "Row"). */
sealed class TermColor {
    data object DefaultForeground : TermColor()
    data object DefaultBackground : TermColor()
    /** 0–15 are the theme's; 16–255 the xterm palette. */
    data class Indexed(val index: Int) : TermColor()
    data class Rgb(val r: Int, val g: Int, val b: Int) : TermColor()

    companion object {
        fun fromPacked(value: Long): TermColor {
            val type = ((value ushr 24) and 0xff).toInt()
            return when {
                (type and 0x02) != 0 -> DefaultForeground
                (type and 0x04) != 0 -> DefaultBackground
                (type and 0x01) != 0 -> Indexed((value and 0xff).toInt())
                else -> Rgb(
                    ((value ushr 16) and 0xff).toInt(),
                    ((value ushr 8) and 0xff).toInt(),
                    (value and 0xff).toInt(),
                )
            }
        }

        private val BASE_16 = arrayOf(
            Triple(0, 0, 0), Triple(205, 0, 0), Triple(0, 205, 0), Triple(205, 205, 0),
            Triple(0, 0, 238), Triple(205, 0, 205), Triple(0, 205, 205), Triple(229, 229, 229),
            Triple(127, 127, 127), Triple(255, 0, 0), Triple(0, 255, 0), Triple(255, 255, 0),
            Triple(92, 92, 255), Triple(255, 0, 255), Triple(0, 255, 255), Triple(255, 255, 255),
        )

        private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

        /** The color of xterm's palette at [index] (0–255). */
        fun xterm(index: Int): Triple<Int, Int, Int> {
            val i = index and 0xff
            return when {
                i < 16 -> BASE_16[i]
                i < 232 -> {
                    val n = i - 16
                    Triple(CUBE_LEVELS[n / 36], CUBE_LEVELS[(n / 6) % 6], CUBE_LEVELS[n % 6])
                }
                else -> {
                    val gray = 8 + (i - 232) * 10
                    Triple(gray, gray, gray)
                }
            }
        }
    }
}

/** A cell's attributes, packed as crewd packs them. */
@JvmInline
value class CellAttributes(val raw: Int = 0) {
    val bold: Boolean get() = (raw and 1) != 0
    /** 0 none, 1 single, 2 double, 3 curly. */
    val underline: Int get() = (raw ushr 1) and 3
    val italic: Boolean get() = ((raw ushr 3) and 1) != 0
    val blink: Boolean get() = ((raw ushr 4) and 1) != 0
    val reverse: Boolean get() = ((raw ushr 5) and 1) != 0
    val conceal: Boolean get() = ((raw ushr 6) and 1) != 0
    val strike: Boolean get() = ((raw ushr 7) and 1) != 0
}

data class Cell(
    /** The character and its combining marks; empty for a blank cell. */
    val text: String = "",
    val attributes: CellAttributes = CellAttributes(0),
    val foreground: TermColor = TermColor.DefaultForeground,
    val background: TermColor = TermColor.DefaultBackground,
    /** 1, or 2 for a wide character. 0 is the right half of a wide character. */
    val width: Int = 1,
) {
    val isContinuation: Boolean get() = width == 0

    /** Same look, so neighbors can be drawn as one run. */
    fun looksLike(other: Cell): Boolean =
        attributes == other.attributes && foreground == other.foreground && background == other.background

    companion object {
        val BLANK = Cell()
    }
}

typealias Line = List<Cell>

object Rows {
    /** Decodes a Row (a list of runs) into cells, padded with blanks to [columns]. */
    fun decode(row: CBOR, columns: Int = 0): Line {
        val cells = ArrayList<Cell>(maxOf(columns, 16))
        for (run in row.arrayValue) {
            val attrs = CellAttributes((run[0].longOrNull ?: 0L).toInt())
            val fg = TermColor.fromPacked(run[1].longOrNull ?: (0x02L shl 24))
            val bg = TermColor.fromPacked(run[2].longOrNull ?: (0x04L shl 24))
            val width = if (run[3].intValue >= 2) 2 else 1
            val text = run[4].stringValue

            fun add(cellText: String) {
                val cell = Cell(cellText, attrs, fg, bg, width)
                cells.add(cell)
                if (width == 2) {
                    cells.add(cell.copy(text = "", width = 0))
                }
            }

            if (run[5].boolValue) {
                add(text)
                continue
            }

            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                val cellText = if (cp == ' '.code) "" else String(Character.toChars(cp))
                add(cellText)
                i += charCount
            }
        }
        while (cells.size < columns) {
            cells.add(Cell.BLANK)
        }
        return cells
    }

    /** The text of a line, without trailing blanks. */
    fun text(line: Line): String {
        val sb = StringBuilder()
        for (cell in line) {
            if (!cell.isContinuation) {
                sb.append(cell.text.ifEmpty { " " })
            }
        }
        var end = sb.length
        while (end > 0 && sb[end - 1] == ' ') end--
        return sb.substring(0, end)
    }
}
