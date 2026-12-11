#pragma once

#include <vector>

#include "value.h"

extern "C" {
#include <vterm.h>
}

namespace crewd {

using Cells = std::vector<VTermScreenCell>;

VTermScreenCell blankCell();

// A row of cells as runs that share attributes and colors: [attrs, fg, bg,
// width, text], with a sixth element, true, for a single cell that holds
// several codepoints (a character and its combining marks). The right halves
// of wide characters and the blanks at the end of the row aren't sent. The
// window's wire::decodeRow reads it back.
Value encodeRow(const VTermScreenCell *cells, int count);

} // namespace crewd
