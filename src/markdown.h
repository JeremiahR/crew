#pragma once

#include <QString>
#include <QVariantList>

namespace Markdown {

struct Style {
    QString accentColor = QStringLiteral("#4f8cff");
    QString codeBg = QStringLiteral("#22252b");
    QString codeFg = QStringLiteral("#e6edf3");
    QString monoFamily = QStringLiteral("monospace");
};

// Validates that a link target uses a safe external scheme (http, https, file, mailto).
bool isSafeUrl(const QString &url);

// Converts inline Markdown (**bold**, *italic*, ~~strike~~, `code`, [label](url),
// and bare http(s) URLs) into escaped, theme-styled Qt RichText HTML.
QString inlineToHtml(const QString &text, const Style &style = {});

// Parses block-level Markdown (headings, paragraphs, nested unordered/ordered lists,
// fenced code blocks, blockquotes, pipe tables, horizontal rules) into a list of
// QVariantMap blocks suitable for QML rendering:
//   - {type: "heading", level: 1..4, html: "..."}
//   - {type: "paragraph", html: "..."}
//   - {type: "list", items: [{indent: 0..4, ordered: bool, marker: "...", html: "..."}]}
//   - {type: "code", lang: "...", code: "..."}
//   - {type: "blockquote", html: "..."}
//   - {type: "table", headers: ["..."], rows: [["..."]]}
//   - {type: "hr"}
QVariantList parseBlocks(const QString &text, const Style &style = {});

} // namespace Markdown
