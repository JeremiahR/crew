import CrewKit
import SwiftUI
import UIKit

/// Renders Markdown blocks (headings, paragraphs, nested lists, fenced code
/// blocks with Copy, blockquotes, tables, horizontal rules) or inline-only
/// Markdown using `CrewKit.MarkdownParser`.
struct MarkdownView: View {
    let text: String
    var font: Font = .body
    var inlineOnly: Bool = false
    var lineLimit: Int? = nil

    var body: some View {
        if inlineOnly {
            Text(Self.attributed(MarkdownParser.parseInline(text)))
                .font(font)
                .lineLimit(lineLimit)
                .tint(.crewAccent)
        } else {
            let blocks = MarkdownParser.parseBlocks(text)
            VStack(alignment: .leading, spacing: 8) {
                ForEach(Array(blocks.enumerated()), id: \.offset) { _, block in
                    blockView(block)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func blockView(_ block: MarkdownBlock) -> some View {
        switch block {
        case .paragraph(let inlines):
            Text(Self.attributed(inlines))
                .font(font)
                .tint(.crewAccent)
                .textSelection(.enabled)

        case .heading(let level, let inlines):
            Text(Self.attributed(inlines))
                .font(headingFont(level))
                .tint(.crewAccent)
                .padding(.top, 2)

        case .list(let items):
            VStack(alignment: .leading, spacing: 4) {
                ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Text(item.marker)
                            .font(item.ordered ? .caption.monospacedDigit().weight(.medium) : font)
                            .foregroundStyle(item.ordered ? Color.secondary : (item.indent == 0 ? Color.crewAccent : Color.secondary))
                            .frame(width: item.ordered ? 22 : 12, alignment: item.ordered ? .trailing : .center)
                        Text(Self.attributed(item.inlines))
                            .font(font)
                            .tint(.crewAccent)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .padding(.leading, CGFloat(item.indent) * 16)
                }
            }

        case .code(let language, let code):
            CodeBlockView(language: language, code: code)

        case .blockquote(let inlines):
            HStack(alignment: .top, spacing: 10) {
                RoundedRectangle(cornerRadius: 1.5)
                    .fill(Color.crewAccent.opacity(0.65))
                    .frame(width: 3)
                Text(Self.attributed(inlines))
                    .font(font)
                    .foregroundStyle(.secondary)
                    .tint(.crewAccent)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.vertical, 6)
            .padding(.horizontal, 8)
            .background(Color.secondary.opacity(0.06), in: RoundedRectangle(cornerRadius: 8, style: .continuous))

        case .table(let headers, let rows):
            VStack(spacing: 0) {
                HStack(alignment: .top, spacing: 8) {
                    ForEach(Array(headers.enumerated()), id: \.offset) { _, cell in
                        Text(Self.attributed(cell))
                            .font(.caption.weight(.semibold))
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
                .background(Color.secondary.opacity(0.10))
                Divider()
                ForEach(Array(rows.enumerated()), id: \.offset) { rowIdx, row in
                    HStack(alignment: .top, spacing: 8) {
                        ForEach(Array(row.enumerated()), id: \.offset) { _, cell in
                            Text(Self.attributed(cell))
                                .font(.caption)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 5)
                    if rowIdx + 1 < rows.count {
                        Divider()
                    }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(Color.secondary.opacity(0.22)))

        case .rule:
            Divider()
        }
    }

    private func headingFont(_ level: Int) -> Font {
        switch level {
        case 1: return .title3.weight(.semibold)
        case 2: return .headline
        default: return .subheadline.weight(.semibold)
        }
    }

    static func attributed(_ inlines: [MarkdownInline]) -> AttributedString {
        var result = AttributedString()
        for node in inlines {
            append(node, to: &result, bold: false, italic: false, strike: false, link: nil)
        }
        return result
    }

    private static func append(
        _ node: MarkdownInline,
        to result: inout AttributedString,
        bold: Bool,
        italic: Bool,
        strike: Bool,
        link: URL?
    ) {
        switch node {
        case .text(let s):
            var piece = AttributedString(s)
            applyStyle(&piece, bold: bold, italic: italic, strike: strike, link: link)
            result.append(piece)

        case .lineBreak:
            result.append(AttributedString("\n"))

        case .bold(let children):
            for child in children { append(child, to: &result, bold: true, italic: italic, strike: strike, link: link) }

        case .italic(let children):
            for child in children { append(child, to: &result, bold: bold, italic: true, strike: strike, link: link) }

        case .boldItalic(let children):
            for child in children { append(child, to: &result, bold: true, italic: true, strike: strike, link: link) }

        case .strikethrough(let children):
            for child in children { append(child, to: &result, bold: bold, italic: italic, strike: true, link: link) }

        case .code(let code):
            var piece = AttributedString(" \(code) ")
            piece.font = .system(.callout, design: .monospaced)
            piece.backgroundColor = Color.secondary.opacity(0.16)
            if let link {
                piece.link = link
                piece.underlineStyle = .single
            }
            result.append(piece)

        case .link(let label, let url):
            for child in label { append(child, to: &result, bold: bold, italic: italic, strike: strike, link: url) }
        }
    }

    private static func applyStyle(
        _ piece: inout AttributedString,
        bold: Bool,
        italic: Bool,
        strike: Bool,
        link: URL?
    ) {
        if bold && italic {
            piece.inlinePresentationIntent = [.stronglyEmphasized, .emphasized]
        } else if bold {
            piece.inlinePresentationIntent = .stronglyEmphasized
        } else if italic {
            piece.inlinePresentationIntent = .emphasized
        }
        if strike {
            piece.strikethroughStyle = .single
        }
        if let link {
            piece.link = link
            piece.foregroundColor = .crewAccent
            piece.underlineStyle = .single
        }
    }
}

private struct CodeBlockView: View {
    let language: String
    let code: String
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                Text(language.isEmpty ? "code" : language)
                    .font(.caption2.monospaced())
                    .foregroundStyle(.secondary)
                Spacer()
                Button {
                    UIPasteboard.general.string = code
                    copied = true
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { copied = false }
                } label: {
                    Label(copied ? "Copied" : "Copy", systemImage: copied ? "checkmark" : "doc.on.doc")
                        .font(.caption2.weight(.medium))
                        .foregroundStyle(copied ? .green : .secondary)
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(Color.secondary.opacity(0.10))

            Divider()

            ScrollView(.horizontal, showsIndicators: false) {
                Text(code)
                    .font(.system(.footnote, design: .monospaced))
                    .textSelection(.enabled)
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .background(Color(uiColor: .secondarySystemBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).strokeBorder(Color.secondary.opacity(0.22)))
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
    }
}
