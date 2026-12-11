#include "rows.h"

#include "system.h"

#include <cstring>

namespace crewd {

namespace {

// The window unpacks these in src/wire.cpp; the two change together.
int64_t packAttrs(const VTermScreenCellAttrs &a) {
    return int64_t(a.bold) | int64_t(a.underline) << 1 | int64_t(a.italic) << 3 | int64_t(a.blink) << 4
         | int64_t(a.reverse) << 5 | int64_t(a.conceal) << 6 | int64_t(a.strike) << 7 | int64_t(a.font) << 8
         | int64_t(a.dwl) << 12 | int64_t(a.dhl) << 13 | int64_t(a.small) << 15 | int64_t(a.baseline) << 16;
}

// The color's type flags above 24 bits of either an index or RGB.
int64_t packColor(const VTermColor &c) {
    const int64_t type = c.type;
    if (VTERM_COLOR_IS_INDEXED(&c))
        return type << 24 | c.indexed.idx;
    return type << 24 | int64_t(c.rgb.red) << 16 | int64_t(c.rgb.green) << 8 | c.rgb.blue;
}

int codepoints(const VTermScreenCell &cell) {
    int n = 0;
    while (n < VTERM_MAX_CHARS_PER_CELL && cell.chars[n] && cell.chars[n] != uint32_t(-1))
        ++n;
    return n;
}

bool isBlank(const VTermScreenCell &cell) {
    return (cell.chars[0] == 0 || cell.chars[0] == ' ') && VTERM_COLOR_IS_DEFAULT_BG(&cell.bg)
        && !cell.attrs.reverse && !cell.attrs.underline && !cell.attrs.strike;
}

} // namespace

VTermScreenCell blankCell() {
    VTermScreenCell cell;
    std::memset(&cell, 0, sizeof cell);
    cell.width = 1;
    cell.fg.type = VTERM_COLOR_DEFAULT_FG;
    cell.bg.type = VTERM_COLOR_DEFAULT_BG;
    return cell;
}

Value encodeRow(const VTermScreenCell *cells, int count) {
    while (count > 0 && isBlank(cells[count - 1]))
        --count;
    Value::List runs;
    int i = 0;
    while (i < count) {
        const VTermScreenCell &first = cells[i];
        const int width = first.width >= 2 ? 2 : 1;
        const int64_t attrs = packAttrs(first.attrs), fg = packColor(first.fg), bg = packColor(first.bg);
        if (codepoints(first) > 1) {
            std::string text;
            for (int k = 0; k < codepoints(first); ++k)
                appendUtf8(text, first.chars[k]);
            runs.push_back(Value::array({attrs, fg, bg, width, text, true}));
            i += width;
            continue;
        }
        std::string text;
        while (i < count) {
            const VTermScreenCell &cell = cells[i];
            if ((cell.width >= 2 ? 2 : 1) != width || codepoints(cell) > 1 || packAttrs(cell.attrs) != attrs
                || packColor(cell.fg) != fg || packColor(cell.bg) != bg)
                break;
            if (codepoints(cell) == 0)
                text += ' ';
            else
                appendUtf8(text, cell.chars[0]);
            i += width;
        }
        runs.push_back(Value::array({attrs, fg, bg, width, text}));
    }
    return Value(std::move(runs));
}

} // namespace crewd
