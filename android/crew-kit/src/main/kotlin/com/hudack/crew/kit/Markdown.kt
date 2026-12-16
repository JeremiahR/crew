package com.hudack.crew.kit

import java.net.URI

/** A single inline run parsed from Markdown. */
sealed class MarkdownInline {
    data class Text(val value: String) : MarkdownInline()
    data class Bold(val children: List<MarkdownInline>) : MarkdownInline()
    data class Italic(val children: List<MarkdownInline>) : MarkdownInline()
    data class BoldItalic(val children: List<MarkdownInline>) : MarkdownInline()
    data class Strikethrough(val children: List<MarkdownInline>) : MarkdownInline()
    data class Code(val code: String) : MarkdownInline()
    data class Link(val label: List<MarkdownInline>, val url: String) : MarkdownInline()
    data object LineBreak : MarkdownInline()
}

/** One item inside a Markdown list block, with normalized nesting level (`0..4`). */
data class MarkdownListItem(
    val indent: Int,
    val ordered: Boolean,
    val marker: String,
    val inlines: List<MarkdownInline>,
)

/** A block-level Markdown element rendered in the Supervisor stream. */
sealed class MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock()
    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock()
    data class BulletList(val items: List<MarkdownListItem>) : MarkdownBlock()
    data class Code(val language: String, val code: String) : MarkdownBlock()
    data class Blockquote(val inlines: List<MarkdownInline>) : MarkdownBlock()
    data class Table(val headers: List<List<MarkdownInline>>, val rows: List<List<List<MarkdownInline>>>) : MarkdownBlock()
    data object Rule : MarkdownBlock()
}

/**
 * Pure-Kotlin Markdown block and inline parser matching `ios/CrewKit/Sources/CrewKit/Markdown.swift`
 * and `src/markdown.cpp`.
 */
object MarkdownParser {
    private val safeSchemes = setOf("http", "https", "file", "mailto")

