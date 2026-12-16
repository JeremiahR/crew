#include "markdown.h"

#include <QRegularExpression>
#include <QStringList>
#include <QUrl>
#include <QVariantMap>

namespace Markdown {
namespace {

QString escapeHtml(const QString &s) {
    QString out;
    out.reserve(s.size() + 16);
    for (const QChar c : s) {
        switch (c.unicode()) {
        case '&': out += QStringLiteral("&amp;"); break;
        case '<': out += QStringLiteral("&lt;"); break;
        case '>': out += QStringLiteral("&gt;"); break;
        case '"': out += QStringLiteral("&quot;"); break;
        default: out += c; break;
        }
    }
    return out;
}

QString escapeAttr(const QString &s) {
    QString out = escapeHtml(s);
    out.replace(QLatin1Char('\''), QStringLiteral("&#39;"));
    return out;
}

bool isWordChar(QChar c) {
    return c.isLetterOrNumber() || c == QLatin1Char('_');
}

QString renderCodeSpan(const QString &code, const Style &style) {
    const QString family = escapeAttr(style.monoFamily.isEmpty() ? QStringLiteral("monospace") : style.monoFamily);
    const QString bg = escapeAttr(style.codeBg);
    const QString fg = escapeAttr(style.codeFg);
    return QStringLiteral("<code style=\"font-family:'%1'; background-color:%2; color:%3;\">&nbsp;%4&nbsp;</code>")
        .arg(family, bg, fg, escapeHtml(code));
}

QString renderLink(const QString &labelHtml, const QString &rawUrl, const Style &style) {
    const QString url = rawUrl.trimmed();
    if (!isSafeUrl(url))
        return labelHtml;
    const QString accent = escapeAttr(style.accentColor);
    return QStringLiteral("<a href=\"%1\" style=\"color:%2; text-decoration:underline;\">%3</a>")
        .arg(escapeAttr(url), accent, labelHtml);
}

// Forward declaration for recursive inline formatting inside links/emphasis.
QString parseInlineRange(const QString &text, const Style &style, int depth);

// Finds matching closing delimiter `delim` starting at `from`, respecting backslash escapes
// and inline code spans.
int findClosing(const QString &s, int from, const QString &delim, bool requireBoundary = false) {
    const int n = s.size();
    const int dlen = delim.size();
    for (int i = from; i <= n - dlen; ++i) {
        if (s[i] == QLatin1Char('\\') && i + 1 < n) {
            ++i;
            continue;
        }
        if (s[i] == QLatin1Char('`')) {
            int ticks = 0;
            while (i + ticks < n && s[i + ticks] == QLatin1Char('`'))
                ++ticks;
            const int end = s.indexOf(QString(ticks, QLatin1Char('`')), i + ticks);
            if (end >= 0) {
                i = end + ticks - 1;
                continue;
            }
        }
        if (s.mid(i, dlen) == delim) {
            if (i > from && !s[i - 1].isSpace()) {
                if (!requireBoundary || i + dlen >= n || !isWordChar(s[i + dlen]))
                    return i;
            }
        }
    }
    return -1;
}

// Parses a Markdown link `[label](url)` starting at `pos` (where `s[pos] == '['`).
// Handles balanced parentheses inside URLs like `https://en.wikipedia.org/wiki/Foo_(bar)`.
bool matchLink(const QString &s, int pos, int *endPos, QString *label, QString *url) {
    const int n = s.size();
    int bracketDepth = 0;
    int closeBracket = -1;
    for (int i = pos; i < n; ++i) {
        if (s[i] == QLatin1Char('\\') && i + 1 < n) {
            ++i;
            continue;
        }
        if (s[i] == QLatin1Char('`')) {
            int ticks = 0;
            while (i + ticks < n && s[i + ticks] == QLatin1Char('`'))
                ++ticks;
            const int end = s.indexOf(QString(ticks, QLatin1Char('`')), i + ticks);
            if (end >= 0) {
                i = end + ticks - 1;
                continue;
            }
        }
        if (s[i] == QLatin1Char('['))
            ++bracketDepth;
        else if (s[i] == QLatin1Char(']')) {
            if (--bracketDepth == 0) {
                closeBracket = i;
                break;
            }
        }
    }
    if (closeBracket < 0 || closeBracket + 1 >= n || s[closeBracket + 1] != QLatin1Char('('))
        return false;
    int parenDepth = 0;
    int closeParen = -1;
    for (int i = closeBracket + 1; i < n; ++i) {
        if (s[i] == QLatin1Char('\\') && i + 1 < n) {
            ++i;
            continue;
        }
        if (s[i] == QLatin1Char('('))
            ++parenDepth;
        else if (s[i] == QLatin1Char(')')) {
            if (--parenDepth == 0) {
                closeParen = i;
                break;
            }
        } else if (s[i] == QLatin1Char('\n')) {
            return false;
        }
    }
    if (closeParen < 0)
        return false;
    *label = s.mid(pos + 1, closeBracket - pos - 1);
    *url = s.mid(closeBracket + 2, closeParen - closeBracket - 2).trimmed();
    // Strip optional angle brackets around URL: `[a](<https://...>)`.
    if (url->startsWith(QLatin1Char('<')) && url->endsWith(QLatin1Char('>')) && url->size() >= 2)
        *url = url->mid(1, url->size() - 2);
    *endPos = closeParen + 1;
    return !label->isEmpty() && !url->isEmpty();
}

QString parseInlineRange(const QString &s, const Style &style, int depth) {
    if (depth > 8)
        return escapeHtml(s);
    QString out;
    out.reserve(s.size() + 32);
    const int n = s.size();
    int i = 0;
    while (i < n) {
        const QChar c = s[i];

        // Backslash escape for punctuation.
        if (c == QLatin1Char('\\') && i + 1 < n && s[i + 1].isPunct()) {
            out += escapeHtml(s.mid(i + 1, 1));
            i += 2;
            continue;
        }

        // Line breaks inside paragraphs.
        if (c == QLatin1Char('\n')) {
            out += QStringLiteral("<br/>");
            ++i;
            continue;
        }

        // Inline code span: `...` or ``...``.
        if (c == QLatin1Char('`')) {
            int ticks = 0;
            while (i + ticks < n && s[i + ticks] == QLatin1Char('`'))
                ++ticks;
            const QString close(ticks, QLatin1Char('`'));
            const int end = s.indexOf(close, i + ticks);
            if (end > i + ticks) {
                QString code = s.mid(i + ticks, end - (i + ticks));
                if (code.size() >= 2 && code.startsWith(QLatin1Char(' ')) && code.endsWith(QLatin1Char(' '))
                    && !code.trimmed().isEmpty()) {
                    code = code.mid(1, code.size() - 2);
                }
                out += renderCodeSpan(code, style);
                i = end + ticks;
                continue;
            }
            out += QString(ticks, QLatin1Char('`'));
            i += ticks;
            continue;
        }

        // Markdown link: [label](url).
        if (c == QLatin1Char('[')) {
            int endPos = 0;
            QString label, url;
            if (matchLink(s, i, &endPos, &label, &url)) {
                out += renderLink(parseInlineRange(label, style, depth + 1), url, style);
                i = endPos;
                continue;
            }
        }

        // Bare http:// or https:// URL.
        if ((c == QLatin1Char('h') || c == QLatin1Char('H'))
            && (s.mid(i, 8).compare(QLatin1String("https://"), Qt::CaseInsensitive) == 0
                || s.mid(i, 7).compare(QLatin1String("http://"), Qt::CaseInsensitive) == 0)
            && (i == 0 || !isWordChar(s[i - 1]))) {
            int end = i;
            while (end < n && !s[end].isSpace() && s[end] != QLatin1Char('<') && s[end] != QLatin1Char('>'))
                ++end;
            // Trim trailing sentence punctuation unless balanced parentheses belong to the URL.
            while (end > i) {
                const QChar last = s[end - 1];
                if (last == QLatin1Char('.') || last == QLatin1Char(',') || last == QLatin1Char(';')
                    || last == QLatin1Char(':') || last == QLatin1Char('!') || last == QLatin1Char('?')
                    || last == QLatin1Char('"') || last == QLatin1Char('\'') || last == QLatin1Char(']')) {
                    --end;
                } else if (last == QLatin1Char(')')) {
                    const QString slice = s.mid(i, end - i);
                    if (slice.count(QLatin1Char(')')) > slice.count(QLatin1Char('(')))
                        --end;
                    else
                        break;
                } else {
                    break;
                }
            }
            const QString url = s.mid(i, end - i);
            out += renderLink(escapeHtml(url), url, style);
            i = end;
            continue;
        }

        // Bold + italic: ***text***
        if (s.mid(i, 3) == QLatin1String("***") && i + 3 < n && !s[i + 3].isSpace()) {
            const int end = findClosing(s, i + 3, QStringLiteral("***"));
            if (end > i + 3) {
                out += QStringLiteral("<b><i>") + parseInlineRange(s.mid(i + 3, end - (i + 3)), style, depth + 1)
                    + QStringLiteral("</i></b>");
                i = end + 3;
                continue;
            }
        }

        // Bold: **text** or __text__
        if ((s.mid(i, 2) == QLatin1String("**") || s.mid(i, 2) == QLatin1String("__"))
            && i + 2 < n && !s[i + 2].isSpace()) {
            const bool underscore = (c == QLatin1Char('_'));
            const bool okStart = !underscore || i == 0 || !isWordChar(s[i - 1]);
            if (okStart) {
                const QString delim = s.mid(i, 2);
                const int end = findClosing(s, i + 2, delim, underscore);
                if (end > i + 2) {
                    out += QStringLiteral("<b>") + parseInlineRange(s.mid(i + 2, end - (i + 2)), style, depth + 1)
                        + QStringLiteral("</b>");
                    i = end + 2;
                    continue;
                }
            }
        }

        // Strikethrough: ~~text~~
        if (s.mid(i, 2) == QLatin1String("~~") && i + 2 < n && !s[i + 2].isSpace()) {
            const int end = findClosing(s, i + 2, QStringLiteral("~~"));
            if (end > i + 2) {
                out += QStringLiteral("<s>") + parseInlineRange(s.mid(i + 2, end - (i + 2)), style, depth + 1)
                    + QStringLiteral("</s>");
                i = end + 2;
                continue;
            }
        }

        // Italic: *text* or _text_ (word-boundary guarded for underscore so snake_case stays intact)
        if ((c == QLatin1Char('*') || c == QLatin1Char('_'))
            && i + 1 < n && s[i + 1] != c && !s[i + 1].isSpace()) {
            const bool underscore = (c == QLatin1Char('_'));
            const bool okStart = !underscore || i == 0 || !isWordChar(s[i - 1]);
            if (okStart) {
                const QString delim(1, c);
                const int end = findClosing(s, i + 1, delim, underscore);
                if (end > i + 1) {
                    out += QStringLiteral("<i>") + parseInlineRange(s.mid(i + 1, end - (i + 1)), style, depth + 1)
                        + QStringLiteral("</i>");
                    i = end + 1;
                    continue;
                }
            }
        }

        out += escapeHtml(QString(1, c));
        ++i;
    }
    return out;
}

int leadingSpaces(const QString &line) {
    int count = 0;
    for (const QChar c : line) {
        if (c == QLatin1Char(' '))
            ++count;
        else if (c == QLatin1Char('\t'))
            count += 2;
        else
            break;
    }
    return count;
}

bool matchFenceStart(const QString &line, QChar *fenceChar, int *fenceLen, QString *lang) {
    const QString t = line.trimmed();
    if (t.size() < 3)
        return false;
    const QChar ch = t[0];
    if (ch != QLatin1Char('`') && ch != QLatin1Char('~'))
        return false;
    int len = 0;
    while (len < t.size() && t[len] == ch)
        ++len;
    if (len < 3)
        return false;
    const QString rest = t.mid(len).trimmed();
    // Backtick fence info string cannot contain backticks (that would be an inline code span).
    if (ch == QLatin1Char('`') && rest.contains(QLatin1Char('`')))
        return false;
    *fenceChar = ch;
    *fenceLen = len;
    *lang = rest.section(QLatin1Char(' '), 0, 0);
    return true;
}

bool matchFenceEnd(const QString &line, QChar fenceChar, int fenceLen) {
    const QString t = line.trimmed();
    if (t.size() < fenceLen)
        return false;
    for (const QChar c : t)
        if (c != fenceChar)
            return false;
    return true;
}

bool isHorizontalRule(const QString &line) {
    const QString t = line.trimmed();
    if (t.size() < 3)
        return false;
    QChar mark;
    int count = 0;
    for (const QChar c : t) {
        if (c.isSpace())
            continue;
        if (c != QLatin1Char('-') && c != QLatin1Char('*') && c != QLatin1Char('_'))
            return false;
        if (mark.isNull())
            mark = c;
        else if (c != mark)
            return false;
        ++count;
    }
    return count >= 3;
}

bool matchHeading(const QString &line, int *level, QString *content) {
    const QString t = line.trimmed();
    int hashes = 0;
    while (hashes < t.size() && hashes < 6 && t[hashes] == QLatin1Char('#'))
        ++hashes;
    if (hashes == 0 || hashes >= t.size() || !t[hashes].isSpace())
        return false;
    *level = qMin(hashes, 4);
    *content = t.mid(hashes).trimmed();
    // Strip optional trailing closing hashes (`## Title ##`).
    while (content->endsWith(QLatin1Char('#')))
        content->chop(1);
    *content = content->trimmed();
    return !content->isEmpty();
}

struct ListMatch {
    bool matched = false;
    int rawSpaces = 0;
    bool ordered = false;
    QString marker;
    QString content;
};

ListMatch matchListItem(const QString &line) {
    ListMatch m;
    const int spaces = leadingSpaces(line);
    const QString rest = line.mid(line.indexOf(QRegularExpression(QStringLiteral("\\S"))));
    if (rest.isEmpty() || line.trimmed().isEmpty())
        return m;
    if (isHorizontalRule(line))
        return m;

    // Unordered: -, *, + followed by space/tab.
    if (rest.size() >= 2 && (rest[0] == QLatin1Char('-') || rest[0] == QLatin1Char('*') || rest[0] == QLatin1Char('+'))
        && (rest[1] == QLatin1Char(' ') || rest[1] == QLatin1Char('\t'))) {
        m.matched = true;
        m.rawSpaces = spaces;
        m.ordered = false;
        m.content = rest.mid(2).trimmed();
        return m;
    }

    // Ordered: 1. or 1) followed by space/tab.
    int digits = 0;
    while (digits < rest.size() && digits < 4 && rest[digits].isDigit())
        ++digits;
    if (digits > 0 && digits + 1 < rest.size()
        && (rest[digits] == QLatin1Char('.') || rest[digits] == QLatin1Char(')'))
        && (rest[digits + 1] == QLatin1Char(' ') || rest[digits + 1] == QLatin1Char('\t'))) {
        m.matched = true;
        m.rawSpaces = spaces;
        m.ordered = true;
        m.marker = rest.left(digits) + QLatin1Char('.');
        m.content = rest.mid(digits + 2).trimmed();
        return m;
    }
    return m;
}

bool isTableSeparator(const QString &line) {
    const QString t = line.trimmed();
    if (!t.contains(QLatin1Char('|')) || !t.contains(QLatin1Char('-')))
        return false;
    for (const QChar c : t) {
        if (c != QLatin1Char('|') && c != QLatin1Char('-') && c != QLatin1Char(':') && !c.isSpace())
            return false;
    }
    return true;
}

QStringList splitTableRow(const QString &line) {
    QString t = line.trimmed();
    if (t.startsWith(QLatin1Char('|')))
        t = t.mid(1);
    if (t.endsWith(QLatin1Char('|')))
        t.chop(1);
    QStringList cells = t.split(QLatin1Char('|'));
    for (QString &c : cells)
        c = c.trimmed();
    return cells;
}

bool startsSpecialBlock(const QStringList &lines, int idx) {
    const QString &line = lines[idx];
    if (line.trimmed().isEmpty())
        return true;
    QChar fc;
    int fl = 0;
    QString lang;
    if (matchFenceStart(line, &fc, &fl, &lang))
        return true;
    int lvl = 0;
    QString hc;
    if (matchHeading(line, &lvl, &hc))
        return true;
    if (isHorizontalRule(line))
        return true;
    if (line.trimmed().startsWith(QLatin1Char('>')))
        return true;
    if (matchListItem(line).matched)
        return true;
    if (idx + 1 < lines.size() && line.contains(QLatin1Char('|')) && isTableSeparator(lines[idx + 1]))
        return true;
    return false;
}

QString bulletForDepth(int depth) {
    switch (depth % 3) {
    case 0: return QStringLiteral("•");
    case 1: return QStringLiteral("◦");
    default: return QStringLiteral("▪");
    }
}

} // namespace

bool isSafeUrl(const QString &url) {
    const QUrl parsed(url.trimmed());
    if (!parsed.isValid())
        return false;
    const QString scheme = parsed.scheme().toLower();
    return scheme == QLatin1String("http")
        || scheme == QLatin1String("https")
        || scheme == QLatin1String("file")
        || scheme == QLatin1String("mailto");
}

QString inlineToHtml(const QString &text, const Style &style) {
    QString normalized = text;
    normalized.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
    normalized.replace(QLatin1Char('\r'), QLatin1Char('\n'));
    return parseInlineRange(normalized, style, 0);
}

QVariantList parseBlocks(const QString &text, const Style &style) {
    QString normalized = text;
    normalized.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
    normalized.replace(QLatin1Char('\r'), QLatin1Char('\n'));
    const QStringList lines = normalized.split(QLatin1Char('\n'));
    const int n = lines.size();

    QVariantList blocks;
    int i = 0;
    while (i < n) {
        const QString &line = lines[i];
        if (line.trimmed().isEmpty()) {
            ++i;
            continue;
        }

        // 1. Fenced code block (``` or ~~~), also resilient to unclosed streaming fences.
        QChar fenceChar;
        int fenceLen = 0;
        QString lang;
        if (matchFenceStart(line, &fenceChar, &fenceLen, &lang)) {
            ++i;
            QStringList codeLines;
            while (i < n && !matchFenceEnd(lines[i], fenceChar, fenceLen)) {
                codeLines << lines[i];
                ++i;
            }
            if (i < n)
                ++i; // consume closing fence
            blocks.append(QVariantMap{
                {QStringLiteral("type"), QStringLiteral("code")},
                {QStringLiteral("lang"), lang},
                {QStringLiteral("code"), codeLines.join(QLatin1Char('\n'))},
            });
            continue;
        }

        // 2. Heading (# .. ####).
        int level = 0;
        QString headingText;
        if (matchHeading(line, &level, &headingText)) {
            blocks.append(QVariantMap{
                {QStringLiteral("type"), QStringLiteral("heading")},
                {QStringLiteral("level"), level},
                {QStringLiteral("html"), parseInlineRange(headingText, style, 0)},
            });
            ++i;
            continue;
        }

        // 3. Horizontal rule (---, ***, ___).
        if (isHorizontalRule(line)) {
            blocks.append(QVariantMap{{QStringLiteral("type"), QStringLiteral("hr")}});
            ++i;
            continue;
        }

        // 4. Blockquote (> ...).
        if (line.trimmed().startsWith(QLatin1Char('>'))) {
            QStringList quoted;
            while (i < n) {
                const QString t = lines[i].trimmed();
                if (!t.startsWith(QLatin1Char('>')))
                    break;
                QString q = t.mid(1);
                if (q.startsWith(QLatin1Char(' ')))
                    q = q.mid(1);
                quoted << q;
                ++i;
            }
            blocks.append(QVariantMap{
                {QStringLiteral("type"), QStringLiteral("blockquote")},
                {QStringLiteral("html"), parseInlineRange(quoted.join(QLatin1Char('\n')), style, 0)},
            });
            continue;
        }

        // 5. Pipe table.
        if (i + 1 < n && line.contains(QLatin1Char('|')) && isTableSeparator(lines[i + 1])) {
            const QStringList rawHeaders = splitTableRow(line);
            QVariantList headers;
            for (const QString &h : rawHeaders)
                headers.append(parseInlineRange(h, style, 0));
            i += 2;
            QVariantList rows;
            while (i < n && !lines[i].trimmed().isEmpty() && lines[i].contains(QLatin1Char('|'))) {
                const QStringList rawCells = splitTableRow(lines[i]);
                QVariantList row;
                for (int c = 0; c < rawHeaders.size(); ++c) {
                    const QString cell = c < rawCells.size() ? rawCells[c] : QString();
                    row.append(parseInlineRange(cell, style, 0));
                }
                rows.append(QVariant(row));
                ++i;
            }
            blocks.append(QVariantMap{
                {QStringLiteral("type"), QStringLiteral("table")},
                {QStringLiteral("headers"), headers},
                {QStringLiteral("rows"), rows},
            });
            continue;
        }

        // 6. Nested unordered / ordered list.
        if (matchListItem(line).matched) {
            struct RawItem {
                int rawSpaces;
                bool ordered;
                QString marker;
                QString text;
            };
            QList<RawItem> rawItems;
            QList<int> indentStack;
            while (i < n) {
                if (lines[i].trimmed().isEmpty()) {
                    // Allow a single blank line inside a list if the next non-blank line continues the list.
                    if (i + 1 < n && matchListItem(lines[i + 1]).matched) {
                        ++i;
                        continue;
                    }
                    break;
                }
                const ListMatch lm = matchListItem(lines[i]);
                if (lm.matched) {
                    rawItems.append(RawItem{lm.rawSpaces, lm.ordered, lm.marker, lm.content});
                    ++i;
                } else if (!rawItems.isEmpty() && leadingSpaces(lines[i]) >= rawItems.last().rawSpaces + 2
                           && !startsSpecialBlock(lines, i)) {
                    rawItems.last().text += QLatin1Char('\n') + lines[i].trimmed();
                    ++i;
                } else {
                    break;
                }
            }

            QVariantList items;
            for (const RawItem &it : rawItems) {
                // Map raw indentation cleanly to logical nesting levels 0..4.
                while (!indentStack.isEmpty() && it.rawSpaces < indentStack.last())
                    indentStack.removeLast();
                if (indentStack.isEmpty() || it.rawSpaces > indentStack.last())
                    indentStack.append(it.rawSpaces);
                const int depth = qMin(int(indentStack.size()) - 1, 4);
                const QString marker = it.ordered ? it.marker : bulletForDepth(depth);
                items.append(QVariantMap{
                    {QStringLiteral("indent"), depth},
                    {QStringLiteral("ordered"), it.ordered},
                    {QStringLiteral("marker"), marker},
                    {QStringLiteral("html"), parseInlineRange(it.text, style, 0)},
                });
            }
            blocks.append(QVariantMap{
                {QStringLiteral("type"), QStringLiteral("list")},
                {QStringLiteral("items"), items},
            });
            continue;
        }

        // 7. Paragraph: collect lines until blank line or another block opener.
        QStringList paraLines;
        paraLines << line;
        ++i;
        while (i < n && !startsSpecialBlock(lines, i)) {
            paraLines << lines[i];
            ++i;
        }
        blocks.append(QVariantMap{
            {QStringLiteral("type"), QStringLiteral("paragraph")},
            {QStringLiteral("html"), parseInlineRange(paraLines.join(QLatin1Char('\n')), style, 0)},
        });
    }
    return blocks;
}

} // namespace Markdown