    fun safeUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        return if (scheme in safeSchemes) trimmed else null
    }

    fun parseInline(text: String): List<MarkdownInline> {
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
        return parseInlineRange(normalized.toCharArray(), 0)
    }

    fun parseBlocks(text: String): List<MarkdownBlock> {
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split('\n')
        val blocks = ArrayList<MarkdownBlock>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            if (line.trim().isEmpty()) {
                i++
                continue
            }

            // 1. Fenced code block (``` or ~~~), resilient to unclosed streaming fences.
            val fence = matchFenceStart(line)
            if (fence != null) {
                i++
                val codeLines = ArrayList<String>()
                while (i < lines.size && !matchFenceEnd(lines[i], fence.char, fence.count)) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size) i++
                blocks.add(MarkdownBlock.Code(language = fence.lang, code = codeLines.joinToString("\n")))
                continue
            }

            // 2. Heading.
            val heading = matchHeading(line)
            if (heading != null) {
                blocks.add(MarkdownBlock.Heading(level = heading.first, inlines = parseInline(heading.second)))
                i++
                continue
            }

            // 3. Horizontal rule.
            if (isHorizontalRule(line)) {
                blocks.add(MarkdownBlock.Rule)
                i++
                continue
            }

            // 4. Blockquote.
            if (line.trimStart().startsWith(">")) {
                val quoted = ArrayList<String>()
                while (i < lines.size) {
                    val t = lines[i].trimStart()
                    if (!t.startsWith(">")) break
                    var q = t.substring(1)
                    if (q.startsWith(" ")) q = q.substring(1)
                    quoted.add(q)
                    i++
                }
                blocks.add(MarkdownBlock.Blockquote(parseInline(quoted.joinToString("\n"))))
                continue
            }

            // 5. Pipe table.
            if (i + 1 < lines.size && line.contains('|') && isTableSeparator(lines[i + 1])) {
                val rawHeaders = splitTableRow(line)
                val headers = rawHeaders.map { parseInline(it) }
                i += 2
                val rows = ArrayList<List<List<MarkdownInline>>>()
                while (i < lines.size && lines[i].trim().isNotEmpty() && lines[i].contains('|')) {
                    val rawCells = splitTableRow(lines[i])
                    val row = (0 until rawHeaders.size).map { idx ->
                        val cell = if (idx < rawCells.size) rawCells[idx] else ""
                        parseInline(cell)
                    }
                    rows.add(row)
                    i++
                }
                blocks.add(MarkdownBlock.Table(headers = headers, rows = rows))
                continue
            }

            // 6. Nested unordered / ordered list.
            if (matchListItem(line) != null) {
                data class RawItem(val spaces: Int, val ordered: Boolean, val marker: String, var text: String)
                val rawItems = ArrayList<RawItem>()
                while (i < lines.size) {
                    if (lines[i].trim().isEmpty()) {
                        if (i + 1 < lines.size && matchListItem(lines[i + 1]) != null) {
                            i++
                            continue
                        }
                        break
                    }
                    val lm = matchListItem(lines[i])
                    if (lm != null) {
                        rawItems.add(RawItem(lm.spaces, lm.ordered, lm.marker, lm.content))
                        i++
                    } else if (rawItems.isNotEmpty() &&
                        leadingSpaces(lines[i]) >= rawItems.last().spaces + 2 &&
                        !startsSpecialBlock(lines, i)
                    ) {
                        rawItems.last().text += "\n" + lines[i].trim()
                        i++
                    } else {
                        break
                    }
                }
                val indentStack = ArrayList<Int>()
                val items = rawItems.map { item ->
                    while (indentStack.isNotEmpty() && item.spaces < indentStack.last()) {
                        indentStack.removeAt(indentStack.lastIndex)
                    }
                    if (indentStack.isEmpty() || item.spaces > indentStack.last()) {
                        indentStack.add(item.spaces)
                    }
                    val depth = (indentStack.size - 1).coerceAtMost(4)
                    val marker = if (item.ordered) item.marker else bullet(depth)
                    MarkdownListItem(
                        indent = depth,
                        ordered = item.ordered,
                        marker = marker,
                        inlines = parseInline(item.text),
                    )
                }
                blocks.add(MarkdownBlock.BulletList(items))
                continue
            }

            // 7. Paragraph.
            val paraLines = ArrayList<String>()
            paraLines.add(line)
            i++
            while (i < lines.size && !startsSpecialBlock(lines, i)) {
                paraLines.add(lines[i])
                i++
            }
            blocks.add(MarkdownBlock.Paragraph(parseInline(paraLines.joinToString("\n"))))
        }

        return blocks
    }

    // Inline parsing

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    private fun isAsciiPunctuation(c: Char): Boolean =
        c in "!\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

    private fun appendText(s: String, out: MutableList<MarkdownInline>) {
        if (s.isEmpty()) return
        val last = out.lastOrNull()
        if (last is MarkdownInline.Text) {
            out[out.lastIndex] = MarkdownInline.Text(last.value + s)
        } else {
            out.add(MarkdownInline.Text(s))
        }
    }

    private fun matches(chars: CharArray, at: Int, delim: CharArray): Boolean {
        if (at + delim.size > chars.size) return false
        for (k in delim.indices) {
            if (chars[at + k] != delim[k]) return false
        }
        return true
    }

    private fun findTicks(chars: CharArray, from: Int, count: Int): Int? {
        val n = chars.size
        var i = from
        while (i <= n - count) {
            var ok = true
            for (k in 0 until count) {
                if (chars[i + k] != '`') {
                    ok = false
                    break
                }
            }
            if (ok) return i
            i++
        }
        return null
    }

    private fun findClosing(
        chars: CharArray,
        from: Int,
        delim: CharArray,
        requireBoundary: Boolean = false,
    ): Int? {
        val n = chars.size
        val dlen = delim.size
        var i = from
        while (i <= n - dlen) {
            if (chars[i] == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (chars[i] == '`') {
                var ticks = 0
                while (i + ticks < n && chars[i + ticks] == '`') ticks++
                val end = findTicks(chars, i + ticks, ticks)
                if (end != null) {
                    i = end + ticks
                    continue
                }
            }
            if (matches(chars, i, delim)) {
                if (i > from && !chars[i - 1].isWhitespace()) {
                    if (!requireBoundary || i + dlen >= n || !isWordChar(chars[i + dlen])) {
                        return i
                    }
                }
            }
            i++
        }
        return null
    }

    private data class MatchedLink(val label: CharArray, val url: String, val end: Int)

    private fun matchLink(chars: CharArray, pos: Int): MatchedLink? {
        val n = chars.size
        var bracketDepth = 0
        var closeBracket: Int? = null
        var i = pos
        while (i < n) {
            if (chars[i] == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (chars[i] == '`') {
                var ticks = 0
                while (i + ticks < n && chars[i + ticks] == '`') ticks++
                val end = findTicks(chars, i + ticks, ticks)
                if (end != null) {
                    i = end + ticks
                    continue
                }
            }
            if (chars[i] == '[') {
                bracketDepth++
            } else if (chars[i] == ']') {
                bracketDepth--
                if (bracketDepth == 0) {
                    closeBracket = i
                    break
                }
            }
            i++
        }
        val cb = closeBracket ?: return null
        if (cb + 1 >= n || chars[cb + 1] != '(') return null
        var parenDepth = 0
        var closeParen: Int? = null
        var j = cb + 1
        while (j < n) {
            if (chars[j] == '\\' && j + 1 < n) {
                j += 2
                continue
            }
            if (chars[j] == '\n') return null
            if (chars[j] == '(') {
                parenDepth++
            } else if (chars[j] == ')') {
                parenDepth--
                if (parenDepth == 0) {
                    closeParen = j
                    break
                }
            }
            j++
        }
        val cp = closeParen ?: return null
        val label = chars.copyOfRange(pos + 1, cb)
        var urlStr = String(chars, cb + 2, cp - (cb + 2)).trim()
        if (urlStr.startsWith("<") && urlStr.endsWith(">") && urlStr.length >= 2) {
            urlStr = urlStr.substring(1, urlStr.length - 1)
        }
        if (label.isEmpty() || urlStr.isEmpty()) return null
        return MatchedLink(label, urlStr, cp + 1)
    }

    private fun parseInlineRange(chars: CharArray, depth: Int): List<MarkdownInline> {
        if (depth > 8) return listOf(MarkdownInline.Text(String(chars)))
        val out = ArrayList<MarkdownInline>()
        val n = chars.size
        var i = 0

        while (i < n) {
            val c = chars[i]

            if (c == '\\' && i + 1 < n && isAsciiPunctuation(chars[i + 1])) {
                appendText(chars[i + 1].toString(), out)
                i += 2
                continue
            }

            if (c == '\n') {
                out.add(MarkdownInline.LineBreak)
                i++
                continue
            }

            if (c == '`') {
                var ticks = 0
                while (i + ticks < n && chars[i + ticks] == '`') ticks++
                val end = findTicks(chars, i + ticks, ticks)
                if (end != null && end > i + ticks) {
                    var code = String(chars, i + ticks, end - (i + ticks))
                    if (code.length >= 2 && code.startsWith(" ") && code.endsWith(" ") && code.trim().isNotEmpty()) {
                        code = code.substring(1, code.length - 1)
                    }
                    out.add(MarkdownInline.Code(code))
                    i = end + ticks
                    continue
                }
                appendText("`".repeat(ticks), out)
                i += ticks
                continue
            }

            if (c == '[') {
                val link = matchLink(chars, i)
                if (link != null) {
                    val labelInlines = parseInlineRange(link.label, depth + 1)
                    val safe = safeUrl(link.url)
                    if (safe != null) {
                        out.add(MarkdownInline.Link(labelInlines, safe))
                    } else {
                        out.addAll(labelInlines)
                    }
                    i = link.end
                    continue
                }
            }

            // Bare http:// or https:// URL.
            if ((c == 'h' || c == 'H') && (i == 0 || !isWordChar(chars[i - 1]))) {
                val tail8 = if (i + 8 <= n) String(chars, i, 8).lowercase() else ""
                val tail7 = if (i + 7 <= n) String(chars, i, 7).lowercase() else ""
                if (tail8 == "https://" || tail7 == "http://") {
                    var end = i
                    while (end < n && !chars[end].isWhitespace() && chars[end] != '<' && chars[end] != '>') {
                        end++
                    }
                    while (end > i) {
                        val last = chars[end - 1]
                        if (last in ".,;:!?\"']") {
                            end--
                        } else if (last == ')') {
                            var opens = 0
                            var closes = 0
                            for (k in i until end) {
                                if (chars[k] == '(') opens++
                                else if (chars[k] == ')') closes++
                            }
                            if (closes > opens) end-- else break
                        } else {
                            break
                        }
                    }
                    val raw = String(chars, i, end - i)
                    val safe = safeUrl(raw)
                    if (safe != null) {
                        out.add(MarkdownInline.Link(listOf(MarkdownInline.Text(raw)), safe))
                    } else {
                        appendText(raw, out)
                    }
                    i = end
                    continue
                }
            }

            // ***bold italic***
            if (matches(chars, i, DELIM_BOLD_ITALIC) && i + 3 < n && !chars[i + 3].isWhitespace()) {
                val end = findClosing(chars, i + 3, DELIM_BOLD_ITALIC)
                if (end != null && end > i + 3) {
                    out.add(MarkdownInline.BoldItalic(parseInlineRange(chars.copyOfRange(i + 3, end), depth + 1)))
                    i = end + 3
                    continue
                }
            }

            // **bold** or __bold__
            if ((matches(chars, i, DELIM_BOLD_STAR) || matches(chars, i, DELIM_BOLD_UNDER)) &&
                i + 2 < n && !chars[i + 2].isWhitespace()
            ) {
                val underscore = c == '_'
                if (!underscore || i == 0 || !isWordChar(chars[i - 1])) {
                    val delim = if (underscore) DELIM_BOLD_UNDER else DELIM_BOLD_STAR
                    val end = findClosing(chars, i + 2, delim, requireBoundary = underscore)
                    if (end != null && end > i + 2) {
                        out.add(MarkdownInline.Bold(parseInlineRange(chars.copyOfRange(i + 2, end), depth + 1)))
                        i = end + 2
                        continue
                    }
                }
            }

            // ~~strikethrough~~
            if (matches(chars, i, DELIM_STRIKE) && i + 2 < n && !chars[i + 2].isWhitespace()) {
                val end = findClosing(chars, i + 2, DELIM_STRIKE)
                if (end != null && end > i + 2) {
                    out.add(MarkdownInline.Strikethrough(parseInlineRange(chars.copyOfRange(i + 2, end), depth + 1)))
                    i = end + 2
                    continue
                }
            }

            // *italic* or _italic_
            if ((c == '*' || c == '_') && i + 1 < n && chars[i + 1] != c && !chars[i + 1].isWhitespace()) {
                val underscore = c == '_'
                if (!underscore || i == 0 || !isWordChar(chars[i - 1])) {
                    val end = findClosing(chars, i + 1, charArrayOf(c), requireBoundary = underscore)
                    if (end != null && end > i + 1) {
                        out.add(MarkdownInline.Italic(parseInlineRange(chars.copyOfRange(i + 1, end), depth + 1)))
                        i = end + 1
                        continue
                    }
                }
            }

            appendText(c.toString(), out)
            i++
        }
        return out
    }

    // Block helpers

    private data class FenceStart(val char: Char, val count: Int, val lang: String)
    private data class ListMatch(val spaces: Int, val ordered: Boolean, val marker: String, val content: String)

    private fun leadingSpaces(line: String): Int {
        var count = 0
        for (c in line) {
            when (c) {
                ' ' -> count++
                '\t' -> count += 2
                else -> return count
            }
        }
        return count
    }

    private fun matchFenceStart(line: String): FenceStart? {
        val t = line.trim()
        val ch = t.firstOrNull() ?: return null
        if (ch != '`' && ch != '~') return null
        val count = t.takeWhile { it == ch }.length
        if (count < 3) return null
        val rest = t.substring(count).trim()
        if (ch == '`' && rest.contains('`')) return null
        val lang = rest.split(' ').firstOrNull { it.isNotEmpty() } ?: ""
        return FenceStart(ch, count, lang)
    }

    private fun matchFenceEnd(line: String, char: Char, count: Int): Boolean {
        val t = line.trim()
        return t.length >= count && t.all { it == char }
    }

    private fun isHorizontalRule(line: String): Boolean {
        val t = line.trim()
        if (t.length < 3) return false
        var mark: Char? = null
        var count = 0
        for (c in t) {
            if (c.isWhitespace()) continue
            if (c != '-' && c != '*' && c != '_') return false
            if (mark != null && mark != c) return false
            mark = c
            count++
        }
        return count >= 3
    }

    private fun matchHeading(line: String): Pair<Int, String>? {
        val t = line.trim()
        val hashes = t.takeWhile { it == '#' }.length
        if (hashes !in 1..6) return null
        val after = t.substring(hashes)
        if (after.isEmpty() || !after[0].isWhitespace()) return null
        var content = after.trim()
        while (content.endsWith("#")) content = content.dropLast(1)
        content = content.trim()
        if (content.isEmpty()) return null
        return hashes.coerceAtMost(4) to content
    }

    private fun matchListItem(line: String): ListMatch? {
        if (isHorizontalRule(line)) return null
        val spaces = leadingSpaces(line)
        val rest = line.dropWhile { it == ' ' || it == '\t' }
        if (rest.length < 2) return null
        if ((rest[0] == '-' || rest[0] == '*' || rest[0] == '+') && (rest[1] == ' ' || rest[1] == '\t')) {
            return ListMatch(spaces, ordered = false, marker = "", content = rest.substring(2).trim())
        }
        var digits = 0
        while (digits < rest.length && digits < 4 && rest[digits].isDigit()) digits++
        if (digits > 0 && digits + 1 < rest.length &&
            (rest[digits] == '.' || rest[digits] == ')') &&
            (rest[digits + 1] == ' ' || rest[digits + 1] == '\t')
        ) {
            val marker = rest.substring(0, digits) + "."
            val content = rest.substring(digits + 2).trim()
            return ListMatch(spaces, ordered = true, marker = marker, content = content)
        }
        return null
    }

    private fun isTableSeparator(line: String): Boolean {
        val t = line.trim()
        if (!t.contains('|') || !t.contains('-')) return false
        return t.all { it == '|' || it == '-' || it == ':' || it.isWhitespace() }
    }

    private fun splitTableRow(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.substring(1)
        if (t.endsWith("|")) t = t.dropLast(1)
        return t.split('|').map { it.trim() }
    }

    private fun startsSpecialBlock(lines: List<String>, idx: Int): Boolean {
        val line = lines[idx]
        if (line.trim().isEmpty()) return true
        if (matchFenceStart(line) != null) return true
        if (matchHeading(line) != null) return true
        if (isHorizontalRule(line)) return true
        if (line.trimStart().startsWith(">")) return true
        if (matchListItem(line) != null) return true
        if (idx + 1 < lines.size && line.contains('|') && isTableSeparator(lines[idx + 1])) return true
        return false
    }

    private fun bullet(depth: Int): String = when (depth % 3) {
        0 -> "\u2022"
        1 -> "\u25e6"
        else -> "\u25aa"
    }

    private val DELIM_BOLD_ITALIC = "***".toCharArray()
    private val DELIM_BOLD_STAR = "**".toCharArray()
    private val DELIM_BOLD_UNDER = "__".toCharArray()
    private val DELIM_STRIKE = "~~".toCharArray()
}
